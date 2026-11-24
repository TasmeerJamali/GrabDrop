package app.grabdrop.core.beam

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The picture one phone's screen shows and another phone's camera reads: a grid of [columns] by [rows]
 * square cells, each one of four colours (2 bits).
 *
 * Laid out for a camera that sees it at an angle, from any side, in any light:
 * - a QR-style finder pattern (7 by 7 cells, dark ring, light ring, dark centre) in each corner, inside
 *   an 8 by 8 zone with a light separator, so the four corners are found and the perspective undone;
 * - between the top finders a band whose middle row (y = 3) alternates dark and light (the timing
 *   row), and down the left a timing column (x = 3): they tell the grid's size and which way is up;
 * - the rest of the top band and the whole bottom band are reference cells in the four colours, so
 *   each frame calibrates the camera's colours itself, near the top and near the bottom;
 * - every other cell carries data, read row by row.
 */
class LightGrid(val columns: Int, val rows: Int) {
    enum class Role { FINDER_DARK, FINDER_LIGHT, TIMING_DARK, TIMING_LIGHT, REFERENCE, DATA }

    init {
        require(columns in MIN_SIDE..MAX_SIDE && rows in MIN_SIDE..MAX_SIDE) { "grid sides from $MIN_SIDE to $MAX_SIDE cells" }
    }

    /**
     * The cells that carry data, as y * columns + x, in reading order: row by row within vertical
     * strips about as wide as a codeword is tall, strip after strip. So each codeword fills a squarish
     * patch, and a camera that catches the screen mid-change (rows of one frame above a line, of the
     * next below) loses only the patches the line crosses, whichever way the line runs.
     */
    val dataCells: IntArray = run {
        val strips = maxOf(1, Math.round(columns / STRIP_CELLS.toDouble()).toInt())
        buildList {
            for (s in 0 until strips) {
                val x0 = columns * s / strips
                val x1 = columns * (s + 1) / strips
                for (y in 0 until rows) for (x in x0 until x1) if (role(x, y) == Role.DATA) add(y * columns + x)
            }
        }.toIntArray()
    }

    /** Whole bytes the data cells hold. */
    val capacityBytes: Int get() = dataCells.size * BITS_PER_CELL / 8

    /** Whole Reed-Solomon codewords per frame. */
    val codewords: Int get() = capacityBytes / LightRecord.CODEWORD_BYTES

    fun role(x: Int, y: Int): Role {
        val left = x < 8
        val right = x >= columns - 8
        val top = y < 8
        val bottom = y >= rows - 8
        if ((left || right) && (top || bottom)) {
            val fx = if (left) x else x - (columns - 7)
            val fy = if (top) y else y - (rows - 7)
            if (fx !in 0..6 || fy !in 0..6) return Role.FINDER_LIGHT  // the separator
            val ring = max(abs(fx - 3), abs(fy - 3))
            return if (ring == 3 || ring <= 1) Role.FINDER_DARK else Role.FINDER_LIGHT
        }
        if (top) return if (y == 3) (if (x % 2 == 0) Role.TIMING_DARK else Role.TIMING_LIGHT) else Role.REFERENCE
        if (bottom) return Role.REFERENCE
        if (left && x == 3) return if (y % 2 == 0) Role.TIMING_DARK else Role.TIMING_LIGHT
        return Role.DATA
    }

    /**
     * The reference colour a REFERENCE cell shows: the four colours in pairs (black, black, white,
     * white, magenta, magenta, green, green...). In pairs, because single cells alternating dark
     * (black, magenta) and light (white, green) would read like the timing row, and the bottom band
     * would pass for the top: the frame would be read upside down.
     */
    fun referenceColour(x: Int, y: Int): Int = (x / 2 + y) % COLOURS

    companion object {
        const val MIN_SIDE = 24
        /** A codeword is 1020 cells: strips about 32 wide make it a squarish patch. */
        const val STRIP_CELLS = 32
        const val MAX_SIDE = 255
        const val BITS_PER_CELL = 2
        const val COLOURS = 4

        /** Black, white, magenta, green: far apart in brightness and in hue, on screens and in cameras. */
        val PALETTE = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF00FF.toInt(), 0xFF00FF00.toInt())
        const val DARK = 0xFF000000.toInt()
        const val LIGHT = 0xFFFFFFFF.toInt()

        /** A grid for a screen of [width] by [height] pixels with cells about [cellPx] pixels across, leaving a light margin. */
        fun forScreen(width: Int, height: Int, cellPx: Int, marginCells: Int = 2): LightGrid {
            val c = (width / cellPx - 2 * marginCells).coerceIn(MIN_SIDE, MAX_SIDE)
            val r = (height / cellPx - 2 * marginCells).coerceIn(MIN_SIDE, MAX_SIDE)
            return LightGrid(c, r)
        }
    }
}

/**
 * One record: what one Reed-Solomon codeword carries. Each is whole on its own (any one record tells
 * a receiver how to start), so a frame caught half drawn still yields the records it holds intact.
 *
 * 223 data bytes: version (1), stream id (4, also the fountain's seed), total length (4), block (1),
 * symbol number (4), payload ([PAYLOAD] bytes), CRC-32 of all before it (4); then 32 parity bytes.
 * The version is [VERSION], or [VERSION_SEALED] for a sealed beam ([BeamSeal]): its payloads are
 * ciphertext, and its block [BeamSeal.KEY_BLOCK] carries key records instead of data.
 */
data class LightRecord(val stream: Int, val length: Long, val block: Int, val esi: Long, val payload: ByteArray, val sealed: Boolean = false) {
    init {
        require(payload.size == PAYLOAD) { "payload is $PAYLOAD bytes" }
        require(length in 0..0xFFFF_FFFFL && block in 0..255 && esi in 0..0xFFFF_FFFFL)
    }

    fun toCodeword(): ByteArray {
        val d = ByteArray(DATA_BYTES)
        d[0] = (if (sealed) VERSION_SEALED else VERSION).toByte()
        putInt(d, 1, stream)
        putInt(d, 5, length.toInt())
        d[9] = block.toByte()
        putInt(d, 10, esi.toInt())
        System.arraycopy(payload, 0, d, 14, PAYLOAD)
        val crc = java.util.zip.CRC32().apply { update(d, 0, DATA_BYTES - 4) }.value
        putInt(d, DATA_BYTES - 4, crc.toInt())
        return CODE.encode(d)
    }

    override fun equals(other: Any?) = other is LightRecord && other.stream == stream && other.length == length &&
        other.block == block && other.esi == esi && other.payload.contentEquals(payload) && other.sealed == sealed

    override fun hashCode() = (stream * 31 + block) * 31 + esi.hashCode()

    companion object {
        const val VERSION = 0xB1
        const val VERSION_SEALED = 0xB2
        const val CODEWORD_BYTES = 255
        const val PARITY = 32
        const val DATA_BYTES = CODEWORD_BYTES - PARITY
        const val PAYLOAD = DATA_BYTES - 18
        private val CODE = ReedSolomon(PARITY)

        /** The record in [codeword], corrected; null if it is damaged beyond repair or not a record. */
        fun fromCodeword(codeword: ByteArray): LightRecord? {
            if (codeword.size != CODEWORD_BYTES) return null
            val d = CODE.decode(codeword) ?: return null
            val version = d[0].toInt() and 0xff
            if (version != VERSION && version != VERSION_SEALED) return null
            val crc = java.util.zip.CRC32().apply { update(d, 0, DATA_BYTES - 4) }.value.toInt()
            if (getInt(d, DATA_BYTES - 4) != crc) return null
            return LightRecord(
                stream = getInt(d, 1),
                length = getInt(d, 5).toLong() and 0xFFFF_FFFFL,
                block = d[9].toInt() and 0xff,
                esi = getInt(d, 10).toLong() and 0xFFFF_FFFFL,
                payload = d.copyOfRange(14, 14 + PAYLOAD),
                sealed = version == VERSION_SEALED,
            )
        }

        private fun putInt(b: ByteArray, at: Int, v: Int) {
            b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte()
        }

        private fun getInt(b: ByteArray, at: Int): Int =
            ((b[at].toInt() and 0xff) shl 24) or ((b[at + 1].toInt() and 0xff) shl 16) or ((b[at + 2].toInt() and 0xff) shl 8) or (b[at + 3].toInt() and 0xff)
    }
}

/** Turns codewords into cell colours (palette indexes, or the fixed dark and light of the patterns). */
object LightEncoder {
    /** The colour (ARGB) of every cell, row by row, for a frame carrying [codewords] (each 255 bytes). */
    fun cells(grid: LightGrid, codewords: List<ByteArray>): IntArray {
        require(codewords.size <= grid.codewords) { "${codewords.size} codewords; this grid holds ${grid.codewords}" }
        val out = IntArray(grid.columns * grid.rows)
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            out[y * grid.columns + x] = when (grid.role(x, y)) {
                LightGrid.Role.FINDER_DARK, LightGrid.Role.TIMING_DARK -> LightGrid.DARK
                LightGrid.Role.FINDER_LIGHT, LightGrid.Role.TIMING_LIGHT -> LightGrid.LIGHT
                LightGrid.Role.REFERENCE -> LightGrid.PALETTE[grid.referenceColour(x, y)]
                LightGrid.Role.DATA -> 0  // filled below
            }
        }
        val bytes = ByteArray(grid.capacityBytes)
        var at = 0
        for (cw in codewords) {
            System.arraycopy(cw, 0, bytes, at, cw.size)
            at += cw.size
        }
        // Unused room gets a fixed scramble rather than a flat colour (a flat field upsets auto-exposure).
        for (i in at until bytes.size) bytes[i] = ((i * 167 + 13) and 0xff).toByte()
        for ((n, cell) in grid.dataCells.withIndex()) {
            val byte = if (n / 4 < bytes.size) bytes[n / 4].toInt() and 0xff else 0
            val sym = (byte ushr (6 - 2 * (n % 4))) and 3
            out[cell] = LightGrid.PALETTE[sym]
        }
        return out
    }
}

/** A picture to read: ARGB by pixel (a camera frame in the app, an array in tests). */
interface LightImage {
    val width: Int
    val height: Int
    fun argb(x: Int, y: Int): Int

    /** Row [y] into [out] ([width] entries). Override where a whole row reads faster than pixel by pixel. */
    fun row(y: Int, out: IntArray) {
        for (x in 0 until width) out[x] = argb(x, y)
    }
}

/** An ARGB array as a [LightImage]. */
class ArrayImage(override val width: Int, override val height: Int, val pixels: IntArray) : LightImage {
    override fun argb(x: Int, y: Int) = pixels[y * width + x]
    override fun row(y: Int, out: IntArray) = System.arraycopy(pixels, y * width, out, 0, width)
}

/**
 * Reads light frames out of camera pictures: finds the four finder patterns, works out the grid's size
 * and orientation from the timing patterns, maps every cell into the picture through the perspective
 * (a homography), calibrates the four colours from the reference cells, reads the data cells and
 * hands each codeword to Reed-Solomon. Stateless; one instance per thread.
 */
class LightDecoder {
    class Result(
        val records: List<LightRecord>,
        val grid: LightGrid?,
        val codewords: Int,
        val finders: Int,
        /** Camera pixels one cell spans at the grid's centre (the smaller way); 0 with no grid. */
        val cellPx: Double = 0.0,
        /**
         * Share of the picture showing the beam's own colours, strong magenta and strong green both
         * (twice the rarer one's share): a beam in view, even one too blurred to find its corners.
         */
        val presence: Double = 0.0,
    )

    /** Kept from frame to frame (see [Luma]). */
    private val luma = Luma()

    fun decode(img: LightImage): Result {
        val luma = luma.load(img)
        val seen = presence(img)
        val found = Finders.find(luma)
        if (found.size < 4) return Result(emptyList(), null, 0, found.size, 0.0, seen)
        // Data cells now and then pass for a finder: corner sets are tried, largest first, until one
        // fits a grid whose timing row and column read right.
        for ((n, corners) in Finders.quads(found, MAX_QUADS).withIndex()) {
            val fit = fitGrid(luma, corners) ?: continue
            val records = readRecords(img, fit)
            if (records.isEmpty() && n < MIRRORED_QUADS) {
                // Some front cameras hand over mirrored pictures. A mirrored frame fits as the frame turned
                // on its diagonal (its timing column passes for the timing row), so it fits, and then no
                // codeword reads: the corners the other way round give the frame itself.
                val mirrored = fitGrid(luma, corners.reversed())
                if (mirrored != null) {
                    val again = readRecords(img, mirrored)
                    if (again.isNotEmpty()) return Result(again, mirrored.grid, mirrored.grid.codewords, found.size, cellSize(mirrored), seen)
                }
            }
            return Result(records, fit.grid, fit.grid.codewords, found.size, cellSize(fit), seen)
        }
        return Result(emptyList(), null, 0, found.size, 0.0, seen)
    }

    private var presenceRow = IntArray(0)

    /** See [Result.presence]: a sparse sample, about 90 rows of about 90 points. */
    private fun presence(img: LightImage): Double {
        if (presenceRow.size < img.width) presenceRow = IntArray(img.width)
        return presenceOf(img, presenceRow)
    }

    /** The grid, its corners in the picture in grid order (TL, TR, BR, BL), and the mapping. */
    private class Fit(val grid: LightGrid, val h: Homography, val threshold: Luma)

    private fun cellSize(fit: Fit): Double {
        val cx = fit.grid.columns / 2.0
        val cy = fit.grid.rows / 2.0
        val o = fit.h.map(cx, cy) ?: return 0.0
        val across = fit.h.map(cx + 1, cy) ?: return 0.0
        val down = fit.h.map(cx, cy + 1) ?: return 0.0
        return min(hypot(across[0] - o[0], across[1] - o[1]), hypot(down[0] - o[0], down[1] - o[1]))
    }

    /**
     * Tries each of the four ways round. For each, the width comes from the timing row alone and the
     * height from the timing column alone: a homography through the four finder centres maps the line
     * through the top two exactly whatever height is assumed (a wrong height only stretches the grid
     * about that line), and the left column whatever width. So 11 widths and 11 heights are tried
     * rather than 121 pairs.
     */
    private fun fitGrid(luma: Luma, clockwise: List<Finders.Finder>): Fit? {
        val module = clockwise.map { it.module }.average()
        var best: Fit? = null
        var bestScore = 0.0
        for (rot in 0 until 4) {
            val tl = clockwise[rot]
            val tr = clockwise[(rot + 1) % 4]
            val br = clockwise[(rot + 2) % 4]
            val bl = clockwise[(rot + 3) % 4]
            val w0 = ((dist(tl, tr) + dist(bl, br)) / 2 / module).roundToInt() + 7
            val h0 = ((dist(tl, bl) + dist(tr, br)) / 2 / module).roundToInt() + 7
            if (h0 !in LightGrid.MIN_SIDE..LightGrid.MAX_SIDE) continue
            fun mapping(w: Int, hh: Int) = Homography.fromQuad(
                doubleArrayOf(3.5, 3.5, w - 3.5, 3.5, w - 3.5, hh - 3.5, 3.5, hh - 3.5),
                doubleArrayOf(tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y),
            )
            var bestW = -1
            var rowScore = 0.0
            for (w in (w0 - 5)..(w0 + 5)) {
                if (w !in LightGrid.MIN_SIDE..LightGrid.MAX_SIDE) continue
                val h = mapping(w, h0) ?: continue
                val sc = rowScore(luma, h, w)
                if (sc > rowScore) { rowScore = sc; bestW = w }
            }
            if (bestW < 0 || rowScore < 0.8) continue
            var bestH = -1
            var colScore = 0.0
            for (hh in (h0 - 5)..(h0 + 5)) {
                if (hh !in LightGrid.MIN_SIDE..LightGrid.MAX_SIDE) continue
                val h = mapping(bestW, hh) ?: continue
                val sc = columnScore(luma, h, hh)
                if (sc > colScore) { colScore = sc; bestH = hh }
            }
            if (bestH < 0) continue
            val score = (rowScore + colScore) / 2
            if (score > bestScore) {
                val h = mapping(bestW, bestH) ?: continue
                bestScore = score
                best = Fit(LightGrid(bestW, bestH), h, luma)
            }
        }
        return best?.takeIf { bestScore >= MIN_TIMING }
    }

    /** The share of the timing row's cells that read as they should (dark, light, dark...). */
    private fun rowScore(luma: Luma, h: Homography, w: Int): Double {
        var good = 0
        var total = 0
        for (x in 8 until w - 8) {
            val p = h.map(x + 0.5, 3.5) ?: return 0.0
            val dark = luma.isDark(p[0], p[1]) ?: return 0.0
            if (dark == (x % 2 == 0)) good++
            total++
        }
        return if (total == 0) 0.0 else good.toDouble() / total
    }

    /** The same down the timing column. */
    private fun columnScore(luma: Luma, h: Homography, hh: Int): Double {
        var good = 0
        var total = 0
        for (y in 8 until hh - 8) {
            val p = h.map(3.5, y + 0.5) ?: return 0.0
            val dark = luma.isDark(p[0], p[1]) ?: return 0.0
            if (dark == (y % 2 == 0)) good++
            total++
        }
        return if (total == 0) 0.0 else good.toDouble() / total
    }

    private fun readRecords(img: LightImage, fit: Fit): List<LightRecord> {
        val grid = fit.grid
        val h = fit.h
        // Cell size in the picture, for how widely to sample each cell.
        val a = h.map(0.0, 0.0)!!
        val b = h.map(grid.columns.toDouble(), 0.0)!!
        val cellPx = hypot(b[0] - a[0], b[1] - a[1]) / grid.columns
        val radius = if (cellPx >= 6) 1 else 0
        // Colour references, from the top band and the bottom band separately.
        val top = Array(LightGrid.COLOURS) { ArrayList<Int>() }
        val bottom = Array(LightGrid.COLOURS) { ArrayList<Int>() }
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            if (grid.role(x, y) != LightGrid.Role.REFERENCE) continue
            val c = sample(img, h, x, y, radius) ?: continue
            (if (y < grid.rows / 2) top else bottom)[grid.referenceColour(x, y)].add(c)
        }
        val topRef = Array(LightGrid.COLOURS) { median(top[it]) ?: median(bottom[it]) ?: return emptyList() }
        val bottomRef = Array(LightGrid.COLOURS) { median(bottom[it]) ?: topRef[it] }
        // Data cells: nearest reference colour, the references blended by height.
        val bytes = ByteArray(grid.capacityBytes)
        val refs = Array(LightGrid.COLOURS) { IntArray(3) }
        var lastRow = -1
        for ((n, cell) in grid.dataCells.withIndex()) {
            if (n / 4 >= bytes.size) break
            val x = cell % grid.columns
            val y = cell / grid.columns
            if (y != lastRow) {
                val t = ((y - 4.0) / (grid.rows - 8.0)).coerceIn(0.0, 1.0)
                for (k in 0 until LightGrid.COLOURS) for (ch in 0 until 3) refs[k][ch] = (topRef[k][ch] * (1 - t) + bottomRef[k][ch] * t).roundToInt()
                lastRow = y
            }
            val c = sample(img, h, x, y, radius) ?: continue
            var bestK = 0
            var bestD = Int.MAX_VALUE
            val r = (c shr 16) and 0xff
            val g = (c shr 8) and 0xff
            val bl = c and 0xff
            for (k in 0 until LightGrid.COLOURS) {
                val dr = r - refs[k][0]
                val dg = g - refs[k][1]
                val db = bl - refs[k][2]
                val d = dr * dr + dg * dg + db * db
                if (d < bestD) { bestD = d; bestK = k }
            }
            val shift = 6 - 2 * (n % 4)
            bytes[n / 4] = (bytes[n / 4].toInt() or (bestK shl shift)).toByte()
        }
        val out = ArrayList<LightRecord>(grid.codewords)
        for (i in 0 until grid.codewords) {
            val cw = bytes.copyOfRange(i * LightRecord.CODEWORD_BYTES, (i + 1) * LightRecord.CODEWORD_BYTES)
            LightRecord.fromCodeword(cw)?.let { out.add(it) }
        }
        return out
    }

    /** The cell's colour as RGB: the per-channel mean around its centre. Null outside the picture. */
    private fun sample(img: LightImage, h: Homography, x: Int, y: Int, radius: Int): Int? {
        val p = h.map(x + 0.5, y + 0.5) ?: return null
        val cx = p[0].roundToInt()
        val cy = p[1].roundToInt()
        if (cx - radius < 0 || cy - radius < 0 || cx + radius >= img.width || cy + radius >= img.height) return null
        var r = 0
        var g = 0
        var b = 0
        var n = 0
        for (dy in -radius..radius) for (dx in -radius..radius) {
            val c = img.argb(cx + dx, cy + dy)
            r += (c shr 16) and 0xff; g += (c shr 8) and 0xff; b += c and 0xff; n++
        }
        return ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
    }

    private fun median(values: List<Int>): IntArray? {
        if (values.isEmpty()) return null
        fun ch(shift: Int) = values.map { (it shr shift) and 0xff }.sorted()[values.size / 2]
        return intArrayOf(ch(16), ch(8), ch(0))
    }

    private fun dist(a: Finders.Finder, b: Finders.Finder) = hypot(a.x - b.x, a.y - b.y)

    companion object {
        /** Corner sets tried per picture. */
        private const val MAX_QUADS = 24
        /** Corner sets also tried mirrored, best first (some front cameras hand over mirrored pictures). */
        private const val MIRRORED_QUADS = 4
        /** Timing cells that must read right, row and column together. */
        private const val MIN_TIMING = 0.85

        /**
         * Share of [img] showing the beam's colours, strong magenta and strong green both (twice the rarer
         * one's share), from a sparse sample of about 90 rows of about 90 points: cheap enough for every
         * frame of a camera watching for something else (the hand camera notices a beam held over it).
         */
        fun presenceOf(img: LightImage, rowBuffer: IntArray = IntArray(img.width)): Double {
            val step = max(4, min(img.width, img.height) / 90)
            val row = rowBuffer
            var magenta = 0
            var green = 0
            var n = 0
            var y = step / 2
            while (y < img.height) {
                img.row(y, row)
                var x = step / 2
                while (x < img.width) {
                    val c = row[x]
                    val r = (c shr 16) and 0xff
                    val g = (c shr 8) and 0xff
                    val b = c and 0xff
                    // Tolerates Night Light / warm white balance (lower blue) and dim screens while still
                    // rejecting neutral grays, skin/wood tones (b < g) and blue-dominant scenes (r < g).
                    if (r >= 85 && b >= 65 && g + 40 < min(r, b) && (r + b) > 2 * g + 95) magenta++
                    else if (g >= 85 && max(r, b) + 40 < g) green++
                    n++
                    x += step
                }
                y += step
            }
            return if (n == 0) 0.0 else 2.0 * min(magenta, green) / n
        }
    }
}

/**
 * Brightness of a picture with a local threshold (mean of the surrounding block), from an integral
 * image. Its buffers are kept and refilled frame after frame ([load]): a phone decoding thirty camera
 * frames a second must not allocate megabytes for each.
 */
internal class Luma {
    var width = 0
        private set
    var height = 0
        private set
    private var y = ByteArray(0)
    private var rowPixels = IntArray(0)
    /** Sums fit an Int: 255 x 1920 x 1080 is about 529 million. */
    private var integral = IntArray(0)
    private var window = 8

    constructor()

    constructor(img: LightImage) {
        load(img)
    }

    fun load(img: LightImage): Luma {
        width = img.width
        height = img.height
        if (y.size < width * height) y = ByteArray(width * height)
        if (integral.size < (width + 1) * (height + 1)) integral = IntArray((width + 1) * (height + 1))
        window = max(8, min(width, height) / 12)
        val stride = width + 1
        for (i in 0..width) integral[i] = 0
        if (rowPixels.size < width) rowPixels = IntArray(width)
        val px = rowPixels
        for (j in 0 until height) {
            var rowSum = 0
            val row = (j + 1) * stride
            integral[row] = 0
            img.row(j, px)
            for (i in 0 until width) {
                val c = px[i]
                val v = (((c shr 16) and 0xff) * 77 + ((c shr 8) and 0xff) * 150 + (c and 0xff) * 29) shr 8
                y[j * width + i] = v.toByte()
                rowSum += v
                integral[row + i + 1] = integral[row - stride + i + 1] + rowSum
            }
        }
        return this
    }

    /** The local mean brightness around (x, y). */
    fun threshold(x: Int, y: Int): Int {
        val x0 = max(0, x - window)
        val y0 = max(0, y - window)
        val x1 = min(width, x + window + 1)
        val y1 = min(height, y + window + 1)
        val stride = width + 1
        val s = integral[y1 * stride + x1].toLong() - integral[y0 * stride + x1] - integral[y1 * stride + x0] + integral[y0 * stride + x0]
        return (s / ((x1 - x0).toLong() * (y1 - y0))).toInt()
    }

    fun dark(x: Int, y: Int): Boolean = (this.y[y * width + x].toInt() and 0xff) < threshold(x, y)

    /** Whether the pixel nearest (x, y) is dark; null outside the picture. */
    fun isDark(x: Double, y: Double): Boolean? {
        val i = x.roundToInt()
        val j = y.roundToInt()
        if (i < 0 || j < 0 || i >= width || j >= height) return null
        return dark(i, j)
    }
}

/** QR-style finder pattern search: runs of dark and light in the ratio 1:1:3:1:1, across and down. */
internal object Finders {
    class Finder(val x: Double, val y: Double, val module: Double, var count: Int = 1)

    fun find(luma: Luma): List<Finder> {
        val out = ArrayList<Finder>()
        val step = max(1, min(luma.width, luma.height) / 400)
        val runs = IntArray(5)
        for (j in 0 until luma.height step step) {
            var state = 0
            runs.fill(0)
            var i = 0
            while (i < luma.width) {
                val d = luma.dark(i, j)
                // States 0, 2, 4 are dark runs; 1, 3 light runs.
                if ((state % 2 == 0) == d) {
                    runs[state]++
                } else if (state == 4) {
                    if (ratioOk(runs)) {
                        val total = runs.sum()
                        val cx = i - runs[4] - runs[3] - runs[2] / 2.0
                        check(luma, cx, j.toDouble(), total, out)
                    }
                    // Shift: the last three runs become the first three.
                    runs[0] = runs[2]; runs[1] = runs[3]; runs[2] = runs[4]; runs[3] = 1; runs[4] = 0
                    state = 3
                } else {
                    state++
                    runs[state]++
                }
                i++
            }
        }
        return out.filter { it.count >= 2 }
    }

    /** Runs in the ratio 1:1:3:1:1, each within half a module (as ZXing's QR reader allows). */
    private fun ratioOk(r: IntArray, slack: Double = 0.5): Boolean {
        val total = r.sum()
        if (total < 7) return false
        val m = total / 7.0
        val tol = m * slack
        return abs(r[0] - m) < tol && abs(r[1] - m) < tol && abs(r[2] - 3 * m) < 3 * tol && abs(r[3] - m) < tol && abs(r[4] - m) < tol
    }

    /** Confirms a candidate down its column and across again; adds it (or strengthens a near one). */
    private fun check(luma: Luma, cx: Double, cy: Double, total: Int, out: MutableList<Finder>) {
        val vy = crossCheck(luma, cx.roundToInt(), cy.roundToInt(), total, vertical = true) ?: return
        val hx = crossCheck(luma, cx.roundToInt(), vy.first.roundToInt(), total, vertical = false) ?: return
        // And along a diagonal: random data rarely makes the pattern three ways at once.
        if (!diagonalOk(luma, hx.first.roundToInt(), vy.first.roundToInt(), total)) return
        val module = (vy.second + hx.second) / 14.0
        val x = hx.first
        val y = vy.first
        for (f in out) {
            if (hypot(f.x - x, f.y - y) < f.module * 3 && abs(f.module - module) < f.module * 0.5) {
                val n = f.count
                out[out.indexOf(f)] = Finder((f.x * n + x) / (n + 1), (f.y * n + y) / (n + 1), (f.module * n + module) / (n + 1), n + 1)
                return
            }
        }
        out.add(Finder(x, y, module))
    }

    /** Whether the runs through (x, y) along the down-right diagonal are 1:1:3:1:1 too (a looser match). */
    private fun diagonalOk(luma: Luma, x: Int, y: Int, expected: Int): Boolean {
        fun dark(t: Int): Boolean? {
            val i = x + t
            val j = y + t
            if (i < 0 || j < 0 || i >= luma.width || j >= luma.height) return null
            return luma.dark(i, j)
        }
        if (dark(0) != true) return false
        val r = IntArray(5)
        var t = 0
        while (dark(t) == true) { r[2]++; t-- }
        while (dark(t) == false && r[1] <= expected) { r[1]++; t-- }
        while (dark(t) == true && r[0] <= expected) { r[0]++; t-- }
        t = 1
        while (dark(t) == true) { r[2]++; t++ }
        while (dark(t) == false && r[3] <= expected) { r[3]++; t++ }
        while (dark(t) == true && r[4] <= expected) { r[4]++; t++ }
        return ratioOk(r, slack = 0.75)
    }

    /** Runs through (x, y) along one axis; the pattern's centre and total length if it is 1:1:3:1:1. */
    private fun crossCheck(luma: Luma, x: Int, y: Int, expected: Int, vertical: Boolean): Pair<Double, Int>? {
        val limit = if (vertical) luma.height else luma.width
        fun dark(p: Int) = if (vertical) luma.dark(x, p) else luma.dark(p, y)
        val c = if (vertical) y else x
        if (c !in 0 until limit || !dark(c)) return null
        val r = IntArray(5)
        var p = c
        while (p >= 0 && dark(p)) { r[2]++; p-- }
        while (p >= 0 && !dark(p) && r[1] <= expected) { r[1]++; p-- }
        while (p >= 0 && dark(p) && r[0] <= expected) { r[0]++; p-- }
        p = c + 1
        while (p < limit && dark(p)) { r[2]++; p++ }
        while (p < limit && !dark(p) && r[3] <= expected) { r[3]++; p++ }
        while (p < limit && dark(p) && r[4] <= expected) { r[4]++; p++ }
        val total = r.sum()
        if (abs(total - expected) > expected / 2.0 || !ratioOk(r)) return null
        val centre = p - r[4] - r[3] - r[2] / 2.0
        return centre to total
    }

    /**
     * Sets of four finders of one consistent size, each clockwise from any one of them (in picture
     * coordinates, y down), the largest quadrilaterals first: the frame's corners are the outermost
     * finders, so the true set is usually first, and the next ones are there for when a data cell
     * passed for a finder further out.
     */
    fun quads(all: List<Finder>, limit: Int): List<List<Finder>> {
        if (all.size < 4) return emptyList()
        val top = all.sortedByDescending { it.count }.take(16)
        val median = top.map { it.module }.sorted()[top.size / 2]
        val cand = top.filter { abs(it.module - median) < median * 0.4 }
        if (cand.size < 4) return emptyList()
        val found = ArrayList<Pair<Double, List<Finder>>>()
        val n = cand.size
        for (a in 0 until n) for (b in a + 1 until n) for (c in b + 1 until n) for (d in c + 1 until n) {
            val quad = clockwise(listOf(cand[a], cand[b], cand[c], cand[d])) ?: continue
            found.add(area(quad) to quad)
        }
        return found.sortedByDescending { it.first }.take(limit).map { it.second }
    }

    private fun clockwise(p: List<Finder>): List<Finder>? {
        val cx = p.sumOf { it.x } / 4
        val cy = p.sumOf { it.y } / 4
        val sorted = p.sortedBy { kotlin.math.atan2(it.y - cy, it.x - cx) }
        // Convex: every turn the same way.
        for (i in 0 until 4) {
            val a = sorted[i]; val b = sorted[(i + 1) % 4]; val c = sorted[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (cross <= 0) return null
        }
        return sorted
    }

    private fun area(q: List<Finder>): Double {
        var s = 0.0
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]
            s += a.x * b.y - b.x * a.y
        }
        return abs(s) / 2
    }
}

/** A plane-to-plane perspective mapping (3 by 3, h33 = 1), from four point pairs. */
class Homography private constructor(private val m: DoubleArray) {
    /** Maps (x, y); null at the horizon. */
    fun map(x: Double, y: Double): DoubleArray? {
        val w = m[6] * x + m[7] * y + 1.0
        if (abs(w) < 1e-12) return null
        return doubleArrayOf((m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w)
    }

    companion object {
        /** From four source points to four destination points ([x0, y0, x1, y1, ...]); null if degenerate. */
        fun fromQuad(src: DoubleArray, dst: DoubleArray): Homography? {
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val x = src[2 * i]; val y = src[2 * i + 1]; val u = dst[2 * i]; val v = dst[2 * i + 1]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -x * u, -y * u, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -x * v, -y * v, v)
            }
            // Gaussian elimination with partial pivoting on the 8 by 8 system.
            for (col in 0 until 8) {
                var p = col
                for (r in col + 1 until 8) if (abs(a[r][col]) > abs(a[p][col])) p = r
                if (abs(a[p][col]) < 1e-12) return null
                val t = a[p]; a[p] = a[col]; a[col] = t
                for (r in 0 until 8) {
                    if (r == col) continue
                    val f = a[r][col] / a[col][col]
                    if (f == 0.0) continue
                    for (c in col until 9) a[r][c] -= f * a[col][c]
                }
            }
            return Homography(DoubleArray(8) { a[it][8] / a[it][it] })
        }
    }
}
