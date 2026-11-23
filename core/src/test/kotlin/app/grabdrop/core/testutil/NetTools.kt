package app.grabdrop.core.testutil

import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.protocol.Frame
import app.grabdrop.core.protocol.FrameReader
import app.grabdrop.core.protocol.FrameWriter
import app.grabdrop.core.protocol.Msg
import app.grabdrop.core.protocol.Purpose
import app.grabdrop.core.security.NodeIdentity
import app.grabdrop.core.security.Tls
import app.grabdrop.core.transfer.OutgoingItem
import app.grabdrop.core.util.Hex
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A deterministic stream of any size, generated on the fly so tests can move hundreds of
 * megabytes without touching the disk. Can pretend its size is unknown, run slowly, or fail.
 */
class GeneratedItem(
    override val name: String,
    private val length: Long,
    private val seed: Long = name.hashCode().toLong(),
    override val mime: String = "application/octet-stream",
    private val reportSize: Boolean = true,
    private val delayPerChunkMs: Long = 0,
    private val failAfterBytes: Long = -1,
    private val failOnOpen: Boolean = false,
) : OutgoingItem {
    override val size: Long get() = if (reportSize) length else -1
    override val isText: Boolean = false

    override fun open(): InputStream {
        if (failOnOpen) throw IOException("permission to read $name was revoked")
        return object : InputStream() {
            private var pos = 0L
            private var state = seed xor 0x5DEECE66DL

            private fun nextByte(): Int {
                state = state xor (state shl 13)
                state = state xor (state ushr 7)
                state = state xor (state shl 17)
                return (state ushr 24).toInt() and 0xff
            }

            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= length) return -1
                if (failAfterBytes in 0..pos) throw IOException("storage device read error")
                if (delayPerChunkMs > 0) Thread.sleep(delayPerChunkMs)
                var n = minOf(len.toLong(), length - pos).toInt()
                if (failAfterBytes >= 0) n = minOf(n.toLong(), maxOf(1L, failAfterBytes - pos)).toInt()
                for (i in 0 until n) b[off + i] = nextByte().toByte()
                pos += n
                return n
            }
        }
    }

    fun sha256(): String {
        val d = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        GeneratedItem(name, length, seed).open().use { s ->
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return Hex.encode(d.digest())
    }
}

/**
 * Forwards TCP between a client and [targetPort]; can freeze or cut every connection, like bad Wi-Fi,
 * refuse new ones like a device that is not on the network yet, or cut only the client's side and
 * leave the target holding a connection that will never speak again, like a phone that lost its
 * network without saying goodbye.
 */
class TcpProxy(private val targetPort: Int) : Closeable {
    private val loopback = InetAddress.getLoopbackAddress()
    private val server = ServerSocket(0, 50, loopback)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val upstreamOf = java.util.concurrent.ConcurrentHashMap<Socket, Socket>()
    private val orphans: MutableSet<Socket> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile
    var paused = false

    /** New connections are accepted and dropped at once, before any byte reaches the target. */
    @Volatile
    var refusing = false

    /** Connections accepted so far, refused ones included. */
    val accepted = java.util.concurrent.atomic.AtomicInteger()

    val endpoint: PeerEndpoint get() = PeerEndpoint("127.0.0.1", server.localPort)

    init {
        thread(isDaemon = true, name = "proxy-accept") {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                accepted.incrementAndGet()
                if (refusing) {
                    closeQuietly(client)
                    continue
                }
                val upstream = try {
                    Socket(loopback, targetPort)
                } catch (e: IOException) {
                    client.close()
                    continue
                }
                sockets.add(client)
                sockets.add(upstream)
                upstreamOf[client] = upstream
                pump(client, upstream)
                pump(upstream, client)
            }
        }
    }

    private fun pump(from: Socket, to: Socket) = thread(isDaemon = true, name = "proxy-pump") {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                while (paused) Thread.sleep(5)
                val n = from.getInputStream().read(buf)
                if (n < 0) break
                while (paused) Thread.sleep(5)
                to.getOutputStream().write(buf, 0, n)
            }
        } catch (e: Exception) {
            // Connection cut.
        } finally {
            if (from !in orphans) closeQuietly(from)
            if (to !in orphans) closeQuietly(to)
        }
    }

    fun cutAll() {
        for (s in sockets) closeQuietly(s)
        sockets.clear()
        upstreamOf.clear()
    }

    /** Cuts every current connection on the client's side only: the target keeps an open, silent one. */
    fun cutClientSides() {
        for ((client, upstream) in upstreamOf) {
            orphans.add(upstream)
            closeQuietly(client)
        }
        upstreamOf.clear()
    }

    override fun close() {
        closeQuietly(server)
        cutAll()
        for (s in orphans) closeQuietly(s)
    }

    private fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (e: IOException) {
            // ignore
        }
    }
}

/** A hand-driven protocol peer for testing how a node treats malformed or malicious input. */
class RawPeer(val identity: NodeIdentity = TestIdentities.ec("raw")) : Closeable {
    lateinit var socket: SSLSocket
    private lateinit var reader: FrameReader
    private lateinit var writer: FrameWriter

    fun connect(endpoint: PeerEndpoint): RawPeer {
        val s = Tls.context(identity).socketFactory.createSocket() as SSLSocket
        Tls.configure(s, serverMode = false)
        s.connect(InetSocketAddress(endpoint.host, endpoint.port), 2_000)
        s.soTimeout = 5_000
        s.startHandshake()
        socket = s
        reader = FrameReader(BufferedInputStream(s.inputStream))
        writer = FrameWriter(BufferedOutputStream(s.outputStream))
        return this
    }

    fun hello(purpose: Purpose, deviceId: String = identity.deviceId, protocol: Int = 1, port: Int = 0) =
        send(Msg.Hello(protocol, deviceId, "raw peer", "test", purpose, port))

    fun send(m: Msg) = writer.control(m.encode())

    fun sendData(b: ByteArray) {
        writer.data(b, 0, b.size)
        writer.flush()
    }

    fun sendRaw(b: ByteArray) {
        socket.outputStream.write(b)
        socket.outputStream.flush()
    }

    /** Next control message, or null when the node closed the connection. */
    fun read(): Msg? = try {
        when (val f = reader.next()) {
            null -> null
            is Frame.Control -> Msg.decode(f.text)
            is Frame.Data -> error("unexpected data frame")
        }
    } catch (e: IOException) {
        null
    }

    inline fun <reified T : Msg> expect(): T {
        val m = read()
        return m as? T ?: throw AssertionError("expected ${T::class.java.simpleName}, got $m")
    }

    /** True if the node hangs up (after any final messages) within the timeout. */
    fun closedByPeer(): Boolean {
        socket.soTimeout = 5_000
        try {
            while (reader.next() != null) {
                // Discard whatever the node says before hanging up.
            }
            return true
        } catch (e: java.net.SocketTimeoutException) {
            return false
        } catch (e: IOException) {
            return true
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (e: Exception) {
            // ignore
        }
    }
}
