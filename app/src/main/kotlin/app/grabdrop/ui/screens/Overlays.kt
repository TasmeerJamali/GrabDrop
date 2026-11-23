package app.grabdrop.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.grabdrop.camera.HandUi
import app.grabdrop.camera.TrackerStatus
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.node.IncomingOfferState
import app.grabdrop.core.node.IncomingOfferView
import app.grabdrop.core.node.PairingView
import app.grabdrop.core.node.TransferView
import app.grabdrop.core.security.Sas
import app.grabdrop.storage.StageText
import app.grabdrop.ui.components.DeviceAvatar
import app.grabdrop.ui.components.FileBadge
import app.grabdrop.ui.components.HandGlyph
import app.grabdrop.ui.components.Ring
import app.grabdrop.ui.explain
import app.grabdrop.ui.theme.Mono
import app.grabdrop.ui.theme.Palette

/** Something is being held on another phone and offered here: catch it with an open hand. */
@Composable
fun CatchSheet(offer: IncomingOfferView, hand: HandUi, cameraGranted: Boolean, onCatch: () -> Unit, onIgnore: () -> Unit) {
    val clock = rememberMonotonicClock()
    val thumbnail = remember(offer.offerId) { offer.thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    val demo = rememberInfiniteTransition(label = "demo")
    val demoOpenness by demo.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Reverse), label = "demoHand")
    val catching = offer.state == IncomingOfferState.CLAIMING
    val gestures = cameraGranted && hand.status != TrackerStatus.NO_CAMERA && hand.status != TrackerStatus.ERROR && hand.status != TrackerStatus.UNSUPPORTED
    val live = gestures && hand.status == TrackerStatus.RUNNING && hand.handVisible
    // Without gestures the hand stays still: a hand demonstrating a fist would contradict "Tap Catch".
    val shownOpenness by animateFloatAsState(if (live) hand.openness else if (gestures) demoOpenness else 1f, label = "catchHand")

    Box(Modifier.fillMaxSize().background(Palette.Ink.copy(alpha = 0.55f)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}) {
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                .padding(12.dp).clip(RoundedCornerShape(28.dp)).background(Palette.Panel).border(1.dp, Palette.Line, RoundedCornerShape(28.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                DeviceAvatar(offer.from.name, offer.from.deviceId, 36.dp)
                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                    Text(offer.from.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (offer.from.paired) "is holding something for you" else "Unpaired phone · is holding something", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
                }
            }
            Spacer(Modifier.height(18.dp))
            Box(Modifier.size(132.dp).clip(RoundedCornerShape(24.dp)).background(Palette.PanelHigh), contentAlignment = Alignment.Center) {
                if (thumbnail != null) Image(thumbnail, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else FileBadge(offer.kinds.firstOrNull() ?: FileKind.OTHER, offer.label.takeIf { offer.itemCount == 1 }, size = 72.dp)
            }
            Spacer(Modifier.height(14.dp))
            Text(offer.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            val meta = (if (offer.itemCount > 1) "${offer.itemCount} items · " else "") + StageText.size(offer.totalBytes)
            Text(meta, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
            Spacer(Modifier.height(14.dp))
            CountdownBar(clock, offer.receivedAtMs, offer.expiresAtMs, Palette.Catch)
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp).clip(CircleShape).background(Palette.Catch.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    HandGlyph(shownOpenness, if (live) Palette.Catch else Palette.Catch.copy(alpha = 0.7f), Modifier.size(34.dp))
                }
                Text(
                    when {
                        catching -> "Catching…"
                        !gestures -> "Tap Catch to take it."
                        hand.readyToRelease -> "Now open your hand."
                        else -> "Make a fist over this screen, then open your hand to catch it."
                    },
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp).weight(1f),
                )
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onIgnore, enabled = !catching, modifier = Modifier.weight(1f)) { Text("Not now") }
                Button(
                    onClick = onCatch, enabled = !catching, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Catch, contentColor = Palette.Ink),
                ) { Text(if (catching) "Catching…" else "Catch") }
            }
        }
    }
}

/**
 * The time left to catch, as a bar that empties. It is drawn, not laid out: each tick repaints the
 * bar and nothing else, so the sheet is not re-measured ten times a second and accessibility
 * services, which are told about every layout change, are not flooded with change events.
 */
@Composable
private fun CountdownBar(clock: State<Long>, startMs: Long, endMs: Long, color: Color) {
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val left = ((endMs - clock.value).coerceAtLeast(0)).toFloat() / (endMs - startMs).coerceAtLeast(1)
        val radius = CornerRadius(size.height / 2, size.height / 2)
        drawRoundRect(Palette.Line, cornerRadius = radius)
        val width = size.width * left.coerceIn(0f, 1f)
        if (width > 0f) drawRoundRect(color, size = Size(width, size.height), cornerRadius = radius)
    }
}

/** The receiving side of a drop: a filling ring, then the content appears. */
@Composable
fun ReceiveOverlay(t: TransferView, onCancel: () -> Unit) {
    val spinT = rememberInfiniteTransition(label = "rx")
    val spin by spinT.animateFloat(0f, 360f, infiniteRepeatable(tween(1000, easing = LinearEasing)), label = "spin")
    val target = if (t.bytesTotal > 0) (t.bytesDone.toFloat() / t.bytesTotal).coerceIn(0f, 1f) else null
    val progress by animateFloatAsState(target ?: 0f, label = "rxProgress")
    Box(
        Modifier.fillMaxSize().background(Palette.Ink.copy(alpha = 0.94f)).statusBarsPadding().navigationBarsPadding()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Box(Modifier.size(236.dp), contentAlignment = Alignment.Center) {
                Ring(if (target == null) null else progress, Palette.Catch, Modifier.size(236.dp), stroke = 7.dp, spin = spin)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (target == null) StageText.size(t.bytesDone) else "${(progress * 100).toInt()}%", fontSize = 40.sp, fontWeight = FontWeight.SemiBold)
                    Text(StageText.speed(t.bytesPerSecond), style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
                }
            }
            Spacer(Modifier.height(28.dp))
            Text("From ${t.peer.name}", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            val position = if (t.itemCount > 1) "Item ${(t.itemsDone + t.itemsFailed + 1).coerceAtMost(t.itemCount)} of ${t.itemCount}" else ""
            Text(
                listOf(t.currentItemName ?: t.label, position).filter { it.isNotEmpty() }.joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))
            TextButton(onClick = onCancel) { Text("Cancel", color = Palette.TextDim) }
        }
    }
}

/** A transfer broke off; the sender keeps it resumable for a couple of minutes. */
@Composable
fun RetryBanner(t: TransferView, onRetry: () -> Unit, onDismiss: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Row(
            Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .background(Palette.PanelHigh).border(1.dp, Palette.Line, RoundedCornerShape(18.dp)).padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Transfer from ${t.peer.name} stopped", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${explain(t.reason)}. ${t.itemsDone} of ${t.itemCount} saved.", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
            }
            TextButton(onClick = onDismiss) { Text("Dismiss", color = Palette.TextDim) }
            Button(onClick = onRetry, colors = ButtonDefaults.buttonColors(containerColor = Palette.Catch, contentColor = Palette.Ink)) { Text("Retry") }
        }
    }
}

/** Both phones show the same six digits; confirming on both pairs them. */
@Composable
fun PairingDialog(p: PairingView, onAnswer: (Boolean) -> Unit) {
    Dialog(onDismissRequest = { if (p.localAccepted == null) onAnswer(false) }) {
        Column(
            Modifier.clip(RoundedCornerShape(28.dp)).background(Palette.Panel).border(1.dp, Palette.Line, RoundedCornerShape(28.dp)).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DeviceAvatar(p.peer.name, p.peer.deviceId, 56.dp)
            Spacer(Modifier.height(12.dp))
            Text("Pair with ${p.peer.name}?", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text("Check that the other phone shows exactly this code.", style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))
            Text(Sas.display(p.code), fontFamily = Mono, fontSize = 40.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 4.sp, color = Palette.Text)
            Spacer(Modifier.height(24.dp))
            when {
                p.localAccepted == true -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Palette.Accent)
                    Spacer(Modifier.width(10.dp))
                    Text("Waiting for ${p.peer.name} to confirm…", style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim)
                }
                else -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { onAnswer(false) }, modifier = Modifier.weight(1f)) { Text("Don't match") }
                    Button(onClick = { onAnswer(true) }, modifier = Modifier.weight(1f).graphicsLayer { }) { Text("They match") }
                }
            }
        }
    }
}

private val HAND_BONES = listOf(
    0 to 1, 1 to 2, 2 to 3, 3 to 4, 0 to 5, 5 to 6, 6 to 7, 7 to 8, 5 to 9, 9 to 10, 10 to 11, 11 to 12,
    9 to 13, 13 to 14, 14 to 15, 15 to 16, 13 to 17, 0 to 17, 17 to 18, 18 to 19, 19 to 20,
)

/** Troubleshooting view: the tracked hand as the camera sees it (mirrored like a selfie) and the reading. */
@Composable
fun HandDebugOverlay(hand: HandUi) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 64.dp, end = 12.dp).clip(RoundedCornerShape(14.dp))
                .background(Palette.Ink.copy(alpha = 0.85f)).border(1.dp, Palette.Line, RoundedCornerShape(14.dp)).padding(8.dp),
        ) {
            androidx.compose.foundation.Canvas(Modifier.size(120.dp, 150.dp).background(Palette.Panel)) {
                val pts = hand.landmarks ?: return@Canvas
                fun at(i: Int) = androidx.compose.ui.geometry.Offset((1f - pts[i].x) * size.width, pts[i].y * size.height)
                for ((a, b) in HAND_BONES) drawLine(Palette.Accent, at(a), at(b), strokeWidth = 3f)
                for (i in pts.indices) drawCircle(Palette.Held, radius = 3.5f, center = at(i))
            }
            Text(
                "${hand.pose ?: "no hand"}  open ${"%.2f".format(hand.openness)}\nsize ${"%.2f".format(hand.handSize)}  ${if (hand.readyToGrab) "ready:grab" else if (hand.readyToRelease) "ready:release" else ""}",
                fontFamily = Mono, fontSize = 10.sp, color = Palette.Text, modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}
