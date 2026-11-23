package app.grabdrop.core.beam

/**
 * Reed-Solomon over GF(2^8) (primitive polynomial x^8 + x^4 + x^3 + x^2 + 1, generator roots
 * alpha^0 .. alpha^(n-1)): appends [paritySymbols] bytes to up to 255 - [paritySymbols] data bytes, and
 * corrects up to paritySymbols / 2 bytes anywhere in the codeword. A camera reading a screen misreads a
 * few colour cells per frame (blur at an edge, glare, a pixel of moire); this turns those into nothing
 * instead of a lost symbol. Decoding: syndromes, Berlekamp-Massey, Chien search, Forney.
 */
class ReedSolomon(val paritySymbols: Int) {
    init {
        require(paritySymbols in 2..254 && paritySymbols % 2 == 0) { "parity symbols must be an even number from 2 to 254" }
    }

    private val generator: IntArray = run {
        var g = intArrayOf(1)
        for (i in 0 until paritySymbols) g = polyMul(g, intArrayOf(1, EXP[i]))
        g
    }

    /** The codeword: [data] followed by its parity bytes. [data] is at most 255 - paritySymbols bytes. */
    fun encode(data: ByteArray): ByteArray {
        require(data.size + paritySymbols <= 255) { "${data.size} data bytes do not fit one codeword" }
        val out = IntArray(data.size + paritySymbols)
        for (i in data.indices) out[i] = data[i].toInt() and 0xff
        // Polynomial division by the generator; the remainder is the parity.
        for (i in data.indices) {
            val coef = out[i]
            if (coef != 0) {
                for (j in 1 until generator.size) out[i + j] = out[i + j] xor mul(generator[j], coef)
            }
        }
        val result = ByteArray(out.size)
        for (i in data.indices) result[i] = data[i]
        for (i in data.size until out.size) result[i] = out[i].toByte()
        return result
    }

    /**
     * The data bytes of [codeword] with its errors corrected, or null when there are more errors than
     * the code can correct (detected with very high probability rather than miscorrected).
     */
    fun decode(codeword: ByteArray): ByteArray? {
        val n = codeword.size
        require(n in (paritySymbols + 1)..255) { "codeword of $n bytes" }
        val msg = IntArray(n) { codeword[it].toInt() and 0xff }
        val synd = IntArray(paritySymbols) { i -> polyEval(msg, EXP[i]) }
        if (synd.all { it == 0 }) return codeword.copyOf(n - paritySymbols)
        // Berlekamp-Massey (Massey 1969): the error locator C(x), coefficients lowest degree first, of
        // degree L, from the 2t syndromes.
        var c = IntArray(paritySymbols + 1).also { it[0] = 1 }
        var b = IntArray(paritySymbols + 1).also { it[0] = 1 }
        var l = 0
        var m = 1
        var lastD = 1
        for (r in 0 until paritySymbols) {
            var d = synd[r]
            for (i in 1..l) d = d xor mul(c[i], synd[r - i])
            if (d == 0) {
                m++
                continue
            }
            val coef = div(d, lastD)
            if (2 * l <= r) {
                val t = c.copyOf()
                for (i in 0..paritySymbols - m) if (b[i] != 0) c[i + m] = c[i + m] xor mul(coef, b[i])
                l = r + 1 - l
                b = t
                lastD = d
                m = 1
            } else {
                for (i in 0..paritySymbols - m) if (b[i] != 0) c[i + m] = c[i + m] xor mul(coef, b[i])
                m++
            }
        }
        val errLoc = c.copyOf(l + 1)
        val errors = l
        if (errors * 2 > paritySymbols) return null
        // Chien search: roots of the locator give the error positions.
        val positions = ArrayList<Int>(errors)
        for (i in 0 until n) {
            // Evaluate the locator at alpha^-(n-1-i): a root marks position i.
            val x = EXP[(255 - (n - 1 - i)) % 255]
            var v = 0
            var xp = 1
            for (c in errLoc) {
                v = v xor mul(c, xp)
                xp = mul(xp, x)
            }
            if (v == 0) positions.add(i)
        }
        if (positions.size != errors) return null
        // Forney: error magnitudes from the evaluator polynomial.
        val omega = IntArray(paritySymbols)
        for (i in 0 until paritySymbols) {
            var acc = 0
            for (j in 0..minOf(i, errLoc.size - 1)) acc = acc xor mul(errLoc[j], synd[i - j])
            omega[i] = acc
        }
        for (pos in positions) {
            val xi = EXP[(n - 1 - pos) % 255]
            val xiInv = inv(xi)
            var num = 0
            var xp = 1
            for (c in omega) {
                num = num xor mul(c, xp)
                xp = mul(xp, xiInv)
            }
            var den = 0
            xp = 1
            for (j in 1 until errLoc.size step 2) {
                // Formal derivative: only odd powers survive in characteristic 2.
                den = den xor mul(errLoc[j], powInv(xiInv, j - 1))
            }
            if (den == 0) return null
            val magnitude = mul(xi, div(num, den))
            msg[pos] = msg[pos] xor magnitude
        }
        // Check: a corrected codeword has all-zero syndromes.
        for (i in 0 until paritySymbols) if (polyEval(msg, EXP[i]) != 0) return null
        return ByteArray(n - paritySymbols) { msg[it].toByte() }
    }

    private fun powInv(x: Int, e: Int): Int {
        var r = 1
        repeat(e) { r = mul(r, x) }
        return r
    }

    companion object {
        private val EXP = IntArray(512)
        private val LOG = IntArray(256)

        init {
            var x = 1
            for (i in 0 until 255) {
                EXP[i] = x
                LOG[x] = i
                x = x shl 1
                if (x and 0x100 != 0) x = x xor 0x11d
            }
            for (i in 255 until 512) EXP[i] = EXP[i - 255]
        }

        internal fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
        internal fun div(a: Int, b: Int): Int {
            require(b != 0) { "division by zero" }
            return if (a == 0) 0 else EXP[(LOG[a] + 255 - LOG[b]) % 255]
        }
        internal fun inv(a: Int): Int = EXP[255 - LOG[a]]

        /** Highest degree first. */
        private fun polyMul(p: IntArray, q: IntArray): IntArray {
            val r = IntArray(p.size + q.size - 1)
            for (i in p.indices) for (j in q.indices) r[i + j] = r[i + j] xor mul(p[i], q[j])
            return r
        }

        /** Evaluates [p] (highest degree first) at [x]. */
        private fun polyEval(p: IntArray, x: Int): Int {
            var y = p[0]
            for (i in 1 until p.size) y = mul(y, x) xor p[i]
            return y
        }
    }
}
