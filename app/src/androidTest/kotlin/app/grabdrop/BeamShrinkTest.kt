package app.grabdrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.beam.BeamShrink
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Photos made smaller before a beam: much smaller, the right way up, readable; the rest left alone. */
@RunWith(AndroidJUnit4::class)
class BeamShrinkTest {
    /** A camera-like photo: detail everywhere, so its JPEG is several megabytes as a phone's is. */
    private fun photo(w: Int, h: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, quality: Int = 95, alpha: Boolean = false): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val r = Random(7)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val base = ((x * 255) / w + (y * 255) / h) / 2
                val n = r.nextInt(60)
                val a = if (alpha && x < w / 4) 0x40 else 0xFF
                row[x] = Color.argb(a, (base + n) and 0xff, (255 - base + n) and 0xff, (base / 2 + n) and 0xff)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return ByteArrayOutputStream().use { bmp.compress(format, quality, it); it.toByteArray() }.also { bmp.recycle() }
    }

    private fun size(bytes: ByteArray): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return o.outWidth to o.outHeight
    }

    @Test
    fun aCameraPhotoBeamsAFractionOfItsSize() {
        val original = photo(4000, 3000)
        assertTrue("a camera-sized photo: ${original.size} bytes", original.size > 2_000_000)
        val (name, smaller) = requireNotNull(BeamShrink.photo("IMG_2041.JPG", "image/jpeg", original)) { "made smaller" }
        assertEquals("IMG_2041.jpg", name)
        assertEquals(1920 to 1440, size(smaller))
        assertTrue("${smaller.size} bytes from ${original.size}", smaller.size * 3 < original.size)
    }

    @Test
    fun aPhotoTakenSidewaysArrivesUpright() {
        val original = photo(4000, 3000)
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File(dir, "sideways.jpg").apply { writeBytes(original) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val (_, smaller) = requireNotNull(BeamShrink.photo("sideways.jpg", "image/jpeg", file.readBytes())) { "made smaller" }
        assertEquals("turned upright: portrait", 1440 to 1920, size(smaller))
        file.delete()
    }

    @Test
    fun smallTransparentAnimatedOrOtherFilesAreLeftAlone() {
        assertNull("small already", BeamShrink.photo("small.jpg", "image/jpeg", photo(800, 600)))
        assertNull("not a photo", BeamShrink.photo("doc.pdf", "application/pdf", ByteArray(3_000_000)))
        assertNull("animated", BeamShrink.photo("a.gif", "image/gif", ByteArray(3_000_000)))
        assertNull("unreadable", BeamShrink.photo("broken.jpg", "image/jpeg", ByteArray(3_000_000) { it.toByte() }))
        val transparent = photo(3000, 2000, Bitmap.CompressFormat.PNG, alpha = true)
        assertTrue(transparent.size > 700_000)
        assertNull("transparency would be lost", BeamShrink.photo("logo.png", "image/png", transparent))
    }

    @Test
    fun aBigScreenshotBecomesAJpeg() {
        val png = photo(2400, 1080, Bitmap.CompressFormat.PNG)
        val (name, smaller) = requireNotNull(BeamShrink.photo("Screenshot.png", "image/png", png)) { "made smaller" }
        assertEquals("Screenshot.jpg", name)
        assertEquals("not made larger than it was", 1920 to 864, size(smaller))
    }
}
