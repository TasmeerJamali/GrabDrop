package app.grabdrop.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import app.grabdrop.core.json.Json
import app.grabdrop.core.json.JsonException
import app.grabdrop.core.node.Visibility
import app.grabdrop.core.peers.Beacon
import app.grabdrop.core.protocol.Protocol
import app.grabdrop.core.util.Hex
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How close the hand must be to the screen for a gesture to count. */
enum class Sensitivity(val label: String, val detail: String, val minHandSize: Float) {
    NEAR("Close", "Hand right above the screen. Fewest accidental gestures.", 0.32f),
    NORMAL("Normal", "About a hand's length above the screen.", 0.22f),
    FAR("Far", "Works from further away. Best for small hands or wide cameras.", 0.14f),
}

/** A device added by its address, for networks that block discovery. */
data class ManualPeer(val deviceId: String, val name: String, val host: String, val port: Int)

class AppSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("grabdrop.settings", Context.MODE_PRIVATE)

    private val _deviceName = MutableStateFlow(prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultDeviceName())
    val deviceName: StateFlow<String> = _deviceName.asStateFlow()

    private val _visibility = MutableStateFlow(loadVisibility())
    val visibility: StateFlow<Visibility> = _visibility.asStateFlow()

    private val _sensitivity = MutableStateFlow(
        Sensitivity.values().firstOrNull { it.name == prefs.getString(KEY_SENSITIVITY, null) } ?: Sensitivity.NORMAL,
    )
    val sensitivity: StateFlow<Sensitivity> = _sensitivity.asStateFlow()

    private val _haptics = MutableStateFlow(prefs.getBoolean(KEY_HAPTICS, true))
    val haptics: StateFlow<Boolean> = _haptics.asStateFlow()

    /** Ready mode: catch with GrabDrop closed (see ReadyService). Off unless turned on. */
    private val _readyMode = MutableStateFlow(prefs.getBoolean(KEY_READY, false))
    val readyMode: StateFlow<Boolean> = _readyMode.asStateFlow()

    private val _beamWatch = MutableStateFlow(prefs.getBoolean(KEY_BEAM_WATCH, true))

    /** With no network, the front camera watches the home screen for a beam held over this phone. */
    val beamWatch: StateFlow<Boolean> = _beamWatch.asStateFlow()

    private val _privateBeams = MutableStateFlow(prefs.getBoolean(KEY_PRIVATE_BEAMS, true))

    /** Beams sealed for the phone that answers (its key heard by chime): private even from a camera filming the screen. */
    val privateBeams: StateFlow<Boolean> = _privateBeams.asStateFlow()

    private val _handDebug = MutableStateFlow(prefs.getBoolean(KEY_HAND_DEBUG, false))
    val handDebug: StateFlow<Boolean> = _handDebug.asStateFlow()

    private val _manualPeers = MutableStateFlow(loadManualPeers())
    val manualPeers: StateFlow<List<ManualPeer>> = _manualPeers.asStateFlow()

    private val _onboarded = MutableStateFlow(prefs.getBoolean(KEY_ONBOARDED, false))
    val onboarded: StateFlow<Boolean> = _onboarded.asStateFlow()

    /** When "everyone" mode switches itself back to paired-only (wall clock), or 0. */
    val everyoneUntilMs: Long get() = prefs.getLong(KEY_EVERYONE_UNTIL, 0L)

    fun setDeviceName(name: String) {
        val clean = Beacon.displayName(name).take(Protocol.MAX_DEVICE_NAME_CHARS).ifBlank { defaultDeviceName() }
        prefs.edit().putString(KEY_NAME, clean).apply()
        _deviceName.value = clean
    }

    fun setVisibility(v: Visibility, nowMs: Long = System.currentTimeMillis()) {
        val until = if (v == Visibility.EVERYONE) nowMs + EVERYONE_DURATION_MS else 0L
        prefs.edit().putString(KEY_VISIBILITY, v.name).putLong(KEY_EVERYONE_UNTIL, until).apply()
        _visibility.value = v
    }

    /** Ends "everyone" mode once its ten minutes are up. Returns true if it changed anything. */
    fun expireEveryoneIfDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (_visibility.value == Visibility.EVERYONE && nowMs >= everyoneUntilMs) {
            setVisibility(Visibility.PAIRED_ONLY)
            return true
        }
        return false
    }

    fun setSensitivity(s: Sensitivity) {
        prefs.edit().putString(KEY_SENSITIVITY, s.name).apply()
        _sensitivity.value = s
    }

    fun setReadyMode(on: Boolean) {
        prefs.edit().putBoolean(KEY_READY, on).apply()
        _readyMode.value = on
    }

    fun setHaptics(on: Boolean) {
        prefs.edit().putBoolean(KEY_HAPTICS, on).apply()
        _haptics.value = on
    }

    fun setBeamWatch(on: Boolean) {
        prefs.edit().putBoolean(KEY_BEAM_WATCH, on).apply()
        _beamWatch.value = on
    }

    fun setPrivateBeams(on: Boolean) {
        prefs.edit().putBoolean(KEY_PRIVATE_BEAMS, on).apply()
        _privateBeams.value = on
    }

    fun setHandDebug(on: Boolean) {
        prefs.edit().putBoolean(KEY_HAND_DEBUG, on).apply()
        _handDebug.value = on
    }

    fun setOnboarded() {
        prefs.edit().putBoolean(KEY_ONBOARDED, true).apply()
        _onboarded.value = true
    }

    fun addManualPeer(peer: ManualPeer) {
        val list = _manualPeers.value.filter { it.deviceId != peer.deviceId } + peer
        saveManualPeers(list)
    }

    fun removeManualPeer(deviceId: String) = saveManualPeers(_manualPeers.value.filter { it.deviceId != deviceId })

    private fun saveManualPeers(list: List<ManualPeer>) {
        val json = Json.stringify(list.map { mapOf("id" to it.deviceId, "name" to it.name, "host" to it.host, "port" to it.port) })
        prefs.edit().putString(KEY_MANUAL_PEERS, json).apply()
        _manualPeers.value = list
    }

    private fun loadManualPeers(): List<ManualPeer> {
        val raw = prefs.getString(KEY_MANUAL_PEERS, null) ?: return emptyList()
        return try {
            (Json.parse(raw) as? List<*>)?.mapNotNull { e ->
                val m = e as? Map<*, *> ?: return@mapNotNull null
                val id = m["id"] as? String ?: return@mapNotNull null
                val port = (m["port"] as? Long)?.toInt() ?: return@mapNotNull null
                if (!Hex.isLowerHex(id, 16) || port !in 1..65535) return@mapNotNull null
                ManualPeer(id, m["name"] as? String ?: id, m["host"] as? String ?: return@mapNotNull null, port)
            } ?: emptyList()
        } catch (e: JsonException) {
            emptyList()
        }
    }

    private fun loadVisibility(): Visibility {
        val v = Visibility.values().firstOrNull { it.name == prefs.getString(KEY_VISIBILITY, null) } ?: Visibility.PAIRED_ONLY
        // "Everyone" never survives past its deadline, even across restarts.
        if (v == Visibility.EVERYONE && System.currentTimeMillis() >= prefs.getLong(KEY_EVERYONE_UNTIL, 0L)) return Visibility.PAIRED_ONLY
        return v
    }

    fun defaultDeviceName(): String {
        val fromSystem = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: Exception) {
            null
        }
        if (!fromSystem.isNullOrBlank()) return Beacon.displayName(fromSystem).take(Protocol.MAX_DEVICE_NAME_CHARS)
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.titlecase(Locale.ROOT) }
        val model = Build.MODEL.orEmpty()
        val name = if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
        return name.ifBlank { "Android phone" }.take(Protocol.MAX_DEVICE_NAME_CHARS)
    }

    companion object {
        const val EVERYONE_DURATION_MS = 10 * 60 * 1000L
        private const val KEY_NAME = "device_name"
        private const val KEY_VISIBILITY = "visibility"
        private const val KEY_EVERYONE_UNTIL = "everyone_until"
        private const val KEY_SENSITIVITY = "sensitivity"
        private const val KEY_HAPTICS = "haptics"
        private const val KEY_READY = "ready_mode"
        private const val KEY_HAND_DEBUG = "hand_debug"
        private const val KEY_BEAM_WATCH = "beam_watch"
        private const val KEY_PRIVATE_BEAMS = "private_beams"
        private const val KEY_MANUAL_PEERS = "manual_peers"
        private const val KEY_ONBOARDED = "onboarded"
    }
}
