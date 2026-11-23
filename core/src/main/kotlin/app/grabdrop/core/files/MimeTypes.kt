package app.grabdrop.core.files

import java.util.Locale

/** What a file is, from the user's point of view. Drives icons, previews and grouping. */
enum class FileKind(val label: String) {
    IMAGE("Image"),
    VIDEO("Video"),
    AUDIO("Audio"),
    PDF("PDF"),
    DOCUMENT("Document"),
    SPREADSHEET("Spreadsheet"),
    PRESENTATION("Presentation"),
    TEXT("Text"),
    CODE("Code"),
    ARCHIVE("Archive"),
    APP("App"),
    CONTACT("Contact"),
    CALENDAR("Calendar"),
    EBOOK("E-book"),
    FONT("Font"),
    MODEL("3D model"),
    OTHER("File");

    val wire: String get() = name.lowercase(Locale.ROOT)

    companion object {
        fun fromWire(s: String): FileKind? = values().firstOrNull { it.wire == s }
    }
}

object MimeTypes {
    const val OCTET_STREAM = "application/octet-stream"

    private class Entry(val ext: String, val mime: String, val kind: FileKind)

    private val table: List<Entry> = listOf(
        // Images
        Entry("jpg", "image/jpeg", FileKind.IMAGE), Entry("jpeg", "image/jpeg", FileKind.IMAGE),
        Entry("jpe", "image/jpeg", FileKind.IMAGE), Entry("jfif", "image/jpeg", FileKind.IMAGE),
        Entry("png", "image/png", FileKind.IMAGE), Entry("gif", "image/gif", FileKind.IMAGE),
        Entry("webp", "image/webp", FileKind.IMAGE), Entry("heic", "image/heic", FileKind.IMAGE),
        Entry("heif", "image/heif", FileKind.IMAGE), Entry("avif", "image/avif", FileKind.IMAGE),
        Entry("bmp", "image/bmp", FileKind.IMAGE), Entry("tif", "image/tiff", FileKind.IMAGE),
        Entry("tiff", "image/tiff", FileKind.IMAGE), Entry("svg", "image/svg+xml", FileKind.IMAGE),
        Entry("ico", "image/x-icon", FileKind.IMAGE), Entry("dng", "image/x-adobe-dng", FileKind.IMAGE),
        Entry("cr2", "image/x-canon-cr2", FileKind.IMAGE), Entry("nef", "image/x-nikon-nef", FileKind.IMAGE),
        Entry("arw", "image/x-sony-arw", FileKind.IMAGE), Entry("psd", "image/vnd.adobe.photoshop", FileKind.IMAGE),
        Entry("jxl", "image/jxl", FileKind.IMAGE),
        // Video
        Entry("mp4", "video/mp4", FileKind.VIDEO), Entry("m4v", "video/x-m4v", FileKind.VIDEO),
        Entry("mov", "video/quicktime", FileKind.VIDEO), Entry("mkv", "video/x-matroska", FileKind.VIDEO),
        Entry("webm", "video/webm", FileKind.VIDEO), Entry("3gp", "video/3gpp", FileKind.VIDEO),
        Entry("3g2", "video/3gpp2", FileKind.VIDEO), Entry("avi", "video/x-msvideo", FileKind.VIDEO),
        Entry("wmv", "video/x-ms-wmv", FileKind.VIDEO), Entry("flv", "video/x-flv", FileKind.VIDEO),
        Entry("mpeg", "video/mpeg", FileKind.VIDEO), Entry("mpg", "video/mpeg", FileKind.VIDEO),
        Entry("ts", "video/mp2t", FileKind.VIDEO), Entry("m2ts", "video/mp2t", FileKind.VIDEO),
        Entry("ogv", "video/ogg", FileKind.VIDEO),
        // Audio
        Entry("mp3", "audio/mpeg", FileKind.AUDIO), Entry("m4a", "audio/mp4", FileKind.AUDIO),
        Entry("m4b", "audio/mp4", FileKind.AUDIO), Entry("aac", "audio/aac", FileKind.AUDIO),
        Entry("wav", "audio/wav", FileKind.AUDIO), Entry("ogg", "audio/ogg", FileKind.AUDIO),
        Entry("oga", "audio/ogg", FileKind.AUDIO), Entry("opus", "audio/opus", FileKind.AUDIO),
        Entry("flac", "audio/flac", FileKind.AUDIO), Entry("amr", "audio/amr", FileKind.AUDIO),
        Entry("mid", "audio/midi", FileKind.AUDIO), Entry("midi", "audio/midi", FileKind.AUDIO),
        Entry("wma", "audio/x-ms-wma", FileKind.AUDIO), Entry("aiff", "audio/aiff", FileKind.AUDIO),
        Entry("aif", "audio/aiff", FileKind.AUDIO), Entry("weba", "audio/webm", FileKind.AUDIO),
        // PDF and documents
        Entry("pdf", "application/pdf", FileKind.PDF),
        Entry("doc", "application/msword", FileKind.DOCUMENT),
        Entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", FileKind.DOCUMENT),
        Entry("odt", "application/vnd.oasis.opendocument.text", FileKind.DOCUMENT),
        Entry("rtf", "application/rtf", FileKind.DOCUMENT),
        Entry("pages", "application/vnd.apple.pages", FileKind.DOCUMENT),
        Entry("xls", "application/vnd.ms-excel", FileKind.SPREADSHEET),
        Entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", FileKind.SPREADSHEET),
        Entry("ods", "application/vnd.oasis.opendocument.spreadsheet", FileKind.SPREADSHEET),
        Entry("csv", "text/csv", FileKind.SPREADSHEET),
        Entry("tsv", "text/tab-separated-values", FileKind.SPREADSHEET),
        Entry("numbers", "application/vnd.apple.numbers", FileKind.SPREADSHEET),
        Entry("ppt", "application/vnd.ms-powerpoint", FileKind.PRESENTATION),
        Entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", FileKind.PRESENTATION),
        Entry("odp", "application/vnd.oasis.opendocument.presentation", FileKind.PRESENTATION),
        Entry("key", "application/vnd.apple.keynote", FileKind.PRESENTATION),
        // Text
        Entry("txt", "text/plain", FileKind.TEXT), Entry("text", "text/plain", FileKind.TEXT),
        Entry("log", "text/plain", FileKind.TEXT), Entry("md", "text/markdown", FileKind.TEXT),
        Entry("markdown", "text/markdown", FileKind.TEXT), Entry("html", "text/html", FileKind.TEXT),
        Entry("htm", "text/html", FileKind.TEXT), Entry("xml", "text/xml", FileKind.TEXT),
        Entry("json", "application/json", FileKind.TEXT), Entry("yaml", "application/yaml", FileKind.TEXT),
        Entry("yml", "application/yaml", FileKind.TEXT), Entry("ini", "text/plain", FileKind.TEXT),
        Entry("conf", "text/plain", FileKind.TEXT), Entry("cfg", "text/plain", FileKind.TEXT),
        Entry("srt", "application/x-subrip", FileKind.TEXT), Entry("vtt", "text/vtt", FileKind.TEXT),
        // Code
        Entry("kt", "text/x-kotlin", FileKind.CODE), Entry("kts", "text/x-kotlin", FileKind.CODE),
        Entry("java", "text/x-java", FileKind.CODE), Entry("py", "text/x-python", FileKind.CODE),
        Entry("js", "text/javascript", FileKind.CODE), Entry("mjs", "text/javascript", FileKind.CODE),
        Entry("cjs", "text/javascript", FileKind.CODE), Entry("tsx", "text/tsx", FileKind.CODE),
        Entry("jsx", "text/jsx", FileKind.CODE), Entry("c", "text/x-c", FileKind.CODE),
        Entry("h", "text/x-c", FileKind.CODE), Entry("cpp", "text/x-c++", FileKind.CODE),
        Entry("cc", "text/x-c++", FileKind.CODE), Entry("hpp", "text/x-c++", FileKind.CODE),
        Entry("cs", "text/x-csharp", FileKind.CODE), Entry("go", "text/x-go", FileKind.CODE),
        Entry("rs", "text/x-rust", FileKind.CODE), Entry("swift", "text/x-swift", FileKind.CODE),
        Entry("rb", "text/x-ruby", FileKind.CODE), Entry("php", "application/x-php", FileKind.CODE),
        Entry("sh", "application/x-sh", FileKind.CODE), Entry("bash", "application/x-sh", FileKind.CODE),
        Entry("ps1", "text/plain", FileKind.CODE), Entry("bat", "text/plain", FileKind.CODE),
        Entry("sql", "application/sql", FileKind.CODE), Entry("css", "text/css", FileKind.CODE),
        Entry("scss", "text/x-scss", FileKind.CODE), Entry("dart", "text/x-dart", FileKind.CODE),
        Entry("toml", "application/toml", FileKind.CODE), Entry("lua", "text/x-lua", FileKind.CODE),
        Entry("gradle", "text/plain", FileKind.CODE),
        // Archives
        Entry("zip", "application/zip", FileKind.ARCHIVE), Entry("rar", "application/vnd.rar", FileKind.ARCHIVE),
        Entry("7z", "application/x-7z-compressed", FileKind.ARCHIVE), Entry("tar", "application/x-tar", FileKind.ARCHIVE),
        Entry("gz", "application/gzip", FileKind.ARCHIVE), Entry("tgz", "application/gzip", FileKind.ARCHIVE),
        Entry("bz2", "application/x-bzip2", FileKind.ARCHIVE), Entry("xz", "application/x-xz", FileKind.ARCHIVE),
        Entry("zst", "application/zstd", FileKind.ARCHIVE), Entry("jar", "application/java-archive", FileKind.ARCHIVE),
        Entry("iso", "application/x-iso9660-image", FileKind.ARCHIVE),
        Entry("dmg", "application/x-apple-diskimage", FileKind.ARCHIVE),
        // Apps
        Entry("apk", "application/vnd.android.package-archive", FileKind.APP),
        Entry("xapk", OCTET_STREAM, FileKind.APP), Entry("apks", OCTET_STREAM, FileKind.APP),
        Entry("aab", OCTET_STREAM, FileKind.APP), Entry("exe", "application/x-msdownload", FileKind.APP),
        Entry("msi", "application/x-msi", FileKind.APP),
        // Contacts and calendar
        Entry("vcf", "text/vcard", FileKind.CONTACT), Entry("vcard", "text/vcard", FileKind.CONTACT),
        Entry("ics", "text/calendar", FileKind.CALENDAR), Entry("ical", "text/calendar", FileKind.CALENDAR),
        // E-books
        Entry("epub", "application/epub+zip", FileKind.EBOOK),
        Entry("mobi", "application/x-mobipocket-ebook", FileKind.EBOOK),
        Entry("azw3", "application/vnd.amazon.ebook", FileKind.EBOOK),
        Entry("fb2", "application/x-fictionbook+xml", FileKind.EBOOK),
        Entry("cbz", "application/vnd.comicbook+zip", FileKind.EBOOK),
        Entry("djvu", "image/vnd.djvu", FileKind.EBOOK),
        // Fonts
        Entry("ttf", "font/ttf", FileKind.FONT), Entry("otf", "font/otf", FileKind.FONT),
        Entry("woff", "font/woff", FileKind.FONT), Entry("woff2", "font/woff2", FileKind.FONT),
        // 3D models
        Entry("stl", "model/stl", FileKind.MODEL), Entry("obj", "model/obj", FileKind.MODEL),
        Entry("glb", "model/gltf-binary", FileKind.MODEL), Entry("gltf", "model/gltf+json", FileKind.MODEL),
        // Other recognisable data
        Entry("torrent", "application/x-bittorrent", FileKind.OTHER),
        Entry("gpx", "application/gpx+xml", FileKind.OTHER),
        Entry("kml", "application/vnd.google-earth.kml+xml", FileKind.OTHER),
        Entry("kmz", "application/vnd.google-earth.kmz", FileKind.OTHER),
        Entry("sqlite", "application/vnd.sqlite3", FileKind.OTHER),
        Entry("db", "application/vnd.sqlite3", FileKind.OTHER),
        Entry("ps", "application/postscript", FileKind.OTHER),
        Entry("eps", "application/postscript", FileKind.OTHER),
        Entry("ai", "application/postscript", FileKind.OTHER),
    )

    private val byExtension: Map<String, Entry> = LinkedHashMap<String, Entry>().apply {
        for (e in table) if (!containsKey(e.ext)) put(e.ext, e)
    }

    private val preferredExtension: Map<String, String> = LinkedHashMap<String, String>().apply {
        for (e in table) if (e.mime != OCTET_STREAM && !containsKey(e.mime)) put(e.mime, e.ext)
        // Common aliases that senders report.
        put("image/jpg", "jpg"); put("image/pjpeg", "jpg"); put("audio/x-wav", "wav"); put("audio/wave", "wav")
        put("audio/mp3", "mp3"); put("audio/x-m4a", "m4a"); put("audio/x-flac", "flac"); put("text/x-vcard", "vcf")
        put("application/xml", "xml"); put("application/x-zip-compressed", "zip"); put("application/x-rar-compressed", "rar")
        put("application/x-gzip", "gz"); put("image/vnd.microsoft.icon", "ico"); put("audio/x-aiff", "aiff")
        put("application/vnd.sqlite3", "sqlite"); put("application/x-ole-storage", "bin")
    }

    private val kindByMime: Map<String, FileKind> = LinkedHashMap<String, FileKind>().apply {
        for (e in table) if (e.mime != OCTET_STREAM && !containsKey(e.mime)) put(e.mime, e.kind)
        put("text/x-vcard", FileKind.CONTACT); put("application/xml", FileKind.TEXT)
        put("application/x-zip-compressed", FileKind.ARCHIVE); put("application/x-rar-compressed", FileKind.ARCHIVE)
        put("application/x-gzip", FileKind.ARCHIVE); put("application/x-ole-storage", FileKind.OTHER)
        put("application/javascript", FileKind.CODE); put("application/x-javascript", FileKind.CODE)
        put("text/x-typescript", FileKind.CODE); put("application/typescript", FileKind.CODE)
    }

    private val codeMimes = setOf(
        "text/x-kotlin", "text/x-java", "text/x-python", "text/javascript", "text/tsx", "text/jsx",
        "text/x-c", "text/x-c++", "text/x-csharp", "text/x-go", "text/x-rust", "text/x-swift",
        "text/x-ruby", "text/css", "text/x-scss", "text/x-dart", "text/x-lua", "text/x-typescript",
    )

    /** Lowercase extension without the dot, or null when [name] has none we can use. */
    fun extensionOf(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val ext = name.substring(dot + 1)
        if (ext.length > 16 || !ext.all { it.isLetterOrDigit() && it.code < 128 }) return null
        return ext.lowercase(Locale.ROOT)
    }

    fun mimeForExtension(ext: String): String? = byExtension[ext.lowercase(Locale.ROOT)]?.mime

    fun mimeForName(name: String): String? = extensionOf(name)?.let { mimeForExtension(it) }

    fun extensionForMime(mime: String): String? {
        val normalized = normalize(mime) ?: return null
        return preferredExtension[normalized]
    }

    /**
     * Lowercases a MIME type, strips parameters (";charset=...") and rejects anything that is
     * not "type/subtype". Returns null for blank, malformed or the generic octet-stream type.
     */
    fun normalize(mime: String?): String? {
        if (mime == null) return null
        val base = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val slash = base.indexOf('/')
        if (slash <= 0 || slash == base.length - 1 || base.indexOf('/', slash + 1) >= 0) return null
        if (!base.all { it in 'a'..'z' || it in '0'..'9' || it in "/.+-_" }) return null
        if (base == OCTET_STREAM || base == "binary/octet-stream" || base == "application/unknown") return null
        if (base == "*/*" || base.endsWith("/*")) return null
        return base
    }

    fun kindOf(mime: String?, name: String? = null): FileKind {
        val m = normalize(mime)
        if (m != null) {
            kindByMime[m]?.let { return it }
            if (m in codeMimes) return FileKind.CODE
            when {
                m == "image/vnd.djvu" -> return FileKind.EBOOK
                m.startsWith("image/") -> return FileKind.IMAGE
                m.startsWith("video/") -> return FileKind.VIDEO
                m.startsWith("audio/") -> return FileKind.AUDIO
                m.startsWith("font/") -> return FileKind.FONT
                m.startsWith("model/") -> return FileKind.MODEL
            }
        }
        val fromName = name?.let { extensionOf(it) }?.let { byExtension[it]?.kind }
        if (fromName != null) return fromName
        if (m != null && m.startsWith("text/")) return FileKind.TEXT
        return FileKind.OTHER
    }

    /** True for content that is readable as text (plain text, code, markup, CSV, vCard, ...). */
    fun isTextual(mime: String?): Boolean {
        val m = normalize(mime) ?: return false
        if (m.startsWith("text/")) return true
        return m in setOf(
            "application/json", "application/xml", "application/yaml", "application/x-subrip",
            "application/sql", "application/toml", "application/x-sh", "application/x-php",
            "application/javascript", "application/x-javascript", "image/svg+xml",
            "application/gpx+xml", "application/vnd.google-earth.kml+xml", "application/x-fictionbook+xml",
            "model/obj", "model/gltf+json", "application/typescript",
        )
    }
}
