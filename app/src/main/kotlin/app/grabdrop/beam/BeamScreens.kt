package app.grabdrop.beam

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.grabdrop.BuildConfig
import app.grabdrop.core.beam.BeamKeyLight
import app.grabdrop.core.beam.BeamKeyListener
import app.grabdrop.core.beam.BeamKeys
import app.grabdrop.core.beam.LightDecoder
import app.grabdrop.core.beam.BeamSeal
import kotlinx.coroutines.flow.merge
import app.grabdrop.core.beam.BeamPacer
import app.grabdrop.core.beam.BeamWatch
import app.grabdrop.core.beam.Chime
import app.grabdrop.ui.theme.Palette
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Human sizes: 1.2 MB, 340 KB. */
internal fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes bytes"
}

/**
 * The sending phone: its screen becomes the beam. No Wi-Fi, no Bluetooth, no NFC: light from this
 * screen into the other phone's camera carries the item, one way, any frames it catches counting. The
 * other phone answers by sound, so this one hears (if the microphone is allowed) when it is caught.
 */
/**
 * What a sealed beam must remember while its screen is rebuilt (a turned phone recreates the activity):
 * the keys heard, the key record beamed, and whether two phones answered. Kept by the view model with
 * the beam, so a key heard before the turn is never joined by a second one wrapped after it.
 */
class BeamOutSession {
    val keyEar = BeamKeyListener()
    var keyRecord by mutableStateOf<ByteArray?>(null)
    var twoAnswered by mutableStateOf(false)

    /** The key the content key was wrapped for, and whether it was read by light (face to face). */
    var wrappedFor by mutableStateOf<ByteArray?>(null)
    var keyByLight by mutableStateOf(false)
}

@Composable
fun BeamOutScreen(
    name: String,
    size: Long,
    blob: ByteArray,
    stream: Int,
    onClose: () -> Unit,
    onDelivered: () -> Unit,
    originalSize: Long = size,
    onOriginal: (() -> Unit)? = null,
    /** Sealed for whichever phone answers with its key (null: any camera can read it). */
    sealed: BeamSeal.Sealed? = null,
    /** Beams it again without the seal, when no key can be heard. */
    onNotPrivate: (() -> Unit)? = null,
    session: BeamOutSession = remember { BeamOutSession() },
    /**
     * Turned face down over the other phone (the pour): that phone's screen is under this one's front
     * camera, so its key is read by light, and for a moment no key heard by sound is taken.
     */
    poured: Boolean = false,
    /** Lets go of any other use of the camera before this screen reads the other phone's key with it. */
    releaseCamera: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val haptics = LocalHapticFeedback.current
    // Full brightness while beaming: the camera reads colours, and a dim screen reads worse.
    DisposableEffect(activity) {
        val window = activity?.window
        val before = window?.attributes?.screenBrightness
        window?.attributes = window?.attributes?.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL }
        // Dark status and navigation icons on this white screen (the app's own screens are dark).
        val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, it.decorView) }
        val lightStatus = bars?.isAppearanceLightStatusBars
        val lightNavigation = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = true
        bars?.isAppearanceLightNavigationBars = true
        onDispose {
            if (window != null && before != null) window.attributes = window.attributes.apply { screenBrightness = before }
            if (bars != null && lightStatus != null && lightNavigation != null) {
                bars.isAppearanceLightStatusBars = lightStatus
                bars.isAppearanceLightNavigationBars = lightNavigation
            }
        }
    }
    val cellPx = with(LocalDensity.current) { 5.dp.toPx() }.roundToInt().coerceAtLeast(8)
    var view by remember { mutableStateOf<BeamView?>(null) }

    // The way back: the catching phone's chime, heard on this microphone.
    val ear = remember { ChimeEar(context) }
    var micAllowed by remember { mutableStateOf(ear.allowed()) }
    // Asked before the beam starts when face up, so Android's question never covers the frames.
    // When poured face down over the other phone, start beaming immediately so the screen is never
    // stuck behind a hidden permission dialog: BeamKeyLight reads the other phone's key by camera.
    var micAnswered by remember { mutableStateOf(micAllowed || poured) }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        micAllowed = it
        micAnswered = true
    }
    LaunchedEffect(Unit) { if (!micAllowed && !poured) askMic.launch(Manifest.permission.RECORD_AUDIO) }
    DisposableEffect(micAllowed) {
        if (micAllowed) ear.start()
        onDispose { ear.stop() }
    }
    var seen by remember { mutableStateOf(false) }
    var caught by remember { mutableStateOf(false) }
    // A sealed beam: the key the other phone chimes, wrapped for it and beamed. One phone only: a second
    // key heard stops the beam (it could be an impostor's), and nothing is wrapped for it.
    val keyEar = session.keyEar
    var keyRecord by session::keyRecord
    var twoAnswered by session::twoAnswered
    var waitedLong by remember { mutableStateOf(false) }
    // What the microphone hears (in a debug build, also what an end-to-end test says was heard).
    val heardFlow = remember(ear) { if (BuildConfig.DEBUG) merge(ear.heard, DebugBeam.heard) else ear.heard }
    // When the beam started showing; poured, for LIGHT_FIRST_MS after it only a key read by light is taken.
    var beamingSince by remember { mutableLongStateOf(0L) }
    fun waitingForLight() = poured && (beamingSince == 0L || SystemClock.elapsedRealtime() - beamingSince < LIGHT_FIRST_MS)
    fun wrapFor(key: ByteArray, byLight: Boolean) {
        val s = sealed ?: return
        BeamSeal.keyRecord(s, stream, key)?.let { rec ->
            keyRecord = rec
            session.wrappedFor = key
            session.keyByLight = byLight
            view?.setKey(rec)
        }
    }
    // Keys heard by sound: one phone only; two (or an impostor beside the real one) stop the beam.
    fun soundKeys() {
        if (sealed == null || session.keyByLight || twoAnswered || caught || waitingForLight()) return
        val heard = keyEar.heard
        if (heard.size > 1) {
            twoAnswered = true
            view?.paused = true
        } else if (heard.size == 1 && keyRecord == null) {
            wrapFor(heard[0], byLight = false)
        }
    }
    // A key read by light: taken first; if a different key heard by sound was wrapped already, that one
    // was not the phone under this one (an impostor's), so the beam stops.
    fun lightKey(key: ByteArray) {
        if (sealed == null || caught || twoAnswered) return
        val wrapped = session.wrappedFor
        if (wrapped == null) {
            wrapFor(key, byLight = true)
            if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "key read by light: sealed for it")
        } else if (!session.keyByLight && !wrapped.contentEquals(key)) {
            twoAnswered = true
            view?.paused = true
        }
    }
    // The light-first moment over with no key read by light: the keys heard meanwhile count.
    LaunchedEffect(beamingSince) {
        if (poured && beamingSince > 0) {
            delay(LIGHT_FIRST_MS)
            soundKeys()
        }
    }
    // Poured: read the other phone's key with this phone's front camera, until one is in.
    val lookForKey = sealed != null && poured && keyRecord == null && !twoAnswered && !caught
    val lifecycle = LocalLifecycleOwner.current
    DisposableEffect(lookForKey) {
        if (!lookForKey) return@DisposableEffect onDispose { }
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "grabdrop-key-light") }
        val main = Handler(Looper.getMainLooper())
        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        var bound: Pair<ProcessCameraProvider, ImageAnalysis>? = null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (gone.get()) return@addListener
            try {
                val provider = future.get()
                if (!provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) return@addListener
                val decoder = LightDecoder()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build(),
                    )
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    try {
                        val key = decoder.decode(RgbaImage.of(proxy)).records.firstNotNullOfOrNull { BeamKeyLight.offered(it) }
                        if (key != null) main.post { if (!gone.get()) lightKey(key) }
                    } catch (e: RuntimeException) {
                        // A frame that would not read.
                    } finally {
                        proxy.close()
                    }
                }
                fun bind(attempt: Int) {
                    if (gone.get()) return
                    try {
                        releaseCamera()
                        provider.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                        bound = provider to analysis
                        if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "looking for the other phone's key by light")
                    } catch (e: Exception) {
                        try {
                            provider.unbind(analysis)
                        } catch (ignored: Exception) {
                            // Never bound.
                        }
                        if (BuildConfig.DEBUG) Log.w("GrabDropBeam", "key camera refused, try $attempt of $BIND_TRIES: ${e.message?.take(120)}")
                        if (attempt < BIND_TRIES) main.postDelayed({ bind(attempt + 1) }, BIND_RETRY_MS)
                    }
                }
                bind(1)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w("GrabDropBeam", "no camera for the key by light: ${e.message?.take(120)}")
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            gone.set(true)
            main.removeCallbacksAndMessages(null)
            bound?.let { (p, a) ->
                try {
                    p.unbind(a)
                } catch (e: Exception) {
                    // Camera already released.
                }
            }
            executor.shutdown()
        }
    }
    // The closed loop: cells from 3 dp (packed tight for a camera held close) to 9 dp (an unsteady or far one).
    val density = LocalDensity.current.density
    val pacer = remember { BeamPacer(cellPx, (3 * density).roundToInt().coerceAtLeast(5), (9 * density).roundToInt()) }
    LaunchedEffect(heardFlow, stream) {
        heardFlow.collect { m ->
            if (m.kind == Chime.Kind.KEY) {
                // A key read by light (face to face) outranks anything heard: no speaker reaches that path.
                if (sealed != null && !twoAnswered && !caught && !session.keyByLight) {
                    keyEar.on(m)
                    soundKeys()
                }
                return@collect
            }
            val anyBeam = m.kind == Chime.Kind.GROW && m.stream == BeamWatch.ANY_STREAM
            if (m.stream != stream && !anyBeam) return@collect  // another beam's answer
            when (m.kind) {
                Chime.Kind.SEEN, Chime.Kind.GROW -> {
                    if (m.kind == Chime.Kind.SEEN) seen = true
                    // Never larger than this screen can carry whole codewords with.
                    view?.let { v -> pacer.limit(v.largestCellPx())?.let { v.resize(it) } }
                    pacer.on(m)?.let { view?.resize(it) }
                }
                Chime.Kind.CAUGHT -> if (!caught) {
                    caught = true
                    view?.paused = true
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                }
                Chime.Kind.KEY -> Unit
            }
        }
    }
    // A sealed beam whose key has not been heard a while after it started: offer to beam it unsealed.
    val beaming = view != null
    LaunchedEffect(beaming, keyRecord == null) {
        if (sealed != null && beaming && keyRecord == null) {
            delay(NO_KEY_MS)
            waitedLong = true
        }
    }
    val offerOpen = sealed != null && keyRecord == null && !caught && !twoAnswered && onNotPrivate != null && (waitedLong || (!poured && micAnswered && !micAllowed))
    LaunchedEffect(caught) {
        if (caught) {
            delay(2_200)
            onDelivered()
        }
    }

    Column(Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (caught) "Caught on the other phone" else "Beaming $name · ${sizeText(size)}",
                    style = MaterialTheme.typography.titleSmall, color = Color.Black, maxLines = 1,
                )
                val v = view
                val estimate = if (v != null && v.codewordsPerFrame > 0) (v.symbols * 1.3 / (v.codewordsPerFrame * v.codeRate)).roundToInt() else 0
                val privacy = when {
                    sealed == null -> null
                    keyRecord != null && session.keyByLight -> "Private: sealed for the phone under this one, its key read by light."
                    keyRecord != null -> "Private: sealed for the phone that answered."
                    else -> "Private: only the phone that answers can open it."
                }
                val status = when {
                    caught -> "$name arrived whole, by light. No network was used."
                    twoAnswered -> "Two phones answered, so it stopped: a private beam opens for one phone only. Tap Done and beam again."
                    offerOpen && !micAllowed && poured -> "No key was read by light, and the microphone is off. Hold the phones closer face to face, or send it without privacy."
                    offerOpen && !micAllowed -> "A private beam needs the microphone to hear the other phone's key. Send it without privacy, or tap Done."
                    offerOpen -> "The other phone is not heard, so it cannot open this private beam. Hold the phones closer, or send it without privacy."
                    seen -> listOfNotNull("The other phone sees the beam. Hold still.", privacy, if (estimate > 0) "About $estimate s." else null).joinToString(" ")
                    // Most important first: what does not fit the three lines is the end.
                    else -> listOfNotNull(
                        if (originalSize > size) "Made smaller to beam (from ${sizeText(originalSize)})." else null,
                        "Hold this screen to the other phone's camera, a hand's length away.",
                        privacy,
                        if (estimate > 0) "About $estimate s." else null,
                        if (!micAllowed) "Allow the microphone to hear when it is caught." else null,
                        "No network is used.",
                    ).joinToString(" ")
                }
                // Always three lines high: a header that grows or shrinks resizes the beam under it, which
                // starts its frames over in a new grid (and every line taken from the beam costs it cells).
                Text(status, style = MaterialTheme.typography.bodySmall, color = Color.DarkGray, minLines = 3, maxLines = 3)
            }
            if (offerOpen) {
                TextButton(onClick = { onNotPrivate?.invoke() }) { Text("Without privacy", color = Color.Black) }
            } else if (!caught && onOriginal != null) {
                TextButton(onClick = onOriginal) { Text("Original", color = Color.Black) }
            }
            TextButton(onClick = if (caught) onDelivered else onClose) { Text(if (caught) "OK" else "Done", color = Color.Black) }
        }
        if (caught) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.size(140.dp).clip(CircleShape).background(Palette.Accent), contentAlignment = Alignment.Center) {
                    Text("✓", color = Color.White, fontSize = 72.sp)
                }
            }
        } else if (!micAnswered) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (sealed != null) {
                        "This beam is private: only the phone that catches it can open it. That phone chimes a one-time key, " +
                            "and this one must hear it, so allow the microphone (nothing is recorded)."
                    } else {
                        "The other phone answers with a short chime when it has caught it. Allow the microphone so this " +
                            "phone hears it (nothing is recorded), or not: the beam works either way."
                    },
                    style = MaterialTheme.typography.bodyLarge, color = Color.DarkGray, textAlign = TextAlign.Center,
                )
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    BeamView(ctx, blob, cellPx, stream, sealed = sealed != null).also { v ->
                        view = v
                        keyRecord?.let { v.setKey(it) }
                        beamingSince = SystemClock.elapsedRealtime()
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
            )
        }
    }
}

/**
 * The receiving phone: its camera reads the other phone's beam. Shows what the camera sees, so it can
 * be pointed, and how much has arrived; answers by sound when it first sees the beam and when it has it
 * all, so the beaming phone knows.
 */
@Composable
fun BeamInScreen(
    catcher: BeamCatcher,
    front: Boolean,
    onReceived: (ByteArray, Int?) -> Unit,
    onClose: () -> Unit,
    /** Lets go of any other use of the camera (the hand camera that noticed the beam) before this screen takes it. */
    releaseCamera: () -> Unit = {},
) {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val ui by catcher.ui.collectAsState()
    val speakerIssue = remember(ui.records, ui.sealed, ui.locked) { ChimeSpeaker.checkSpeaker(context) }
    val executor = remember { Executors.newSingleThreadExecutor { r -> Thread(r, "grabdrop-beam-in") } }
    var cameraError by remember { mutableStateOf<String?>(null) }
    // This screen's own camera use, given back when it closes (the activity outlives it).
    var bound by remember { mutableStateOf<Pair<ProcessCameraProvider, List<UseCase>>?>(null) }
    // Closed before the camera was ready: it must not open after the screen has gone.
    val disposed = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            bound?.let { (provider, cases) ->
                try {
                    provider.unbind(*cases.toTypedArray())
                } catch (e: Exception) {
                    // Camera already released.
                }
            }
            executor.shutdown()
        }
    }
    // The answers, by sound: the catcher's watch says "I see it" (with how big the cells look) and "grow"
    // as it reads. "Caught it" waits until the item is checked and saved (the view model plays it).
    LaunchedEffect(ui.done) {
        val done = ui.done ?: return@LaunchedEffect
        onReceived(done, ui.stream)
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                LivePreview(ctx).also { pv ->
                    val future = ProcessCameraProvider.getInstance(ctx)
                    future.addListener({
                        if (disposed.get()) return@addListener
                        try {
                            val provider = future.get()
                            // The front camera when a beam was seen held over this phone, else the back one.
                            val hasFront = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                            val hasBack = provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                            val selector = if ((front && hasFront) || !hasBack) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                            // One aspect ratio for both, so what the person frames on screen is what the decoder sees.
                            val aspect = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                            val preview = Preview.Builder()
                                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                                .build().also { it.setSurfaceProvider(ContextCompat.getMainExecutor(ctx), pv) }
                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(
                                    ResolutionSelector.Builder()
                                        .setAspectRatioStrategy(aspect)
                                        .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                                        .build(),
                                )
                                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor, catcher::analyze)
                            // The hand camera that noticed the beam lets go first: its step aside on the screen
                            // change can come after this, and a camera bound to both at once refuses ("no
                            // supported surface combination"). A camera still being let go of (by this app or
                            // another) frees up in a moment, so a refusal is tried again a few times.
                            val main = Handler(Looper.getMainLooper())
                            fun bind(attempt: Int) {
                                if (disposed.get()) return
                                try {
                                    releaseCamera()
                                    provider.bindToLifecycle(owner, selector, preview, analysis)
                                    bound = provider to listOf(preview, analysis)
                                    cameraError = null
                                } catch (e: Exception) {
                                    try {
                                        provider.unbind(preview, analysis)
                                    } catch (ignored: Exception) {
                                        // Never bound.
                                    }
                                    Log.w("GrabDropBeam", "camera refused, try $attempt of $BIND_TRIES: ${e.message?.take(160)}")
                                    if (attempt < BIND_TRIES) main.postDelayed({ bind(attempt + 1) }, BIND_RETRY_MS)
                                    else cameraError = e.message ?: e.javaClass.simpleName
                                }
                            }
                            bind(1)
                        } catch (e: Exception) {
                            cameraError = e.message ?: e.javaClass.simpleName
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        val speakerHint = if (cameraError == null && ui.done == null) {
            when (speakerIssue) {
                SpeakerIssue.OK -> ""
                SpeakerIssue.MUTED -> " · Unmute media volume for chimes"
                SpeakerIssue.EXTERNAL_OUTPUT -> " · Disconnect headphones for speaker chimes"
            }
        } else {
            ""
        }
        val status = when {
                cameraError != null -> "The camera could not start: $cameraError"
                ui.done != null -> "Caught. Saving…"
                ui.failed -> "This private beam would not open with the key that came for this phone. Ask for it again."
                ui.locked -> "All of it is here. Waiting for the other phone to hear this phone's key (the chimes)…" + speakerHint
                ui.records == 0 && ui.framesRead == 0 -> "Point the camera at the other phone's beaming screen. No network needed." + speakerHint
                else -> "Reading the beam: ${(ui.progress * 100).roundToInt()}% of ${sizeText(ui.bytes)}" +
                    (if (ui.bytesPerSecond > 0) " · ${sizeText(ui.bytesPerSecond)}/s" else "") + (if (ui.sealed) " · private" else "") + speakerHint
        }
        // Face to face (caught with the front camera, the other phone held face down above): a private
        // beam's key goes back by light as well as by sound, shown on this screen for that phone's camera.
        val keyMode = front && ui.sealed && ui.done == null && cameraError == null
        if (keyMode) KeyByLight(catcher.keys, status, onClose)
        if (!keyMode) Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(16.dp)
                .clip(RoundedCornerShape(16.dp)).background(Color(0xCC000000)).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Catch a beam", style = MaterialTheme.typography.titleMedium, color = Color.White)
            Spacer(Modifier.height(4.dp))
            Text(status, style = MaterialTheme.typography.bodyMedium, color = Color.White, textAlign = TextAlign.Center)
        }
        if (!keyMode) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.records > 0) {
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { ui.progress.toFloat() }, modifier = Modifier.size(72.dp), color = Palette.Accent, strokeWidth = 6.dp, trackColor = Color(0x44FFFFFF))
                    Text("${(ui.progress * 100).roundToInt()}%", color = Color.White, style = MaterialTheme.typography.labelLarge)
                }
            }
            Button(onClick = onClose, colors = ButtonDefaults.buttonColors(containerColor = Color(0x99000000), contentColor = Color.White)) { Text("Close") }
        }
    }
}

/** Catching needs the camera: shown when it may not be used, with the ways on. */
@Composable
fun BeamCameraNeeded(onAllow: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().background(Palette.Ink).statusBarsPadding().navigationBarsPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Catching a beam needs the camera", style = MaterialTheme.typography.titleMedium, color = Color.White, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            "The other phone's screen shows the item as moving colours, and this phone's camera reads them. " +
                "Nothing is recorded or sent anywhere.",
            style = MaterialTheme.typography.bodyMedium, color = Color(0xFFCCCCCC), textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAllow) { Text("Allow the camera") }
        TextButton(onClick = {
            val intent = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null))
            context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }) { Text("Open settings", color = Color.White) }
        TextButton(onClick = onBack) { Text("Back", color = Color.White) }
    }
}

/**
 * Face to face: this phone lies face up under the beaming one, whose front camera looks straight at this
 * screen. A private beam's key goes back that way: one frame of large cells (a front camera a hand's
 * length away is seldom in focus), at full brightness. No speaker reaches into that path.
 */
@Composable
private fun KeyByLight(keys: BeamKeys, status: String, onClose: () -> Unit) {
    val activity = LocalContext.current as? Activity
    DisposableEffect(activity) {
        val window = activity?.window
        val before = window?.attributes?.screenBrightness
        window?.attributes = window?.attributes?.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL }
        if (BuildConfig.DEBUG) Log.d("GrabDropBeam", "showing its key by light")
        onDispose { if (window != null && before != null) window.attributes = window.attributes.apply { screenBrightness = before } }
    }
    Column(Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            val frame = remember(keys, w, h) {
                val (grid, cells) = BeamKeyLight.frame(keys, w, h)
                grid to Bitmap.createBitmap(cells, grid.columns, grid.rows, Bitmap.Config.ARGB_8888).asImageBitmap()
            }
            Canvas(Modifier.fillMaxSize()) {
                val (grid, bitmap) = frame
                // Whole pixels per cell with a margin of two cells, centred, as a beam is drawn.
                val cell = minOf(size.width / (grid.columns + 4), size.height / (grid.rows + 4)).toInt().coerceAtLeast(1)
                val dw = grid.columns * cell
                val dh = grid.rows * cell
                drawImage(
                    bitmap, dstOffset = IntOffset(((size.width - dw) / 2).toInt(), ((size.height - dh) / 2).toInt()),
                    dstSize = IntSize(dw, dh), filterQuality = FilterQuality.None,
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Catch a beam", style = MaterialTheme.typography.titleSmall, color = Color.Black)
                Text(status, style = MaterialTheme.typography.bodySmall, color = Color.DarkGray, maxLines = 2)
            }
            TextButton(onClick = onClose) { Text("Close", color = Color.Black) }
        }
    }
}

/** Poured: how long only a key read by light is taken, before keys heard by sound count. */
private const val LIGHT_FIRST_MS = 6_000L

/** How long a sealed beam waits to hear the other phone's key before it offers to go without the seal. */
private const val NO_KEY_MS = 25_000L

/** How many times the catching screen asks for a camera that refused, and how long apart. */
private const val BIND_TRIES = 6
private const val BIND_RETRY_MS = 400L
