package app.grabdrop.ui.screens

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.transfer.TextItem
import app.grabdrop.data.HistoryItem
import app.grabdrop.storage.StageText
import app.grabdrop.storage.Thumbnails
import app.grabdrop.ui.AppViewModel
import app.grabdrop.ui.Screen
import app.grabdrop.ui.components.FileBadge
import app.grabdrop.ui.components.Glyphs
import app.grabdrop.ui.components.transparencyGrid
import app.grabdrop.ui.theme.Mono
import app.grabdrop.ui.theme.Palette
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun ReceivedScreen(vm: AppViewModel, s: Screen.Received) {
    val context = LocalContext.current
    val items = remember(s) { mutableStateListOf<HistoryItem>().apply { addAll(s.items) } }
    var selected by rememberSaveable(s) { mutableIntStateOf(if (s.items.size == 1) 0 else -1) }
    var confirmDelete by remember { mutableStateOf<HistoryItem?>(null) }
    BackHandler(enabled = selected >= 0 && items.size > 1) { selected = -1 }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (selected >= 0 && items.size > 1) selected = -1 else vm.back() }) {
                Icon(Glyphs.Back, contentDescription = "Back", tint = Palette.Text)
            }
            Column(Modifier.weight(1f)) {
                val title = if (selected in items.indices) items[selected].name else s.title
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("From ${s.fromName} · saved in GrabDrop folders", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, maxLines = 1)
            }
        }
        if (items.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("Nothing left here.", color = Palette.TextDim)
            }
        } else if (selected !in items.indices) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp), modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(items, key = { _, it -> it.location }) { i, item -> Tile(item, onClick = { selected = i }) }
            }
        } else {
            val item = items[selected]
            Box(Modifier.weight(1f).fillMaxWidth()) { ItemViewer(item) }
            ActionRow(item, onDelete = { confirmDelete = item })
        }
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = Palette.Panel,
            title = { Text("Delete ${item.name}?") },
            text = { Text("It is removed from this phone. This can't be undone.", color = Palette.TextDim) },
            confirmButton = {
                Button(onClick = {
                    val ok = try {
                        context.contentResolver.delete(Uri.parse(item.location), null, null) > 0
                    } catch (e: Exception) {
                        false
                    }
                    if (ok) {
                        s.entryId?.let { vm.history.removeItem(it, item.location) }
                        val index = items.indexOf(item)
                        items.remove(item)
                        selected = when {
                            items.size == 1 -> 0
                            index >= 0 && items.size > 1 -> -1
                            else -> -1
                        }
                        if (items.isEmpty()) vm.back()
                    } else {
                        vm.say("Couldn't delete it. It may have been moved or deleted already.")
                    }
                    confirmDelete = null
                }, colors = ButtonDefaults.buttonColors(containerColor = Palette.Danger, contentColor = Palette.Ink)) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Tile(item: HistoryItem, onClick: () -> Unit) {
    val context = LocalContext.current
    val thumb by produceState<android.graphics.Bitmap?>(null, item.location) {
        value = if (item.text == null) Thumbnails.load(context, Uri.parse(item.location), item.mime, 360) else null
    }
    Column(Modifier.clip(RoundedCornerShape(18.dp)).background(Palette.Panel).clickable(onClick = onClick).padding(10.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Palette.PanelHigh), contentAlignment = Alignment.Center) {
            val b = thumb
            when {
                b != null -> Image(b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().transparencyGrid(b.hasAlpha()))
                item.text != null -> Text(StageText.previewText(item.text, 90), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp), maxLines = 5)
                else -> FileBadge(item.kind, item.name, size = 64.dp)
            }
        }
        Text(item.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(StageText.size(item.size), style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint)
    }
}

@Composable
private fun ItemViewer(item: HistoryItem) {
    val uri = remember(item.location) { Uri.parse(item.location) }
    when {
        item.text != null -> TextViewer(item.text, mono = item.kind == FileKind.CODE)
        item.kind == FileKind.IMAGE && item.mime != "image/svg+xml" -> ImageViewer(uri, item)
        item.kind == FileKind.VIDEO -> VideoViewer(uri, item)
        item.kind == FileKind.AUDIO -> AudioViewer(uri, item)
        item.kind == FileKind.PDF -> PdfViewer(uri, item)
        MimeTypes.isTextual(item.mime) || item.kind in setOf(FileKind.TEXT, FileKind.CODE, FileKind.CONTACT, FileKind.CALENDAR) -> TextFromUri(uri, item)
        else -> FileCard(item, null)
    }
}

@Composable
private fun ImageViewer(uri: Uri, item: HistoryItem) {
    val context = LocalContext.current
    val state by produceState<Result<android.graphics.Bitmap?>?>(null, uri) {
        value = withContext(Dispatchers.IO) { runCatching { Thumbnails.image(context, uri, 2560) } }
    }
    val bitmap = state?.getOrNull()
    when {
        state == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Palette.Accent) }
        bitmap == null -> FileCard(item, "This image format can't be shown here. Try Open with.")
        else -> {
            var scale by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 6f)
                            offset = if (scale == 1f) Offset.Zero else offset + pan
                        }
                    }
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale = if (scale > 1f) 1f else 2.5f; offset = Offset.Zero }) }
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
                contentAlignment = Alignment.Center,
            ) {
                // Sized to the picture itself, so the transparency grid covers the image and nothing else.
                Image(
                    bitmap.asImageBitmap(), contentDescription = item.name, contentScale = ContentScale.Fit,
                    modifier = Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)).transparencyGrid(bitmap.hasAlpha()),
                )
            }
        }
    }
}

@Composable
private fun VideoViewer(uri: Uri, item: HistoryItem) {
    var failed by remember(uri) { mutableStateOf(false) }
    if (failed) {
        FileCard(item, "This video can't be played here. Try Open with.")
        return
    }
    var view by remember { mutableStateOf<VideoView?>(null) }
    AndroidView(
        modifier = Modifier.fillMaxSize().background(Palette.Ink),
        factory = { ctx ->
            VideoView(ctx).apply {
                val controller = MediaController(ctx)
                controller.setAnchorView(this)
                setMediaController(controller)
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                setOnPreparedListener { it.isLooping = false; start() }
                setVideoURI(uri)
                view = this
            }
        },
    )
    DisposableEffect(uri) { onDispose { view?.stopPlayback() } }
}

@Composable
private fun AudioViewer(uri: Uri, item: HistoryItem) {
    val context = LocalContext.current
    var player by remember(uri) { mutableStateOf<MediaPlayer?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    val art by produceState<android.graphics.Bitmap?>(null, uri) { value = Thumbnails.load(context, uri, item.mime, 600) }
    DisposableEffect(uri) {
        val mp = MediaPlayer()
        try {
            mp.setDataSource(context, uri)
            mp.setOnPreparedListener { duration = it.duration.coerceAtLeast(0); player = it }
            mp.setOnCompletionListener { playing = false; position = 0 }
            mp.setOnErrorListener { _, _, _ -> failed = true; true }
            mp.prepareAsync()
        } catch (e: Exception) {
            failed = true
        }
        onDispose {
            try {
                mp.release()
            } catch (e: Exception) {
                // Released already.
            }
            player = null
        }
    }
    LaunchedEffect(playing, player) {
        while (playing) {
            player?.let { position = it.currentPosition }
            delay(250)
        }
    }
    if (failed) {
        FileCard(item, "This audio format can't be played here. Try Open with.")
        return
    }
    Column(Modifier.fillMaxSize().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(220.dp).clip(RoundedCornerShape(28.dp)).background(Palette.PanelHigh), contentAlignment = Alignment.Center) {
            val a = art
            if (a != null) Image(a.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else FileBadge(FileKind.AUDIO, item.name, size = 96.dp)
        }
        Spacer(Modifier.height(24.dp))
        Text(item.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(16.dp))
        Slider(
            value = if (duration > 0) position.toFloat() / duration else 0f,
            onValueChange = { f -> player?.let { p -> val target = (f * duration).toInt(); p.seekTo(target); position = target } },
            enabled = player != null && duration > 0,
            colors = SliderDefaults.colors(thumbColor = Palette.Catch, activeTrackColor = Palette.Catch),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(clock(position), style = MaterialTheme.typography.labelSmall, color = Palette.TextDim)
            Spacer(Modifier.weight(1f))
            Text(clock(duration), style = MaterialTheme.typography.labelSmall, color = Palette.TextDim)
        }
        Spacer(Modifier.height(12.dp))
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(if (player != null) Palette.Catch else Palette.Line).clickable(enabled = player != null) {
                val p = player ?: return@clickable
                if (p.isPlaying) { p.pause(); playing = false } else { p.start(); playing = true }
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (playing) Glyphs.Pause else Glyphs.Play, contentDescription = if (playing) "Pause" else "Play", tint = Palette.Ink)
        }
    }
}

private fun clock(ms: Int): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun PdfViewer(uri: Uri, item: HistoryItem) {
    val context = LocalContext.current
    val pages by produceState(-1, uri) { value = withContext(Dispatchers.IO) { Thumbnails.pdfPageCount(context, uri) } }
    when {
        pages < 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Palette.Accent) }
        pages == 0 -> FileCard(item, "This PDF is protected or damaged, so it can't be shown here. Try Open with.")
        else -> BoxWithConstraints(Modifier.fillMaxSize()) {
            val widthPx = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceAtMost(1600)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(pages) { index ->
                    val page by produceState<android.graphics.Bitmap?>(null, uri, index) {
                        value = withContext(Dispatchers.IO) {
                            try {
                                Thumbnails.pdfPage(context, uri, index, widthPx)
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                    val b = page
                    if (b != null) Image(b.asImageBitmap(), contentDescription = "Page ${index + 1}", modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)))
                    else Box(Modifier.fillMaxWidth().aspectRatio(0.707f).clip(RoundedCornerShape(6.dp)).background(Palette.Panel), contentAlignment = Alignment.Center) {
                        Text("Page ${index + 1}", color = Palette.TextFaint)
                    }
                }
            }
        }
    }
}

@Composable
private fun TextFromUri(uri: Uri, item: HistoryItem) {
    val context = LocalContext.current
    val text by produceState<String?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openInputStream(uri)?.use { readText(it, MAX_TEXT_BYTES) }
            } catch (e: Exception) {
                null
            }
        }
    }
    val t = text
    if (t == null) FileCard(item, null) else TextViewer(t, mono = item.kind == FileKind.CODE || item.kind == FileKind.CONTACT || item.kind == FileKind.CALENDAR)
}

/** Reads at most [limit] bytes as text, honouring a UTF-8 or UTF-16 byte order mark. */
private fun readText(input: InputStream, limit: Int): String {
    val buf = ByteArray(limit)
    var n = 0
    while (n < limit) {
        val r = input.read(buf, n, limit - n)
        if (r < 0) break
        n += r
    }
    val truncated = n == limit && input.read() >= 0
    val text = when {
        n >= 2 && buf[0] == 0xff.toByte() && buf[1] == 0xfe.toByte() -> String(buf, 2, n - 2, Charsets.UTF_16LE)
        n >= 2 && buf[0] == 0xfe.toByte() && buf[1] == 0xff.toByte() -> String(buf, 2, n - 2, Charsets.UTF_16BE)
        n >= 3 && buf[0] == 0xef.toByte() && buf[1] == 0xbb.toByte() && buf[2] == 0xbf.toByte() -> String(buf, 3, n - 3, Charsets.UTF_8)
        else -> String(buf, 0, n, Charsets.UTF_8)
    }
    return if (truncated) text + "\n\n… (only the first ${limit / 1024} KB are shown)" else text
}

@Composable
private fun TextViewer(text: String, mono: Boolean) {
    val context = LocalContext.current
    if (TextItem.looksLikeLink(text)) {
        Column(Modifier.fillMaxSize().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(Palette.Accent.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                Icon(Glyphs.Link, contentDescription = null, tint = Palette.Accent, modifier = Modifier.size(32.dp))
            }
            Spacer(Modifier.height(18.dp))
            SelectionContainer { Text(text.trim(), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
            Spacer(Modifier.height(18.dp))
            Button(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: ActivityNotFoundException) {
                    // No browser; the link can still be copied.
                }
            }) { Text("Open link") }
        }
        return
    }
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).let { if (mono) it.horizontalScroll(rememberScrollState()) else it }.padding(20.dp)) {
        SelectionContainer {
            Text(text, style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = Mono) else MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun FileCard(item: HistoryItem, note: String?) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        FileBadge(item.kind, item.name, size = 120.dp)
        Spacer(Modifier.height(20.dp))
        Text(item.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        Text("${item.kind.label} · ${StageText.size(item.size)}", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
        Spacer(Modifier.height(14.dp))
        Text(note ?: "Saved to this phone. Open it with any app that handles this kind of file.", style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ActionRow(item: HistoryItem, onDelete: () -> Unit) {
    val context = LocalContext.current
    val uri = remember(item.location) { Uri.parse(item.location) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        Action(Glyphs.OpenExternal, "Open with") { openWith(context, uri, item) }
        Action(Glyphs.Share, "Share") { share(context, uri, item) }
        if (item.text != null) {
            Action(Glyphs.Copy, "Copy") {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("GrabDrop", item.text))
            }
        }
        Action(Glyphs.Trash, "Delete", tint = Palette.Danger, onClick = onDelete)
    }
}

@Composable
private fun Action(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tint: androidx.compose.ui.graphics.Color = Palette.Text, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(Palette.Panel).border(1.dp, Palette.Line, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = Palette.TextDim, modifier = Modifier.padding(top = 4.dp))
    }
}

private fun openWith(context: Context, uri: Uri, item: HistoryItem) {
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, item.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, "Open ${item.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        // The chooser always exists; nothing to do.
    }
}

private fun share(context: Context, uri: Uri, item: HistoryItem) {
    val intent = Intent(Intent.ACTION_SEND)
    if (item.text != null) {
        intent.type = "text/plain"
        intent.putExtra(Intent.EXTRA_TEXT, item.text)
    } else {
        intent.type = item.mime
        intent.putExtra(Intent.EXTRA_STREAM, uri)
        intent.clipData = ClipData.newRawUri(item.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share ${item.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private const val MAX_TEXT_BYTES = 512 * 1024
