package app.grabdrop.core.beam

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A fountain code: turns data into an endless stream of numbered symbols, any K-and-a-little of which
 * rebuild it. It is what lets GrabDrop send with no radio at all: light from a screen into a camera,
 * or sound from a speaker into a microphone, go one way only, frames are lost or caught half drawn, and
 * the receiver may start watching late. The sender never needs to hear back; the receiver keeps every
 * symbol it catches, from any channel, in any order, until it has enough.
 *
 * Systematic LT code (Luby, "LT codes", FOCS 2002) with a robust soliton degree distribution: symbols
 * 0 until K are the data itself, symbols from K on are each the XOR of a few data symbols chosen by a
 * generator seeded with the stream's seed and the symbol's number, so both ends agree without sending
 * the choice. Decoding peels (any equation with one unknown left solves it), and when peeling stalls
 * with enough equations in hand, finishes the rest by Gaussian elimination over GF(2).
 */
object Fountain {
    /** Most data symbols one stream carries: decoding stays quick on a phone. */
    const val MAX_SYMBOLS = 20_000

    /** a ^= b (a loop the JIT turns into wide XORs; core also runs on Android 8, so no VarHandle). */
    internal fun xorInto(a: ByteArray, b: ByteArray) {
        val n = min(a.size, b.size)
        for (i in 0 until n) a[i] = (a[i].toInt() xor b[i].toInt()).toByte()
    }

    /** The data symbols (K) for [length] bytes in symbols of [symbolSize] bytes. */
    fun symbolsFor(length: Long, symbolSize: Int): Int = max(1, ceil(length / symbolSize.toDouble()).toInt())

    /** A deterministic generator for one repair symbol's choices (SplitMix64). */
    internal class Rng(seed: Long) {
        private var state = seed

        fun nextLong(): Long {
            state += -0x61c8864680b583ebL
            var z = state
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }

        /** Uniform in [0, bound). */
        fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound).toInt()

        /** Uniform in [0, 1). */
        fun nextDouble(): Double = (nextLong() ushr 11) * (1.0 / (1L shl 53))
    }

    /**
     * The robust soliton distribution's cumulative weights for degrees 1..K (Luby 2002), with the
     * usual c = 0.1 and failure probability delta = 0.05.
     */
    internal class Degrees(private val k: Int) {
        private val cumulative: DoubleArray

        init {
            val c = 0.1
            val delta = 0.05
            val r = c * ln(k / delta) * sqrt(k.toDouble())
            val spike = max(1, min(k, (k / r).toInt()))
            val rho = DoubleArray(k + 1)
            rho[1] = 1.0 / k
            for (d in 2..k) rho[d] = 1.0 / (d.toDouble() * (d - 1))
            val tau = DoubleArray(k + 1)
            for (d in 1 until spike) tau[d] = r / (d.toDouble() * k)
            if (spike in 1..k) tau[spike] = r * ln(r / delta) / k
            var sum = 0.0
            for (d in 1..k) sum += rho[d] + max(0.0, tau[d])
            cumulative = DoubleArray(k + 1)
            var acc = 0.0
            for (d in 1..k) {
                acc += (rho[d] + max(0.0, tau[d])) / sum
                cumulative[d] = acc
            }
        }

        fun sample(u: Double): Int {
            var lo = 1
            var hi = k
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (cumulative[mid] < u) lo = mid + 1 else hi = mid
            }
            return lo
        }
    }

    /**
     * How many data symbols a dense repair symbol combines: an eighth of them, 16 to 512. Dense symbols
     * are what make a little loss cheap: when a receiver misses only a few data symbols, a sparse repair
     * symbol rarely touches one of them (it has to collect them like coupons), while a dense one almost
     * always touches several, and elimination solves the few unknowns from barely more symbols than
     * there are unknowns.
     */
    fun denseDegree(k: Int): Int = min(k, max(16, min(512, k / 8)))

    /**
     * Whether repair symbol [esi] of a [k]-symbol stream is dense: every second one for a small stream
     * and for the first half k of a large one's repairs, then every eighth. The first repairs serve the
     * usual receiver, which caught most data symbols and misses a few (dense symbols and elimination
     * finish that cheaply); later ones serve a receiver that joined after the data symbols went by, which
     * must peel its way through on soliton symbols (elimination only takes over for the last few thousand
     * unknowns), and dense symbols do not peel. Measured on 16,000 symbols: catching from the start with
     * a fifth lost, 1.06 k symbols; joining after 1.5 k repairs, 1.27 k (dense every second throughout:
     * 1.06 k and 2.2 k; every eighth throughout: 1.18 k and 1.27 k).
     */
    fun isDense(esi: Long, k: Int): Boolean = esi % (if (k <= DENSE_OFTEN_UP_TO || esi < 3L * k / 2) 2 else 8) == 0L

    /** Streams of up to this many data symbols get a dense repair symbol every second one throughout. */
    const val DENSE_OFTEN_UP_TO = 3_000

    /**
     * Which data symbols repair symbol [esi] (at least K) combines, for a stream of [k] data symbols.
     * Some repairs are dense (see [isDense] and [denseDegree]); the others follow the robust soliton,
     * whose low degrees let a receiver that missed everything peel its way through a large stream.
     */
    internal fun neighbours(esi: Long, k: Int, seed: Long, degrees: Degrees): IntArray {
        val rng = Rng(seed * 0x9E3779B97F4A7C15uL.toLong() + esi)
        val soliton = degrees.sample(rng.nextDouble())
        val d = if (isDense(esi, k)) denseDegree(k) else soliton
        if (d >= k) return IntArray(k) { it }
        // Floyd's algorithm: d distinct indices.
        val chosen = HashSet<Int>(d * 2)
        for (j in k - d until k) {
            val t = rng.nextInt(j + 1)
            if (!chosen.add(t)) chosen.add(j)
        }
        return chosen.toIntArray().also { it.sort() }
    }
}

/** Makes the symbols of one stream from [data][[offset] until [offset] + [length]]. Padded with zeros to whole symbols. */
class FountainEncoder(
    private val data: ByteArray,
    val symbolSize: Int,
    val seed: Long,
    private val offset: Int = 0,
    private val length: Int = data.size - offset,
) {
    val k: Int = Fountain.symbolsFor(length.toLong(), symbolSize)
    private val degrees = Fountain.Degrees(k)

    init {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "slice out of bounds" }
        require(symbolSize > 0) { "symbol size must be positive" }
        require(k <= Fountain.MAX_SYMBOLS) { "too many symbols: $k (most ${Fountain.MAX_SYMBOLS}); use larger symbols" }
    }

    /** Symbol number [esi]: data for esi < K, else a repair combination. */
    fun symbol(esi: Long): ByteArray {
        require(esi >= 0) { "symbol numbers start at 0" }
        val out = ByteArray(symbolSize)
        if (esi < k) {
            copySource(esi.toInt(), out)
        } else {
            val tmp = ByteArray(symbolSize)
            for (n in Fountain.neighbours(esi, k, seed, degrees)) {
                copySource(n, tmp)
                Fountain.xorInto(out, tmp)
            }
        }
        return out
    }

    private fun copySource(index: Int, into: ByteArray) {
        val from = index * symbolSize
        val n = min(symbolSize, length - from).coerceAtLeast(0)
        if (n > 0) System.arraycopy(data, offset + from, into, 0, n)
        for (i in n until symbolSize) into[i] = 0
    }
}

/**
 * Rebuilds a stream from whatever symbols arrive. [length] is the data's true length (the last symbol's
 * padding is cut off). Not thread-safe: feed it from one thread.
 */
class FountainDecoder(val k: Int, val symbolSize: Int, val length: Long, val seed: Long) {
    private val degrees = Fountain.Degrees(k)
    private val known = arrayOfNulls<ByteArray>(k)
    private var knownCount = 0

    /**
     * A repair symbol not yet used up: its data XORed with every known neighbour, and the unknown ones
     * left. The unknowns are a sorted array with the solved ones marked, about 5 bytes each (a set of
     * boxed numbers took about 50): a dense repair symbol has up to 512 of them.
     */
    private class Equation(private var nodes: IntArray, val data: ByteArray) {
        private var gone = BooleanArray(nodes.size)
        var size = nodes.size
            private set

        fun remove(u: Int): Boolean {
            val i = nodes.binarySearch(u)
            if (i < 0 || gone[i]) return false
            gone[i] = true
            size--
            return true
        }

        fun first(): Int {
            for (i in nodes.indices) if (!gone[i]) return nodes[i]
            error("no unknown left")
        }

        fun forEachUnknown(action: (Int) -> Unit) {
            for (i in nodes.indices) if (!gone[i]) action(nodes[i])
        }

        /** Used up or dropped: its memory goes (it may still sit in waiting lists, where it is skipped). */
        fun clear() {
            nodes = IntArray(0)
            gone = BooleanArray(0)
            size = 0
        }
    }

    private val equations = ArrayList<Equation>()
    /** For each data symbol, the equations it is still unknown in. */
    private val waiting = HashMap<Int, MutableList<Equation>>()
    private val seen = HashSet<Long>()
    /** Live equations at the last elimination that found too few independent ones. */
    private var triedWith = 0
    /** Equations stored since then (counted apart from [live], which peeling and dropping also change). */
    private var addedSinceTry = 0
    /** Equations still holding two or more unknowns. */
    private var live = 0

    val received: Int get() = seen.size

    /** Equations stored with two or more unknowns (for tests: memory stays bounded). */
    internal val stored: Int get() = live
    val solved: Int get() = knownCount
    val isComplete: Boolean get() = knownCount == k

    init {
        require(k in 1..Fountain.MAX_SYMBOLS) { "bad symbol count $k" }
        require(length in 0..k.toLong() * symbolSize) { "length does not fit $k symbols of $symbolSize bytes" }
    }

    /** Takes symbol [esi]; true if it was new. Completes as soon as the stream can be rebuilt. */
    fun add(esi: Long, symbol: ByteArray): Boolean {
        require(symbol.size == symbolSize) { "symbol of ${symbol.size} bytes, expected $symbolSize" }
        if (isComplete || !seen.add(esi)) return false
        if (esi < k) {
            learn(esi.toInt(), symbol.copyOf())
        } else {
            val data = symbol.copyOf()
            val nodes = Fountain.neighbours(esi, k, seed, degrees)  // sorted, and this call's own array
            var unknown = 0
            for (n in nodes) {
                val v = known[n]
                if (v != null) xorInto(data, v) else nodes[unknown++] = n
            }
            when (unknown) {
                0 -> Unit  // nothing new in it
                1 -> learn(nodes[0], data)
                else -> {
                    val e = Equation(nodes.copyOf(unknown), data)
                    equations.add(e)
                    live++
                    addedSinceTry++
                    e.forEachUnknown { u -> waiting.getOrPut(u) { ArrayList(2) }.add(e) }
                }
            }
        }
        // Peeling ran inside learn(); when it stalls with a few more equations than unknowns, eliminate
        // (and once that fails for want of independent equations, again only after 5% more arrive).
        // Memory stays bounded however the symbols come (a receiver that joined late, or a hostile
        // beam): once the stored equations pass twice the unknowns by a tenth, the densest make room.
        val cap = 2 * (k - knownCount) + EQUATION_SLACK
        if (live > cap + cap / 10) trimTo(cap - cap / 10)
        val missing = k - knownCount
        if (!isComplete && missing in 1..ELIMINATION_LIMIT) {
            if (live >= missing + 2 && (triedWith == 0 || addedSinceTry >= max(2, triedWith / 20))) {
                triedWith = live
                addedSinceTry = 0
                eliminate()
            }
        }
        return true
    }

    /** Drops the densest stored equations until [target] are left (one sort, now and then). */
    private fun trimTo(target: Int) {
        val byDensity = equations.filter { it.size >= 2 }.sortedByDescending { it.size }
        for (e in byDensity) {
            if (live <= target) break
            e.clear()
            live--
        }
        equations.removeAll { it.size == 0 }
    }

    /** The rebuilt data; only once complete. */
    fun result(): ByteArray {
        check(isComplete) { "not complete: $knownCount of $k symbols" }
        val out = ByteArray(length.toInt())
        for (i in 0 until k) {
            val from = i * symbolSize
            val n = min(symbolSize.toLong(), length - from).toInt()
            if (n > 0) System.arraycopy(known[i]!!, 0, out, from, n)
        }
        return out
    }

    private fun learn(index: Int, value: ByteArray) {
        // Iterative peeling: solving one symbol can leave other equations with a single unknown.
        val queue = ArrayDeque<Pair<Int, ByteArray>>()
        queue.addLast(index to value)
        while (queue.isNotEmpty()) {
            val (i, v) = queue.removeFirst()
            if (known[i] != null) continue
            known[i] = v
            knownCount++
            val list = waiting.remove(i) ?: continue
            for (e in list) {
                if (!e.remove(i)) continue
                xorInto(e.data, v)
                if (e.size == 1) {
                    val last = e.first()
                    e.clear()
                    live--
                    queue.addLast(last to e.data)
                }
            }
        }
        if (equations.size > 64 && equations.size > 4 * (k - knownCount + 1)) equations.removeAll { it.size == 0 }
    }

    /**
     * Gaussian elimination over GF(2) on the symbols still unknown: rows are the live equations, as
     * bit sets over the unknowns, carrying their data along. Solves everything if the equations span
     * the unknowns; otherwise leaves it for more symbols.
     */
    private fun eliminate() {
        val open = equations.filter { it.size > 0 }
        val unknowns = (0 until k).filter { known[it] == null }
        if (unknowns.isEmpty() || open.size < unknowns.size) return
        val column = HashMap<Int, Int>(unknowns.size * 2)
        unknowns.forEachIndexed { c, u -> column[u] = c }
        val words = (unknowns.size + 63) / 64
        val rows = Array(open.size) { LongArray(words) }
        val data = Array(open.size) { open[it].data.copyOf() }
        for ((r, e) in open.withIndex()) e.forEachUnknown { u ->
            val c = column[u]
            if (c != null) rows[r][c ushr 6] = rows[r][c ushr 6] or (1L shl (c and 63))
        }
        val pivotRow = IntArray(unknowns.size) { -1 }
        var next = 0
        for (c in unknowns.indices) {
            val w = c ushr 6
            val bit = 1L shl (c and 63)
            var p = -1
            for (r in next until rows.size) if (rows[r][w] and bit != 0L) { p = r; break }
            if (p < 0) return  // not enough independent equations yet
            if (p != next) {
                val tr = rows[p]; rows[p] = rows[next]; rows[next] = tr
                val td = data[p]; data[p] = data[next]; data[next] = td
            }
            for (r in rows.indices) {
                if (r != next && rows[r][w] and bit != 0L) {
                    val a = rows[r]
                    val b = rows[next]
                    for (x in w until words) a[x] = a[x] xor b[x]
                    xorInto(data[r], data[next])
                }
            }
            pivotRow[c] = next
            next++
        }
        for (c in unknowns.indices) {
            val u = unknowns[c]
            if (known[u] == null) {
                known[u] = data[pivotRow[c]]
                knownCount++
            }
        }
        equations.clear()
        waiting.clear()
        live = 0
    }

    private fun xorInto(a: ByteArray, b: ByteArray) = Fountain.xorInto(a, b)

    private companion object {
        /** Unknowns up to this many are finished by elimination (about a second of work on a phone). */
        const val ELIMINATION_LIMIT = 3_000

        /** Stored equations allowed beyond twice the unknowns before the densest makes room. */
        const val EQUATION_SLACK = 256
    }
}
