package app.grabdrop

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.ReceivedItem
import app.grabdrop.storage.MediaStoreSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android 8 and 9 only: saving into the real shared folders, with the storage permissions a
 * person's "Allow" on the storage dialog leaves behind (read and write). [LegacyStorageTest] runs
 * the same code redirected into the app's own storage on any Android; this is the path a catch
 * really takes on those phones.
 */
@RunWith(AndroidJUnit4::class)
class LegacySharedFoldersTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val from = IncomingContext("transfer", "offer", "0011223344556677", "Desk")
    private val made = ArrayList<File>()

    @Before
    fun grantStorage() {
        assumeTrue("Android 10 and newer save through MediaStore (MediaStoreSinkTest)", Build.VERSION.SDK_INT <= 28)
        for (p in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            shell("pm grant ${context.packageName} $p")
        }
        // Android remounts shared storage for the app once both are granted; wait for that.
        @Suppress("DEPRECATION")
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!pictures.canWrite() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertTrue("shared storage became writable", pictures.canWrite())
    }

    @After
    fun cleanUp() {
        made.forEach { it.delete() }
    }

    @Test
    fun aCaughtPhotoAndDocumentLandInTheRealSharedFolders() {
        val sink = MediaStoreSink(context)
        val tag = UUID.randomUUID().toString().take(8)

        val photo = jpeg()
        val photoItem = receive(sink, "legacy-$tag.jpg", "image/jpeg", photo)
        val photoFile = shared(Environment.DIRECTORY_PICTURES, "legacy-$tag.jpg")
        assertTrue("the photo is in Pictures/GrabDrop", photoFile.isFile)
        assertArrayEquals(photo, photoFile.readBytes())
        assertArrayEquals(photo, readBack(photoItem))

        val pdf = "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n".toByteArray()
        val pdfItem = receive(sink, "legacy-$tag.pdf", "application/pdf", pdf)
        val pdfFile = shared(Environment.DIRECTORY_DOWNLOADS, "legacy-$tag.pdf")
        assertTrue("the document is in Download/GrabDrop", pdfFile.isFile)
        assertArrayEquals(pdf, pdfFile.readBytes())
        assertArrayEquals(pdf, readBack(pdfItem))
    }

    @Suppress("DEPRECATION")
    private fun shared(folder: String, name: String) =
        File(Environment.getExternalStoragePublicDirectory(folder), "${MediaStoreSink.FOLDER}/$name").also { made.add(it) }

    private fun receive(sink: MediaStoreSink, name: String, mime: String, bytes: ByteArray): ReceivedItem {
        val w = sink.open(from, ItemMeta(0, name, mime, bytes.size.toLong(), false))
        var pos = 0
        while (pos < bytes.size) {
            val n = minOf(5_000, bytes.size - pos)
            w.write(bytes, pos, n)
            pos += n
        }
        return w.commit()
    }

    private fun readBack(item: ReceivedItem): ByteArray = context.contentResolver.openInputStream(Uri.parse(item.location))!!.use { it.readBytes() }

    private fun shell(command: String) {
        // Reading the output to its end waits for the command to finish.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun jpeg(w: Int = 160, h: Int = 120): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) for (x in 0 until w) bmp.setPixel(x, y, Color.rgb(x * 255 / w, y * 255 / h, 90))
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }
}
