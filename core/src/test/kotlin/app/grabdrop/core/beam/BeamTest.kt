package app.grabdrop.core.beam

import app.grabdrop.core.testutil.CameraSim
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BeamTest {
    private fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test
    fun anItemCarriesItsNameTypeAndBytesAndProvesThem() {
        val item = BeamItem("photo 📷 2026.jpg", "image/jpeg", bytes(10_000, 1))
        val blob = item.pack()
        val back = assertNotNull(BeamItem.unpack(blob))
        assertEquals(item.name, back.name)
        assertEquals(item.mime, back.mime)
        assertContentEquals(item.data, back.data)
        val tampered = blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertNull(BeamItem.unpack(tampered), "a changed byte fails its SHA-256")
        assertNull(BeamItem.unpack(ByteArray(100)), "not a beam")
        assertNull(BeamItem.unpack(blob.copyOf(30)), "cut short")
        assertNotNull(BeamItem.unpack(BeamItem("", "", ByteArray(0)).pack()), "empty is fine")
    }

    @Test
    fun whatWasStagedTogetherGoesTogether() {
        val items = listOf(
            BeamItem("IMG_1.jpg", "image/jpeg", bytes(30_000, 11)),
            BeamItem("notes 📝.txt", "text/plain", "milk, eggs, the beam".toByteArray()),
            BeamItem("empty.bin", "application/octet-stream", ByteArray(0)),
        )
        val blob = BeamBundle.pack(items)
        assertEquals(BeamBundle.overhead(items.map { it.name to it.mime }) + items.sumOf { it.data.size }, blob.size.toLong())
        val back = assertNotNull(BeamBundle.unpack(blob))
        assertEquals(items.map { it.name }, back.map { it.name })
        for ((a, b) in items.zip(back)) assertContentEquals(a.data, b.data)
        // One item is just the item, as a phone without bundles would beam it.
        val single = BeamBundle.pack(items.take(1))
        assertContentEquals(items[0].pack(), single)
        assertEquals("IMG_1.jpg", BeamBundle.unpack(single)!!.single().name)
        // Any change to any item, or a bundle cut short or padded, is refused whole.
        val tampered = blob.copyOf().also { it[blob.size - 25] = (it[blob.size - 25].toInt() xor 1).toByte() }
        assertNull(BeamBundle.unpack(tampered))
        assertNull(BeamBundle.unpack(blob.copyOf(blob.size - 1)))
        assertNull(BeamBundle.unpack(blob + byteArrayOf(0)))
        assertNull(BeamBundle.unpack("GDBN".toByteArray() + byteArrayOf(0, 1)), "a bundle of one is not a bundle")
        // A typed note or a shared link travels marked as one, so it arrives as text, not as a file.
        val link = BeamItem("Link.txt", BeamItem.SNIPPET_MIME, "https://example.com/a".toByteArray())
        val got = BeamBundle.unpack(BeamBundle.pack(listOf(link)))!!.single()
        assertTrue(BeamItem.isSnippet(got.mime))
        assertFalse(BeamItem.isSnippet("text/plain"), "a text file is a file")
        assertFalse(BeamItem.isSnippet("text/html; grabdrop=snippet"), "only plain text is a snippet")
    }

    @Test
    fun recordsStraightFromSenderToReceiverRebuildTheItem() {
        val blob = BeamItem("doc.pdf", "application/pdf", bytes(150_000, 2)).pack()
        val sender = BeamSender(blob, stream = 1234)
        val receiver = BeamReceiver()
        var sent = 0
        while (!receiver.isComplete) {
            for (r in sender.nextRecords(9)) receiver.add(r)
            sent += 9
            assertTrue(sent < sender.symbols * 2, "never finished")
        }
        assertContentEquals(blob, receiver.result())
        assertTrue(sent <= sender.symbols + 9, "with nothing lost the data symbols are enough: $sent for ${sender.symbols}")
    }

    @Test
    fun aBeamLargerThanOneBlockArrivesWhole() {
        val blob = bytes((Beam.BLOCK_BYTES + 200_000).toInt(), 3)
        val sender = BeamSender(blob, stream = 99)
        assertEquals(2, Beam.blocksFor(blob.size.toLong()))
        val receiver = BeamReceiver()
        val random = Random(3)
        var sent = 0
        while (!receiver.isComplete) {
            for (r in sender.nextRecords(16)) if (random.nextDouble() >= 0.2) receiver.add(r)
            sent += 16
            assertTrue(sent < sender.symbols * 3, "never finished: ${receiver.progress}")
        }
        assertContentEquals(blob, receiver.result())
        println("two blocks, 20% lost: ${sent} records sent for ${sender.symbols} data symbols")
        assertTrue(sent < sender.symbols * 1.45, "the blocks finish together: $sent for ${sender.symbols}")
    }

    @Test
    fun twoStreamsAtOnceNeverMix() {
        val aBlob = BeamItem("a", "text/plain", bytes(8_000, 4)).pack()
        val bBlob = BeamItem("b", "text/plain", bytes(3_000, 5)).pack()
        val a = BeamSender(aBlob, stream = 1)
        val b = BeamSender(bBlob, stream = 2)
        val receiver = BeamReceiver()
        // Interleaved, as two phones beaming in one camera's view.
        while (!receiver.isComplete) {
            a.nextRecords(2).forEach { receiver.add(it) }
            b.nextRecords(2).forEach { receiver.add(it) }
        }
        assertEquals("b", BeamItem.unpack(receiver.result()!!)!!.name, "the smaller one completes first, unharmed")
        assertFalse(receiver.add(a.nextRecords(1).single().copy(stream = 2)), "a record contradicting its stream is not mixed in")
        // A fresh receiver given the same mix still rebuilds a whole, too.
        val r2 = BeamReceiver()
        val a2 = BeamSender(aBlob, stream = 1)
        val stray = BeamSender(bBlob, stream = 7).nextRecords(3)
        stray.forEach { r2.add(it) }
        while (!r2.isComplete) a2.nextRecords(3).forEach { r2.add(it) }
        assertContentEquals(aBlob, r2.result(), "three stray records of another beam do not disturb this one")
    }

    /**
     * A sealed beam as the two phones and a bystander see it: the catching phone rebuilds the ciphertext,
     * waits for its key and opens it when the key record comes; a bystander with every record, the key
     * record too, never does; nor does a build that knows nothing of sealed beams.
     */
    @Test
    fun aSealedBeamOpensOnlyForThePhoneThatAnswered() {
        val blob = BeamBundle.pack(listOf(BeamItem("note.txt", "text/plain", bytes(20_000, 7)), BeamItem("pic.jpg", "image/jpeg", bytes(30_000, 8))))
        val stream = 0x5EA1
        val sealed = BeamSeal.seal(blob, stream)
        val sender = BeamSender(sealed.ciphertext, stream, sealed = true)
        val catcher = BeamReceiver(BeamKeys())
        val bystander = BeamReceiver(BeamKeys())
        val old = BeamReceiver()
        fun frame() = sender.nextRecords(9).also { rs -> rs.forEach { catcher.add(it); bystander.add(it); old.add(it) } }
        frame()
        assertTrue(catcher.sealed && catcher.needsKey, "sealed: time to chime its key")
        var frames = 1
        while (!catcher.locked) {
            frame()
            assertTrue(++frames < 200, "never rebuilt")
        }
        assertFalse(catcher.isComplete, "all the data, no key yet: locked")
        assertTrue(catcher.needsKey)
        // The beaming side hears the catching phone's key and beams it, wrapped.
        val ear = BeamKeyListener()
        val heard = catcher.keys!!.chimes().flatMap { ear.on(it) }.single()
        sender.setKey(assertNotNull(BeamSeal.keyRecord(sealed, stream, heard)))
        val withKey = frame()
        assertEquals(1, withKey.count { it.block == BeamSeal.KEY_BLOCK }, "one key record in the frame")
        withKey.forEach { assertEquals(it, LightRecord.fromCodeword(it.toCodeword()), "a sealed record survives its codeword") }
        assertTrue(catcher.isComplete)
        assertFalse(catcher.needsKey)
        assertEquals(listOf("note.txt", "pic.jpg"), BeamBundle.unpack(catcher.result()!!)!!.map { it.name })
        repeat(30) { frame() }
        assertFalse(bystander.isComplete, "a bystander with every record opens nothing")
        assertTrue(bystander.locked)
        assertFalse(old.isComplete, "nor does a build without sealed beams")
    }

    /**
     * Anyone who heard the catching phone's public key can make a key record for it, wrapping a key of
     * their own. Arriving first, several of them, they still do not keep the real key out.
     */
    @Test
    fun forgedKeyRecordsDoNotKeepTheRealKeyOut() {
        val blob = bytes(30_000, 12)
        val stream = 0xF0A6
        val sealed = BeamSeal.seal(blob, stream)
        val sender = BeamSender(sealed.ciphertext, stream, sealed = true)
        val catcher = BeamReceiver(BeamKeys())
        // Five forgers, each sealing its own content for the catcher's key (heard by chime, so public).
        repeat(5) { f ->
            val fake = BeamSeal.seal(bytes(30_000, 100L + f), stream)
            catcher.add(LightRecord(stream, sealed.ciphertext.size.toLong(), BeamSeal.KEY_BLOCK, f.toLong(), BeamSeal.keyRecord(fake, stream, catcher.keys!!.public)!!, sealed = true))
        }
        assertFalse(catcher.needsKey, "a key came (it cannot tell a forged one until the data is whole)")
        sender.setKey(BeamSeal.keyRecord(sealed, stream, catcher.keys!!.public)!!)
        var frames = 0
        while (!catcher.isComplete) {
            sender.nextRecords(9).forEach { catcher.add(it) }
            assertTrue(++frames < 200, "never opened: locked ${catcher.locked}, failed ${catcher.failed}")
        }
        assertContentEquals(blob, catcher.result(), "the real key opened it")
    }

    @Test
    fun theKeyRecordGoesOutInEveryFrameAtFirstThenNowAndThen() {
        val sealed = BeamSeal.seal(bytes(200_000, 9), 3)
        val sender = BeamSender(sealed.ciphertext, 3, sealed = true)
        assertTrue(sender.nextRecords(10).none { it.block == BeamSeal.KEY_BLOCK }, "no key heard yet")
        sender.setKey(BeamSeal.keyRecord(sealed, 3, BeamKeys().public)!!)
        val withKey = List(60) { sender.nextRecords(10).count { it.block == BeamSeal.KEY_BLOCK } }
        assertTrue(withKey.all { it <= 1 }, "at most one a frame")
        assertEquals(BeamSender.KEY_FIRST_FRAMES, withKey.take(BeamSender.KEY_FIRST_FRAMES).sum(), "every frame at first")
        val later = withKey.drop(BeamSender.KEY_FIRST_FRAMES).sum()
        assertTrue(later in 8..12, "then every ${BeamSender.KEY_EVERY}th frame: $later of 40")
        assertFailsWith<IllegalArgumentException>("an open beam carries no key") { BeamSender(bytes(10, 1), 4).setKey(ByteArray(LightRecord.PAYLOAD)) }
    }

    @Test
    fun tooLargeIsRefused() {
        assertFailsWith<IllegalArgumentException> { BeamSender(ByteArray((Beam.MAX_BYTES + 1).toInt()), 1) }
    }

    /**
     * The whole path through a simulated camera: each frame drawn as the screen shows it, photographed
     * from a hand-held angle in uneven light, some frames missed and some caught half drawn, read back
     * and rebuilt, byte for byte.
     */
    @Test
    fun aPhotoBeamedThroughACameraArrivesByteForByte() {
        val item = BeamItem("IMG_2041.jpg", "image/jpeg", bytes(40_000, 6))
        val blob = item.pack()
        val sender = BeamSender(blob, stream = 0x5eed)
        val grid = LightGrid(40, 72)
        val receiver = BeamReceiver()
        val decoder = LightDecoder()
        val random = Random(6)
        var frames = 0
        var missed = 0
        var halves = 0
        var previous: IntArray? = null
        while (!receiver.isComplete) {
            val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
            frames++
            assertTrue(frames < 400, "never finished: ${receiver.progress}")
            if (random.nextDouble() < 0.15) { missed++; previous = cells; continue }
            val shot = CameraSim.Shot(
                fill = 0.72 + random.nextDouble() * 0.18, rollDeg = random.nextDouble() * 16 - 8, tilt = random.nextDouble() * 0.12,
                blur = random.nextInt(2), noise = 3 + random.nextDouble() * 4,
                gains = doubleArrayOf(0.85 + random.nextDouble() * 0.3, 0.85 + random.nextDouble() * 0.3, 0.85 + random.nextDouble() * 0.3),
                seed = frames.toLong(),
            )
            var photo = CameraSim.photograph(CameraSim.screen(grid, cells, 8), shot)
            val prev = previous
            if (prev != null && random.nextDouble() < 0.2) {
                halves++
                val other = CameraSim.photograph(CameraSim.screen(grid, prev, 8), shot)
                photo = CameraSim.mixed(other, photo, random.nextInt(photo.height))
            }
            decoder.decode(photo).records.forEach { receiver.add(it) }
            previous = cells
        }
        val back = assertNotNull(BeamItem.unpack(receiver.result()!!))
        assertEquals(item.name, back.name)
        assertContentEquals(item.data, back.data)
        val ideal = (sender.symbols + grid.codewords - 1) / grid.codewords
        println("beamed ${item.data.size} bytes in $frames frames ($missed missed, $halves half drawn); with nothing lost $ideal would do")
        assertTrue(frames <= ideal * 2, "$frames frames for an ideal $ideal")
    }
}
