package app.grabdrop.core.files

import app.grabdrop.core.util.Utf8
import java.util.Locale

/**
 * Identifies a file from its first bytes ("magic numbers"), independent of its name.
 *
 * Generic container results ([ZIP], [OLE], "application/xml", "text/plain") mean "this family,
 * subtype unknown"; callers refine them with the file name or [ZipInspector].
 */
object MimeSniffer {
    /** How many leading bytes give a reliable answer. */
    const val SAMPLE_BYTES = 8192

    const val ZIP = "application/zip"
    const val OLE = "application/x-ole-storage"
    const val TEXT = "text/plain"
    const val XML = "application/xml"

    fun sniff(head: ByteArray, length: Int = head.size): String? {
        val n = minOf(length, head.size)
        if (n <= 0) return null
        val b = Bytes(head, n)

        b.indexOf("%PDF-", 1024).let { if (it >= 0) return "application/pdf" }
        if (b.starts(0xff, 0xd8, 0xff)) return "image/jpeg"
        if (b.starts(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) return "image/png"
        if (b.ascii(0, "GIF87a") || b.ascii(0, "GIF89a")) return "image/gif"
        if (b.ascii(0, "RIFF") && n >= 12) {
            when {
                b.ascii(8, "WEBP") -> return "image/webp"
                b.ascii(8, "WAVE") -> return "audio/wav"
                b.ascii(8, "AVI ") -> return "video/x-msvideo"
            }
        }
        if (b.ascii(0, "FORM") && n >= 12 && (b.ascii(8, "AIFF") || b.ascii(8, "AIFC"))) return "audio/aiff"
        ftyp(b)?.let { return it }
        if (b.starts(0x1a, 0x45, 0xdf, 0xa3)) {
            return if (b.indexOf("webm", minOf(n, 64)) >= 0) "video/webm" else "video/x-matroska"
        }
        if (b.ascii(0, "OggS")) {
            return when {
                b.indexOf("OpusHead", minOf(n, 128)) >= 0 -> "audio/opus"
                b.indexOf("theora", minOf(n, 128)) >= 0 -> "video/ogg"
                else -> "audio/ogg"
            }
        }
        if (b.ascii(0, "fLaC")) return "audio/flac"
        if (b.ascii(0, "ID3")) return "audio/mpeg"
        if (b.ascii(0, "#!AMR")) return "audio/amr"
        if (b.ascii(0, "MThd")) return "audio/midi"
        if (b.ascii(0, "FLV") && n > 3 && b.u8(3) == 1) return "video/x-flv"
        if (b.starts(0x00, 0x00, 0x01, 0xba) || b.starts(0x00, 0x00, 0x01, 0xb3)) return "video/mpeg"
        if (n >= 377 && b.u8(0) == 0x47 && b.u8(188) == 0x47 && b.u8(376) == 0x47) return "video/mp2t"
        if (b.ascii(0, "II*\u0000") || b.ascii(0, "MM\u0000*")) return "image/tiff"
        if (b.ascii(0, "8BPS")) return "image/vnd.adobe.photoshop"
        if (b.starts(0xff, 0x0a) || b.starts(0x00, 0x00, 0x00, 0x0c, 0x4a, 0x58, 0x4c, 0x20)) return "image/jxl"
        if (isBmp(b)) return "image/bmp"
        if (isIco(b)) return "image/x-icon"
        zip(b)?.let { return it }
        if (b.starts(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07)) return "application/vnd.rar"
        if (b.starts(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c)) return "application/x-7z-compressed"
        if (b.starts(0x1f, 0x8b)) return "application/gzip"
        if (b.ascii(0, "BZh") && n > 3 && b.u8(3) in '1'.code..'9'.code) return "application/x-bzip2"
        if (b.starts(0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00)) return "application/x-xz"
        if (b.starts(0x28, 0xb5, 0x2f, 0xfd)) return "application/zstd"
        if (n >= 262 && b.ascii(257, "ustar")) return "application/x-tar"
        if (b.starts(0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1)) return OLE
        if (b.ascii(0, "SQLite format 3\u0000")) return "application/vnd.sqlite3"
        if (b.ascii(0, "wOFF")) return "font/woff"
        if (b.ascii(0, "wOF2")) return "font/woff2"
        if (b.ascii(0, "OTTO")) return "font/otf"
        if (b.starts(0x00, 0x01, 0x00, 0x00, 0x00) && n >= 12) return "font/ttf"
        if (b.ascii(0, "glTF")) return "model/gltf-binary"
        if (b.ascii(0, "%!PS")) return "application/postscript"
        if (b.ascii(0, "d8:announce")) return "application/x-bittorrent"
        if (isPortableExecutable(b)) return "application/x-msdownload"
        // UTF-16 byte order marks also satisfy the MPEG frame-sync test, so check them first.
        if (b.starts(0xff, 0xfe) || b.starts(0xfe, 0xff)) return TEXT
        mpegAudio(b)?.let { return it }
        return text(b)
    }

    // ISO base media: [size][ftyp][major brand][minor][compatible brands...]
    private fun ftyp(b: Bytes): String? {
        if (b.n < 12 || !b.ascii(4, "ftyp")) return null
        val boxSize = b.u32(0)
        val end = if (boxSize in 16..b.n.toLong()) boxSize.toInt() else minOf(b.n, 64)
        val brands = ArrayList<String>()
        brands.add(b.text(8, 4))
        var p = 16
        while (p + 4 <= end) {
            brands.add(b.text(p, 4))
            p += 4
        }
        fun has(vararg wanted: String) = brands.any { it in wanted }
        val major = brands[0]
        return when {
            major == "avif" || major == "avis" -> "image/avif"
            major in setOf("heic", "heix", "hevc", "hevx", "heim", "heis") -> "image/heic"
            major == "mif1" || major == "msf1" -> if (has("avif", "avis")) "image/avif" else if (has("heic", "heix")) "image/heic" else "image/heif"
            major == "M4A " || major == "M4B " || major == "M4P " -> "audio/mp4"
            major == "qt  " -> "video/quicktime"
            major.startsWith("3gp") || major.startsWith("3gr") || major.startsWith("3gs") -> "video/3gpp"
            major.startsWith("3g2") -> "video/3gpp2"
            major == "crx " -> "image/x-canon-cr3"
            major == "M4V " || major == "M4VH" || major == "M4VP" -> "video/x-m4v"
            else -> "video/mp4"
        }
    }

    private fun zip(b: Bytes): String? {
        if (!(b.starts(0x50, 0x4b, 0x03, 0x04) || b.starts(0x50, 0x4b, 0x05, 0x06) || b.starts(0x50, 0x4b, 0x07, 0x08))) return null
        if (!b.starts(0x50, 0x4b, 0x03, 0x04) || b.n < 30) return ZIP
        val method = b.u16le(8)
        val compressedSize = b.u32le(18)
        val nameLength = b.u16le(26)
        val extraLength = b.u16le(28)
        if (30 + nameLength > b.n) return ZIP
        val name = b.text(30, nameLength)
        if (name == "mimetype" && method == 0 && compressedSize in 1L..100L) {
            val start = 30 + nameLength + extraLength
            if (start + compressedSize <= b.n) {
                val declared = b.text(start, compressedSize.toInt()).trim()
                if (MimeTypes.normalize(declared) != null) return declared.lowercase(Locale.ROOT)
            }
        }
        return when {
            name.startsWith("word/") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            name.startsWith("xl/") -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            name.startsWith("ppt/") -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> ZIP
        }
    }

    private fun isBmp(b: Bytes): Boolean {
        if (b.n < 18 || !b.ascii(0, "BM")) return false
        return b.u32le(14) in setOf(12L, 40L, 52L, 56L, 64L, 108L, 124L)
    }

    private fun isIco(b: Bytes): Boolean {
        if (b.n < 22 || !b.starts(0x00, 0x00, 0x01, 0x00)) return false
        val count = b.u16le(4)
        return count in 1..64 && b.u8(9) == 0 && (b.u16le(10) in 0..1)
    }

    private fun isPortableExecutable(b: Bytes): Boolean {
        if (b.n < 64 || !b.ascii(0, "MZ")) return false
        val peOffset = b.u32le(0x3c)
        return peOffset in 64..(b.n - 4).toLong() && b.ascii(peOffset.toInt(), "PE\u0000\u0000")
    }

    // A raw MPEG audio stream starts with an 11-bit frame sync; ADTS AAC uses layer bits 00.
    private fun mpegAudio(b: Bytes): String? {
        if (b.n < 4 || b.u8(0) != 0xff || (b.u8(1) and 0xe0) != 0xe0) return null
        val version = (b.u8(1) ushr 3) and 0x3
        val layer = (b.u8(1) ushr 1) and 0x3
        if (version == 1) return null // reserved
        if (layer == 0) {
            return if ((b.u8(1) and 0xf6) == 0xf0) "audio/aac" else null
        }
        if (layer == 3) return null // Layer I: obsolete, and a common false positive on random data
        val bitrateIndex = b.u8(2) ushr 4
        val sampleRateIndex = (b.u8(2) ushr 2) and 0x3
        if (bitrateIndex == 0xf || sampleRateIndex == 0x3) return null
        return "audio/mpeg"
    }

    private fun text(b: Bytes): String? {
        // UTF-16 with a byte order mark.
        if (b.starts(0xff, 0xfe) || b.starts(0xfe, 0xff)) return TEXT
        val start = if (b.starts(0xef, 0xbb, 0xbf)) 3 else 0
        for (i in start until b.n) if (b.u8(i) == 0) return null
        if (!Utf8.isValid(b.bytes, b.n, allowTruncatedTail = true)) return null
        var control = 0
        for (i in start until b.n) {
            val c = b.u8(i)
            if (c < 0x20 && c != 0x09 && c != 0x0a && c != 0x0d && c != 0x0c) control++
        }
        if (control * 100 > (b.n - start) * 2) return null // more than 2% control bytes: binary

        val head = b.text(start, minOf(b.n - start, 1024)).trimStart().lowercase(Locale.ROOT)
        return when {
            head.startsWith("begin:vcard") -> "text/vcard"
            head.startsWith("begin:vcalendar") -> "text/calendar"
            head.startsWith("{\\rtf") -> "application/rtf"
            head.startsWith("<?xml") -> when {
                head.contains("<svg") -> "image/svg+xml"
                head.contains("<gpx") -> "application/gpx+xml"
                head.contains("<kml") -> "application/vnd.google-earth.kml+xml"
                head.contains("<html") -> "text/html"
                else -> XML
            }
            head.startsWith("<svg") -> "image/svg+xml"
            head.startsWith("<!doctype html") || head.startsWith("<html") -> "text/html"
            else -> TEXT
        }
    }

    private class Bytes(val bytes: ByteArray, val n: Int) {
        fun u8(i: Int): Int = bytes[i].toInt() and 0xff

        fun starts(vararg values: Int): Boolean {
            if (n < values.size) return false
            for (i in values.indices) if (u8(i) != values[i]) return false
            return true
        }

        fun ascii(offset: Int, s: String): Boolean {
            if (offset < 0 || offset + s.length > n) return false
            for (i in s.indices) if (u8(offset + i) != s[i].code) return false
            return true
        }

        fun indexOf(s: String, limit: Int): Int {
            val max = minOf(limit, n) - s.length
            for (i in 0..max) if (ascii(i, s)) return i
            return -1
        }

        fun text(offset: Int, length: Int): String {
            val len = maxOf(0, minOf(length, n - offset))
            return String(bytes, offset, len, Charsets.ISO_8859_1)
        }

        fun u16le(i: Int): Int = u8(i) or (u8(i + 1) shl 8)
        fun u32le(i: Int): Long = (u16le(i).toLong()) or (u16le(i + 2).toLong() shl 16)
        fun u32(i: Int): Long = (u8(i).toLong() shl 24) or (u8(i + 1).toLong() shl 16) or (u8(i + 2).toLong() shl 8) or u8(i + 3).toLong()
    }
}
