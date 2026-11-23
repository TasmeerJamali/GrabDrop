package app.grabdrop.core.testutil

import app.grabdrop.core.node.GrabDropNode
import app.grabdrop.core.node.NodeConfig
import app.grabdrop.core.node.NodeEvent
import app.grabdrop.core.node.NodeSnapshot
import app.grabdrop.core.node.PeerTarget
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.IncomingSink
import app.grabdrop.core.transfer.ItemWriter
import app.grabdrop.core.trust.PairedDevice
import app.grabdrop.core.trust.TrustStore
import app.grabdrop.core.util.Hex
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** A GrabDrop node on the loopback interface with its own temp folder, for end-to-end tests. */
class TestNode(
    val name: String,
    config: NodeConfig = fastConfig(),
    sinkFactory: (File) -> IncomingSink = { DirectorySink(it) },
) : Closeable {
    val identity = TestIdentities.ec(name)
    val trust = TrustStore()
    val dir: File = Files.createTempDirectory("grabdrop-$name-").toFile()
    val sink: IncomingSink = sinkFactory(dir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val node = GrabDropNode(identity, trust, sink, scope, { name }, config)
    val events: MutableList<NodeEvent> = Collections.synchronizedList(ArrayList())

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { node.events.collect { events.add(it) } }
    }

    val deviceId: String get() = node.deviceId
    val endpoint: PeerEndpoint get() = PeerEndpoint("127.0.0.1", node.port)

    fun start(): TestNode {
        node.start()
        return this
    }

    fun targetOf(other: TestNode): PeerTarget = PeerTarget(other.deviceId, other.name, listOf(other.endpoint))

    /** Files saved in this node's folder, excluding the partial-download area. */
    fun savedFiles(): List<File> = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()

    fun partialFiles(): List<File> = File(dir, ".grabdrop-partial").listFiles()?.toList() ?: emptyList()

    suspend fun awaitSnapshot(timeoutMs: Long = 15_000, predicate: (NodeSnapshot) -> Boolean): NodeSnapshot =
        withTimeout(timeoutMs) { node.snapshot.first(predicate) }

    suspend inline fun <reified E : NodeEvent> awaitEvent(timeoutMs: Long = 15_000, crossinline predicate: (E) -> Boolean = { true }): E =
        withTimeout(timeoutMs) {
            while (true) {
                val found = synchronized(events) { events.filterIsInstance<E>().firstOrNull { predicate(it) } }
                if (found != null) return@withTimeout found
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        }

    inline fun <reified E : NodeEvent> eventsOf(): List<E> = synchronized(events) { events.filterIsInstance<E>() }

    override fun close() {
        node.stop()
        scope.cancel()
        dir.deleteRecursively()
    }

    companion object {
        fun fastConfig(ttlMs: Long = 10_000, ioTimeoutMs: Int = 5_000, retryWindowMs: Long = 30_000) = NodeConfig(
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
            connectTimeoutMs = 2_000,
            handshakeTimeoutMs = 5_000,
            ioTimeoutMs = ioTimeoutMs,
            offerTtlMs = ttlMs,
            retryWindowMs = retryWindowMs,
            pairingTimeoutMs = 10_000,
            progressIntervalMs = 20,
            storageMarginBytes = 0,
        )

        /** Marks two nodes as paired without running the pairing protocol. */
        fun pair(a: TestNode, b: TestNode) {
            a.trust.add(PairedDevice(b.deviceId, b.name, Hex.encode(b.identity.spkiSha256), 1L))
            b.trust.add(PairedDevice(a.deviceId, a.name, Hex.encode(a.identity.spkiSha256), 1L))
        }
    }
}

/** Reports a fixed amount of free space. */
class LimitedSink(private val inner: IncomingSink, private val available: Long) : IncomingSink {
    override fun availableBytes(): Long = available
    override fun open(context: IncomingContext, meta: ItemMeta): ItemWriter = inner.open(context, meta)
}

/** Fails writes after [failAfterBytes] with the error Android reports for a full disk. */
class FailingSink(private val inner: IncomingSink, private val failAfterBytes: Long) : IncomingSink {
    override fun availableBytes(): Long = -1
    override fun open(context: IncomingContext, meta: ItemMeta): ItemWriter {
        val w = inner.open(context, meta)
        return object : ItemWriter {
            var written = 0L
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (written + length > failAfterBytes) throw IOException("write failed: ENOSPC (No space left on device)")
                written += length
                w.write(buffer, offset, length)
            }

            override fun commit() = w.commit()
            override fun abort() = w.abort()
        }
    }
}
