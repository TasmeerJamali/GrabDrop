package app.grabdrop.core.transfer

import app.grabdrop.core.files.FileKind
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.testutil.Fixtures
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectorySinkTest {
    private val dir: File = Files.createTempDirectory("sink").toFile()
    private val sink = DirectorySink(dir)
    private val ctx = IncomingContext("t", "o", "0123456789abcdef", "peer")

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun receive(meta: ItemMeta, bytes: ByteArray, chunk: Int = 7): ReceivedItem {
        val w = sink.open(ctx, meta)
        var i = 0
        while (i < bytes.size) {
            val n = minOf(chunk, bytes.size - i)
            w.write(bytes, i, n)
            i += n
        }
        return w.commit()
    }

    @Test
    fun writesBytesExactlyUnderASafeName() {
        val data = Fixtures.pdf()
        val item = receive(ItemMeta(0, "../report.pdf", "application/pdf", data.size.toLong(), false), data)
        assertEquals("report.pdf", item.displayName)
        assertEquals(File(dir, "report.pdf").absolutePath, item.location)
        assertContentEquals(data, File(item.location).readBytes())
        assertEquals(FileKind.PDF, item.kind)
        assertNull(item.text)
    }

    @Test
    fun duplicatesGetNumbered() {
        val a = receive(ItemMeta(0, "same.txt", "text/plain", 1, false), "a".toByteArray())
        val b = receive(ItemMeta(1, "same.txt", "text/plain", 1, false), "b".toByteArray())
        val c = receive(ItemMeta(2, "same.txt", "text/plain", 1, false), "c".toByteArray())
        assertEquals(listOf("same.txt", "same (1).txt", "same (2).txt"), listOf(a, b, c).map { it.displayName })
        assertEquals("c", File(c.location).readText())
    }

    @Test
    fun abortLeavesNothingBehind() {
        val w = sink.open(ctx, ItemMeta(0, "half.bin", "application/octet-stream", 100, false))
        w.write(ByteArray(50), 0, 50)
        w.abort()
        w.abort() // idempotent
        assertTrue(dir.listFiles()!!.filter { it.isFile }.isEmpty())
        assertTrue(File(dir, ".grabdrop-partial").listFiles()!!.isEmpty())
    }

    @Test
    fun textItemsComeBackInline() {
        val item = receive(ItemMeta(0, "Text.txt", "text/plain", 5, true), "héllo".toByteArray())
        assertEquals("héllo", item.text)
        assertEquals(FileKind.TEXT, item.kind)
    }

    @Test
    fun zipWithoutAnExtensionIsIdentifiedAfterwards() {
        val docx = Fixtures.ooxml("word/document.xml")
        val item = receive(ItemMeta(0, "Contract", "application/octet-stream", docx.size.toLong(), false), docx)
        assertEquals("Contract.docx", item.displayName)
        assertEquals(FileKind.DOCUMENT, item.kind)
    }

    @Test
    fun emptyFile() {
        val item = receive(ItemMeta(0, "empty.txt", "text/plain", 0, false), ByteArray(0))
        assertEquals(0, item.size)
        assertEquals(0, File(item.location).length())
    }

    @Test
    fun reportsFreeSpace() {
        assertTrue(sink.availableBytes() > 0)
    }
}
