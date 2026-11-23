package app.grabdrop.core.files

/** The name a received item is saved under and what its bytes actually are. */
data class ResolvedName(
    val displayName: String,
    /** Best knowledge of the real content type, used for previews and "open with". */
    val contentMime: String,
    val kind: FileKind,
    /** True when GrabDrop appended the extension because the sender's name had none. */
    val extensionAdded: Boolean,
)

/**
 * Decides the saved name and content type of an incoming item from three imperfect sources:
 * the sender's file name, the sender's MIME type and the item's first bytes.
 *
 * The rule of thumb: the bytes decide the family (a JPEG is a JPEG whatever it is called), the
 * name decides the exact subtype within that family (a ZIP named .docx is a Word document), and
 * the sender's MIME type is used only when the name says nothing.
 */
object IncomingNaming {
    private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    private val zipFamily = setOf(
        MimeSniffer.ZIP, DOCX, XLSX, PPTX,
        "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation", "application/epub+zip",
        "application/vnd.android.package-archive", "application/java-archive", "application/vnd.comicbook+zip",
        "application/vnd.google-earth.kmz", "application/vnd.apple.pages", "application/vnd.apple.numbers",
        "application/vnd.apple.keynote", "application/x-zip-compressed",
    )
    private val oleFamily = setOf(
        MimeSniffer.OLE, "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
        "application/x-msi", "application/vnd.ms-outlook",
    )
    private val families: List<Set<String>> = listOf(
        setOf("video/mp4", "video/x-m4v", "audio/mp4", "video/quicktime", "video/3gpp", "video/3gpp2"),
        setOf("audio/ogg", "audio/opus", "video/ogg"),
        setOf("video/webm", "video/x-matroska", "audio/webm"),
        setOf("audio/mpeg", "audio/aac"),
        setOf("image/heic", "image/heif", "image/avif"),
        setOf("image/tiff", "image/x-adobe-dng", "image/x-canon-cr2", "image/x-nikon-nef", "image/x-sony-arw"),
        setOf("application/postscript", "application/pdf"),
        setOf("application/gzip", "application/x-gzip"),
        setOf("audio/wav", "audio/x-wav", "audio/wave"),
        setOf("image/x-icon", "image/vnd.microsoft.icon"),
    )

    fun resolve(
        declaredName: String,
        declaredMime: String?,
        head: ByteArray,
        headLength: Int,
        isText: Boolean,
    ): ResolvedName {
        var name = FileNames.sanitize(declaredName, if (isText) "Text" else "File")
        val ext = MimeTypes.extensionOf(name)
        val extMime = ext?.let { MimeTypes.mimeForExtension(it) }
        val declared = MimeTypes.normalize(declaredMime)
        val sniffed = if (headLength > 0) MimeSniffer.sniff(head, headLength) else null

        val content = when {
            isText -> if (declared != null && MimeTypes.isTextual(declared)) declared else "text/plain"
            else -> contentMime(ext, extMime, declared, sniffed)
        }

        var added = false
        if (ext == null) {
            val newExt = MimeTypes.extensionForMime(content)
            if (newExt != null && newExt != "bin") {
                name = FileNames.withExtension(name, newExt)
                added = true
            }
        }
        return ResolvedName(name, content, MimeTypes.kindOf(content, name), added)
    }

    /**
     * Applies what [ZipInspector] learned from the complete file. Only a generic ZIP result is
     * refined, and the name is only changed when GrabDrop itself chose the ".zip" extension.
     */
    fun refineWithContainer(resolved: ResolvedName, containerMime: String?): ResolvedName {
        val refined = MimeTypes.normalize(containerMime) ?: return resolved
        if (resolved.contentMime != MimeSniffer.ZIP || refined == MimeSniffer.ZIP) return resolved
        val name = if (resolved.extensionAdded) {
            MimeTypes.extensionForMime(refined)?.let { FileNames.replaceExtension(resolved.displayName, it) }
                ?: resolved.displayName
        } else {
            resolved.displayName
        }
        return ResolvedName(name, refined, MimeTypes.kindOf(refined, name), resolved.extensionAdded)
    }

    internal fun contentMime(ext: String?, extMime: String?, declared: String?, sniffed: String?): String {
        if (sniffed == null) {
            // Empty file or binary we do not recognise: trust the name, then the sender.
            return extMime ?: declared ?: MimeTypes.OCTET_STREAM
        }
        if (extMime != null) {
            if (compatible(sniffed, extMime)) return extMime
            // ".ts" is both MPEG transport stream and TypeScript; text content settles it.
            if (ext == "ts" && MimeTypes.isTextual(sniffed)) return "text/x-typescript"
            return sniffed
        }
        if (declared != null && compatible(sniffed, declared)) return declared
        return sniffed
    }

    /** True when bytes identified as [sniffed] can legitimately carry the [specific] type. */
    fun compatible(sniffed: String, specific: String): Boolean {
        if (sniffed == specific) return true
        when (sniffed) {
            MimeSniffer.ZIP -> return specific in zipFamily
            MimeSniffer.OLE -> return specific in oleFamily
            MimeSniffer.TEXT, MimeSniffer.XML -> return MimeTypes.isTextual(specific)
        }
        if (MimeTypes.isTextual(sniffed) && MimeTypes.isTextual(specific)) {
            // e.g. sniffed text/html for an .xhtml file, or XML-based formats among themselves.
            return true
        }
        return families.any { sniffed in it && specific in it }
    }
}
