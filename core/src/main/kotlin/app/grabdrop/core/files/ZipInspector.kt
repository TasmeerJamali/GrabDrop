package app.grabdrop.core.files

import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Tells ZIP-based formats apart (DOCX, XLSX, PPTX, ODF, EPUB, APK, JAR, ...) by reading the
 * archive's central directory. Needs the complete file, so it runs after a transfer finishes.
 */
object ZipInspector {
    private const val MAX_ENTRIES = 20_000

    fun detect(file: File): String? {
        return try {
            ZipFile(file).use { zip ->
                val names = HashSet<String>()
                val entries = zip.entries()
                var count = 0
                while (entries.hasMoreElements() && count < MAX_ENTRIES) {
                    names.add(entries.nextElement().name)
                    count++
                }
                zip.getEntry("mimetype")?.let { entry ->
                    if (!entry.isDirectory && entry.size in 1L..100L) {
                        val declared = zip.getInputStream(entry).use { it.readBytes() }
                            .toString(Charsets.US_ASCII).trim()
                        if (MimeTypes.normalize(declared) != null) return declared.lowercase(Locale.ROOT)
                    }
                }
                classify(names)
            }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null // malformed entry names
        }
    }

    fun classify(names: Set<String>): String = when {
        "word/document.xml" in names -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xl/workbook.xml" in names -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt/presentation.xml" in names -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "AndroidManifest.xml" in names && names.any { it.startsWith("classes") && it.endsWith(".dex") } ->
            "application/vnd.android.package-archive"
        "META-INF/container.xml" in names && names.any { it.endsWith(".opf") } -> "application/epub+zip"
        "doc.kml" in names -> "application/vnd.google-earth.kmz"
        "META-INF/MANIFEST.MF" in names && names.any { it.endsWith(".class") } -> "application/java-archive"
        else -> MimeSniffer.ZIP
    }
}
