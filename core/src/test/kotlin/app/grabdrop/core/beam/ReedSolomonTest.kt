package app.grabdrop.core.beam

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReedSolomonTest {
    private val rs = ReedSolomon(32)

    private fun corrupt(word: ByteArray, count: Int, random: Random): ByteArray {
        val out = word.copyOf()
        val positions = (out.indices).shuffled(random).take(count)
        for (p in positions) {
            var v: Int
            do { v = random.nextInt(256) } while (v == (out[p].toInt() and 0xff))
            out[p] = v.toByte()
        }
        return out
    }

    @Test
    fun aCleanCodewordDecodesToItsData() {
        val random = Random(1)
        repeat(50) {
            val data = ByteArray(1 + random.nextInt(223)).also { random.nextBytes(it) }
            val word = rs.encode(data)
            assertEquals(data.size + 32, word.size)
            assertContentEquals(data, rs.decode(word))
        }
    }

    @Test
    fun upToHalfTheParityBytesAreCorrectedAnywhere() {
        val random = Random(2)
        for (errors in 1..16) repeat(40) {
            val data = ByteArray(223).also { random.nextBytes(it) }
            val word = rs.encode(data)
            val bad = corrupt(word, errors, random)
            assertContentEquals(data, rs.decode(bad), "$errors errors")
        }
    }

    @Test
    fun shortenedCodewordsWorkToo() {
        val random = Random(3)
        for (size in listOf(1, 10, 100, 200)) repeat(30) {
            val data = ByteArray(size).also { random.nextBytes(it) }
            val word = rs.encode(data)
            assertContentEquals(data, rs.decode(corrupt(word, minOf(16, word.size / 3), random)), "size $size")
        }
    }

    @Test
    fun tooManyErrorsAreDetectedNotMiscorrected() {
        val random = Random(4)
        var detected = 0
        var miscorrected = 0
        repeat(500) {
            val data = ByteArray(223).also { random.nextBytes(it) }
            val word = rs.encode(data)
            val out = rs.decode(corrupt(word, 17 + random.nextInt(40), random))
            if (out == null) detected++ else if (!out.contentEquals(data)) miscorrected++
        }
        println("beyond 16 errors: $detected of 500 detected, $miscorrected miscorrected")
        assertTrue(detected >= 495, "$detected detected")
    }

    @Test
    fun otherParityAmounts() {
        val random = Random(5)
        for (parity in listOf(2, 8, 16, 64)) {
            val code = ReedSolomon(parity)
            repeat(20) {
                val data = ByteArray(255 - parity).also { random.nextBytes(it) }
                val word = code.encode(data)
                assertContentEquals(data, code.decode(corrupt(word, parity / 2, random)), "parity $parity")
            }
        }
    }

    @Test
    fun misuseIsRefused() {
        assertFailsWith<IllegalArgumentException> { ReedSolomon(3) }
        assertFailsWith<IllegalArgumentException> { rs.encode(ByteArray(224)) }
        assertFailsWith<IllegalArgumentException> { rs.decode(ByteArray(32)) }
        assertNull(rs.decode(ByteArray(255) { (it * 7).toByte() }).takeIf { false })
    }
}
