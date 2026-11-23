package app.grabdrop.core.beam

import app.grabdrop.core.testutil.CameraSim
import java.util.Arrays
import java.util.Random
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * How many new frames a second the beaming screen should show, measured rather than guessed: a camera
 * at 30 frames a second with a rolling shutter (rows read out top to bottom over [READOUT_S], each row
 * exposed for a while before it is read) watches a 60 Hz screen changing frames 15, 20 or 30 times a
 * second. A row exposed across a change is a blend of two frames (its cells read as neither); a frame
 * read out across a change has the old frame above and the new one below. The fountain takes any
 * records from anywhere, so what counts is the new records caught each second.
 */
class FrameRateStudyTest {
    private val screenW = 720
    private val screenH = 1360
    private val cellPx = 9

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

    /** Per-channel blend of two pictures, row by row: weight of [b] in row y is w[y]. */
    private fun blend(a: ArrayImage, b: ArrayImage, w: DoubleArray): ArrayImage {
        val out = IntArray(a.width * a.height)
        for (y in 0 until a.height) {
            val k = w[y]
            for (x in 0 until a.width) {
                val i = y * a.width + x
                out[i] = when {
                    k <= 0.0 -> a.pixels[i]
                    k >= 1.0 -> b.pixels[i]
                    else -> {
                        val p = a.pixels[i]
                        val q = b.pixels[i]
                        fun ch(s: Int) = (((p shr s) and 0xff) * (1 - k) + ((q shr s) and 0xff) * k).toInt()
                        (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
                    }
                }
            }
        }
        return ArrayImage(a.width, a.height, out)
    }

    private class Outcome(val recordsPerSecond: Double, val framesWithRecords: Int, val frames: Int)

    private fun watch(codeFps: Int, exposureS: Double, seconds: Double, seed: Long): Outcome {
        val grid = LightGrid.forScreen(screenW, screenH, cellPx)
        val blob = ByteArray(400_000).also { Random(seed).nextBytes(it) }
        val sender = BeamSender(blob, 77)
        val decoder = LightDecoder()
        val seen = HashSet<Long>()
        val shot = CameraSim.Shot(width = 1280, height = 720, fill = 0.9, noise = 3.0, rollDeg = 2.0)
        val photos = HashMap<Int, ArrayImage>()
        val records = HashMap<Int, Set<Long>>()
        fun photo(k: Int): ArrayImage = photos.getOrPut(k) {
            val recs = sender.nextRecordsAt(k, grid.codewords)
            records[k] = recs.map { it.esi }.toSet()
            CameraSim.photograph(canvas(grid, LightEncoder.cells(grid, recs.map { it.toCodeword() })), shot)
        }
        val phase = Random(seed).nextDouble() / CAMERA_FPS
        val frames = (seconds * CAMERA_FPS).toInt()
        var withRecords = 0
        for (n in 0 until frames) {
            val start = phase + n / CAMERA_FPS
            // Each row's exposure window ends when it is read out.
            val firstRead = start
            val k0 = ((firstRead - exposureS) * codeFps).toInt().coerceAtLeast(0)
            val k1 = k0 + 1
            val switch = k1.toDouble() / codeFps
            val w = DoubleArray(shot.height) { y ->
                val read = start + READOUT_S * y / shot.height
                val from = read - exposureS
                when {
                    read <= switch -> 0.0
                    from >= switch -> 1.0
                    else -> (read - switch) / exposureS
                }
            }
            // A third frame inside one readout cannot happen at these rates (readout + exposure < 1/30 s).
            val picture = blend(photo(k0), photo(k1), w)
            val result = decoder.decode(picture)
            if (result.records.isNotEmpty()) withRecords++
            for (r in result.records) seen.add(r.esi)
            photos.keys.filter { it < k0 }.forEach { photos.remove(it) }
        }
        return Outcome(seen.size / seconds, withRecords, frames)
    }

    @Test
    fun theCodeRateThatCarriesMost() {
        val sb = StringBuilder()
        val best = HashMap<Double, Pair<Int, Double>>()
        for (exposure in listOf(0.004, 0.012)) {
            for (fps in listOf(15, 20, 30)) {
                val o = watch(fps, exposure, seconds = 2.0, seed = (fps * 1000 + (exposure * 1e4).toInt()).toLong())
                sb.append("exposure %2.0f ms, %2d frames a second: %5.1f new records a second (%d of %d camera frames read)\n"
                    .format(exposure * 1000, fps, o.recordsPerSecond, o.framesWithRecords, o.frames))
                val b = best[exposure]
                if (b == null || o.recordsPerSecond > b.second) best[exposure] = fps to o.recordsPerSecond
            }
        }
        println(sb)
        println("best: $best")
        // The phone app shows 20 new frames a second (BeamView.CODE_FPS): it must stay the best here.
        assertTrue(best.values.all { it.first == 20 }, "20 frames a second carries most: $best")
    }

    private companion object {
        const val CAMERA_FPS = 30.0
        const val READOUT_S = 0.020
    }
}

/** Test helper: the records frame [k] would carry, the same however often it is asked (stream order). */
private val cache = HashMap<Pair<BeamSender, Int>, List<LightRecord>>()

private fun BeamSender.nextRecordsAt(k: Int, n: Int): List<LightRecord> = cache.getOrPut(this to k) { nextRecords(n) }
