package app.grabdrop.net

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import app.grabdrop.core.peers.Beacon
import app.grabdrop.core.peers.PeerEndpoint
import app.grabdrop.core.peers.PeerRegistry
import app.grabdrop.core.peers.PeerSource
import app.grabdrop.core.util.Hex
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds other phones by broadcasting a small UDP beacon every couple of seconds and listening for
 * theirs. Works on most home and office Wi-Fi and on a phone's own hotspot. Beacons only say "I'm
 * here at this port"; who a device really is gets proven by TLS when connecting.
 */
class BeaconDiscovery(
    context: Context,
    private val registry: PeerRegistry,
    private val network: NetworkMonitor,
    private val beacon: () -> Beacon?,
    private val scope: CoroutineScope,
) {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var socket: MulticastSocket? = null
    private val joined = HashSet<String>()  // interfaces the multicast group is joined on; send loop only
    private var jobs: List<Job> = emptyList()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val replied = ConcurrentHashMap<String, Long>()

    @Synchronized
    fun start() {
        if (socket != null) return
        multicastLock = wifi?.createMulticastLock("grabdrop-discovery")?.apply {
            setReferenceCounted(false)
            try {
                acquire()
            } catch (e: SecurityException) {
                // Without the lock some phones filter broadcasts while the screen is off.
            }
        }
        val s = try {
            MulticastSocket(null as SocketAddress?).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            null
        } ?: return
        // The multicast group is joined per local interface by the send loop (syncGroups), not here: a
        // join without an interface lands where the default route points, mobile data included.
        joined.clear()
        socket = s
        jobs = listOf(
            scope.launch(Dispatchers.IO) { receiveLoop(s) },
            scope.launch(Dispatchers.IO) { sendLoop(s) },
            scope.launch {
                while (isActive) {
                    delay(PRUNE_EVERY_MS)
                    registry.prune()
                }
            },
        )
    }

    /** Sends a beacon straight away (after a rename or a visibility change). */
    fun announceNow() {
        wake.trySend(Unit)
    }

    @Synchronized
    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        socket?.close()
        socket = null
        try {
            multicastLock?.release()
        } catch (e: RuntimeException) {
            // Not held.
        }
        multicastLock = null
    }

    /**
     * Keeps the multicast group joined on exactly the local network's interfaces (Wi-Fi, Ethernet, a
     * settled hotspot), so its membership report never goes over mobile data, and a Wi-Fi that went away
     * and came back (which drops the membership) is joined again.
     */
    private fun syncGroups(s: MulticastSocket) {
        val want = network.localInterfaceNames()
        for (name in joined.toList()) {
            if (name in want) continue
            joined.remove(name)
            try {
                NetworkInterface.getByName(name)?.let { s.leaveGroup(InetSocketAddress(GROUP, 0), it) }
            } catch (e: Exception) {
                // The interface is gone, and its membership with it.
            }
        }
        for (name in want) {
            if (name in joined) continue
            try {
                val ni = NetworkInterface.getByName(name) ?: continue
                s.joinGroup(InetSocketAddress(GROUP, 0), ni)
                joined.add(name)
            } catch (e: Exception) {
                // No IPv4 there yet, or no multicast: broadcasts still work; the next tick tries again.
            }
        }
    }

    private suspend fun sendLoop(s: MulticastSocket) {
        while (scope.isActive && !s.isClosed) {
            network.refresh()
            syncGroups(s)
            val payload = beacon()?.encode()
            if (payload != null) {
                // Through each Wi-Fi and Ethernet network by name: the all-networks broadcast and the
                // multicast group, which otherwise follow the default network (mobile data's, on a Wi-Fi
                // without internet).
                for (n in network.localNetworks()) sendVia(n, payload, listOf(LIMITED_BROADCAST, GROUP))
                // A hotspot's own broadcast address: no listed network owns its interface, so nothing can
                // be tied to it, and the system sends its subnet broadcast there. (Only hotspots: see
                // LocalRoutes on why Wi-Fi subnets get no shared-socket broadcast.)
                for (t in network.state.value.broadcasts) send(s, payload, t)
            }
            withTimeoutOrNull(ANNOUNCE_EVERY_MS) { wake.receive() }
        }
    }

    private fun send(s: MulticastSocket, payload: ByteArray, to: InetAddress) {
        try {
            s.send(DatagramPacket(payload, payload.size, to, PORT))
        } catch (e: Exception) {
            // No route on this interface right now; the next tick tries again.
        }
    }

    /** Sends from a socket tied to [via]. Answers still come to [PORT]: devices reply there, not to the sender's port. */
    private fun sendVia(via: Network, payload: ByteArray, targets: List<InetAddress>) {
        try {
            DatagramSocket().use { ds ->
                ds.broadcast = true
                if (!network.bind(ds, via)) return
                for (t in targets) {
                    try {
                        ds.send(DatagramPacket(payload, payload.size, t, PORT))
                    } catch (e: Exception) {
                        // Not routable on this network right now; the next tick tries again.
                    }
                }
            }
        } catch (e: Exception) {
            // The network went away between the list and the send.
        }
    }

    /** A direct answer to a device just heard, over the network it is on, never over mobile data. */
    private fun answer(s: MulticastSocket, payload: ByteArray, to: InetAddress) {
        when (val r = network.routeFor(to)) {
            is Route.Via -> sendVia(r.network, payload, listOf(to))
            Route.System -> send(s, payload, to)
            Route.Refused -> Unit
        }
    }

    private fun receiveLoop(s: MulticastSocket) {
        val buf = ByteArray(512)
        while (!s.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                s.receive(packet)
            } catch (e: Exception) {
                if (s.isClosed) return
                continue
            }
            val b = Beacon.decode(packet.data, packet.length) ?: continue
            val from = packet.address ?: continue
            // A beacon that arrived from somewhere GrabDrop would not send to (over mobile data or a VPN)
            // would only list a device every connection to it refuses.
            if (!network.reachable(from)) continue
            val host = from.hostAddress ?: continue
            val self = beacon() ?: continue
            if (b.deviceId == self.deviceId) continue
            val wasKnown = registry.get(b.deviceId) != null
            registry.sighting(b.deviceId, b.name, PeerEndpoint(host, b.port), PeerSource.BEACON, b.everyoneMode, b.receivingOff)
            // Answer a newcomer directly so it sees us without waiting for our next broadcast.
            val now = System.currentTimeMillis()
            if (!wasKnown && now - (replied[b.deviceId] ?: 0L) > REPLY_COOLDOWN_MS) {
                replied[b.deviceId] = now
                answer(s, self.encode(), packet.address)
            }
        }
    }

    companion object {
        const val PORT = 47361
        private val GROUP: InetAddress = InetAddress.getByAddress(byteArrayOf(239.toByte(), 255.toByte(), 42, 99))
        private val LIMITED_BROADCAST: InetAddress = InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))
        private const val ANNOUNCE_EVERY_MS = 2_000L
        private const val PRUNE_EVERY_MS = 2_000L
        private const val REPLY_COOLDOWN_MS = 5_000L
    }
}

/**
 * Finds other phones through Android's DNS-SD (mDNS) service discovery as well, which gets
 * through some networks that drop broadcast packets.
 */
class NsdDiscovery(
    context: Context,
    private val registry: PeerRegistry,
    private val network: NetworkMonitor,
    private val self: () -> Self?,
    private val scope: CoroutineScope,
) {
    data class Self(val deviceId: String, val name: String, val port: Int)

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val pending = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private var resolver: Job? = null
    private val idsByService = ConcurrentHashMap<String, String>()

    @Synchronized
    fun start() {
        if (nsd == null || discovery != null) return
        register()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                pending.trySend(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                idsByService.remove(info.serviceName)?.let { registry.lost(it, PeerSource.NSD) }
            }
        }
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            discovery = listener
        } catch (e: Exception) {
            return
        }
        // Older Android versions resolve one service at a time, so resolve in a queue.
        resolver = scope.launch(Dispatchers.IO) {
            for (info in pending) {
                val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(info) } ?: continue
                onResolved(resolved)
            }
        }
    }

    @Synchronized
    fun stop() {
        resolver?.cancel()
        resolver = null
        discovery?.let {
            try {
                nsd?.stopServiceDiscovery(it)
            } catch (e: Exception) {
                // Already stopped.
            }
        }
        discovery = null
        unregister()
    }

    /** Re-announces after the name or port changed. */
    @Synchronized
    fun reRegister() {
        unregister()
        register()
    }

    private fun register() {
        val me = self() ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "GrabDrop-" + me.deviceId
            serviceType = SERVICE_TYPE
            port = me.port
            setAttribute("id", me.deviceId)
            setAttribute("v", "1")
            setAttribute("n", String(Beacon.truncatedName(me.name), Charsets.UTF_8))
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        try {
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registration = listener
        } catch (e: Exception) {
            registration = null
        }
    }

    private fun unregister() {
        registration?.let {
            try {
                nsd?.unregisterService(it)
            } catch (e: Exception) {
                // Never registered or already gone.
            }
        }
        registration = null
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): NsdServiceInfo? = suspendCancellableCoroutine { cont ->
        try {
            nsd?.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    if (cont.isActive) cont.resume(info)
                }
            }) ?: cont.resume(null)
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    @Suppress("DEPRECATION")
    private fun onResolved(info: NsdServiceInfo) {
        val id = info.attributes["id"]?.let { String(it, Charsets.US_ASCII) } ?: return
        if (!Hex.isLowerHex(id, 16) || id == self()?.deviceId) return
        val addr = info.host ?: return
        if (!network.reachable(addr)) return
        val host = addr.hostAddress ?: return
        if (info.port !in 1..65535) return
        val name = info.attributes["n"]?.let { Beacon.displayName(String(it, Charsets.UTF_8)) }.orEmpty()
        idsByService[info.serviceName] = id
        registry.sighting(id, name, PeerEndpoint(host, info.port), PeerSource.NSD)
    }

    companion object {
        const val SERVICE_TYPE = "_grabdrop._tcp"
        private const val RESOLVE_TIMEOUT_MS = 5_000L
    }
}
