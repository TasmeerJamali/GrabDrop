package app.grabdrop

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.files.MimeSniffer
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.ReceivedItem
import app.grabdrop.storage.MediaStoreSink
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Saves real files through the phone's MediaStore exactly as a transfer does and reads them back:
 * the right shared folder, the right name, the exact bytes, and nothing left behind on failure.
 */
@RunWith(AndroidJUnit4::class)
class MediaStoreSinkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver: ContentResolver = context.contentResolver
    private val sink = MediaStoreSink(context)
    private val created = ArrayList<Uri>()
    private val tag = UUID.randomUUID().toString().substring(0, 8)
    private val from = IncomingContext("transfer", "offer", "0011223344556677", "Desk")

    @Before
    fun needsScopedStorage() {
        // These checks cover the Android 10+ path (pending MediaStore entries).
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
    }

    @After
    fun cleanUp() {
        for (uri in created) runCatching { resolver.delete(uri, null, null) }
    }

    // ---------------------------------------------------------------- helpers

    private fun receive(name: String, mime: String, bytes: ByteArray, isText: Boolean = false, chunks: IntArray = intArrayOf(1, 7, 4093, 8192, 65536)): ReceivedItem {
        val w = sink.open(from, ItemMeta(0, name, mime, bytes.size.toLong(), isText))
        var pos = 0
        var i = 0
        while (pos < bytes.size) {
            val n = minOf(chunks[i++ % chunks.size], bytes.size - pos)
            w.write(bytes, pos, n)
            pos += n
        }
        val item = w.commit()
        if (item.location.startsWith("content://media/")) created.add(Uri.parse(item.location))
        return item
    }

    private fun readBack(item: ReceivedItem): ByteArray = resolver.openInputStream(Uri.parse(item.location))!!.use { it.readBytes() }

    private data class Row(val name: String, val relativePath: String, val pending: Int, val size: Long)

    private fun row(item: ReceivedItem): Row {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE)
        resolver.query(Uri.parse(item.location), projection, null, null, null)!!.use { c ->
            assertTrue("row exists for ${item.location}", c.moveToFirst())
            return Row(c.getString(0), c.getString(1), c.getInt(2), c.getLong(3))
        }
    }

    /** Every entry (pending ones included) in Pictures/Download with this name. */
    private fun entriesNamed(name: String): Int {
        var total = 0
        for (collection in listOf(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))) {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME}=?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(name))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { total += it.count }
        }
        return total
    }

    private fun jpeg(w: Int = 320, h: Int = 240): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) for (x in 0 until w) bmp.setPixel(x, y, Color.rgb(x * 255 / w, y * 255 / h, (x + y) % 256))
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
    }

    private fun mp4(): ByteArray {
        val ftyp = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray() + byteArrayOf(0, 0, 2, 0) + "isomiso2".toByteArray()
        val payload = ByteArray(40_000) { (it * 31).toByte() }
        val mdat = ByteBuffer.allocate(8).putInt(8 + payload.size).put("mdat".toByteArray()).array() + payload
        return ftyp + mdat
    }

    private fun wav(): ByteArray {
        val pcm = ByteArray(16_000) { (it % 64).toByte() }
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }

    private fun docx(): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("[Content_Types].xml"))
            z.write("""<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""".toByteArray())
            z.putNextEntry(ZipEntry("word/document.xml"))
            z.write("""<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"/>""".toByteArray())
            z.putNextEntry(ZipEntry("word/padding.bin"))
            z.write(ByteArray(30_000) { (it * 7).toByte() })
        }
    }.toByteArray()

    // ---------------------------------------------------------------- tests

    @Test
    fun photoLandsInPicturesWithTheExactBytes() {
        val bytes = jpeg()
        val item = receive("gd-$tag-photo.jpg", "image/jpeg", bytes)
        assertEquals("gd-$tag-photo.jpg", item.displayName)
        assertEquals("image/jpeg", item.mime)
        assertEquals(FileKind.IMAGE, item.kind)
        assertEquals(bytes.size.toLong(), item.size)
        val r = row(item)
        assertEquals("Pictures/GrabDrop/", r.relativePath)
        assertEquals("finished files are visible to other apps", 0, r.pending)
        assertArrayEquals(bytes, readBack(item))
    }

    @Test
    fun videoAndAudioLandInMoviesAndMusic() {
        val video = receive("gd-$tag-clip.mp4", "video/mp4", mp4())
        assertEquals("Movies/GrabDrop/", row(video).relativePath)
        assertEquals(FileKind.VIDEO, video.kind)
        val audio = receive("gd-$tag-memo.wav", "audio/wav", wav())
        assertEquals("Music/GrabDrop/", row(audio).relativePath)
        assertEquals(FileKind.AUDIO, audio.kind)
        assertArrayEquals(wav(), readBack(audio))
    }

    @Test
    fun theSameNameTwiceKeepsBothFiles() {
        val first = receive("gd-$tag-twice.jpg", "image/jpeg", jpeg(64, 48))
        val second = receive("gd-$tag-twice.jpg", "image/jpeg", jpeg(80, 60))
        assertEquals("gd-$tag-twice.jpg", first.displayName)
        assertEquals("gd-$tag-twice (1).jpg", second.displayName)
        assertNotEquals(first.location, second.location)
        assertArrayEquals(jpeg(64, 48), readBack(first))
        assertArrayEquals(jpeg(80, 60), readBack(second))
    }

    @Test
    fun aCancelledFileLeavesNothingBehind() {
        // Past the 8 KiB sniff buffer, so a pending entry really exists before the abort.
        val name = "gd-$tag-cancelled.jpg"
        val w = sink.open(from, ItemMeta(0, name, "image/jpeg", 1_000_000, false))
        val part = jpeg() + ByteArray(MimeSniffer.SAMPLE_BYTES)
        w.write(part, 0, part.size)
        assertEquals("a pending entry exists while receiving", 1, entriesNamed(name))
        w.abort()
        assertEquals(0, entriesNamed(name))

        // Aborted before anything was created.
        val early = "gd-$tag-early.jpg"
        val w2 = sink.open(from, ItemMeta(0, early, "image/jpeg", 1_000_000, false))
        w2.write(part, 0, 100)
        w2.abort()
        assertEquals(0, entriesNamed(early))
    }

    @Test
    fun tinyAndEmptyFilesAreSaved() {
        val empty = receive("gd-$tag-empty.txt", "text/plain", ByteArray(0))
        assertEquals(0, readBack(empty).size)
        assertEquals("Download/GrabDrop/", row(empty).relativePath)
        val tiny = receive("gd-$tag-tiny.txt", "text/plain", "hi".toByteArray())
        assertEquals("hi", String(readBack(tiny)))
    }

    @Test
    fun aWordFileSentWithoutAnExtensionGetsDocx() {
        val bytes = docx()
        val item = receive("gd-$tag-letter", "application/octet-stream", bytes)
        assertEquals("gd-$tag-letter.docx", item.displayName)
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", item.mime)
        assertEquals("gd-$tag-letter.docx", row(item).name)
        assertEquals("Download/GrabDrop/", row(item).relativePath)
        assertArrayEquals(bytes, readBack(item))
    }

    @Test
    fun theBytesDecideTheFolderNotAMisleadingExtension() {
        val photoAsText = receive("gd-$tag-notes.txt", "text/plain", jpeg())
        assertEquals("gd-$tag-notes.txt", photoAsText.displayName)
        assertEquals("image/jpeg", photoAsText.mime)
        assertEquals("Download/GrabDrop/", row(photoAsText).relativePath)

        val typescript = receive("gd-$tag-app.ts", "video/mp2t", "export const answer: number = 42;\n".toByteArray())
        assertEquals("text/x-typescript", typescript.mime)
        assertEquals("not a video", "Download/GrabDrop/", row(typescript).relativePath)
    }

    @Test
    fun unusualNamesAreSavedSafely() {
        val emoji = receive("📷 holiday $tag.jpg", "image/jpeg", jpeg(64, 48))
        assertEquals("📷 holiday $tag.jpg", emoji.displayName)
        assertEquals("Pictures/GrabDrop/", row(emoji).relativePath)

        val hostile = receive("../../gd-$tag-evil‮txt.exe", "application/octet-stream", "hello".toByteArray())
        val r = row(hostile)
        assertEquals("stays inside GrabDrop", "Download/GrabDrop/", r.relativePath)
        assertFalse(r.name, r.name.contains('/') || r.name.contains('‮') || r.name.startsWith("."))
        assertEquals("hello", String(readBack(hostile)))
    }

    @Test
    fun aTextSnippetStaysInsideTheApp() {
        val item = receive("Text", "text/plain", "Café ☕ from Desk: https://example.com".toByteArray(), isText = true)
        assertEquals("Café ☕ from Desk: https://example.com", item.text)
        assertEquals(FileKind.TEXT, item.kind)
        assertTrue(item.location, item.location.startsWith("content://${context.packageName}.files/"))
        assertEquals("Café ☕ from Desk: https://example.com", String(readBack(item)))
    }

    @Test
    fun textLongerThanAMegabyteIsSavedAsAFile() {
        val bytes = ByteArray(MediaStoreSink.MAX_INLINE_TEXT_BYTES + 10) { 'a'.code.toByte() }
        val item = receive("gd-$tag-long", "text/plain", bytes, isText = true, chunks = intArrayOf(300_000))
        assertNull(item.text)
        assertEquals("gd-$tag-long.txt", item.displayName)
        assertEquals("Download/GrabDrop/", row(item).relativePath)
        assertArrayEquals(bytes, readBack(item))
    }

    @Test
    fun freeSpaceIsKnown() {
        assertTrue(sink.availableBytes() > 0)
    }
}
