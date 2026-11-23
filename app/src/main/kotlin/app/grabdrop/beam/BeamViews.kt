package app.grabdrop.beam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.View
import androidx.camera.core.ImageProxy
import app.grabdrop.BuildConfig
import app.grabdrop.core.beam.BeamReceiver
import app.grabdrop.core.beam.BeamSender
import app.grabdrop.core.beam.LightDecoder
import app.grabdrop.core.beam.LightEncoder
import app.grabdrop.core.beam.LightGrid
import app.grabdrop.core.beam.LightImage
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The sending phone's screen while it beams: one light frame after another (see LightGrid), each held
 * for a few refreshes so a camera running at 30 frames a second catches it whole at least once, at
 * full brightness. Frames are made ahead on a background thread; the screen only swaps a small bitmap
 * (one pixel per cell) and draws it scaled up without smoothing.
 */
@SuppressLint("ViewConstructor")
class BeamView(context: Context, blob: ByteArray, cellPx: Int, val stream: Int = SecureRandom().nextInt(), sealed: Boolean = false) :
    View(context), Choreographer.FrameCallback {
    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false; isDither = false }
    private val white = Paint().apply { color = Color.WHITE }
    private var grid: LightGrid? = null
    private var bitmap: Bitmap? = null

    /** Frames made ahead, each with the grid it was made for (a resize drops the old ones). */
    private class Frame(val grid: LightGrid, val cells: IntArray)
    private val ready = ArrayBlockingQueue<Frame>(3)

    /** One stream for the view's whole life, whatever the grid: a resize carries on with the next symbols. */
    private val sender = BeamSender(blob, stream, sealed)
    private val bytes = blob.size

    /** A sealed beam's key record ([app.grabdrop.core.beam.BeamSeal.keyRecord]): beamed from the next frame on. */
    fun setKey(payload: ByteArray) {
        sender.setKey(payload)
        if (BuildConfig.DEBUG) Log.d(TAG, "sealed for the key heard: key records from the next frame")
    }

    /** Cell size now, in screen pixels (the other phone's answers change it, see [resize]). */
    var cellPx = cellPx
        private set
    @Volatile private var producing = false
    private var producer: Thread? = null
    private val framePacer = FramePacer(CODE_FPS)
    private var perCode = 3
    private val dst = RectF()

    /** Frames shown so far, and the grid's size, for the screen's status line. */
    val shown = MutableStateFlow(0)

    /** Stops on the frame showing (the beam was caught). */
    @Volatile var paused = false
    var codewordsPerFrame = 0
        private set
    var symbols = 0
        private set
    var codeRate = CODE_FPS
        private set

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        keepScreenOn = true
        val refresh = display?.refreshRate ?: 60f
        perCode = max(1, (refresh / CODE_FPS).roundToInt())
        codeRate = CODE_FPS
        framePacer.reset()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(this)
        stopProducer()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) setUp(w, h)
    }

    /** Draws cells of [px] screen pixels from the next frame on (the frame tells the camera its new grid). */
    fun resize(px: Int) {
        if (px == cellPx || px <= 0) return
        cellPx = px
        if (width > 0 && height > 0) setUp(width, height)
    }

    /** The largest cells this view can draw that still carry [minCodewords] whole codewords a frame. */
    fun largestCellPx(minCodewords: Int = 2): Int {
        if (width <= 0 || height <= 0) return cellPx
        var px = 4
        while (px < 200 && LightGrid.forScreen(width, height, px + 1).codewords >= minCodewords) px++
        return px
    }

    private fun setUp(w: Int, h: Int) {
        stopProducer()
        // A frame must carry at least one whole codeword: on a small view, smaller cells.
        var g = LightGrid.forScreen(w, h, cellPx)
        while (g.codewords < 1 && cellPx > 4) {
            cellPx--
            g = LightGrid.forScreen(w, h, cellPx)
        }
        grid = g
        bitmap = Bitmap.createBitmap(g.columns, g.rows, Bitmap.Config.ARGB_8888)
        codewordsPerFrame = g.codewords
        symbols = sender.symbols
        framePacer.reset()
        producing = true
        producer = Thread({
            try {
                while (producing) {
                    val cells = LightEncoder.cells(g, sender.nextRecords(g.codewords).map { it.toCodeword() })
                    val frame = Frame(g, cells)
                    while (producing && !ready.offer(frame, 50, TimeUnit.MILLISECONDS)) Unit
                }
            } catch (e: InterruptedException) {
                // Stopping.
            }
        }, "grabdrop-beam").also { it.start() }
        if (BuildConfig.DEBUG) Log.d(TAG, "beaming $bytes bytes${if (sender.sealed) " sealed" else ""}: cells $cellPx px, grid ${g.columns}x${g.rows}, ${g.codewords} codewords a frame, ${sender.symbols} symbols, $perCode refreshes a frame")
    }

    private fun stopProducer() {
        producing = false
        producer?.let {
            it.interrupt()
            // The sender is not shared between threads: the old producer finishes before a new one starts.
            try {
                it.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        producer = null
        ready.clear()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!paused && framePacer.shouldSwap(frameTimeNanos)) {
            val g = grid
            val b = bitmap
            val frame = ready.poll()
            if (g != null && b != null && frame != null && frame.grid === g) {
                b.setPixels(frame.cells, 0, g.columns, 0, 0, g.columns, g.rows)
                shown.value = shown.value + 1
                invalidate()
            }
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        // This view's own rectangle only: inside Compose the canvas can reach past the view, and
        // drawColor would whiten the screen's header (what is beaming, Done) above it.
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), white)
        val g = grid ?: return
        val b = bitmap ?: return
        // Whole pixels per cell, centred: every cell the same size on the glass.
        val cell = min(width / (g.columns + 4), height / (g.rows + 4)).coerceAtLeast(1).toFloat()
        val left = (width - g.columns * cell) / 2
        val top = (height - g.rows * cell) / 2
        dst.set(left, top, left + g.columns * cell, top + g.rows * cell)
        canvas.drawBitmap(b, null, dst, paint)
    }

    companion object {
        /**
         * New frames a second. Measured in the camera simulator with a rolling shutter (FrameRateStudyTest):
         * against a 30-frame camera, 20 carry about a third more than 15 (frames caught mid-change still
         * give up the codewords on either side of the change), and 30 less (too many rows blend two).
         */
        const val CODE_FPS = 20f
        private const val TAG = "GrabDropBeam"
    }
}

/**
 * Timestamp-based frame pacer for [BeamView]: advances frames at [targetFps] using actual Choreographer
 * vsync timestamps rather than a fixed refresh count, so LTPO adaptive displays (switching between
 * 60, 90 and 120 Hz mid-beam) keep a steady 20 fps without halving speed or overshooting rolling-shutter sync.
 */
internal class FramePacer(targetFps: Float = BeamView.CODE_FPS, private val toleranceNanos: Long = 4_000_000L) {
    private val intervalNanos: Long = (1_000_000_000.0 / targetFps).toLong()
    private var lastSwapNanos: Long = Long.MIN_VALUE

    fun reset() {
        lastSwapNanos = Long.MIN_VALUE
    }

    fun shouldSwap(frameTimeNanos: Long): Boolean {
        if (lastSwapNanos == Long.MIN_VALUE || frameTimeNanos - lastSwapNanos >= intervalNanos - toleranceNanos) {
            lastSwapNanos = frameTimeNanos
            return true
        }
        return false
    }
}

/** A CameraX RGBA frame as a [LightImage], read in place (whole rows at a time where it can). */
class RgbaImage(private val buffer: ByteBuffer, override val width: Int, override val height: Int, private val rowStride: Int, private val pixelStride: Int) : LightImage {
    private val view = buffer.duplicate()
    private var rowBytes = ByteArray(0)

    override fun argb(x: Int, y: Int): Int {
        val i = y * rowStride + x * pixelStride
        return (0xFF shl 24) or ((buffer.get(i).toInt() and 0xff) shl 16) or ((buffer.get(i + 1).toInt() and 0xff) shl 8) or (buffer.get(i + 2).toInt() and 0xff)
    }

    override fun row(y: Int, out: IntArray) {
        val n = (width - 1) * pixelStride + 3
        if (rowBytes.size < n) rowBytes = ByteArray(n)
        val b = rowBytes
        view.position(y * rowStride)
        view.get(b, 0, n)
        var i = 0
        for (x in 0 until width) {
            out[x] = (0xFF shl 24) or ((b[i].toInt() and 0xff) shl 16) or ((b[i + 1].toInt() and 0xff) shl 8) or (b[i + 2].toInt() and 0xff)
            i += pixelStride
        }
    }

    companion object {
        fun of(proxy: ImageProxy): RgbaImage {
            val plane = proxy.planes[0]
            return RgbaImage(plane.buffer, proxy.width, proxy.height, plane.rowStride, plane.pixelStride)
        }
    }
}

/**
 * The receiving phone's side: every camera frame through the light decoder, every record into the
 * fountain, until the beam is whole. Runs on the camera's analysis thread.
 */
class BeamCatcher(
    private val dumpDir: java.io.File? = null,
    /** This phone's one-time key pair, chimed to the beaming phone when a beam is sealed (and shown by light face to face). */
    val keys: app.grabdrop.core.beam.BeamKeys = app.grabdrop.core.beam.BeamKeys(),
    /** Answers to play, in order (a key is nine chimes in a row), in a band; the future completes once played. */
    private val onAnswer: (List<app.grabdrop.core.beam.Chime.Message>, app.grabdrop.core.beam.Chime.Band) -> java.util.concurrent.Future<*>? = { _, _ -> null },
) {
    /** Answers above hearing first; audibly once the frames show a quiet one went unheard. */
    val quiet = app.grabdrop.core.beam.QuietFirst()
    private var quietPlaying: java.util.concurrent.Future<*>? = null
    private var presenceRow = IntArray(0)
    private var dumps = 0
    private var lastDumpAt = 0L
    private val watch = app.grabdrop.core.beam.BeamWatch()

    data class Ui(
        val framesSeen: Int = 0,
        val framesRead: Int = 0,
        val records: Int = 0,
        val progress: Double = 0.0,
        val bytes: Long = 0,
        val bytesPerSecond: Long = 0,
        val done: ByteArray? = null,
        /** The beam being read (its stream id), once a record of it arrived. */
        val stream: Int? = null,
        /** It is a sealed beam: it opens only with the key the beaming phone wraps for this one. */
        val sealed: Boolean = false,
        /** Sealed and all here, but the key has not come yet (the beaming phone has not heard this one). */
        val locked: Boolean = false,
        /** Sealed, and no key that came for this phone opens it. */
        val failed: Boolean = false,
        /** The beam's colours are in view (kept up after it is caught, to tell whether the other phone stopped). */
        val inView: Boolean = false,
    )

    private val decoder = LightDecoder()
    private val receiver = BeamReceiver(keys)
    private var firstAt = 0L
    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()

    /** Synchronized: when the screen is rebuilt (a turned phone), an old analyzer may still be finishing. */
    @Synchronized
    fun analyze(proxy: ImageProxy) {
        try {
            if (_ui.value.done != null) {
                // Caught: only whether the beam is still showing (the other phone stops when it hears "caught it").
                val img = RgbaImage.of(proxy)
                if (presenceRow.size < img.width) presenceRow = IntArray(img.width)
                val inView = LightDecoder.presenceOf(img, presenceRow) >= app.grabdrop.core.beam.BeamWatch.PRESENCE
                if (inView != _ui.value.inView) _ui.value = _ui.value.copy(inView = inView)
                return
            }
            val started = SystemClock.elapsedRealtime()
            val image = RgbaImage.of(proxy)
            val result = decoder.decode(image)
            if (dumpDir != null && dumps < 6 && result.records.isEmpty() && started - lastDumpAt > 8_000) {
                lastDumpAt = started
                dump(image, result.finders)
            }
            var added = 0
            for (r in result.records) if (receiver.add(r)) added++
            if (added > 0 && firstAt == 0L) firstAt = started
            if (!receiver.isComplete) {
                // A quiet answer finished playing: from now, the frames tell whether it was heard.
                quietPlaying?.let { if (it.isDone) { quiet.played(started); quietPlaying = null } }
                quiet.onFrame(result.cellPx, started)?.let { m ->
                    if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "answer ${m.kind} ${m.extra} again, audibly (the quiet one went unheard)")
                    onAnswer(listOf(m), app.grabdrop.core.beam.Chime.Band.AUDIBLE)
                }
                watch.onFrame(result, added, receiver.stream, started)?.let { m ->
                    val band = quiet.band
                    if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "answer ${m.kind} ${m.extra} (cells ${"%.1f".format(result.cellPx)} camera px), ${band.name.lowercase()}")
                    val playing = onAnswer(listOf(m), band)
                    quiet.sent(m, result.cellPx)
                    if (band == app.grabdrop.core.beam.Chime.Band.QUIET) quietPlaying = playing
                }
                // A sealed beam waits for this phone's key: chime it (and again while it has not come).
                val key = watch.keyChimes(receiver.needsKey, keys, started)
                if (key.isNotEmpty()) {
                    val band = quiet.keyBand(watch.keyRoundsSent)
                    if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "answer KEY in ${key.size} chimes (tag ${keys.tag}), ${band.name.lowercase()}")
                    onAnswer(key, band)
                }
            }
            if (added > 0 && receiver.sealed && !receiver.needsKey && watch.keyRoundsSent > 0) quiet.keyCame()
            val u = _ui.value
            val elapsed = (SystemClock.elapsedRealtime() - firstAt).coerceAtLeast(1)
            val bytes = (receiver.progress * receiver.length).toLong()
            _ui.value = u.copy(
                framesSeen = u.framesSeen + 1,
                framesRead = u.framesRead + if (result.records.isNotEmpty()) 1 else 0,
                records = u.records + added,
                progress = receiver.progress,
                bytes = receiver.length,
                bytesPerSecond = if (firstAt > 0) bytes * 1000 / elapsed else 0,
                done = receiver.result(),
                stream = receiver.stream,
                sealed = receiver.sealed,
                locked = receiver.locked,
                failed = receiver.failed,
            )
            if (BuildConfig.DEBUG && (u.framesSeen % 15 == 0 || receiver.isComplete)) {
                Log.d("GrabDropBeam", "frame ${proxy.width}x${proxy.height}: ${result.records.size}/${result.codewords} records (${result.finders} finders, grid ${result.grid?.columns}x${result.grid?.rows}) in ${SystemClock.elapsedRealtime() - started} ms; ${"%.1f".format(receiver.progress * 100)}% of ${receiver.length} bytes" + (if (receiver.sealed) " sealed" else "") + (if (receiver.locked) " LOCKED" else "") + if (receiver.isComplete) " COMPLETE" else "")
            }
        } catch (e: RuntimeException) {
            if (BuildConfig.DEBUG) Log.w("GrabDropBeam", "frame not read: $e")
        } finally {
            proxy.close()
        }
    }

    /** Saves a frame nothing was read from as a PNG (debug builds only), with how many finders it showed. */
    private fun dump(image: RgbaImage, finders: Int) {
        val dir = dumpDir ?: return
        try {
            dir.mkdirs()
            val px = IntArray(image.width)
            val bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            for (y in 0 until image.height) {
                image.row(y, px)
                bmp.setPixels(px, 0, image.width, 0, y, image.width, 1)
            }
            java.io.File(dir, "frame-${dumps++}-finders-$finders.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        } catch (e: Exception) {
            Log.w("GrabDropBeam", "frame not saved: $e")
        }
    }
}
