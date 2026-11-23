package app.grabdrop.core.util

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = DIGITS[v ushr 4]
            out[i * 2 + 1] = DIGITS[v and 0x0f]
        }
        return String(out)
    }

    fun decode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex length must be even" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = ((digit(hex[i * 2]) shl 4) or digit(hex[i * 2 + 1])).toByte()
        }
        return out
    }

    /** True when [s] is exactly [length] lowercase hexadecimal characters. */
    fun isLowerHex(s: String, length: Int): Boolean =
        s.length == length && s.all { it in '0'..'9' || it in 'a'..'f' }

    private fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalArgumentException("invalid hex character '$c'")
    }
}

object Sha256 {
    fun digest(): MessageDigest = MessageDigest.getInstance("SHA-256")
    fun of(bytes: ByteArray): ByteArray = digest().digest(bytes)
    fun hex(bytes: ByteArray): String = Hex.encode(of(bytes))
}

object Utf8 {
    /** Decodes UTF-8, rejecting malformed sequences instead of substituting U+FFFD. */
    @Throws(CharacterCodingException::class)
    fun decodeStrict(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()

    /**
     * True when the first [length] bytes are valid UTF-8 (no overlong forms, no encoded
     * surrogates, nothing above U+10FFFF). A multi-byte sequence cut off by the end of
     * the buffer counts as valid only when [allowTruncatedTail] is set, so a file header
     * sample that happens to end mid-character is still recognised as text.
     */
    fun isValid(bytes: ByteArray, length: Int = bytes.size, allowTruncatedTail: Boolean = false): Boolean {
        var i = 0
        while (i < length) {
            val b = bytes[i].toInt() and 0xff
            val need = when {
                b < 0x80 -> 0
                b in 0xc2..0xdf -> 1
                b in 0xe0..0xef -> 2
                b in 0xf0..0xf4 -> 3
                else -> return false
            }
            val available = length - i - 1
            val check = minOf(need, available)
            for (k in 1..check) {
                val c = bytes[i + k].toInt() and 0xff
                if ((c and 0xc0) != 0x80) return false
                if (k == 1) {
                    if (b == 0xe0 && c < 0xa0) return false // overlong 3-byte
                    if (b == 0xed && c > 0x9f) return false // UTF-16 surrogate
                    if (b == 0xf0 && c < 0x90) return false // overlong 4-byte
                    if (b == 0xf4 && c > 0x8f) return false // above U+10FFFF
                }
            }
            if (available < need) return allowTruncatedTail
            i += need + 1
        }
        return true
    }
}
