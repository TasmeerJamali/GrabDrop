package app.grabdrop.core.protocol

import app.grabdrop.core.util.Utf8
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.CharacterCodingException

/** The peer broke the protocol: bad framing, oversized frame, malformed or unexpected message. */
open class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

object FrameType {
    const val CONTROL = 1
    const val DATA = 2
}

object FrameLimits {
    /** Largest control frame (JSON text) accepted from a peer. */
    const val MAX_CONTROL_BYTES = 64 * 1024

    /** Largest data frame accepted from a peer. */
    const val MAX_DATA_BYTES = 1024 * 1024

    /** Chunk size used when streaming file contents. */
    const val CHUNK_BYTES = 256 * 1024
}

sealed class Frame {
    class Control(val text: String) : Frame()

    /** [buffer] is owned by the reader and is only valid until the next call to [FrameReader.next]. */
    class Data(val buffer: ByteArray, val length: Int) : Frame()
}

/**
 * Wire format: one type byte, a 32-bit big-endian payload length, then the payload.
 * Control payloads are UTF-8 JSON; data payloads are raw file bytes.
 */
class FrameReader(
    input: InputStream,
    private val maxControlBytes: Int = FrameLimits.MAX_CONTROL_BYTES,
    private val maxDataBytes: Int = FrameLimits.MAX_DATA_BYTES,
) {
    private val input = DataInputStream(input)
    private var dataBuffer = ByteArray(0)

    /** Returns the next frame, or null if the stream ended cleanly at a frame boundary. */
    @Throws(IOException::class)
    fun next(): Frame? {
        val type = input.read()
        if (type < 0) return null
        val length = try {
            input.readInt()
        } catch (e: EOFException) {
            throw EOFException("stream ended inside a frame header")
        }
        if (length < 0) throw ProtocolException("negative frame length")
        return when (type) {
            FrameType.CONTROL -> {
                if (length > maxControlBytes) throw ProtocolException("control frame too large ($length bytes)")
                val bytes = ByteArray(length)
                readFully(bytes, length)
                val text = try {
                    Utf8.decodeStrict(bytes)
                } catch (e: CharacterCodingException) {
                    throw ProtocolException("control frame is not valid UTF-8")
                }
                Frame.Control(text)
            }
            FrameType.DATA -> {
                if (length > maxDataBytes) throw ProtocolException("data frame too large ($length bytes)")
                if (dataBuffer.size < length) dataBuffer = ByteArray(maxOf(length, minOf(maxDataBytes, FrameLimits.CHUNK_BYTES)))
                readFully(dataBuffer, length)
                Frame.Data(dataBuffer, length)
            }
            else -> throw ProtocolException("unknown frame type $type")
        }
    }

    private fun readFully(buffer: ByteArray, length: Int) {
        try {
            input.readFully(buffer, 0, length)
        } catch (e: EOFException) {
            throw EOFException("stream ended inside a frame payload")
        }
    }
}

/** Thread-safe: control messages may be sent from one coroutine while another streams data. */
class FrameWriter(private val output: OutputStream) {
    private val lock = Any()
    private val header = ByteArray(5)

    @Throws(IOException::class)
    fun control(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= FrameLimits.MAX_CONTROL_BYTES) { "control message too large (${bytes.size} bytes)" }
        synchronized(lock) {
            writeHeader(FrameType.CONTROL, bytes.size)
            output.write(bytes)
            output.flush()
        }
    }

    /** Writes a data frame without flushing; the next control message flushes it. */
    @Throws(IOException::class)
    fun data(buffer: ByteArray, offset: Int, length: Int) {
        require(length in 1..FrameLimits.MAX_DATA_BYTES) { "data frame length $length out of range" }
        require(offset >= 0 && offset + length <= buffer.size) { "data frame outside buffer" }
        synchronized(lock) {
            writeHeader(FrameType.DATA, length)
            output.write(buffer, offset, length)
        }
    }

    @Throws(IOException::class)
    fun flush() {
        synchronized(lock) { output.flush() }
    }

    private fun writeHeader(type: Int, length: Int) {
        header[0] = type.toByte()
        header[1] = (length ushr 24).toByte()
        header[2] = (length ushr 16).toByte()
        header[3] = (length ushr 8).toByte()
        header[4] = length.toByte()
        output.write(header)
    }
}
