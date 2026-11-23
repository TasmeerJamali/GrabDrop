package app.grabdrop.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.TransferState
import app.grabdrop.data.HistoryEntry
import app.grabdrop.storage.StageText
import app.grabdrop.ui.AppViewModel
import app.grabdrop.ui.components.Glyphs
import app.grabdrop.ui.explain
import app.grabdrop.ui.theme.Palette

@Composable
fun HistoryScreen(vm: AppViewModel) {
    val entries by vm.history.entries.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.back() }) { Icon(Glyphs.Back, contentDescription = "Back", tint = Palette.Text) }
            Text("History", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (entries.isNotEmpty()) TextButton(onClick = { confirmClear = true }) { Text("Clear", color = Palette.TextDim) }
        }
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(40.dp), contentAlignment = Alignment.Center) {
                Text("Nothing yet. Things you drop and catch show up here.", color = Palette.TextDim, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                items(entries, key = { it.id }) { e -> HistoryRow(e, onClick = { vm.openHistoryEntry(e) }) }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Palette.Panel,
            title = { Text("Clear history?") },
            text = { Text("Only the list is cleared. Files you received stay in your GrabDrop folders.", color = Palette.TextDim) },
            confirmButton = { Button(onClick = { vm.history.clear(); confirmClear = false }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun HistoryRow(e: HistoryEntry, onClick: () -> Unit) {
    val incoming = e.direction == Direction.INCOMING
    val color = if (incoming) Palette.Catch else Palette.Held
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(enabled = e.items.isNotEmpty(), onClick = onClick).padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(Glyphs.Back, contentDescription = if (incoming) "Received" else "Sent", tint = color, modifier = Modifier.size(18.dp).rotate(if (incoming) -90f else 90f))
        }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(e.label.ifBlank { "${e.itemCount} items" }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val time = DateUtils.getRelativeTimeSpanString(e.finishedAtMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            val status = when (e.state) {
                TransferState.COMPLETED -> ""
                TransferState.PARTIAL -> " · ${e.itemsDone} of ${e.itemCount}"
                else -> " · " + explain(e.reason).ifEmpty { e.state.name.lowercase() }
            }
            Text("${if (incoming) "From" else "To"} ${e.peerName} · $time$status", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(StageText.size(e.bytes), style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint)
    }
}
