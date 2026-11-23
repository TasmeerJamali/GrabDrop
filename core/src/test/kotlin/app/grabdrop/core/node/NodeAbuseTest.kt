package app.grabdrop.core.node

import app.grabdrop.core.protocol.FrameType
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.protocol.Msg
import app.grabdrop.core.protocol.Purpose
import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.security.Sas
import app.grabdrop.core.testutil.RawPeer
import app.grabdrop.core.testutil.TestIdentities
import app.grabdrop.core.testutil.TestNode
import app.grabdrop.core.transfer.BytesItem
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A node must survive and stay correct when the other side is broken or hostile. */
class NodeAbuseTest {
    private val nodes = ArrayList<TestNode>()
    private val raws = ArrayList<RawPeer>()

    private fun node(name: String, config: NodeConfig = TestNode.fastConfig()) = TestNode(name, config).start().also { nodes.add(it) }
    private fun raw(): RawPeer = RawPeer().also { raws.add(it) }

    @AfterTest
    fun cleanup() {
        raws.forEach { it.close() }
        nodes.forEach { it.close() }
    }

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(60_000) { block() } }

    /** Reads until the node hangs up (it may send a TLS alert first); returns how long that took. */
    private fun msUntilClosed(s: Socket): Long {
        val start = System.currentTimeMillis()
        s.soTimeout = 8_000
        try {
            while (s.getInputStream().read() >= 0) {
                // TLS alert bytes before the close.
            }
        } catch (e: java.net.SocketTimeoutException) {
            return Long.MAX_VALUE
        } catch (e: Exception) {
            // A reset counts as closed.
        }
        return System.currentTimeMillis() - start
    }

    /** The node still answers a normal device afterwards. */
    private suspend fun assertHealthy(target: TestNode) {
        val probe = node("Prober-${System.nanoTime()}")
        assertEquals(target.deviceId, probe.node.probe(target.endpoint).deviceId)
    }

    /** Breaking its own commitment is exactly what a man in the middle would need to do: it is stopped and reported. */
    @Test
    fun aPairingRevealThatDoesNotMatchItsCommitmentIsRefused() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PAIR)
        r.expect<Msg.Hello>()
        r.send(Msg.PairCommit(Sas.commitment(r.identity.spkiSha256, b.identity.spkiSha256, ByteArray(32) { 1 })))
        r.expect<Msg.PairNonce>()
        r.send(Msg.PairReveal(ByteArray(32) { 2 }))
        assertEquals(Reasons.IDENTITY, r.expect<Msg.Error>().code)
        val finished = b.awaitEvent<NodeEvent.PairingFinished>()
        assertFalse(finished.success)
        assertEquals(Reasons.IDENTITY, finished.reason)
        assertTrue(b.eventsOf<NodeEvent.SecurityWarning>().isNotEmpty(), "the person is told")
        assertTrue(b.eventsOf<NodeEvent.PairingRequested>().isEmpty(), "no code was ever shown")
        assertTrue(b.trust.all().isEmpty())
        assertHealthy(b)
    }

    @Test
    fun aPairingPeerThatSkipsTheExchangeIsRefused() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PAIR)
        r.expect<Msg.Hello>()
        r.send(Msg.PairDecision(true))
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>().success)
        assertTrue(b.eventsOf<NodeEvent.PairingRequested>().isEmpty())
        assertTrue(b.trust.all().isEmpty())
        assertHealthy(b)
    }

    @Test
    fun aSilentPairingPeerTimesOutAndFreesThePairingSlot() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PAIR)
        r.expect<Msg.Hello>()
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>(15_000).success)
        assertTrue(b.eventsOf<NodeEvent.PairingRequested>().isEmpty())
        // The slot is free again: Bravo pairs straight afterwards. (Bravo starts it, because every
        // test device shares 127.0.0.1 and that address now has to wait before asking Bravo again.)
        val a = node("Alpha")
        b.node.pair(b.targetOf(a))
        val pa = a.awaitEvent<NodeEvent.PairingRequested>().pairing
        val pb = b.awaitEvent<NodeEvent.PairingRequested>().pairing
        assertEquals(pa.code, pb.code)
        a.node.answerPairing(pa.sessionId, true)
        b.node.answerPairing(pb.sessionId, true)
        assertTrue(a.awaitEvent<NodeEvent.PairingFinished>().success)
    }

    /** Anyone on the network can ask to pair; leaving that unanswered must not stop this phone pairing. */
    @Test
    fun anUnansweredRequestFromAStrangerDoesNotBlockPairing() = test {
        val b = node("Bravo")
        val c = node("Charlie")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PAIR)
        r.expect<Msg.Hello>()
        val nonce = ByteArray(32) { 5 }
        r.send(Msg.PairCommit(Sas.commitment(r.identity.spkiSha256, b.identity.spkiSha256, nonce)))
        r.expect<Msg.PairNonce>()
        r.send(Msg.PairReveal(nonce))
        b.awaitEvent<NodeEvent.PairingRequested> { it.pairing.peer.name == "raw peer" }
        // The stranger just waits. The person holding Bravo pairs with Charlie anyway.
        assertNotNull(b.node.pair(b.targetOf(c)))
        val pb = b.awaitEvent<NodeEvent.PairingRequested> { it.pairing.peer.name == "Charlie" }.pairing
        val pc = c.awaitEvent<NodeEvent.PairingRequested>().pairing
        assertEquals(pb.code, pc.code)
        b.node.answerPairing(pb.sessionId, true)
        c.node.answerPairing(pc.sessionId, true)
        assertTrue(b.awaitEvent<NodeEvent.PairingFinished> { it.peerName == "Charlie" }.success)
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished> { it.peerName == "raw peer" }.success)
        assertTrue(b.trust.isPaired(c.deviceId))
        assertFalse(b.trust.isPaired(r.identity.deviceId))
    }

    @Test
    fun aRefusedRequesterMustWaitBeforeAskingAgain() = test {
        val b = node("Bravo", TestNode.fastConfig().copy(pairingCooldownMs = 1_500))
        val nonce = ByteArray(32) { 7 }
        val first = raw().connect(b.endpoint)
        first.hello(Purpose.PAIR)
        first.expect<Msg.Hello>()
        first.send(Msg.PairCommit(Sas.commitment(first.identity.spkiSha256, b.identity.spkiSha256, nonce)))
        first.expect<Msg.PairNonce>()
        first.send(Msg.PairReveal(nonce))
        val asked = b.awaitEvent<NodeEvent.PairingRequested>().pairing
        b.node.answerPairing(asked.sessionId, false)
        assertFalse(b.awaitEvent<NodeEvent.PairingFinished>().success)
        // Straight back, even with a new key: refused without bothering anyone.
        val again = RawPeer(TestIdentities.ec("raw-again")).also { raws.add(it) }.connect(b.endpoint)
        again.hello(Purpose.PAIR)
        again.expect<Msg.Hello>()
        assertEquals(Reasons.BUSY, again.expect<Msg.Error>().code)
        assertEquals(1, b.eventsOf<NodeEvent.PairingRequested>().size)
        // After the wait, a request is heard again.
        delay(1_700)
        val later = raw().connect(b.endpoint)
        later.hello(Purpose.PAIR)
        later.expect<Msg.Hello>()
        later.send(Msg.PairCommit(Sas.commitment(later.identity.spkiSha256, b.identity.spkiSha256, nonce)))
        assertEquals(32, later.expect<Msg.PairNonce>().nonce.size)
    }

    @Test
    fun oneAddressCannotTakeEveryConnection() = test {
        val b = node("Bravo", TestNode.fastConfig().copy(maxConnectionsPerAddress = 3))
        // Half-open: TCP only, never a TLS handshake. They still count.
        val held = (1..3).map { Socket(InetAddress.getLoopbackAddress(), b.node.port) }
        delay(300)
        val extra = Socket(InetAddress.getLoopbackAddress(), b.node.port)
        val took = msUntilClosed(extra)
        assertTrue(took < 2_000, "a fourth connection from the same address is refused at once (took $took ms)")
        held.forEach { it.close() }
        delay(300)
        assertHealthy(b)
    }

    @Test
    fun aHelloWithSomeoneElsesIdIsRefused() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PROBE, deviceId = "0123456789abcdef")
        val err = r.expect<Msg.Error>()
        assertEquals(Reasons.IDENTITY, err.code)
        assertTrue(r.closedByPeer())
        assertHealthy(b)
    }

    @Test
    fun anUnknownProtocolVersionIsRefused() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.PROBE, protocol = 99)
        assertEquals(Reasons.VERSION, r.expect<Msg.Error>().code)
        assertTrue(r.closedByPeer())
    }

    @Test
    fun plainTcpGarbageIsDropped() = test {
        val b = node("Bravo")
        Socket(InetAddress.getLoopbackAddress(), b.node.port).use { s ->
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertTrue(msUntilClosed(s) < 5_000)
        }
        assertHealthy(b)
    }

    @Test
    fun oversizedFramesCloseTheConnectionWithoutAllocating() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.sendRaw(byteArrayOf(FrameType.CONTROL.toByte(), 0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()))
        assertTrue(r.closedByPeer())
        assertHealthy(b)
    }

    @Test
    fun malformedJsonClosesTheConnection() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        val junk = "{\"t\":\"hello\",,,}".toByteArray()
        r.sendRaw(byteArrayOf(FrameType.CONTROL.toByte(), 0, 0, 0, junk.size.toByte()) + junk)
        assertTrue(r.closedByPeer())
        assertHealthy(b)
    }

    @Test
    fun dataBeforeHelloClosesTheConnection() = test {
        val b = node("Bravo")
        val r = raw().connect(b.endpoint)
        r.sendData(ByteArray(100))
        assertTrue(r.closedByPeer())
    }

    @Test
    fun claimingAnOfferYouWereNeverGivenIsDenied() = test {
        val a = node("Alpha")
        val r = raw().connect(a.endpoint)
        r.hello(Purpose.CLAIM)
        r.expect<Msg.Hello>()
        r.send(Msg.Claim("not-a-real-offer", emptyList()))
        val d = r.expect<Msg.Denied>()
        assertEquals(Reasons.UNKNOWN_OFFER, d.reason)
    }

    @Test
    fun aClaimOnAFreshConnectionCannotStealALiveGrab() = test {
        val (a, b) = Pair(node("Alpha"), node("Bravo"))
        TestNode.pair(a, b)
        val offerId = a.node.grab(listOf(BytesItem("secret.txt", "text/plain", "secret".toByteArray())), "s", emptyList(), null, listOf(a.targetOf(b)))
        val offer = b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }
        // An attacker who somehow learned the id tries to claim it on its own connection.
        val r = raw().connect(a.endpoint)
        r.hello(Purpose.CLAIM)
        r.expect<Msg.Hello>()
        r.send(Msg.Claim(offerId, emptyList()))
        assertEquals(Reasons.UNKNOWN_OFFER, r.expect<Msg.Denied>().reason, "a live grab is not even acknowledged")
        assertEquals(OutgoingState.BROADCASTING, a.node.snapshot.value.outgoing!!.state)
        // The device it was offered to can still catch it.
        b.node.claim(offer.offer.localId)
        assertEquals(TransferState.COMPLETED, b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }.transfer.state)
    }

    @Test
    fun onlyTheOriginalWinnerMayResume() = test {
        val (a, b) = Pair(node("Alpha"), node("Bravo"))
        TestNode.pair(a, b)
        val offerId = a.node.grab(listOf(BytesItem("x.txt", "text/plain", "x".toByteArray())), "x", emptyList(), null, listOf(a.targetOf(b)))
        b.node.claim(b.awaitEvent<NodeEvent.OfferArrived> { it.offer.offerId == offerId }.offer.localId)
        b.awaitEvent<NodeEvent.TransferFinished> { it.transfer.offerId == offerId }
        val r = raw().connect(a.endpoint)
        r.hello(Purpose.CLAIM)
        r.expect<Msg.Hello>()
        r.send(Msg.Claim(offerId, emptyList()))
        assertEquals(Reasons.CLAIMED, r.expect<Msg.Denied>().reason)
    }

    private suspend fun maliciousSender(b: TestNode, send: (RawPeer) -> Unit): TransferView {
        b.node.visibility = Visibility.EVERYONE
        val r = raw().connect(b.endpoint)
        r.hello(Purpose.OFFER)
        r.expect<Msg.Hello>()
        r.send(Msg.Offer("evil-offer-1", 2, 20, listOf("text"), "free stuff", null, 10_000))
        assertTrue(r.expect<Msg.OfferAck>().accepted)
        val arrived = b.awaitEvent<NodeEvent.OfferArrived>()
        b.node.claim(arrived.offer.localId)
        r.expect<Msg.Claim>()
        r.send(Msg.Granted("evil-offer-1", 2, 20))
        send(r)
        return b.awaitEvent<NodeEvent.TransferFinished>().transfer
    }

    @Test
    fun tamperedContentIsRejected() = test {
        val b = node("Bravo")
        val result = maliciousSender(b) { r ->
            val data = "genuine bytes".toByteArray()
            r.send(Msg.FileStart(ItemMeta(0, "doc.txt", "text/plain", data.size.toLong(), false)))
            r.sendData(data)
            r.send(Msg.FileEnd(0, data.size.toLong(), Hex.encode(Sha256.of("different".toByteArray()))))
            assertEquals(Msg.FileResult(0, false, Reasons.CHECKSUM), r.read())
            r.send(Msg.FileStart(ItemMeta(1, "short.txt", "text/plain", 5, false)))
            r.sendData("12345".toByteArray())
            r.send(Msg.FileEnd(1, 6, Hex.encode(Sha256.of("12345".toByteArray()))))
            assertEquals(Msg.FileResult(1, false, Reasons.SIZE_MISMATCH), r.read())
            r.send(Msg.Done("evil-offer-1"))
            assertEquals(Msg.DoneAck(emptyList()), r.read())
        }
        assertEquals(TransferState.FAILED, result.state)
        assertEquals(2, result.itemsFailed)
        assertTrue(b.savedFiles().isEmpty())
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun pathTraversalNamesStayInsideTheFolder() = test {
        val b = node("Bravo")
        val result = maliciousSender(b) { r ->
            val data = "#!/bin/sh\necho owned\n".toByteArray()
            for ((i, name) in listOf("../../../../tmp/evil.sh", "..\\..\\Windows\\evil.bat").withIndex()) {
                r.send(Msg.FileStart(ItemMeta(i, name, "text/plain", data.size.toLong(), false)))
                r.sendData(data)
                r.send(Msg.FileEnd(i, data.size.toLong(), Hex.encode(Sha256.of(data))))
                assertEquals(Msg.FileResult(i, true, null), r.read())
            }
            r.send(Msg.Done("evil-offer-1"))
            r.read()
        }
        assertEquals(TransferState.COMPLETED, result.state)
        assertEquals(listOf("evil.bat", "evil.sh"), b.savedFiles().map { it.name })
        for (item in result.received) assertEquals(b.dir.canonicalPath, File(item.location).parentFile.canonicalPath)
    }

    @Test
    fun outOfRangeOrRepeatedItemsAbortTheTransfer() = test {
        val b = node("Bravo")
        val result = maliciousSender(b) { r ->
            r.send(Msg.FileStart(ItemMeta(0, "a.txt", "text/plain", 1, false)))
            r.sendData("a".toByteArray())
            r.send(Msg.FileEnd(0, 1, Hex.encode(Sha256.of("a".toByteArray()))))
            r.read()
            r.send(Msg.FileStart(ItemMeta(0, "again.txt", "text/plain", 1, false)))
            assertTrue(r.closedByPeer())
        }
        assertEquals(TransferState.FAILED, result.state)
        assertEquals(Reasons.PROTOCOL, result.reason)
        assertEquals(listOf("a.txt"), b.savedFiles().map { it.name })
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun dataOutsideAFileIsAProtocolError() = test {
        val b = node("Bravo")
        val result = maliciousSender(b) { r ->
            r.sendData(ByteArray(10))
            assertTrue(r.closedByPeer())
        }
        assertEquals(Reasons.PROTOCOL, result.reason)
    }

    @Test
    fun aSenderThatVanishesMidFileLeavesNoPartialFile() = test {
        val b = node("Bravo")
        val result = maliciousSender(b) { r ->
            r.send(Msg.FileStart(ItemMeta(0, "big.bin", "application/octet-stream", 1_000_000, false)))
            r.sendData(ByteArray(100_000))
            r.close()
        }
        assertEquals(TransferState.FAILED, result.state)
        assertFalse(result.canRetry, "this sender advertised no port to reconnect to")
        assertTrue(b.savedFiles().isEmpty())
        assertTrue(b.partialFiles().isEmpty())
    }

    @Test
    fun slowlorisConnectionsAreCutAtTheHandshakeTimeout() = test {
        val b = node("Bravo", TestNode.fastConfig().copy(handshakeTimeoutMs = 800))
        val idle = Socket(InetAddress.getLoopbackAddress(), b.node.port)
        val took = msUntilClosed(idle)
        assertTrue(took < 4_000, "an idle socket must not be held open (took $took ms)")
        idle.close()
        assertHealthy(b)
    }

    @Test
    fun aConnectionFloodIsCappedAndRecovers() = test {
        val b = node("Bravo", TestNode.fastConfig().copy(maxConnections = 4, handshakeTimeoutMs = 2_000))
        val flood = (1..12).map { Socket(InetAddress.getLoopbackAddress(), b.node.port) }
        delay(500)
        flood.forEach { it.close() }
        delay(300)
        assertHealthy(b)
    }

    @Test
    fun anOfferWithoutAHelloFirstIsRejected() = test {
        val b = node("Bravo")
        b.node.visibility = Visibility.EVERYONE
        val r = raw().connect(b.endpoint)
        r.send(Msg.Offer("x", 1, 1, emptyList(), "x", null, 5_000))
        assertTrue(r.closedByPeer())
        assertFalse(b.eventsOf<NodeEvent.OfferArrived>().isNotEmpty())
    }
}
