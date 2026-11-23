package app.grabdrop.core.beam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The beam's way back, by sound: the catching phone's speaker to the beaming phone's microphone. The
 * catching phone's screen faces away from the beaming one, so light cannot carry the answer; a chime
 * well under a second long can. No radio either way.
 *
 * A chime carries [PAYLOAD] bytes (what it says, which beam, how far), sent as:
 *  - a rising chirp, [CHIRP_FROM] to [CHIRP_TO] Hz over [CHIRP_MS] ms, found by a matched filter: it
 *    gives the exact timing and stands out of noise and speech;
 *  - a short gap, so the chirp's echo fades;
 *  - [SYMBOLS] tones of [SYMBOL_MS] ms, 4 bits each, from 16 tones [TONE_STEP] Hz apart starting at
 *    [TONE_BASE] Hz, the payload and Reed-Solomon parity behind it. The tone for a value moves on by 5
 *    at each step, so a value repeated never repeats a tone and a room's echo of one tone does not land
 *    on the next.
 *
 * Everything is in Hz and milliseconds, so either side may run at 44.1 or 48 kHz.
 *
 * The constants above describe [Band.AUDIBLE]. The same chime can sit above hearing instead
 * ([Band.QUIET], 17 to 20 kHz): the catching side sends that first and comes back audibly only when the
 * beam shows the quiet one was not heard ([QuietFirst]).
 */
object Chime {
    const val PAYLOAD = 6
    const val PARITY = 4
    const val SYMBOLS = (PAYLOAD + PARITY) * 2
    const val CHIRP_FROM = 1_200.0
    const val CHIRP_TO = 5_200.0
    const val CHIRP_MS = 80.0
    const val GAP_MS = 12.0
    const val SYMBOL_MS = 30.0
    const val TONE_BASE = 1_500.0
    const val TONE_STEP = 250.0
    const val TONES = 16
    private const val EDGE_MS = 3.0
    private const val AMPLITUDE = 0.6

    /**
     * Where a chime sits. [AUDIBLE] is a short tune anyone hears. [QUIET] sits above what most adults
     * hear, where most phones' speakers and microphones still reach (not all, and quieter): 16 tones 160 Hz
     * apart from 17.4 to 19.8 kHz, under the 22 kHz a 44.1 kHz phone can carry; still 3 analysis bins apart
     * in a 20 ms window.
     */
    enum class Band(val chirpFrom: Double, val chirpTo: Double, val toneBase: Double, val toneStep: Double) {
        AUDIBLE(CHIRP_FROM, CHIRP_TO, TONE_BASE, TONE_STEP),
        QUIET(17_000.0, 19_800.0, 17_400.0, 160.0),
    }

    /** Least certain symbols whose second choice is tried (2^this decodes at most per chirp). */
    private const val CHASE_SYMBOLS = 4

    /** What a chime says. Values far apart, so a misheard kind is refused rather than misread. */
    enum class Kind(val code: Int) {
        /**
         * The catching side sees the beam (it has its first records): hold still. Its extra byte is how
         * many camera pixels a cell spans, in tenths, so the beaming side can pack its frames tighter.
         */
        SEEN(0x5E),

        /** The catching side finds the frames but cannot read them: cells larger, to [Message.extra] percent. */
        GROW(0x6B),

        /** The catching side has the whole item. */
        CAUGHT(0xCA),

        /**
         * A part of the catching side's one-time public key, for a sealed beam ([BeamKeyChime]): its 4
         * bytes ride where the stream id rides in the others, and [Message.extra] is (tag << 4) | part.
         */
        KEY(0x93),
        ;

        companion object {
            fun of(code: Int): Kind? = entries.firstOrNull { it.code == code }
        }
    }

    /** One message: [kind], the beam's [stream] id, and [extra] (progress in percent, say). */
    data class Message(val kind: Kind, val stream: Int, val extra: Int = 0) {
        fun bytes(): ByteArray = byteArrayOf(
            kind.code.toByte(), (stream ushr 24).toByte(), (stream ushr 16).toByte(), (stream ushr 8).toByte(), stream.toByte(), extra.toByte(),
        )

        companion object {
            fun of(b: ByteArray): Message? {
                if (b.size != PAYLOAD) return null
                val kind = Kind.of(b[0].toInt() and 0xff) ?: return null
                val stream = ((b[1].toInt() and 0xff) shl 24) or ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 8) or (b[4].toInt() and 0xff)
                return Message(kind, stream, b[5].toInt() and 0xff)
            }
        }
    }

    private val rs = ReedSolomon(PARITY)

    internal fun samples(ms: Double, rate: Int): Int = (ms * rate / 1000.0).roundToInt()
    internal fun tone(index: Int, band: Band = Band.AUDIBLE): Double = band.toneBase + band.toneStep * index

    /** The tone index carrying [value] at symbol position [position]. */
    internal fun toneFor(value: Int, position: Int): Int = (value + 5 * position) % TONES

    /** Length of a whole chime, in samples at [rate]. */
    fun length(rate: Int): Int = samples(CHIRP_MS + GAP_MS + SYMBOLS * SYMBOL_MS + 10.0, rate)

    /** The chirp alone (no edges), as the matched filter's template. */
    internal fun chirp(rate: Int, band: Band = Band.AUDIBLE): DoubleArray {
        val n = samples(CHIRP_MS, rate)
        val t = CHIRP_MS / 1000.0
        val k = (band.chirpTo - band.chirpFrom) / t
        return DoubleArray(n) { i ->
            val s = i.toDouble() / rate
            sin(2 * PI * (band.chirpFrom * s + k * s * s / 2))
        }
    }

    private fun edge(i: Int, n: Int, rate: Int): Double {
        val e = samples(EDGE_MS, rate)
        return when {
            i < e -> 0.5 - 0.5 * cos(PI * i / e)
            i >= n - e -> 0.5 - 0.5 * cos(PI * (n - 1 - i) / e)
            else -> 1.0
        }
    }

    /** The chime for [message] as 16-bit PCM at [rate] samples a second, mono, in [band]. */
    fun encode(message: Message, rate: Int, band: Band = Band.AUDIBLE): ShortArray {
        val code = rs.encode(message.bytes())
        val out = DoubleArray(length(rate))
        val chirp = chirp(rate, band)
        for (i in chirp.indices) out[i] = chirp[i] * edge(i, chirp.size, rate)
        val start = samples(CHIRP_MS + GAP_MS, rate)
        val n = samples(SYMBOL_MS, rate)
        for (s in 0 until SYMBOLS) {
            val byte = code[s / 2].toInt() and 0xff
            val value = if (s % 2 == 0) byte ushr 4 else byte and 0x0f
            val f = tone(toneFor(value, s), band)
            val at = start + s * n
            for (i in 0 until n) out[at + i] = sin(2 * PI * f * i / rate) * edge(i, n, rate)
        }
        return ShortArray(out.size) { (out[it] * AMPLITUDE * Short.MAX_VALUE).roundToInt().toShort() }
    }

    /**
     * Hears chimes in a stream of microphone samples, fed in pieces of any size. Keeps about a second
     * and a half of sound; finds the chirp by matched filtering (in blocks, by FFT), then reads the tones
     * by Goertzel and checks them with Reed-Solomon. A message heard twice (an echo, a repeat) is
     * reported each time it is read whole; callers keep what they need.
     */
    class Listener(private val rate: Int, private val threshold: Double = 0.30, val band: Band = Band.AUDIBLE) {
        private val bandFilter = BandFilter.forBand(rate, band)
        private val template = BandFilter.forBand(rate, band).applyTo(chirp(rate, band))
        private val fftSize = Integer.highestOneBit(template.size * 4 - 1) shl 1
        private val hop = fftSize - template.size
        private val templateSpectrum: Pair<DoubleArray, DoubleArray>
        private val templateEnergy = sqrt(template.sumOf { it * it })
        private val keep = length(rate) + fftSize * 2
        private var buf = DoubleArray(keep * 2)
        private var size = 0

        /** Absolute index (in samples since the start) of buf[0]. */
        private var base = 0L

        /** Correlation computed up to this absolute index (exclusive), as chirp start positions. */
        private var scanned = 0L

        /** Chirp starts waiting until enough sound has arrived to read their tones. */
        private val pending = ArrayList<Long>()

        /** No new chirp is looked for before this absolute index (inside a message just read). */
        private var quietUntil = 0L

        /** Best normalised chirp match seen so far (for tests and diagnostics). */
        var bestMatch = 0.0
            private set

        init {
            val re = DoubleArray(fftSize)
            val im = DoubleArray(fftSize)
            // Correlation by FFT: the template time-reversed, conjugate in frequency.
            for (i in template.indices) re[i] = template[i]
            Fft.transform(re, im, inverse = false)
            for (i in im.indices) im[i] = -im[i]
            templateSpectrum = re to im
        }

        fun feed(pcm: ShortArray, offset: Int = 0, length: Int = pcm.size - offset): List<Message> {
            ensure(size + length)
            for (i in 0 until length) buf[size + i] = bandFilter.step(pcm[offset + i] / 32768.0)
            size += length
            val heard = ArrayList<Message>()
            scan()
            readPending(heard)
            trim()
            return heard
        }

        private fun ensure(n: Int) {
            if (n > buf.size) buf = buf.copyOf(max(n, buf.size * 2))
        }

        private fun scan() {
            while (scanned + hop + template.size <= base + size) {
                // Block: samples [scanned, scanned + fftSize) give correlation for starts [scanned, scanned + hop).
                val from = (scanned - base).toInt()
                val re = DoubleArray(fftSize)
                val im = DoubleArray(fftSize)
                val avail = min(fftSize, size - from)
                System.arraycopy(buf, from, re, 0, avail)
                Fft.transform(re, im, inverse = false)
                val (tr, ti) = templateSpectrum
                for (i in 0 until fftSize) {
                    val r = re[i] * tr[i] - im[i] * ti[i]
                    val m = re[i] * ti[i] + im[i] * tr[i]
                    re[i] = r
                    im[i] = m
                }
                Fft.transform(re, im, inverse = true)
                // Energy of each window, running.
                var energy = 0.0
                for (i in 0 until template.size) energy += buf[from + i] * buf[from + i]
                var bestAt = -1L
                var best = 0.0
                for (j in 0 until hop) {
                    if (j > 0) {
                        val out = buf[from + j - 1]
                        val inn = buf[from + j - 1 + template.size]
                        energy += inn * inn - out * out
                    }
                    val at = scanned + j
                    if (at < quietUntil) continue
                    val e = sqrt(max(energy, 1e-12)) * templateEnergy
                    val score = re[j] / e
                    if (score > bestMatch) bestMatch = score
                    if (score > threshold && score > best) {
                        best = score
                        bestAt = at
                    }
                }
                if (bestAt >= 0) addCandidate(bestAt, best)
                scanned += hop
            }
        }

        private val candidateScore = HashMap<Long, Double>()

        private fun addCandidate(at: Long, score: Double) {
            // Echoes and the chirp's own side lobes sit near the true start: keep the best within a chirp's length.
            val near = pending.firstOrNull { abs(it - at) < template.size }
            if (near != null) {
                if (score > (candidateScore[near] ?: 0.0)) {
                    pending.remove(near)
                    candidateScore.remove(near)
                } else {
                    return
                }
            }
            pending.add(at)
            candidateScore[at] = score
        }

        private fun readPending(heard: MutableList<Message>) {
            val end = base + size
            pending.sort()
            val it = pending.iterator()
            while (it.hasNext()) {
                val at = it.next()
                if (at < quietUntil) {
                    // Inside a message just read: its own echo or side lobe.
                    it.remove()
                    candidateScore.remove(at)
                    continue
                }
                if (at + length(rate) > end) continue  // its tones have not all arrived yet
                it.remove()
                candidateScore.remove(at)
                val m = read(at) ?: continue
                heard.add(m)
                quietUntil = at + length(rate) - samples(10.0, rate)
            }
        }

        /**
         * Reads the tones after a chirp starting at absolute index [at]; null unless they check out.
         * Each symbol keeps its loudest and second loudest tone; when the loudest ones do not check out,
         * the second choice is tried on the least certain symbols (Chase decoding), the way a room's echo
         * most often misleads: the tone before still ringing louder than the tone now.
         */
        private fun read(at: Long): Message? {
            val start = (at - base).toInt() + samples(CHIRP_MS + GAP_MS, rate)
            val n = samples(SYMBOL_MS, rate)
            // Skip the start of each symbol (where the one before still rings loudest) and its fade out.
            val head = samples(7.0, rate)
            val tail = samples(3.0, rate)
            val first = IntArray(SYMBOLS)
            val second = IntArray(SYMBOLS)
            val doubt = DoubleArray(SYMBOLS)
            for (s in 0 until SYMBOLS) {
                val from = start + s * n + head
                val len = n - head - tail
                var b1 = 0
                var p1 = -1.0
                var b2 = 0
                var p2 = -1.0
                for (t in 0 until TONES) {
                    val p = goertzel(buf, from, len, tone(t, band), rate)
                    if (p > p1) {
                        b2 = b1; p2 = p1; b1 = t; p1 = p
                    } else if (p > p2) {
                        b2 = t; p2 = p
                    }
                }
                first[s] = ((b1 - 5 * s) % TONES + TONES) % TONES
                second[s] = ((b2 - 5 * s) % TONES + TONES) % TONES
                doubt[s] = if (p1 > 0) p2 / p1 else 1.0
            }
            val shaky = (0 until SYMBOLS).sortedByDescending { doubt[it] }.take(CHASE_SYMBOLS)
            for (mask in 0 until (1 shl CHASE_SYMBOLS)) {
                val values = first.copyOf()
                for ((bit, s) in shaky.withIndex()) if (mask and (1 shl bit) != 0) values[s] = second[s]
                val code = ByteArray(PAYLOAD + PARITY) { ((values[2 * it] shl 4) or values[2 * it + 1]).toByte() }
                val data = rs.decode(code) ?: continue
                return Message.of(data) ?: continue
            }
            return null
        }

        private fun trim() {
            // Keep enough history for a pending chirp's whole message and the next correlation block.
            val oldestNeeded = minOf(scanned, pending.minOrNull() ?: scanned)
            val drop = (oldestNeeded - base).toInt() - 16
            if (drop > keep) {
                System.arraycopy(buf, drop, buf, 0, size - drop)
                size -= drop
                base += drop
            }
        }
    }

    /** Power of frequency [f] in buf[from until from + n] (Goertzel), windowed by Hann. */
    internal fun goertzel(buf: DoubleArray, from: Int, n: Int, f: Double, rate: Int): Double {
        val w = 2 * PI * f / rate
        val coeff = 2 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            val hann = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            val s = buf[from + i] * hann + coeff * s1 - s2
            s2 = s1
            s1 = s
        }
        return s1 * s1 + s2 * s2 - coeff * s1 * s2
    }
}

/**
 * Cascaded biquad filter that keeps only a chime band's frequencies before chirp correlation and tone
 * reading. Without it, low-frequency speech or AC hum dominates the full-band window energy and pushes
 * a quiet 17–20 kHz chime's normalised correlation score below threshold even when the high band is clean.
 */
internal class BandFilter(private val stages: List<Biquad>) {
    fun step(x: Double): Double {
        var y = x
        for (s in stages) y = s.step(y)
        return y
    }

    fun applyTo(samples: DoubleArray): DoubleArray = DoubleArray(samples.size) { step(samples[it]) }

    internal class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun step(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            fun highPass(rate: Int, cutoffHz: Double, q: Double): Biquad {
                val w0 = 2.0 * PI * cutoffHz / rate
                val c = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad((1.0 + c) / 2.0 / a0, -(1.0 + c) / a0, (1.0 + c) / 2.0 / a0, -2.0 * c / a0, (1.0 - alpha) / a0)
            }

            fun lowPass(rate: Int, cutoffHz: Double, q: Double): Biquad {
                val w0 = 2.0 * PI * cutoffHz / rate
                val c = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad((1.0 - c) / 2.0 / a0, (1.0 - c) / a0, (1.0 - c) / 2.0 / a0, -2.0 * c / a0, (1.0 - alpha) / a0)
            }
        }
    }

    companion object {
        private const val BUTTER4_Q1 = 0.541196100146197
        private const val BUTTER4_Q2 = 1.3065629648763766
        private const val BUTTER2_Q = 0.7071067811865476

        fun forBand(rate: Int, band: Chime.Band): BandFilter = when (band) {
            Chime.Band.AUDIBLE -> BandFilter(
                listOf(
                    Biquad.highPass(rate, 850.0, BUTTER4_Q1),
                    Biquad.highPass(rate, 850.0, BUTTER4_Q2),
                    Biquad.lowPass(rate, 7_500.0, BUTTER2_Q),
                ),
            )
            Chime.Band.QUIET -> BandFilter(
                listOf(
                    Biquad.highPass(rate, 14_500.0, BUTTER4_Q1),
                    Biquad.highPass(rate, 14_500.0, BUTTER4_Q2),
                ),
            )
        }
    }
}

/** A small radix-2 FFT, in place. Sizes must be powers of two. */
internal object Fft {
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        require(n == im.size && n > 0 && n and (n - 1) == 0) { "FFT size must be a power of two" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * if (inverse) 1 else -1
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = re[i + k]
                    val ai = im[i + k]
                    val br = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val bi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ar + br
                    im[i + k] = ai + bi
                    re[i + k + len / 2] = ar - br
                    im[i + k + len / 2] = ai - bi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) {
            re[i] /= n
            im[i] /= n
        }
    }
}
