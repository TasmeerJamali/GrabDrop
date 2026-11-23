package app.grabdrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.camera.HAND_GESTURES_SUPPORTED
import app.grabdrop.camera.StillHandDetector
import app.grabdrop.core.gesture.Pose
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real hand model on worse pictures than a good camera gives: too dark, grainy with sensor noise
 * (what a phone camera's gain adds in a dim room), and smeared by a hand moving fast. A worse
 * picture may lose the hand, which is safe (nothing happens); it must never turn a fist into an open
 * hand or the reverse, which would fire a gesture nobody made. The full table goes to the log
 * (tag HandConditions), so where hands stop being read is measured, not guessed.
 */
@RunWith(AndroidJUnit4::class)
class HandConditionsTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val appContext = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var detector: StillHandDetector

    @Before
    fun setUp() {
        assumeTrue("MediaPipe's native library needs Android 9 (aligned_alloc); see GestureSupportTest", HAND_GESTURES_SUPPORTED)
        detector = StillHandDetector(appContext)
    }

    @After
    fun tearDown() {
        if (::detector.isInitialized) detector.close()
    }

    private fun photo(name: String): Bitmap =
        testAssets.open("hands/$name").use { BitmapFactory.decodeStream(it) }!!.copy(Bitmap.Config.ARGB_8888, false)

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun bitmap(px: IntArray, w: Int, h: Int) = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

    private fun channel(v: Double) = v.toInt().coerceIn(0, 255)

    /** Every pixel times [factor]: an underexposed frame. */
    private fun darker(b: Bitmap, factor: Double): Bitmap {
        val px = pixels(b)
        for (i in px.indices) {
            val c = px[i]
            px[i] = (0xff shl 24) or (channel(((c shr 16) and 0xff) * factor) shl 16) or (channel(((c shr 8) and 0xff) * factor) shl 8) or channel((c and 0xff) * factor)
        }
        return bitmap(px, b.width, b.height)
    }

    /**
     * Sensor noise, what a camera's gain adds in a dim room: every channel of every pixel moved by a random
     * amount with a standard deviation of [sigma] levels out of 255, brightness kept. Independent per pixel,
     * so harsher than a phone's frames, which its image processor has already smoothed.
     */
    private fun noisy(b: Bitmap, sigma: Double, seed: Long): Bitmap {
        val rnd = Random(seed)
        val px = pixels(b)
        fun one(v: Int) = channel(v + sigma * rnd.nextGaussian() + 0.5)
        for (i in px.indices) {
            val c = px[i]
            px[i] = (0xff shl 24) or (one((c shr 16) and 0xff) shl 16) or (one((c shr 8) and 0xff) shl 8) or one(c and 0xff)
        }
        return bitmap(px, b.width, b.height)
    }

    /** A hand moving sideways during the exposure: each pixel averaged over [length] pixels along a row. */
    private fun smeared(b: Bitmap, length: Int): Bitmap {
        if (length <= 1) return b
        val w = b.width
        val h = b.height
        val src = pixels(b)
        val out = IntArray(src.size)
        val half = length / 2
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var r = 0
                var g = 0
                var bl = 0
                var n = 0
                for (k in -half..(length - 1 - half)) {
                    val xx = (x + k).coerceIn(0, w - 1)
                    val c = src[row + xx]
                    r += (c shr 16) and 0xff
                    g += (c shr 8) and 0xff
                    bl += c and 0xff
                    n++
                }
                out[row + x] = (0xff shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (bl / n)
            }
        }
        return bitmap(out, w, h)
    }

    private data class Seen(val condition: String, val hands: Int, val poses: List<Pose>)

    private fun look(b: Bitmap, label: String): Seen {
        val poses = detector.detect(b).map { it.second.pose }
        Log.i(TAG, "$label -> ${if (poses.isEmpty()) "no hand" else poses.joinToString()}")
        return Seen(label, poses.size, poses)
    }

    /** Every condition for one photo, worst last within each kind. */
    private fun conditions(name: String): List<Seen> {
        val base = photo(name)
        val blurUnit = base.width / 100  // smear lengths in percent of the picture's width
        return buildList {
            add(look(base, "$name as taken"))
            for (f in listOf(0.5, 0.3, 0.2, 0.12, 0.08, 0.05)) add(look(darker(base, f), "$name darker x$f"))
            for (s in listOf(2.0, 4.0, 6.0, 8.0, 12.0, 16.0, 24.0, 32.0)) add(look(noisy(base, s, 7L), "$name noise $s"))
            for (p in listOf(1, 2, 4, 8, 12)) add(look(smeared(base, p * blurUnit), "$name smeared $p% of its width"))
        }
    }

    @Test
    fun aWorsePictureNeverSwapsAFistAndAnOpenHand() {
        val fist = conditions("fist.jpg")
        val open = conditions("right_hands.jpg")
        val flippedFists = fist.filter { Pose.OPEN_PALM in it.poses }
        val flippedOpen = open.filter { Pose.FIST in it.poses }
        Log.i(TAG, "fist read in ${fist.count { Pose.FIST in it.poses }} of ${fist.size} conditions; open hand read in ${open.count { Pose.OPEN_PALM in it.poses }} of ${open.size}")
        assertTrue("a fist read as an open hand: ${flippedFists.map { it.condition }}", flippedFists.isEmpty())
        assertTrue("an open hand read as a fist: ${flippedOpen.map { it.condition }}", flippedOpen.isEmpty())
    }

    @Test
    fun handsAreStillReadInADimRoomAndWithSomeMotion() {
        // Measured on the Android 16 emulator (November 12, 2026; the table test logs it): the fist is read
        // down to 30% of the light, with noise up to 12 levels and smeared over 12% of the frame (the most
        // tried); the open hands down to 20%, with noise up to 16 and smeared over 4%. Each check sits one
        // step inside its limit, so another processor's rounding cannot flip a case right at the edge.
        val fist = photo("fist.jpg")
        val open = photo("right_hands.jpg")
        assertEquals(listOf(Pose.FIST), look(darker(fist, 0.5), "fist.jpg darker x0.5").poses)
        assertEquals(listOf(Pose.OPEN_PALM, Pose.OPEN_PALM), look(darker(open, 0.3), "right_hands.jpg darker x0.3").poses)
        assertEquals(listOf(Pose.FIST), look(noisy(fist, 8.0, 7L), "fist.jpg noise 8.0").poses)
        assertEquals(listOf(Pose.OPEN_PALM, Pose.OPEN_PALM), look(noisy(open, 12.0, 7L), "right_hands.jpg noise 12.0").poses)
        assertEquals(listOf(Pose.FIST), look(smeared(fist, 8 * fist.width / 100), "fist.jpg smeared 8%").poses)
        assertEquals(listOf(Pose.OPEN_PALM, Pose.OPEN_PALM), look(smeared(open, 2 * open.width / 100), "right_hands.jpg smeared 2%").poses)
    }

    private companion object {
        const val TAG = "HandConditions"
    }
}
