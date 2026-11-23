package app.grabdrop.core.files

import app.grabdrop.core.testutil.Fixtures
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MimeSnifferTest {
    /** What the sniffer alone should say for each fixture's bytes (null = no magic number). */
    private val expectedSniff = mapOf(
        "photo.jpg" to "image/jpeg", "screenshot.png" to "image/png", "animation.gif" to "image/gif",
        "bitmap.bmp" to "image/bmp", "sticker.webp" to "image/webp", "iphone.heic" to "image/heic",
        "modern.avif" to "image/avif", "scan.tiff" to "image/tiff", "design.psd" to "image/vnd.adobe.photoshop",
        "favicon.ico" to "image/x-icon", "logo.svg" to "image/svg+xml", "future.jxl" to "image/jxl",
        "clip.mp4" to "video/mp4", "movie.mov" to "video/quicktime", "old-phone.3gp" to "video/3gpp",
        "series.mkv" to "video/x-matroska", "web.webm" to "video/webm", "legacy.avi" to "video/x-msvideo",
        "broadcast.ts" to "video/mp2t", "dvd.mpg" to "video/mpeg", "flash.flv" to "video/x-flv",
        "song.mp3" to "audio/mpeg", "raw-frames.mp3" to "audio/mpeg", "voice.m4a" to "audio/mp4",
        "stream.aac" to "audio/aac", "tone.wav" to "audio/wav", "podcast.ogg" to "audio/ogg",
        "note.opus" to "audio/opus", "lossless.flac" to "audio/flac", "tune.mid" to "audio/midi",
        "studio.aiff" to "audio/aiff", "memo.amr" to "audio/amr", "report.pdf" to "application/pdf",
        "letter.docx" to MimeSniffer.ZIP, "budget.xlsx" to MimeSniffer.ZIP, "pitch.pptx" to MimeSniffer.ZIP,
        "essay.odt" to "application/vnd.oasis.opendocument.text",
        "table.ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "deck.odp" to "application/vnd.oasis.opendocument.presentation",
        "legacy.doc" to MimeSniffer.OLE, "legacy.xls" to MimeSniffer.OLE, "legacy.ppt" to MimeSniffer.OLE,
        "formatted.rtf" to "application/rtf", "novel.epub" to "application/epub+zip",
        "notes.txt" to "text/plain", "utf16.txt" to "text/plain", "contacts.csv" to "text/plain",
        "data.json" to "text/plain", "page.html" to "text/html", "feed.xml" to MimeSniffer.XML,
        "README.md" to "text/plain", "config.yaml" to "text/plain", "Main.kt" to "text/plain",
        "app.ts" to "text/plain", "jane.vcf" to "text/vcard", "meeting.ics" to "text/calendar",
        "bundle.zip" to MimeSniffer.ZIP, "photos.rar" to "application/vnd.rar", "backup.7z" to "application/x-7z-compressed",
        "logs.gz" to "application/gzip", "source.tar" to "application/x-tar", "dump.bz2" to "application/x-bzip2",
        "data.xz" to "application/x-xz", "fast.zst" to "application/zstd", "library.jar" to MimeSniffer.ZIP,
        "game.apk" to MimeSniffer.ZIP, "setup.exe" to "application/x-msdownload", "font.ttf" to "font/ttf",
        "font.otf" to "font/otf", "font.woff" to "font/woff", "font.woff2" to "font/woff2",
        "scene.glb" to "model/gltf-binary", "app.sqlite" to "application/vnd.sqlite3",
        "print.ps" to "application/postscript", "linux.torrent" to "application/x-bittorrent", "blob.bin" to null,
        "empty.txt" to null, "photo" to "image/png", "Statement" to "application/pdf", "Contract" to MimeSniffer.ZIP,
        "mislabelled.docx" to "image/jpeg", "résumé 履歷 📄.pdf" to "application/pdf",
        "../../etc/passwd" to "text/plain", "invoice\u202Efdp.txt" to "text/plain",
    )

    @Test
    fun everyFixtureHasAnExpectation() {
        val missing = Fixtures.all.map { it.name }.filter { it !in expectedSniff }
        assertTrue(missing.isEmpty(), "add sniff expectations for $missing")
    }

    @Test
    fun sniffsEveryFormat() {
        val failures = Fixtures.all.mapNotNull { f ->
            val got = MimeSniffer.sniff(f.bytes)
            val want = expectedSniff[f.name]
            if (got != want) "${f.name}: expected $want, got $got" else null
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun sniffingUsesOnlyTheSampleItIsGiven() {
        val pdf = Fixtures.pdf()
        assertEquals("application/pdf", MimeSniffer.sniff(pdf, 8))
        assertNull(MimeSniffer.sniff(pdf, 0))
        assertNull(MimeSniffer.sniff(ByteArray(0)))
        assertEquals("image/png", MimeSniffer.sniff(Fixtures.image("png"), 9_999_999), "length larger than the buffer is clamped")
    }

    @Test
    fun pdfMarkerMayFollowLeadingJunk() {
        val junk = ByteArray(300) { 'x'.code.toByte() } + Fixtures.pdf()
        assertEquals("application/pdf", MimeSniffer.sniff(junk))
    }

    @Test
    fun truncatedHeadersDoNotThrow() {
        for (f in Fixtures.all) for (n in 0..minOf(40, f.bytes.size)) MimeSniffer.sniff(f.bytes, n)
    }

    @Test
    fun randomBinaryIsNotText() {
        val rnd = java.util.Random(42)
        var textCount = 0
        repeat(2_000) {
            val b = ByteArray(256).also { rnd.nextBytes(it) }
            if (MimeSniffer.sniff(b) == MimeSniffer.TEXT) textCount++
        }
        assertEquals(0, textCount)
    }

    @Test
    fun mostlyControlBytesAreBinary() {
        val b = ByteArray(200) { if (it % 10 == 0) 0x01 else 'a'.code.toByte() }
        assertNull(MimeSniffer.sniff(b))
    }

    @Test
    fun ftypBrandsAreRefinedByCompatibleBrands() {
        assertEquals("image/avif", MimeSniffer.sniff(Fixtures.ftyp("mif1", "mif1", "avif")))
        assertEquals("image/heic", MimeSniffer.sniff(Fixtures.ftyp("mif1", "mif1", "heic")))
        assertEquals("image/heif", MimeSniffer.sniff(Fixtures.ftyp("mif1", "mif1")))
        assertEquals("video/3gpp2", MimeSniffer.sniff(Fixtures.ftyp("3g2a", "3g2a")))
        assertEquals("video/x-m4v", MimeSniffer.sniff(Fixtures.ftyp("M4V ", "M4V ")))
    }

    @Test
    fun zipWithDocumentFolderAsFirstEntry() {
        val docx = Fixtures.zip(listOf("word/document.xml" to "x".toByteArray()))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", MimeSniffer.sniff(docx))
        val xlsx = Fixtures.zip(listOf("xl/workbook.xml" to "x".toByteArray()))
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", MimeSniffer.sniff(xlsx))
    }
}

class MimeTypesTest {
    @Test
    fun normalize() {
        assertEquals("text/html", MimeTypes.normalize(" Text/HTML; charset=UTF-8 "))
        assertEquals("image/svg+xml", MimeTypes.normalize("image/svg+xml"))
        for (bad in listOf(null, "", " ", "text", "/plain", "text/", "a/b/c", "text/pl ain", "application/octet-stream", "*/*", "image/*", "text/plain\u0000")) {
            assertNull(MimeTypes.normalize(bad), "should reject $bad")
        }
    }

    @Test
    fun extensions() {
        assertEquals("pdf", MimeTypes.extensionOf("a.b.PDF"))
        assertNull(MimeTypes.extensionOf("noext"))
        assertNull(MimeTypes.extensionOf(".hidden"))
        assertNull(MimeTypes.extensionOf("trailing."))
        assertNull(MimeTypes.extensionOf("weird.ex t"))
        assertNull(MimeTypes.extensionOf("long.abcdefghijklmnopq"))
        assertEquals("image/jpeg", MimeTypes.mimeForName("IMG_0001.JPEG"))
        assertEquals("jpg", MimeTypes.extensionForMime("image/jpeg"))
        assertEquals("jpg", MimeTypes.extensionForMime("image/jpg"))
        assertEquals("wav", MimeTypes.extensionForMime("audio/x-wav"))
        assertNull(MimeTypes.extensionForMime("application/x-unknown-thing"))
        assertNull(MimeTypes.extensionForMime("garbage"))
    }

    @Test
    fun kinds() {
        assertEquals(FileKind.IMAGE, MimeTypes.kindOf("image/x-weird"))
        assertEquals(FileKind.VIDEO, MimeTypes.kindOf("video/x-new"))
        assertEquals(FileKind.AUDIO, MimeTypes.kindOf("audio/x-new"))
        assertEquals(FileKind.FONT, MimeTypes.kindOf("font/collection"))
        assertEquals(FileKind.EBOOK, MimeTypes.kindOf("image/vnd.djvu"))
        assertEquals(FileKind.CODE, MimeTypes.kindOf("text/x-python"))
        assertEquals(FileKind.TEXT, MimeTypes.kindOf("text/x-unknown-markup"))
        assertEquals(FileKind.DOCUMENT, MimeTypes.kindOf(null, "letter.docx"))
        assertEquals(FileKind.DOCUMENT, MimeTypes.kindOf("application/octet-stream", "letter.docx"))
        assertEquals(FileKind.OTHER, MimeTypes.kindOf(null, null))
        assertEquals(FileKind.OTHER, MimeTypes.kindOf("application/x-unknown"))
        for (k in FileKind.values()) assertEquals(k, FileKind.fromWire(k.wire))
        assertNull(FileKind.fromWire("bogus"))
    }

    @Test
    fun textual() {
        assertTrue(MimeTypes.isTextual("text/csv"))
        assertTrue(MimeTypes.isTextual("application/json"))
        assertTrue(MimeTypes.isTextual("image/svg+xml"))
        assertFalse(MimeTypes.isTextual("image/png"))
        assertFalse(MimeTypes.isTextual(null))
    }
}

class ZipInspectorTest {
    private fun detect(bytes: ByteArray): String? {
        val f = Files.createTempFile("zip", ".bin").toFile()
        try {
            f.writeBytes(bytes)
            return ZipInspector.detect(f)
        } finally {
            f.delete()
        }
    }

    @Test
    fun identifiesContainerFormats() {
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", detect(Fixtures.ooxml("word/document.xml")))
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", detect(Fixtures.ooxml("xl/workbook.xml")))
        assertEquals("application/vnd.openxmlformats-officedocument.presentationml.presentation", detect(Fixtures.ooxml("ppt/presentation.xml")))
        assertEquals("application/vnd.oasis.opendocument.text", detect(Fixtures.odf("application/vnd.oasis.opendocument.text")))
        assertEquals("application/epub+zip", detect(Fixtures.epub()))
        assertEquals("application/vnd.android.package-archive", detect(Fixtures.zip(listOf("AndroidManifest.xml" to ByteArray(4), "classes.dex" to ByteArray(4)))))
        assertEquals("application/java-archive", detect(Fixtures.zip(listOf("META-INF/MANIFEST.MF" to ByteArray(4), "a/B.class" to ByteArray(4)))))
        assertEquals("application/vnd.google-earth.kmz", detect(Fixtures.zip(listOf("doc.kml" to ByteArray(4)))))
        assertEquals(MimeSniffer.ZIP, detect(Fixtures.zip(listOf("readme.txt" to ByteArray(4)))))
        assertEquals("application/epub+zip", detect(Fixtures.zip(listOf("META-INF/container.xml" to ByteArray(1), "book.opf" to ByteArray(1)))))
    }

    @Test
    fun corruptOrNonZipReturnsNull() {
        assertNull(detect("definitely not a zip".toByteArray()))
        val zip = Fixtures.zip(listOf("a.txt" to ByteArray(100)))
        assertNull(detect(zip.copyOf(zip.size / 2)))
        assertNull(ZipInspector.detect(File("does-not-exist.zip")))
    }

    @Test
    fun ignoresAMimetypeEntryThatIsNotAMimeType() {
        val z = Fixtures.zip(listOf("mimetype" to "<<garbage>>".toByteArray(), "word/document.xml" to ByteArray(1)), storedFirst = true)
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", detect(z))
    }
}

class FileNamesTest {
    @Test
    fun keepsOrdinaryNames() {
        for (n in listOf("photo.jpg", "My Report (final) v2.docx", "résumé.pdf", "履歷.pdf", "📸 Trip.heic", "a.b.c.tar.gz", "Ελληνικά.txt", "עברית.txt", "😀")) {
            assertEquals(n, FileNames.sanitize(n))
        }
    }

    @Test
    fun stripsPathsAndTraversal() {
        assertEquals("passwd", FileNames.sanitize("../../etc/passwd"))
        assertEquals("evil.exe", FileNames.sanitize("C:\\Windows\\System32\\evil.exe"))
        assertEquals("file", FileNames.sanitize("/"))
        assertEquals("file", FileNames.sanitize(".."))
        assertEquals("file", FileNames.sanitize("."))
        assertEquals("file", FileNames.sanitize("dir/"))
        assertEquals("x", FileNames.sanitize("a/b\\c/x"))
    }

    @Test
    fun removesControlInvisibleAndBidiCharacters() {
        assertEquals("invoicefdp.exe", FileNames.sanitize("invoice\u202Efdp.exe"))
        assertEquals("ab.txt", FileNames.sanitize("a\u0000b\u001f.txt"))
        assertEquals("ab.txt", FileNames.sanitize("a\u200Bb\uFEFF.txt"))
        assertEquals("ab.txt", FileNames.sanitize("a\u2066b\u2069.txt"))
        assertEquals("ab.txt", FileNames.sanitize("a\u0085b.txt"))
        assertEquals("ab.txt", FileNames.sanitize("a\uD800b.txt"), "lone surrogate")
        assertEquals("👨‍👩‍👧.png", FileNames.sanitize("👨‍👩‍👧.png"), "zero-width joiners inside emoji are kept")
    }

    @Test
    fun replacesCharactersStorageRejects() {
        assertEquals("a_b_c_d_e_f_g_.txt", FileNames.sanitize("a\"b*c:d<e>f?g|.txt"))
    }

    @Test
    fun trimsDotsAndSpaces() {
        assertEquals("bashrc", FileNames.sanitize(".bashrc"))
        assertEquals("name", FileNames.sanitize("  name. . "))
        assertEquals("file", FileNames.sanitize(" . . "))
        assertEquals("fallback", FileNames.sanitize("", "fallback"))
    }

    @Test
    fun guardsReservedWindowsNames() {
        assertEquals("_CON.txt", FileNames.sanitize("CON.txt"))
        assertEquals("_nul", FileNames.sanitize("nul"))
        assertEquals("_com1.log", FileNames.sanitize("com1.log"))
        assertEquals("console.txt", FileNames.sanitize("console.txt"))
    }

    @Test
    fun normalizesUnicode() {
        val decomposed = "re\u0301sume\u0301.pdf"
        assertEquals("résumé.pdf", FileNames.sanitize(decomposed))
    }

    @Test
    fun truncatesLongNamesKeepingTheExtension() {
        val long = "a".repeat(500) + ".pdf"
        val s = FileNames.sanitize(long)
        assertTrue(FileNames.utf8Length(s) <= FileNames.MAX_NAME_BYTES)
        assertTrue(s.endsWith(".pdf"))
        val emoji = "😀".repeat(100) + ".jpg"
        val e = FileNames.sanitize(emoji)
        assertTrue(FileNames.utf8Length(e) <= FileNames.MAX_NAME_BYTES)
        assertTrue(e.endsWith(".jpg"))
        assertTrue(e.dropLast(4).all { it == '\uD83D' || it == '\uDE00' }, "no split surrogate pairs")
        assertEquals(0, e.dropLast(4).length % 2)
        val cjk = "漢".repeat(150) + ".txt"
        assertTrue(FileNames.utf8Length(FileNames.sanitize(cjk)) <= FileNames.MAX_NAME_BYTES)
    }

    @Test
    fun splitAndExtensions() {
        assertEquals("photo.final" to ".JPG", FileNames.split("photo.final.JPG"))
        assertEquals("noext" to "", FileNames.split("noext"))
        assertEquals(".hidden" to "", FileNames.split(".hidden"))
        assertEquals("weird.ex t" to "", FileNames.split("weird.ex t"))
        assertEquals("doc.pdf", FileNames.withExtension("doc", "pdf"))
        assertEquals("doc.docx", FileNames.replaceExtension("doc.zip", "docx"))
    }

    @Test
    fun uniquifyCountsUpwards() {
        val existing = mutableSetOf("a.txt")
        val n1 = FileNames.uniquify("a.txt") { it in existing }
        assertEquals("a (1).txt", n1)
        existing.add(n1)
        assertEquals("a (2).txt", FileNames.uniquify("a.txt") { it in existing })
        assertEquals("a (2).txt", FileNames.uniquify("a (1).txt") { it in existing })
        assertEquals("free.txt", FileNames.uniquify("free.txt") { false })
        assertEquals("noext (1)", FileNames.uniquify("noext") { it == "noext" })
    }

    @Test
    fun uniquifyGivesUpOnNumbersEventually() {
        val n = FileNames.uniquify("x.txt") { it == "x.txt" || Regex("x \\(\\d+\\)\\.txt").matches(it) }
        assertTrue(Regex("x \\([0-9a-f]{8}\\)\\.txt").matches(n), n)
    }

    @Test
    fun uniquifyKeepsLongNamesWithinTheLimit() {
        val long = FileNames.sanitize("b".repeat(400) + ".png")
        val n = FileNames.uniquify(long) { it == long }
        assertTrue(n.endsWith(" (1).png"))
        assertTrue(FileNames.utf8Length(n) <= FileNames.MAX_NAME_BYTES)
    }
}

class IncomingNamingTest {
    private fun resolve(name: String, mime: String?, bytes: ByteArray, text: Boolean = false) =
        IncomingNaming.resolve(name, mime, bytes, bytes.size, text)

    @Test
    fun everyFixtureResolvesToItsExpectedNameAndType() {
        val failures = Fixtures.all.mapNotNull { f ->
            var r = resolve(f.name, f.senderMime ?: MimeTypes.mimeForName(f.name), f.bytes)
            if (r.contentMime == MimeSniffer.ZIP) {
                val tmp = Files.createTempFile("z", ".bin").toFile()
                tmp.writeBytes(f.bytes)
                r = IncomingNaming.refineWithContainer(r, ZipInspector.detect(tmp))
                tmp.delete()
            }
            val problems = ArrayList<String>()
            if (r.displayName != f.expectedName) problems.add("name '${r.displayName}' != '${f.expectedName}'")
            if (r.contentMime != f.expectedMime) problems.add("mime ${r.contentMime} != ${f.expectedMime}")
            if (r.kind != f.expectedKind) problems.add("kind ${r.kind} != ${f.expectedKind}")
            if (problems.isEmpty()) null else "${f.name}: ${problems.joinToString()}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun textItemsAreText() {
        val r = resolve("Link.txt", "text/plain", "https://example.com".toByteArray(), text = true)
        assertEquals("text/plain", r.contentMime)
        assertEquals(FileKind.TEXT, r.kind)
        assertEquals("Text.txt", resolve("", "text/plain", "hi".toByteArray(), text = true).displayName)
        assertEquals("text/html", resolve("s.html", "text/html", "<b>x</b>".toByteArray(), text = true).contentMime)
        assertEquals("text/plain", resolve("s.bin", "application/zip", "zz".toByteArray(), text = true).contentMime)
    }

    @Test
    fun unknownExtensionIsLeftAlone() {
        val r = resolve("archive.xyz123", null, Fixtures.image("png"))
        assertEquals("archive.xyz123", r.displayName)
        assertEquals("image/png", r.contentMime)
        assertFalse(r.extensionAdded)
    }

    @Test
    fun emptyFileWithoutExtensionStaysOctetStream() {
        val r = resolve("blank", null, ByteArray(0))
        assertEquals("blank", r.displayName)
        assertEquals(MimeTypes.OCTET_STREAM, r.contentMime)
    }

    @Test
    fun containerRefinementOnlyTouchesGenericZipAndAddedExtensions() {
        val generic = ResolvedName("x.zip", MimeSniffer.ZIP, FileKind.ARCHIVE, extensionAdded = false)
        val refined = IncomingNaming.refineWithContainer(generic, "application/epub+zip")
        assertEquals("x.zip", refined.displayName, "a user's own .zip name is kept")
        assertEquals("application/epub+zip", refined.contentMime)
        val added = ResolvedName("x.zip", MimeSniffer.ZIP, FileKind.ARCHIVE, extensionAdded = true)
        assertEquals("x.epub", IncomingNaming.refineWithContainer(added, "application/epub+zip").displayName)
        val pdf = ResolvedName("x.pdf", "application/pdf", FileKind.PDF, false)
        assertEquals(pdf, IncomingNaming.refineWithContainer(pdf, "application/epub+zip"))
        assertEquals(generic, IncomingNaming.refineWithContainer(generic, null))
        assertEquals(generic, IncomingNaming.refineWithContainer(generic, MimeSniffer.ZIP))
    }

    @Test
    fun compatibilityRules() {
        assertTrue(IncomingNaming.compatible(MimeSniffer.ZIP, "application/vnd.android.package-archive"))
        assertTrue(IncomingNaming.compatible(MimeSniffer.OLE, "application/msword"))
        assertTrue(IncomingNaming.compatible(MimeSniffer.TEXT, "text/csv"))
        assertTrue(IncomingNaming.compatible(MimeSniffer.XML, "image/svg+xml"))
        assertTrue(IncomingNaming.compatible("video/mp4", "audio/mp4"))
        assertTrue(IncomingNaming.compatible("image/tiff", "image/x-adobe-dng"))
        assertTrue(IncomingNaming.compatible("application/pdf", "application/postscript"))
        assertFalse(IncomingNaming.compatible("image/jpeg", "application/pdf"))
        assertFalse(IncomingNaming.compatible(MimeSniffer.ZIP, "application/pdf"))
        assertFalse(IncomingNaming.compatible(MimeSniffer.TEXT, "image/png"))
    }
}
