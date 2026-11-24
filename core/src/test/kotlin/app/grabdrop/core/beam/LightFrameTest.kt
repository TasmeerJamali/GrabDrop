package app.grabdrop.core.beam

import app.grabdrop.core.testutil.CameraSim
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LightFrameTest {
    private val grid = LightGrid(40, 72)

    private fun records(n: Int, stream: Int = 77, seed: Long = 1): List<LightRecord> {
        val random = Random(seed)
        return List(n) { i -> LightRecord(stream, 123_456, 0, i.toLong(), ByteArray(LightRecord.PAYLOAD).also { random.nextBytes(it) }) }
    }

    private fun frame(recs: List<LightRecord>, g: LightGrid = grid) = LightEncoder.cells(g, recs.map { it.toCodeword() })

    private fun shoot(cells: IntArray, shot: CameraSim.Shot, g: LightGrid = grid, cellPx: Int = 8) =
        CameraSim.photograph(CameraSim.screen(g, cells, cellPx), shot)

    @Test
    fun theLayoutLeavesMostCellsForData() {
        assertEquals(40 * 72, grid.columns * grid.rows)
        assertTrue(grid.dataCells.size > grid.columns * grid.rows * 0.7, "${grid.dataCells.size} data cells")
        assertEquals(grid.dataCells.size / 4, grid.capacityBytes)
        assertTrue(grid.codewords >= 2, "${grid.codewords} codewords")
        // Every data cell is DATA, and none is counted twice.
        assertEquals(grid.dataCells.size, grid.dataCells.toSet().size)
        assertTrue(grid.dataCells.all { grid.role(it % grid.columns, it / grid.columns) == LightGrid.Role.DATA })
        // A phone screen of 1080 by 2400 pixels at 15-pixel cells.
        val phone = LightGrid.forScreen(1080, 2400, 15)
        println("1080x2400 at 15 px: ${phone.columns}x${phone.rows} cells, ${phone.codewords} codewords, ${phone.codewords * LightRecord.PAYLOAD} payload bytes per frame")
        assertTrue(phone.codewords >= 7)
    }

    @Test
    fun aRecordCrossesTheCodewordIntactAndRepairsItself() {
        val r = records(1).single()
        val cw = r.toCodeword()
        assertEquals(255, cw.size)
        assertEquals(r, LightRecord.fromCodeword(cw))
        val damaged = cw.copyOf()
        val random = Random(5)
        for (p in (0 until 255).shuffled(random).take(16)) damaged[p] = (damaged[p].toInt() xor (1 + random.nextInt(255))).toByte()
        assertEquals(r, LightRecord.fromCodeword(damaged), "16 damaged bytes are repaired")
        for (p in (0 until 255).shuffled(random).take(40)) damaged[p] = (damaged[p].toInt() xor 0x5a).toByte()
        assertNull(LightRecord.fromCodeword(damaged), "40 are too many, and are refused")
        assertNull(LightRecord.fromCodeword(ByteArray(255)), "not a record")
    }

    @Test
    fun aFramePhotographedSquareOnReadsCompletely() {
        val recs = records(grid.codewords)
        val result = LightDecoder().decode(shoot(frame(recs), CameraSim.Shot()))
        assertEquals(grid.columns, result.grid?.columns, "columns found")
        assertEquals(grid.rows, result.grid?.rows, "rows found")
        assertEquals(recs.toSet(), result.records.toSet())
    }

    /** A front camera that hands over a mirrored picture: the frame still reads whole, any way round. */
    @Test
    fun aMirroredPictureReads() {
        val recs = records(grid.codewords, seed = 5)
        for (roll in listOf(0.0, 90.0, 180.0, -12.0)) {
            val fill = if (roll == 90.0) 0.5 else 0.75
            val photo = shoot(frame(recs), CameraSim.Shot(rollDeg = roll, fill = fill))
            val mirror = ArrayImage(photo.width, photo.height, IntArray(photo.width * photo.height) { i ->
                val y = i / photo.width
                val x = i % photo.width
                photo.pixels[y * photo.width + (photo.width - 1 - x)]
            })
            val result = LightDecoder().decode(mirror)
            assertEquals(recs.toSet(), result.records.toSet(), "mirrored, turned $roll degrees (grid ${result.grid?.columns}x${result.grid?.rows})")
        }
    }

    /** The cheap check the hand camera runs on every frame: a beam in view, not a colourful room. */
    @Test
    fun theHandCameraCanTellABeamIsInView() {
        val photo = shoot(frame(records(grid.codewords, seed = 6)), CameraSim.Shot(width = 640, height = 480, fill = 0.6))
        assertTrue(LightDecoder.presenceOf(photo) > 0.08, "a beam in view: ${LightDecoder.presenceOf(photo)}")
        val magentaRoom = ArrayImage(640, 480, IntArray(640 * 480) { if (it % 7 < 3) 0xFFEE22EE.toInt() else 0xFF777777.toInt() })
        val greenRoom = ArrayImage(640, 480, IntArray(640 * 480) { if (it % 5 < 2) 0xFF22DD22.toInt() else 0xFFCCCCCC.toInt() })
        assertEquals(0.0, LightDecoder.presenceOf(magentaRoom), "magenta alone is not a beam")
        assertEquals(0.0, LightDecoder.presenceOf(greenRoom), "green alone is not a beam")
    }

    /** Night Light (attenuated blue) and dim screens still trigger optical beam detection without false positives on warm scenes. */
    @Test
    fun theHandCameraSeesABeamUnderNightLightAndDimScreens() {
        val cells = frame(records(grid.codewords, seed = 8))
        val nightLight = shoot(cells, CameraSim.Shot(width = 640, height = 480, fill = 0.6, gains = doubleArrayOf(1.0, 0.85, 0.45)))
        val dim = shoot(cells, CameraSim.Shot(width = 640, height = 480, fill = 0.6, gains = doubleArrayOf(0.58, 0.58, 0.58)))
        assertTrue(LightDecoder.presenceOf(nightLight) > 0.06, "Night Light beam: ${LightDecoder.presenceOf(nightLight)}")
        assertTrue(LightDecoder.presenceOf(dim) > 0.06, "dim screen beam: ${LightDecoder.presenceOf(dim)}")
        // Warm skin/wood/tungsten room must never pass for a beam.
        val warmRoom = ArrayImage(640, 480, IntArray(640 * 480) { i ->
            when (i % 3) {
                0 -> 0xFFD8A078.toInt() // skin/wood
                1 -> 0xFFC8B090.toInt() // warm wall
                else -> 0xFF607058.toInt() // muted plant
            }
        })
        assertEquals(0.0, LightDecoder.presenceOf(warmRoom), "warm room is not a beam")
    }

    @Test
    fun anyWayRoundReads() {
        val recs = records(grid.codewords, seed = 2)
        for (roll in listOf(0.0, 90.0, 180.0, 270.0, 17.0, -23.0)) {
            // Turned across the picture the screen must be smaller to fit.
            val fill = if (roll == 90.0 || roll == 270.0) 0.5 else 0.75
            val result = LightDecoder().decode(shoot(frame(recs), CameraSim.Shot(rollDeg = roll, fill = fill)))
            assertEquals(recs.toSet(), result.records.toSet(), "turned $roll degrees (found ${result.finders} finders, grid ${result.grid?.columns}x${result.grid?.rows})")
        }
    }

    @Test
    fun aTiltedBlurredTintedNoisyPhotoStillReads() {
        val recs = records(grid.codewords, seed = 3)
        var got = 0
        var total = 0
        val random = Random(3)
        repeat(12) { i ->
            val shot = CameraSim.Shot(
                fill = 0.65 + random.nextDouble() * 0.25,
                rollDeg = random.nextDouble() * 30 - 15,
                tilt = random.nextDouble() * 0.25,
                blur = random.nextInt(3),
                gains = doubleArrayOf(0.7 + random.nextDouble() * 0.5, 0.7 + random.nextDouble() * 0.5, 0.7 + random.nextDouble() * 0.5),
                gamma = 0.8 + random.nextDouble() * 0.6,
                noise = 3.0 + random.nextDouble() * 6,
                seed = i.toLong(),
            )
            val result = LightDecoder().decode(shoot(frame(recs), shot))
            got += result.records.count { it in recs }
            total += recs.size
            println("  shot $i: ${result.records.size}/${recs.size} records, ${result.finders} finders, grid ${result.grid?.columns}x${result.grid?.rows}; " +
                "fill %.2f roll %.0f tilt %.2f blur %d gains %.2f/%.2f/%.2f gamma %.2f noise %.1f".format(shot.fill, shot.rollDeg, shot.tilt, shot.blur, shot.gains[0], shot.gains[1], shot.gains[2], shot.gamma, shot.noise))
            assertTrue(result.records.all { it in recs }, "never a wrong record ($shot)")
        }
        println("hard shots: $got of $total records read")
        assertTrue(got >= total * 0.9, "$got of $total")
    }

    @Test
    fun aFrameCaughtHalfDrawnGivesTheRecordsOfEachHalf() {
        val a = records(grid.codewords, stream = 5, seed = 4)
        val b = records(grid.codewords, stream = 5, seed = 5).map { it.copy(esi = it.esi + 100) }
        // Square on, so picture rows run along the grid's rows (the screen is turned a quarter: columns).
        val shot = CameraSim.Shot(fill = 0.8)
        val pa = shoot(frame(a), shot)
        val pb = shoot(frame(b), shot)
        val mixed = CameraSim.mixed(pa, pb, pa.height / 2)
        val result = LightDecoder().decode(mixed)
        assertTrue(result.records.all { it in a || it in b }, "nothing garbled gets through")
        println("half-drawn frame: ${result.records.count { it in a }} of A, ${result.records.count { it in b }} of B, of ${grid.codewords} each")
    }

    @Test
    fun aPictureWithoutAFrameGivesNothing() {
        val random = Random(9)
        val noise = ArrayImage(640, 480, IntArray(640 * 480) { (0xFF shl 24) or random.nextInt(0x1000000) })
        val result = LightDecoder().decode(noise)
        assertTrue(result.records.isEmpty())
        val flat = ArrayImage(320, 240, IntArray(320 * 240) { 0xFF808080.toInt() })
        assertTrue(LightDecoder().decode(flat).records.isEmpty())
    }

    @Test
    fun aPhoneSizedFrameReads() {
        val phone = LightGrid.forScreen(1080, 2400, 15)
        val recs = records(phone.codewords, seed = 6)
        val shot = CameraSim.Shot(width = 1920, height = 1080, fill = 0.9, rollDeg = 4.0, tilt = 0.08, blur = 1, noise = 4.0, gains = doubleArrayOf(1.05, 0.95, 0.9))
        val picture = shoot(frame(recs, phone), shot, phone, cellPx = 15)
        val decoder = LightDecoder()
        repeat(3) { decoder.decode(picture) }  // warm up the JIT, as a phone's decoder is after its first frames
        val started = System.nanoTime()
        val result = decoder.decode(picture)
        val ms = (System.nanoTime() - started) / 1_000_000
        println("phone frame ${phone.columns}x${phone.rows}: ${result.records.size} of ${recs.size} records, decoded in $ms ms")
        assertNotNull(result.grid)
        assertTrue(result.records.size >= recs.size - 1, "${result.records.size} of ${recs.size}")
        assertContentEquals(recs.map { it.esi }.toLongArray().sortedArray().take(result.records.size).toLongArray(), result.records.map { it.esi }.sorted().toLongArray().take(result.records.size).toLongArray().let { it }.also { })
    }
}
