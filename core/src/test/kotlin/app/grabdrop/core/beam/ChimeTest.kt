package app.grabdrop.core.beam

import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChimeTest {
    private val caught = Chime.Message(Chime.Kind.CAUGHT, stream = 0x1234ABCD, extra = 100)

    private fun toDouble(pcm: ShortArray) = DoubleArray(pcm.size) { pcm[it] / 32768.0 }

    private fun toPcm(x: DoubleArray) = ShortArray(x.size) { (x[it].coerceIn(-1.0, 1.0) * 32767).roundToInt().toShort() }

    /** [chime] at [at] seconds into [seconds] of [noise]-level hiss, scaled by [gain], at [rate]. */
    private fun room(chime: DoubleArray, rate: Int, seconds: Double, at: Double, gain: Double, noise: Double, seed: Long): DoubleArray {
        val r = Random(seed)
        val out = DoubleArray((seconds * rate).toInt()) { r.nextGaussian() * noise }
        val start = (at * rate).toInt()
        for (i in chime.indices) if (start + i < out.size) out[start + i] += chime[i] * gain
        return out
    }

    /** Linear resampling: the same sound heard by a microphone running at another rate. */
    private fun resample(x: DoubleArray, from: Int, to: Int): DoubleArray {
        val n = (x.size.toLong() * to / from).toInt()
        return DoubleArray(n) { i ->
            val p = i.toDouble() * from / to
            val k = p.toInt()
            if (k + 1 >= x.size) x.last() else x[k] + (x[k + 1] - x[k]) * (p - k)
        }
    }

    /**
     * A room's echo: the direct sound, then reflections decaying over [decay] seconds whose energy all
     * together is [echo] times the direct sound's (a phone a hand's length away hears mostly the direct
     * sound, about 0.1 to 0.3; 1.0 is a bathroom).
     */
    private fun reverb(x: DoubleArray, rate: Int, decay: Double, echo: Double, seed: Long): DoubleArray {
        val r = Random(seed)
        val ir = DoubleArray((decay * 3 * rate).toInt())
        // Reflections start a couple of milliseconds after the direct sound (the nearest surface).
        for (i in (rate / 500) until ir.size) ir[i] = if (r.nextDouble() < 0.01) r.nextGaussian() * exp(-i / (decay * rate)) else 0.0
        val energy = ir.sumOf { it * it }
        val scale = if (energy > 0) sqrt(echo / energy) else 0.0
        for (i in ir.indices) ir[i] *= scale
        ir[0] = 1.0
        val taps = ir.indices.filter { ir[it] != 0.0 }
        val out = DoubleArray(x.size)
        for (t in taps) {
            val g = ir[t]
            for (i in 0 until x.size - t) out[i + t] += x[i] * g
        }
        return out
    }

    /** A phone speaker's fall-off above 16 kHz: two passes of a one-pole low-pass (about -7 dB at 18 kHz, falling across the band). */
    private fun speaker(x: DoubleArray, rate: Int, cutoffHz: Double = 16_000.0): DoubleArray {
        val a = 1 - kotlin.math.exp(-2 * PI * cutoffHz / rate)
        var y = x
        repeat(2) {
            val out = DoubleArray(y.size)
            var prev = 0.0
            for (i in y.indices) {
                prev += a * (y[i] - prev)
                out[i] = prev
            }
            y = out
        }
        return y
    }

    /** Feeds [x] in pieces of random sizes, as a microphone delivers it, and collects what is heard. */
    private fun listen(x: DoubleArray, rate: Int, seed: Long = 1, band: Chime.Band = Chime.Band.AUDIBLE): List<Chime.Message> {
        val l = Chime.Listener(rate, band = band)
        val r = Random(seed)
        val pcm = toPcm(x)
        val heard = ArrayList<Chime.Message>()
        var at = 0
        while (at < pcm.size) {
            val n = minOf(pcm.size - at, 1 + r.nextInt(3000))
            heard += l.feed(pcm, at, n)
            at += n
        }
        return heard
    }

    @Test
    fun aMessageIsItsBytes() {
        val m = Chime.Message(Chime.Kind.SEEN, stream = -7, extra = 42)
        assertEquals(m, Chime.Message.of(m.bytes()))
        assertNull(Chime.Message.of(byteArrayOf(0x11, 0, 0, 0, 0, 0)), "an unknown kind is refused")
        assertNull(Chime.Message.of(ByteArray(5)))
    }

    @Test
    fun theFftIsRight() {
        val n = 64
        val re = DoubleArray(n) { sin(2 * PI * 5 * it / n) }
        val im = DoubleArray(n)
        Fft.transform(re, im, inverse = false)
        assertEquals(n / 2.0, sqrt(re[5] * re[5] + im[5] * im[5]), 1e-9)
        Fft.transform(re, im, inverse = true)
        for (i in 0 until n) assertEquals(sin(2 * PI * 5 * i / n), re[i], 1e-9)
    }

    @Test
    fun aChimeIsUnderASecond() {
        val pcm = Chime.encode(caught, 48_000)
        assertTrue(pcm.size < 48_000, "${pcm.size} samples")
        assertTrue(pcm.maxOf { kotlin.math.abs(it.toInt()) } < 32767, "no clipping")
    }

    @Test
    fun heardCleanlyAtEitherRate() {
        for (rate in listOf(48_000, 44_100)) {
            val x = room(toDouble(Chime.encode(caught, rate)), rate, 2.0, 0.6, 1.0, 0.0, 1)
            assertEquals(listOf(caught), listen(x, rate), "at $rate Hz")
        }
    }

    @Test
    fun aPhoneAt48kHzHeardByOneAt44kHz() {
        val sent = room(toDouble(Chime.encode(caught, 48_000)), 48_000, 2.5, 0.9, 1.0, 0.0, 2)
        assertEquals(listOf(caught), listen(resample(sent, 48_000, 44_100), 44_100))
        val back = room(toDouble(Chime.encode(caught, 44_100)), 44_100, 2.5, 0.3, 1.0, 0.0, 3)
        assertEquals(listOf(caught), listen(resample(back, 44_100, 48_000), 48_000))
    }

    /**
     * Quiet, in hiss nearly as loud as the chime (per sample, over the whole band), in rooms from a
     * living room to a tiled one, sometimes through an overdriven microphone.
     */
    @Test
    fun heardThroughARealRoom() {
        val rate = 48_000
        val chime = toDouble(Chime.encode(caught, rate))
        var heard = 0
        val trials = 30
        val missed = ArrayList<String>()
        for (t in 0 until trials) {
            val r = Random(100L + t)
            val gain = 0.05 + r.nextDouble() * 0.3
            val noise = gain * (0.3 + r.nextDouble() * 0.7)  // signal-to-noise from about +10 dB down to 0 dB per sample
            val echo = 0.1 + r.nextDouble() * 0.9
            val decay = 0.05 + r.nextDouble() * 0.2
            var x = room(chime, rate, 3.0, 0.2 + r.nextDouble() * 1.5, gain, noise, 200L + t)
            x = reverb(x, rate, decay = decay, echo = echo, seed = 300L + t)
            if (t % 4 == 0) x = DoubleArray(x.size) { (x[it] * 6).coerceIn(-0.5, 0.5) }  // a microphone overdriven
            if (listen(x, rate, seed = t.toLong()) == listOf(caught)) heard++ else missed += "echo %.2f decay %.2f s noise/gain %.2f".format(echo, decay, noise / gain)
        }
        println("heard $heard of $trials; missed: $missed")
        assertTrue(heard >= trials - 2, "$heard of $trials heard; missed: $missed")
    }

    /** The near case that matters most, phone to phone a hand's length apart: always heard. */
    @Test
    fun heardEveryTimeAtAHandsLength() {
        val rate = 44_100
        val chime = toDouble(Chime.encode(caught, rate))
        for (t in 0 until 20) {
            val r = Random(500L + t)
            val gain = 0.2 + r.nextDouble() * 0.6
            var x = room(chime, rate, 2.5, 0.1 + r.nextDouble(), gain, gain * 0.15, 600L + t)
            x = reverb(x, rate, decay = 0.1 + r.nextDouble() * 0.3, echo = 0.05 + r.nextDouble() * 0.25, seed = 700L + t)
            assertEquals(listOf(caught), listen(x, rate, seed = t.toLong()), "trial $t")
        }
    }

    /** A sealed beam's key: its nine chimes queued a fifth of a second apart, at a hand's length, come together whole. */
    @Test
    fun aKeyIsHeardWholeAtAHandsLength() {
        val rate = 44_100
        val keys = BeamKeys()
        val gap = rate / 5
        val parts = keys.chimes().map { toDouble(Chime.encode(it, rate)) }
        val queue = DoubleArray(parts.sumOf { it.size + gap })
        var at = 0
        for (p in parts) {
            p.copyInto(queue, at)
            at += p.size + gap
        }
        println("a key takes %.1f s of chimes".format(queue.size.toDouble() / rate))
        val trials = 6
        var whole = 0
        for (t in 0 until trials) {
            val r = Random(900L + t)
            val gain = 0.2 + r.nextDouble() * 0.6
            var x = room(queue, rate, queue.size.toDouble() / rate + 1.0, 0.3, gain, gain * 0.15, 950L + t)
            x = reverb(x, rate, decay = 0.1 + r.nextDouble() * 0.15, echo = 0.05 + r.nextDouble() * 0.25, seed = 990L + t)
            val ear = BeamKeyListener()
            val got = listen(x, rate, seed = t.toLong()).flatMap { ear.on(it) }
            if (got.size == 1 && got[0].contentEquals(keys.public)) whole++
        }
        assertEquals(trials, whole, "the key whole in every trial")
    }

    /** Above hearing: the same chime between 17 and 20 kHz, heard at either rate and across rates. */
    @Test
    fun aQuietChimeIsHeardAtEitherRateAndAcrossRates() {
        val quiet = Chime.Band.QUIET
        for (rate in listOf(48_000, 44_100)) {
            val x = room(toDouble(Chime.encode(caught, rate, quiet)), rate, 2.0, 0.6, 1.0, 0.0, 11)
            assertEquals(listOf(caught), listen(x, rate, band = quiet), "at $rate Hz")
        }
        val sent = room(toDouble(Chime.encode(caught, 48_000, quiet)), 48_000, 2.5, 0.9, 1.0, 0.0, 12)
        assertEquals(listOf(caught), listen(resample(sent, 48_000, 44_100), 44_100, band = quiet), "a 48 kHz phone heard at 44.1 kHz")
    }

    /**
     * A hand's length, through a phone speaker that gives less above 16 kHz, in rooms, with hiss as loud
     * per sample as for the audible chimes (a real room is quieter up there): heard every time.
     */
    @Test
    fun aQuietChimeIsHeardEveryTimeAtAHandsLength() {
        val rate = 44_100
        val chime = speaker(toDouble(Chime.encode(caught, rate, Chime.Band.QUIET)), rate)
        for (t in 0 until 20) {
            val r = Random(1500L + t)
            val gain = 0.3 + r.nextDouble() * 0.6
            var x = room(chime, rate, 2.5, 0.1 + r.nextDouble(), gain, 0.03 + r.nextDouble() * 0.03, 1600L + t)
            x = reverb(x, rate, decay = 0.1 + r.nextDouble() * 0.2, echo = 0.05 + r.nextDouble() * 0.25, seed = 1700L + t)
            assertEquals(listOf(caught), listen(x, rate, seed = t.toLong(), band = Chime.Band.QUIET), "trial $t")
        }
    }

    /** Each band hears only its own chimes: a quiet ear takes no tune for a message, nor an audible ear the quiet one. */
    @Test
    fun eachBandHearsOnlyItsOwn() {
        val rate = 48_000
        val audible = room(toDouble(Chime.encode(caught, rate)), rate, 2.0, 0.5, 1.0, 0.0, 21)
        val quiet = room(toDouble(Chime.encode(caught, rate, Chime.Band.QUIET)), rate, 2.0, 0.5, 1.0, 0.0, 22)
        assertEquals(emptyList(), listen(audible, rate, band = Chime.Band.QUIET))
        assertEquals(emptyList(), listen(quiet, rate))
    }

    @Test
    fun twoChimesInARowAreBothHeardInOrder() {
        val rate = 44_100
        val seen = Chime.Message(Chime.Kind.SEEN, stream = 99, extra = 3)
        val a = toDouble(Chime.encode(seen, rate))
        val b = toDouble(Chime.encode(caught, rate))
        val x = DoubleArray(rate * 4)
        for (i in a.indices) x[rate / 2 + i] += a[i]
        val second = rate / 2 + a.size + rate / 10
        for (i in b.indices) x[second + i] += b[i]
        assertEquals(listOf(seen, caught), listen(x, rate))
    }

    /** A minute of hiss, hum, whistles and sweeps (speech and music stand-ins) never yields a message. */
    @Test
    fun noiseNeverSpeaks() {
        val rate = 48_000
        val r = Random(7)
        val x = DoubleArray(rate * 60)
        for (i in x.indices) x[i] = r.nextGaussian() * 0.1 + 0.05 * sin(2 * PI * 50 * i / rate)
        // Whistles at the chime's own tones, and sweeps across its band, at random.
        var at = 0
        while (at < x.size - rate) {
            val len = rate / 20 + r.nextInt(rate / 2)
            val f0 = 1_000 + r.nextDouble() * 5_000
            val f1 = 1_000 + r.nextDouble() * 5_000
            for (i in 0 until len) {
                val s = i.toDouble() / rate
                val f = f0 + (f1 - f0) * i / len
                x[at + i] += 0.3 * sin(2 * PI * f * s)
            }
            at += len + r.nextInt(rate / 4)
        }
        assertEquals(emptyList(), listen(x, rate))
    }

    /** The real chirp but tones of another message mangled past repair: refused, not misread. */
    @Test
    fun damagedTonesAreRefused() {
        val rate = 48_000
        val chime = toDouble(Chime.encode(caught, rate))
        val start = Chime.samples(Chime.CHIRP_MS + Chime.GAP_MS, rate)
        val n = Chime.samples(Chime.SYMBOL_MS, rate)
        val r = Random(9)
        // Overwrite 8 of the 20 symbols with random tones: more than the parity can repair.
        for (s in listOf(0, 2, 5, 7, 10, 13, 15, 18)) {
            val f = Chime.tone(r.nextInt(Chime.TONES))
            for (i in 0 until n) chime[start + s * n + i] = sin(2 * PI * f * i / rate)
        }
        val x = room(chime, rate, 2.0, 0.5, 0.8, 0.0, 10)
        assertEquals(emptyList(), listen(x, rate))
    }

    /**
     * Loud room rumble and speech (100–3,500 Hz, far louder than an attenuated 17–20 kHz chime) must
     * not drown out the quiet band: energy normalisation stays within the band.
     */
    @Test
    fun aQuietChimeIsHeardOverLoudSpeechAndRoomRumble() {
        for (rate in listOf(48_000, 44_100)) {
            val chime = speaker(toDouble(Chime.encode(caught, rate, Chime.Band.QUIET)), rate)
            val x = room(chime, rate, 2.5, 0.7, gain = 0.08, noise = 0.005, seed = 41L + rate)
            // Add loud AC hum + speech-like formants (120 Hz..3,200 Hz) summing to ~0.45 amplitude (5–10x the quiet chime).
            val freqs = doubleArrayOf(120.0, 240.0, 480.0, 950.0, 1_850.0, 3_100.0)
            val amps = doubleArrayOf(0.14, 0.12, 0.10, 0.08, 0.06, 0.05)
            for (i in x.indices) {
                var speech = 0.0
                for (k in freqs.indices) speech += amps[k] * sin(2 * PI * freqs[k] * i / rate)
                x[i] = (x[i] + speech).coerceIn(-0.95, 0.95)
            }
            assertEquals(listOf(caught), listen(x, rate, seed = 99L, band = Chime.Band.QUIET), "at $rate Hz over speech+hum")
        }
    }

    /** Loud low-frequency rumble (50–350 Hz) must not drown out an audible chime either. */
    @Test
    fun anAudibleChimeIsHeardOverHeavyLowFrequencyRumble() {
        val rate = 48_000
        val chime = toDouble(Chime.encode(caught, rate, Chime.Band.AUDIBLE))
        val x = room(chime, rate, 2.5, 0.6, gain = 0.12, noise = 0.01, seed = 55L)
        for (i in x.indices) {
            val rumble = 0.25 * sin(2 * PI * 60.0 * i / rate) + 0.22 * sin(2 * PI * 180.0 * i / rate) + 0.18 * sin(2 * PI * 320.0 * i / rate)
            x[i] = (x[i] + rumble).coerceIn(-0.95, 0.95)
        }
        assertEquals(listOf(caught), listen(x, rate, seed = 56L, band = Chime.Band.AUDIBLE))
    }
}
