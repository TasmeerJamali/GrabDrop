package app.grabdrop.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import app.grabdrop.core.node.InboundFilter
import app.grabdrop.core.node.OutgoingRoute
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.UnknownHostException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The local networks this phone can reach other phones on (Wi-Fi, Ethernet or its own hotspot). */
data class LocalNetwork(
    val addresses: List<InetAddress> = emptyList(),
    val broadcasts: List<InetAddress> = emptyList(),
) {
    val onLocalNetwork: Boolean get() = addresses.isNotEmpty()
}

/**
 * Watches the phone's networks and keeps GrabDrop on the local one: [state] lists only Wi-Fi, Ethernet and
 * the phone's own hotspot, [outgoingRoute] ties every connection to the Wi-Fi or Ethernet network that
 * reaches the address, and [inboundFilter] keeps only connections that arrived over the local network. So
 * nothing ever goes over mobile data or a VPN, and a Wi-Fi without internet (a hotspot with mobile data
 * off, an offline router) still works while Android makes mobile data the default network.
 */
class NetworkMonitor(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private data class View(val interfaces: List<Iface>, val nets: List<SystemNet<Network>>, val hotspots: Set<String>)
    @Volatile private var view = View(emptyList(), emptyList(), emptySet())
    private val unlisted = UnlistedInterfaces()

    /** The interface of GrabDrop's own Wi-Fi Direct group, when one is up (see DirectLink). */
    @Volatile private var direct: String? = null
    private val _state = MutableStateFlow(LocalNetwork())
    val state: StateFlow<LocalNetwork> = _state.asStateFlow()
    private var registered = false

    init {
        refresh()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refresh()
    }

    @Synchronized
    fun start() {
        if (registered || cm == null) return
        // Every network, mobile data and VPNs included: a change in any of them can change which is local.
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
            registered = true
        } catch (e: RuntimeException) {
            // Too many callbacks registered system-wide; discovery still refreshes on its own timer.
        }
        refresh()
    }

    @Synchronized
    fun stop() {
        if (!registered || cm == null) return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Already unregistered.
        }
        registered = false
    }

    /**
     * Re-reads the interfaces and the system's networks. A hotspot coming up does not trigger any network
     * callback. Synchronized, so an older reading can never be published after a newer one.
     */
    @Synchronized
    fun refresh() {
        val ifaces = interfaces()
        val nets = systemNets()
        val settled = unlisted.settled(ifaces, nets, SystemClock.elapsedRealtime())
        // GrabDrop's own direct group is known for what it is: no need to wait for it to settle.
        val ours = direct?.takeIf { name -> ifaces.any { it.name == name && it.up } && nets.none { name in it.interfaces } }
        val next = View(ifaces, nets, if (ours != null) settled + ours else settled)
        view = next
        val local = LocalRoutes.localNetwork(next.interfaces, next.nets, next.hotspots)
        if (local != _state.value) _state.value = local
    }

    /**
     * The direct link's group interface ([name]), or null when it is gone. It counts as local at once,
     * like a settled hotspot (its addresses are 192.168.49.x, routed by the system to the group).
     */
    fun trustDirect(name: String?) {
        if (name != null && LocalRoutes.looksMobileOrVirtual(name)) return
        direct = name
        refresh()
    }

    /** Whether GrabDrop's own direct group is up right now (its interface known, up, and counted as local). */
    fun directUp(): Boolean = direct.let { name -> name != null && name in view.hotspots }

    /** Every Wi-Fi and Ethernet network, to send through by name. */
    fun localNetworks(): List<Network> = view.nets.filter { it.kind == NetKind.LOCAL }.map { it.handle }

    /** The interfaces of the local network (Wi-Fi, Ethernet, a settled hotspot), for multicast membership. */
    fun localInterfaceNames(): Set<String> = view.let { v -> v.nets.filter { it.kind == NetKind.LOCAL }.flatMap { it.interfaces }.toSet() + v.hotspots }

    fun routeFor(destination: InetAddress, scope: String? = null): Route<Network> =
        view.let { LocalRoutes.routeFor(destination, it.interfaces, it.nets, it.hotspots, scope) }

    /** Ties [socket] to [network]; false if that fails, and then the socket must not be used. */
    fun bind(socket: Socket, network: Network): Boolean = tie { network.bindSocket(socket) }

    fun bind(socket: DatagramSocket, network: Network): Boolean = tie { network.bindSocket(socket) }

    private fun tie(bind: () -> Unit): Boolean = try {
        bind()
        true
    } catch (e: IOException) {
        // The network has just gone away, or a VPN that lets no app go around it refused: either way the
        // socket is not used (an untied socket would follow the default network). Offers try again.
        false
    } catch (e: RuntimeException) {
        false
    }

    val outgoingRoute = OutgoingRoute { socket, host, port ->
        refresh()
        val literal = LocalRoutes.literal(host)
        if (literal != null) {
            when (val r = routeFor(literal.address, literal.scope)) {
                is Route.Via -> if (!bind(socket, r.network)) throw IOException("could not use the network to $host")
                Route.System -> Unit
                Route.Refused -> throw IOException("$host is not on this Wi-Fi: only mobile data or a VPN could reach it")
            }
            return@OutgoingRoute InetSocketAddress(scoped(literal), port)
        }
        // A name: looked up on each local network in turn (an IPv4 answer first), never over mobile data.
        for (n in localNetworks()) {
            val address = try {
                n.getAllByName(host).let { all -> all.firstOrNull { it is Inet4Address } ?: all.firstOrNull() }
            } catch (e: UnknownHostException) {
                null
            } ?: continue
            if (!bind(socket, n)) continue
            return@OutgoingRoute InetSocketAddress(address, port)
        }
        throw UnknownHostException("$host is not known on this Wi-Fi")
    }

    val inboundFilter = InboundFilter { _, local ->
        refresh()
        view.let { LocalRoutes.inboundAllowed(local, it.interfaces, it.nets, it.hotspots) }
    }

    /** Whether a beacon from [source] is worth listing: only from a device GrabDrop could reach. */
    fun reachable(source: InetAddress): Boolean = routeFor(LocalRoutes.unmapped(source), scopeOf(source)) != Route.Refused

    /** A link-local IPv6 address needs its interface to be connected to; any other address is used as it is. */
    private fun scoped(l: LocalRoutes.Literal): InetAddress {
        val v6 = l.address as? Inet6Address ?: return l.address
        val scope = l.scope ?: return v6
        return runCatching { NetworkInterface.getByName(scope)?.let { Inet6Address.getByAddress(null, v6.address, it) } }.getOrNull() ?: v6
    }

    private fun scopeOf(a: InetAddress): String? = (a as? Inet6Address)?.let { v6 ->
        v6.scopedInterface?.name ?: v6.scopeId.takeIf { it > 0 }?.let { id -> runCatching { NetworkInterface.getByIndex(id)?.name }.getOrNull() }
    }

    private fun systemNets(): List<SystemNet<Network>> {
        val cm = cm ?: return emptyList()
        return try {
            // getAllNetworks lists background networks too (mobile data kept up behind the Wi-Fi), which
            // network callbacks do not report to apps without CHANGE_NETWORK_STATE.
            @Suppress("DEPRECATION")
            val all = cm.allNetworks
            all.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                val lp = cm.getLinkProperties(n) ?: return@mapNotNull null
                SystemNet(
                    handle = n,
                    kind = kindOf(caps),
                    interfaces = setOfNotNull(lp.interfaceName),
                    subnets = lp.linkAddresses.map { Subnet(it.address, it.prefixLength) },
                    routes = lp.routes.mapNotNull { r -> r.destination?.let { Subnet(it.address, it.prefixLength) } },
                )
            }
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    companion object {
        fun kindOf(caps: NetworkCapabilities): NetKind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetKind.VPN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetKind.MOBILE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetKind.LOCAL
            else -> NetKind.OTHER  // Bluetooth tethering, Wi-Fi Aware, satellite and the like: not used
        }

        fun interfaces(): List<Iface> = try {
            (NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()).map { ni ->
                Iface(
                    name = ni.name,
                    up = ni.isUp,
                    loopback = ni.isLoopback,
                    addresses = ni.interfaceAddresses.mapNotNull { ia -> ia.address?.let { Subnet(it, ia.networkPrefixLength.toInt()) to ia.broadcast } },
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
