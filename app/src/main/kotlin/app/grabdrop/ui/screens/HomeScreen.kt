package app.grabdrop.ui.screens

import android.animation.ValueAnimator
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.grabdrop.camera.GESTURES_NEED_ANDROID_9
import app.grabdrop.camera.HandUi
import app.grabdrop.camera.TrackerStatus
import app.grabdrop.core.node.OutgoingOfferView
import app.grabdrop.core.node.OutgoingState
import app.grabdrop.core.node.TransferView
import app.grabdrop.core.node.Visibility
import app.grabdrop.net.ControllerUi
import app.grabdrop.net.DeviceUi
import app.grabdrop.net.NodeController
import app.grabdrop.storage.StageText
import app.grabdrop.ui.AppViewModel
import app.grabdrop.ui.Screen
import app.grabdrop.ui.Stage
import app.grabdrop.ui.connectionAdvice
import app.grabdrop.ui.components.DeviceAvatar
import app.grabdrop.ui.components.FileBadge
import app.grabdrop.ui.components.Glyphs
import app.grabdrop.ui.components.HandGlyph
import app.grabdrop.ui.components.Ring
import app.grabdrop.ui.components.transparencyGrid
import app.grabdrop.ui.explain
import app.grabdrop.ui.hasPermission
import app.grabdrop.ui.isActive
import app.grabdrop.ui.theme.Palette
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Milliseconds on the node's clock (System.nanoTime based), refreshed every [periodMs]. Read it
 * inside a draw block and each tick only repaints; read during composition it recomposes.
 *
 * With animations removed (Settings > Accessibility > Remove animations, or animator duration
 * off) it ticks every [REDUCED_MOTION_TICK_MS] instead, so countdowns step rather than glide. That
 * also matters on Android 9 and older, where every repaint reaches accessibility services as a
 * "window content changed" event: ten a second keep the screen from ever settling for them.
 */
@Composable
fun rememberMonotonicClock(periodMs: Long = 100): State<Long> {
    val now = remember { mutableLongStateOf(System.nanoTime() / 1_000_000) }
    LaunchedEffect(periodMs) {
        while (true) {
            now.longValue = System.nanoTime() / 1_000_000
            delay(if (ValueAnimator.areAnimatorsEnabled()) periodMs else REDUCED_MOTION_TICK_MS)
        }
    }
    return now
}

private const val REDUCED_MOTION_TICK_MS = 2_000L

/** [rememberMonotonicClock]'s current value, for composition-time use. */
@Composable
fun rememberMonotonicNow(periodMs: Long = 100): Long = rememberMonotonicClock(periodMs).value

@Composable
fun HomeScreen(vm: AppViewModel, ui: ControllerUi, hand: HandUi, cameraGranted: Boolean, onAllowCamera: () -> Unit, onAllowNearby: () -> Unit = {}) {
    val context = LocalContext.current
    val stage by vm.stage.collectAsStateWithLifecycle()
    val beamWatch by vm.settings.beamWatch.collectAsStateWithLifecycle()
    val preparing by vm.preparing.collectAsStateWithLifecycle()
    val deviceName by vm.settings.deviceName.collectAsStateWithLifecycle()
    val visibility by vm.settings.visibility.collectAsStateWithLifecycle()
    var showText by rememberSaveable { mutableStateOf(false) }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var addClosedAt by remember { mutableStateOf(0L) }
    var pairTarget by remember { mutableStateOf<DeviceUi?>(null) }
    var capturePath by rememberSaveable { mutableStateOf<String?>(null) }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { vm.stageUris(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.stageUris(it) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        capturePath?.let { path -> if (ok) vm.stageCapture(File(path)) else File(path).delete() }
        capturePath = null
    }
    val launchCapture: () -> Unit = {
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg")
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        capturePath = file.absolutePath
        try {
            takePicture.launch(uri)
        } catch (e: ActivityNotFoundException) {
            vm.say("No camera app is installed")
        }
    }
    // A camera app can only be opened once GrabDrop itself holds the camera permission.
    val cameraForCapture = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCapture() else vm.say("Allow the camera to take a photo")
    }

    val out = ui.snapshot.outgoing
    val holding = out?.state.isActive()

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        TopBar(deviceName, visibility, vm.settings.everyoneUntilMs, onHistory = { vm.open(Screen.History) }, onSettings = { vm.open(Screen.Settings) })
        DevicesStrip(ui, onPair = { pairTarget = it }, onAdd = {
            // When the dialog closes, keyboard focus returns to this button: the release of the Enter
            // key that submitted the dialog, or a second tap, must not open it again straight away.
            if (android.os.SystemClock.uptimeMillis() - addClosedAt > 700) showAdd = true
            // Phones not paired yet get a direct link for a while too, so they show up to be paired.
            vm.controller.lookForPhones()
        }, onAllowNearby = onAllowNearby)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val outTransfer = out?.let { o -> ui.snapshot.transfers.lastOrNull { it.offerId == o.offerId && it.direction == app.grabdrop.core.node.Direction.OUTGOING } }
            when {
                out != null && holding -> HoldingView(
                    out, outTransfer, stage, ui.devices.count { it.paired && it.online }, onPutBack = { vm.putBack() },
                    offline = ui.running && !ui.network.onLocalNetwork,
                )
                stage != null -> StagedCard(stage!!, hand, out?.takeIf { !it.state.isActive() }, onClear = { vm.clearStage() })
                preparing -> CircularProgressIndicator(color = Palette.Accent)
                else -> EmptyState(offline = ui.running && !ui.network.onLocalNetwork && beamWatch)
            }
        }
        HintRow(stage, holding, hand, cameraGranted, onAllowCamera, onGrab = { vm.grab() }, onBeam = { vm.beamOut() }, offline = ui.running && !ui.network.onLocalNetwork)
        ActionBar(
            onPhotos = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
            onFiles = { pickFiles.launch(arrayOf("*/*")) },
            onCamera = { if (hasPermission(context, android.Manifest.permission.CAMERA)) launchCapture() else cameraForCapture.launch(android.Manifest.permission.CAMERA) },
            onText = { showText = true },
            onBeamIn = { vm.beamIn() },
            enabled = !holding,
        )
    }

    if (showText) TextComposer(onDismiss = { showText = false }, onStage = { vm.stageText(it); showText = false })
    if (showAdd) AddDeviceDialog(ui, onDismiss = { showAdd = false; addClosedAt = android.os.SystemClock.uptimeMillis() }, onAdd = { host, port, done ->
        vm.addByAddress(host, port) { ok ->
            done(ok)
            if (ok) {
                showAdd = false
                addClosedAt = android.os.SystemClock.uptimeMillis()
            }
        }
    })
    pairTarget?.let { d ->
        AlertDialog(
            onDismissRequest = { pairTarget = null },
            containerColor = Palette.Panel,
            title = { Text("Pair with ${d.name}?") },
            text = { Text("Both phones will show the same 6-digit code. Check that they match, then confirm on both.", color = Palette.TextDim) },
            confirmButton = { Button(onClick = { vm.pair(d.deviceId); pairTarget = null }) { Text("Pair") } },
            dismissButton = { TextButton(onClick = { pairTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TopBar(name: String, visibility: Visibility, everyoneUntil: Long, onHistory: () -> Unit, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(28.dp)) {
            drawCircle(Palette.Accent, radius = size.minDimension * 0.42f, center = Offset(size.width / 2, size.height * 0.42f))
            drawArc(Palette.Held, 20f, 140f, false, topLeft = Offset(size.width * 0.12f, size.height * 0.30f), size = androidx.compose.ui.geometry.Size(size.width * 0.76f, size.height * 0.66f), style = androidx.compose.ui.graphics.drawscope.Stroke(width = size.width * 0.1f, cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text("GrabDrop", style = MaterialTheme.typography.titleLarge)
            val mode = when (visibility) {
                Visibility.PAIRED_ONLY -> "Paired phones only"
                Visibility.EVERYONE -> {
                    val mins = ((everyoneUntil - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1
                    "Everyone nearby · $mins min"
                }
                Visibility.RECEIVING_OFF -> "Receiving off"
            }
            Text("$name · $mode", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onHistory) { Icon(Glyphs.History, contentDescription = "History", tint = Palette.TextDim) }
        IconButton(onClick = onSettings) { Icon(Glyphs.Settings, contentDescription = "Settings", tint = Palette.TextDim) }
    }
}

@Composable
private fun DevicesStrip(ui: ControllerUi, onPair: (DeviceUi) -> Unit, onAdd: () -> Unit, onAllowNearby: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        connectionAdvice(ui)?.let { (advice, problem) ->
            val tint = if (problem) Palette.Danger else Palette.Accent
            Row(
                Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tint.copy(alpha = 0.12f))
                    .clickable(enabled = ui.direct.supported && !ui.direct.permitted, onClick = onAllowNearby).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyphs.Wifi, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                Text(advice, style = MaterialTheme.typography.bodySmall, color = Palette.Text, modifier = Modifier.padding(start = 10.dp))
            }
            Spacer(Modifier.height(8.dp))
        }
        val shown = ui.devices.filter { it.online || it.paired }
        LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(shown, key = { it.deviceId }) { d -> DeviceChip(d, onClick = { if (!d.paired && d.online) onPair(d) }) }
            item(key = "add") {
                Column(Modifier.width(68.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onAdd).padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(52.dp).clip(CircleShape).border(1.5.dp, Palette.Line, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Glyphs.Plus, contentDescription = "Add a phone by address", tint = Palette.TextDim, modifier = Modifier.size(20.dp))
                    }
                    Text("Add", style = MaterialTheme.typography.labelMedium, color = Palette.TextDim, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        if (shown.isEmpty()) {
            Text(
                if (ui.running) "Looking for phones with GrabDrop open on this network…" else "Starting…",
                style = MaterialTheme.typography.bodySmall, color = Palette.TextFaint, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun DeviceChip(d: DeviceUi, onClick: () -> Unit) {
    val ring = when {
        d.paired && d.online -> Palette.Accent
        d.paired -> Palette.Line
        else -> Palette.TextDim
    }
    val status = when {
        !d.online -> "Offline"
        d.receivingOff -> "Not receiving"
        !d.paired -> "Tap to pair"
        d.direct -> "Direct"
        else -> "Paired"
    }
    Column(
        Modifier.width(68.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 4.dp).graphicsLayer { alpha = if (d.online) 1f else 0.55f },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DeviceAvatar(d.name, d.deviceId, 52.dp, ring = ring, dashed = !d.paired)
        Text(d.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        Text(status, style = MaterialTheme.typography.labelSmall, color = if (!d.paired && d.online) Palette.Accent else Palette.TextFaint, maxLines = 1)
    }
}

@Composable
private fun EmptyState(offline: Boolean) {
    val t = rememberInfiniteTransition(label = "empty")
    val openness by t.animateFloat(1f, 0f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Reverse), label = "hand")
    Column(Modifier.padding(horizontal = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        HandGlyph(openness, Palette.Accent.copy(alpha = 0.85f), Modifier.size(120.dp))
        Spacer(Modifier.height(20.dp))
        Text("Pick something to grab", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            "A photo, a video, a document, any file, or a bit of text. Close your hand over this screen to grab it, then open your hand over another phone to drop it there.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim, textAlign = TextAlign.Center,
        )
        if (offline) {
            Spacer(Modifier.height(14.dp))
            // With no network a beam is the way in: the front camera watches for one, and nothing is recorded.
            Text(
                "No network here. To receive, have the other phone held face down a hand's length above this one: its screen beams the file and this phone catches it by itself.",
                style = MaterialTheme.typography.bodyMedium, color = Palette.Accent, textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun StagedCard(stage: Stage, hand: HandUi, lastResult: OutgoingOfferView?, onClear: () -> Unit) {
    val closing = hand.handVisible && hand.status == TrackerStatus.RUNNING
    val scale by animateFloatAsState(if (closing) 0.84f + 0.16f * hand.openness else 1f, spring(stiffness = Spring.StiffnessMediumLow), label = "cardScale")
    val shape = RoundedCornerShape(28.dp)
    val ratio = stage.preview?.let { (it.width.toFloat() / it.height).coerceIn(0.62f, 1.35f) } ?: 0.86f
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(lastResult != null && lastResult.state != OutgoingState.COMPLETED, enter = fadeIn(), exit = fadeOut()) {
            val text = when (lastResult?.state) {
                OutgoingState.EXPIRED -> "Nobody caught it. Grab it again when the other phone is ready."
                OutgoingState.CANCELLED -> if (lastResult.reason == app.grabdrop.core.protocol.Reasons.CANCELLED) "Put back" else explain(lastResult.reason)
                OutgoingState.FAILED -> "Didn't arrive: ${explain(lastResult.reason)}"
                else -> ""
            }
            Text(text, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 32.dp, vertical = 6.dp))
        }
        Box(
            Modifier
                .padding(horizontal = 32.dp, vertical = 8.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .aspectRatio(ratio)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .shadow(if (hand.readyToGrab) 28.dp else 10.dp, shape, ambientColor = Palette.Held, spotColor = Palette.Held)
                .clip(shape)
                .background(Palette.Panel)
                .border(1.5.dp, if (hand.readyToGrab) Palette.Held else Palette.Line, shape),
        ) {
            val preview = stage.preview
            when {
                preview != null -> Image(preview.asImageBitmap(), contentDescription = stage.label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().transparencyGrid(preview.hasAlpha()))
                stage.text != null -> Text(
                    stage.text!!, style = MaterialTheme.typography.titleLarge, maxLines = 9, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.Center).padding(28.dp),
                )
                else -> FileBadge(stage.primary.kind, stage.primary.name, Modifier.align(Alignment.Center).padding(bottom = 40.dp), size = 104.dp)
            }
            Column(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Palette.Ink.copy(alpha = 0.88f))))
                    .padding(start = 20.dp, end = 20.dp, top = 36.dp, bottom = 18.dp),
            ) {
                if (stage.text == null) Text(stage.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = buildString {
                    if (stage.items.size > 1) append("${stage.items.size} items · ")
                    append(if (stage.text != null) "Text" else StageText.size(stage.totalBytes))
                }
                Text(meta, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
            }
            Box(Modifier.align(Alignment.TopEnd).padding(10.dp).size(36.dp).clip(CircleShape).background(Palette.Ink.copy(alpha = 0.6f)).clickable(onClick = onClear), contentAlignment = Alignment.Center) {
                Icon(Glyphs.Close, contentDescription = "Remove", tint = Palette.Text, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun HoldingView(out: OutgoingOfferView, transfer: TransferView?, stage: Stage?, pairedNearby: Int, onPutBack: () -> Unit, offline: Boolean = false) {
    val now = rememberMonotonicNow()
    val transferring = out.state == OutgoingState.CLAIMED || out.state == OutgoingState.TRANSFERRING
    val life = (out.expiresAtMs - out.createdAtMs).coerceAtLeast(1)
    val remaining = ((out.expiresAtMs - now).coerceAtLeast(0)).toFloat() / life
    val t = rememberInfiniteTransition(label = "hold")
    val pulse by t.animateFloat(0.94f, 1.05f, infiniteRepeatable(tween(1300), RepeatMode.Reverse), label = "pulse")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "spin")
    val progress: Float? = if (transferring) transfer?.takeIf { it.bytesTotal > 0 }?.let { it.bytesDone.toFloat() / it.bytesTotal } else remaining
    val accent = if (transferring) Palette.Accent else Palette.Held
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 28.dp)) {
        Box(Modifier.size(232.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(176.dp).graphicsLayer { scaleX = pulse; scaleY = pulse }.clip(CircleShape).background(accent.copy(alpha = 0.10f)))
            Ring(progress, accent, Modifier.size(212.dp), stroke = 5.dp, spin = spin)
            OrbContent(stage, 148.dp)
        }
        Spacer(Modifier.height(18.dp))
        val title = if (transferring) "Dropping on ${out.claimedBy?.name ?: "…"}" else "Holding ${stage?.label ?: out.label}"
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        val subtitle = when {
            transferring && transfer != null && transfer.bytesTotal > 0 ->
                "${(transfer.bytesDone * 100 / transfer.bytesTotal).coerceIn(0, 100)}%  ·  ${StageText.speed(transfer.bytesPerSecond)}"
            transferring -> "Sending…"
            out.reached.isNotEmpty() -> "Open your hand over ${out.reached.joinToString { it.name }} to drop it. Open it here to put it back."
            // No network: "pair it first" would send the person the wrong way; the pour carries it by light.
            offline -> "No network here, so it goes by light: this screen beams it into the other phone's camera."
            pairedNearby == 0 -> "No paired phone is nearby. Open GrabDrop on the other phone, or pair it first."
            else -> "Reaching nearby phones…"
        }
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim, textAlign = TextAlign.Center)
        if (out.declined.isNotEmpty() && !transferring) {
            Spacer(Modifier.height(6.dp))
            Text(out.declined.joinToString("  ·  ") { "${it.name}: ${explain(it.reason).lowercase()}" }, style = MaterialTheme.typography.bodySmall, color = Palette.TextFaint, textAlign = TextAlign.Center)
        }
        if (out.state == OutgoingState.BROADCASTING) {
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = onPutBack) { Text("Put it back") }
        }
    }
}

@Composable
private fun OrbContent(stage: Stage?, size: Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Palette.PanelHigh), contentAlignment = Alignment.Center) {
        val preview = stage?.preview
        when {
            preview != null -> Image(preview.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().transparencyGrid(preview.hasAlpha()))
            stage?.text != null -> Text(StageText.previewText(stage.text!!, 60), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, maxLines = 4, modifier = Modifier.padding(18.dp))
            stage != null -> FileBadge(stage.primary.kind, stage.primary.name, size = size * 0.5f)
        }
    }
}

@Composable
private fun HintRow(stage: Stage?, holding: Boolean, hand: HandUi, cameraGranted: Boolean, onAllowCamera: () -> Unit, onGrab: () -> Unit, onBeam: () -> Unit, offline: Boolean = false) {
    val active = stage != null || holding
    if (!active) {
        Spacer(Modifier.height(8.dp))
        return
    }
    val instruction = when {
        !active -> ""
        hand.status == TrackerStatus.UNSUPPORTED -> "$GESTURES_NEED_ANDROID_9. Use the button."
        !cameraGranted -> "Allow the camera to grab with your hand."
        hand.status == TrackerStatus.NO_CAMERA || hand.status == TrackerStatus.ERROR -> "Hand gestures aren't available here. Use the button."
        // No network: an open hand reaches no phone, so the drop is the pour. The other phone's camera
        // needs some distance to see the whole screen sharp, so the hint says how far.
        holding && offline -> "No network: hold this phone face down a hand's length above the other one to drop it there."
        holding -> "Open your hand over the other phone."
        // No network: pouring it by light is the way across.
        offline -> "No network: hold this phone face down a hand's length above the other one to beam it, or tap Beam."
        hand.readyToGrab -> "Now close your hand."
        hand.handVisible -> "Open your hand flat above the screen."
        else -> "Hold your open hand over the screen, then make a fist."
    }
    // With no network the hint says how to hold the phone, too long to squeeze between the buttons: it
    // gets a line of its own under them.
    val ownLine = offline
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            HandPill(hand, cameraGranted, active)
            Spacer(Modifier.width(12.dp))
            if (ownLine) Spacer(Modifier.weight(1f))
            else Text(instruction, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.weight(1f), maxLines = 2)
            if (active && !cameraGranted && hand.status != TrackerStatus.UNSUPPORTED) TextButton(onClick = onAllowCamera) { Text("Allow") }
            if (stage != null && !holding) {
                // No network at all: the screen itself carries it, by light.
                TextButton(onClick = onBeam) { Text("Beam") }
                Button(onClick = onGrab, colors = ButtonDefaults.buttonColors(containerColor = Palette.Held, contentColor = Palette.Ink)) { Text("Grab") }
            }
        }
        if (ownLine && instruction.isNotEmpty()) {
            Text(
                instruction, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, maxLines = 3,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun HandPill(hand: HandUi, cameraGranted: Boolean, active: Boolean) {
    val running = cameraGranted && hand.status == TrackerStatus.RUNNING && active
    val color = when {
        !running -> Palette.TextFaint
        hand.readyToGrab -> Palette.Held
        hand.readyToRelease -> Palette.Catch
        hand.handVisible -> Palette.Accent
        else -> Palette.TextDim
    }
    val openness by animateFloatAsState(if (hand.handVisible) hand.openness else 1f, label = "pill")
    Box(Modifier.size(44.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)).border(1.dp, color.copy(alpha = 0.5f), CircleShape), contentAlignment = Alignment.Center) {
        HandGlyph(openness, color, Modifier.size(28.dp))
    }
}

@Composable
private fun ActionBar(onPhotos: () -> Unit, onFiles: () -> Unit, onCamera: () -> Unit, onText: () -> Unit, onBeamIn: () -> Unit, enabled: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        ActionButton(Glyphs.Photos, "Photos", onPhotos, enabled)
        ActionButton(Glyphs.Folder, "Files", onFiles, enabled)
        ActionButton(Glyphs.Camera, "Camera", onCamera, enabled)
        ActionButton(Glyphs.TextIcon, "Text", onText, enabled)
        // Catch what another phone beams by light, with no network.
        ActionButton(Glyphs.Beam, "Catch beam", onBeamIn, enabled)
    }
}

@Composable
private fun ActionButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, enabled: Boolean) {
    Column(
        // Five of these share a row: narrow enough for a 360 dp wide phone.
        Modifier.clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp).graphicsLayer { alpha = if (enabled) 1f else 0.4f },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Panel).border(1.dp, Palette.Line, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = Palette.Text, modifier = Modifier.size(22.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = Palette.TextDim, maxLines = 1, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun TextComposer(onDismiss: () -> Unit, onStage: (String) -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Panel,
        title = { Text("Text or link") },
        text = {
            Column {
                OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth(), placeholder = { Text("Type or paste anything") })
                TextButton(onClick = {
                    val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                    val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (!pasted.isNullOrEmpty()) text = pasted
                }) { Text("Paste from clipboard") }
            }
        },
        confirmButton = { Button(onClick = { onStage(text) }, enabled = text.isNotBlank()) { Text("Ready to grab") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AddDeviceDialog(ui: ControllerUi, onDismiss: () -> Unit, onAdd: (String, Int, (Boolean) -> Unit) -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf(NodeController.PREFERRED_PORT.toString()) }
    var busy by remember { mutableStateOf(false) }
    val portValue = port.toIntOrNull()
    val canAdd = !busy && host.isNotBlank() && portValue != null && portValue in 1..65535
    // The keyboard's own Next and Done keys work too: on a short screen it covers the dialog's buttons.
    val submit = { if (canAdd) { busy = true; onAdd(host, portValue ?: 0) { busy = false } } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Panel,
        title = { Text("Add a phone by address") },
        text = {
            Column {
                Text(
                    "Use this when phones can't see each other automatically (some office or guest Wi-Fi blocks discovery). Enter the address shown in the other phone's Settings.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = host, onValueChange = { host = it.trim() }, label = { Text("IP address") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }), modifier = Modifier.fillMaxWidth(),
                )
                val mine = ui.network.addresses.joinToString { it.hostAddress ?: "" }
                if (mine.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text("This phone: $mine port ${ui.port}", style = MaterialTheme.typography.bodySmall, color = Palette.TextFaint, fontWeight = FontWeight.Medium)
                }
            }
        },
        confirmButton = {
            Button(onClick = submit, enabled = canAdd) {
                Text(if (busy) "Checking…" else "Add")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
