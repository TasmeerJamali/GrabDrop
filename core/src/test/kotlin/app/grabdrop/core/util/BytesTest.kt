package app.grabdrop.core.util

import java.nio.charset.CharacterCodingException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BytesTest {
    @Test
    fun hexRoundTrip() {
        val all = ByteArray(256) { it.toByte() }
        val hex = Hex.encode(all)
        assertEquals(512, hex.length)
        assertTrue(hex.startsWith("000102") && hex.endsWith("fdfeff"))
        assertContentEquals(all, Hex.decode(hex))
        assertContentEquals(all, Hex.decode(hex.uppercase()))
        assertEquals("", Hex.encode(ByteArray(0)))
    }

    @Test
    fun hexRejectsBadInput() {
        assertFailsWith<IllegalArgumentException> { Hex.decode("abc") }
        assertFailsWith<IllegalArgumentException> { Hex.decode("zz") }
        assertTrue(Hex.isLowerHex("0123456789abcdef", 16))
        assertFalse(Hex.isLowerHex("0123456789ABCDEF", 16))
        assertFalse(Hex.isLowerHex("0123", 16))
        assertFalse(Hex.isLowerHex("012345678g", 10))
    }

    @Test
    fun sha256KnownVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc".toByteArray()))
    }

    @Test
    fun strictUtf8Decoding() {
        assertEquals("héllo 😀", Utf8.decodeStrict("héllo 😀".toByteArray()))
        val malformed = listOf(
            byteArrayOf(0xc3.toByte()), // truncated
            byteArrayOf(0xc0.toByte(), 0x80.toByte()), // overlong NUL
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), // encoded surrogate
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()), // above U+10FFFF
            byteArrayOf(0xff.toByte()),
        )
        for (m in malformed) assertFailsWith<CharacterCodingException> { Utf8.decodeStrict(m) }
    }

    @Test
    fun utf8Validation() {
        assertTrue(Utf8.isValid("plain ascii".toByteArray()))
        assertTrue(Utf8.isValid("日本語 и русский 🙂".toByteArray()))
        assertTrue(Utf8.isValid(ByteArray(0)))
        val emoji = "a😀".toByteArray() // 61 f0 9f 98 80
        assertFalse(Utf8.isValid(emoji, 3), "cut inside a character")
        assertTrue(Utf8.isValid(emoji, 3, allowTruncatedTail = true), "a cut sample may still be text")
        assertFalse(Utf8.isValid(byteArrayOf(0x61, 0xc3.toByte(), 0x41), 3, allowTruncatedTail = true), "a broken sequence in the middle is not a cut")
        assertFalse(Utf8.isValid(byteArrayOf(0xe0.toByte(), 0x80.toByte(), 0x80.toByte())), "overlong 3-byte")
        assertFalse(Utf8.isValid(byteArrayOf(0xed.toByte(), 0xb0.toByte(), 0x80.toByte())), "surrogate")
        assertFalse(Utf8.isValid(byteArrayOf(0xf0.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte())), "overlong 4-byte")
        assertFalse(Utf8.isValid(byteArrayOf(0xc1.toByte(), 0xbf.toByte())), "overlong 2-byte")
        assertFalse(Utf8.isValid(byteArrayOf(0x80.toByte())), "lone continuation byte")
    }

    @Test
    fun manualClock() {
        val c = ManualClock(100)
        c.advance(50)
        assertEquals(150, c.millis())
        c.set(10)
        assertEquals(10, c.millis())
        assertFailsWith<IllegalArgumentException> { c.advance(-1) }
    }
}
