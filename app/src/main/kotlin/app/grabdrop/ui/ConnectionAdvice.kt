package app.grabdrop.ui

import app.grabdrop.net.ControllerUi
import app.grabdrop.net.direct.LinkPhase

/**
 * What to say about the connection when no Wi-Fi network is shared: with the direct link the phone
 * needs only its Wi-Fi switched on (no network) and the Nearby devices permission; without it (older
 * Android, no Wi-Fi Direct) a shared Wi-Fi or a hotspot.
 */
fun connectionAdvice(ui: ControllerUi): Pair<String, Boolean>? {
    if (!ui.running || ui.network.onLocalNetwork) return null
    val d = ui.direct
    return when {
        !d.supported -> "Join the same Wi-Fi as the other phone, or turn on this phone's hotspot and connect the other phone to it." to true
        !d.permitted -> "Allow Nearby devices, and GrabDrop reaches other phones directly: no Wi-Fi network, no internet." to true
        !d.wifiOn -> "Turn on Wi-Fi. No network is needed: GrabDrop connects phone to phone." to true
        d.busyElsewhere -> "Another app is using Wi-Fi Direct. Join the same Wi-Fi as the other phone, or end that connection." to true
        d.phase == LinkPhase.CREATING || d.phase == LinkPhase.JOINING -> "Connecting phone to phone…" to false
        d.heard.isNotEmpty() -> "GrabDrop phones nearby. Pair them, or open GrabDrop on a paired one." to false
        else -> "No Wi-Fi network: looking for phones nearby directly. Open GrabDrop on the other phone." to false
    }
}
