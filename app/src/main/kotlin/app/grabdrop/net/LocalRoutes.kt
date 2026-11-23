package app.grabdrop.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** What the system says a network is. Only Wi-Fi and Ethernet are local; GrabDrop never uses the others. */
enum class NetKind { LOCAL, MOBILE, VPN, OTHER }

/** An address and its prefix length, as in 192.168.1.20/24. */
data class Subnet(val address: InetAddress, val prefix: Int) {
    fun contains(other: InetAddress): Boolean {
        val a = address.address
        val b = other.address
        if (a.size != b.size) return false
        val bits = prefix.coerceIn(0, a.size * 8)
        val whole = bits / 8
        for (i in 0 until whole) if (a[i] != b[i]) return false
        val rest = bits % 8
        if (rest == 0) return true
        val mask = (0xff shl (8 - rest)) and 0xff
        return (a[whole].toInt() and mask) == (b[whole].toInt() and mask)
    }
}

/** One interface as the kernel reports it: each address with its subnet and broadcast address. */
data class Iface(val name: String, val up: Boolean, val loopback: Boolean, val addresses: List<Pair<Subnet, InetAddress?>>)

/** A network the system lists (a Wi-Fi, mobile data, a VPN...): its interfaces, own subnets and routes. */
data class SystemNet<N>(val handle: N, val kind: NetKind, val interfaces: Set<String>, val subnets: List<Subnet>, val routes: List<Subnet>)

sealed interface Route<out N> {
    /** Tie the connection to this Wi-Fi or Ethernet network. */
    data class Via<N>(val network: N) : Route<N>

    /** Leave it to the system: this phone's own hotspot (no listed network owns its interface), or itself. */
    data object System : Route<Nothing>

    /** Only mobile data or a VPN could reach it: GrabDrop does not send it. */
    data object Refused : Route<Nothing>
}

/**
 * Which interfaces count as the local network, and which network a connection goes over. Pure logic: the
 * Android side ([NetworkMonitor]) feeds it what ConnectivityManager and the kernel report.
 *
 * Local means a Wi-Fi or Ethernet network, or a phone's own hotspot (or Wi-Fi Direct group), which shows
 * up as an interface no listed network owns ([hotspots], settled by [UnlistedInterfaces]). Mobile data
 * and VPNs never count, even with a private address: many carriers hand out 10.x addresses, and an
 * emulator's mobile data is a 10.0.2.x network. Without a list from the system (no network up, or the
 * query failed), only settled hotspots count, never an interface named like mobile data: an empty list
 * must not let mobile data back in.
 *
 * [LocalNetwork.broadcasts] lists subnet broadcast addresses for the shared socket, and only a hotspot's:
 * the kernel picks a subnet broadcast's interface from its own table whatever socket sends it, so where
 * mobile data shares a subnet with the Wi-Fi (as on an emulator) the broadcast can leave over mobile
 * data. Wi-Fi and Ethernet networks get the all-networks broadcast through a socket tied to each instead,
 * the same frame on the air.
 */
object LocalRoutes {
    fun localNetwork(interfaces: List<Iface>, nets: List<SystemNet<*>>, hotspots: Set<String>): LocalNetwork {
        val local = nets.filter { it.kind == NetKind.LOCAL }.flatMap { it.interfaces }.toSet()
        val addresses = ArrayList<InetAddress>()
        val broadcasts = ArrayList<InetAddress>()
        for (ni in interfaces) {
            if (!ni.up || ni.loopback) continue
            val listed = ni.name in local
            val hotspot = !listed && ni.name in hotspots
            if (!listed && !hotspot) continue
            for ((subnet, broadcast) in ni.addresses) {
                val a = subnet.address as? Inet4Address ?: continue
                if (a.isLoopbackAddress) continue
                // A listed Wi-Fi is local whatever its range (some use 100.64.x); an unlisted interface only
                // with a private or link-local address.
                if (hotspot && !a.isSiteLocalAddress && !a.isLinkLocalAddress) continue
                addresses.add(a)
                if (hotspot) broadcast?.let { broadcasts.add(it) }
            }
        }
        return LocalNetwork(addresses.distinct(), broadcasts.distinct())
    }

    /**
     * [scope]: for an IPv6 link-local destination (fe80::, as DNS-SD can report), the interface it was
     * given with (fe80::1%wlan0); every interface has a link-local subnet, so only the scope tells them apart.
     */
    fun <N> routeFor(destination: InetAddress, interfaces: List<Iface>, nets: List<SystemNet<N>>, hotspots: Set<String>, scope: String? = null): Route<N> {
        if (destination.isLoopbackAddress) return Route.System
        val locals = nets.filter { it.kind == NetKind.LOCAL }
        if (destination is Inet6Address && destination.isLinkLocalAddress) {
            if (scope == null) return locals.firstOrNull()?.let { Route.Via(it.handle) } ?: Route.Refused
            locals.firstOrNull { scope in it.interfaces }?.let { return Route.Via(it.handle) }
            return if (scope in hotspots) Route.System else Route.Refused
        }
        // On a Wi-Fi's or Ethernet's own subnet: straight there (even when mobile data shares the subnet,
        // as on an emulator, or is the phone's default network because the Wi-Fi has no internet).
        locals.firstOrNull { n -> n.subnets.any { it.contains(destination) } }?.let { return Route.Via(it.handle) }
        // On this phone's own hotspot: the system routes a hotspot's subnet to it, whatever the default network.
        val hotspot = interfaces.any { ni -> ni.up && !ni.loopback && ni.name in hotspots && ni.addresses.any { (s, _) -> s.contains(destination) } }
        if (hotspot) return Route.System
        // Behind a router the Wi-Fi knows a route to, then through the Wi-Fi's own default route.
        locals.firstOrNull { n -> n.routes.any { it.prefix > 0 && it.contains(destination) } }?.let { return Route.Via(it.handle) }
        locals.firstOrNull { n -> n.routes.any { it.prefix == 0 && it.address.address.size == destination.address.size } }?.let { return Route.Via(it.handle) }
        return Route.Refused
    }

    /**
     * Whether a connection that reached [local], one of this phone's own addresses, came over the local
     * network: loopback (adb's port forwards end there), or an address of a listed Wi-Fi or Ethernet
     * interface or of a settled hotspot. Not mobile data (a public IPv6 address can be reachable there),
     * not a VPN.
     */
    fun inboundAllowed(local: InetAddress, interfaces: List<Iface>, nets: List<SystemNet<*>>, hotspots: Set<String>): Boolean {
        val address = unmapped(local)
        if (address.isLoopbackAddress) return true
        val names = nets.filter { it.kind == NetKind.LOCAL }.flatMap { it.interfaces }.toSet() + hotspots
        return interfaces.any { ni -> ni.up && ni.name in names && ni.addresses.any { (s, _) -> s.address == address } }
    }

    /** An IPv4 address carried in IPv6 (::ffff:a.b.c.d), as a dual-stack socket may report it, back as IPv4. */
    fun unmapped(a: InetAddress): InetAddress {
        val b = a.address
        if (a is Inet6Address && b.size == 16 && b.copyOfRange(0, 10).all { it == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()) {
            return InetAddress.getByAddress(b.copyOfRange(12, 16))
        }
        return a
    }

    /** A literal address, and for IPv6 its scope: the interface after %, as in fe80::1%wlan0. */
    data class Literal(val address: InetAddress, val scope: String?)

    /**
     * A literal address, parsed here by hand: dotted-quad IPv4, or IPv6 (possibly in brackets, possibly
     * scoped). Null for anything else, which is then a name looked up on each local network. Never
     * InetAddress.getByName: on Android it looks up whatever it cannot parse, over the default network.
     */
    fun literal(host: String): Literal? {
        ipv4Literal(host)?.let { return Literal(it, null) }
        val h = host.trim().removePrefix("[").removeSuffix("]")
        val scope = h.substringAfter('%', "").ifEmpty { null }
        if (scope != null && scope.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_.-") }) return null
        val bytes = ipv6Bytes(h.substringBefore('%')) ?: return null
        return Literal(InetAddress.getByAddress(bytes), scope)  // an IPv4-mapped address comes back as IPv4
    }

    private fun ipv6Bytes(text: String): ByteArray? {
        if (':' !in text) return null
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun words(part: String, ipv4Last: Boolean): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val items = part.split(':')
            val out = ArrayList<Int>()
            for ((i, item) in items.withIndex()) {
                if (ipv4Last && i == items.lastIndex && '.' in item) {
                    val v4 = ipv4Literal(item)?.address ?: return null
                    out += ((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff)
                    out += ((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff)
                } else {
                    if (item.isEmpty() || item.length > 4 || !item.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    out += item.toInt(16)
                }
            }
            return out
        }
        val head = words(halves[0], ipv4Last = halves.size == 1) ?: return null
        val tail = if (halves.size == 2) words(halves[1], ipv4Last = true) ?: return null else emptyList()
        val gap = 8 - head.size - tail.size
        if (if (halves.size == 2) gap < 1 else gap != 0) return null
        val all = head + List(gap) { 0 } + tail
        return ByteArray(16) { i -> (if (i % 2 == 0) all[i / 2] shr 8 else all[i / 2]).toByte() }
    }

    /**
     * Interface names that are mobile data, virtual, or Bluetooth tethering on Android phones and
     * emulators: never a hotspot GrabDrop uses (it uses no Bluetooth, not even Bluetooth's IP link).
     */
    fun looksMobileOrVirtual(name: String): Boolean =
        NOT_HOTSPOT_PREFIXES.any { name.startsWith(it) }

    private val NOT_HOTSPOT_PREFIXES = listOf(
        "rmnet", "r_rmnet", "rev_rmnet", "ccmni", "ccemni", "ccinet", "pdp", "seth", "sipa", "wwan", "radio", "clat", "v4-",
        "tun", "ppp", "ipsec", "dummy", "ifb", "sit", "ip6tnl", "ip6gre", "gre", "veth", "bond", "lo", "bt-",
    )

    /** A literal IPv4 address, parsed without any name lookup; null for anything else. */
    fun ipv4Literal(host: String): InetAddress? {
        val parts = host.trim().split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toInt()
            if (v > 255) return null
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }
}

/**
 * Tells a phone's own hotspot from a Wi-Fi that is only coming up or going away. Either can be an
 * interface that is up with an address while no listed network owns it: a Wi-Fi gets its address a
 * moment before Android lists its network, and keeps it a moment after the network is gone. A hotspot
 * stays that way. So an unowned interface counts only once it has been up and unowned for [settleMs],
 * and owned by no network for [settleMs] before that; names of mobile data and virtual interfaces never
 * count. The emulator caught the difference: its Wi-Fi going away sent beacons over mobile data.
 */
class UnlistedInterfaces(private val settleMs: Long = 5_000) {
    private val firstUnowned = HashMap<String, Long>()
    private val lastOwned = HashMap<String, Long>()

    @Synchronized
    fun settled(interfaces: List<Iface>, nets: List<SystemNet<*>>, nowMs: Long): Set<String> {
        val owned = nets.flatMap { it.interfaces }.toSet()
        for (name in owned) {
            lastOwned[name] = nowMs
            firstUnowned.remove(name)
        }
        val candidates = interfaces.filter { it.up && !it.loopback && it.name !in owned && !LocalRoutes.looksMobileOrVirtual(it.name) }.map { it.name }.toSet()
        firstUnowned.keys.retainAll(candidates)  // down or gone: it starts over when it comes back
        val settled = HashSet<String>()
        for (name in candidates) {
            val since = firstUnowned.getOrPut(name) { nowMs }
            val owner = lastOwned[name]
            if (nowMs - since >= settleMs && (owner == null || nowMs - owner >= settleMs)) settled.add(name)
        }
        return settled
    }
}
