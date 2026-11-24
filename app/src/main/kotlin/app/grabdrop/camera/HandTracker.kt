package app.grabdrop.camera

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.graphics.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import kotlin.math.hypot
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import app.grabdrop.core.gesture.GestureConfig
import app.grabdrop.core.gesture.GestureEngine
import app.grabdrop.core.gesture.GestureEvent
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandObservation
import app.grabdrop.core.gesture.HandSighting
import app.grabdrop.core.gesture.HandWitness
import app.grabdrop.core.gesture.Point3
import app.grabdrop.core.gesture.Pose
import app.grabdrop.core.gesture.PoseClassifier
import app.grabdrop.core.gesture.PoseReading
import com.google.mediapipe.framework.image.BitmapExtractor
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TrackerStatus { OFF, STARTING, RUNNING, NO_CAMERA, UNSUPPORTED, ERROR }

/**
 * Whether hand gestures can run on this Android at all. MediaPipe's hand landmarker ships a native
 * library that calls `aligned_alloc`, which Android's C library only has from Android 9 (API 28):
 * on Android 8.0 and 8.1 the library cannot even load ("cannot locate symbol aligned_alloc"). There
 * the app never touches MediaPipe and offers its buttons instead (`GestureSupportTest`).
 */
val HAND_GESTURES_SUPPORTED: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

/** What the app says where hand gestures cannot run. */
const val GESTURES_NEED_ANDROID_9 = "Hand gestures need Android 9 or newer"

/** What the hand tracker currently sees, for hints and the live hand indicator. */
data class HandUi(
    val status: TrackerStatus = TrackerStatus.OFF,
    val handVisible: Boolean = false,
    val pose: Pose? = null,
    val openness: Float = 0f,
    val readyToGrab: Boolean = false,
    val readyToRelease: Boolean = false,
    val handSize: Float = 0f,
    /** Upright, normalised landmarks of the tracked hand; only filled when debugging. */
    val landmarks: List<Point3>? = null,
    val message: String? = null,
)

private fun createLandmarker(context: Context, mode: RunningMode, listener: ((HandLandmarkerResult, MPImage) -> Unit)?, onError: ((RuntimeException) -> Unit)?): HandLandmarker {
    val builder = HandLandmarker.HandLandmarkerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath(HandTracker.MODEL_ASSET).setDelegate(Delegate.CPU).build())
        .setRunningMode(mode)
        .setNumHands(2)
        .setMinHandDetectionConfidence(0.5f)
        .setMinHandPresenceConfidence(0.5f)
        .setMinTrackingConfidence(0.5f)
    if (listener != null) builder.setResultListener(listener)
    if (onError != null) builder.setErrorListener(onError)
    return HandLandmarker.createFromOptions(context, builder.build())
}

/** A gesture, with what the camera saw of the hand that made it (see [HandWitness]). */
data class HandGesture(val event: GestureEvent, val sighting: HandSighting)

/** A camera frame's pixels for [HandLook], read in place (a couple of hundred pixels a frame). */
private class BitmapPixels(private val bitmap: Bitmap) : app.grabdrop.core.gesture.Pixels {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height
    override fun argb(x: Int, y: Int): Int = bitmap.getPixel(x, y)
}

/** The look of [hand] in the frame [input], or null when it cannot be read. */
internal fun lookOf(input: MPImage, hand: HandObservation): HandLook? = try {
    val bitmap = BitmapExtractor.extract(input)
    if (bitmap.width != hand.imageWidth || bitmap.height != hand.imageHeight) null else HandLook.of(BitmapPixels(bitmap), hand)
} catch (e: RuntimeException) {
    null  // a frame that is not a bitmap, or already recycled: no look this frame
}

/**
 * The front camera's focal length over the longer side of its sensor, from the camera's own data:
 * what [app.grabdrop.core.gesture.HandPrint] needs to undo perspective. Null when the camera does
 * not say, or says something implausible.
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal fun focalFraction(info: CameraInfo): Double? = try {
    val c2 = Camera2CameraInfo.from(info)
    val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
    val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    if (focal == null || sensor == null) null
    else (focal / maxOf(sensor.width, sensor.height)).toDouble().takeIf { it in 0.3..2.0 }
} catch (e: Exception) {
    null
}

/** Converts MediaPipe's result into GrabDrop's hand observations, in MediaPipe's order. */
internal fun observations(result: HandLandmarkerResult, width: Int, height: Int): List<HandObservation> {
    return result.landmarks().indices.mapNotNull { i ->
        val lms = result.landmarks()[i].map { Point3(it.x(), it.y(), it.z()) }
        if (lms.size != 21) return@mapNotNull null
        val world = result.worldLandmarks().getOrNull(i)?.map { Point3(it.x(), it.y(), it.z()) }?.takeIf { it.size == 21 }
        HandObservation(lms, width, height, world)
    }
}

/**
 * Picks the active hand when up to two hands are visible. Closing an open palm into a fist shrinks its
 * bounding box by ~35%, so picking strictly the largest hand lets a second hand (e.g. holding the phone
 * or a bystander) hijack the gesture mid-transition. When a hand was tracked in the previous frame, stay
 * locked onto the nearest usable hand within [maxJump] normalised distance; otherwise pick the largest.
 */
internal fun selectTrackedHand(
    readings: List<Pair<HandObservation, PoseReading>>,
    lastCenter: Pair<Float, Float>?,
    minHandSize: Float,
    maxJump: Float = 0.35f,
): Pair<HandObservation, PoseReading>? {
    if (readings.isEmpty()) return null
    if (readings.size == 1) return readings[0]
    if (lastCenter != null) {
        val usable = readings.filter { it.second.handSize >= minHandSize }
        val nearest = usable.minByOrNull { hypot((it.second.centerX - lastCenter.first).toDouble(), (it.second.centerY - lastCenter.second).toDouble()) }
        if (nearest != null) {
            val d = hypot((nearest.second.centerX - lastCenter.first).toDouble(), (nearest.second.centerY - lastCenter.second).toDouble())
            if (d <= maxJump) return nearest
        }
    }
    return readings.maxByOrNull { it.second.handSize }
}

/**
 * Watches the front camera for the grab and release gestures.
 *
 * Frames are analysed at about 20 per second with MediaPipe's hand landmark model, entirely on the
 * phone. Each frame's landmarks go through [PoseClassifier] and the [GestureEngine] state machine.
 */
class HandTracker(private val context: Context) : Closeable {
    private val _ui = MutableStateFlow(if (HAND_GESTURES_SUPPORTED) HandUi() else HandUi(TrackerStatus.UNSUPPORTED, message = GESTURES_NEED_ANDROID_9))
    val ui: StateFlow<HandUi> = _ui.asStateFlow()

    private val _events = MutableSharedFlow<HandGesture>(extraBufferCapacity = 8)
    val events: SharedFlow<HandGesture> = _events.asSharedFlow()

    private val _beams = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Another phone's beam held over this one: its colours filled a few frames in a row. */
    val beams: SharedFlow<Unit> = _beams.asSharedFlow()
    private var beamFrames = 0
    private var lastBeamMs = 0L

    /** Watching only for a beam (no network, nothing staged): no hand model, a colour look a few times a second. */
    @Volatile var beamOnly: Boolean = false
    private var lastBeamLookMs = 0L
    private var beamRow = IntArray(0)

    @Volatile var debug: Boolean = false

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "grabdrop-hands") }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val classifier = PoseClassifier()
    @Volatile private var minHandSize: Float = GestureConfig().minHandSize
    @Volatile private var engine = GestureEngine()
    @Volatile private var witness = HandWitness(minHandSize = GestureConfig().minHandSize)
    @Volatile private var lastTrackedCenter: Pair<Float, Float>? = null
    @Volatile private var lastTrackedMs: Long = Long.MIN_VALUE

    /** See [focalFraction]; read when the camera starts. */
    @Volatile private var focal: Double? = null
    @Volatile private var landmarker: HandLandmarker? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var owner: LifecycleOwner? = null

    /** Counts starts and stops (on the main thread), so a start whose camera arrives after a stop does nothing. */
    private var starts = 0
    @Volatile private var lastFrameMs = 0L
    @Volatile private var frameSize = 0 to 0

    fun setMinHandSize(size: Float) {
        minHandSize = size
        engine = GestureEngine(GestureConfig(minHandSize = size))
        witness = HandWitness(minHandSize = size)
    }

    /** Starts watching, tied to [owner]'s lifecycle. Calling it again while running is a no-op. */
    fun start(owner: LifecycleOwner) {
        if (!HAND_GESTURES_SUPPORTED) return  // stays UNSUPPORTED; MediaPipe could not load here
        if (this.owner === owner && analysis != null) return
        _ui.value = _ui.value.copy(status = TrackerStatus.STARTING, message = null)
        val ticket = ++starts
        mainHandler.removeCallbacksAndMessages(null)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            // Stopped (or started again) before the camera was ready: a late bind would take the camera
            // from whoever has it now, such as the screen catching a beam.
            if (ticket != starts) return@addListener
            try {
                val p = future.get()
                provider = p
                if (!p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    _ui.value = HandUi(TrackerStatus.NO_CAMERA, message = "This phone has no front camera")
                    return@addListener
                }
                if (landmarker == null) landmarker = createLandmarker(context, RunningMode.LIVE_STREAM, ::onResult) { e -> onError(e) }
                val a = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build(),
                    )
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                a.setAnalyzer(executor, ::analyze)
                fun bind(attempt: Int) {
                    if (ticket != starts) return
                    try {
                        analysis?.let { p.unbind(it) }
                        val camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, a)
                        focal = focalFraction(camera.cameraInfo)
                        analysis = a
                        this.owner = owner
                        lastTrackedCenter = null
                        lastTrackedMs = Long.MIN_VALUE
                        engine.reset()
                        witness.reset()
                        _ui.value = HandUi(TrackerStatus.RUNNING)
                    } catch (e: Exception) {
                        try {
                            p.unbind(a)
                        } catch (ignored: Exception) {
                            // Never bound.
                        }
                        if (attempt < BIND_TRIES) {
                            mainHandler.postDelayed({ bind(attempt + 1) }, BIND_RETRY_MS)
                        } else {
                            _ui.value = HandUi(TrackerStatus.ERROR, message = e.message ?: e.javaClass.simpleName)
                        }
                    }
                }
                bind(1)
            } catch (e: Throwable) {
                // Covers a busy or broken camera and a model that cannot load on this CPU.
                _ui.value = HandUi(TrackerStatus.ERROR, message = e.message ?: e.javaClass.simpleName)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        starts++
        mainHandler.removeCallbacksAndMessages(null)
        analysis?.let { a ->
            a.clearAnalyzer()
            try {
                provider?.unbind(a)
            } catch (e: Exception) {
                // Camera already released.
            }
        }
        analysis = null
        owner = null
        lastTrackedCenter = null
        lastTrackedMs = Long.MIN_VALUE
        engine.reset()
        witness.reset()
        if (_ui.value.status != TrackerStatus.NO_CAMERA && _ui.value.status != TrackerStatus.UNSUPPORTED) _ui.value = HandUi(TrackerStatus.OFF)
    }

    override fun close() {
        stop()
        executor.execute {
            landmarker?.close()
            landmarker = null
        }
        executor.shutdown()
    }

    private fun onError(e: RuntimeException) {
        _ui.value = _ui.value.copy(status = TrackerStatus.ERROR, message = e.message)
    }

    /** True while [playFrames] stands in for the camera; camera frames are dropped meanwhile. */
    @Volatile private var playing = false
    private val dispatcher = executor.asCoroutineDispatcher()

    /**
     * Debug builds only (end-to-end tests): plays still pictures in place of the camera, each for
     * its duration at the camera's frame rate, through exactly the live path a camera frame takes:
     * the model in live-stream mode, the pose classifier, the gesture engine and [events].
     * Returns false when hand tracking is not running.
     */
    suspend fun playFrames(frames: List<Pair<Bitmap, Long>>): Boolean {
        val lm = landmarker ?: return false
        playing = true
        try {
            for ((bitmap, durationMs) in frames) {
                val end = SystemClock.uptimeMillis() + durationMs
                while (SystemClock.uptimeMillis() < end) {
                    withContext(dispatcher) {
                        val now = SystemClock.uptimeMillis()
                        frameSize = bitmap.width to bitmap.height
                        try {
                            lm.detectAsync(BitmapImageBuilder(bitmap).build(), now)
                        } catch (e: RuntimeException) {
                            // Same as a camera frame racing the landmarker: skip it.
                        }
                    }
                    delay(FRAME_INTERVAL_MS)
                }
            }
        } finally {
            playing = false
        }
        return true
    }

    private fun analyze(proxy: ImageProxy) {
        if (playing) {
            proxy.close()
            return
        }
        if (beamOnly) {
            val now = SystemClock.uptimeMillis()
            if (now - lastBeamLookMs >= BEAM_LOOK_MS) {
                lastBeamLookMs = now
                noticeBeam(proxy, now)
            }
            proxy.close()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastFrameMs < FRAME_INTERVAL_MS) {
            proxy.close()
            return
        }
        lastFrameMs = now
        noticeBeam(proxy, now)
        val upright: Bitmap = try {
            val rotation = proxy.imageInfo.rotationDegrees
            val raw = proxy.toBitmap()
            if (rotation == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, false)
        } catch (e: Exception) {
            proxy.close()
            return
        }
        proxy.close()
        frameSize = upright.width to upright.height
        try {
            landmarker?.detectAsync(BitmapImageBuilder(upright).build(), now)
        } catch (e: RuntimeException) {
            // A frame raced the landmarker being closed; skip it.
        }
    }

    /**
     * A beam shows its colours (strong magenta and green together) long before its corners are sharp:
     * a cheap look at every frame, and after a quarter of a second of it, a word to the app, which then
     * catches it.
     */
    private fun noticeBeam(proxy: ImageProxy, now: Long) {
        try {
            if (beamRow.size < proxy.width) beamRow = IntArray(proxy.width)
            val presence = app.grabdrop.core.beam.LightDecoder.presenceOf(app.grabdrop.beam.RgbaImage.of(proxy), beamRow)
            beamFrames = if (presence >= app.grabdrop.core.beam.BeamWatch.PRESENCE) beamFrames + 1 else 0
            if (beamFrames >= BEAM_FRAMES && now - lastBeamMs > 3_000) {
                lastBeamMs = now
                beamFrames = 0
                _beams.tryEmit(Unit)
            }
        } catch (e: RuntimeException) {
            // An odd frame; the next one decides.
        }
    }

    private fun onResult(result: HandLandmarkerResult, input: MPImage) {
        val (w, h) = if (input.width > 0) input.width to input.height else frameSize
        val readings: List<Pair<HandObservation, PoseReading>> = observations(result, w, h).map { it to classifier.classify(it) }
        val t = result.timestampMs()
        if (lastTrackedMs != Long.MIN_VALUE && t - lastTrackedMs > HAND_TRACK_LOSS_MS) lastTrackedCenter = null
        val best = selectTrackedHand(readings, lastTrackedCenter, minHandSize)
        if (best != null && best.second.handSize >= minHandSize) {
            lastTrackedCenter = best.second.centerX to best.second.centerY
            lastTrackedMs = t
        }
        val e = engine
        // Pictures played in place of the camera (debug builds) have no known lens: assume a typical one.
        val focalPx = if (playing) null else focal?.let { it * maxOf(w, h) }
        val seen = witness
        val look = if (best != null && seen.wants(t, best.second)) lookOf(input, best.first) else null
        seen.frame(t, best?.first, best?.second, focalPx, look)
        val event = e.update(t, best?.second)
        val sighting = when (event) {
            GestureEvent.Grab -> seen.grab(t)
            GestureEvent.Release -> seen.release(t)
            null -> null
        }
        val s = e.state
        _ui.value = HandUi(
            status = TrackerStatus.RUNNING,
            handVisible = s.handVisible,
            pose = s.pose,
            openness = s.openness,
            readyToGrab = s.readyToGrab,
            readyToRelease = s.readyToRelease,
            handSize = best?.second?.handSize ?: 0f,
            landmarks = if (debug) best?.first?.landmarks else null,
        )
        if (event != null) _events.tryEmit(HandGesture(event, sighting ?: HandSighting(null, null)))
        if (app.grabdrop.BuildConfig.DEBUG && best != null) {
            // Debug builds only: one line per frame with a hand, numbers only (no image), for tuning
            // on a real camera with `adb logcat -s GrabDropHands`.
            val r = best.second
            val handed = result.handednesses().getOrNull(readings.indexOf(best))?.firstOrNull()
            android.util.Log.d(
                HANDS_LOG,
                "t=${result.timestampMs()} hands=${readings.size} ${r.pose} ext=${r.extendedFingers} curl=${r.curledFingers} " +
                    "open=${"%.2f".format(r.openness)} size=${"%.3f".format(r.handSize)} at=${"%.2f".format(r.centerX)},${"%.2f".format(r.centerY)} " +
                    "${handed?.categoryName()} ${"%.2f".format(handed?.score() ?: 0f)} grab=${s.readyToGrab}" +
                    (event?.let { " EVENT=$it print=${sighting?.print?.encode()} look=${sighting?.look?.encode()} reach=${sighting?.reach?.let { r -> "%.3f".format(r) }} focal=${focalPx?.let { f -> "%.0f".format(f) }}" } ?: ""),
            )
        }
    }

    companion object {
        const val MODEL_ASSET = "hand_landmarker.task"
        private const val HANDS_LOG = "GrabDropHands"
        private const val FRAME_INTERVAL_MS = 50L

        /** Frames in a row showing a beam before the app hears of it (about a quarter of a second at full rate). */
        private const val BEAM_FRAMES = 5

        /** How often a camera only watching for a beam looks (BEAM_FRAMES of these: under a second). */
        private const val BEAM_LOOK_MS = 150L
        private const val HAND_TRACK_LOSS_MS = 400L
        private const val BIND_TRIES = 4
        private const val BIND_RETRY_MS = 400L

        /** A picture fitted into an upright 480x640 camera frame (the analysis size), grey around it. */
        fun asCameraFrame(src: Bitmap, width: Int = 480, height: Int = 640): Bitmap {
            val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val scale = minOf(width / src.width.toFloat(), height / src.height.toFloat())
            val w = src.width * scale
            val h = src.height * scale
            android.graphics.Canvas(out).apply {
                drawColor(android.graphics.Color.rgb(200, 200, 200))
                drawBitmap(src, null, android.graphics.RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
            return out
        }
    }
}

/** Runs the hand model on single photos (used by tests and by anything needing a one-off read). */
class StillHandDetector(context: Context) : Closeable {
    private val landmarker = createLandmarker(context, RunningMode.IMAGE, null, null)
    private val classifier = PoseClassifier()

    fun detect(bitmap: Bitmap): List<Pair<HandObservation, PoseReading>> {
        val result = landmarker.detect(BitmapImageBuilder(bitmap).build())
        return observations(result, bitmap.width, bitmap.height).map { it to classifier.classify(it) }
    }

    override fun close() = landmarker.close()
}
