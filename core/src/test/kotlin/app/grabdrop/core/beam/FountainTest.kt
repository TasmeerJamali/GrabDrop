package app.grabdrop.core.beam

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FountainTest {
    private fun data(n: Int, seed: Long = 1) = ByteArray(n).also { Random(seed).nextBytes(it) }

    /** Feeds symbols in [order] until complete; returns how many were offered. */
    private fun feed(enc: FountainEncoder, dec: FountainDecoder, order: Sequence<Long>, limit: Int = enc.k * 3): Int {
        var n = 0
        for (esi in order) {
            if (dec.isComplete || n >= limit) break
            dec.add(esi, enc.symbol(esi))
            n++
        }
        return n
    }

    @Test
    fun everyDataSymbolIsEnoughAndExact() {
        val d = data(10_000)
        val enc = FountainEncoder(d, 256, seed = 42)
        val dec = FountainDecoder(enc.k, 256, d.size.toLong(), seed = 42)
        assertEquals(40, enc.k)
        feed(enc, dec, (0L until enc.k).asSequence())
        assertTrue(dec.isComplete)
        assertContentEquals(d, dec.result())
    }

    @Test
    fun lostSymbolsAreMadeUpByRepairSymbols() {
        for ((loss, seed) in listOf(0.1 to 3L, 0.3 to 4L, 0.5 to 5L)) {
            val d = data(300_000, seed)
            val enc = FountainEncoder(d, 512, seed)
            val dec = FountainDecoder(enc.k, 512, d.size.toLong(), seed)
            val random = Random(seed)
            // The receiver catches each symbol with probability 1 - loss: data first, then repairs forever.
            val caught = generateSequence(0L) { it + 1 }.filter { random.nextDouble() >= loss }
            val used = feed(enc, dec, caught, limit = enc.k * 4)
            assertTrue(dec.isComplete, "loss $loss: not complete after $used symbols (k ${enc.k}, solved ${dec.solved})")
            assertContentEquals(d, dec.result())
            val overhead = used.toDouble() / enc.k
            println("loss %.0f%%: %d symbols caught for k = %d (%.3f k)".format(loss * 100, used, enc.k, overhead))
            assertTrue(overhead < 1.25, "loss $loss: overhead $overhead")
        }
    }

    @Test
    fun aReceiverThatMissedTheWholeStartNeedsOnlyRepairSymbols() {
        val d = data(200_000, 9)
        val enc = FountainEncoder(d, 400, 9)
        val dec = FountainDecoder(enc.k, 400, d.size.toLong(), 9)
        val used = feed(enc, dec, generateSequence(enc.k.toLong()) { it + 1 }, limit = enc.k * 3)
        assertTrue(dec.isComplete, "solved ${dec.solved} of ${enc.k} after $used repairs")
        assertContentEquals(d, dec.result())
        assertTrue(used < enc.k * 1.3, "repairs needed: $used for k ${enc.k}")
    }

    @Test
    fun orderAndDuplicatesDoNotMatter() {
        val d = data(50_000, 11)
        val enc = FountainEncoder(d, 300, 11)
        val dec = FountainDecoder(enc.k, 300, d.size.toLong(), 11)
        val ids = (0L until enc.k * 2L).toMutableList()
        ids.shuffle(Random(11))
        var dupes = 0
        for (esi in ids) {
            if (dec.isComplete) break
            assertTrue(dec.add(esi, enc.symbol(esi)))
            if (!dec.isComplete) assertFalse(dec.add(esi, enc.symbol(esi)), "a second copy is not new").also { dupes++ }
        }
        assertTrue(dec.isComplete)
        assertContentEquals(d, dec.result())
        assertTrue(dupes > 0)
    }

    @Test
    fun oddLengthsAndEmptyData() {
        for (n in listOf(0, 1, 255, 256, 257, 1023)) {
            val d = data(n, n.toLong())
            val enc = FountainEncoder(d, 256, 7)
            val dec = FountainDecoder(enc.k, 256, n.toLong(), 7)
            feed(enc, dec, generateSequence(0L) { it + 1 })
            assertTrue(dec.isComplete, "length $n")
            assertContentEquals(d, dec.result(), "length $n")
        }
    }

    @Test
    fun bothEndsAgreeOnlyWithTheSameSeed() {
        val d = data(20_000, 13)
        val enc = FountainEncoder(d, 200, 1234)
        val wrong = FountainDecoder(enc.k, 200, d.size.toLong(), 999)
        // Repairs only, so the seed matters.
        feed(enc, wrong, generateSequence(enc.k.toLong()) { it + 1 }, limit = enc.k * 2)
        assertTrue(!wrong.isComplete || !d.contentEquals(wrong.result()), "a decoder with another seed must not rebuild it")
    }

    @Test
    fun fiveThousandSymbolsWithAQuarterLostDecodeQuickly() {
        val d = data(5_000 * 256, 17)
        val enc = FountainEncoder(d, 256, 17)
        val dec = FountainDecoder(enc.k, 256, d.size.toLong(), 17)
        val random = Random(17)
        val started = System.nanoTime()
        val used = feed(enc, dec, generateSequence(0L) { it + 1 }.filter { random.nextDouble() >= 0.25 }, limit = enc.k * 3)
        val ms = (System.nanoTime() - started) / 1_000_000
        println("k = ${enc.k}, 25% lost: $used symbols, $ms ms including encoding")
        assertTrue(dec.isComplete)
        assertContentEquals(d, dec.result())
        assertTrue(ms < 20_000, "$ms ms")
    }

    /**
     * A receiver that joins late on the largest block gets nothing but repair symbols: it must still
     * finish, in few symbols, without its stored equations growing past twice the unknowns (the bound
     * that keeps a phone's memory sane, and a hostile beam's too). Joining after 1.5 k repairs went by
     * (measured 1.27 k) and just as the repairs begin (measured 1.48 k).
     */
    @Test
    fun aLateJoinerOnTheLargestBlockFinishesWithBoundedMemory() {
        lateJoiner(startAt = 2.5, within = 1.35)
        lateJoiner(startAt = 1.0, within = 1.6)
    }

    private fun lateJoiner(startAt: Double, within: Double) {
        val k = 16_000
        val data = ByteArray(k * 205).also { java.util.Random(77).nextBytes(it) }
        val enc = FountainEncoder(data, 205, 0x1234)
        val dec = FountainDecoder(enc.k, 205, data.size.toLong(), 0x1234)
        val first = (k * startAt).toLong()
        var esi = first
        val started = System.nanoTime()
        while (!dec.isComplete) {
            dec.add(esi, enc.symbol(esi))
            esi++
            assertTrue(esi - first < k * 2, "never finished: ${dec.solved} of $k")
            val cap = 2 * (k - dec.solved) + 256
            assertTrue(dec.stored <= cap + cap / 10 + 1, "stored ${dec.stored} equations for ${k - dec.solved} unknowns")
        }
        val used = esi - first
        println("late joiner from ${startAt}k, k = $k: $used repair symbols (${"%.3f".format(used.toDouble() / k)} k) in ${(System.nanoTime() - started) / 1_000_000} ms")
        assertContentEquals(data, dec.result())
        assertTrue(used < k * within, "$used symbols for k = $k")
    }

    @Test
    fun misuseIsRefused() {
        val enc = FountainEncoder(ByteArray(1000), 100, 1)
        val dec = FountainDecoder(enc.k, 100, 1000, 1)
        assertFailsWith<IllegalArgumentException> { dec.add(0, ByteArray(99)) }
        assertFailsWith<IllegalArgumentException> { enc.symbol(-1) }
        assertFailsWith<IllegalArgumentException> { FountainDecoder(10, 100, 1001, 1) }
        assertFailsWith<IllegalArgumentException> { FountainEncoder(ByteArray(Fountain.MAX_SYMBOLS * 10 + 1), 10, 1) }
        assertFailsWith<IllegalStateException> { dec.result() }
    }
}
