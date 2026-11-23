package app.grabdrop.core.peers

import app.grabdrop.core.util.ManualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BeaconTest {
    private val id = "0123456789abcdef"

    @Test
    fun roundTrip() {
        for (flags in listOf(false to false, true to false, false to true, true to true)) {
            val b = Beacon(id, "Ana's Pixel 🙂", 53318, flags.first, flags.second)
            assertEquals(b, Beacon.decode(b.encode()))
        }
        assertEquals(Beacon(id, "", 1, false, false), Beacon.decode(Beacon(id, "", 1, false, false).encode()))
    }

    @Test
    fun longNamesAreCutAtACharacterBoundary() {
        val b = Beacon(id, "🙂".repeat(30), 1, false, false)
        val decoded = Beacon.decode(b.encode())!!
        assertEquals("🙂".repeat(15), decoded.name) // 15 x 4 bytes = 60 <= 63
        assertTrue(b.encode().size <= 16 + Beacon.MAX_NAME_BYTES)
        assertEquals("a".repeat(63), Beacon.decode(Beacon(id, "a".repeat(100), 1, false, false).encode())!!.name)
    }

    @Test
    fun rejectsAnythingMalformed() {
        val good = Beacon(id, "phone", 9, false, false).encode()
        assertNotNull(Beacon.decode(good))
        assertNull(Beacon.decode(good.copyOf(15)), "too short")
        assertNull(Beacon.decode(ByteArray(0)))
        assertNull(Beacon.decode(good.copyOf().also { it[0] = 'X'.code.toByte() }), "bad magic")
        assertNull(Beacon.decode(good.copyOf().also { it[5] = 0; it[6] = 0 }), "port 0")
        assertNull(Beacon.decode(good.copyOf().also { it[15] = 64 }), "name length over the limit")
        assertNull(Beacon.decode(good.copyOf().also { it[15] = 10 }), "name length past the end")
        val badUtf8 = good.copyOf().also { it[16] = 0xc3.toByte(); it[17] = 0x28 }
        assertNull(Beacon.decode(badUtf8))
        assertNull(Beacon.decode(good, good.size + 5), "length beyond the buffer")
        assertNotNull(Beacon.decode(good + byteArrayOf(1, 2, 3)), "trailing bytes from a future version are ignored")
    }

    @Test
    fun displayNameStripsSpoofingCharacters() {
        assertEquals("Bob's phone", Beacon.displayName("  Bob's‮ phone\u0000 "))
        assertEquals("ab", Beacon.displayName("a‏b"))
    }

    @Test
    fun constructorValidates() {
        assertFailsWith<IllegalArgumentException> { Beacon("XYZ", "n", 1, false, false) }
        assertFailsWith<IllegalArgumentException> { Beacon(id, "n", 0, false, false) }
        assertFailsWith<IllegalArgumentException> { PeerEndpoint("", 1) }
        assertFailsWith<IllegalArgumentException> { PeerEndpoint("h", 70000) }
        assertEquals("[fe80::1]:5", PeerEndpoint("fe80::1", 5).toString())
        assertEquals("10.0.0.2:5", PeerEndpoint("10.0.0.2", 5).toString())
    }
}

class PeerRegistryTest {
    private val self = "ffffffffffffffff"
    private val a = "aaaaaaaaaaaaaaaa"
    private val b = "bbbbbbbbbbbbbbbb"

    @Test
    fun mergesSightingsByDevice() {
        val clock = ManualClock(0)
        val r = PeerRegistry(self, clock, expiryMs = 1_000)
        r.sighting(a, "Zed", PeerEndpoint("10.0.0.2", 1), PeerSource.BEACON, everyoneMode = true, receivingOff = false)
        r.sighting(a, "Zed", PeerEndpoint("10.0.0.2", 1), PeerSource.NSD)
        r.sighting(b, "amy", PeerEndpoint("10.0.0.3", 1), PeerSource.BEACON)
        val peers = r.peers.value
        assertEquals(listOf("amy", "Zed"), peers.map { it.name }, "sorted case-insensitively")
        val zed = r.get(a)!!
        assertEquals(setOf(PeerSource.BEACON, PeerSource.NSD), zed.sources)
        assertEquals(1, zed.endpoints.size)
        assertTrue(zed.everyoneMode)
    }

    @Test
    fun ignoresItselfAndInvalidIds() {
        val r = PeerRegistry(self, ManualClock())
        r.sighting(self, "me", PeerEndpoint("10.0.0.1", 1), PeerSource.BEACON)
        r.sighting("not-an-id", "x", PeerEndpoint("10.0.0.1", 1), PeerSource.BEACON)
        r.addManual(self, "me", PeerEndpoint("10.0.0.1", 1))
        assertTrue(r.peers.value.isEmpty())
    }

    @Test
    fun keepsTheFourMostRecentEndpoints() {
        val clock = ManualClock(0)
        val r = PeerRegistry(self, clock)
        for (i in 1..6) {
            clock.advance(10)
            r.sighting(a, "A", PeerEndpoint("10.0.0.$i", 1), PeerSource.BEACON)
        }
        assertEquals(listOf("10.0.0.6", "10.0.0.5", "10.0.0.4", "10.0.0.3"), r.get(a)!!.endpoints.map { it.host })
        clock.advance(10)
        r.sighting(a, "A", PeerEndpoint("10.0.0.3", 1), PeerSource.BEACON)
        assertEquals("10.0.0.3", r.get(a)!!.endpoints.first().host, "a fresh sighting moves to the front")
    }

    @Test
    fun expiresSilentPeers() {
        val clock = ManualClock(0)
        val r = PeerRegistry(self, clock, expiryMs = 1_000)
        r.sighting(a, "A", PeerEndpoint("10.0.0.2", 1), PeerSource.BEACON)
        clock.advance(999)
        r.prune()
        assertNotNull(r.get(a))
        clock.advance(2)
        r.prune()
        assertNull(r.get(a))
    }

    @Test
    fun manualPeersNeverExpire() {
        val clock = ManualClock(0)
        val r = PeerRegistry(self, clock, expiryMs = 1_000)
        r.addManual(a, "Desk PC", PeerEndpoint("192.168.1.10", 53318))
        clock.advance(60_000)
        r.prune()
        val p = r.get(a)!!
        assertTrue(p.manual)
        assertEquals("192.168.1.10", p.endpoints.single().host)
        r.removeManual(a)
        assertNull(r.get(a))
    }

    @Test
    fun lostRemovesOnlyThatSource() {
        val r = PeerRegistry(self, ManualClock(0))
        r.sighting(a, "A", PeerEndpoint("10.0.0.2", 1), PeerSource.BEACON)
        r.sighting(a, "A", PeerEndpoint("10.0.0.2", 1), PeerSource.NSD)
        r.lost(a, PeerSource.NSD)
        assertEquals(setOf(PeerSource.BEACON), r.get(a)!!.sources)
        r.lost(a, PeerSource.BEACON)
        assertNull(r.get(a))
    }

    @Test
    fun blankNamesDoNotOverwriteKnownNames() {
        val r = PeerRegistry(self, ManualClock(0))
        r.sighting(a, "Known", PeerEndpoint("10.0.0.2", 1), PeerSource.BEACON)
        r.sighting(a, " ", PeerEndpoint("10.0.0.2", 1), PeerSource.INBOUND)
        assertEquals("Known", r.get(a)!!.name)
    }
}
