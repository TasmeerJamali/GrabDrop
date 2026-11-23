package app.grabdrop.core.testutil

import app.grabdrop.core.files.FileKind
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin

/**
 * Real bytes for every format GrabDrop recognises, each with the name, MIME type and kind the
 * receiver must end up with. Shared by the sniffer, naming and end-to-end transfer tests.
 */
object Fixtures {
    data class Fixture(
        val name: String,
        val bytes: ByteArray,
        val expectedMime: String,
        val expectedKind: FileKind,
        /** MIME type the sending phone reports (null = derive from the name, like Android does). */
        val senderMime: String? = null,
        val expectedName: String = name,
    ) {
        override fun toString() = name
    }

    private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    val all: List<Fixture> by lazy { build() }

    private fun build(): List<Fixture> = listOf(
        // Images
        Fixture("photo.jpg", image("jpg"), "image/jpeg", FileKind.IMAGE),
        Fixture("screenshot.png", image("png"), "image/png", FileKind.IMAGE),
        Fixture("animation.gif", image("gif"), "image/gif", FileKind.IMAGE),
        Fixture("bitmap.bmp", image("bmp"), "image/bmp", FileKind.IMAGE),
        Fixture("sticker.webp", webp(), "image/webp", FileKind.IMAGE),
        Fixture("iphone.heic", ftyp("heic", "mif1", "heic"), "image/heic", FileKind.IMAGE),
        Fixture("modern.avif", ftyp("avif", "avif", "mif1", "miaf"), "image/avif", FileKind.IMAGE),
        Fixture("scan.tiff", tiff(), "image/tiff", FileKind.IMAGE),
        Fixture("design.psd", bytes("8BPS", 0, 1) + ByteArray(40), "image/vnd.adobe.photoshop", FileKind.IMAGE),
        Fixture("favicon.ico", ico(), "image/x-icon", FileKind.IMAGE),
        Fixture("logo.svg", text("<?xml version=\"1.0\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4\" height=\"4\"><rect width=\"4\" height=\"4\"/></svg>\n"), "image/svg+xml", FileKind.IMAGE),
        Fixture("future.jxl", bytes(0xff, 0x0a) + ByteArray(30), "image/jxl", FileKind.IMAGE),
        // Video
        Fixture("clip.mp4", ftyp("isom", "isom", "iso2", "mp41"), "video/mp4", FileKind.VIDEO),
        Fixture("movie.mov", ftyp("qt  ", "qt  "), "video/quicktime", FileKind.VIDEO),
        Fixture("old-phone.3gp", ftyp("3gp4", "isom", "3gp4"), "video/3gpp", FileKind.VIDEO),
        Fixture("series.mkv", ebml("matroska"), "video/x-matroska", FileKind.VIDEO),
        Fixture("web.webm", ebml("webm"), "video/webm", FileKind.VIDEO),
        Fixture("legacy.avi", riff("AVI ", "LIST"), "video/x-msvideo", FileKind.VIDEO),
        Fixture("broadcast.ts", transportStream(), "video/mp2t", FileKind.VIDEO),
        Fixture("dvd.mpg", bytes(0x00, 0x00, 0x01, 0xba) + ByteArray(40), "video/mpeg", FileKind.VIDEO),
        Fixture("flash.flv", bytes("FLV", 1, 5, 0, 0, 0, 9) + ByteArray(20), "video/x-flv", FileKind.VIDEO),
        // Audio
        Fixture("song.mp3", bytes("ID3", 3, 0, 0, 0, 0, 0, 0) + mpegFrame(), "audio/mpeg", FileKind.AUDIO),
        Fixture("raw-frames.mp3", mpegFrame() + mpegFrame(), "audio/mpeg", FileKind.AUDIO),
        Fixture("voice.m4a", ftyp("M4A ", "M4A ", "mp42", "isom"), "audio/mp4", FileKind.AUDIO),
        Fixture("stream.aac", bytes(0xff, 0xf1, 0x50, 0x80, 0x02, 0x1f, 0xfc) + ByteArray(64), "audio/aac", FileKind.AUDIO),
        Fixture("tone.wav", wav(), "audio/wav", FileKind.AUDIO),
        Fixture("podcast.ogg", ogg("\u0001vorbis"), "audio/ogg", FileKind.AUDIO),
        Fixture("note.opus", ogg("OpusHead"), "audio/opus", FileKind.AUDIO),
        Fixture("lossless.flac", bytes("fLaC", 0, 0, 0, 0x22) + ByteArray(34), "audio/flac", FileKind.AUDIO),
        Fixture("tune.mid", bytes("MThd", 0, 0, 0, 6, 0, 1, 0, 1, 0, 0x60) + bytes("MTrk", 0, 0, 0, 4, 0, 0xff, 0x2f, 0), "audio/midi", FileKind.AUDIO),
        Fixture("studio.aiff", formAiff(), "audio/aiff", FileKind.AUDIO),
        Fixture("memo.amr", bytes("#!AMR\n") + ByteArray(32), "audio/amr", FileKind.AUDIO),
        // Documents
        Fixture("report.pdf", pdf(), "application/pdf", FileKind.PDF),
        Fixture("letter.docx", ooxml("word/document.xml"), DOCX, FileKind.DOCUMENT),
        Fixture("budget.xlsx", ooxml("xl/workbook.xml", "xl/worksheets/sheet1.xml"), XLSX, FileKind.SPREADSHEET),
        Fixture("pitch.pptx", ooxml("ppt/presentation.xml", "ppt/slides/slide1.xml"), PPTX, FileKind.PRESENTATION),
        Fixture("essay.odt", odf("application/vnd.oasis.opendocument.text"), "application/vnd.oasis.opendocument.text", FileKind.DOCUMENT),
        Fixture("table.ods", odf("application/vnd.oasis.opendocument.spreadsheet"), "application/vnd.oasis.opendocument.spreadsheet", FileKind.SPREADSHEET),
        Fixture("deck.odp", odf("application/vnd.oasis.opendocument.presentation"), "application/vnd.oasis.opendocument.presentation", FileKind.PRESENTATION),
        Fixture("legacy.doc", ole(), "application/msword", FileKind.DOCUMENT),
        Fixture("legacy.xls", ole(), "application/vnd.ms-excel", FileKind.SPREADSHEET),
        Fixture("legacy.ppt", ole(), "application/vnd.ms-powerpoint", FileKind.PRESENTATION),
        Fixture("formatted.rtf", text("{\\rtf1\\ansi\\deff0 Hello \\b world\\b0.}"), "application/rtf", FileKind.DOCUMENT),
        Fixture("novel.epub", epub(), "application/epub+zip", FileKind.EBOOK),
        // Text and code
        Fixture("notes.txt", text("Shopping list:\n- 🥑 avocados\n- 牛奶 milk\n- café\n"), "text/plain", FileKind.TEXT),
        Fixture("utf16.txt", bytes(0xff, 0xfe) + "Hi there".toByteArray(Charsets.UTF_16LE), "text/plain", FileKind.TEXT),
        Fixture("contacts.csv", text("name,phone\nAda,555-0100\nLinus,555-0199\n"), "text/csv", FileKind.SPREADSHEET),
        Fixture("data.json", text("{\"items\":[1,2,3],\"ok\":true}\n"), "application/json", FileKind.TEXT),
        Fixture("page.html", text("<!DOCTYPE html>\n<html><body><p>Hello</p></body></html>\n"), "text/html", FileKind.TEXT),
        Fixture("feed.xml", text("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<root><item/></root>\n"), "text/xml", FileKind.TEXT),
        Fixture("README.md", text("# Title\n\nSome *markdown*.\n"), "text/markdown", FileKind.TEXT),
        Fixture("config.yaml", text("server:\n  port: 8080\n"), "application/yaml", FileKind.TEXT),
        Fixture("Main.kt", text("fun main() {\n    println(\"hi\")\n}\n"), "text/x-kotlin", FileKind.CODE),
        Fixture("app.ts", text("export const answer: number = 42;\n"), "text/x-typescript", FileKind.CODE),
        Fixture("jane.vcf", text("BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Jane Doe\r\nTEL:+15550100\r\nEND:VCARD\r\n"), "text/vcard", FileKind.CONTACT),
        Fixture("meeting.ics", text("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nSUMMARY:Standup\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"), "text/calendar", FileKind.CALENDAR),
        // Archives and apps
        Fixture("bundle.zip", zip(listOf("hello.txt" to text("hello"))), "application/zip", FileKind.ARCHIVE),
        Fixture("photos.rar", bytes(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00) + ByteArray(40), "application/vnd.rar", FileKind.ARCHIVE),
        Fixture("backup.7z", bytes(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c, 0x00, 0x04) + ByteArray(40), "application/x-7z-compressed", FileKind.ARCHIVE),
        Fixture("logs.gz", gzip(text("log line\n".repeat(50))), "application/gzip", FileKind.ARCHIVE),
        Fixture("source.tar", tar(), "application/x-tar", FileKind.ARCHIVE),
        Fixture("dump.bz2", bytes("BZh91AY&SY") + ByteArray(40), "application/x-bzip2", FileKind.ARCHIVE),
        Fixture("data.xz", bytes(0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00) + ByteArray(40), "application/x-xz", FileKind.ARCHIVE),
        Fixture("fast.zst", bytes(0x28, 0xb5, 0x2f, 0xfd) + ByteArray(40), "application/zstd", FileKind.ARCHIVE),
        Fixture("library.jar", zip(listOf("META-INF/MANIFEST.MF" to text("Manifest-Version: 1.0\n"), "app/Main.class" to bytes(0xca, 0xfe, 0xba, 0xbe))), "application/java-archive", FileKind.ARCHIVE),
        Fixture("game.apk", zip(listOf("AndroidManifest.xml" to bytes(3, 0, 8, 0), "classes.dex" to bytes("dex\n035") + ByteArray(8), "resources.arsc" to ByteArray(8))), "application/vnd.android.package-archive", FileKind.APP),
        Fixture("setup.exe", portableExecutable(), "application/x-msdownload", FileKind.APP),
        // Fonts, models, data
        Fixture("font.ttf", bytes(0x00, 0x01, 0x00, 0x00, 0x00, 0x0a) + ByteArray(20), "font/ttf", FileKind.FONT),
        Fixture("font.otf", bytes("OTTO", 0, 10) + ByteArray(20), "font/otf", FileKind.FONT),
        Fixture("font.woff", bytes("wOFF") + ByteArray(40), "font/woff", FileKind.FONT),
        Fixture("font.woff2", bytes("wOF2") + ByteArray(40), "font/woff2", FileKind.FONT),
        Fixture("scene.glb", bytes("glTF", 2, 0, 0, 0, 20, 0, 0, 0) + ByteArray(8), "model/gltf-binary", FileKind.MODEL),
        Fixture("app.sqlite", bytes("SQLite format 3") + bytes(0) + ByteArray(84), "application/vnd.sqlite3", FileKind.OTHER),
        Fixture("print.ps", text("%!PS-Adobe-3.0\n%%EOF\n"), "application/postscript", FileKind.OTHER),
        Fixture("linux.torrent", text("d8:announce30:udp://tracker.example:80/a4:infodee"), "application/x-bittorrent", FileKind.OTHER),
        Fixture("blob.bin", ByteArray(512) { it.toByte() }, "application/octet-stream", FileKind.OTHER, senderMime = "application/octet-stream"),
        // Edge cases the receiver must repair or protect against
        Fixture("empty.txt", ByteArray(0), "text/plain", FileKind.TEXT),
        Fixture("photo", image("png"), "image/png", FileKind.IMAGE, senderMime = "image/png", expectedName = "photo.png"),
        Fixture("Statement", pdf(), "application/pdf", FileKind.PDF, senderMime = "application/octet-stream", expectedName = "Statement.pdf"),
        Fixture("Contract", ooxml("word/document.xml", firstEntry = "[Content_Types].xml"), DOCX, FileKind.DOCUMENT, senderMime = "application/octet-stream", expectedName = "Contract.docx"),
        Fixture("mislabelled.docx", image("jpg"), "image/jpeg", FileKind.IMAGE, senderMime = DOCX),
        Fixture("résumé 履歷 📄.pdf", pdf(), "application/pdf", FileKind.PDF),
        Fixture("../../etc/passwd", text("root:x:0:0:root:/root:/bin/sh\n"), "text/plain", FileKind.TEXT, senderMime = "text/plain", expectedName = "passwd.txt"),
        Fixture("invoice‮fdp.txt", text("not a pdf"), "text/plain", FileKind.TEXT, expectedName = "invoicefdp.txt"),
    )

    // ---------------------------------------------------------------- generators

    fun text(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

    /** Bytes from a mix of ASCII strings and integer byte values. */
    fun bytes(vararg parts: Any): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) when (p) {
            is String -> out.write(p.toByteArray(Charsets.ISO_8859_1))
            is Int -> out.write(p)
            else -> error("unsupported part $p")
        }
        return out.toByteArray()
    }

    fun image(format: String): ByteArray {
        val img = BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(40, 120, 220)
        g.fillRect(0, 0, 24, 16)
        g.color = Color.ORANGE
        g.fillOval(4, 2, 12, 12)
        g.dispose()
        val out = ByteArrayOutputStream()
        check(ImageIO.write(img, format, out)) { "no ImageIO writer for $format" }
        return out.toByteArray()
    }

    private fun le32(v: Int) = bytes(v and 0xff, (v ushr 8) and 0xff, (v ushr 16) and 0xff, (v ushr 24) and 0xff)
    private fun be32(v: Int) = bytes((v ushr 24) and 0xff, (v ushr 16) and 0xff, (v ushr 8) and 0xff, v and 0xff)
    private fun le16(v: Int) = bytes(v and 0xff, (v ushr 8) and 0xff)

    fun webp(): ByteArray {
        val chunk = bytes("VP8L") + le32(13) + bytes(0x2f, 0, 0, 0, 0x10, 0x07, 0x10, 0x11, 0x11, 0x88, 0x88, 0xfe, 0x07) + bytes(0)
        return bytes("RIFF") + le32(4 + chunk.size) + bytes("WEBP") + chunk
    }

    fun ftyp(major: String, vararg compatible: String): ByteArray {
        val size = 16 + 4 * compatible.size
        var box = be32(size) + bytes("ftyp", major) + be32(0)
        for (c in compatible) box += bytes(c)
        return box + be32(16) + bytes("mdat") + ByteArray(8)
    }

    fun ebml(docType: String): ByteArray {
        val docTypeElement = bytes(0x42, 0x82, 0x80 or docType.length) + bytes(docType)
        val body = bytes(0x42, 0x86, 0x81, 0x01) + docTypeElement
        return bytes(0x1a, 0x45, 0xdf, 0xa3, 0x80 or body.size) + body + ByteArray(16)
    }

    fun riff(form: String, firstChunk: String): ByteArray =
        bytes("RIFF") + le32(4 + 8 + 16) + bytes(form, firstChunk) + le32(16) + ByteArray(16)

    fun transportStream(): ByteArray {
        val out = ByteArray(188 * 3)
        for (i in 0 until 3) out[i * 188] = 0x47
        return out
    }

    fun mpegFrame(): ByteArray = bytes(0xff, 0xfb, 0x90, 0x64) + ByteArray(413)

    fun wav(): ByteArray {
        val samples = 800
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2 * PI * 440 * i / 8000.0) * 8000).toInt()
            data[i * 2] = v.toByte()
            data[i * 2 + 1] = (v shr 8).toByte()
        }
        val fmt = bytes("fmt ") + le32(16) + le16(1) + le16(1) + le32(8000) + le32(16000) + le16(2) + le16(16)
        val body = bytes("WAVE") + fmt + bytes("data") + le32(data.size) + data
        return bytes("RIFF") + le32(body.size) + body
    }

    fun ogg(codecMarker: String): ByteArray =
        bytes("OggS", 0, 2) + ByteArray(20) + bytes(1, 19) + bytes(codecMarker) + ByteArray(30)

    fun formAiff(): ByteArray = bytes("FORM") + be32(4 + 26) + bytes("AIFF", "COMM") + be32(18) + ByteArray(18)

    fun tiff(): ByteArray = bytes("II*", 0) + le32(8) + le16(0) + le32(0)

    fun ico(): ByteArray = bytes(0, 0, 1, 0, 1, 0) + bytes(16, 16, 0, 0) + le16(1) + le16(32) + le32(40) + le32(22) + ByteArray(40)

    fun ole(): ByteArray = bytes(0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1) + ByteArray(504)

    fun portableExecutable(): ByteArray {
        val out = ByteArray(0x100)
        out[0] = 'M'.code.toByte()
        out[1] = 'Z'.code.toByte()
        out[0x3c] = 0x80.toByte()
        "PE".toByteArray().copyInto(out, 0x80)
        return out
    }

    fun tar(): ByteArray {
        val header = ByteArray(512)
        fun put(offset: Int, s: String) = s.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
        val content = text("hello from tar\n")
        put(0, "hello.txt")
        put(100, "0000644")
        put(108, "0000000")
        put(116, "0000000")
        put(124, String.format("%011o", content.size))
        put(136, "00000000000")
        put(156, "0")
        put(257, "ustar")
        put(263, "00")
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        val sum = header.sumOf { it.toInt() and 0xff }
        put(148, String.format("%06o", sum))
        header[154] = 0
        val block = ByteArray(512)
        content.copyInto(block)
        return header + block + ByteArray(1024)
    }

    fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    /** A ZIP; when [storedFirst] is set the first entry is stored uncompressed (as ODF and EPUB require). */
    fun zip(entries: List<Pair<String, ByteArray>>, storedFirst: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEachIndexed { i, (name, data) ->
                val e = ZipEntry(name)
                if (storedFirst && i == 0) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(e)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    fun ooxml(vararg parts: String, firstEntry: String = "[Content_Types].xml"): ByteArray {
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries.add(firstEntry to text("<?xml version=\"1.0\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>"))
        entries.add("_rels/.rels" to text("<?xml version=\"1.0\"?><Relationships/>"))
        for (p in parts) entries.add(p to text("<?xml version=\"1.0\"?><part/>"))
        return zip(entries)
    }

    fun odf(mime: String): ByteArray = zip(
        listOf("mimetype" to text(mime), "content.xml" to text("<?xml version=\"1.0\"?><office:document-content/>")),
        storedFirst = true,
    )

    fun epub(): ByteArray = zip(
        listOf(
            "mimetype" to text("application/epub+zip"),
            "META-INF/container.xml" to text("<?xml version=\"1.0\"?><container/>"),
            "OEBPS/content.opf" to text("<?xml version=\"1.0\"?><package/>"),
        ),
        storedFirst = true,
    )

    /** A small but structurally valid one-page PDF with a correct cross-reference table. */
    fun pdf(): ByteArray {
        val content = "BT /F1 18 Tf 20 100 Td (GrabDrop) Tj ET"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        )
        val sb = StringBuilder("%PDF-1.4\n")
        val offsets = ArrayList<Int>()
        objects.forEachIndexed { i, body ->
            offsets.add(sb.length)
            sb.append("${i + 1} 0 obj\n").append(body).append("\nendobj\n")
        }
        val xref = sb.length
        sb.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (o in offsets) sb.append(String.format("%010d 00000 n \n", o))
        sb.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }
}
