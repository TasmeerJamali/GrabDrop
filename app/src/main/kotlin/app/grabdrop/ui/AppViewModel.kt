package app.grabdrop.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.grabdrop.BuildConfig
import app.grabdrop.beam.BeamCatcher
import app.grabdrop.beam.BeamShrink
import app.grabdrop.beam.DebugBeam
import app.grabdrop.beam.ChimeSpeaker
import app.grabdrop.beam.FlipSensor
import app.grabdrop.camera.HandGesture
import app.grabdrop.camera.HandTracker
import app.grabdrop.core.beam.Beam
import app.grabdrop.core.beam.BeamBundle
import app.grabdrop.core.beam.BeamItem
import app.grabdrop.core.beam.BeamKeys
import app.grabdrop.core.beam.BeamSeal
import app.grabdrop.core.beam.Chime
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.gesture.GestureEvent
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.node.CatchEvidence
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.IncomingOfferState
import app.grabdrop.core.node.NodeEvent
import app.grabdrop.core.node.OutgoingState
import app.grabdrop.core.node.PeerInfo
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.node.TransferView
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.protocol.Reasons
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.transfer.TextItem
import app.grabdrop.data.HistoryEntry
import app.grabdrop.data.HistoryItem
import app.grabdrop.graph
import app.grabdrop.storage.ItemSources
import app.grabdrop.storage.MediaStoreSink
import app.grabdrop.storage.StageText
import app.grabdrop.storage.StagedItem
import app.grabdrop.storage.Thumbnails
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the user has picked to grab. */
data class Stage(
    val items: List<StagedItem>,
    val label: String,
    val kinds: List<FileKind>,
    val totalBytes: Long,
    val preview: Bitmap?,
    val primary: StagedItem,
) {
    val text: String? get() = if (items.size == 1) (primary.item as? TextItem)?.text else null
}

sealed class Screen {
    object Home : Screen()
    object History : Screen()
    object Settings : Screen()
    object Licenses : Screen()
    data class Received(val title: String, val fromName: String, val items: List<HistoryItem>, val entryId: String?) : Screen()

    /** This phone's screen beams [item] by light (no network at all). */
    class BeamOut(
        val label: String,
        val size: Long,
        val blob: ByteArray,
        val sources: List<StagedItem>,
        val stream: Int,
        /** What the items weigh as they are; more than [size] when photos were made smaller to beam. */
        val originalSize: Long = size,
        /** Sealed for whichever phone answers with its key; null for a beam any camera can read. */
        val sealed: BeamSeal.Sealed? = null,
        /** The original photos were asked for (not made smaller). */
        val original: Boolean = false,
        /** Turned face down over the other phone: its key is read by light first. */
        val poured: Boolean = false,
    ) : Screen() {
        val shrunk: Boolean get() = originalSize > size

        /** A sealed beam's keys heard and key record, kept while its screen is rebuilt. */
        val session = app.grabdrop.beam.BeamOutSession()
    }

    /** This phone's camera catches a beam: the back one, or the front one when a beam was held over it. */
    data class BeamIn(val front: Boolean = false) : Screen()
}

fun OutgoingState?.isActive(): Boolean = this == OutgoingState.BROADCASTING || this == OutgoingState.CLAIMED || this == OutgoingState.TRANSFERRING

enum class GestureAction { GRAB, CATCH, PUT_BACK_AFTER_GRACE, NONE }

/** How long a hand opening over this phone waits before putting a held item back (see putBackAfterGrace). */
const val PUT_BACK_GRACE_MS = 600L

/** [input] whole if it holds at most [limit] bytes (sized up front when [expected] is known); null if more. */
private fun readAtMost(input: java.io.InputStream, limit: Long, expected: Long): ByteArray? {
    val out = java.io.ByteArrayOutputStream(if (expected in 1..limit) expected.toInt() else 64 * 1024)
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        total += n
        if (total > limit) return null
        out.write(buf, 0, n)
    }
}

/** Who a beam came from, as History shows it: there is no device to name, only light. */
const val BEAM_PEER = "A beam (no network)"

/** A beam read and packed (and sealed, unless it may go open), ready for the beaming screen. */
private class PackedBeam(val size: Long, val blob: ByteArray, val originalSize: Long, val sealed: BeamSeal.Sealed?)

/** After a quiet "caught it" has played: how long the beaming phone has to stop beaming, as a sign it heard it. */
private const val QUIET_CAUGHT_CHECK_MS = 1_800L

/** How long a catching phone keeps its one-time key for sealed beams. */
private const val CATCH_KEYS_MS = 10 * 60_000L

/** How long a beam caught and saved whole is remembered, so the same beam seen again is not saved twice. */
private const val CAUGHT_MEMORY_MS = 10 * 60_000L

/**
 * Whether turning the phone face down should start beaming automatically (the pour). Only when offline
 * on Home with something staged and no active network transfer in flight — on Wi-Fi, setting a phone
 * face down on a desk or holding it overhead must never cancel a Wi-Fi grab or launch a strobe beam.
 */
fun canAutoPour(onHome: Boolean, somethingStaged: Boolean, running: Boolean, onLocalNetwork: Boolean, outgoing: OutgoingState?): Boolean =
    onHome && somethingStaged && running && !onLocalNetwork && outgoing != OutgoingState.CLAIMED && outgoing != OutgoingState.TRANSFERRING

/**
 * What a recognised gesture means right now. Catching an offer always beats putting back this
 * phone's own item, and a grab needs something staged, nothing already on offer and the home screen.
 */
fun routeGesture(event: GestureEvent, offerWaiting: Boolean, outgoing: OutgoingState?, somethingStaged: Boolean, onHome: Boolean): GestureAction =
    when (event) {
        GestureEvent.Grab -> if (!offerWaiting && somethingStaged && !outgoing.isActive() && onHome) GestureAction.GRAB else GestureAction.NONE
        GestureEvent.Release -> when {
            offerWaiting -> GestureAction.CATCH
            outgoing == OutgoingState.BROADCASTING -> GestureAction.PUT_BACK_AFTER_GRACE
            else -> GestureAction.NONE
        }
    }

/** Plain-language explanations of protocol reason codes. */
fun explain(reason: String?): String = when (reason) {
    null -> ""
    Reasons.EXPIRED -> "Nobody caught it in time"
    Reasons.CLAIMED -> "Caught by another phone"
    Reasons.CANCELLED, Reasons.USER -> "Cancelled"
    Reasons.REPLACED -> "Replaced by a newer grab"
    Reasons.IGNORED -> "Not now"
    Reasons.STORAGE_FULL -> "Not enough free space"
    Reasons.CONNECTION_LOST -> "The connection dropped"
    Reasons.TIMEOUT -> "The other phone stopped responding"
    Reasons.NOT_PAIRED -> "That phone isn't paired with this one"
    Reasons.RECEIVING_OFF -> "That phone has receiving turned off"
    Reasons.BUSY -> "That phone is busy"
    Reasons.CHECKSUM, Reasons.SIZE_MISMATCH -> "A file arrived damaged and was thrown away"
    Reasons.SOME_FAILED -> "Some items didn't make it"
    Reasons.WRITE_FAILED -> "The file couldn't be saved"
    Reasons.SOURCE_ERROR -> "A file couldn't be read"
    Reasons.VERSION -> "Update GrabDrop on both phones"
    Reasons.IDENTITY -> "The security check failed"
    Reasons.PROTOCOL -> "The other phone sent something unexpected"
    Reasons.COMPLETED -> "Already delivered"
    Reasons.UNKNOWN_OFFER -> "That item isn't available any more"
    else -> reason.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

class AppViewModel(private val app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val controller = graph.controller
    val settings = graph.settings
    val history = graph.history
    val hands = HandTracker(app)
    private val haptics = Haptics(app)

    private val _stage = MutableStateFlow<Stage?>(null)
    val stage: StateFlow<Stage?> = _stage.asStateFlow()

    private val _screen = MutableStateFlow<Screen>(Screen.Home)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _preparing = MutableStateFlow(false)
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    /** Whether the front camera should be watching for gestures right now. */
    /** Why the front camera is on: for hands (and beams), only for beams (no network, nothing staged), or not at all. */
    private val cameraUse: StateFlow<Pair<Boolean, Boolean>> = combine(_stage, controller.ui, _screen, settings.beamWatch) { stage, ui, screen, beamWatch ->
        val out = ui.snapshot.outgoing?.state
        val incoming = ui.snapshot.incomingOffers.any { it.state == IncomingOfferState.ARMED }
        // Beaming uses the screen and a camera: the hand camera steps aside meanwhile.
        val beaming = screen is Screen.BeamOut || screen is Screen.BeamIn
        val forHands = incoming || out == OutgoingState.BROADCASTING || (screen == Screen.Home && stage != null && !out.isActive())
        // With no network, a beam is the only way anything arrives: the camera watches for one held over
        // this phone (Home says so), and catches it by itself.
        val watchForBeams = beamWatch && screen == Screen.Home && stage == null && ui.running && !ui.network.onLocalNetwork
        (!beaming && (forHands || watchForBeams)) to (!beaming && watchForBeams && !forHands)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false to false)

    /** Whether the front camera should be on right now (for gestures, or watching for a beam). */
    val cameraWanted: StateFlow<Boolean> = cameraUse.map { it.first }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The pour: turned face down with something staged, this phone beams it. */
    private val flip = FlipSensor(app)

    init {
        viewModelScope.launch { hands.events.collect { onGesture(it) } }
        // Only watching for a beam: the cheap colour look, not the hand model (a phone left open saves its battery).
        viewModelScope.launch { cameraUse.collect { hands.beamOnly = it.second } }
        // A beam held over this phone, while it has nothing of its own staged (it is the one receiving).
        viewModelScope.launch { hands.beams.collect { if (_screen.value == Screen.Home && _stage.value == null) beamIn(front = true) } }
        viewModelScope.launch {
            combine(_screen, _stage, controller.ui) { screen, stage, ui ->
                canAutoPour(screen == Screen.Home, stage != null, ui.running, ui.network.onLocalNetwork, ui.snapshot.outgoing?.state)
            }.collect { pourable ->
                if (pourable) flip.start() else flip.stop()
            }
        }
        viewModelScope.launch {
            flip.faceDown.collect { down ->
                val ui = controller.ui.value
                if (down && canAutoPour(_screen.value == Screen.Home, _stage.value != null, ui.running, ui.network.onLocalNetwork, ui.snapshot.outgoing?.state)) {
                    beamOut(poured = true)
                }
            }
        }
        viewModelScope.launch { settings.sensitivity.collect { hands.setMinHandSize(it.minHandSize) } }
        viewModelScope.launch { settings.haptics.collect { haptics.enabled = it } }
        viewModelScope.launch { settings.handDebug.collect { hands.debug = it } }
        viewModelScope.launch { controller.events.collect { onNodeEvent(it) } }
    }

    override fun onCleared() {
        flip.stop()
        hands.close()
        super.onCleared()
    }

    fun say(message: String) {
        _messages.tryEmit(message)
    }

    // ---------------------------------------------------------------- staging

    fun stageUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _preparing.value = true
            try {
                val items = ItemSources.fromUris(app, uris)
                when {
                    items.isEmpty() -> say("That couldn't be opened")
                    else -> {
                        if (items.size < uris.distinct().size) say("${uris.distinct().size - items.size} item(s) couldn't be opened and were left out")
                        setStage(items)
                    }
                }
            } finally {
                _preparing.value = false
            }
        }
    }

    fun stageText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        viewModelScope.launch { setStage(listOf(ItemSources.fromText(t))) }
    }

    fun stageCapture(file: File) {
        if (!file.exists() || file.length() == 0L) {
            file.delete()
            return
        }
        viewModelScope.launch { setStage(listOf(ItemSources.fromFile(file, "image/jpeg"))) }
    }

    /**
     * Debug builds only (end-to-end tests): plays pictures of a hand in place of the camera.
     * [spec] is "open.jpg:800,fist.jpg:800": each file in [dir], shown for that many milliseconds.
     */
    fun playDebugHandFrames(dir: File, spec: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val frames = spec.split(',').mapNotNull { part ->
                val name = part.substringBefore(':').trim()
                val ms = part.substringAfter(':', "").trim().toLongOrNull() ?: return@mapNotNull null
                val picture = android.graphics.BitmapFactory.decodeFile(File(dir, name).path) ?: return@mapNotNull null
                HandTracker.asCameraFrame(picture) to ms
            }
            val played = hands.playFrames(frames)
            android.util.Log.i("GrabDrop", "debug hand frames: ${frames.size} of ${spec.split(',').size} loaded, played=$played")
        }
    }

    fun stageFiles(files: List<File>) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            val items = files.map { f -> ItemSources.fromFile(f, MimeTypes.mimeForName(f.name) ?: MimeTypes.OCTET_STREAM) }
            setStage(items)
        }
    }

    fun clearStage() {
        _stage.value = null
    }

    private suspend fun setStage(items: List<StagedItem>) {
        val previewable = items.firstOrNull { it.previewUri != null && (it.kind == FileKind.IMAGE || it.kind == FileKind.VIDEO || it.kind == FileKind.PDF) }
        val primary = previewable ?: items.first()
        val preview = previewable?.let { Thumbnails.load(app, it.previewUri!!, it.previewMime, 900) }
        val total = if (items.any { it.size < 0 }) -1L else items.sumOf { it.size }
        controller.ui.value.snapshot.outgoing?.let { if (!it.state.isActive()) controller.dismissOutgoing(it.offerId) }
        _stage.value = Stage(items, StageText.label(items), items.map { it.kind }.distinct(), total, preview, primary)
        // Whatever screen GrabDrop was on (say, what was just caught, when something is shared to it
        // from another app), the staged item is on the home screen, the only place a grab works.
        _screen.value = Screen.Home
    }

    // ---------------------------------------------------------------- grab and drop

    /** The grab, by hand ([hand] and [look]: what the camera measured of it) or by the button. */
    fun grab(hand: HandPrint? = null, look: HandLook? = null) {
        val s = _stage.value ?: return
        val ui = controller.ui.value
        if (!ui.running) {
            say("GrabDrop is still starting. Try again in a second.")
            return
        }
        if (ui.snapshot.outgoing?.state.isActive()) return
        val thumb = s.preview?.let { Thumbnails.offerJpeg(it) }
        val offerId = controller.grab(s.items.map { it.item }, s.label, s.kinds, thumb, hand, look) ?: return
        grabbed = offerId to s
        haptics.grab()
    }

    /** The offer last grabbed and the stage it carried, so a finished delivery clears exactly that stage. */
    private var grabbed: Pair<String, Stage>? = null

    /** Opening the hand over this phone again, or the button: the item goes back. */
    fun putBack() {
        val out = controller.ui.value.snapshot.outgoing ?: return
        if (out.state == OutgoingState.BROADCASTING) {
            controller.cancelOffer(out.offerId)
            haptics.tick()
        }
    }

    fun catchOffer(localId: String) {
        if (controller.claim(localId)) haptics.drop()
    }

    fun ignoreOffer(localId: String) = controller.ignore(localId)
    fun cancelTransfer(id: String) = controller.cancelTransfer(id)

    fun retry(id: String) {
        if (!controller.retry(id)) say("That transfer can't be resumed any more")
    }

    private fun onGesture(g: HandGesture) {
        val snap = controller.ui.value.snapshot
        val action = routeGesture(
            event = g.event,
            offerWaiting = snap.incomingOffers.any { it.state == IncomingOfferState.ARMED },
            outgoing = snap.outgoing?.state,
            somethingStaged = _stage.value != null,
            onHome = _screen.value == Screen.Home,
        )
        when (action) {
            GestureAction.GRAB -> grab(g.sighting.print, g.sighting.look)
            GestureAction.CATCH -> {
                if (BuildConfig.DEBUG) {
                    // Debug builds: how far the catching hand is from the grabbing one, for tuning on real hands.
                    val held = snap.incomingOffers.lastOrNull { it.state == IncomingOfferState.ARMED }
                    val d = held?.hand?.let { h -> g.sighting.print?.let { "%.3f".format(h.distanceTo(it)) } } ?: "n/a"
                    val l = held?.look?.let { h -> g.sighting.look?.let { "%.3f".format(h.distanceTo(it)) } } ?: "n/a"
                    android.util.Log.d("GrabDropHands", "catch: print distance=$d look distance=$l reach=${g.sighting.reach}")
                }
                if (controller.claimLatest(CatchEvidence(g.sighting.print, g.sighting.reach, g.sighting.look))) haptics.drop()
            }
            GestureAction.PUT_BACK_AFTER_GRACE -> putBackAfterGrace(snap.outgoing?.offerId ?: return)
            GestureAction.NONE -> Unit
        }
    }

    /**
     * Opening the hand over this phone puts the held item back, but only after a short grace
     * period: with two phones side by side, this camera can also see the hand open over the other
     * phone, whose catch is then already on its way and must win.
     */
    private fun putBackAfterGrace(offerId: String) {
        viewModelScope.launch {
            delay(PUT_BACK_GRACE_MS)
            val out = controller.ui.value.snapshot.outgoing
            if (out != null && out.offerId == offerId && out.state == OutgoingState.BROADCASTING) putBack()
        }
    }

    // ---------------------------------------------------------------- devices

    fun pair(deviceId: String) {
        if (!controller.pair(deviceId)) say("Couldn't reach that phone. Make sure GrabDrop is open on it.")
    }

    fun answerPairing(sessionId: String, accept: Boolean) = controller.answerPairing(sessionId, accept)

    fun addByAddress(host: String, port: Int, done: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                val info = controller.addByAddress(host, port)
                say("Found ${info.name}." + if (!info.paired) " Pair with it to send." else "")
                done(true)
            } catch (e: Exception) {
                say("No GrabDrop phone answered at $host:$port")
                done(false)
            }
        }
    }

    // ---------------------------------------------------------------- navigation

    fun open(screen: Screen) {
        _screen.value = screen
    }

    fun back(): Boolean {
        val current = _screen.value
        if (current == Screen.Home) return false
        if (current is Screen.BeamIn) {
            beamCatcher = null
            ChimeSpeaker.cancelPending()
        }
        // The licenses page is opened from Settings, so back returns there.
        _screen.value = if (current == Screen.Licenses) Screen.Settings else Screen.Home
        return true
    }

    // ---------------------------------------------------------------- beaming (no network at all)

    /**
     * What the camera has caught so far. Kept here, not in the screen, so turning the phone while aiming
     * (the screen is rebuilt) loses nothing; dropped when the screen is left.
     */
    var beamCatcher: BeamCatcher? = null
        private set

    /**
     * Beams everything staged by light, in one beam: this screen into the other phone's camera. A grab still
     * held for the network is withdrawn first, so no phone that comes online later receives it twice.
     */
    fun beamOut(original: Boolean = false, private: Boolean = settings.privateBeams.value, poured: Boolean = false) {
        val s = _stage.value ?: return
        val items = s.items
        // A text snippet beams as one, so the other phone shows it as text (a link it can open).
        val mimes = items.map { if (it.item.isText) BeamItem.SNIPPET_MIME else it.item.mime }
        val room = Beam.MAX_BYTES - BeamBundle.overhead(items.map { it.item.name }.zip(mimes)) - (if (private) BeamSeal.OVERHEAD else 0)
        val limit = "at most ${Beam.MAX_BYTES / 1_000_000} MB in one beam"
        // Photos are made smaller unless the original is asked for, so only what cannot shrink counts here.
        val counted = items.filter { original || !it.item.mime.startsWith("image/") }
        if (items.size > BeamBundle.MAX_ITEMS || counted.sumOf { maxOf(0L, it.item.size) } > room) {
            say("That is too large to beam ($limit)")
            return
        }
        viewModelScope.launch {
            // The stream id lives here, so a turned phone carries on with the same beam. Never 0: that id
            // means "any beam" in a GROW from a phone that has read nothing yet. A sealed beam is bound to it.
            val stream = generateSequence { java.security.SecureRandom().nextInt() }.first { it != 0 }
            // Read, packed and sealed off the main thread, never more than a beam can carry.
            val packed = withContext(Dispatchers.IO) {
                try {
                    var left = room
                    var originalBytes = 0L
                    val beamItems = items.mapIndexed { i, st ->
                        // A photo is read whole before it is made smaller; the beam's own limit applies after.
                        val budget = if (!original && st.item.mime.startsWith("image/")) Beam.MAX_BYTES else left
                        val data = st.item.open().use { readAtMost(it, budget, st.item.size) } ?: return@withContext null
                        originalBytes += data.size
                        val smaller = if (original) null else BeamShrink.photo(st.item.name, st.item.mime, data)
                        val item = if (smaller != null) BeamItem(smaller.first, "image/jpeg", smaller.second) else BeamItem(st.item.name, mimes[i], data)
                        if (item.data.size > left) return@withContext null
                        left -= item.data.size
                        item
                    }
                    val bundle = BeamBundle.pack(beamItems)
                    val sealed = if (private) BeamSeal.seal(bundle, stream) else null
                    PackedBeam(beamItems.sumOf { it.data.size.toLong() }, sealed?.ciphertext ?: bundle, originalBytes, sealed)
                } catch (e: Exception) {
                    null
                } catch (e: OutOfMemoryError) {
                    null
                }
            }
            if (packed == null) {
                say("That couldn't be beamed: unreadable, or over $limit")
                return@launch
            }
            controller.ui.value.snapshot.outgoing?.let { if (it.state == OutgoingState.BROADCASTING) controller.cancelOffer(it.offerId) }
            val label = if (items.size == 1) items[0].item.name else "${items.size} items"
            _screen.value = Screen.BeamOut(label, packed.size, packed.blob, items, stream, packed.originalSize, packed.sealed, original, poured)
        }
    }

    /**
     * This phone's key for sealed beams. Kept for [CATCH_KEYS_MS]: a catch screen opened again (closed by
     * hand, or the camera noticing the beam again) chimes the same key, where a new one would look to the
     * beaming phone like a second phone answering. In a debug build, the key an end-to-end test set.
     */
    private var keptKeys: BeamKeys? = null
    private var keptKeysAt = 0L

    private fun catchKeys(): BeamKeys {
        DebugBeam.secret?.takeIf { BuildConfig.DEBUG }?.let { return BeamKeys(it) }
        val now = android.os.SystemClock.elapsedRealtime()
        keptKeys?.takeIf { now - keptKeysAt < CATCH_KEYS_MS }?.let { return it }
        return BeamKeys().also {
            keptKeys = it
            keptKeysAt = now
        }
    }

    /** Beams caught and saved whole lately (stream id -> when, and what was shown), oldest first. */
    private val caughtBeams = LinkedHashMap<Int, Pair<Long, Screen.Received>>()

    /** Catches a beam: with the back camera when asked, with the front one when a beam was seen held over it. */
    fun beamIn(front: Boolean = false) {
        val dump = if (BuildConfig.DEBUG) File(app.cacheDir, "beam-frames") else null
        beamCatcher = BeamCatcher(dump, catchKeys()) { ms, band -> ChimeSpeaker.play(app, *ms.toTypedArray(), band = band) }
        _screen.value = Screen.BeamIn(front)
    }

    /** The other phone chimed "caught it": recorded in History, and what was beamed leaves the stage. */
    fun onBeamDelivered(beam: Screen.BeamOut) {
        if (_screen.value !== beam) return  // already left that screen
        history.add(
            HistoryEntry(
                id = java.util.UUID.randomUUID().toString(), direction = Direction.OUTGOING, peerName = BEAM_PEER, peerId = "beam",
                label = beam.label, itemCount = beam.sources.size, itemsDone = beam.sources.size, state = TransferState.COMPLETED,
                reason = null, finishedAtMs = System.currentTimeMillis(), bytes = beam.size, items = emptyList(),
            ),
        )
        viewModelScope.launch {
            val s = _stage.value
            val rest = s?.items?.filterNot { it in beam.sources }
            when {
                s == null || rest == s.items -> Unit
                rest.isNullOrEmpty() -> _stage.value = null
                else -> setStage(rest)
            }
            _screen.value = Screen.Home
            say("Caught on the other phone, by light")
        }
    }

    /**
     * A beam arrived: every item's SHA-256 checked and each saved where caught files go, off the main
     * thread; then recorded in History and opened. "Caught it" chimes (twice, in case one is drowned out)
     * only when every item is saved: the beaming phone stops on it, so it must never hear it for an item
     * that failed here.
     */
    fun onBeamCaught(blob: ByteArray, stream: Int?) {
        // Kept while "caught it" plays: its camera shows whether the beaming phone stopped (heard it).
        val catcher = beamCatcher
        // The same beam again: the other phone missed the chime (no microphone, a loud room) and beams on,
        // so this phone, back on Home, caught it a second time. Nothing is saved twice: the other phone
        // hears "caught it" again, and this one shows what it saved the first time.
        val earlier = stream?.let { caughtBeams[it] }?.takeIf { System.currentTimeMillis() - it.first < CAUGHT_MEMORY_MS }
        if (stream != null && earlier != null) {
            val m = Chime.Message(Chime.Kind.CAUGHT, stream, 100)
            // It missed the first "caught it": this time audibly, preempting any queued KEY chimes.
            ChimeSpeaker.play(app, m, m, urgent = true)
            beamCatcher = null
            say("Already caught that beam; nothing saved twice")
            _screen.value = earlier.second
            return
        }
        viewModelScope.launch {
            val id = java.util.UUID.randomUUID().toString()
            val outcome = withContext(Dispatchers.IO) {
                val items = BeamBundle.unpack(blob) ?: return@withContext null
                val sink = MediaStoreSink(app)
                val saved = items.mapIndexedNotNull { i, item ->
                    try {
                        val snippet = BeamItem.isSnippet(item.mime)
                        val meta = ItemMeta(i, item.name, if (snippet) "text/plain" else item.mime, item.data.size.toLong(), snippet)
                        val writer = sink.open(IncomingContext(id, id, "beam", BEAM_PEER), meta)
                        try {
                            writer.write(item.data, 0, item.data.size)
                            writer.commit()
                        } catch (e: Exception) {
                            writer.abort()
                            null
                        }
                    } catch (e: Exception) {
                        null
                    }
                }
                saved to items.size
            }
            if (outcome == null) {
                beamCatcher = null
                say("The beam arrived damaged and was thrown away")
                _screen.value = Screen.Home
                return@launch
            }
            val (saved, total) = outcome
            if (saved.isEmpty()) {
                beamCatcher = null
                say("The beam arrived but couldn't be saved")
                _screen.value = Screen.Home
                return@launch
            }
            val whole = saved.size == total
            if (whole && stream != null) {
                val m = Chime.Message(Chime.Kind.CAUGHT, stream, 100)
                if (catcher != null && catcher.quiet.band == Chime.Band.QUIET) {
                    // Above hearing first, preempting any queued KEY chimes so CAUGHT never stalls behind them.
                    // The beaming phone stops beaming the moment it hears it: if its beam is still in view a
                    // moment after, it did not, so the chime goes again audibly.
                    val playing = ChimeSpeaker.play(app, m, m, band = Chime.Band.QUIET, urgent = true)
                    withContext(Dispatchers.IO) { runCatching { playing.get(6, java.util.concurrent.TimeUnit.SECONDS) } }
                    delay(QUIET_CAUGHT_CHECK_MS)
                    if (catcher.ui.value.inView) ChimeSpeaker.play(app, m, m, urgent = true)
                } else {
                    ChimeSpeaker.play(app, m, m, urgent = true)
                }
            }
            beamCatcher = null
            haptics.drop()
            val his = saved.map { r -> HistoryItem(r.displayName, r.mime, r.kind, r.size, r.location, r.text) }
            val label = if (his.size == 1) his[0].name else "${his.size} items"
            history.add(
                HistoryEntry(
                    id = id, direction = Direction.INCOMING, peerName = BEAM_PEER, peerId = "beam", label = label,
                    itemCount = total, itemsDone = saved.size, state = if (whole) TransferState.COMPLETED else TransferState.PARTIAL,
                    reason = if (whole) null else "some_failed", finishedAtMs = System.currentTimeMillis(), bytes = saved.sumOf { it.size }, items = his,
                ),
            )
            if (!whole) say("${saved.size} of $total saved; the rest couldn't be saved")
            val received = Screen.Received(label, BEAM_PEER, his, id)
            if (whole && stream != null) {
                caughtBeams[stream] = System.currentTimeMillis() to received
                while (caughtBeams.size > 16) caughtBeams.remove(caughtBeams.keys.first())
            }
            _screen.value = received
        }
    }

    fun openHistoryEntry(entry: HistoryEntry) {
        if (entry.items.isEmpty()) return
        val title = if (entry.items.size == 1) entry.items[0].name else "${entry.items.size} items"
        _screen.value = Screen.Received(title, entry.peerName, entry.items, entry.id)
    }

    fun openTransfer(transferId: String) {
        history.get(transferId)?.let { openHistoryEntry(it) }
    }

    private fun showReceived(t: TransferView) {
        val items = t.received.sortedBy { it.index }.map { HistoryItem(it.displayName, it.mime, it.kind, it.size, it.location, it.text) }
        if (items.isEmpty()) return
        val title = if (items.size == 1) items[0].name else "${items.size} items"
        _screen.value = Screen.Received(title, t.peer.name, items, t.transferId)
    }

    // ---------------------------------------------------------------- node events

    private fun onNodeEvent(e: NodeEvent) {
        when (e) {
            is NodeEvent.OfferArrived -> haptics.tick()
            is NodeEvent.OfferGone -> when (e.reason) {
                Reasons.CLAIMED -> say(if (e.by != null) "${e.by} caught it first" else explain(e.reason))
                Reasons.STORAGE_FULL -> say("Not enough free space on this phone for that")
                else -> Unit
            }
            is NodeEvent.TransferFinished -> onTransferFinished(e.transfer)
            is NodeEvent.PairingFinished -> say(
                if (e.success) "Paired with ${e.peerName}" else "Pairing with ${e.peerName} didn't finish: ${e.reason ?: "cancelled"}",
            )
            is NodeEvent.SecurityWarning -> say(e.message)
            else -> Unit
        }
    }

    private fun onTransferFinished(t: TransferView) {
        when {
            t.direction == Direction.INCOMING && t.itemsDone > 0 -> {
                haptics.drop()
                if (t.state == TransferState.PARTIAL) say("${t.itemsFailed} item(s) didn't arrive intact")
                showReceived(t)
            }
            t.direction == Direction.INCOMING && t.state == TransferState.FAILED && t.canRetry -> say("Transfer interrupted: ${explain(t.reason)}. Tap Retry to resume.")
            t.direction == Direction.INCOMING && t.state != TransferState.COMPLETED -> say(explain(t.reason).ifEmpty { "Nothing was received" })
            t.direction == Direction.OUTGOING && t.state == TransferState.COMPLETED -> {
                haptics.tick()
                say("Dropped on ${t.peer.name}")
                // Delivered: the stage empties, unless something new was picked while it was sending.
                val sent = grabbed
                if (sent != null && sent.first == t.offerId && _stage.value === sent.second) _stage.value = null
                if (sent?.first == t.offerId) grabbed = null
                viewModelScope.launch {
                    delay(2_500)
                    val out = controller.ui.value.snapshot.outgoing
                    if (out != null && out.offerId == t.offerId && out.state == OutgoingState.COMPLETED) controller.dismissOutgoing(out.offerId)
                }
            }
            t.direction == Direction.OUTGOING -> say("Sending to ${t.peer.name}: ${explain(t.reason)}")
        }
    }

    fun peerLabel(p: PeerInfo): String = p.name
}
