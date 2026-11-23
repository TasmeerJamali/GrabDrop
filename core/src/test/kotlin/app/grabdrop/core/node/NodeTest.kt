package app.grabdrop.core.node

import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.testutil.FailingSink
import app.grabdrop.core.testutil.Fixtures
import app.grabdrop.core.testutil.GeneratedItem
import app.grabdrop.core.testutil.LimitedSink
import app.grabdrop.core.testutil.SyntheticHand
import app.grabdrop.core.testutil.TcpProxy
import app.grabdrop.core.testutil.TestNode
import app.grabdrop.core.transfer.BytesItem
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.IncomingSink
import app.grabdrop.core.transfer.OutgoingItem
import app.grabdrop.core.transfer.TextItem
import app.grabdrop.core.trust.PairedDevice
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class NodeTest {
    private val nodes = ArrayList<TestNode>()
    private val proxies = ArrayList<TcpProxy>()

    private fun node(name: String, config: NodeConfig = TestNode.fastConfig(), sink: ((File) -> IncomingSink)? = null): TestNode =
        TestNode(name, config, sink ?: { DirectorySink(it) }).start().also { nodes.add(it) }

    @AfterTest
    fun cleanup() {
        proxies.forEach { it.close() }
        nodes.forEach { it.close() }
    }

    private fun test(timeoutMs: Long = 60_000, block: suspend () -> Unit) = runBlocking { withTimeout(timeoutMs) { block() } }

    /** Grabs [items] on [a] for [b], catches them on [b], and waits for both sides to finish. */
    private suspend fun sendAndCatch(a: TestNode, b: TestNode, items: List<OutgoingItem>, label: String = "test"): Pair<TransferView, TransferView> {
        val offerId = a.node.grab(items, label, emptyList(), null, listOf(a.targetOf(b)))
        val arrived = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        assertTrue(b.node.claim(arrived.offer.localId))
        val received = b.awaitEvent<NodeEvent.TransferFinished>(60_000) { it.transfer.offerId == offerId && it.transfer.direction == Direction.INCOMING }
        val sent = a.awaitEvent<NodeEvent.TransferFinished>(60_000) { it.transfer.offerId == offerId && it.transfer.direction == Direction.OUTGOING }
        return sent.transfer to received.transfer
    }

    private fun pairedPair(): Pair<TestNode, TestNode> {
        val a = node("Alpha")
        val b = node("Bravo")
        TestNode.pair(a, b)
        return a to b
    }

    // ------------------------------------------------------------------ identity and pairing

    @Test
    fun probeIdentifiesTheDevice() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val info = a.node.probe(b.endpoint)
        assertEquals(b.deviceId, info.deviceId)
        assertEquals("Bravo", info.name)
        assertEquals(Hex.encode(b.identity.spkiSha256), info.spkiSha256)
        assertFalse(info.paired)
        assertEquals(b.node.port, info.serverPort)
        b.awaitEvent<NodeEvent.PeerContact> { it.peer.deviceId == a.deviceId && it.peer.serverPort == a.node.port }
    }

    @Test
    fun pairingSucceedsWhenBothPeopleConfirmTheCode() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val session = a.node.pair(a.targetOf(b))!!
        val pa = a.awaitEvent<NodeEvent.PairingRequested>().pairing
        val pb = b.awaitEvent<NodeEvent.PairingRequested>().pairing
        assertEquals(pa.code, pb.code, "both phones show the same code")
        assertEquals(PairingRole.INITIATOR, pa.role)
        assertEquals(PairingRole.RESPONDER, pb.role)
        assertEquals(session, pa.sessionId)
        assertNull(a.node.pair(a.targetOf(b)), "one pairing at a time")
        a.node.answerPairing(pa.sessionId, true)
        b.node.answerPairing(pb.sessionId, true)
        assertTrue(a.awaitEvent<NodeEvent.PairingFinished>().success)
        assertTrue(b.awaitEvent<NodeEvent.PairingFinished>().success)
        assertEquals(Hex.encode(b.identity.spkiSha256), a.trust.get(b.deviceId)!!.spkiSha256)
        assertEquals(Hex.encode(a.identity.spkiSha256), b.trust.get(a.deviceId)!!.spkiSha256)
        assertNull(a.node.snapshot.value.pairing)
        assertTrue(a.node.probe(b.endpoint).paired)
    }

    @Test
    fun pairingFailsIfTheOtherPhoneDeclines() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        a.node.pair(a.targetOf(b))
        val pa = a.awaitEvent<NodeEvent.PairingRequested>().pairing
        val pb = b.awaitEvent<NodeEvent.PairingRequested>().pairing
        b.node.answerPairing(pb.sessionId, false)
        val fa = a.awaitEvent<NodeEvent.PairingFinished>()
        assertFalse(fa.success)
        assertTrue(fa.reason!!.contains("Bravo"))
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>().success)
        a.node.answerPairing(pa.sessionId, true) // too late, ignored
        assertNull(a.trust.get(b.deviceId))
        assertNull(b.trust.get(a.deviceId))
    }

    @Test
    fun pairingFailsIfThisPhoneDeclines() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        a.node.pair(a.targetOf(b))
        val pa = a.awaitEvent<NodeEvent.PairingRequested>().pairing
        b.awaitEvent<NodeEvent.PairingRequested>()
        a.node.answerPairing(pa.sessionId, false)
        assertFalse(a.awaitEvent<NodeEvent.PairingFinished>().success)
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>().success)
        assertTrue(a.trust.all().isEmpty() && b.trust.all().isEmpty())
    }

    @Test
    fun unansweredPairingTimesOut() = test {
        val cfg = TestNode.fastConfig().copy(pairingTimeoutMs = 1_000)
        val a = node("Alpha", cfg)
        val b = node("Bravo", cfg)
        a.node.pair(a.targetOf(b))
        val fa = a.awaitEvent<NodeEvent.PairingFinished>()
        assertFalse(fa.success)
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>().success)
        assertNotNull(a.node.pair(a.targetOf(b)), "a new pairing can start once the old one ended")
    }

    @Test
    fun pairingWithAnUnreachableAddressFailsCleanly() = test {
        val a = node("Alpha")
        a.node.pair(PeerTarget(null, "Ghost", listOf(PeerEndpoint("127.0.0.1", 1))))
        val f = a.awaitEvent<NodeEvent.PairingFinished>()
        assertFalse(f.success)
        assertEquals("Ghost", f.peerName)
    }

    // ------------------------------------------------------------------ who may send

    @Test
    fun unpairedSendersAreRefusedByDefault() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        a.node.visibility = Visibility.EVERYONE // a is willing to offer to strangers...
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val snap = a.awaitSnapshot { s -> s.outgoing?.declined?.any { it.reason == Reasons.NOT_PAIRED } == true } // ...but b is not
        assertEquals(offerId, snap.outgoing!!.offerId)
        assertTrue(b.eventsOf<NodeEvent.OfferArrived>().isEmpty())
    }

    @Test
    fun aPairedOnlySenderDoesNotOfferToStrangers() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        b.node.visibility = Visibility.EVERYONE
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        a.awaitSnapshot { s -> s.outgoing?.declined?.singleOrNull()?.reason == Reasons.NOT_PAIRED }
        delay(300)
        assertTrue(b.eventsOf<NodeEvent.OfferArrived>().isEmpty())
    }

    @Test
    fun everyoneModeLetsStrangersSend() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        a.node.visibility = Visibility.EVERYONE
        b.node.visibility = Visibility.EVERYONE
        val (sent, received) = sendAndCatch(a, b, listOf(BytesItem("hi.txt", "text/plain", "hello".toByteArray())))
        assertEquals(TransferState.COMPLETED, sent.state)
        assertEquals(TransferState.COMPLETED, received.state)
        assertFalse(received.peer.paired)
    }

    @Test
    fun receivingOffRefusesEvenPairedDevices() = test {
        val (a, b) = pairedPair()
        b.node.visibility = Visibility.RECEIVING_OFF
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        a.awaitSnapshot { s -> s.outgoing?.declined?.singleOrNull()?.reason == Reasons.RECEIVING_OFF }
    }

    @Test
    fun aDeviceThatForgotUsTriggersARepairWarning() = test {
        val (a, b) = pairedPair()
        b.trust.remove(a.deviceId)
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val w = a.awaitEvent<NodeEvent.SecurityWarning>()
        assertEquals(b.deviceId, w.deviceId)
        assertTrue(w.message.contains("Pair"))
    }

    @Test
    fun aKeyThatDoesNotMatchThePairingIsRefused() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        // b believes a's id belongs to some other key: a's real key must be rejected.
        b.trust.add(PairedDevice(a.deviceId, "Alpha", a.deviceId + "0".repeat(48), 1))
        var failed = false
        try {
            a.node.probe(b.endpoint)
        } catch (e: Exception) {
            failed = true
        }
        assertTrue(failed)
        val w = b.awaitEvent<NodeEvent.SecurityWarning>()
        assertEquals(a.deviceId, w.deviceId)
    }

    @Test
    fun aDifferentDeviceAtTheAddressIsRejected() = test {
        val (a, b) = pairedPair()
        val c = node("Charlie")
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(PeerTarget(b.deviceId, "Bravo", listOf(c.endpoint))))
        a.awaitSnapshot { s -> s.outgoing?.declined?.any { it.name == "Bravo" } == true }
        assertTrue(c.eventsOf<NodeEvent.OfferArrived>().isEmpty())
    }

    @Test
    fun unreachableTargetsAreMarkedQuickly() = test {
        val a = node("Alpha")
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(PeerTarget("0123456789abcdef", "Ghost", listOf(PeerEndpoint("127.0.0.1", 1)))))
        a.awaitSnapshot(5_000) { s -> s.outgoing?.declined?.singleOrNull()?.let { it.name == "Ghost" && it.reason == Reasons.CONNECTION_LOST } == true }
    }

    // ------------------------------------------------------------------ transfers

    @Test
    fun everyFileFormatArrivesByteForByte() = test(120_000) {
        val (a, b) = pairedPair()
        val fixtures = Fixtures.all
        val items = fixtures.map { BytesItem(it.name, it.senderMime ?: MimeTypes.mimeForName(it.name) ?: MimeTypes.OCTET_STREAM, it.bytes) }
        val (sent, received) = sendAndCatch(a, b, items, "${items.size} files")
        assertEquals(TransferState.COMPLETED, sent.state, "sender: ${sent.reason}")
        assertEquals(TransferState.COMPLETED, received.state, "receiver: ${received.reason}")
        assertEquals(fixtures.size, received.itemsDone)
        assertEquals(fixtures.size, sent.itemsDone)
        assertEquals(fixtures.sumOf { it.bytes.size.toLong() }, received.bytesDone)
        val byIndex = received.received.associateBy { it.index }
        val problems = ArrayList<String>()
        fixtures.forEachIndexed { i, f ->
            val got = byIndex[i]
            if (got == null) {
                problems.add("${f.name}: missing")
                return@forEachIndexed
            }
            val file = File(got.location)
            if (file.parentFile.canonicalPath != b.dir.canonicalPath) problems.add("${f.name}: saved outside the folder (${file.path})")
            if (!file.readBytes().contentEquals(f.bytes)) problems.add("${f.name}: bytes differ")
            if (got.displayName != f.expectedName) problems.add("${f.name}: name '${got.displayName}' != '${f.expectedName}'")
            if (got.mime != f.expectedMime) problems.add("${f.name}: mime ${got.mime} != ${f.expectedMime}")
            if (got.kind != f.expectedKind) problems.add("${f.name}: kind ${got.kind} != ${f.expectedKind}")
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        assertTrue(b.partialFiles().isEmpty())
        assertEquals(OutgoingState.COMPLETED, a.node.snapshot.value.outgoing!!.state)
    }

    @Test
    fun hugeUnknownSizeAndEmptyItems() = test(180_000) {
        val (a, b) = pairedPair()
        val big = GeneratedItem("video.mp4", 96L * 1024 * 1024 + 7, mime = "video/mp4")
        val stream = GeneratedItem("live-capture.bin", 3L * 1024 * 1024 + 1, reportSize = false)
        val empty = BytesItem("empty.txt", "text/plain", ByteArray(0))
        val exactChunk = GeneratedItem("chunk.bin", 256L * 1024)
        val (sent, received) = sendAndCatch(a, b, listOf(big, stream, empty, exactChunk))
        assertEquals(TransferState.COMPLETED, received.state, received.reason)
        assertEquals(TransferState.COMPLETED, sent.state, sent.reason)
        assertEquals(-1, received.bytesTotal, "one size was unknown")
        val files = received.received.associateBy { it.index }
        assertEquals(big.sha256(), Hex.encode(Sha256.of(File(files.getValue(0).location).readBytes())))
        assertEquals(stream.sha256(), Hex.encode(Sha256.of(File(files.getValue(1).location).readBytes())))
        assertEquals(0L, File(files.getValue(2).location).length())
        assertEquals(256L * 1024, File(files.getValue(3).location).length())
        assertTrue(received.bytesPerSecond > 0)
    }

    @Test
    fun aTransferTooQuickToMeasureLiveStillReportsItsSpeed() = test {
        // Live speed is sampled every half second; this finishes long before the first sample.
        val (a, b) = pairedPair()
        val (sent, received) = sendAndCatch(a, b, listOf(BytesItem("small.bin", "application/octet-stream", ByteArray(20_000) { it.toByte() })))
        assertEquals(TransferState.COMPLETED, received.state)
        assertTrue(received.bytesPerSecond > 0, "receiver speed")
        assertTrue(sent.bytesPerSecond > 0, "sender speed")
        assertEquals(20_000L, received.bytesDone)
    }

    @Test
    fun hundredsOfSmallFilesWithTheSameName() = test(120_000) {
        val (a, b) = pairedPair()
        val items = (0 until 400).map { BytesItem("note.txt", "text/plain", "note $it".toByteArray()) }
        val (_, received) = sendAndCatch(a, b, items)
        assertEquals(TransferState.COMPLETED, received.state)
        val names = b.savedFiles().map { it.name }.toSet()
        assertEquals(400, names.size)
        assertTrue("note.txt" in names && "note (1).txt" in names && "note (399).txt" in names)
        for (r in received.received) assertEquals("note ${r.index}", File(r.location).readText())
    }

    @Test
    fun textAndLinksArriveInline() = test {
        val (a, b) = pairedPair()
        val (_, received) = sendAndCatch(a, b, listOf(TextItem("https://example.com/a?b=c"), TextItem("Meet at 6 🍕\nsecond line")))
        val texts = received.received.sortedBy { it.index }
        assertEquals("https://example.com/a?b=c", texts[0].text)
        assertEquals("Link.txt", texts[0].displayName)
        assertEquals("Meet at 6 🍕\nsecond line", texts[1].text)
        assertEquals("Text.txt", texts[1].displayName)
    }

    @Test
    fun progressIsReportedWhileStreaming() = test(60_000) {
        val (a, b) = pairedPair()
        val slow = GeneratedItem("slow.bin", 8L * 1024 * 1024, delayPerChunkMs = 60)
        val offerId = a.node.grab(listOf(slow), "slow", emptyList(), null, listOf(a.targetOf(b)))
        val offer = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        b.node.claim(offer.offer.localId)
        val mid = b.awaitSnapshot { s -> s.transfers.any { it.direction == Direction.INCOMING && it.bytesDone in 1 until slow.size } }
        val t = mid.transfers.first { it.direction == Direction.INCOMING }
        assertEquals(slow.size, t.bytesTotal)
        assertEquals("slow.bin", t.currentItemName)
        assertEquals(TransferState.ACTIVE, t.state)
        val sending = a.awaitSnapshot { s -> s.outgoing?.state == OutgoingState.TRANSFERRING }
        assertEquals(b.deviceId, sending.outgoing!!.claimedBy!!.deviceId)
        b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
    }

    // ------------------------------------------------------------------ offers and claims

    @Test
    fun theFirstCatchWinsAndTheOthersAreTold() = test(60_000) {
        val a = node("Alpha")
        val receivers = (1..5).map { node("R$it") }
        receivers.forEach { TestNode.pair(a, it) }
        val offerId = a.node.grab(listOf(BytesItem("prize.txt", "text/plain", "prize".toByteArray())), "prize", emptyList(), null, receivers.map { a.targetOf(it) })
        val offers = receivers.map { r -> r.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId } }
        a.awaitSnapshot { s -> s.outgoing?.reached?.size == 5 }
        coroutineScope {
            receivers.zip(offers).map { (r, o) -> async(Dispatchers.IO) { r.node.claim(o.offer.localId) } }.awaitAll()
        }
        val sent = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        assertEquals(TransferState.COMPLETED, sent.transfer.state)
        val winner = receivers.single { r -> r.eventsOf<NodeEvent.TransferFinished>().any { it.transfer.offerId == offerId } }
        assertEquals(winner.deviceId, sent.transfer.peer.deviceId)
        for (loser in receivers - winner) {
            val gone = loser.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }
            assertEquals(Reasons.CLAIMED, gone.reason, "${loser.name} saw ${gone.reason}")
            assertEquals(winner.name, gone.by)
            assertTrue(loser.savedFiles().isEmpty())
        }
        assertEquals(winner.deviceId, a.node.snapshot.value.outgoing!!.claimedBy!!.deviceId)
    }

    /** Two phones side by side both see the hand open; the one it is over sees it larger and wins, though it caught second. */
    @Test
    fun twoPhonesCatchingAtOnceTheOneUnderTheHandWins() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val c = node("Charlie")
        TestNode.pair(a, b)
        TestNode.pair(a, c)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b), a.targetOf(c)))
        val ob = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        val oc = c.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        a.awaitSnapshot { s -> s.outgoing?.reached?.size == 2 }
        assertTrue(c.node.claim(oc.offer.localId, CatchEvidence(null, 0.25f)))
        delay(60)
        assertTrue(b.node.claim(ob.offer.localId, CatchEvidence(null, 0.55f)))
        val sent = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        assertEquals(TransferState.COMPLETED, sent.transfer.state)
        assertEquals(b.deviceId, sent.transfer.peer.deviceId)
        val gone = c.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }
        assertEquals(Reasons.CLAIMED, gone.reason)
        assertEquals(b.name, gone.by)
        assertTrue(c.savedFiles().isEmpty())
    }

    /** The grabbing hand's print travels with the offer; a stranger's hand opening over another phone first loses to it. */
    @Test
    fun theHandThatGrabbedWinsOverAStrangersHand() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val c = node("Charlie")
        TestNode.pair(a, b)
        TestNode.pair(a, c)
        val grabber = HandPrint.decode(HandPrint.of(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0))!!.encode())!!
        val stranger = HandPrint.decode(HandPrint.of(SyntheticHand.observe(SyntheticHand.open(), distanceMm = 4000.0,
            shape = SyntheticHand.HandShape(DoubleArray(12) { if (it % 3 == 0) 1.15 else 0.9 }, DoubleArray(3) { 1.1 }, 0.92)))!!.encode())!!
        assertTrue(grabber.distanceTo(stranger) > 0.06, "${grabber.distanceTo(stranger)}")
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b), a.targetOf(c)), hand = grabber)
        val ob = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        val oc = c.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        assertEquals(grabber, ob.offer.hand, "the print arrived")
        assertEquals(grabber, oc.offer.hand)
        a.awaitSnapshot { s -> s.outgoing?.reached?.size == 2 }
        assertTrue(c.node.claim(oc.offer.localId, CatchEvidence(stranger, 0.4f)))
        delay(40)
        assertTrue(b.node.claim(ob.offer.localId, CatchEvidence(grabber, 0.4f)))
        val sent = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        assertEquals(b.deviceId, sent.transfer.peer.deviceId)
        assertEquals(Reasons.CLAIMED, c.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }.reason)
    }

    /** The grabbing hand's look travels with the offer; a catch in another sleeve, first, loses to the same sleeve. */
    @Test
    fun theSleeveThatGrabbedWinsOverAnotherSleeve() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val c = node("Charlie")
        TestNode.pair(a, b)
        TestNode.pair(a, c)
        fun look(v: Int) = HandLook.decode(java.util.Base64.getEncoder().withoutPadding().encodeToString(ByteArray(6) { if (it % 2 == 0) 0 else v.toByte() }))!!
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b), a.targetOf(c)), look = look(10))
        val ob = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        val oc = c.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        assertEquals(look(10), ob.offer.look, "the look arrived")
        a.awaitSnapshot { s -> s.outgoing?.reached?.size == 2 }
        assertTrue(c.node.claim(oc.offer.localId, CatchEvidence(null, 0.4f, look(250))))
        delay(40)
        assertTrue(b.node.claim(ob.offer.localId, CatchEvidence(null, 0.4f, look(12))))
        val sent = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        assertEquals(b.deviceId, sent.transfer.peer.deviceId)
    }

    /** A grab that reached one phone is given the moment it is caught, with no window to wait for. */
    @Test
    fun aGrabThatReachedOnePhoneIsGivenWithoutWaiting() = test {
        val a = node("Alpha", TestNode.fastConfig().copy(catchWindowMs = 5_000))
        val b = node("Bravo")
        TestNode.pair(a, b)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val ob = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        val started = System.nanoTime()
        assertTrue(b.node.claim(ob.offer.localId, CatchEvidence(null, 0.3f)))
        b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < 4_000, "took $ms ms")
    }

    /** With two phones reached, a single catch waits out the window and then wins. */
    @Test
    fun aLoneCatchAmongSeveralPhonesWinsWhenTheWindowCloses() = test {
        val a = node("Alpha", TestNode.fastConfig().copy(catchWindowMs = 400))
        val b = node("Bravo")
        val c = node("Charlie")
        TestNode.pair(a, b)
        TestNode.pair(a, c)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b), a.targetOf(c)))
        val ob = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        c.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        a.awaitSnapshot { s -> s.outgoing?.reached?.size == 2 }
        val started = System.nanoTime()
        assertTrue(b.node.claim(ob.offer.localId))
        val sent = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 400, "the window was waited out")
        assertEquals(b.deviceId, sent.transfer.peer.deviceId)
        assertEquals(Reasons.CLAIMED, c.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }.reason)
    }

    @Test
    fun anUncaughtGrabExpires() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)), ttlMs = 1_500)
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        a.awaitSnapshot { s -> s.outgoing?.state == OutgoingState.EXPIRED }
        val gone = b.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }
        assertEquals(Reasons.EXPIRED, gone.reason)
        assertTrue(b.node.snapshot.value.incomingOffers.isEmpty())
    }

    @Test
    fun ignoringTellsTheSender() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val o = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        b.node.ignore(o.offer.localId)
        assertEquals(Reasons.IGNORED, b.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }.reason)
        a.awaitSnapshot { s -> s.outgoing?.declined?.any { it.name == "Bravo" && it.reason == Reasons.IGNORED } == true }
        assertEquals(OutgoingState.BROADCASTING, a.node.snapshot.value.outgoing!!.state, "others can still catch it")
    }

    @Test
    fun cancellingAGrabWithdrawsItEverywhere() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        a.node.cancelOffer(offerId)
        assertEquals(Reasons.CANCELLED, b.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }.reason)
        assertEquals(OutgoingState.CANCELLED, a.node.snapshot.value.outgoing!!.state)
    }

    @Test
    fun aNewGrabReplacesTheOldOne() = test {
        val (a, b) = pairedPair()
        val first = a.node.grab(listOf(BytesItem("1.txt", "text/plain", "1".toByteArray())), "one", emptyList(), null, listOf(a.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == first }
        val second = a.node.grab(listOf(BytesItem("2.txt", "text/plain", "2".toByteArray())), "two", emptyList(), null, listOf(a.targetOf(b)))
        assertEquals(Reasons.REPLACED, b.awaitEvent<NodeEvent.OfferGone> { it.offerId == first }.reason)
        val o = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == second }
        assertEquals("two", o.offer.label)
        assertEquals(second, a.node.snapshot.value.outgoing!!.offerId)
    }

    @Test
    fun lateJoinersCanBeAddedOnce() = test {
        val a = node("Alpha")
        val b = node("Bravo")
        val c = node("Charlie")
        TestNode.pair(a, b)
        TestNode.pair(a, c)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        a.node.addTargets(offerId, listOf(a.targetOf(c), a.targetOf(c), a.targetOf(b)))
        c.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        delay(300)
        assertEquals(1, c.eventsOf<NodeEvent.OfferArrived>().size)
        assertEquals(1, b.eventsOf<NodeEvent.OfferArrived>().size)
    }

    // A real phone moving between a router's 2.4 and 5 GHz networks is unreachable for a moment and may
    // come back at another address; a grab in flight must still reach it (found on a Xiaomi, Nov 11).

    @Test
    fun anOfferReachesADeviceThatWasUnreachableWhenTheGrabStarted() = test {
        val (a, b) = pairedPair()
        val gate = TcpProxy(b.endpoint.port).also { proxies.add(it) }
        gate.refusing = true
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null,
            listOf(PeerTarget(b.deviceId, b.name, listOf(gate.endpoint))))
        a.awaitSnapshot(5_000) { s -> s.outgoing?.declined?.any { it.name == b.name && it.reason == Reasons.CONNECTION_LOST } == true }
        gate.refusing = false
        val arrived = b.awaitEvent<NodeEvent.OfferArrived>(8_000) { it.offer.offerId == offerId }
        a.awaitSnapshot(5_000) { s -> s.outgoing?.reached?.any { it.deviceId == b.deviceId } == true && s.outgoing.declined.none { it.name == b.name } }
        assertTrue(b.node.claim(arrived.offer.localId))
        assertEquals(TransferState.COMPLETED, b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer.state)
    }

    @Test
    fun anOfferFollowsADeviceToItsNewAddress() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null,
            listOf(PeerTarget(b.deviceId, b.name, listOf(PeerEndpoint("127.0.0.1", 1)))))
        a.awaitSnapshot(5_000) { s -> s.outgoing?.declined?.any { it.name == b.name } == true }
        // The device turns up again at its new address (a fresh beacon); the grab follows it there.
        a.node.addTargets(offerId, listOf(a.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived>(8_000) { it.offer.offerId == offerId }
        delay(1_500)
        assertEquals(1, b.eventsOf<NodeEvent.OfferArrived>().size, "offered once, not once per address")
    }

    // The Android app ties each connection to the Wi-Fi or Ethernet network that reaches the address, so
    // nothing leaves over mobile data (Nov 12). The node must connect the very socket the route prepared,
    // to the address it returned, and take a refusal like a device it cannot reach: try again later.

    @Test
    fun aConnectionUsesTheSocketAndAddressTheRoutePrepared() = test {
        val prepared = java.util.concurrent.CopyOnWriteArrayList<Pair<String, java.net.Socket>>()
        val route = OutgoingRoute { socket, host, port ->
            prepared.add(host to socket)
            // A name only this route knows: connecting works only if the node uses the address it returns.
            java.net.InetSocketAddress(if (host == "bravo.home.test") "127.0.0.1" else host, port)
        }
        val a = node("Alpha", TestNode.fastConfig().copy(outgoingRoute = route))
        val b = node("Bravo")
        val info = a.node.probe(PeerEndpoint("bravo.home.test", b.endpoint.port))
        assertEquals(b.deviceId, info.deviceId)
        val (host, socket) = prepared.single()
        assertEquals("bravo.home.test", host)
        assertTrue(socket.isConnected, "the socket the route prepared is the one that connected")
    }

    @Test
    fun theInboundFilterSeesBothAddressesAndARefusalClosesTheConnection() = test {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<java.net.InetAddress, java.net.InetAddress>>()
        val refusing = java.util.concurrent.atomic.AtomicBoolean(true)
        val b = node("Bravo", TestNode.fastConfig().copy(inboundFilter = InboundFilter { remote, local -> seen.add(remote to local); !refusing.get() }))
        val a = node("Alpha")
        assertTrue(runCatching { a.node.probe(b.endpoint) }.isFailure, "a refused connection is closed before anything is said")
        val (remote, local) = seen.first()
        assertTrue(remote.isLoopbackAddress && local.isLoopbackAddress, "both addresses are handed over: $remote to $local")
        refusing.set(false)
        assertEquals(b.deviceId, a.node.probe(b.endpoint).deviceId)
    }

    @Test
    fun anOfferTheRouteRefusesIsMadeOnceTheRouteAllowsIt() = test {
        val refusing = java.util.concurrent.atomic.AtomicBoolean(false)
        val refusals = java.util.concurrent.atomic.AtomicInteger()
        val route = OutgoingRoute { socket, host, port ->
            if (refusing.get()) {
                refusals.incrementAndGet()
                throw java.io.IOException("no local network reaches $host")
            }
            OutgoingRoute.SYSTEM.prepare(socket, host, port)
        }
        val a = node("Alpha", TestNode.fastConfig().copy(outgoingRoute = route))
        val b = node("Bravo")
        TestNode.pair(a, b)
        refusing.set(true)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val deadline = System.currentTimeMillis() + 5_000
        while (refusals.get() < 3 && System.currentTimeMillis() < deadline) delay(50)
        assertTrue(refusals.get() >= 3, "asked again while refused (${refusals.get()} times)")
        assertTrue(b.eventsOf<NodeEvent.OfferArrived>().isEmpty(), "nothing reached the device while the route refused")
        refusing.set(false)
        val arrived = b.awaitEvent<NodeEvent.OfferArrived>(8_000) { it.offer.offerId == offerId }
        assertTrue(b.node.claim(arrived.offer.localId))
        assertEquals(TransferState.COMPLETED, b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer.state)
    }

    @Test
    fun aBrokenOfferConnectionIsOfferedAgainAndShownOnce() = test {
        val (a, b) = pairedPair()
        val link = TcpProxy(b.endpoint.port).also { proxies.add(it) }
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null,
            listOf(PeerTarget(b.deviceId, b.name, listOf(link.endpoint))))
        val first = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        // The sender loses the connection; the receiver is never told and keeps waiting on it.
        link.cutClientSides()
        val deadline = System.currentTimeMillis() + 8_000
        while (link.accepted.get() < 2 && System.currentTimeMillis() < deadline) delay(50)
        assertTrue(link.accepted.get() >= 2, "the grab is offered again over a new connection")
        delay(1_000)
        val shown = b.node.snapshot.value.incomingOffers
        assertEquals(1, shown.size, "one offer on screen, not one per connection")
        assertEquals(first.offer.localId, shown.single().localId, "the same offer stays put on screen")
        assertTrue(b.eventsOf<NodeEvent.OfferGone>().none { it.offerId == offerId }, "it never disappeared")
        assertTrue(b.node.claim(first.offer.localId))
        assertEquals(TransferState.COMPLETED, b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer.state)
        assertEquals(TransferState.COMPLETED, a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer.state)
    }

    @Test
    fun anIgnoredOfferIsNotOfferedAgain() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        val o = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        b.node.ignore(o.offer.localId)
        b.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }
        delay(3_000)
        assertEquals(1, b.eventsOf<NodeEvent.OfferArrived>().size, "a person's answer is final for that grab")
    }

    @Test
    fun offeringStopsWhenTheGrabEnds() = test {
        val (a, b) = pairedPair()
        val gate = TcpProxy(b.endpoint.port).also { proxies.add(it) }
        gate.refusing = true
        a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null,
            listOf(PeerTarget(b.deviceId, b.name, listOf(gate.endpoint))), ttlMs = 3_000)
        a.awaitSnapshot(10_000) { s -> s.outgoing?.state == OutgoingState.EXPIRED }
        val tries = gate.accepted.get()
        assertTrue(tries >= 2, "it kept trying while the grab lasted ($tries attempts)")
        delay(3_000)
        assertEquals(tries, gate.accepted.get(), "and stopped when it expired")
    }

    @Test
    fun claimLatestCatchesTheNewestOffer() = test {
        val a = node("Alpha")
        val c = node("Charlie")
        val b = node("Bravo")
        TestNode.pair(a, b)
        TestNode.pair(c, b)
        val fromA = a.node.grab(listOf(BytesItem("a.txt", "text/plain", "a".toByteArray())), "a", emptyList(), null, listOf(a.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == fromA }
        delay(50)
        val fromC = c.node.grab(listOf(BytesItem("c.txt", "text/plain", "c".toByteArray())), "c", emptyList(), null, listOf(c.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == fromC }
        assertTrue(b.node.claimLatest())
        val done = b.awaitEvent<NodeEvent.TransferFinished>()
        assertEquals(fromC, done.transfer.offerId)
    }

    @Test
    fun extraOffersBeyondTheLimitAreRefused() = test {
        val b = node("Bravo", TestNode.fastConfig().copy(maxIncomingOffers = 1))
        val a1 = node("A1")
        val a2 = node("A2")
        TestNode.pair(a1, b)
        TestNode.pair(a2, b)
        val o1 = a1.node.grab(listOf(BytesItem("1", "text/plain", "1".toByteArray())), "1", emptyList(), null, listOf(a1.targetOf(b)))
        b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == o1 }
        a2.node.grab(listOf(BytesItem("2", "text/plain", "2".toByteArray())), "2", emptyList(), null, listOf(a2.targetOf(b)))
        a2.awaitSnapshot { s -> s.outgoing?.declined?.singleOrNull()?.reason == Reasons.BUSY }
    }

    // ------------------------------------------------------------------ failures

    @Test
    fun theReceiverCanCancelMidTransfer() = test {
        val (a, b) = pairedPair()
        val slow = GeneratedItem("slow.bin", 32L * 1024 * 1024, delayPerChunkMs = 30)
        val offerId = a.node.grab(listOf(BytesItem("first.txt", "text/plain", "first".toByteArray()), slow), "two", emptyList(), null, listOf(a.targetOf(b)))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        val active = b.awaitSnapshot { s -> s.transfers.any { it.bytesDone > 300_000 } }.transfers.first()
        b.node.cancelTransfer(active.transferId)
        val rx = b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer
        val tx = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer
        assertEquals(TransferState.CANCELLED, rx.state)
        assertEquals(Reasons.USER, rx.reason)
        assertEquals(TransferState.CANCELLED, tx.state, "sender saw ${tx.reason}")
        assertEquals(Reasons.USER, tx.reason)
        assertFalse(rx.canRetry)
        assertEquals(listOf("first.txt"), b.savedFiles().map { it.name }, "finished items are kept, the partial one is not")
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun theSenderCanCancelMidTransfer() = test {
        val (a, b) = pairedPair()
        val slow = GeneratedItem("slow.bin", 32L * 1024 * 1024, delayPerChunkMs = 30)
        val offerId = a.node.grab(listOf(slow), "slow", emptyList(), null, listOf(a.targetOf(b)))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        b.awaitSnapshot { s -> s.transfers.any { it.bytesDone > 300_000 } }
        a.node.cancelOffer(offerId)
        val rx = b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer
        val tx = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer
        assertEquals(TransferState.CANCELLED, rx.state, "receiver saw ${rx.reason}")
        assertEquals(TransferState.CANCELLED, tx.state)
        assertTrue(b.savedFiles().isEmpty())
        assertTrue(b.partialFiles().isEmpty())
        assertEquals(OutgoingState.CANCELLED, a.node.snapshot.value.outgoing!!.state)
    }

    @Test
    fun aDroppedConnectionResumesWithoutResendingFinishedItems() = test(90_000) {
        val (a, b) = pairedPair()
        val proxy = TcpProxy(b.node.port).also { proxies.add(it) }
        val slow = GeneratedItem("movie.mp4", 24L * 1024 * 1024, delayPerChunkMs = 25, mime = "video/mp4")
        val items = listOf(BytesItem("one.txt", "text/plain", "one".toByteArray()), BytesItem("two.txt", "text/plain", "two".toByteArray()), slow)
        val offerId = a.node.grab(items, "3 files", emptyList(), null, listOf(PeerTarget(b.deviceId, "Bravo", listOf(proxy.endpoint))))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        b.awaitSnapshot { s -> s.transfers.any { it.itemsDone == 2 && it.bytesDone > 500_000 } }
        proxy.cutAll() // Wi-Fi drops
        val failed = b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer
        assertEquals(TransferState.FAILED, failed.state)
        assertTrue(failed.canRetry, "receiver can resume: ${failed.reason}")
        a.awaitSnapshot { s -> s.outgoing?.state == OutgoingState.FAILED && s.outgoing?.retryDeadlineMs != null }
        assertTrue(b.partialFiles().isEmpty())

        assertTrue(b.node.retry(failed.transferId))
        val resumed = b.awaitSnapshot(60_000) { s -> s.transfers.any { it.transferId == failed.transferId && it.state == TransferState.COMPLETED } }
            .transfers.first { it.transferId == failed.transferId }
        assertEquals(3, resumed.itemsDone)
        assertEquals(listOf("movie.mp4", "one.txt", "two.txt"), b.savedFiles().map { it.name }, "no duplicates of the finished items")
        assertEquals(slow.sha256(), Hex.encode(Sha256.of(File(b.dir, "movie.mp4").readBytes())))
        assertEquals(slow.size, resumed.bytesDone, "only the unfinished item was sent again")
        val second = a.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId && it.transfer.state == TransferState.COMPLETED }.transfer
        assertEquals(1, second.itemsDone)
        assertEquals(OutgoingState.COMPLETED, a.node.snapshot.value.outgoing!!.state)
        assertFalse(b.node.retry(failed.transferId), "nothing left to retry")
    }

    @Test
    fun aStalledLinkTimesOutOnBothSides() = test(60_000) {
        val cfg = TestNode.fastConfig(ioTimeoutMs = 1_500)
        val a = node("Alpha", cfg)
        val b = node("Bravo", cfg)
        TestNode.pair(a, b)
        val proxy = TcpProxy(b.node.port).also { proxies.add(it) }
        val big = GeneratedItem("big.bin", 64L * 1024 * 1024, delayPerChunkMs = 5)
        val offerId = a.node.grab(listOf(big), "big", emptyList(), null, listOf(PeerTarget(b.deviceId, "Bravo", listOf(proxy.endpoint))))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        b.awaitSnapshot { s -> s.transfers.any { it.bytesDone > 0 } }
        proxy.paused = true
        val rx = b.awaitEvent<NodeEvent.TransferFinished>(20_000) { it.transfer.offerId == offerId }.transfer
        val tx = a.awaitEvent<NodeEvent.TransferFinished>(20_000) { it.transfer.offerId == offerId }.transfer
        assertEquals(TransferState.FAILED, rx.state)
        assertEquals(TransferState.FAILED, tx.state)
        assertTrue(rx.reason == Reasons.TIMEOUT || rx.reason == Reasons.CONNECTION_LOST, rx.reason)
        assertTrue(rx.canRetry)
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun brokenSourcesSkipOnlyThemselves() = test {
        val (a, b) = pairedPair()
        val items = listOf(
            BytesItem("good1.txt", "text/plain", "good one".toByteArray()),
            GeneratedItem("revoked.jpg", 10_000, failOnOpen = true),
            GeneratedItem("ejected.bin", 2_000_000, failAfterBytes = 600_000),
            BytesItem("good2.txt", "text/plain", "good two".toByteArray()),
        )
        val (sent, received) = sendAndCatch(a, b, items)
        assertEquals(TransferState.PARTIAL, received.state)
        assertEquals(2, received.itemsDone)
        assertEquals(2, received.itemsFailed)
        assertEquals(TransferState.PARTIAL, sent.state)
        assertEquals(listOf("good1.txt", "good2.txt"), b.savedFiles().map { it.name })
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun notEnoughSpaceIsCaughtBeforeClaiming() = test {
        val a = node("Alpha")
        val b = node("Bravo", sink = { LimitedSink(DirectorySink(it), 1_000) })
        TestNode.pair(a, b)
        val offerId = a.node.grab(listOf(GeneratedItem("big.bin", 2_000_000)), "big", emptyList(), null, listOf(a.targetOf(b)))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        assertEquals(Reasons.STORAGE_FULL, b.awaitEvent<NodeEvent.OfferGone> { it.offerId == offerId }.reason)
        a.awaitSnapshot { s -> s.outgoing?.declined?.any { it.reason == Reasons.STORAGE_FULL } == true }
        assertTrue(b.eventsOf<NodeEvent.TransferStarted>().isEmpty())
    }

    @Test
    fun runningOutOfSpaceMidwayStopsBothSides() = test {
        val a = node("Alpha")
        val b = node("Bravo", sink = { FailingSink(DirectorySink(it), 500_000) })
        TestNode.pair(a, b)
        val (sent, received) = sendAndCatch(a, b, listOf(GeneratedItem("big.bin", 4_000_000)))
        assertEquals(TransferState.FAILED, received.state)
        assertEquals(Reasons.STORAGE_FULL, received.reason)
        assertFalse(received.canRetry)
        assertEquals(TransferState.CANCELLED, sent.state, "sender saw ${sent.reason}")
        assertEquals(Reasons.STORAGE_FULL, sent.reason)
        assertTrue(b.savedFiles().isEmpty())
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun stoppingANodeMidTransferDoesNotHang() = test {
        val (a, b) = pairedPair()
        val offerId = a.node.grab(listOf(GeneratedItem("slow.bin", 64L * 1024 * 1024, delayPerChunkMs = 30)), "slow", emptyList(), null, listOf(a.targetOf(b)))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        b.awaitSnapshot { s -> s.transfers.any { it.bytesDone > 0 } }
        b.node.stop()
        val tx = a.awaitEvent<NodeEvent.TransferFinished>(20_000) { it.transfer.offerId == offerId }.transfer
        assertEquals(TransferState.FAILED, tx.state)
        assertFalse(b.node.isRunning)
    }

    @Test
    fun finishedEntriesCanBeDismissed() = test {
        val (a, b) = pairedPair()
        val (sent, received) = sendAndCatch(a, b, listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())))
        a.node.dismissOutgoing(sent.offerId)
        assertNull(a.node.snapshot.value.outgoing)
        b.node.dismissTransfer(received.transferId)
        assertTrue(b.node.snapshot.value.transfers.none { it.transferId == received.transferId })
    }

    @Test
    fun grabValidatesItsInput() {
        val a = node("Alpha")
        var threw = false
        try {
            a.node.grab(emptyList(), "", emptyList(), null, emptyList())
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun thumbnailsTravelWithTheOffer() = test {
        val (a, b) = pairedPair()
        val thumb = Fixtures.image("jpg")
        val offerId = a.node.grab(listOf(BytesItem("p.jpg", "image/jpeg", thumb)), "p.jpg", listOf(app.grabdrop.core.files.FileKind.IMAGE), thumb, listOf(a.targetOf(b)))
        val o = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer
        assertContentEquals(thumb, o.thumbnail)
        assertEquals(listOf(app.grabdrop.core.files.FileKind.IMAGE), o.kinds)
        assertEquals("p.jpg", o.label)
        assertEquals(1, o.itemCount)
        assertEquals(thumb.size.toLong(), o.totalBytes)
    }
}
