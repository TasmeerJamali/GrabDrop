package app.grabdrop.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import app.grabdrop.core.protocol.Protocol
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Small previews of photos, videos, PDFs and album art. Every failure just means "no preview". */
object Thumbnails {
    suspend fun load(context: Context, uri: Uri, mime: String, sizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        try {
            when {
                mime.startsWith("image/") -> image(context, uri, sizePx)
                mime.startsWith("video/") -> video(context, uri, sizePx)
                mime == "application/pdf" -> pdfPage(context, uri, 0, sizePx)
                mime.startsWith("audio/") -> albumArt(context, uri, sizePx)
                else -> null
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /** Decodes a photo at roughly [maxPx] on its long side, upright according to its EXIF data. */
    fun image(context: Context, uri: Uri, maxPx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val longest = max(info.size.width, info.size.height)
                if (longest > maxPx) {
                    val scale = maxPx.toFloat() / longest
                    decoder.setTargetSize(max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt()))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val orientation = context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        return rotate(bitmap, orientation)
    }

    private fun rotate(b: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return b
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun video(context: Context, uri: Uri, sizePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            try {
                return context.contentResolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
            } catch (e: Exception) {
                // Not a MediaStore item; extract a frame ourselves.
            }
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val frame = r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.frameAtTime ?: return null
            return scaleDown(frame, sizePx)
        } finally {
            r.release()
        }
    }

    private fun albumArt(context: Context, uri: Uri, sizePx: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val bytes = r.embeddedPicture ?: return null
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            return scaleDown(b, sizePx)
        } finally {
            r.release()
        }
    }

    fun pdfPageCount(context: Context, uri: Uri): Int = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { fd -> PdfRenderer(fd).use { it.pageCount } } ?: 0
    } catch (e: Exception) {
        0
    }

    /** Renders one PDF page at [widthPx] wide on white. Returns null for protected or broken PDFs. */
    fun pdfPage(context: Context, uri: Uri, index: Int, widthPx: Int): Bitmap? {
        val fd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
        fd.use {
            PdfRenderer(fd).use { renderer ->
                if (index !in 0 until renderer.pageCount) return null
                renderer.openPage(index).use { page ->
                    val scale = widthPx.toFloat() / page.width
                    val w = max(1, widthPx)
                    val h = max(1, (page.height * scale).toInt())
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(bitmap).drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
                }
            }
        }
    }

    private fun scaleDown(b: Bitmap, maxPx: Int): Bitmap {
        val longest = max(b.width, b.height)
        if (longest <= maxPx) return b
        val scale = maxPx.toFloat() / longest
        return Bitmap.createScaledBitmap(b, max(1, (b.width * scale).toInt()), max(1, (b.height * scale).toInt()), true)
    }

    /** A JPEG small enough to travel inside an offer, or null if even the smallest is too big. */
    fun offerJpeg(bitmap: Bitmap): ByteArray? {
        val scaled = scaleDown(bitmap, 256)
        for (quality in listOf(80, 65, 50, 35)) {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= Protocol.MAX_THUMBNAIL_BYTES - 1024) return out.toByteArray()
        }
        return null
    }
}
