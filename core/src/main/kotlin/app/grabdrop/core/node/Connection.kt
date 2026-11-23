package app.grabdrop.core.node

import app.grabdrop.core.protocol.Frame
import app.grabdrop.core.protocol.FrameReader
import app.grabdrop.core.protocol.FrameWriter
import app.grabdrop.core.protocol.Msg
import app.grabdrop.core.protocol.ProtocolException
import app.grabdrop.core.security.Fingerprints
import app.grabdrop.core.security.Tls
import app.grabdrop.core.util.Clock
import app.grabdrop.core.util.Hex
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** The peer sent an error message. */
class RemoteErrorException(val code: String, message: String) : IOException("peer reported $code: $message")

/** The peer cancelled. */
class RemoteCancelledException(val reason: String) : IOException("peer cancelled ($reason)")

/**
 * One authenticated TLS connection to another device. TLS is layered over [raw], a plain TCP
 * socket, so [close] can always abort at the OS level even while another thread is blocked inside
 * a TLS read or write (closing only the TLS layer from another thread can wait on its locks).
 */
class Connection(
    val raw: java.net.Socket,
    val socket: SSLSocket,
    private val clock: Clock,
    private val onClose: (Connection) -> Unit = {},
) : Closeable {
    val peerCertificate: X509Certificate = Tls.peerCertificate(socket)
    val peerSpki: ByteArray = Fingerprints.spkiSha256(peerCertificate)
    val peerSpkiHex: String = Hex.encode(peerSpki)
    val peerDeviceId: String = Fingerprints.deviceIdOf(peerSpki)
    val remoteHost: String = socket.inetAddress?.hostAddress ?: "unknown"

    /** Last time any bytes moved in either direction; a watchdog closes stalled connections. */
    @Volatile
    var lastActivityMs: Long = clock.millis()
        private set

    private val closed = AtomicBoolean(false)
    private val reader = FrameReader(BufferedInputStream(Tracking.In(socket.inputStream, this), 64 * 1024))
    private val writer = FrameWriter(BufferedOutputStream(Tracking.Out(socket.outputStream, this), 64 * 1024))

    val isClosed: Boolean get() = closed.get()

    fun touch() {
        lastActivityMs = clock.millis()
    }

    @Throws(IOException::class)
    fun send(msg: Msg) = writer.control(msg.encode())

    /** Sends without throwing; used for best-effort goodbyes on connections that may already be dead. */
    fun trySend(msg: Msg) {
        if (isClosed) return
        try {
            send(msg)
        } catch (e: IOException) {
            close()
        }
    }

    @Throws(IOException::class)
    fun sendData(buffer: ByteArray, offset: Int, length: Int) = writer.data(buffer, offset, length)

    @Throws(IOException::class)
    fun readFrame(): Frame? = reader.next()

    @Throws(IOException::class)
    fun readMsg(): Msg {
        val frame = readFrame() ?: throw EOFException("connection closed by peer")
        if (frame !is Frame.Control) throw ProtocolException("unexpected data frame")
        return Msg.decode(frame.text)
    }

    fun setReadTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            closeQuietly(raw)
            closeQuietly(socket)
            onClose(this)
        }
    }

    private fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (e: Exception) {
            // Already gone.
        }
    }

    private object Tracking {
        class In(input: InputStream, private val c: Connection) : FilterInputStream(input) {
            override fun read(): Int = super.read().also { c.touch() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { c.touch() }
        }

        class Out(output: OutputStream, private val c: Connection) : FilterOutputStream(output) {
            override fun write(b: Int) {
                out.write(b)
                c.touch()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                c.touch()
            }
        }
    }
}

/** Reads the next message, turning peer errors and cancels into exceptions. */
@Throws(IOException::class)
inline fun <reified T : Msg> Connection.expect(): T = expectMessage(readMsg())

@Throws(IOException::class)
inline fun <reified T : Msg> expectMessage(m: Msg): T = when (m) {
    is T -> m
    is Msg.Error -> throw RemoteErrorException(m.code, m.message)
    is Msg.Cancel -> throw RemoteCancelledException(m.reason)
    else -> throw ProtocolException("expected ${T::class.java.simpleName} but received '${m.type}'")
}

/**
 * Runs [block] while a read is pending in the background, so the caller can wait for "the peer
 * said something" alongside local events. A blocking socket read cannot be cancelled, so if the
 * block finishes while the read is still waiting, the connection is closed to release it.
 */
suspend fun <T> Connection.withPendingRead(block: suspend CoroutineScope.(Deferred<Result<Msg>>) -> T): T = coroutineScope {
    val pending = async(Dispatchers.IO) { runCatching { readMsg() } }
    try {
        block(pending)
    } finally {
        if (!pending.isCompleted) close()
    }
}
