package app.grabdrop.beam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Photos made smaller before they are beamed, the way messaging apps send them. A beam carries tens of
 * kilobytes a second, so a 4 MB photo straight from a phone camera would hold two phones still for
 * minutes; at most [LONG_SIDE] pixels on its long side, the right way up, as a JPEG at [QUALITY], it is
 * about 400 to 600 KB. The person can still send the original from the beam screen.
 */
object BeamShrink {
    const val LONG_SIDE = 1920
    const val QUALITY = 85

    /** Photos smaller than this are sent as they are. */
    const val WORTH_FROM = 700_000

    /**
     * A smaller copy of the photo in [data] as (name, JPEG bytes), or null to send it as it is: not a
     * photo, small already, animated or transparent (a JPEG would lose that), unreadable here, or one
     * that would shrink by less than a quarter.
     */
    fun photo(name: String, mime: String, data: ByteArray): Pair<String, ByteArray>? {
        if (!mime.startsWith("image/") || mime == "image/gif" || mime == "image/svg+xml" || data.size < WORTH_FROM) return null
        var decoded: Bitmap? = null
        var turned: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            // Decode at a power-of-two fraction that still covers LONG_SIDE (saves memory on a 50 MP photo).
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= LONG_SIDE) sample *= 2
            decoded = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            // PNGs keep an alpha channel even when every pixel is solid (most screenshots): only a picture
            // that really has see-through pixels stays as it is, since a JPEG would turn them black.
            if (seeThrough(decoded)) return null
            val orientation = ExifInterface(ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val scale = min(1.0, LONG_SIDE.toDouble() / max(decoded.width, decoded.height)).toFloat()
            val m = Matrix().apply {
                postScale(scale, scale)
                when (orientation) {
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> {
                        postRotate(90f)
                        postScale(-1f, 1f)
                    }
                    ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                    ExifInterface.ORIENTATION_TRANSVERSE -> {
                        postRotate(270f)
                        postScale(-1f, 1f)
                    }
                    ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                }
            }
            turned = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            val bytes = ByteArrayOutputStream().use { out ->
                turned.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
                out.toByteArray()
            }
            if (bytes.size > data.size * 3L / 4) return null
            name.substringBeforeLast('.', name) + ".jpg" to bytes
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        } finally {
            if (turned != null && turned !== decoded) turned.recycle()
            decoded?.recycle()
        }
    }

    /** Whether any pixel is see-through (alpha under 250), row by row, stopping at the first. */
    private fun seeThrough(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val row = IntArray(bmp.width)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
            for (c in row) if ((c ushr 24) < 250) return true
        }
        return false
    }
}
