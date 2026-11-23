package app.grabdrop.core.testutil

import app.grabdrop.core.beam.ArrayImage
import app.grabdrop.core.beam.Homography
import app.grabdrop.core.beam.LightGrid
import java.util.Random
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

/**
 * A phone screen and a camera photographing it, for testing light frames without phones: the screen
 * draws each cell as a [cellPx]-pixel square with a white margin on a black bezel; the camera sees it
 * through a perspective, out of focus a little, tinted, with its own exposure curve and sensor noise.
 */
object CameraSim {
    /** The screen showing a frame: cells as squares, [margin] cells of white around the grid, a black bezel beyond. */
    fun screen(grid: LightGrid, cells: IntArray, cellPx: Int, margin: Int = 2, bezel: Int = 20): ArrayImage {
        val w = (grid.columns + 2 * margin) * cellPx + 2 * bezel
        val h = (grid.rows + 2 * margin) * cellPx + 2 * bezel
        val px = IntArray(w * h) { 0xFF000000.toInt() }
        for (y in bezel until h - bezel) for (x in bezel until w - bezel) {
            val cx = (x - bezel) / cellPx - margin
            val cy = (y - bezel) / cellPx - margin
            px[y * w + x] = if (cx in 0 until grid.columns && cy in 0 until grid.rows) cells[cy * grid.columns + cx] else 0xFFFFFFFF.toInt()
        }
        return ArrayImage(w, h, px)
    }

    /** How the camera sees it. */
    data class Shot(
        val width: Int = 1280,
        val height: Int = 720,
        /** Share of the picture's smaller side the screen's longer side spans. */
        val fill: Double = 0.85,
        /** Turn in the picture, degrees. */
        val rollDeg: Double = 0.0,
        /** Perspective: how much nearer one end of the screen is (0 = square on). */
        val tilt: Double = 0.0,
        /** Out of focus: box blur radius in screen pixels. */
        val blur: Int = 0,
        /** Per-channel gain (white balance and exposure). */
        val gains: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0),
        val gamma: Double = 1.0,
        /** Sensor noise, standard deviation in 0..255 units. */
        val noise: Double = 0.0,
        val seed: Long = 1,
    )

    /** Photographs [screen] as [shot] describes. */
    fun photograph(screen: ArrayImage, shot: Shot): ArrayImage {
        val src = if (shot.blur > 0) boxBlur(screen, shot.blur) else screen
        val random = Random(shot.seed)
        // Where the screen's corners land: centred, scaled to fill, turned, one end nearer.
        val portraitScreen = src.height > src.width
        val portraitShot = shot.height > shot.width
        val turn = shot.rollDeg + if (portraitScreen != portraitShot) 90.0 else 0.0
        // After turning the screen's long side along the picture's long side, it fills [fill] of the picture.
        val scale = shot.fill * minOf(
            maxOf(shot.width, shot.height).toDouble() / maxOf(src.width, src.height),
            minOf(shot.width, shot.height).toDouble() / minOf(src.width, src.height),
        )
        val hw = src.width * scale / 2
        val hh = src.height * scale / 2
        val corners = arrayOf(
            doubleArrayOf(-hw * (1 - shot.tilt), -hh), doubleArrayOf(hw * (1 - shot.tilt), -hh),
            doubleArrayOf(hw * (1 + shot.tilt), hh), doubleArrayOf(-hw * (1 + shot.tilt), hh),
        )
        val t = Math.toRadians(turn)
        val dst = DoubleArray(8)
        for ((i, c) in corners.withIndex()) {
            dst[2 * i] = shot.width / 2.0 + c[0] * cos(t) - c[1] * sin(t)
            dst[2 * i + 1] = shot.height / 2.0 + c[0] * sin(t) + c[1] * cos(t)
        }
        val screenQuad = doubleArrayOf(0.0, 0.0, src.width.toDouble(), 0.0, src.width.toDouble(), src.height.toDouble(), 0.0, src.height.toDouble())
        val toScreen = Homography.fromQuad(dst, screenQuad)!!
        val out = IntArray(shot.width * shot.height)
        for (y in 0 until shot.height) for (x in 0 until shot.width) {
            val p = toScreen.map(x + 0.5, y + 0.5)
            val c = if (p == null || p[0] < 0 || p[1] < 0 || p[0] >= src.width - 1 || p[1] >= src.height - 1) {
                // The room behind: a dim, uneven texture.
                val v = 40 + ((x * 7 + y * 13) % 30)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            } else {
                bilinear(src, p[0], p[1])
            }
            out[y * shot.width + x] = develop(c, shot, random)
        }
        return ArrayImage(shot.width, shot.height, out)
    }

    /** A rolling shutter catching the screen mid-change: rows above [splitRow] from [a], the rest from [b]. */
    fun mixed(a: ArrayImage, b: ArrayImage, splitRow: Int): ArrayImage {
        val out = a.pixels.copyOf()
        System.arraycopy(b.pixels, splitRow * b.width, out, splitRow * a.width, (a.height - splitRow) * a.width)
        return ArrayImage(a.width, a.height, out)
    }

    private fun develop(c: Int, shot: Shot, random: Random): Int {
        fun ch(v: Int, i: Int): Int {
            var f = (v / 255.0).pow(shot.gamma) * shot.gains[i] * 255.0
            if (shot.noise > 0) f += random.nextGaussian() * shot.noise
            return f.toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch((c shr 16) and 0xff, 0) shl 16) or (ch((c shr 8) and 0xff, 1) shl 8) or ch(c and 0xff, 2)
    }

    private fun bilinear(img: ArrayImage, x: Double, y: Double): Int {
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val c00 = img.pixels[y0 * img.width + x0]
        val c10 = img.pixels[y0 * img.width + x0 + 1]
        val c01 = img.pixels[(y0 + 1) * img.width + x0]
        val c11 = img.pixels[(y0 + 1) * img.width + x0 + 1]
        fun ch(s: Int): Int {
            val a = (c00 shr s) and 0xff
            val b = (c10 shr s) and 0xff
            val c = (c01 shr s) and 0xff
            val d = (c11 shr s) and 0xff
            return (a * (1 - fx) * (1 - fy) + b * fx * (1 - fy) + c * (1 - fx) * fy + d * fx * fy).toInt()
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun boxBlur(img: ArrayImage, r: Int): ArrayImage {
        fun pass(src: IntArray, w: Int, h: Int, horizontal: Boolean): IntArray {
            val out = IntArray(src.size)
            for (j in 0 until (if (horizontal) h else w)) {
                for (i in 0 until (if (horizontal) w else h)) {
                    var rs = 0; var gs = 0; var bs = 0; var n = 0
                    for (k in -r..r) {
                        val ii = (i + k).coerceIn(0, (if (horizontal) w else h) - 1)
                        val c = if (horizontal) src[j * w + ii] else src[ii * w + j]
                        rs += (c shr 16) and 0xff; gs += (c shr 8) and 0xff; bs += c and 0xff; n++
                    }
                    val v = (0xFF shl 24) or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
                    if (horizontal) out[j * w + i] = v else out[i * w + j] = v
                }
            }
            return out
        }
        val a = pass(img.pixels, img.width, img.height, true)
        return ArrayImage(img.width, img.height, pass(a, img.width, img.height, false))
    }
}
