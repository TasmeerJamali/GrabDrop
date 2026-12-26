package app.grabdrop.core.beam

import app.grabdrop.core.testutil.CameraSim
import java.util.Arrays
import java.util.Random
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The closed loop through a simulated camera: a phone-shaped screen beams, the catching side answers by
 * "sound" (a message arriving [LATENCY] frames later, as a chime takes most of a second), and the
 * beaming side resizes its cells. Compared with the same beam at a fixed size.
 */
class BeamLoopTest {
    /** Quiet first: an answer the beaming side acts on stays quiet; one it ignores comes again audibly. */
    @Test
    fun aQuietAnswerThatIsNotActedOnComesAgainAudibly() {
        val seen = Chime.Message(Chime.Kind.SEEN, 7, 120)  // the camera sees 12 px a cell: the beam should pack tighter
        // Heard: the next frames show smaller cells.
        val heard = QuietFirst(confirmMs = 2_500)
        assertEquals(Chime.Band.QUIET, heard.band)
        heard.sent(seen, 12.0)
        heard.played(1_000)
        assertNull(heard.onFrame(12.0, 1_500), "not yet")
        assertNull(heard.onFrame(6.0, 2_000), "cells smaller: it was heard")
        assertTrue(heard.quietHeard)
        assertNull(heard.onFrame(6.0, 9_000))
        assertEquals(Chime.Band.QUIET, heard.band, "it stays quiet")
        // Not heard: the cells stay as they were 2.5 s after the chime ended.
        val deaf = QuietFirst(confirmMs = 2_500)
        deaf.sent(seen, 12.0)
        assertNull(deaf.onFrame(12.0, 60_000), "not played yet (queued behind other chimes): no verdict")
        deaf.played(61_000)
        assertNull(deaf.onFrame(12.0, 62_000))
        assertEquals(seen, deaf.onFrame(12.0, 63_600), "again, audibly")
        assertEquals(Chime.Band.AUDIBLE, deaf.band, "and audibly from then on")
        assertNull(deaf.onFrame(12.0, 70_000), "once")
        // A GROW sent with no grid seen: any frame read again counts as acted on.
        val grow = QuietFirst()
        grow.sent(Chime.Message(Chime.Kind.GROW, 7, 150), 0.0)
        grow.played(0)
        assertNull(grow.onFrame(0.0, 1_000))
        assertNull(grow.onFrame(8.0, 1_200))
        assertTrue(grow.quietHeard)
        // A SEEN that changes nothing on the beaming side (cells already small) is not checked: no repeat.
        val small = QuietFirst()
        small.sent(Chime.Message(Chime.Kind.SEEN, 7, 55), 5.5)
        small.played(0)
        assertNull(small.onFrame(5.5, 30_000))
        assertEquals(Chime.Band.QUIET, small.band)
        // A key: the first round quietly, a second one (the first went unheard) audibly.
        val key = QuietFirst()
        assertEquals(Chime.Band.QUIET, key.keyBand(1))
        assertEquals(Chime.Band.AUDIBLE, key.keyBand(2))
        assertEquals(Chime.Band.AUDIBLE, key.band)
    }

    private val screenW = 720
    private val screenH = 1360
    private val startCell = 9

    private class Run(val frames: Int, val finalCell: Int, val grows: Int, val seen: Double, val data: ByteArray)

    /** A frame as a phone's screen shows it: white, whole pixels per cell, centred (as BeamView draws). */
    private fun canvas(grid: LightGrid, cells: IntArray): ArrayImage {
        val px = IntArray(screenW * screenH)
        Arrays.fill(px, 0xFFFFFFFF.toInt())
        val cell = min(screenW / (grid.columns + 4), screenH / (grid.rows + 4))
        val left = (screenW - grid.columns * cell) / 2
        val top = (screenH - grid.rows * cell) / 2
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            val c = cells[y * grid.columns + x]
            for (dy in 0 until cell) {
                val at = (top + y * cell + dy) * screenW + left + x * cell
                Arrays.fill(px, at, at + cell, c)
            }
        }
        return ArrayImage(screenW, screenH, px)
    }

    private fun beam(blob: ByteArray, shot: CameraSim.Shot, adaptive: Boolean, maxFrames: Int = 500): Run {
        val pacer = BeamPacer(startCell, MIN_CELL, MAX_CELL)
        var cellPx = startCell
        val sender = BeamSender(blob, 4242)
        val receiver = BeamReceiver()
        val decoder = LightDecoder()
        val watch = BeamWatch()
        val pending = ArrayDeque<Pair<Int, Chime.Message>>()
        var frames = 0
        var grows = 0
        var seen = 0.0
        while (!receiver.isComplete) {
            frames++
            assertTrue(frames < maxFrames, "stalled at ${(receiver.progress * 100).toInt()}% with cells of $cellPx px")
            while (pending.isNotEmpty() && pending.first().first <= frames) {
                val m = pending.removeFirst().second
                if (adaptive) pacer.on(m)?.let { cellPx = it }
            }
            val grid = LightGrid.forScreen(screenW, screenH, cellPx)
            val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
            val photo = CameraSim.photograph(canvas(grid, cells), shot.copy(seed = frames.toLong()))
            val result = decoder.decode(photo)
            var added = 0
            for (r in result.records) if (receiver.add(r)) added++
            val m = watch.onFrame(result, added, receiver.stream, frames * 1000L / 15)
            if (m != null) {
                if (m.kind == Chime.Kind.SEEN) seen = m.extra / 10.0
                if (m.kind == Chime.Kind.GROW) grows++
                pending.addLast(frames + LATENCY to m)
            }
        }
        return Run(frames, cellPx, grows, seen, receiver.result()!!)
    }

    private fun item(n: Int) = BeamItem("photo.jpg", "image/jpeg", ByteArray(n).also { Random(n.toLong()).nextBytes(it) }).pack()

    private val camera = CameraSim.Shot(width = 1280, height = 720, noise = 3.0, rollDeg = 3.0, tilt = 0.04)

    @Test
    fun theCatchingSideMeasuresItsCells() {
        val grid = LightGrid.forScreen(screenW, screenH, startCell)
        val sender = BeamSender(item(5_000), 1)
        val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
        val shot = camera.copy(fill = 0.95)
        val result = LightDecoder().decode(CameraSim.photograph(canvas(grid, cells), shot))
        // CameraSim scales the screen by fill x min(1280 / 1360, 720 / 720), turned to lie along the picture.
        val expected = startCell * 0.95 * (1280.0 / 1360)
        assertTrue(result.cellPx in expected * 0.85..expected * 1.15, "measured ${result.cellPx}, expected about $expected")
        assertTrue(result.presence > 0.1, "a beam in view shows its colours: ${result.presence}")
        val wall = ArrayImage(1280, 720, IntArray(1280 * 720) { 0xFF22CC22.toInt() })
        assertEquals(0.0, LightDecoder().decode(wall).presence, "a green wall alone is not a beam")
    }

    @Test
    fun aPacerNeverShrinksAgainOnceItGrew() {
        val p = BeamPacer(9, 4, 18)
        assertEquals(6, p.on(Chime.Message(Chime.Kind.SEEN, 1, 80)))
        assertEquals(9, p.on(Chime.Message(Chime.Kind.GROW, 1, 150)))
        assertNull(p.on(Chime.Message(Chime.Kind.SEEN, 1, 80)), "after a grow, never smaller again")
        assertEquals(14, p.on(Chime.Message(Chime.Kind.GROW, 1, 150)))
        assertNull(p.on(Chime.Message(Chime.Kind.SEEN, 1, 200)))
    }

    @Test
    fun aPacerStaysWithinWhatTheScreenCanCarry() {
        val p = BeamPacer(9, 4, 18)
        assertNull(p.limit(12), "9 fits under 12")
        assertEquals(12, p.on(Chime.Message(Chime.Kind.GROW, 1, 150)), "9 x 1.5 rounds up to 14; the screen carries at most 12")
        assertEquals(10, p.limit(10), "a turned screen carries less: down at once")
        assertNull(p.on(Chime.Message(Chime.Kind.GROW, 1, 150)), "already at the most this screen carries")
        val tiny = BeamPacer(9, 6, 18)
        assertEquals(6, tiny.limit(3), "never below the smallest allowed, even when the screen says less")
    }

    @Test
    fun paceRules() {
        val seen = { px: Double -> Chime.Message(Chime.Kind.SEEN, 1, (px * 10).toInt()) }
        assertNull(BeamPace.next(seen(6.0), 13, 4, 30), "cells seen small enough stay")
        assertEquals(8, BeamPace.next(seen(12.0), 13, 4, 30), "never below 60% at once")
        assertEquals(9, BeamPace.next(seen(7.5), 13, 4, 30))
        assertEquals(10, BeamPace.next(seen(25.0), 13, 10, 30), "not below the smallest allowed")
        assertEquals(15, BeamPace.next(Chime.Message(Chime.Kind.GROW, 1, 150), 10, 4, 30))
        assertEquals(12, BeamPace.next(Chime.Message(Chime.Kind.GROW, 1, 150), 10, 4, 12), "not above the largest allowed")
        assertNull(BeamPace.next(Chime.Message(Chime.Kind.CAUGHT, 1, 100), 10, 4, 30))
    }

    @Test
    fun theWatchSaysSeenOnceThenGrowsOnlyWhenStuckInView() {
        val w = BeamWatch(stuckMs = 1_000, growEveryMs = 2_000, coldMs = 1_000)
        val inView = LightDecoder.Result(emptyList(), null, 0, 4, 0.0)
        val read = LightDecoder.Result(emptyList(), LightGrid(40, 72), 2, 4, 8.4)
        val away = LightDecoder.Result(emptyList(), null, 0, 1, 0.0)
        assertNull(w.onFrame(inView, 0, null, 0), "nothing to say before any record")
        assertEquals(Chime.Message(Chime.Kind.SEEN, 7, 84), w.onFrame(read, 3, 7, 100))
        assertNull(w.onFrame(read, 2, 7, 200), "seen is said once")
        assertNull(w.onFrame(inView, 0, 7, 900), "not stuck yet")
        assertNull(w.onFrame(away, 0, 7, 1_500), "the camera looked away: not the cells' fault")
        assertNull(w.onFrame(inView, 0, 7, 1_600), "back in view: the count starts again")
        assertEquals(Chime.Kind.GROW, w.onFrame(inView, 0, 7, 2_600)?.kind, "in view a whole second and nothing read")
        assertNull(w.onFrame(inView, 0, 7, 3_600), "not again so soon")
        assertEquals(Chime.Kind.GROW, w.onFrame(inView, 0, 7, 4_700)?.kind)
        assertNull(w.onFrame(read, 1, 7, 5_000), "after a grow, no more seen: the loop found this camera's limit")
        // A colourful scene seen long before the beam does not count as the beam being stuck in view.
        val scene = BeamWatch(coldMs = 1_000)
        val colourful = LightDecoder.Result(emptyList(), null, 0, 0, 0.0, presence = 0.2)
        assertNull(scene.onFrame(colourful, 0, null, 0))
        assertNull(scene.onFrame(away, 0, null, 5_000), "looked elsewhere")
        assertNull(scene.onFrame(inView, 0, null, 5_100), "the beam appears: no grow at once")
        // Without any grow: seen again while the cells still look large (a camera held very close)...
        val close = BeamWatch(stuckMs = 1_000)
        assertEquals(Chime.Kind.SEEN, close.onFrame(read, 3, 7, 0)?.kind)
        assertEquals(Chime.Message(Chime.Kind.SEEN, 7, 84), close.onFrame(read, 1, 7, 3_000))
        // ...but not once they look small, and never more than three times.
        val small = LightDecoder.Result(emptyList(), LightGrid(40, 72), 2, 4, 5.2)
        assertNull(close.onFrame(small, 1, 7, 6_500))
        assertEquals(Chime.Kind.SEEN, close.onFrame(read, 1, 7, 7_000)?.kind)
        assertNull(close.onFrame(read, 1, 7, 11_000), "three seen at most")
        // In view but nothing ever read (cells too small for this camera from the start): grow, for any beam.
        val fresh = BeamWatch(coldMs = 1_000)
        assertNull(fresh.onFrame(inView, 0, null, 0))
        assertEquals(Chime.Message(Chime.Kind.GROW, BeamWatch.ANY_STREAM, 150), fresh.onFrame(inView, 0, null, 1_000))
    }

    /** A camera close up sees big cells: the loop packs the frames tighter and the beam takes far fewer frames. */
    @Test
    fun aCloseCameraGetsTheBeamMuchFaster() {
        val blob = item(100_000)
        val shot = camera.copy(fill = 0.95)
        val fixed = beam(blob, shot, adaptive = false)
        val loop = beam(blob, shot, adaptive = true)
        assertContentEquals(blob, loop.data)
        println("close camera: fixed ${fixed.frames} frames, loop ${loop.frames} frames (cells $startCell -> ${loop.finalCell} px, seen ${loop.seen} camera px, ${loop.grows} grows)")
        assertTrue(loop.finalCell < startCell, "cells shrank")
        assertTrue(loop.frames < fixed.frames * 0.7, "${loop.frames} vs ${fixed.frames}")
    }

    /** A camera further off already sees small cells: the loop leaves the beam as it is. */
    @Test
    fun aFarCameraIsLeftAlone() {
        val blob = item(30_000)
        val shot = camera.copy(fill = 0.6)
        val fixed = beam(blob, shot, adaptive = false)
        val loop = beam(blob, shot, adaptive = true)
        assertContentEquals(blob, loop.data)
        println("far camera: fixed ${fixed.frames} frames, loop ${loop.frames} frames (cells ${loop.finalCell} px, seen ${loop.seen} camera px)")
        assertEquals(startCell, loop.finalCell)
        assertTrue(loop.frames <= fixed.frames + 3, "${loop.frames} vs ${fixed.frames}")
    }

    /**
     * Close but out of focus: the cells look big, so the loop shrinks them, then the blur leaves the
     * smaller cells unreadable; the catching side asks for larger cells and the beam finishes anyway.
     */
    @Test
    fun anOutOfFocusCameraRecoversByGrowing() {
        // At this blur 9 px cells read whole and 7 px cells not at all (measured): the loop's first shrink fails.
        val blob = item(60_000)
        val shot = camera.copy(fill = 0.95, blur = 5)
        val fixed = beam(blob, shot, adaptive = false)
        val loop = beam(blob, shot, adaptive = true, maxFrames = 700)
        assertContentEquals(blob, loop.data)
        println("blurred close camera: fixed ${fixed.frames} frames, loop ${loop.frames} frames (cells ${loop.finalCell} px, seen ${loop.seen} camera px, ${loop.grows} grows)")
        assertTrue(loop.grows >= 1, "the catching side asked for larger cells")
        assertTrue(loop.finalCell >= 8, "and got them: ${loop.finalCell} px")
        assertTrue(loop.frames <= fixed.frames * 2.5, "the detour costs little: ${loop.frames} vs ${fixed.frames}")
    }

    /**
     * Face down at a hand's length (the pour): most front cameras are fixed-focus, sharp from about half a
     * metre. At 15 cm the screen fills about a third of the picture's width and the blur spans about a
     * starting cell (a 3 mm f/2.2 lens: about 4 camera pixels at 1280 wide, against cells of about 5).
     * Measured here: the starting cells still read (17 frames, as with a sharp camera), and with half as
     * much blur again (a lens focused further, a camera held closer) they still read, slower (29 frames),
     * with no need to grow. The pour's distance is inside the beam's range with room to spare.
     */
    @Test
    fun aFixedFocusFrontCameraAHandsLengthAwayStillGetsTheBeam() {
        val blob = item(30_000)
        val typical = beam(blob, camera.copy(fill = 0.33, blur = 2), adaptive = true, maxFrames = 400)
        assertContentEquals(blob, typical.data)
        val worse = camera.copy(fill = 0.33, blur = 3)
        val fixed = runCatching { beam(blob, worse, adaptive = false, maxFrames = 300) }.getOrNull()
        val loop = beam(blob, worse, adaptive = true, maxFrames = 900)
        assertContentEquals(blob, loop.data)
        println("front camera a hand's length away: typical blur ${typical.frames} frames; worse blur fixed ${fixed?.frames ?: "stalled"}, loop ${loop.frames} frames (cells $startCell -> ${loop.finalCell} px, ${loop.grows} grows)")
        assertTrue(typical.frames <= 30, "typical blur reads about as fast as a sharp camera: ${typical.frames} frames")
        assertTrue(fixed != null && loop.frames <= fixed.frames * 3, "worse blur still reads, and the loop costs little")
    }

    private companion object {
        const val LATENCY = 12
        const val MIN_CELL = 4
        const val MAX_CELL = 18
    }
}
