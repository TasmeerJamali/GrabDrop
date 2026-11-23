package app.grabdrop.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.grabdrop.core.files.FileKind
import app.grabdrop.ui.theme.Palette

/** GrabDrop's line icons: 24-unit grid, 1.8 stroke, round caps. Tint them with Icon(tint = ...). */
object Glyphs {
    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
        ).build()

    val Photos = icon("photos") {
        moveTo(5f, 4.5f); lineTo(19f, 4.5f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, 1.5f); lineTo(20.5f, 18f)
        arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, 1.5f); lineTo(5f, 19.5f); arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, -1.5f)
        lineTo(3.5f, 6f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, -1.5f); close()
        moveTo(3.8f, 16.5f); lineTo(8.5f, 11.8f); lineTo(12.5f, 15.8f); lineTo(15f, 13.3f); lineTo(20.2f, 18.5f)
        moveTo(16.5f, 8.5f); arcToRelative(1.2f, 1.2f, 0f, true, true, -0.01f, 0f)
    }
    val Folder = icon("folder") {
        moveTo(3.5f, 7f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, -1.5f); lineTo(9.5f, 5.5f); lineTo(11.5f, 7.5f); lineTo(19f, 7.5f)
        arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, 1.5f); lineTo(20.5f, 17.5f); arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, 1.5f)
        lineTo(5f, 19f); arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, -1.5f); close()
    }
    val Camera = icon("camera") {
        moveTo(4f, 8f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, -1.5f); lineTo(8f, 6.5f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f)
        lineTo(16f, 6.5f); lineTo(18.5f, 6.5f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, 1.5f); lineTo(20f, 17.5f)
        arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, 1.5f); lineTo(5.5f, 19f); arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, -1.5f); close()
        moveTo(12f, 9.3f); arcToRelative(3.2f, 3.2f, 0f, true, true, -0.01f, 0f)
    }
    val TextIcon = icon("text") {
        moveTo(5f, 6f); lineTo(19f, 6f); moveTo(12f, 6f); lineTo(12f, 19f); moveTo(9f, 19f); lineTo(15f, 19f)
    }
    val Settings = icon("settings") {
        moveTo(4f, 7f); lineTo(14f, 7f); moveTo(18f, 7f); lineTo(20f, 7f); moveTo(16f, 5f); lineTo(16f, 9f)
        moveTo(4f, 17f); lineTo(6f, 17f); moveTo(10f, 17f); lineTo(20f, 17f); moveTo(8f, 15f); lineTo(8f, 19f)
        moveTo(4f, 12f); lineTo(9f, 12f); moveTo(13f, 12f); lineTo(20f, 12f); moveTo(11f, 10f); lineTo(11f, 14f)
    }
    val History = icon("history") {
        moveTo(12f, 3.8f); arcToRelative(8.2f, 8.2f, 0f, true, true, -7.8f, 5.6f); moveTo(4.2f, 4.8f); lineTo(4.2f, 9.4f); lineTo(8.8f, 9.4f)
        moveTo(12f, 8f); lineTo(12f, 12.2f); lineTo(15f, 14f)
    }
    /** A phone with light leaving its screen: beaming with no network. */
    val Beam = icon("beam") {
        moveTo(5f, 4f); lineTo(11f, 4f); lineTo(11f, 20f); lineTo(5f, 20f); close()
        moveTo(14f, 8f); lineTo(19f, 6f)
        moveTo(14f, 12f); lineTo(20f, 12f)
        moveTo(14f, 16f); lineTo(19f, 18f)
    }
    val Close = icon("close") { moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f); moveTo(17.5f, 6.5f); lineTo(6.5f, 17.5f) }
    val Check = icon("check") { moveTo(5f, 12.5f); lineTo(9.5f, 17f); lineTo(19f, 7.5f) }
    val Back = icon("back") { moveTo(19f, 12f); lineTo(5.5f, 12f); moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f) }
    val Plus = icon("plus") { moveTo(12f, 5f); lineTo(12f, 19f); moveTo(5f, 12f); lineTo(19f, 12f) }
    val Share = icon("share") {
        moveTo(12f, 4f); lineTo(12f, 15f); moveTo(7.5f, 8.5f); lineTo(12f, 4f); lineTo(16.5f, 8.5f)
        moveTo(5f, 13f); lineTo(5f, 18.5f); arcToRelative(1.5f, 1.5f, 0f, false, false, 1.5f, 1.5f); lineTo(17.5f, 20f)
        arcToRelative(1.5f, 1.5f, 0f, false, false, 1.5f, -1.5f); lineTo(19f, 13f)
    }
    val OpenExternal = icon("open") {
        moveTo(13.5f, 4.5f); lineTo(19.5f, 4.5f); lineTo(19.5f, 10.5f); moveTo(19.5f, 4.5f); lineTo(11f, 13f)
        moveTo(17.5f, 14f); lineTo(17.5f, 18f); arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, 1.5f); lineTo(6f, 19.5f)
        arcToRelative(1.5f, 1.5f, 0f, false, true, -1.5f, -1.5f); lineTo(4.5f, 8f); arcToRelative(1.5f, 1.5f, 0f, false, true, 1.5f, -1.5f); lineTo(10f, 6.5f)
    }
    val Copy = icon("copy") {
        moveTo(9f, 8f); lineTo(18f, 8f); arcToRelative(1f, 1f, 0f, false, true, 1f, 1f); lineTo(19f, 19f); arcToRelative(1f, 1f, 0f, false, true, -1f, 1f)
        lineTo(9f, 20f); arcToRelative(1f, 1f, 0f, false, true, -1f, -1f); lineTo(8f, 9f); arcToRelative(1f, 1f, 0f, false, true, 1f, -1f); close()
        moveTo(5f, 16f); lineTo(5f, 5f); arcToRelative(1f, 1f, 0f, false, true, 1f, -1f); lineTo(15f, 4f)
    }
    val Trash = icon("trash") {
        moveTo(4.5f, 7f); lineTo(19.5f, 7f); moveTo(9.5f, 7f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f); lineTo(14.5f, 7f)
        moveTo(6.5f, 7f); lineTo(7.5f, 19f); arcToRelative(1.5f, 1.5f, 0f, false, false, 1.5f, 1.4f); lineTo(15f, 20.4f)
        arcToRelative(1.5f, 1.5f, 0f, false, false, 1.5f, -1.4f); lineTo(17.5f, 7f); moveTo(10.5f, 11f); lineTo(10.5f, 16.5f); moveTo(13.5f, 11f); lineTo(13.5f, 16.5f)
    }
    val Play = icon("play") { moveTo(8f, 5.5f); lineTo(18.5f, 12f); lineTo(8f, 18.5f); close() }
    val Pause = icon("pause") { moveTo(8.5f, 5.5f); lineTo(8.5f, 18.5f); moveTo(15.5f, 5.5f); lineTo(15.5f, 18.5f) }
    val Wifi = icon("wifi") {
        moveTo(3.5f, 9f); quadToRelative(8.5f, -7f, 17f, 0f); moveTo(6.5f, 12.3f); quadToRelative(5.5f, -4.5f, 11f, 0f)
        moveTo(9.4f, 15.5f); quadToRelative(2.6f, -2f, 5.2f, 0f); moveTo(12f, 18.8f); lineTo(12f, 18.9f)
    }
    val Link = icon("link") {
        moveTo(10f, 14f); lineTo(14f, 10f); moveTo(8.5f, 11.5f); lineTo(6.5f, 13.5f); arcToRelative(3.2f, 3.2f, 0f, false, false, 4.5f, 4.5f); lineTo(13f, 16f)
        moveTo(15.5f, 12.5f); lineTo(17.5f, 10.5f); arcToRelative(3.2f, 3.2f, 0f, false, false, -4.5f, -4.5f); lineTo(11f, 8f)
    }
    val Shield = icon("shield") {
        moveTo(12f, 3.5f); lineTo(19f, 6.5f); lineTo(19f, 11.5f); quadToRelative(0f, 6f, -7f, 9f); quadToRelative(-7f, -3f, -7f, -9f); lineTo(5f, 6.5f); close()
        moveTo(9f, 12f); lineTo(11.2f, 14.2f); lineTo(15.2f, 10.2f)
    }
    val Refresh = icon("refresh") {
        moveTo(19.5f, 12f); arcToRelative(7.5f, 7.5f, 0f, true, true, -2.2f, -5.3f); moveTo(19.5f, 4.8f); lineTo(19.5f, 9f); lineTo(15.3f, 9f)
    }
}

/** Short type label shown on a file badge. */
fun badgeLabel(kind: FileKind, name: String?): String {
    val ext = name?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && it.length <= 4 && it != name }?.uppercase()
    return ext ?: when (kind) {
        FileKind.IMAGE -> "IMG"; FileKind.VIDEO -> "VID"; FileKind.AUDIO -> "AUD"; FileKind.PDF -> "PDF"
        FileKind.DOCUMENT -> "DOC"; FileKind.SPREADSHEET -> "XLS"; FileKind.PRESENTATION -> "PPT"; FileKind.TEXT -> "TXT"
        FileKind.CODE -> "CODE"; FileKind.ARCHIVE -> "ZIP"; FileKind.APP -> "APK"; FileKind.CONTACT -> "VCF"
        FileKind.CALENDAR -> "ICS"; FileKind.EBOOK -> "BOOK"; FileKind.FONT -> "FONT"; FileKind.MODEL -> "3D"; FileKind.OTHER -> "FILE"
    }
}

fun kindColor(kind: FileKind): Color = when (kind) {
    FileKind.IMAGE -> Color(0xFF7AA2FF)
    FileKind.VIDEO -> Color(0xFFB794F6)
    FileKind.AUDIO -> Color(0xFFF687B3)
    FileKind.PDF -> Color(0xFFFF7A6B)
    FileKind.DOCUMENT -> Color(0xFF63B3ED)
    FileKind.SPREADSHEET -> Color(0xFF68D391)
    FileKind.PRESENTATION -> Color(0xFFF6AD55)
    FileKind.TEXT, FileKind.CODE -> Color(0xFFA0AEC0)
    FileKind.ARCHIVE -> Color(0xFFD69E2E)
    FileKind.APP -> Color(0xFF9AE6B4)
    FileKind.CONTACT, FileKind.CALENDAR -> Color(0xFF5EEAD4)
    FileKind.EBOOK -> Color(0xFFFBB6CE)
    FileKind.FONT, FileKind.MODEL, FileKind.OTHER -> Color(0xFFCBD5E0)
}

/** A document silhouette with a folded corner and a coloured type band ("PDF", "DOCX", ...). */
@Composable
fun FileBadge(kind: FileKind, name: String?, modifier: Modifier = Modifier, size: Dp = 72.dp) {
    val color = kindColor(kind)
    val label = badgeLabel(kind, name)
    val width = size * 0.8f
    // The label is part of the drawing, so it scales with the badge and ignores the font-size setting.
    val labelSize = with(LocalDensity.current) { (size * 0.15f).toSp() }
    Box(modifier.size(width, size)) {
        Canvas(Modifier.matchParentSize()) {
            val w = this.size.width
            val h = this.size.height
            val fold = w * 0.28f
            val r = w * 0.09f
            val page = Path().apply {
                moveTo(r, 0f); lineTo(w - fold, 0f); lineTo(w, fold); lineTo(w, h - r)
                quadraticTo(w, h, w - r, h); lineTo(r, h); quadraticTo(0f, h, 0f, h - r); lineTo(0f, r); quadraticTo(0f, 0f, r, 0f); close()
            }
            drawPath(page, Palette.PanelHigh)
            drawPath(page, Palette.Line, style = Stroke(width = 1.5f))
            val corner = Path().apply { moveTo(w - fold, 0f); lineTo(w - fold, fold * 0.75f); quadraticTo(w - fold, fold, w - fold * 0.75f, fold); lineTo(w, fold); close() }
            drawPath(corner, Palette.Line)
        }
        // A coloured tab sticking out of the page's left edge, with the type written on it.
        Box(
            Modifier
                .offset(x = -width * 0.06f, y = size * 0.55f)
                .size(width * 0.86f, size * 0.24f)
                .background(color, RoundedCornerShape(width * 0.09f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                color = Palette.Ink,
                fontWeight = FontWeight.Bold,
                fontSize = labelSize,
                lineHeight = labelSize,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

/**
 * A faint checkerboard behind an image that has transparent areas, the way image viewers show
 * transparency, so a sticker or a transparent PNG never looks like an empty tile.
 */
fun Modifier.transparencyGrid(enabled: Boolean): Modifier = if (!enabled) this else drawBehind {
    val cell = 8.dp.toPx()
    drawRect(CheckerDark)
    var row = 0
    var y = 0f
    while (y < size.height) {
        var x = if (row % 2 == 0) 0f else cell
        while (x < size.width) {
            drawRect(CheckerLight, topLeft = Offset(x, y), size = Size(minOf(cell, size.width - x), minOf(cell, size.height - y)))
            x += 2 * cell
        }
        y += cell
        row++
    }
}

private val CheckerDark = Color(0xFF1E2330)
private val CheckerLight = Color(0xFF2A3040)

/**
 * A stylised hand. [openness] 1 draws spread fingers, 0 a closed fist, and everything in between,
 * so the indicator follows the user's real hand as it closes.
 */
@Composable
fun HandGlyph(openness: Float, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val o = openness.coerceIn(0f, 1f)
        val palmW = w * 0.52f
        val palmH = h * 0.40f
        val palmLeft = (w - palmW) / 2f + w * 0.04f
        val palmTop = h * 0.50f
        val fingerW = palmW / 4.6f
        val gap = (palmW - fingerW * 4) / 3f
        val maxLen = h * 0.40f
        val minLen = h * 0.07f
        val lengths = floatArrayOf(0.92f, 1f, 0.95f, 0.78f)
        for (i in 0 until 4) {
            val len = minLen + (maxLen * lengths[i] - minLen) * o
            val x = palmLeft + i * (fingerW + gap)
            val spread = (i - 1.5f) * 6f * o
            rotate(spread, pivot = Offset(x + fingerW / 2f, palmTop + fingerW)) {
                drawRoundRect(color, topLeft = Offset(x, palmTop - len + fingerW * 0.6f), size = Size(fingerW, len + fingerW * 0.6f), cornerRadius = CornerRadius(fingerW / 2f, fingerW / 2f))
            }
        }
        drawRoundRect(color, topLeft = Offset(palmLeft - fingerW * 0.15f, palmTop), size = Size(palmW + fingerW * 0.3f, palmH), cornerRadius = CornerRadius(fingerW * 0.9f, fingerW * 0.9f))
        val thumbLen = h * (0.10f + 0.20f * o)
        // Positive degrees turn clockwise on screen, which swings the left-pointing thumb upwards.
        val angle = 30f + 22f * o
        rotate(angle, pivot = Offset(palmLeft, palmTop + palmH * 0.55f)) {
            drawRoundRect(color, topLeft = Offset(palmLeft - thumbLen, palmTop + palmH * 0.55f - fingerW / 2f), size = Size(thumbLen + fingerW * 0.5f, fingerW), cornerRadius = CornerRadius(fingerW / 2f, fingerW / 2f))
        }
    }
}

/** A thin ring; [progress] in 0..1, or null for a spinning indeterminate arc driven by [spin] degrees. */
@Composable
fun Ring(progress: Float?, color: Color, modifier: Modifier = Modifier, track: Color = Palette.Line, stroke: Dp = 6.dp, spin: Float = 0f) {
    Canvas(modifier) {
        val sw = stroke.toPx()
        val inset = sw / 2f
        val arcSize = Size(size.width - sw, size.height - sw)
        drawArc(track, 0f, 360f, false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(sw))
        if (progress == null) {
            drawArc(color, spin, 90f, false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(sw, cap = StrokeCap.Round))
        } else if (progress > 0f) {
            drawArc(color, -90f, 360f * progress.coerceIn(0f, 1f), false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(sw, cap = StrokeCap.Round))
        }
    }
}

/** Up to two initials, whole characters only (an emoji is one character, not half of one). */
fun initialsOf(name: String): String =
    name.split(' ', '-', '_').filter { it.isNotBlank() }.take(2)
        .joinToString("") { word -> String(Character.toChars(word.codePointAt(0))).uppercase() }
        .ifEmpty { "?" }

/** Round avatar with initials; colour is stable per device. */
@Composable
fun DeviceAvatar(name: String, deviceId: String, size: Dp, modifier: Modifier = Modifier, ring: Color? = null, dashed: Boolean = false) {
    val hues = listOf(Color(0xFF7AA2FF), Color(0xFFB794F6), Color(0xFF5EEAD4), Color(0xFFFFB86B), Color(0xFFF687B3), Color(0xFF68D391))
    val color = hues[Math.floorMod(deviceId.hashCode(), hues.size)]
    val initials = initialsOf(name)
    val textSize = with(LocalDensity.current) { (size * 0.30f).toSp() }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Box(Modifier.size(size * 0.82f).clip(CircleShape).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Text(initials, color = color, fontWeight = FontWeight.SemiBold, fontSize = textSize, lineHeight = textSize, maxLines = 1, softWrap = false)
        }
        if (ring != null) {
            Canvas(Modifier.matchParentSize()) {
                val sw = 2.dp.toPx()
                drawCircle(
                    ring, radius = this.size.minDimension / 2f - sw,
                    style = Stroke(sw, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null),
                )
            }
        }
    }
}
