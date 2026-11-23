package app.grabdrop.core.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramesTest {
    private fun read(bytes: ByteArray) = FrameReader(ByteArrayInputStream(bytes))

    @Test
    fun controlAndDataRoundTrip() {
        val out = ByteArrayOutputStream()
        val w = FrameWriter(out)
        w.control("{\"t\":\"hello\"}")
        val data = ByteArray(1000) { (it * 7).toByte() }
        w.data(data, 0, data.size)
        w.data(data, 10, 5)
        w.control("ünïcödé 🙂")
        w.flush()
        val r = read(out.toByteArray())
        assertEquals("{\"t\":\"hello\"}", (r.next() as Frame.Control).text)
        val d1 = r.next() as Frame.Data
        assertContentEquals(data, d1.buffer.copyOf(d1.length))
        val d2 = r.next() as Frame.Data
        assertContentEquals(data.copyOfRange(10, 15), d2.buffer.copyOf(d2.length))
        assertEquals("ünïcödé 🙂", (r.next() as Frame.Control).text)
        assertNull(r.next(), "clean end of stream")
    }

    @Test
    fun maximumSizesAreAccepted() {
        val out = ByteArrayOutputStream()
        val w = FrameWriter(out)
        val control = "x".repeat(FrameLimits.MAX_CONTROL_BYTES)
        w.control(control)
        val big = ByteArray(FrameLimits.MAX_DATA_BYTES) { it.toByte() }
        w.data(big, 0, big.size)
        w.flush()
        val r = read(out.toByteArray())
        assertEquals(control, (r.next() as Frame.Control).text)
        val d = r.next() as Frame.Data
        assertEquals(FrameLimits.MAX_DATA_BYTES, d.length)
        assertContentEquals(big, d.buffer.copyOf(d.length))
    }

    @Test
    fun writerRefusesOversizedOrEmptyFrames() {
        val w = FrameWriter(ByteArrayOutputStream())
        assertFailsWith<IllegalArgumentException> { w.control("x".repeat(FrameLimits.MAX_CONTROL_BYTES + 1)) }
        assertFailsWith<IllegalArgumentException> { w.data(ByteArray(FrameLimits.MAX_DATA_BYTES + 1), 0, FrameLimits.MAX_DATA_BYTES + 1) }
        assertFailsWith<IllegalArgumentException> { w.data(ByteArray(4), 0, 0) }
        assertFailsWith<IllegalArgumentException> { w.data(ByteArray(4), 2, 4) }
    }

    private fun header(type: Int, length: Int) = byteArrayOf(
        type.toByte(), (length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(),
    )

    @Test
    fun readerRejectsOversizedFramesBeforeAllocating() {
        assertFailsWith<ProtocolException> { read(header(FrameType.CONTROL, FrameLimits.MAX_CONTROL_BYTES + 1)).next() }
        assertFailsWith<ProtocolException> { read(header(FrameType.DATA, FrameLimits.MAX_DATA_BYTES + 1)).next() }
        assertFailsWith<ProtocolException> { read(header(FrameType.DATA, Int.MAX_VALUE)).next() }
        assertFailsWith<ProtocolException> { read(header(FrameType.CONTROL, -1)).next() }
    }

    @Test
    fun readerRejectsUnknownTypesAndBadUtf8() {
        assertFailsWith<ProtocolException> { read(header(9, 0)).next() }
        assertFailsWith<ProtocolException> { read(header(0, 0)).next() }
        val badUtf8 = header(FrameType.CONTROL, 2) + byteArrayOf(0xc3.toByte(), 0x28)
        assertFailsWith<ProtocolException> { read(badUtf8).next() }
    }

    @Test
    fun truncatedStreamsAreErrorsNotCleanEnds() {
        assertFailsWith<EOFException> { read(byteArrayOf(FrameType.CONTROL.toByte(), 0, 0)).next() }
        assertFailsWith<EOFException> { read(header(FrameType.CONTROL, 10) + "abc".toByteArray()).next() }
        assertFailsWith<EOFException> { read(header(FrameType.DATA, 100) + ByteArray(99)).next() }
    }

    @Test
    fun zeroLengthControlFrameIsEmptyText() {
        val f = read(header(FrameType.CONTROL, 0)).next()
        assertIs<Frame.Control>(f)
        assertEquals("", f.text)
    }

    @Test
    fun concurrentWritersNeverInterleaveFrames() {
        val out = ByteArrayOutputStream()
        val w = FrameWriter(out)
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            thread {
                start.await()
                repeat(200) { i ->
                    if (i % 2 == 0) w.control("{\"thread\":$t,\"i\":$i}") else w.data(ByteArray(300) { t.toByte() }, 0, 300)
                }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        w.flush()
        val r = read(out.toByteArray())
        var controls = 0
        var datas = 0
        while (true) {
            when (val f = r.next() ?: break) {
                is Frame.Control -> {
                    assertTrue(f.text.startsWith("{\"thread\":"))
                    controls++
                }
                is Frame.Data -> {
                    val first = f.buffer[0]
                    assertTrue((0 until f.length).all { f.buffer[it] == first }, "data frame mixed bytes from two threads")
                    datas++
                }
            }
        }
        assertEquals(800, controls)
        assertEquals(800, datas)
    }
}
