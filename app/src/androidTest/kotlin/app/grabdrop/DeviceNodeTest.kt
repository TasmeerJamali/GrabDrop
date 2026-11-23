package app.grabdrop

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.node.GrabDropNode
import app.grabdrop.core.node.NodeConfig
import app.grabdrop.core.node.NodeEvent
import app.grabdrop.core.node.PeerTarget
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.security.NodeIdentity
import app.grabdrop.core.transfer.BytesItem
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.TextItem
import app.grabdrop.core.trust.PairedDevice
import app.grabdrop.core.trust.TrustStore
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import app.grabdrop.identity.KeystoreIdentity
import java.io.File
import java.net.InetAddress
import java.util.Collections
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two GrabDrop nodes inside the phone, each with its own key in the Android Keystore, talking
 * over real TLS on the loopback interface. This is the part desktop tests cannot cover: TLS
 * signing through the Keystore, with Android's own TLS stack on both ends.
 */
@RunWith(AndroidJUnit4::class)
class DeviceNodeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val devices = ArrayList<Device>()

    private class Device(val name: String, val identity: NodeIdentity, val trust: TrustStore, val node: GrabDropNode, val dir: File, val events: MutableList<NodeEvent>) {
        val target get() = PeerTarget(node.deviceId, name, listOf(PeerEndpoint("127.0.0.1", node.port)))

        suspend inline fun <reified E : NodeEvent> await(timeoutMs: Long = 20_000, crossinline predicate: (E) -> Boolean = { true }): E =
            withTimeout(timeoutMs) {
                while (true) {
                    val found = synchronized(events) { events.filterIsInstance<E>().firstOrNull { predicate(it) } }
                    if (found != null) return@withTimeout found
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE")
                throw IllegalStateException()
            }
    }

    private fun device(name: String, alias: String): Device {
        val identity = KeystoreIdentity.loadOrCreate(alias)
        val trust = TrustStore()
        val dir = File(context.cacheDir, "node-test-${UUID.randomUUID()}").apply { mkdirs() }
        val events: MutableList<NodeEvent> = Collections.synchronizedList(ArrayList())
        // Not InetAddress.getLoopbackAddress(): on Android that is ::1, while peers dial 127.0.0.1.
        val config = NodeConfig(preferredPort = 0, bindAddress = InetAddress.getByName("127.0.0.1"), storageMarginBytes = 0, progressIntervalMs = 50)
        val node = GrabDropNode(identity, trust, DirectorySink(dir), scope, { name }, config)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { node.events.collect { events.add(it) } }
        node.start()
        return Device(name, identity, trust, node, dir, events).also { devices.add(it) }
    }

    @After
    fun tearDown() {
        for (d in devices) {
            d.node.stop()
            d.dir.deleteRecursively()
        }
        scope.cancel()
        KeystoreIdentity.delete(ALIAS_A)
        KeystoreIdentity.delete(ALIAS_B)
    }

    @Test
    fun theKeyStaysInTheKeystoreAndTheIdentityIsStable() {
        val first = KeystoreIdentity.loadOrCreate(ALIAS_A)
        assertNull("the private key cannot be exported", first.privateKey.encoded)
        val again = KeystoreIdentity.loadOrCreate(ALIAS_A)
        assertEquals(first.deviceId, again.deviceId)
        assertEquals(16, first.deviceId.length)
        KeystoreIdentity.delete(ALIAS_A)
        assertTrue("a new key means a new identity", KeystoreIdentity.loadOrCreate(ALIAS_A).deviceId != first.deviceId)
    }

    @Test
    fun twoPhonesPairWhenBothConfirmTheSameCode() = runBlocking {
        val a = device("Phone A", ALIAS_A)
        val b = device("Phone B", ALIAS_B)
        val session = a.node.pair(b.target)!!
        val askA = a.await<NodeEvent.PairingRequested>()
        val askB = b.await<NodeEvent.PairingRequested>()
        assertEquals("both screens show the same code", askA.pairing.code, askB.pairing.code)
        assertEquals(6, askA.pairing.code.length)
        assertEquals(session, askA.pairing.sessionId)
        a.node.answerPairing(askA.pairing.sessionId, true)
        b.node.answerPairing(askB.pairing.sessionId, true)
        assertTrue(a.await<NodeEvent.PairingFinished>().success)
        assertTrue(b.await<NodeEvent.PairingFinished>().success)
        assertEquals(Hex.encode(b.identity.spkiSha256), a.trust.get(b.node.deviceId)!!.spkiSha256)
        assertEquals(Hex.encode(a.identity.spkiSha256), b.trust.get(a.node.deviceId)!!.spkiSha256)
    }

    @Test
    fun aRejectedCodePairsNobody() = runBlocking {
        val a = device("Phone A", ALIAS_A)
        val b = device("Phone B", ALIAS_B)
        a.node.pair(b.target)
        val askA = a.await<NodeEvent.PairingRequested>()
        val askB = b.await<NodeEvent.PairingRequested>()
        a.node.answerPairing(askA.pairing.sessionId, true)
        b.node.answerPairing(askB.pairing.sessionId, false)
        assertTrue(!a.await<NodeEvent.PairingFinished>().success)
        assertTrue(!b.await<NodeEvent.PairingFinished>().success)
        assertTrue(a.trust.all().isEmpty() && b.trust.all().isEmpty())
    }

    @Test
    fun aGrabbedFileIsCaughtByThePairedPhoneByteForByte() = runBlocking {
        val a = device("Phone A", ALIAS_A)
        val b = device("Phone B", ALIAS_B)
        a.trust.add(PairedDevice(b.node.deviceId, b.name, Hex.encode(b.identity.spkiSha256), 1L))
        b.trust.add(PairedDevice(a.node.deviceId, a.name, Hex.encode(a.identity.spkiSha256), 1L))

        val payload = ByteArray(6 * 1024 * 1024 + 123).also { Random(7).nextBytes(it) }
        val text = "Caught on the other phone 👋"
        a.node.grab(
            items = listOf(BytesItem("holiday.mov", "video/quicktime", payload), TextItem(text)),
            label = "2 items", kinds = listOf(FileKind.VIDEO, FileKind.TEXT), thumbnail = null, targets = listOf(b.target),
        )
        val offer = b.await<NodeEvent.OfferArrived>().offer
        assertEquals("Phone A", offer.from.name)
        assertEquals(2, offer.itemCount)
        assertTrue(b.node.claim(offer.localId))

        val done = b.await<NodeEvent.TransferFinished>(60_000)
        assertEquals(TransferState.COMPLETED, done.transfer.state)
        assertEquals(2, done.transfer.itemsDone)
        val received = synchronized(b.events) { b.events.filterIsInstance<NodeEvent.ItemReceived>().map { it.item } }
        val movie = received.single { !it.displayName.endsWith(".txt") }
        assertArrayEquals(Sha256.of(payload), Sha256.of(File(movie.location).readBytes()))
        assertEquals(text, received.single { it.text != null }.text)
        assertEquals(TransferState.COMPLETED, a.await<NodeEvent.TransferFinished>().transfer.state)
    }

    private companion object {
        const val ALIAS_A = "grabdrop.test.a"
        const val ALIAS_B = "grabdrop.test.b"
    }
}
