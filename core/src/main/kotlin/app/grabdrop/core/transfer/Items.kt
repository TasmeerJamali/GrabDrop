package app.grabdrop.core.transfer

import app.grabdrop.core.files.FileKind
import app.grabdrop.core.files.FileNames
import app.grabdrop.core.files.IncomingNaming
import app.grabdrop.core.files.MimeSniffer
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.files.ZipInspector
import app.grabdrop.core.protocol.ItemMeta
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** Something the sender can stream: a file, a picked document, a photo, a text snippet. */
interface OutgoingItem {
    val name: String
    val mime: String

    /** Size in bytes, or -1 when unknown until the stream ends. */
    val size: Long
    val isText: Boolean

    @Throws(IOException::class)
    fun open(): InputStream
}

class FileItem(
    private val file: File,
    override val name: String = file.name,
    override val mime: String = MimeTypes.mimeForName(file.name) ?: MimeTypes.OCTET_STREAM,
) : OutgoingItem {
    override val size: Long = if (file.isFile) file.length() else -1L
    override val isText: Boolean = false
    override fun open(): InputStream = FileInputStream(file)
}

class BytesItem(
    override val name: String,
    override val mime: String,
    private val bytes: ByteArray,
    override val isText: Boolean = false,
) : OutgoingItem {
    override val size: Long = bytes.size.toLong()
    override fun open(): InputStream = ByteArrayInputStream(bytes)
}

/** A text snippet or link, sent as UTF-8 and shown inline by the receiver. */
class TextItem(val text: String, override val name: String = defaultName(text)) : OutgoingItem {
    private val bytes = text.toByteArray(Charsets.UTF_8)
    override val mime: String = "text/plain"
    override val size: Long = bytes.size.toLong()
    override val isText: Boolean = true
    override fun open(): InputStream = ByteArrayInputStream(bytes)

    companion object {
        fun looksLikeLink(text: String): Boolean {
            val t = text.trim()
            return !t.contains(' ') && !t.contains('\n') && (t.startsWith("https://") || t.startsWith("http://"))
        }

        fun defaultName(text: String): String = if (looksLikeLink(text)) "Link.txt" else "Text.txt"
    }
}

/** A finished, verified item on the receiving device. */
data class ReceivedItem(
    val index: Int,
    val displayName: String,
    /** What the bytes actually are (see [IncomingNaming]). */
    val mime: String,
    val kind: FileKind,
    val size: Long,
    /** Where it was saved: a content:// URI on Android, a file path elsewhere. */
    val location: String,
    /** The text itself, for text items small enough to show inline. */
    val text: String?,
)

data class IncomingContext(
    val transferId: String,
    val offerId: String,
    val fromDeviceId: String,
    val fromName: String,
)

/** Where incoming items are written. Android saves into MediaStore; desktop tools into a folder. */
interface IncomingSink {
    /** Free space for incoming data, or -1 when it cannot be determined. */
    fun availableBytes(): Long

    @Throws(IOException::class)
    fun open(context: IncomingContext, meta: ItemMeta): ItemWriter
}

/**
 * Receives one item's bytes. The protocol verifies length and SHA-256 before calling [commit];
 * a failed or interrupted item gets [abort], which must remove anything partially written.
 */
interface ItemWriter {
    @Throws(IOException::class)
    fun write(buffer: ByteArray, offset: Int, length: Int)

    @Throws(IOException::class)
    fun commit(): ReceivedItem

    fun abort()
}

/** Keeps the first bytes of an item so its type can be sniffed when it is committed. */
class HeadSample(capacity: Int = MimeSniffer.SAMPLE_BYTES) {
    val bytes = ByteArray(capacity)
    var length = 0
        private set

    fun add(buffer: ByteArray, offset: Int, count: Int) {
        if (length >= bytes.size) return
        val n = minOf(count, bytes.size - length)
        System.arraycopy(buffer, offset, bytes, length, n)
        length += n
    }
}

/** Saves received items into a directory, with safe, unique names. */
class DirectorySink(private val directory: File) : IncomingSink {
    private val partialDir = File(directory, ".grabdrop-partial")
    private val nameLock = Any()

    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create $directory")
    }

    override fun availableBytes(): Long = directory.usableSpace

    override fun open(context: IncomingContext, meta: ItemMeta): ItemWriter {
        if (!partialDir.isDirectory && !partialDir.mkdirs()) throw IOException("cannot create $partialDir")
        return Writer(meta)
    }

    private inner class Writer(private val meta: ItemMeta) : ItemWriter {
        private val partial = File(partialDir, UUID.randomUUID().toString() + ".part")
        private val out = BufferedOutputStream(FileOutputStream(partial), 64 * 1024)
        private val head = HeadSample()
        private var written = 0L
        private var closed = false

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            head.add(buffer, offset, length)
            out.write(buffer, offset, length)
            written += length
        }

        override fun commit(): ReceivedItem {
            close()
            var resolved = IncomingNaming.resolve(meta.name, meta.mime, head.bytes, head.length, meta.isText)
            if (resolved.contentMime == MimeSniffer.ZIP) {
                resolved = IncomingNaming.refineWithContainer(resolved, ZipInspector.detect(partial))
            }
            val target = synchronized(nameLock) {
                val finalName = FileNames.uniquify(resolved.displayName) { File(directory, it).exists() }
                val t = File(directory, finalName)
                if (!partial.renameTo(t)) {
                    partial.copyTo(t, overwrite = false)
                    partial.delete()
                }
                t
            }
            val text = if (meta.isText && written <= MAX_INLINE_TEXT_BYTES) target.readText(Charsets.UTF_8) else null
            return ReceivedItem(meta.index, target.name, resolved.contentMime, resolved.kind, written, target.absolutePath, text)
        }

        override fun abort() {
            try {
                close()
            } catch (e: IOException) {
                // Nothing else to do; the partial file is removed below.
            }
            partial.delete()
        }

        private fun close() {
            if (!closed) {
                closed = true
                out.close()
            }
        }
    }

    companion object {
        const val MAX_INLINE_TEXT_BYTES = 1024 * 1024
    }
}
