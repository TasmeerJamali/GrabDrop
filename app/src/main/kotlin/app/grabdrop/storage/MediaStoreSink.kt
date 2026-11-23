package app.grabdrop.storage

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.grabdrop.core.files.FileNames
import app.grabdrop.core.files.IncomingNaming
import app.grabdrop.core.files.MimeSniffer
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.files.ResolvedName
import app.grabdrop.core.files.ZipInspector
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.IncomingSink
import app.grabdrop.core.transfer.ItemWriter
import app.grabdrop.core.transfer.ReceivedItem
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Saves received items where the rest of the phone can see them: photos in Pictures/GrabDrop,
 * videos in Movies/GrabDrop, audio in Music/GrabDrop, everything else in Download/GrabDrop.
 *
 * On Android 10+ each item streams straight into a pending MediaStore entry, so nothing is copied
 * twice and a half-received file never shows up in the gallery. Text snippets stay inside the app.
 */
class MediaStoreSink(
    private val context: Context,
    /** Tests only: where the Android 8/9 path keeps each shared folder (Pictures, Movies, ...). */
    private val legacyBase: ((String) -> File)? = null,
    /** Tests only: use the Android 8/9 path on a newer Android. */
    private val forceLegacy: Boolean = false,
) : IncomingSink {
    private val resolver: ContentResolver = context.contentResolver
    private val nameLock = Any()

    override fun availableBytes(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
    } catch (e: Exception) {
        -1L
    }

    override fun open(context: IncomingContext, meta: ItemMeta): ItemWriter =
        if (meta.isText) TextWriter(meta) else fileWriter(meta)

    private fun fileWriter(meta: ItemMeta): ItemWriter =
        if (!forceLegacy && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaWriter(meta) else LegacyWriter(meta)

    // ---------------------------------------------------------------- Android 10 and newer

    @RequiresApi(Build.VERSION_CODES.Q)
    private inner class MediaWriter(private val meta: ItemMeta) : ItemWriter {
        private var pending: ByteArrayOutputStream? = ByteArrayOutputStream()
        private var uri: Uri? = null
        private var out: OutputStream? = null
        private var resolved: ResolvedName? = null
        private var written = 0L

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            val p = pending
            if (p != null) {
                p.write(buffer, offset, length)
                if (p.size() >= MimeSniffer.SAMPLE_BYTES) flushPending()
            } else {
                out!!.write(buffer, offset, length)
            }
            written += length
        }

        /** Opens the MediaStore entry once enough bytes have arrived to know what the item is. */
        private fun flushPending() {
            val head = pending!!.toByteArray()
            pending = null
            open(head)
            out!!.write(head)
        }

        private fun open(head: ByteArray) {
            val r = IncomingNaming.resolve(meta.name, meta.mime, head, minOf(head.size, MimeSniffer.SAMPLE_BYTES), false)
            val storeMime = storeMimeFor(r)
            val (created, finalName) = insertPending(r.displayName, storeMime, r.contentMime)
            uri = created
            resolved = r.copy(displayName = finalName)
            out = BufferedOutputStream(resolver.openOutputStream(created, "w") ?: throw IOException("cannot write $created"), 64 * 1024)
        }

        override fun commit(): ReceivedItem {
            if (pending != null) flushPending()
            out!!.close()
            out = null
            val target = uri!!
            var r = resolved!!
            if (r.contentMime == MimeSniffer.ZIP && r.extensionAdded) {
                val refined = IncomingNaming.refineWithContainer(r, zipType(target))
                if (refined != r) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, refined.displayName)
                        put(MediaStore.MediaColumns.MIME_TYPE, storeMimeFor(refined))
                    }
                    try {
                        resolver.update(target, values, null, null)
                        r = refined
                    } catch (e: Exception) {
                        // Keep the .zip name; the content type below still reflects what it is.
                        r = refined.copy(displayName = r.displayName)
                    }
                }
            }
            resolver.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val savedName = queryName(target) ?: r.displayName
            return ReceivedItem(meta.index, savedName, r.contentMime, r.kind, written, target.toString(), null)
        }

        override fun abort() {
            try {
                out?.close()
            } catch (e: IOException) {
                // Deleting the entry below is what matters.
            }
            out = null
            uri?.let {
                try {
                    resolver.delete(it, null, null)
                } catch (e: Exception) {
                    // MediaStore removes stale pending entries itself after a while.
                }
            }
            uri = null
        }
    }

    /**
     * The MIME type MediaStore files the item under. MediaStore renames files whose extension does
     * not match the MIME type, so the type comes from the extension whenever the name has one.
     */
    private fun storeMimeFor(r: ResolvedName): String {
        val ext = MimeTypes.extensionOf(r.displayName)
        val platform = ext?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
        return platform ?: MimeTypes.normalize(r.contentMime) ?: MimeTypes.OCTET_STREAM
    }

    /**
     * Picks the shared collection. The MIME column follows the extension (so MediaStore keeps the
     * name), but the folder follows what the bytes really are: a TypeScript file named ".ts" is not
     * a video, and a JPEG named ".docx" is not a document, so both go to Download.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertPending(name: String, storeMime: String, contentMime: String): Pair<Uri, String> {
        val dir = folderFor(storeMime, contentMime)
        val collection = when (dir) {
            PICTURES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MOVIES -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MUSIC -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        return try {
            insertInto(collection, "$dir/$FOLDER/", name, storeMime)
        } catch (e: IllegalArgumentException) {
            // A collection refused this MIME type (e.g. an unusual image format): use Download.
            insertInto(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/", name, storeMime)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertInto(collection: Uri, relativePath: String, name: String, mime: String): Pair<Uri, String> = synchronized(nameLock) {
        val unique = FileNames.uniquify(name) { exists(collection, relativePath, it) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore did not create $unique")
        uri to unique
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exists(collection: Uri, relativePath: String, name: String): Boolean {
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        return try {
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), selection, arrayOf(relativePath, name), null)?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun queryName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /** What a ZIP really is (Word file, e-book, app...), read by streaming through its entries. */
    private fun zipType(uri: Uri): String? = try {
        resolver.openInputStream(uri)?.use { input ->
            val names = HashSet<String>()
            var declared: String? = null
            ZipInputStream(input).use { zip ->
                var count = 0
                while (count < MAX_ZIP_ENTRIES) {
                    val e = zip.nextEntry ?: break
                    names.add(e.name)
                    if (e.name == "mimetype" && count == 0) {
                        val bytes = zip.readBytes()
                        if (bytes.size in 1..100) declared = String(bytes, Charsets.US_ASCII).trim()
                    }
                    count++
                }
            }
            declared?.takeIf { MimeTypes.normalize(it) != null } ?: ZipInspector.classify(names)
        }
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- Android 8 and 9

    /**
     * Receives into Download/GrabDrop, then moves the finished file into the same shared folder
     * Android 10+ would use (Pictures, Movies, Music or Download). Without the storage permission
     * the same folders are created inside the app's own storage instead.
     */
    private inner class LegacyWriter(private val meta: ItemMeta) : ItemWriter {
        private val inner = DirectorySink(legacyFolder(DOWNLOADS)).open(IncomingContext("", "", "", ""), meta)

        override fun write(buffer: ByteArray, offset: Int, length: Int) = inner.write(buffer, offset, length)

        override fun commit(): ReceivedItem {
            var item = inner.commit()
            var file = File(item.location)
            val ext = MimeTypes.extensionOf(item.displayName)
            val storeMime = ext?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) } ?: MimeTypes.normalize(item.mime) ?: MimeTypes.OCTET_STREAM
            val folder = folderFor(storeMime, item.mime)
            if (folder != DOWNLOADS) {
                val target = synchronized(nameLock) {
                    val dir = legacyFolder(folder).apply { mkdirs() }
                    File(dir, FileNames.uniquify(file.name) { File(dir, it).exists() }).takeIf { file.renameTo(it) }
                }
                // A failed move (another volume, say) leaves the file safely in Download/GrabDrop.
                if (target != null) {
                    file = target
                    item = item.copy(displayName = target.name)
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(item.mime), null)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            return item.copy(location = uri.toString())
        }

        override fun abort() = inner.abort()
    }

    private fun legacyFolder(type: String): File {
        legacyBase?.let { return File(it(type), FOLDER) }
        val shared = sharedFoldersUsable(granted(Manifest.permission.READ_EXTERNAL_STORAGE), granted(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        @Suppress("DEPRECATION")
        val base = if (shared) Environment.getExternalStoragePublicDirectory(type) else context.getExternalFilesDir(type) ?: File(context.filesDir, type)
        return File(base, FOLDER)
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- text snippets

    /**
     * Keeps a text snippet or link inside the app (shown inline, with copy and share). Text longer
     * than a megabyte is really a file, so it is saved like one instead.
     */
    private inner class TextWriter(private val meta: ItemMeta) : ItemWriter {
        private var buffer: ByteArrayOutputStream? = ByteArrayOutputStream()
        private var asFile: ItemWriter? = null

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            asFile?.let {
                it.write(buffer, offset, length)
                return
            }
            val b = this.buffer!!
            if (b.size() + length > MAX_INLINE_TEXT_BYTES) {
                val w = fileWriter(meta.copy(isText = false))
                val soFar = b.toByteArray()
                w.write(soFar, 0, soFar.size)
                w.write(buffer, offset, length)
                asFile = w
                this.buffer = null
            } else {
                b.write(buffer, offset, length)
            }
        }

        override fun commit(): ReceivedItem {
            asFile?.let { return it.commit() }
            val bytes = buffer!!.toByteArray()
            val text = String(bytes, Charsets.UTF_8)
            val dir = File(context.filesDir, "texts").apply { mkdirs() }
            val name = FileNames.sanitize(meta.name, "Text").let { if (MimeTypes.extensionOf(it) == null) "$it.txt" else it }
            val file = File(dir, UUID.randomUUID().toString() + ".txt")
            file.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val mime = MimeTypes.normalize(meta.mime)?.takeIf { MimeTypes.isTextual(it) } ?: "text/plain"
            return ReceivedItem(meta.index, name, mime, MimeTypes.kindOf(mime, name), bytes.size.toLong(), uri.toString(), text)
        }

        override fun abort() {
            asFile?.abort()
            buffer = null
        }
    }

    companion object {
        const val FOLDER = "GrabDrop"
        const val MAX_INLINE_TEXT_BYTES = 1024 * 1024
        private const val MAX_ZIP_ENTRIES = 20_000

        /**
         * The shared folder for an item, on every Android version. [storeMime] follows the file
         * name's extension, [contentMime] what the bytes really are; a photo goes to Pictures only
         * when both agree, so a TypeScript file named ".ts" or a JPEG named ".docx" lands in Download.
         */
        fun folderFor(storeMime: String, contentMime: String): String {
            val family = storeMime.substringBefore('/')
            if (contentMime.substringBefore('/') != family) return DOWNLOADS
            return when (family) {
                "image" -> PICTURES
                "video" -> MOVIES
                "audio" -> MUSIC
                else -> DOWNLOADS
            }
        }

        /**
         * Android 8 and 9 show an app the shared folders only when it holds both storage
         * permissions: with write alone they are not even visible to it, and every save would fail.
         * The storage dialog grants both together, but adb or device policy can grant one, so with
         * either missing the app's own folders are used instead.
         */
        fun sharedFoldersUsable(read: Boolean, write: Boolean): Boolean = read && write

        // The same values as Environment.DIRECTORY_*, which are not compile-time constants.
        const val PICTURES = "Pictures"
        const val MOVIES = "Movies"
        const val MUSIC = "Music"
        const val DOWNLOADS = "Download"
    }
}
