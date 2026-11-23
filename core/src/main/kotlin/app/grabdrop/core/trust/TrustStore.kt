package app.grabdrop.core.trust

import app.grabdrop.core.json.Json
import app.grabdrop.core.json.JsonException
import app.grabdrop.core.util.Hex

data class PairedDevice(
    val deviceId: String,
    val name: String,
    /** Full SHA-256 of the device's public key, lowercase hex. */
    val spkiSha256: String,
    val pairedAtMs: Long,
) {
    init {
        require(Hex.isLowerHex(deviceId, 16)) { "invalid device id" }
        require(Hex.isLowerHex(spkiSha256, 64)) { "invalid key hash" }
        require(spkiSha256.startsWith(deviceId)) { "device id must be the start of the key hash" }
    }
}

enum class TrustDecision {
    /** A paired device presenting the exact key it paired with. */
    PAIRED,

    /** The id belongs to a paired device but the key differs: an impostor or a reinstalled app. */
    KEY_MISMATCH,

    /** Never paired. */
    UNKNOWN,
}

/** The devices this phone has paired with. Thread-safe; [onChange] persists each new list. */
class TrustStore(
    initial: List<PairedDevice> = emptyList(),
    private val onChange: (List<PairedDevice>) -> Unit = {},
) {
    private val lock = Any()
    private val devices = LinkedHashMap<String, PairedDevice>().apply { for (d in initial) put(d.deviceId, d) }

    fun all(): List<PairedDevice> = synchronized(lock) { devices.values.toList() }

    fun get(deviceId: String): PairedDevice? = synchronized(lock) { devices[deviceId] }

    fun isPaired(deviceId: String): Boolean = synchronized(lock) { devices.containsKey(deviceId) }

    fun verify(deviceId: String, spkiSha256Hex: String): TrustDecision = synchronized(lock) {
        val d = devices[deviceId] ?: return TrustDecision.UNKNOWN
        if (d.spkiSha256 == spkiSha256Hex) TrustDecision.PAIRED else TrustDecision.KEY_MISMATCH
    }

    fun add(device: PairedDevice) {
        val snapshot = synchronized(lock) {
            devices[device.deviceId] = device
            devices.values.toList()
        }
        onChange(snapshot)
    }

    fun remove(deviceId: String): Boolean {
        val snapshot = synchronized(lock) {
            if (devices.remove(deviceId) == null) return false
            devices.values.toList()
        }
        onChange(snapshot)
        return true
    }

    /** Keeps the stored name current when a paired device is renamed. */
    fun rename(deviceId: String, name: String) {
        if (name.isBlank()) return
        val snapshot = synchronized(lock) {
            val d = devices[deviceId] ?: return
            if (d.name == name) return
            devices[deviceId] = d.copy(name = name)
            devices.values.toList()
        }
        onChange(snapshot)
    }

    companion object {
        fun encode(devices: List<PairedDevice>): String = Json.stringify(
            mapOf(
                "version" to 1,
                "devices" to devices.map {
                    mapOf("id" to it.deviceId, "name" to it.name, "spki" to it.spkiSha256, "pairedAt" to it.pairedAtMs)
                },
            ),
        )

        /** Decodes a stored list, skipping individual entries that are corrupt rather than losing all of them. */
        fun decode(text: String): List<PairedDevice> {
            val root = try {
                Json.parseObject(text)
            } catch (e: JsonException) {
                return emptyList()
            }
            val list = try {
                root.objList("devices")
            } catch (e: JsonException) {
                return emptyList()
            }
            return list.mapNotNull { o ->
                try {
                    PairedDevice(o.string("id"), o.string("name"), o.string("spki"), o.long("pairedAt"))
                } catch (e: JsonException) {
                    null
                } catch (e: IllegalArgumentException) {
                    null
                }
            }
        }
    }
}
