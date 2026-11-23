package app.grabdrop

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.ReceivedItem
import app.grabdrop.storage.MediaStoreSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Android 8 and 9 way of saving (plain folders plus the media scanner), run on whatever
 * Android this is, with the shared folders redirected into the app's own storage so the test can
 * look at every file. On Android 8 and 9 this is the path real transfers take.
 */
@RunWith(AndroidJUnit4::class)
class LegacyStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.getExternalFilesDir(null), "legacy-test-${UUID.randomUUID()}")
    private val sink = MediaStoreSink(context, legacyBase = { type -> File(root, type) }, forceLegacy = true)
    private val from = IncomingContext("transfer", "offer", "0011223344556677", "Desk")

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun receive(name: String, mime: String, bytes: ByteArray): ReceivedItem {
        val w = sink.open(from, ItemMeta(0, name, mime, bytes.size.toLong(), false))
        var pos = 0
        while (pos < bytes.size) {
            val n = minOf(5_000, bytes.size - pos)
            w.write(bytes, pos, n)
            pos += n
        }
        return w.commit()
    }

    private fun savedFile(folder: String, name: String) = File(File(root, folder), "GrabDrop/$name")

    private fun readBack(item: ReceivedItem): ByteArray = context.contentResolver.openInputStream(Uri.parse(item.location))!!.use { it.readBytes() }

    private fun jpeg(w: Int = 160, h: Int = 120): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) for (x in 0 until w) bmp.setPixel(x, y, Color.rgb(x * 255 / w, y * 255 / h, 90))
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    @Test
    fun aPhotoIsSortedIntoPicturesAndReadableThroughTheApp() {
        val bytes = jpeg()
        val item = receive("holiday.jpg", "image/jpeg", bytes)
        assertEquals(FileKind.IMAGE, item.kind)
        assertTrue("saved in Pictures/GrabDrop", savedFile("Pictures", "holiday.jpg").isFile)
        assertFalse("not left behind in Download", savedFile("Download", "holiday.jpg").exists())
        assertTrue(item.location, item.location.startsWith("content://${context.packageName}.files/"))
        assertArrayEquals(bytes, readBack(item))
    }

    @Test
    fun documentsAndMisleadingNamesStayInDownload() {
        receive("notes.pdf", "application/pdf", "%PDF-1.4\n%fake but sniffable\n".toByteArray())
        assertTrue(savedFile("Download", "notes.pdf").isFile)
        receive("app.ts", "video/mp2t", "export const x: number = 1;\n".toByteArray())
        assertTrue("TypeScript is not a video", savedFile("Download", "app.ts").isFile)
        assertFalse(savedFile("Movies", "app.ts").exists())
    }

    @Test
    fun theSameNameTwiceKeepsBothInTheSortedFolder() {
        val first = receive("same.jpg", "image/jpeg", jpeg(40, 30))
        val second = receive("same.jpg", "image/jpeg", jpeg(60, 40))
        assertEquals("same.jpg", first.displayName)
        assertEquals("same (1).jpg", second.displayName)
        assertArrayEquals(jpeg(40, 30), savedFile("Pictures", "same.jpg").readBytes())
        assertArrayEquals(jpeg(60, 40), savedFile("Pictures", "same (1).jpg").readBytes())
    }

    @Test
    fun aCancelledFileLeavesNothingBehind() {
        val w = sink.open(from, ItemMeta(0, "cut.jpg", "image/jpeg", 1_000_000, false))
        val part = jpeg()
        w.write(part, 0, part.size)
        w.abort()
        val leftovers = root.walkTopDown().filter { it.isFile }.toList()
        assertTrue("nothing left: $leftovers", leftovers.isEmpty())
    }
}
