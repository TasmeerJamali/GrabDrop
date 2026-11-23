package app.grabdrop.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.IncomingOfferState
import app.grabdrop.core.node.TransferState
import app.grabdrop.graph
import app.grabdrop.ui.screens.CatchSheet
import app.grabdrop.ui.screens.HistoryScreen
import app.grabdrop.ui.screens.HomeScreen
import app.grabdrop.ui.screens.PairingDialog
import app.grabdrop.ui.screens.ReceiveOverlay
import app.grabdrop.ui.screens.ReceivedScreen
import app.grabdrop.ui.screens.LicensesScreen
import app.grabdrop.ui.screens.SettingsScreen
import app.grabdrop.ui.theme.GrabDropTheme
import app.grabdrop.ui.theme.Palette
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // GrabDrop is always dark, so system bar icons are always light.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // Debug builds only: create the end-to-end staging folder as this app, before a test pushes
        // files into it. A folder adb creates first is owned by the shell and unreadable here.
        if (app.grabdrop.BuildConfig.DEBUG) {
            getExternalFilesDir("e2e")
            getExternalFilesDir("e2e-hands")
        }
        if (savedInstanceState == null) handleIntent(intent)
        setContent { GrabDropTheme { AppRoot(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        graph.controller.acquire()
        // Ready mode stays on across restarts: GrabDrop in front is when its service may (re)start.
        if (graph.settings.readyMode.value) app.grabdrop.service.ReadyService.start(this)
    }

    override fun onStop() {
        graph.controller.release()
        super.onStop()
    }

    /** "Share -> GrabDrop" from another app puts the shared content on the stage, ready to grab. */
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_OPEN_TRANSFER)?.let {
            vm.openTransfer(it)
            return
        }
        when (intent.action) {
            // The Quick Settings tile: GrabDrop is in front now, so Ready mode may start its camera service.
            ACTION_READY_ON -> {
                graph.settings.setReadyMode(true)
                app.grabdrop.service.ReadyService.start(this)
                // Back to where the person was, once the service has had time to come up while GrabDrop is in front.
                window.decorView.postDelayed({ if (!isFinishing) moveTaskToBack(true) }, READY_HANDOFF_MS)
            }
            // Debug builds only: stage every file pushed into the app's own folder (end-to-end tests).
            // Debug builds only: pictures of a hand played in place of the camera (end-to-end tests).
            ACTION_DEBUG_HAND_FRAMES -> if (app.grabdrop.BuildConfig.DEBUG) {
                val dir = getExternalFilesDir("e2e-hands")
                val spec = intent.getStringExtra(EXTRA_FRAMES)
                if (dir != null && spec != null) vm.playDebugHandFrames(dir, spec)
            }
            // Debug builds only: steer the direct link ("create", "join:<device id>", "leave").
            ACTION_DEBUG_DIRECT -> if (app.grabdrop.BuildConfig.DEBUG) {
                intent.getStringExtra(EXTRA_DO)?.let { graph.controller.debugDirect(it) }
            }
            // Debug builds only: chimes "heard" without a microphone (hex, 6 bytes each), as if the other phone answered.
            ACTION_DEBUG_HEAR -> if (app.grabdrop.BuildConfig.DEBUG) {
                val hex = intent.getStringExtra(EXTRA_CHIMES).orEmpty()
                val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                val heard = (0 until bytes.size / app.grabdrop.core.beam.Chime.PAYLOAD).mapNotNull {
                    app.grabdrop.core.beam.Chime.Message.of(bytes.copyOfRange(it * 6, it * 6 + 6))
                }
                android.util.Log.i("GrabDrop", "debug: ${heard.size} chimes heard")
                heard.forEach { app.grabdrop.beam.DebugBeam.heard.tryEmit(it) }
            }
            // Debug builds only: the one-time key a catching phone uses for sealed beams (hex, 32 bytes).
            ACTION_DEBUG_BEAM_KEY -> if (app.grabdrop.BuildConfig.DEBUG) {
                val hex = intent.getStringExtra(EXTRA_SECRET).orEmpty()
                if (hex.length == 64) {
                    app.grabdrop.beam.DebugBeam.secret = ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                    android.util.Log.i("GrabDrop", "debug: beam key set")
                }
            }
            ACTION_DEBUG_STAGE_DIR -> if (app.grabdrop.BuildConfig.DEBUG) {
                val dir = getExternalFilesDir("e2e")
                val files = dir?.walkTopDown()?.filter { it.isFile }?.sortedBy { it.path }?.toList().orEmpty()
                android.util.Log.i("GrabDrop", "debug staging: ${files.size} files from $dir")
                vm.stageFiles(files)
            }
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                if (stream != null) {
                    vm.stageUris(listOf(stream))
                } else {
                    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                        ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    if (!text.isNullOrBlank()) vm.stageText(text)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }
                if (!list.isNullOrEmpty()) vm.stageUris(list)
            }
        }
    }

    companion object {
        const val ACTION_READY_ON = "app.grabdrop.READY_ON"
        private const val READY_HANDOFF_MS = 1_500L
        const val EXTRA_OPEN_TRANSFER = "app.grabdrop.OPEN_TRANSFER"
        const val ACTION_DEBUG_STAGE_DIR = "app.grabdrop.debug.STAGE_DIR"
        const val ACTION_DEBUG_HAND_FRAMES = "app.grabdrop.debug.HAND_FRAMES"
        const val ACTION_DEBUG_DIRECT = "app.grabdrop.debug.DIRECT"
        const val ACTION_DEBUG_HEAR = "app.grabdrop.debug.HEAR"
        const val ACTION_DEBUG_BEAM_KEY = "app.grabdrop.debug.BEAM_KEY"
        const val EXTRA_CHIMES = "chimes"
        const val EXTRA_SECRET = "secret"
        const val EXTRA_DO = "do"
        const val EXTRA_FRAMES = "frames"
    }
}

fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@Composable
fun AppRoot(vm: AppViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val screen by vm.screen.collectAsStateWithLifecycle()
    val ui by vm.controller.ui.collectAsStateWithLifecycle()
    val cameraWanted by vm.cameraWanted.collectAsStateWithLifecycle()
    val hand by vm.hands.ui.collectAsStateWithLifecycle()

    var cameraGranted by remember { mutableStateOf(hasPermission(context, Manifest.permission.CAMERA)) }
    var askedPermissions by rememberSaveable { mutableStateOf(false) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }
    val startupPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        result[Manifest.permission.CAMERA]?.let { cameraGranted = it }
    }
    // Android 13+: Wi-Fi Direct (the phone-to-phone link with no network) needs Nearby devices, which
    // GrabDrop declares as never used for location. Asked for when it is needed: when off Wi-Fi, or on
    // a client-isolated Wi-Fi where paired phones stay unreachable for several seconds.
    var askedNearby by rememberSaveable { mutableStateOf(false) }
    val nearbyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val needsNearbyOffline = Build.VERSION.SDK_INT >= 33 && ui.running && ui.direct.supported && !ui.network.onLocalNetwork &&
        !hasPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES)
    val needsNearbyIsolatedLan = Build.VERSION.SDK_INT >= 33 && ui.running && ui.direct.supported && ui.network.onLocalNetwork &&
        ui.devices.any { it.paired } && ui.devices.none { it.online } &&
        !hasPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES)
    LaunchedEffect(needsNearbyOffline) {
        if (needsNearbyOffline && !askedNearby && !cameraWanted) {
            askedNearby = true
            nearbyPermission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
    }
    LaunchedEffect(needsNearbyIsolatedLan) {
        if (needsNearbyIsolatedLan && !askedNearby && !cameraWanted) {
            delay(10_000L)
            if (!askedNearby && !cameraWanted && !hasPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES)) {
                askedNearby = true
                nearbyPermission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
    }

    LaunchedEffect(cameraWanted, cameraGranted, lifecycleOwner) {
        // One request for everything, the first time it matters: Android shows a single permission
        // request at a time, so separate requests in a row would silently drop all but the first.
        if (cameraWanted && !askedPermissions) {
            askedPermissions = true
            val wanted = buildList {
                // The camera only watches for the hand, so it is not asked for where gestures cannot run.
                if (!cameraGranted && app.grabdrop.camera.HAND_GESTURES_SUPPORTED) add(Manifest.permission.CAMERA)
                // Progress and "caught" notifications for transfers (Android 13+).
                if (Build.VERSION.SDK_INT >= 33 && !hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
                // The direct link, if it is needed and was not asked for yet (something was staged first).
                if (Build.VERSION.SDK_INT >= 33 && !askedNearby && ui.direct.supported && !ui.network.onLocalNetwork &&
                    !hasPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES)
                ) {
                    askedNearby = true
                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
                }
                // Android 8 and 9 save caught files into Download and Pictures only with both storage
                // permissions (one dialog grants them together).
                if (Build.VERSION.SDK_INT <= 28) {
                    for (p in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                        if (!hasPermission(context, p)) add(p)
                    }
                }
            }
            if (wanted.isNotEmpty()) startupPermissions.launch(wanted.toTypedArray())
        }
        if (cameraWanted && cameraGranted) vm.hands.start(lifecycleOwner) else vm.hands.stop()
    }

    // The screen must not time out while a hand gesture is expected or a drop is on screen.
    val stage by vm.stage.collectAsStateWithLifecycle()
    var stagedRecently by remember { mutableStateOf(false) }
    LaunchedEffect(stage, screen) {
        stagedRecently = stage != null && screen == Screen.Home
        if (stagedRecently) {
            delay(STAGED_AWAKE_MS)
            stagedRecently = false
        }
    }
    val awake = keepScreenOn(
        outgoing = ui.snapshot.outgoing?.state,
        offerShown = ui.snapshot.incomingOffers.any { it.state == IncomingOfferState.ARMED || it.state == IncomingOfferState.CLAIMING },
        receiving = ui.snapshot.transfers.any { it.direction == Direction.INCOMING && it.state == TransferState.ACTIVE },
        stagedRecently = stagedRecently,
    )
    val view = LocalView.current
    DisposableEffect(view, awake) {
        view.keepScreenOn = awake
        onDispose { view.keepScreenOn = false }
    }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }

    BackHandler(enabled = screen != Screen.Home) { vm.back() }

    Box(Modifier.fillMaxSize().background(Palette.Ink)) {
        AnimatedContent(targetState = screen, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "screen") { s ->
            when (s) {
                Screen.Home -> HomeScreen(vm, ui, hand, cameraGranted, onAllowCamera = {
                    if (!cameraGranted) cameraPermission.launch(Manifest.permission.CAMERA)
                }, onAllowNearby = {
                    if (Build.VERSION.SDK_INT >= 33) nearbyPermission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                })
                Screen.History -> HistoryScreen(vm)
                Screen.Settings -> SettingsScreen(vm, ui)
                Screen.Licenses -> LicensesScreen(vm)
                is Screen.Received -> ReceivedScreen(vm, s)
                // Keyed by the stream: another beam (the original after the smaller copy) gets a screen of its
                // own, with its own frames, instead of the old screen carrying on with the old data.
                is Screen.BeamOut -> key(s.stream) {
                    app.grabdrop.beam.BeamOutScreen(
                        s.label, s.size, s.blob, s.stream, onClose = { vm.back() }, onDelivered = { vm.onBeamDelivered(s) },
                        originalSize = s.originalSize, onOriginal = if (s.shrunk) ({ vm.beamOut(original = true, private = s.sealed != null, poured = s.poured) }) else null,
                        sealed = s.sealed, onNotPrivate = { vm.beamOut(original = s.original, private = false, poured = s.poured) }, session = s.session,
                        poured = s.poured, releaseCamera = { vm.hands.stop() },
                    )
                }
                is Screen.BeamIn -> {
                    val catcher = vm.beamCatcher
                    if (cameraGranted && catcher != null) {
                        app.grabdrop.beam.BeamInScreen(
                            catcher, s.front, onReceived = { blob, stream -> vm.onBeamCaught(blob, stream) }, onClose = { vm.back() },
                            releaseCamera = { vm.hands.stop() },
                        )
                    } else {
                        LaunchedEffect(Unit) { if (!cameraGranted) cameraPermission.launch(Manifest.permission.CAMERA) }
                        app.grabdrop.beam.BeamCameraNeeded(onAllow = { cameraPermission.launch(Manifest.permission.CAMERA) }, onBack = { vm.back() })
                    }
                }
            }
        }

        val receiving = ui.snapshot.transfers.lastOrNull { it.direction == Direction.INCOMING && it.state == TransferState.ACTIVE }
        val offer = ui.snapshot.incomingOffers.lastOrNull { it.state == IncomingOfferState.ARMED || it.state == IncomingOfferState.CLAIMING }
        val interrupted = ui.snapshot.transfers.lastOrNull { it.direction == Direction.INCOMING && it.state == TransferState.FAILED && it.canRetry }
        when {
            receiving != null -> ReceiveOverlay(receiving, onCancel = { vm.cancelTransfer(receiving.transferId) })
            offer != null -> CatchSheet(offer, hand, cameraGranted, onCatch = { vm.catchOffer(offer.localId) }, onIgnore = { vm.ignoreOffer(offer.localId) })
            interrupted != null -> app.grabdrop.ui.screens.RetryBanner(interrupted, onRetry = { vm.retry(interrupted.transferId) }, onDismiss = { vm.controller.dismissTransfer(interrupted.transferId) })
        }
        ui.snapshot.pairing?.let { PairingDialog(it, onAnswer = { accept -> vm.answerPairing(it.sessionId, accept) }) }
        val debug by vm.settings.handDebug.collectAsStateWithLifecycle()
        if (debug && hand.status == app.grabdrop.camera.TrackerStatus.RUNNING) app.grabdrop.ui.screens.HandDebugOverlay(hand)

        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 96.dp)) { data ->
            Snackbar(containerColor = Palette.PanelHigh, contentColor = Palette.Text) { Text(data.visuals.message) }
        }
    }
}
