package app.grabdrop.net

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which interfaces are the local network and which network a connection goes over, from what Android
 * reports. The cases are the shapes real phones and the emulator report (Nov 12): a carrier handing out a
 * private 10.x address, an emulator whose mobile data is a 10.0.2.x network beside its Wi-Fi, a phone's own
 * hotspot (an interface no listed network owns), a Wi-Fi coming up or going away (the same, for a moment),
 * a VPN, and a Wi-Fi with no internet.
 */
class LocalRoutesTest {
    private fun ip(s: String): InetAddress = InetAddress.getByName(s)
    private fun subnet(s: String): Subnet = s.split('/').let { (a, p) -> Subnet(ip(a), p.toInt()) }
    private fun iface(name: String, cidr: String, broadcast: String?, up: Boolean = true) = Iface(name, up, false, listOf(subnet(cidr) to broadcast?.let(::ip)))
    private fun net(handle: String, kind: NetKind, iface: String, cidr: String, vararg routes: String) =
        SystemNet(handle, kind, setOf(iface), listOf(subnet(cidr)), routes.map(::subnet) + subnet(cidr))

    private val loopback = Iface("lo", true, true, listOf(subnet("127.0.0.1/8") to null))
    private val wlan = iface("wlan0", "192.168.1.20/24", "192.168.1.255")
    private val rmnet = iface("rmnet_data0", "10.34.5.6/30", "10.34.5.7")
    private val ap = iface("ap0", "192.168.43.1/24", "192.168.43.255")
    private val wifi = net("wifi", NetKind.LOCAL, "wlan0", "192.168.1.20/24", "0.0.0.0/0")
    private val mobile = net("mobile", NetKind.MOBILE, "rmnet_data0", "10.34.5.6/30", "0.0.0.0/0")
    private val none = emptySet<String>()

    // The emulator: Wi-Fi 10.0.2.16/24 and mobile data 10.0.2.15/24 share a subnet; this computer is 10.0.2.2.
    private val emuEth0 = iface("eth0", "10.0.2.15/24", "10.0.2.255")
    private val emuWlan0 = iface("wlan0", "10.0.2.16/24", "10.0.2.255")
    private val emuMobile = net("mobile", NetKind.MOBILE, "eth0", "10.0.2.15/24", "0.0.0.0/0")
    private val emuWifi = net("wifi", NetKind.LOCAL, "wlan0", "10.0.2.16/24", "0.0.0.0/0")

    // ------------------------------------------------------------------ which interfaces are local

    @Test
    fun mobileDataIsNeverTheLocalNetworkEvenWithAPrivateAddress() {
        val local = LocalRoutes.localNetwork(listOf(loopback, wlan, rmnet), listOf(wifi, mobile), none)
        assertEquals(listOf(ip("192.168.1.20")), local.addresses)
        assertTrue("nothing for the shared socket to broadcast to: the Wi-Fi gets a socket of its own", local.broadcasts.isEmpty())
    }

    @Test
    fun onMobileDataAloneThePhoneIsOffTheLocalNetwork() {
        val local = LocalRoutes.localNetwork(listOf(loopback, emuEth0), listOf(emuMobile), none)
        assertFalse(local.onLocalNetwork)
        assertTrue(local.broadcasts.isEmpty())
    }

    @Test
    fun aWifiSharingASubnetWithMobileDataGetsNoSharedSocketBroadcast() {
        // A broadcast to 10.0.2.255 from the shared socket may leave by eth0, mobile data: none is sent.
        val local = LocalRoutes.localNetwork(listOf(emuEth0, emuWlan0), listOf(emuMobile, emuWifi), none)
        assertEquals(listOf(ip("10.0.2.16")), local.addresses)
        assertTrue(local.broadcasts.isEmpty())
    }

    @Test
    fun aVpnIsNotTheLocalNetwork() {
        val tun = iface("tun0", "10.8.0.2/24", null)
        val local = LocalRoutes.localNetwork(listOf(wlan, tun), listOf(wifi, net("vpn", NetKind.VPN, "tun0", "10.8.0.2/24", "0.0.0.0/0")), none)
        assertEquals(listOf(ip("192.168.1.20")), local.addresses)
    }

    @Test
    fun aPhonesOwnHotspotIsTheLocalNetworkAndGetsItsBroadcast() {
        // Android lists no network for the interface it shares mobile data over; mobile data itself is listed.
        val local = LocalRoutes.localNetwork(listOf(ap, rmnet), listOf(mobile), setOf("ap0"))
        assertEquals(listOf(ip("192.168.43.1")), local.addresses)
        assertEquals(listOf(ip("192.168.43.255")), local.broadcasts)
    }

    @Test
    fun anUnownedInterfaceThatHasNotSettledIsNotLocal() {
        // A Wi-Fi going away: wlan0 still has its address, Android no longer lists its network.
        val local = LocalRoutes.localNetwork(listOf(emuEth0, emuWlan0), listOf(emuMobile), none)
        assertFalse(local.onLocalNetwork)
        assertTrue(local.broadcasts.isEmpty())
    }

    @Test
    fun withoutAListFromTheSystemOnlySettledHotspotsCount() {
        // No network listed (none up, or the query failed): a hotspot with its data off is still found once
        // settled, and an empty list never lets mobile data back in.
        val local = LocalRoutes.localNetwork(listOf(loopback, rmnet, ap), emptyList(), setOf("ap0"))
        assertEquals(listOf(ip("192.168.43.1")), local.addresses)
        assertEquals(listOf(ip("192.168.43.255")), local.broadcasts)
        assertFalse(LocalRoutes.localNetwork(listOf(loopback, rmnet, ap), emptyList(), none).onLocalNetwork)
        assertEquals("a mobile-looking name never settles", none, UnlistedInterfaces(0).settled(listOf(rmnet), emptyList(), 1_000))
    }

    @Test
    fun aListedWifiCountsWhateverItsRange() {
        // Some Wi-Fi networks use 100.64.x, which is not a private range: Android says it is the Wi-Fi.
        val cgnat = iface("wlan0", "100.72.3.9/16", "100.72.255.255")
        val local = LocalRoutes.localNetwork(listOf(cgnat), listOf(net("wifi", NetKind.LOCAL, "wlan0", "100.72.3.9/16", "0.0.0.0/0")), none)
        assertEquals(listOf(ip("100.72.3.9")), local.addresses)
    }

    @Test
    fun aDownInterfaceAndPublicAddressesDoNotCount() {
        val down = iface("wlan1", "192.168.7.3/24", "192.168.7.255", up = false)
        val public = iface("eth1", "203.0.113.9/24", "203.0.113.255")
        assertFalse(LocalRoutes.localNetwork(listOf(down, public), emptyList(), none).onLocalNetwork)
    }

    // ------------------------------------------------------------------ telling a hotspot from a Wi-Fi in passing

    @Test
    fun aWifiGoingAwayOrComingUpIsNotTakenForAHotspot() {
        val seen = UnlistedInterfaces(settleMs = 5_000)
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile, emuWifi), 0))
        // Android drops the Wi-Fi's network a moment before the interface loses its address...
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile), 1_000))
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile), 3_000))
        // ...then it is gone; coming back, it has its address a moment before Android lists the network.
        assertEquals(none, seen.settled(listOf(emuEth0), listOf(emuMobile), 4_000))
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile), 9_000))
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile), 11_000))
        assertEquals(none, seen.settled(listOf(emuEth0, emuWlan0), listOf(emuMobile, emuWifi), 12_000))
    }

    @Test
    fun aHotspotCountsOnceItHasStayedUnowned() {
        val seen = UnlistedInterfaces(settleMs = 5_000)
        assertEquals(none, seen.settled(listOf(ap, rmnet), listOf(mobile), 0))
        assertEquals(none, seen.settled(listOf(ap, rmnet), listOf(mobile), 4_999))
        assertEquals(setOf("ap0"), seen.settled(listOf(ap, rmnet), listOf(mobile), 5_000))
        // Switched off and on again: it settles afresh.
        assertEquals(none, seen.settled(listOf(rmnet), listOf(mobile), 6_000))
        assertEquals(none, seen.settled(listOf(ap, rmnet), listOf(mobile), 7_000))
        assertEquals(setOf("ap0"), seen.settled(listOf(ap, rmnet), listOf(mobile), 12_000))
    }

    @Test
    fun anInterfaceANetworkOwnedLatelyWaitsBeforeItCanCount() {
        // On a phone without Wi-Fi and hotspot at once, the hotspot may reuse wlan0 once the Wi-Fi is off.
        val seen = UnlistedInterfaces(settleMs = 5_000)
        seen.settled(listOf(wlan), listOf(wifi), 0)
        assertEquals(none, seen.settled(listOf(wlan), emptyList(), 2_000))
        assertEquals(none, seen.settled(listOf(wlan), emptyList(), 6_999))
        assertEquals(setOf("wlan0"), seen.settled(listOf(wlan), emptyList(), 7_000))
    }

    @Test
    fun mobileVirtualAndBluetoothInterfacesNeverCountAsHotspots() {
        val seen = UnlistedInterfaces(settleMs = 0)
        val names = listOf("rmnet_data2", "ccmni1", "radio0", "tun1", "v4-rmnet_data0", "dummy0", "bt-pan", "ppp0")
        val ifaces = names.mapIndexed { i, n -> iface(n, "10.9.$i.2/24", "10.9.$i.255") }
        assertEquals(none, seen.settled(ifaces, listOf(mobile), 1_000))
        for (n in listOf("ap0", "swlan0", "wlan1", "softap0", "rndis0", "p2p-wlan0-0")) assertFalse(n, LocalRoutes.looksMobileOrVirtual(n))
    }

    // ------------------------------------------------------------------ which network a connection takes

    @Test
    fun anAddressOnTheWifiGoesOverTheWifi() {
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("192.168.1.40"), listOf(wlan, rmnet), listOf(mobile, wifi), none))
    }

    @Test
    fun onAWifiWithoutInternetTheWifiStillCarriesItWhateverTheDefaultNetwork() {
        // The order Android lists networks in, or which is the default, does not matter: the Wi-Fi owns the subnet.
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("192.168.1.40"), listOf(wlan, rmnet), listOf(mobile, wifi), none))
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("192.168.1.40"), listOf(wlan, rmnet), listOf(wifi, mobile), none))
    }

    @Test
    fun whenMobileDataSharesTheSubnetTheWifiStillWins() {
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("10.0.2.2"), listOf(emuEth0, emuWlan0), listOf(emuMobile, emuWifi), none))
    }

    @Test
    fun onMobileDataAloneNothingIsSent() {
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("10.0.2.2"), listOf(emuEth0), listOf(emuMobile), none))
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("192.168.1.40"), listOf(rmnet), listOf(mobile), none))
    }

    @Test
    fun whileAWifiIsComingUpOrGoingAwayNothingIsSentUntilItIsListed() {
        // wlan0 has its address but no listed network and has not settled: not a hotspot, so refused, not
        // left to the system (whose default network, mobile data, would carry it).
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("10.0.2.2"), listOf(emuEth0, emuWlan0), listOf(emuMobile), none))
    }

    @Test
    fun nothingGoesThroughAVpnInstead() {
        val nets = listOf(net("vpn", NetKind.VPN, "tun0", "10.8.0.2/24", "0.0.0.0/0"), mobile)
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("192.168.1.40"), listOf(iface("tun0", "10.8.0.2/24", null), rmnet), nets, none))
    }

    @Test
    fun anAddressOnThePhonesOwnHotspotIsLeftToTheSystemOnceItHasSettled() {
        assertEquals(Route.System, LocalRoutes.routeFor(ip("192.168.43.77"), listOf(ap, rmnet), listOf(mobile), setOf("ap0")))
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("192.168.43.77"), listOf(ap, rmnet), listOf(mobile), none))
    }

    @Test
    fun anAddressBehindTheRouterGoesOverTheWifiNotMobileData() {
        val office = net("wifi", NetKind.LOCAL, "wlan0", "10.30.0.20/16", "10.20.0.0/16", "0.0.0.0/0")
        val wlanOffice = iface("wlan0", "10.30.0.20/16", "10.30.255.255")
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("10.20.0.5"), listOf(wlanOffice, rmnet), listOf(mobile, office), none))
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(ip("172.16.9.9"), listOf(wlanOffice, rmnet), listOf(mobile, office), none))
    }

    @Test
    fun loopbackIsLeftToTheSystemAndAMissingListOpensNothingButSettledHotspots() {
        assertEquals(Route.System, LocalRoutes.routeFor(ip("127.0.0.1"), listOf(loopback), listOf(mobile), none))
        assertEquals(Route.Refused, LocalRoutes.routeFor(ip("192.168.1.40"), listOf(wlan), emptyList<SystemNet<String>>(), none))
        assertEquals(Route.System, LocalRoutes.routeFor(ip("192.168.43.9"), listOf(ap), emptyList<SystemNet<String>>(), setOf("ap0")))
    }

    @Test
    fun anIpv6LinkLocalAddressGoesOverTheInterfaceItsScopeNames() {
        val fe80 = ip("fe80::1")
        val nets = listOf(mobile, wifi, net("eth", NetKind.LOCAL, "eth0", "192.168.9.2/24", "0.0.0.0/0"))
        assertEquals(Route.Via("eth"), LocalRoutes.routeFor(fe80, listOf(wlan, rmnet), nets, none, scope = "eth0"))
        assertEquals(Route.Via("wifi"), LocalRoutes.routeFor(fe80, listOf(wlan, rmnet), nets, none, scope = "wlan0"))
        assertEquals(Route.System, LocalRoutes.routeFor(fe80, listOf(ap, rmnet), listOf(mobile), setOf("ap0"), scope = "ap0"))
        assertEquals(Route.Refused, LocalRoutes.routeFor(fe80, listOf(wlan, rmnet), nets, none, scope = "rmnet_data0"))
        assertEquals(Route.Refused, LocalRoutes.routeFor(fe80, listOf(rmnet), listOf(mobile), none))
    }

    // ------------------------------------------------------------------ who may connect in

    @Test
    fun onlyConnectionsThatArrivedOverTheLocalNetworkAreKept() {
        val v6 = Iface("rmnet_data0", true, false, listOf(subnet("2a02:6b8::1234/64") to null))
        val ifaces = listOf(loopback, wlan, rmnet, ap, v6)
        val nets = listOf(wifi, mobile)
        assertTrue(LocalRoutes.inboundAllowed(ip("192.168.1.20"), ifaces, nets, none))
        // As a dual-stack socket reports it: an IPv6 address carrying 192.168.1.20 (getByName would unwrap it).
        val mapped = java.net.Inet6Address.getByAddress(null, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -64, -88, 1, 20), -1)
        assertTrue("an IPv4 address reported in IPv6 form", LocalRoutes.inboundAllowed(mapped, ifaces, nets, none))
        assertTrue("adb's port forwards end at loopback", LocalRoutes.inboundAllowed(ip("127.0.0.1"), ifaces, nets, none))
        assertFalse("mobile data's own address", LocalRoutes.inboundAllowed(ip("10.34.5.6"), ifaces, nets, none))
        assertFalse("a public IPv6 address on mobile data", LocalRoutes.inboundAllowed(ip("2a02:6b8::1234"), ifaces, nets, none))
        assertFalse("a hotspot not yet settled", LocalRoutes.inboundAllowed(ip("192.168.43.1"), ifaces, nets, none))
        assertTrue("a settled hotspot", LocalRoutes.inboundAllowed(ip("192.168.43.1"), ifaces, nets, setOf("ap0")))
    }

    @Test
    fun subnetsMatchOnTheirPrefixOnly() {
        assertTrue(subnet("192.168.1.20/24").contains(ip("192.168.1.255")))
        assertFalse(subnet("192.168.1.20/24").contains(ip("192.168.2.1")))
        assertTrue(subnet("10.34.5.6/30").contains(ip("10.34.5.4")))
        assertFalse(subnet("10.34.5.6/30").contains(ip("10.34.5.8")))
        assertTrue(subnet("0.0.0.0/0").contains(ip("8.8.8.8")))
        assertFalse("an IPv4 route never matches an IPv6 address", subnet("0.0.0.0/0").contains(ip("::1")))
        assertTrue(subnet("10.0.0.0/9").contains(ip("10.127.255.255")))
        assertFalse(subnet("10.0.0.0/9").contains(ip("10.128.0.0")))
    }

    @Test
    fun onlyLiteralIpv4AddressesAreParsedWithoutALookup() {
        assertEquals(ip("192.168.1.40"), LocalRoutes.ipv4Literal("192.168.1.40"))
        assertEquals(ip("10.0.2.2"), LocalRoutes.ipv4Literal(" 10.0.2.2 "))
        for (notOne in listOf("desk.local", "192.168.1", "192.168.1.256", "1.2.3.4.5", "1..2.3", "-1.2.3.4", "0x7f.0.0.1", "", "::1")) {
            assertNull(notOne, LocalRoutes.ipv4Literal(notOne))
        }
    }

    @Test
    fun ipv6LiteralsAreParsedByHandWithTheirScope() {
        assertEquals(LocalRoutes.Literal(ip("fe80::1"), "wlan0"), LocalRoutes.literal("fe80::1%wlan0"))
        assertEquals(LocalRoutes.Literal(ip("2001:db8::5"), null), LocalRoutes.literal("[2001:db8::5]"))
        assertEquals(LocalRoutes.Literal(ip("1:2:3:4:5:6:7:8"), null), LocalRoutes.literal("1:2:3:4:5:6:7:8"))
        assertEquals(LocalRoutes.Literal(ip("::"), null), LocalRoutes.literal("::"))
        assertEquals("an IPv4 address written as IPv6 comes back as IPv4", LocalRoutes.Literal(ip("192.168.1.1"), null), LocalRoutes.literal("::ffff:192.168.1.1"))
        assertEquals(LocalRoutes.Literal(ip("10.0.2.2"), null), LocalRoutes.literal("10.0.2.2"))
        // Anything else is a name, looked up on a local network: never handed to InetAddress.getByName,
        // which on Android looks up what it cannot parse over the default network.
        for (notOne in listOf("desk.local", "a:b", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", ":::", "1::2::3", "fe80::zz", "12345::1", "fe80::1%wl an0", "")) {
            assertNull(notOne, LocalRoutes.literal(notOne))
        }
    }
}
