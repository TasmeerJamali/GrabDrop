package app.grabdrop.data

import android.content.Context
import android.util.AtomicFile
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.json.Json
import app.grabdrop.core.json.JsonException
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.node.TransferView
import app.grabdrop.core.trust.PairedDevice
import app.grabdrop.core.trust.TrustStore
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private fun AtomicFile.readText(): String? = try {
    String(readFully(), Charsets.UTF_8)
} catch (e: FileNotFoundException) {
    null
}

private fun AtomicFile.writeText(text: String) {
    val out = startWrite()
    try {
        out.write(text.toByteArray(Charsets.UTF_8))
        finishWrite(out)
    } catch (e: IOException) {
        failWrite(out)
        throw e
    }
}

/** Paired devices, saved atomically so a crash mid-write can never corrupt them. */
class TrustFile(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "trust.json"))
    private val _version = MutableStateFlow(0)

    /** Bumps whenever the paired list changes, so the UI can refresh. */
    val version: StateFlow<Int> = _version.asStateFlow()

    fun load(): TrustStore {
        val initial = file.readText()?.let { TrustStore.decode(it) } ?: emptyList()
        return TrustStore(initial) { list -> save(list) }
    }

    @Synchronized
    private fun save(list: List<PairedDevice>) {
        try {
            file.writeText(TrustStore.encode(list))
        } catch (e: IOException) {
            // Keep running with the in-memory list; the next change retries the write.
        }
        _version.update { it + 1 }
    }
}

data class HistoryItem(
    val name: String,
    val mime: String,
    val kind: FileKind,
    val size: Long,
    val location: String,
    val text: String?,
)

data class HistoryEntry(
    val id: String,
    val direction: Direction,
    val peerName: String,
    val peerId: String,
    val label: String,
    val itemCount: Int,
    val itemsDone: Int,
    val state: TransferState,
    val reason: String?,
    val finishedAtMs: Long,
    val bytes: Long,
    val items: List<HistoryItem>,
) {
    companion object {
        fun from(t: TransferView, finishedAtWallMs: Long) = HistoryEntry(
            id = t.transferId,
            direction = t.direction,
            peerName = t.peer.name,
            peerId = t.peer.deviceId,
            label = t.label,
            itemCount = t.itemCount,
            itemsDone = t.itemsDone,
            state = t.state,
            reason = t.reason,
            finishedAtMs = finishedAtWallMs,
            bytes = t.bytesDone,
            items = t.received.sortedBy { it.index }.map { HistoryItem(it.displayName, it.mime, it.kind, it.size, it.location, it.text) },
        )
    }
}

/** What was sent and received, newest first. */
class History(context: Context, private val scope: CoroutineScope) {
    private val file = AtomicFile(File(context.filesDir, "history.json"))
    private val _entries = MutableStateFlow(load())
    val entries: StateFlow<List<HistoryEntry>> = _entries.asStateFlow()

    fun add(entry: HistoryEntry) {
        _entries.update { list -> (listOf(entry) + list.filter { it.id != entry.id }).take(MAX_ENTRIES) }
        persist()
    }

    fun remove(id: String) {
        _entries.update { list -> list.filter { it.id != id } }
        persist()
    }

    /** Drops one saved item from an entry, e.g. after the user deleted the file. */
    fun removeItem(entryId: String, location: String) {
        _entries.update { list ->
            list.map { e -> if (e.id == entryId) e.copy(items = e.items.filter { it.location != location }) else e }
        }
        persist()
    }

    fun clear() {
        _entries.value = emptyList()
        persist()
    }

    fun get(id: String): HistoryEntry? = _entries.value.firstOrNull { it.id == id }

    private fun persist() {
        val snapshot = _entries.value
        scope.launch(Dispatchers.IO) {
            synchronized(file) {
                try {
                    file.writeText(encode(snapshot))
                } catch (e: IOException) {
                    // History is a convenience; losing a write is not worth crashing over.
                }
            }
        }
    }

    private fun load(): List<HistoryEntry> = file.readText()?.let { decode(it) } ?: emptyList()

    companion object {
        const val MAX_ENTRIES = 200

        fun encode(entries: List<HistoryEntry>): String = Json.stringify(
            entries.map { e ->
                mapOf(
                    "id" to e.id, "dir" to e.direction.name, "peer" to e.peerName, "peerId" to e.peerId,
                    "label" to e.label, "count" to e.itemCount, "done" to e.itemsDone, "state" to e.state.name,
                    "reason" to e.reason, "at" to e.finishedAtMs, "bytes" to e.bytes,
                    "items" to e.items.map {
                        mapOf("name" to it.name, "mime" to it.mime, "kind" to it.kind.wire, "size" to it.size, "loc" to it.location, "text" to it.text)
                    },
                )
            },
        )

        fun decode(text: String): List<HistoryEntry> {
            val list = try {
                Json.parse(text) as? List<*>
            } catch (e: JsonException) {
                null
            } ?: return emptyList()
            return list.mapNotNull { raw ->
                try {
                    @Suppress("UNCHECKED_CAST")
                    val o = app.grabdrop.core.json.JsonObject(raw as Map<String, Any?>)
                    HistoryEntry(
                        id = o.string("id"),
                        direction = Direction.valueOf(o.string("dir")),
                        peerName = o.string("peer"),
                        peerId = o.string("peerId"),
                        label = o.string("label"),
                        itemCount = o.int("count"),
                        itemsDone = o.int("done"),
                        state = TransferState.valueOf(o.string("state")),
                        reason = o.optString("reason"),
                        finishedAtMs = o.long("at"),
                        bytes = o.long("bytes"),
                        items = o.objList("items").map {
                            HistoryItem(
                                it.string("name"), it.string("mime"), FileKind.fromWire(it.string("kind")) ?: FileKind.OTHER,
                                it.long("size"), it.string("loc"), it.optString("text"),
                            )
                        },
                    )
                } catch (e: Exception) {
                    null // skip one corrupt entry rather than losing the history
                }
            }
        }
    }
}
