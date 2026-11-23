package app.grabdrop.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.transfer.FileItem
import app.grabdrop.core.transfer.OutgoingItem
import app.grabdrop.core.transfer.TextItem
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Something picked in a picker, shared from another app, or captured with the camera. */
class UriItem(
    private val resolver: ContentResolver,
    val uri: Uri,
    override val name: String,
    override val mime: String,
    override val size: Long,
) : OutgoingItem {
    override val isText: Boolean = false
    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw FileNotFoundException("cannot open $uri")
}

/** A staged item plus what the UI needs to show it. */
data class StagedItem(val item: OutgoingItem, val kind: FileKind, val previewUri: Uri?, val previewMime: String) {
    val name: String get() = item.name
    val size: Long get() = item.size
}

object ItemSources {
    /** Reads name, size and type for each URI. URIs that cannot be read are skipped. */
    suspend fun fromUris(context: Context, uris: List<Uri>): List<StagedItem> = withContext(Dispatchers.IO) {
        uris.distinct().mapNotNull { uri -> fromUri(context, uri) }
    }

    fun fromUri(context: Context, uri: Uri): StagedItem? {
        val resolver = context.contentResolver
        var name: String? = null
        var size = -1L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) {
            // Some providers do not answer queries; fall back to the URI itself below.
        }
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val f = File(uri.path ?: return null)
            if (!f.canRead()) return null
            name = name ?: f.name
            size = f.length()
        }
        val displayName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "File"
        val declared = try {
            resolver.getType(uri)
        } catch (e: Exception) {
            null
        }
        val mime = MimeTypes.normalize(declared) ?: MimeTypes.mimeForName(displayName) ?: MimeTypes.OCTET_STREAM
        // Make sure the content can actually be opened before offering it to anyone.
        try {
            resolver.openInputStream(uri)?.close() ?: return null
        } catch (e: Exception) {
            return null
        }
        val item = UriItem(resolver, uri, displayName, mime, if (size >= 0) size else -1L)
        return StagedItem(item, MimeTypes.kindOf(mime, displayName), uri, mime)
    }

    fun fromFile(file: File, mime: String): StagedItem {
        val item = FileItem(file, file.name, mime)
        return StagedItem(item, MimeTypes.kindOf(mime, file.name), Uri.fromFile(file), mime)
    }

    fun fromText(text: String): StagedItem {
        val item = TextItem(text)
        return StagedItem(item, FileKind.TEXT, null, "text/plain")
    }
}

/** Human-friendly summaries for staged content. */
object StageText {
    fun label(items: List<StagedItem>): String = when {
        items.isEmpty() -> ""
        items.size == 1 -> {
            val only = items[0]
            if (only.item.isText) previewText((only.item as TextItem).text, 80) else only.name
        }
        items.all { it.kind == items[0].kind } -> "${items.size} ${plural(items[0].kind)}"
        else -> "${items.size} items"
    }

    fun plural(kind: FileKind): String = when (kind) {
        FileKind.IMAGE -> "photos"
        FileKind.VIDEO -> "videos"
        FileKind.AUDIO -> "audio files"
        FileKind.PDF -> "PDFs"
        FileKind.DOCUMENT -> "documents"
        FileKind.SPREADSHEET -> "spreadsheets"
        FileKind.PRESENTATION -> "presentations"
        FileKind.TEXT -> "texts"
        FileKind.CODE -> "code files"
        FileKind.ARCHIVE -> "archives"
        FileKind.APP -> "apps"
        FileKind.CONTACT -> "contacts"
        FileKind.CALENDAR -> "events"
        FileKind.EBOOK -> "e-books"
        FileKind.FONT -> "fonts"
        FileKind.MODEL -> "3D models"
        FileKind.OTHER -> "files"
    }

    fun previewText(text: String, max: Int): String {
        val oneLine = text.trim().replace(Regex("\\s+"), " ")
        return if (oneLine.length <= max) oneLine else oneLine.take(max - 1).trimEnd() + "…"
    }

    fun size(bytes: Long): String {
        if (bytes < 0) return "Size unknown"
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KB", "MB", "GB", "TB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return if (v >= 100) "${v.toInt()} ${units[i]}" else String.format(java.util.Locale.US, "%.1f %s", v, units[i])
    }

    fun speed(bytesPerSecond: Long): String = if (bytesPerSecond <= 0) "" else size(bytesPerSecond) + "/s"
}
