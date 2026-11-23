package app.grabdrop.core.trust

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrustStoreTest {
    private val id = "0123456789abcdef"
    private val spki = id + "0".repeat(48)

    @Test
    fun verifiesPinnedKeys() {
        val saved = ArrayList<List<PairedDevice>>()
        val store = TrustStore(onChange = { saved.add(it) })
        assertEquals(TrustDecision.UNKNOWN, store.verify(id, spki))
        store.add(PairedDevice(id, "Phone", spki, 5))
        assertEquals(TrustDecision.PAIRED, store.verify(id, spki))
        assertEquals(TrustDecision.KEY_MISMATCH, store.verify(id, id + "1".repeat(48)))
        assertTrue(store.isPaired(id))
        store.rename(id, "Renamed")
        assertEquals("Renamed", store.get(id)!!.name)
        store.rename(id, "Renamed") // no change, no save
        store.rename(id, " ")
        store.rename("ffffffffffffffff", "nobody")
        assertTrue(store.remove(id))
        assertFalse(store.remove(id))
        assertNull(store.get(id))
        assertEquals(3, saved.size, "add, rename, remove each persist once")
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val list = listOf(PairedDevice(id, "Ana \"quoted\" 🙂", spki, 123), PairedDevice("fedcba9876543210", "B", "fedcba9876543210" + "a".repeat(48), 9))
        assertEquals(list, TrustStore.decode(TrustStore.encode(list)))
        assertEquals(list, TrustStore(list).all())
    }

    @Test
    fun corruptStorageLosesOnlyTheBadEntries() {
        assertEquals(emptyList(), TrustStore.decode("not json"))
        assertEquals(emptyList(), TrustStore.decode("{\"devices\":5}"))
        val mixed = """{"version":1,"devices":[{"id":"$id","name":"ok","spki":"$spki","pairedAt":1},{"id":"BAD","name":"x","spki":"y","pairedAt":1},{"name":"missing id"}]}"""
        assertEquals(listOf(PairedDevice(id, "ok", spki, 1)), TrustStore.decode(mixed))
    }

    @Test
    fun pairedDeviceValidates() {
        assertFailsWith<IllegalArgumentException> { PairedDevice("short", "n", spki, 1) }
        assertFailsWith<IllegalArgumentException> { PairedDevice(id, "n", "abc", 1) }
        assertFailsWith<IllegalArgumentException> { PairedDevice(id, "n", "f".repeat(64), 1) }
    }
}
