package app.grabdrop.core.files

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * Turns a name chosen by another device into one that is safe to create locally.
 *
 * The name comes from the network, so it may contain path separators ("../../x"),
 * control characters, characters FAT/exFAT storage rejects, or bidirectional overrides
 * that make "invoice‮fdp.exe" display as "invoiceexe.pdf". All of those are removed.
 */
object FileNames {
    /** Leaves headroom under the usual 255-byte limit for a " (9999)" duplicate suffix. */
    const val MAX_NAME_BYTES = 200
    private const val MAX_EXTENSION_CHARS = 16

    private val FORBIDDEN = setOf('"', '*', ':', '<', '>', '?', '|', '\\', '/')

    private val RESERVED_WINDOWS_NAMES: Set<String> = HashSet<String>().apply {
        addAll(listOf("con", "prn", "aux", "nul", "clock$"))
        for (i in 1..9) { add("com$i"); add("lpt$i") }
    }

    private fun isInvisibleOrBidi(cp: Int): Boolean =
        cp in 0x202a..0x202e || cp in 0x2066..0x2069 || cp == 0x200e || cp == 0x200f ||
            cp == 0x061c || cp == 0x200b || cp == 0xfeff || cp == 0x2028 || cp == 0x2029 ||
            cp == 0x180e || cp in 0x2060..0x2064

    fun sanitize(raw: String, fallback: String = "file"): String {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val lastSegment = normalized.substringAfterLast('/').substringAfterLast('\\')
        val sb = StringBuilder(lastSegment.length)
        var i = 0
        while (i < lastSegment.length) {
            val cp = lastSegment.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp < 0x20 || cp in 0x7f..0x9f -> Unit
                cp in 0xd800..0xdfff -> Unit // lone surrogate
                isInvisibleOrBidi(cp) -> Unit
                cp < 0x80 && cp.toChar() in FORBIDDEN -> sb.append('_')
                else -> sb.appendCodePoint(cp)
            }
        }
        var name = trimDotsAndSpaces(sb.toString())
        if (name.isEmpty()) name = fallback
        val base = split(name).first
        if (base.lowercase(Locale.ROOT) in RESERVED_WINDOWS_NAMES) name = "_$name"
        return fit(name, MAX_NAME_BYTES)
    }

    /** Splits "photo.final.JPG" into ("photo.final", ".JPG"). The extension part may be empty. */
    fun split(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name to ""
        val ext = name.substring(dot + 1)
        if (ext.length > MAX_EXTENSION_CHARS || !ext.all { it.code < 128 && it.isLetterOrDigit() }) return name to ""
        return name.substring(0, dot) to name.substring(dot)
    }

    fun withExtension(name: String, extension: String): String {
        require(extension.isNotEmpty() && extension.length <= MAX_EXTENSION_CHARS) { "bad extension" }
        return fit(name + "." + extension, MAX_NAME_BYTES)
    }

    /** Replaces the extension of [name] (or adds one when it has none). */
    fun replaceExtension(name: String, extension: String): String = withExtension(split(name).first, extension)

    /**
     * Returns [name] if it is free, otherwise "name (1).ext", "name (2).ext", ...
     * A name that already ends in " (n)" continues counting from n.
     */
    fun uniquify(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val (base, ext) = split(name)
        val match = Regex("^(.*) \\((\\d{1,4})\\)$").find(base)
        val stem = match?.groupValues?.get(1) ?: base
        val start = match?.groupValues?.get(2)?.toInt()?.plus(1) ?: 1
        for (n in start..9999) {
            val candidate = withSuffix(stem, " ($n)", ext)
            if (!exists(candidate)) return candidate
        }
        while (true) {
            val candidate = withSuffix(stem, " (" + UUID.randomUUID().toString().substring(0, 8) + ")", ext)
            if (!exists(candidate)) return candidate
        }
    }

    fun utf8Length(s: String): Int {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            bytes += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
        }
        return bytes
    }

    private fun withSuffix(stem: String, suffix: String, ext: String): String {
        val room = MAX_NAME_BYTES - utf8Length(suffix) - utf8Length(ext)
        var s = truncateBytes(stem, maxOf(room, 1))
        s = trimDotsAndSpaces(s).ifEmpty { "file" }
        return s + suffix + ext
    }

    /** Shortens [name] to at most [maxBytes] UTF-8 bytes, keeping its extension intact. */
    private fun fit(name: String, maxBytes: Int): String {
        if (utf8Length(name) <= maxBytes) return name
        val (base, ext) = split(name)
        val extBytes = utf8Length(ext)
        if (extBytes >= maxBytes) return trimDotsAndSpaces(truncateBytes(name, maxBytes)).ifEmpty { "file" }
        val shortened = trimDotsAndSpaces(truncateBytes(base, maxBytes - extBytes)).ifEmpty { "file" }
        return shortened + ext
    }

    /** Truncates at a code point boundary so a multi-byte character or surrogate pair is never split. */
    private fun truncateBytes(s: String, maxBytes: Int): String {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val len = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + len > maxBytes) break
            bytes += len
            i += Character.charCount(cp)
        }
        return s.substring(0, i)
    }

    private fun trimDotsAndSpaces(s: String): String = s.trim { it == ' ' || it == '.' || it == ' ' }
}
