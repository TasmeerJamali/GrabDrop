package app.grabdrop.net.direct

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import app.grabdrop.BuildConfig
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** What the direct link is doing, for the screen. */
data class DirectStatus(
    /** This phone can do it at all (Wi-Fi Direct, Android 13 or newer). */
    val supported: Boolean = false,
    val permitted: Boolean = false,
    val wifiOn: Boolean = false,
    val phase: LinkPhase = LinkPhase.IDLE,
    val ownerId: String? = null,
    val clients: Int = 0,
    /** GrabDrop phones heard over Wi-Fi Direct lately. */
    val heard: Set<String> = emptySet(),
    /** Something else holds Wi-Fi Direct (a printer, a TV), so GrabDrop leaves it alone. */
    val busyElsewhere: Boolean = false,
) {
    val connected: Boolean get() = phase == LinkPhase.OWNER && clients > 0 || phase == LinkPhase.CLIENT
}

/**
 * The Android half of the direct link (see [DirectPolicy] for the decisions): advertises this phone
 * over Wi-Fi Direct service discovery, listens for other GrabDrop phones, and opens or joins a group
 * as the policy says, with the group's name and passphrase set by the app, so no system dialog asks
 * anyone to accept anything (Android 10's WifiP2pConfig.Builder; 13's NEARBY_WIFI_DEVICES permission,
 * declared as never used for location, is all it needs).
 *
 * Every two seconds it reads what Wi-Fi Direct actually has (a missed broadcast cannot leave it
 * believing a group is up, or down), decides, and acts. When Wi-Fi Direct's service goes away (Wi-Fi
 * switched off and on) it starts over by itself. When a group is up, [onInterface] gets its interface
 * name (the phone's own network then counts it as local at once, see NetworkMonitor.trustDirect) and
 * GrabDrop's usual discovery and connections run over it. Groups GrabDrop did not open are never
 * touched.
 */
@RequiresApi(33)
class DirectLink(
    private val context: Context,
    private val selfId: String,
    /** Whether a phone heard over Wi-Fi Direct is worth a group (paired, not on a shared Wi-Fi...). */
    private val wanted: (String) -> Boolean,
    /** The group's interface when one is up; null when it goes. */
    private val onInterface: (String?) -> Unit,
    /** A transfer is running: no discovery rounds (they slow Wi-Fi down), and no group is closed. */
    private val busy: () -> Boolean,
    private val scope: CoroutineScope,
) {
    private val manager: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)
    @Volatile private var channel: WifiP2pManager.Channel? = null
    @Volatile private var channelLost = false
    private val policy = DirectPolicy(selfId)
    private val peers = ConcurrentHashMap<String, DirectPeer>()
    @Volatile private var link = LinkState(LinkPhase.IDLE)
    @Volatile private var p2pOn = false
    @Volatile private var foreignGroup = false
    @Volatile private var trusted: String? = null

    /** Debug builds: an action to take on the next tick instead of the policy's (see [force]). */
    @Volatile private var forced: DirectAction? = null
    private var advertised: DirectAd? = null
    private var lastDiscovery = 0L
    private var job: Job? = null
    private var receiver: BroadcastReceiver? = null

    private val _status = MutableStateFlow(DirectStatus(supported = supported(context)))
    val status: StateFlow<DirectStatus> = _status.asStateFlow()

    fun permitted(): Boolean = context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED

    /**
     * Debug builds only (tests and diagnosis on real phones): open this phone's group, join another
     * phone's by its id, or leave, on the next tick, whatever the policy would decide.
     */
    fun force(action: DirectAction) {
        if (BuildConfig.DEBUG) forced = action
    }

    /**
     * Starts (on the main thread, where Wi-Fi Direct calls back) and keeps it going: waits for the
     * permission, opens the channel, runs, and opens it again if Wi-Fi Direct's service goes away.
     * Calling it again while running is a no-op.
     */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Main) {
            var pause = RESTART_MS
            while (isActive) {
                if (!(supported(context) && permitted())) {
                    publish()
                    delay(PERMISSION_POLL_MS)
                    continue
                }
                if (open()) {
                    pause = RESTART_MS
                    run()
                } else {
                    pause = minOf(pause * 2, MAX_RESTART_MS)
                }
                close(removeGroup = false)
                publish()
                delay(pause)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        close(removeGroup = true)
        publish()
    }

    /** Tears everything down; [removeGroup] also closes this app's group (not on a lost channel, where it is gone already). */
    private fun close(removeGroup: Boolean) {
        val ch = channel
        val m = manager
        if (ch != null && m != null && !channelLost) {
            if (removeGroup && (link.phase == LinkPhase.OWNER || link.phase == LinkPhase.CLIENT || link.phase == LinkPhase.CREATING) && !foreignGroup) {
                quietly { m.removeGroup(ch, null) }
            }
            if (removeGroup && link.phase == LinkPhase.JOINING) quietly { m.cancelConnect(ch, null) }
            quietly { m.clearLocalServices(ch, null) }
            quietly { m.clearServiceRequests(ch, null) }
            quietly { m.stopPeerDiscovery(ch, null) }
            quietly { ch.close() }
        }
        receiver?.let { quietly { context.unregisterReceiver(it) } }
        receiver = null
        channel = null
        channelLost = false
        advertised = null
        lastDiscovery = 0
        link = LinkState(LinkPhase.IDLE)
        foreignGroup = false
        peers.clear()
        setInterface(null)
    }

    /** Opens the channel and starts listening; false if Wi-Fi Direct is not there (or the permission was just taken back). */
    private fun open(): Boolean = try {
        openChannel()
    } catch (e: SecurityException) {
        log("permission taken back: ${e.message}")
        false
    }

    @SuppressLint("MissingPermission")  // checked by permitted() before open()
    private fun openChannel(): Boolean {
        val m = manager ?: return false
        channelLost = false
        val ch = m.initialize(context, Looper.getMainLooper()) {
            // Wi-Fi Direct's service went away (Wi-Fi switching off and on): run() ends and start() opens again.
            log("channel lost")
            channelLost = true
        } ?: return false
        channel = ch
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = onBroadcast(intent)
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = r
        m.setDnsSdResponseListeners(ch, { _, _, _ -> }) { _, txt, device ->
            val ad = DirectAd.fromTxt(txt) ?: return@setDnsSdResponseListeners
            if (ad.deviceId == selfId) return@setDnsSdResponseListeners
            val known = peers[ad.deviceId]
            peers[ad.deviceId] = DirectPeer(ad.deviceId, ad.groupOf, SystemClock.elapsedRealtime())
            if (known == null || known.groupOf != ad.groupOf) log("heard ${ad.deviceId} in group ${ad.groupOf ?: "none"} (${device?.deviceName})")
            publish()
        }
        return true
    }

    private suspend fun run() {
        while (scope.isActive && channel != null && !channelLost) {
            peers.values.removeAll { SystemClock.elapsedRealtime() - it.seenAtMs > FORGET_MS }
            reconcile()
            if (p2pOn && !foreignGroup) {
                val l = link
                advertise(DirectAd(selfId, groupOf = when (l.phase) {
                    LinkPhase.OWNER -> selfId
                    LinkPhase.CLIENT -> l.ownerId
                    else -> null
                }))
                val phase = link.phase
                val every = if (phase == LinkPhase.IDLE) DISCOVER_IDLE_MS else DISCOVER_LINKED_MS
                // No discovery while a group forms (Wi-Fi Direct answers "busy" or drops the attempt) or a transfer runs.
                val canDiscover = (phase == LinkPhase.IDLE || phase == LinkPhase.OWNER) && !busy()
                if (canDiscover && SystemClock.elapsedRealtime() - lastDiscovery >= every) {
                    lastDiscovery = SystemClock.elapsedRealtime()
                    discover()
                }
                val now = SystemClock.elapsedRealtime()
                act(forced?.also { forced = null; log("forced: $it") } ?: policy.decide(now, link, peers.values, wanted, busy()))
            }
            publish()
            delay(TICK_MS)
        }
    }

    /** Reads the group Wi-Fi Direct actually has, so a missed broadcast never leaves a stale state. */
    @SuppressLint("MissingPermission")
    private suspend fun reconcile() {
        val m = manager ?: return
        val ch = channel ?: return
        try {
            // Whether Wi-Fi Direct is on at all: asked, not only taken from its broadcast (which may come late or not at all).
            val state = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                suspendCancellableCoroutine<Int> { cont -> m.requestP2pState(ch) { if (cont.isActive) cont.resume(it) } }
            }
            if (state != null) p2pOn = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
            val info = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                suspendCancellableCoroutine<WifiP2pInfo?> { cont -> m.requestConnectionInfo(ch) { if (cont.isActive) cont.resume(it) } }
            } ?: return
            if (!info.groupFormed) {
                onGroup(info, null)
                return
            }
            val group = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                suspendCancellableCoroutine<WifiP2pGroup?> { cont -> m.requestGroupInfo(ch) { if (cont.isActive) cont.resume(it) } }
            }
            // A group is formed but its details did not come: say nothing rather than call it gone.
            if (group != null) onGroup(info, group)
        } catch (e: SecurityException) {
            log("permission taken back: ${e.message}")
            channelLost = true
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun act(action: DirectAction) {
        val m = manager ?: return
        val ch = channel ?: return
        when (action) {
            DirectAction.Wait -> Unit
            is DirectAction.Create -> {
                quiet(m, ch)
                log("opening group ${action.credentials.networkName}")
                link = LinkState(LinkPhase.CREATING, selfId, SystemClock.elapsedRealtime())
                val failure = call { m.createGroup(ch, config(action.credentials), it) }
                if (failure != null) {
                    log("open failed: ${reason(failure)}")
                    // A broadcast may have brought the group up meanwhile: only a phase still waiting is reset.
                    if (link.phase == LinkPhase.CREATING) link = LinkState(LinkPhase.IDLE)
                    policy.failed(SystemClock.elapsedRealtime(), Attempt.CREATE, null)
                }
            }
            is DirectAction.Join -> {
                quiet(m, ch)
                log("joining ${action.ownerId}'s group ${action.credentials.networkName}")
                link = LinkState(LinkPhase.JOINING, action.ownerId, SystemClock.elapsedRealtime())
                val failure = call { m.connect(ch, config(action.credentials), it) }
                if (failure != null) {
                    log("join failed: ${reason(failure)}")
                    if (link.phase == LinkPhase.JOINING) link = LinkState(LinkPhase.IDLE)
                    policy.failed(SystemClock.elapsedRealtime(), Attempt.JOIN, action.ownerId)
                }
            }
            DirectAction.Leave -> {
                val was = link
                log("leaving (was ${was.phase})")
                if (was.phase == LinkPhase.JOINING) call { m.cancelConnect(ch, it) }
                call { m.removeGroup(ch, it) }
                link = LinkState(LinkPhase.IDLE)
                setInterface(null)
                when (was.phase) {
                    LinkPhase.CREATING -> policy.failed(SystemClock.elapsedRealtime(), Attempt.CREATE, null)
                    LinkPhase.JOINING -> policy.failed(SystemClock.elapsedRealtime(), Attempt.JOIN, was.ownerId)
                    else -> Unit
                }
            }
        }
    }

    /** Stops discovery before opening or joining a group: many phones refuse either while discovering. */
    @SuppressLint("MissingPermission")
    private suspend fun quiet(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
        call { m.stopPeerDiscovery(ch, it) }
        call { m.clearServiceRequests(ch, it) }
    }

    private fun config(c: DirectCredentials): WifiP2pConfig = WifiP2pConfig.Builder()
        .setNetworkName(c.networkName)
        .setPassphrase(c.passphrase)
        .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
        .enablePersistentMode(false)
        .build()

    /** Puts this phone's record up (again, if it changed): Wi-Fi Direct has no "update", so it is removed and added. */
    @SuppressLint("MissingPermission")
    private suspend fun advertise(ad: DirectAd) {
        if (ad == advertised) return
        val m = manager ?: return
        val ch = channel ?: return
        call { m.clearLocalServices(ch, it) }
        val failure = call { m.addLocalService(ch, WifiP2pDnsSdServiceInfo.newInstance("GrabDrop", DirectAd.SERVICE_TYPE, ad.toTxt()), it) }
        advertised = if (failure == null) ad else null
        log("advertising group ${ad.groupOf ?: "none"}" + (failure?.let { " failed: ${reason(it)}" } ?: ""))
    }

    /** One round of service discovery. Many phones answer only while peer discovery runs too, so both are started. */
    @SuppressLint("MissingPermission")
    private suspend fun discover() {
        val m = manager ?: return
        val ch = channel ?: return
        call { m.clearServiceRequests(ch, it) }
        call { m.addServiceRequest(ch, WifiP2pDnsSdServiceRequest.newInstance(DirectAd.SERVICE_TYPE), it) }
        val peersFailure = call { m.discoverPeers(ch, it) }
        val servicesFailure = call { m.discoverServices(ch, it) }
        if (peersFailure != null || servicesFailure != null) log("discovery: peers ${peersFailure?.let(::reason) ?: "ok"}, services ${servicesFailure?.let(::reason) ?: "ok"}")
    }

    private fun onBroadcast(intent: Intent) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                p2pOn = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                log("Wi-Fi Direct ${if (p2pOn) "on" else "off"}")
                if (!p2pOn) {
                    advertised = null
                    link = LinkState(LinkPhase.IDLE)
                    setInterface(null)
                }
            }
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val info = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                if (info != null) onGroup(info, intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java))
            }
        }
        publish()
    }

    private fun onGroup(info: WifiP2pInfo, group: WifiP2pGroup?) {
        val now = SystemClock.elapsedRealtime()
        if (!info.groupFormed || group == null) {
            foreignGroup = false
            // A group that was up has gone. One still forming says nothing yet (the policy times it out).
            if (link.phase == LinkPhase.OWNER || link.phase == LinkPhase.CLIENT) {
                log("group gone")
                link = LinkState(LinkPhase.IDLE)
            }
            setInterface(null)
            return
        }
        val name = group.networkName ?: ""
        if (!name.startsWith(NAME_PREFIX)) {
            // Someone else's Wi-Fi Direct connection: leave it be, and open none of ours meanwhile.
            if (!foreignGroup) log("another app's group is up; staying out of it")
            foreignGroup = true
            link = LinkState(LinkPhase.IDLE)
            setInterface(null)
            return
        }
        foreignGroup = false
        val clients = group.clientList?.size ?: 0
        val was = link
        link = if (group.isGroupOwner) {
            LinkState(LinkPhase.OWNER, selfId, if (was.phase == LinkPhase.OWNER) was.sinceMs else now, clients)
        } else {
            val owner = was.ownerId?.takeIf { name == DirectCredentials.forOwner(it).networkName }
                ?: peers.keys.firstOrNull { name == DirectCredentials.forOwner(it).networkName }
            LinkState(LinkPhase.CLIENT, owner, if (was.phase == LinkPhase.CLIENT) was.sinceMs else now)
        }
        if (was.phase != link.phase || was.clients != link.clients) {
            policy.succeeded()
            log("group up: ${if (group.isGroupOwner) "owner, $clients joined" else "joined ${link.ownerId}"} on ${group.`interface`}")
        }
        setInterface(group.`interface`)
    }

    private fun setInterface(name: String?) {
        if (name == trusted) return
        trusted = name
        onInterface(name)
    }

    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        _status.value = DirectStatus(
            supported = supported(context),
            permitted = permitted(),
            wifiOn = p2pOn,
            phase = link.phase,
            ownerId = link.ownerId,
            clients = link.clients,
            heard = peers.values.filter { now - it.seenAtMs <= FORGET_MS }.map { it.deviceId }.toSet(),
            busyElsewhere = foreignGroup,
        )
    }

    /** Runs one Wi-Fi Direct call to its answer: null for success, else its reason code. */
    private suspend fun call(block: (WifiP2pManager.ActionListener) -> Unit): Int? {
        val answer = withTimeoutOrNull(CALL_TIMEOUT_MS) {
            suspendCancellableCoroutine<Int> { cont ->
                try {
                    block(object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (cont.isActive) cont.resume(OK)
                        }

                        override fun onFailure(reason: Int) {
                            if (cont.isActive) cont.resume(reason)
                        }
                    })
                } catch (e: SecurityException) {
                    if (cont.isActive) cont.resume(NO_PERMISSION)
                } catch (e: RuntimeException) {
                    if (cont.isActive) cont.resume(WifiP2pManager.ERROR)
                }
            }
        } ?: TIMED_OUT
        return if (answer == OK) null else answer
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // Tearing down: whatever is already gone stays gone.
        }
    }

    private fun log(message: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, message)
    }

    companion object {
        private const val TAG = "GrabDropDirect"
        private val NAME_PREFIX = DirectCredentials.forOwner("0".repeat(16)).networkName.dropLast(8)
        private const val TICK_MS = 2_000L
        private const val DISCOVER_IDLE_MS = 20_000L
        private const val DISCOVER_LINKED_MS = 60_000L
        private const val FORGET_MS = 120_000L
        private const val CALL_TIMEOUT_MS = 10_000L
        private const val PERMISSION_POLL_MS = 3_000L
        private const val RESTART_MS = 3_000L
        private const val MAX_RESTART_MS = 60_000L

        /** Not a Wi-Fi Direct reason code (those are 0 to 3, and NO_PERMISSION): this answer means success. */
        private const val OK = Int.MIN_VALUE
        private const val NO_PERMISSION = -1
        private const val TIMED_OUT = -2

        fun supported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 && context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

        fun reason(code: Int): String = when (code) {
            WifiP2pManager.ERROR -> "error"
            WifiP2pManager.P2P_UNSUPPORTED -> "unsupported"
            WifiP2pManager.BUSY -> "busy"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "no service requests"
            NO_PERMISSION -> "no permission"
            TIMED_OUT -> "no answer"
            else -> "code $code"
        }
    }
}
