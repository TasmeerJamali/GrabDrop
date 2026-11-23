package app.grabdrop.core.peers

import app.grabdrop.core.util.Clock
import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Utf8
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The small UDP packet each device broadcasts on the local network to say "I'm here".
 *
 * Layout: "GDB1" magic, flags (1 byte), server port (2 bytes, big-endian), device id (8 bytes),
 * name length (1 byte), name (UTF-8, at most 63 bytes). Beacons are not authenticated; the
 * TLS connection that follows proves who a device really is.
 */
data class Beacon(
    val deviceId: String,
    val name: String,
    val port: Int,
    val everyoneMode: Boolean,
    val receivingOff: Boolean,
) {
    init {
        require(Hex.isLowerHex(deviceId, 16)) { "device id must be 16 lowercase hex chars" }
        require(port in 1..65535) { "port out of range" }
    }

    fun encode(): ByteArray {
        val nameBytes = truncatedName(name)
        val out = ByteArray(4 + 1 + 2 + 8 + 1 + nameBytes.size)
        MAGIC.copyInto(out, 0)
        out[4] = ((if (everyoneMode) FLAG_EVERYONE else 0) or (if (receivingOff) FLAG_RECEIVING_OFF else 0)).toByte()
        out[5] = (port ushr 8).toByte()
        out[6] = port.toByte()
        Hex.decode(deviceId).copyInto(out, 7)
        out[15] = nameBytes.size.toByte()
        nameBytes.copyInto(out, 16)
        return out
    }

    companion object {
        const val MAX_NAME_BYTES = 63
        private val MAGIC = byteArrayOf('G'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
        private const val FLAG_EVERYONE = 0x01
        private const val FLAG_RECEIVING_OFF = 0x02

        /** Returns null for anything that is not a well-formed beacon. Extra trailing bytes are ignored. */
        fun decode(packet: ByteArray, length: Int = packet.size): Beacon? {
            if (length < 16 || length > packet.size) return null
            for (i in 0 until 4) if (packet[i] != MAGIC[i]) return null
            val flags = packet[4].toInt() and 0xff
            val port = ((packet[5].toInt() and 0xff) shl 8) or (packet[6].toInt() and 0xff)
            if (port == 0) return null
            val id = Hex.encode(packet.copyOfRange(7, 15))
            val nameLength = packet[15].toInt() and 0xff
            if (nameLength > MAX_NAME_BYTES || 16 + nameLength > length) return null
            val name = try {
                Utf8.decodeStrict(packet, 16, nameLength)
            } catch (e: CharacterCodingException) {
                return null
            }
            return Beacon(id, displayName(name), port, flags and FLAG_EVERYONE != 0, flags and FLAG_RECEIVING_OFF != 0)
        }

        /** UTF-8 bytes of [name] cut to at most 63 bytes without splitting a character. */
        fun truncatedName(name: String): ByteArray {
            var end = 0
            var bytes = 0
            while (end < name.length) {
                val cp = name.codePointAt(end)
                val len = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + len > MAX_NAME_BYTES) break
                bytes += len
                end += Character.charCount(cp)
            }
            return name.substring(0, end).toByteArray(Charsets.UTF_8)
        }

        /** Strips control and bidi characters a remote device could use to spoof its name. */
        fun displayName(raw: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                i += Character.charCount(cp)
                val invisible = cp < 0x20 || cp in 0x7f..0x9f || cp in 0x202a..0x202e || cp in 0x2066..0x2069 ||
                    cp == 0x200e || cp == 0x200f || cp == 0x061c || cp == 0xfeff || cp in 0xd800..0xdfff
                if (!invisible) sb.appendCodePoint(cp)
            }
            return sb.toString().trim()
        }
    }
}

data class PeerEndpoint(val host: String, val port: Int) {
    init {
        require(host.isNotEmpty()) { "host must not be empty" }
        require(port in 1..65535) { "port out of range" }
    }

    override fun toString(): String = if (host.contains(':')) "[$host]:$port" else "$host:$port"
}

enum class PeerSource { BEACON, NSD, INBOUND, MANUAL }

data class Peer(
    val deviceId: String,
    val name: String,
    /** Most recently seen first. */
    val endpoints: List<PeerEndpoint>,
    val lastSeenMs: Long,
    val everyoneMode: Boolean,
    val receivingOff: Boolean,
    val sources: Set<PeerSource>,
    val manual: Boolean,
)

/**
 * Everything currently visible on the network, merged by device id across beacons, mDNS and
 * inbound connections. Entries expire when nothing has been heard from them for [expiryMs],
 * except devices the user added by address.
 */
class PeerRegistry(
    private val selfId: String,
    private val clock: Clock = Clock.MONOTONIC,
    private val expiryMs: Long = 10_000,
) {
    private class Entry(
        val deviceId: String,
        var name: String,
        val endpoints: LinkedHashMap<PeerEndpoint, Long> = LinkedHashMap(),
        var everyoneMode: Boolean = false,
        var receivingOff: Boolean = false,
        val sources: MutableMap<PeerSource, Long> = LinkedHashMap(),
        var manual: Boolean = false,
        var manualEndpoint: PeerEndpoint? = null,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers

    fun sighting(
        deviceId: String,
        name: String,
        endpoint: PeerEndpoint,
        source: PeerSource,
        everyoneMode: Boolean? = null,
        receivingOff: Boolean? = null,
    ) {
        if (deviceId == selfId || !Hex.isLowerHex(deviceId, 16)) return
        val now = clock.millis()
        synchronized(lock) {
            val e = entries.getOrPut(deviceId) { Entry(deviceId, name) }
            if (name.isNotBlank()) e.name = name
            e.endpoints.remove(endpoint)
            e.endpoints[endpoint] = now
            while (e.endpoints.size > MAX_ENDPOINTS) e.endpoints.remove(e.endpoints.keys.first())
            e.sources[source] = now
            if (everyoneMode != null) e.everyoneMode = everyoneMode
            if (receivingOff != null) e.receivingOff = receivingOff
        }
        publish()
    }

    fun addManual(deviceId: String, name: String, endpoint: PeerEndpoint) {
        if (deviceId == selfId) return
        synchronized(lock) {
            val e = entries.getOrPut(deviceId) { Entry(deviceId, name) }
            e.manual = true
            e.manualEndpoint = endpoint
            if (name.isNotBlank()) e.name = name
        }
        sighting(deviceId, name, endpoint, PeerSource.MANUAL)
    }

    fun removeManual(deviceId: String) {
        synchronized(lock) {
            val e = entries[deviceId] ?: return
            e.manual = false
            e.manualEndpoint = null
            e.sources.remove(PeerSource.MANUAL)
        }
        prune()
    }

    /** An mDNS "service lost" callback; the peer stays while other sources still see it. */
    fun lost(deviceId: String, source: PeerSource) {
        synchronized(lock) { entries[deviceId]?.sources?.remove(source) }
        prune()
    }

    fun prune() {
        val now = clock.millis()
        synchronized(lock) {
            val iter = entries.values.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                e.endpoints.entries.removeAll { now - it.value > expiryMs && it.key != e.manualEndpoint }
                e.sources.entries.removeAll { now - it.value > expiryMs && it.key != PeerSource.MANUAL }
                if (!e.manual && (e.endpoints.isEmpty() || e.sources.isEmpty())) iter.remove()
            }
        }
        publish()
    }

    fun get(deviceId: String): Peer? = peers.value.firstOrNull { it.deviceId == deviceId }

    private fun publish() {
        val snapshot = synchronized(lock) {
            entries.values.map { e ->
                Peer(
                    deviceId = e.deviceId,
                    name = e.name,
                    endpoints = e.endpoints.entries.sortedByDescending { it.value }.map { it.key },
                    lastSeenMs = e.endpoints.values.maxOrNull() ?: 0L,
                    everyoneMode = e.everyoneMode,
                    receivingOff = e.receivingOff,
                    sources = e.sources.keys.toSet(),
                    manual = e.manual,
                )
            }.sortedWith(compareBy({ it.name.lowercase() }, { it.deviceId }))
        }
        _peers.value = snapshot
    }

    private companion object {
        const val MAX_ENDPOINTS = 4
    }
}
