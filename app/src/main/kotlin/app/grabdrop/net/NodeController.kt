package app.grabdrop.net

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import app.grabdrop.BuildConfig
import app.grabdrop.R
import app.grabdrop.core.files.FileKind
import app.grabdrop.core.gesture.HandLook
import app.grabdrop.core.gesture.HandPrint
import app.grabdrop.core.node.CatchEvidence
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.GrabDropNode
import app.grabdrop.core.node.NodeConfig
import app.grabdrop.core.node.NodeEvent
import app.grabdrop.core.node.NodeSnapshot
import app.grabdrop.core.node.OutgoingState
import app.grabdrop.core.node.PeerInfo
import app.grabdrop.core.node.PeerTarget
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.node.Visibility
import app.grabdrop.core.peers.Beacon
import app.grabdrop.core.peers.Peer
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.peers.PeerRegistry
import app.grabdrop.core.peers.PeerSource
import app.grabdrop.core.security.Fingerprints
import app.grabdrop.core.security.NodeIdentity
import app.grabdrop.core.transfer.OutgoingItem
import app.grabdrop.core.trust.TrustStore
import app.grabdrop.data.AppSettings
import app.grabdrop.data.History
import app.grabdrop.data.HistoryEntry
import app.grabdrop.data.ManualPeer
import app.grabdrop.data.TrustFile
import app.grabdrop.identity.KeystoreIdentity
import app.grabdrop.net.direct.DirectLink
import app.grabdrop.net.direct.DirectRanges
import app.grabdrop.net.direct.DirectStatus
import app.grabdrop.service.Notifications
import app.grabdrop.service.TransferService
import app.grabdrop.storage.MediaStoreSink
import app.grabdrop.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A device as the UI shows it: nearby now, paired before, or both. */
data class DeviceUi(
    val deviceId: String,
    val name: String,
    val paired: Boolean,
    val online: Boolean,
    val receivingOff: Boolean,
    val manual: Boolean,
    /** Reached over GrabDrop's own Wi-Fi Direct link rather than a Wi-Fi both are on. */
    val direct: Boolean = false,
)

data class ControllerUi(
    val running: Boolean = false,
    val starting: Boolean = false,
    val error: String? = null,
    val deviceId: String? = null,
    val fingerprint: String? = null,
    val port: Int = 0,
    val devices: List<DeviceUi> = emptyList(),
    val snapshot: NodeSnapshot = NodeSnapshot(),
    val network: LocalNetwork = LocalNetwork(),
    val direct: DirectStatus = DirectStatus(),
)

/**
 * Runs the GrabDrop node while the app (or a transfer) needs it, keeps discovery going, decides
 * who a grab is offered to, and records finished transfers.
 */
class NodeController(
    private val context: Context,
    private val settings: AppSettings,
    private val history: History,
    private val network: NetworkMonitor,
    private val scope: CoroutineScope,
) {
    private val trustFile = TrustFile(context)
    private val trust: TrustStore by lazy { trustFile.load() }
    private val mutex = Mutex()
    private val users = AtomicInteger(0)
    private var idleStop: Job? = null

    @Volatile private var identity: NodeIdentity? = null
    @Volatile private var running: Running? = null

    private class Running(
        val node: GrabDropNode,
        val registry: PeerRegistry,
        val beacons: BeaconDiscovery,
        val nsd: NsdDiscovery,
        val direct: DirectLink?,
        val jobs: List<Job>,
    )

    /** Until when phones that are not paired yet are worth a direct link too (see lookForPhones). */
    @Volatile private var lookingUntil = 0L

    /** When the node last started: phones on the same Wi-Fi get a few seconds to be heard there first. */
    @Volatile private var startedAt = 0L

    /** When each phone was last heard over a Wi-Fi both are on (not over the direct link). */
    private val lanSeenAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** When this phone's direct group was last up (or went down). */
    @Volatile private var directAt = 0L

    /**
     * An address on GrabDrop's own direct link: in Wi-Fi Direct's range while this phone's group is up,
     * or was a minute ago (the other phone's address outlives a group that just closed). A router that
     * happens to use 192.168.49.x is a shared Wi-Fi when there has been no group.
     */
    private fun isDirectEndpoint(host: String): Boolean =
        DirectRanges.isDirect(host) && (network.directUp() || android.os.SystemClock.elapsedRealtime() - directAt < DIRECT_MEMORY_MS)

    private val _ui = MutableStateFlow(ControllerUi())
    val ui: StateFlow<ControllerUi> = _ui.asStateFlow()

    private val _events = MutableSharedFlow<NodeEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<NodeEvent> = _events.asSharedFlow()

    // ---------------------------------------------------------------- lifecycle

    /** Something (the screen, a transfer) needs the node. Starts it if necessary. */
    fun acquire() {
        users.incrementAndGet()
        idleStop?.cancel()
        scope.launch { ensureStarted() }
    }

    /** The matching release. The node stops a little later if nothing else needs it. */
    fun release() {
        if (users.decrementAndGet() <= 0) {
            users.set(0)
            idleStop?.cancel()
            idleStop = scope.launch {
                delay(IDLE_STOP_MS)
                while (hasActiveWork()) delay(IDLE_STOP_MS)
                if (users.get() == 0) stop()
            }
        }
    }

    private fun hasActiveWork(): Boolean {
        val s = running?.node?.snapshot?.value ?: return false
        val outgoingActive = s.outgoing?.state.let { it == OutgoingState.BROADCASTING || it == OutgoingState.CLAIMED || it == OutgoingState.TRANSFERRING }
        return outgoingActive || s.transfers.any { it.state == TransferState.ACTIVE } || s.pairing != null
    }

    private suspend fun ensureStarted() = mutex.withLock {
        if (running != null) return@withLock
        _ui.update { it.copy(starting = true, error = null) }
        try {
            val id = identity ?: withContext(Dispatchers.IO) { KeystoreIdentity.loadOrCreate() }.also { identity = it }
            val registry = PeerRegistry(id.deviceId, expiryMs = PEER_EXPIRY_MS)
            val node = GrabDropNode(
                identity = id,
                trust = trust,
                sink = MediaStoreSink(context),
                parentScope = scope,
                deviceName = { settings.deviceName.value },
                config = NodeConfig(
                    appVersion = BuildConfig.VERSION_NAME,
                    preferredPort = PREFERRED_PORT,
                    outgoingRoute = network.outgoingRoute,
                    inboundFilter = network.inboundFilter,
                ),
            )
            settings.expireEveryoneIfDue()
            node.visibility = settings.visibility.value
            withContext(Dispatchers.IO) { node.start() }
            startedAt = android.os.SystemClock.elapsedRealtime()
            for (m in settings.manualPeers.value) registry.addManual(m.deviceId, m.name, PeerEndpoint(m.host, m.port))
            network.start()
            val beacons = BeaconDiscovery(context, registry, network, { beaconFor(id, node) }, scope)
            val nsd = NsdDiscovery(context, registry, network, { NsdDiscovery.Self(id.deviceId, settings.deviceName.value, node.port) }, scope)
            withContext(Dispatchers.IO) {
                beacons.start()
                nsd.start()
            }
            val direct = if (Build.VERSION.SDK_INT >= 33 && DirectLink.supported(context)) {
                DirectLink(
                    context = context,
                    selfId = id.deviceId,
                    wanted = { peerId -> wantsDirect(peerId, registry, node) },
                    onInterface = { iface ->
                        directAt = android.os.SystemClock.elapsedRealtime()
                        network.trustDirect(iface)
                        beacons.announceNow()
                    },
                    busy = { hasActiveWork() },
                    scope = scope,
                ).also { it.start() }
            } else {
                null
            }
            val jobs = listOf(
                scope.launch { node.events.collect { onNodeEvent(it, registry) } },
                scope.launch {
                    val directStatus = if (Build.VERSION.SDK_INT >= 33) direct?.status else null
                    combine(node.snapshot, registry.peers, trustFile.version, network.state, directStatus ?: MutableStateFlow(DirectStatus())) { snap, peers, _, net, d ->
                        ControllerUi(
                            running = true,
                            deviceId = id.deviceId,
                            fingerprint = Fingerprints.grouped(id.spkiSha256),
                            port = node.port,
                            devices = devicesFrom(peers),
                            snapshot = snap,
                            network = net,
                            direct = d,
                        )
                    }.collect { _ui.value = it }
                },
                scope.launch { offerToLateJoiners(node, registry) },
                scope.launch { registry.peers.collect { list -> val now = android.os.SystemClock.elapsedRealtime(); list.forEach { noteLan(it, now) } } },
                scope.launch {
                    settings.visibility.collect {
                        node.visibility = it
                        beacons.announceNow()
                    }
                },
                scope.launch {
                    settings.deviceName.drop(1).collect {
                        beacons.announceNow()
                        withContext(Dispatchers.IO) { nsd.reRegister() }
                    }
                },
                scope.launch {
                    while (isActive) {
                        delay(EVERYONE_CHECK_MS)
                        settings.expireEveryoneIfDue()
                    }
                },
            )
            running = Running(node, registry, beacons, nsd, direct, jobs)
        } catch (e: Exception) {
            _ui.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
        } finally {
            _ui.update { it.copy(starting = false) }
        }
    }

    private suspend fun stop() = mutex.withLock {
        val r = running ?: return@withLock
        running = null
        r.jobs.forEach { it.cancel() }
        if (Build.VERSION.SDK_INT >= 33) withContext(Dispatchers.Main) { r.direct?.stop() }
        withContext(Dispatchers.IO) {
            r.beacons.stop()
            r.nsd.stop()
        }
        network.stop()
        r.node.stop()
        _ui.update { ControllerUi(deviceId = it.deviceId, fingerprint = it.fingerprint) }
    }

    /**
     * Whether a phone heard over Wi-Fi Direct is worth a direct link: a paired one (or, while this phone
     * pairs nothing yet, is open to everyone, or was asked to look for phones, any GrabDrop phone) that
     * cannot already be reached over a Wi-Fi both are on.
     */
    private fun wantsDirect(peerId: String, registry: PeerRegistry, node: GrabDropNode): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        // Beacons go out every two seconds: a phone on the same Wi-Fi is heard there within this grace,
        // and no group is opened for it.
        if (now - startedAt < LAN_GRACE_MS) return false
        val looking = trust.all().isEmpty() || node.visibility == Visibility.EVERYONE || System.currentTimeMillis() < lookingUntil
        if (!trust.isPaired(peerId) && !looking) return false
        noteLan(registry.get(peerId), now)
        // Heard over a shared Wi-Fi lately: no group for it. A few lost beacons (a phone dozing) do not
        // count as gone: it must have been unheard there for a while.
        val lan = lanSeenAt[peerId]
        return lan == null || now - lan >= LAN_ABSENCE_MS
    }

    /** Records that [peer] is heard over a Wi-Fi both phones are on, if it is. */
    private fun noteLan(peer: Peer?, now: Long) {
        if (peer == null) return
        val heard = peer.sources.any { it == PeerSource.BEACON || it == PeerSource.NSD || it == PeerSource.INBOUND }
        if (heard && peer.endpoints.any { !isDirectEndpoint(it.host) }) lanSeenAt[peer.deviceId] = now
    }

    /** Debug builds only: "create", "join:<device id>" or "leave" for the direct link (see DirectLink.force). */
    fun debugDirect(command: String) {
        if (!BuildConfig.DEBUG || Build.VERSION.SDK_INT < 33) return
        val link = running?.direct ?: return
        val action = when {
            command == "create" -> running?.node?.let { app.grabdrop.net.direct.DirectAction.Create(app.grabdrop.net.direct.DirectCredentials.forOwner(identity?.deviceId ?: return)) }
            command == "leave" -> app.grabdrop.net.direct.DirectAction.Leave
            command.startsWith("join:") -> command.removePrefix("join:").takeIf { it.length == 16 }?.let {
                app.grabdrop.net.direct.DirectAction.Join(it, app.grabdrop.net.direct.DirectCredentials.forOwner(it))
            }
            else -> null
        } ?: return
        link.force(action)
    }

    /** For a couple of minutes, phones that are not paired yet get a direct link too, so they can be paired with no Wi-Fi around. */
    fun lookForPhones() {
        lookingUntil = System.currentTimeMillis() + LOOK_FOR_PHONES_MS
    }

    private fun beaconFor(id: NodeIdentity, node: GrabDropNode): Beacon? {
        if (!node.isRunning || node.port == 0) return null
        val v = node.visibility
        return Beacon(id.deviceId, settings.deviceName.value, node.port, v == Visibility.EVERYONE, v == Visibility.RECEIVING_OFF)
    }

    private fun devicesFrom(peers: List<Peer>): List<DeviceUi> {
        val paired = trust.all().associateBy { it.deviceId }
        val online = peers.map { p ->
            DeviceUi(
                p.deviceId, p.name, paired.containsKey(p.deviceId), online = p.sources.any { it != PeerSource.MANUAL } || p.manual, p.receivingOff, p.manual,
                direct = p.endpoints.firstOrNull()?.let { isDirectEndpoint(it.host) } == true,
            )
        }
        val offline = paired.values.filter { d -> peers.none { it.deviceId == d.deviceId } }
            .map { DeviceUi(it.deviceId, it.name, paired = true, online = false, receivingOff = false, manual = false) }
        return (online + offline).sortedWith(compareBy({ !it.online }, { !it.paired }, { it.name.lowercase() }))
    }

    // ---------------------------------------------------------------- events

    private fun onNodeEvent(e: NodeEvent, registry: PeerRegistry) {
        when (e) {
            is NodeEvent.PeerContact -> e.peer.endpoint?.let { registry.sighting(e.peer.deviceId, e.peer.name, it, PeerSource.INBOUND) }
            is NodeEvent.TransferStarted -> TransferService.start(context)
            is NodeEvent.TransferFinished -> {
                val t = e.transfer
                if (BuildConfig.DEBUG) {
                    // Debug builds: the transfer's own clock, for measuring speed on real phones.
                    val ms = ((t.finishedAtMs ?: t.startedAtMs) - t.startedAtMs).coerceAtLeast(1)
                    android.util.Log.i("GrabDropTransfer", "${t.direction} ${t.state} ${t.itemsDone}/${t.itemCount} items ${t.bytesDone} bytes in $ms ms " +
                        "(${"%.1f".format(t.bytesDone / 1_048_576.0 / (ms / 1000.0))} MiB/s) with ${t.peer.host}" + if (isDirectEndpoint(t.peer.host)) " over Wi-Fi Direct" else "")
                }
                history.add(HistoryEntry.from(t, System.currentTimeMillis()))
                if (t.direction == Direction.INCOMING && t.itemsDone > 0 && !appVisible()) notifyReceived(t.peer, t.itemsDone, t.transferId)
            }
            else -> Unit
        }
        _events.tryEmit(e)
    }

    private fun appVisible(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun notifyReceived(peer: PeerInfo, count: Int, transferId: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        Notifications.ensureChannels(context)
        val open = PendingIntent.getActivity(
            context, transferId.hashCode(),
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_TRANSFER, transferId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, Notifications.CHANNEL_RECEIVED)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_received_title, peer.name))
            .setContentText(if (count == 1) "1 item saved" else "$count items saved")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(transferId.hashCode(), n)
        } catch (e: SecurityException) {
            // Notifications not allowed; the item is still in History.
        }
    }

    // ---------------------------------------------------------------- sending

    /** Devices a grab should be offered to right now. */
    fun eligibleTargets(): List<PeerTarget> {
        val r = running ?: return emptyList()
        val everyone = r.node.visibility == Visibility.EVERYONE
        return r.registry.peers.value
            .filter { !it.receivingOff && it.endpoints.isNotEmpty() && (trust.isPaired(it.deviceId) || everyone) }
            .map { PeerTarget(it.deviceId, it.name, it.endpoints) }
    }

    /** The grab gesture, with the grabbing hand's print if the camera measured it. Returns the offer id, or null if the node is not running. */
    fun grab(items: List<OutgoingItem>, label: String, kinds: List<FileKind>, thumbnail: ByteArray?, hand: HandPrint? = null, look: HandLook? = null): String? {
        val r = running ?: return null
        return r.node.grab(items, label, kinds, thumbnail, eligibleTargets(), hand = hand, look = look)
    }

    /** Devices that show up while something is held get offered it too. */
    private suspend fun offerToLateJoiners(node: GrabDropNode, registry: PeerRegistry) {
        combine(node.snapshot, registry.peers, trustFile.version) { snap, _, _ -> snap.outgoing }.collect { outgoing ->
            if (outgoing != null && outgoing.state == OutgoingState.BROADCASTING) node.addTargets(outgoing.offerId, eligibleTargets())
        }
    }

    fun cancelOffer(offerId: String) = running?.node?.cancelOffer(offerId)
    fun dismissOutgoing(offerId: String) = running?.node?.dismissOutgoing(offerId)

    // ---------------------------------------------------------------- receiving

    fun claim(localId: String): Boolean = running?.node?.claim(localId) ?: false
    fun claimLatest(evidence: CatchEvidence? = null): Boolean = running?.node?.claimLatest(evidence) ?: false
    fun ignore(localId: String) = running?.node?.ignore(localId)
    fun retry(transferId: String): Boolean = running?.node?.retry(transferId) ?: false
    fun cancelTransfer(transferId: String) = running?.node?.cancelTransfer(transferId)
    fun dismissTransfer(transferId: String) = running?.node?.dismissTransfer(transferId)

    fun cancelAllTransfers() {
        val r = running ?: return
        for (t in r.node.snapshot.value.transfers) if (t.state == TransferState.ACTIVE) r.node.cancelTransfer(t.transferId)
        r.node.snapshot.value.outgoing?.let { if (it.state == OutgoingState.TRANSFERRING) r.node.cancelOffer(it.offerId) }
    }

    // ---------------------------------------------------------------- pairing and devices

    fun pair(deviceId: String): Boolean {
        val r = running ?: return false
        val peer = r.registry.get(deviceId) ?: return false
        return r.node.pair(PeerTarget(peer.deviceId, peer.name, peer.endpoints)) != null
    }

    fun answerPairing(sessionId: String, accept: Boolean) = running?.node?.answerPairing(sessionId, accept)

    fun unpair(deviceId: String) {
        trust.remove(deviceId)
    }

    fun rename(deviceId: String, name: String) = trust.rename(deviceId, name)

    /** Adds a device by address (for networks that block discovery). Returns its name, or throws. */
    suspend fun addByAddress(host: String, port: Int): PeerInfo {
        val r = running ?: throw IllegalStateException("GrabDrop is not running")
        val endpoint = PeerEndpoint(host.trim(), port)
        val info = r.node.probe(endpoint)
        r.registry.addManual(info.deviceId, info.name, endpoint)
        settings.addManualPeer(ManualPeer(info.deviceId, info.name, endpoint.host, endpoint.port))
        return info
    }

    fun forgetManual(deviceId: String) {
        running?.registry?.removeManual(deviceId)
        settings.removeManualPeer(deviceId)
    }

    companion object {
        /** TCP port tried first, so a device can be added by address without guessing. */
        const val PREFERRED_PORT = 47362
        private const val PEER_EXPIRY_MS = 9_000L
        private const val IDLE_STOP_MS = 30_000L
        private const val EVERYONE_CHECK_MS = 15_000L
        private const val LOOK_FOR_PHONES_MS = 120_000L
        private const val LAN_GRACE_MS = 6_000L
        private const val LAN_ABSENCE_MS = 30_000L
        private const val DIRECT_MEMORY_MS = 60_000L
    }
}
