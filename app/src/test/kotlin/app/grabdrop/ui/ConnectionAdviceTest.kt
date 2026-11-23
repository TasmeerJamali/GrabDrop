package app.grabdrop.ui

import app.grabdrop.net.ControllerUi
import app.grabdrop.net.LocalNetwork
import app.grabdrop.net.direct.DirectRanges
import app.grabdrop.net.direct.DirectStatus
import app.grabdrop.net.direct.LinkPhase
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionAdviceTest {
    private val offline = ControllerUi(running = true)
    private val direct = DirectStatus(supported = true, permitted = true, wifiOn = true)

    @Test
    fun onAWiFiOrNotRunningThereIsNothingToSay() {
        assertNull(connectionAdvice(ControllerUi(running = false)))
        assertNull(connectionAdvice(offline.copy(network = LocalNetwork(listOf(InetAddress.getByName("192.168.1.20"))))))
        assertNull(connectionAdvice(offline.copy(network = LocalNetwork(listOf(InetAddress.getByName("192.168.49.1"))), direct = direct.copy(phase = LinkPhase.OWNER, clients = 1))))
    }

    @Test
    fun withoutWiFiDirectTheOldAdviceStands() {
        val (text, problem) = connectionAdvice(offline)!!
        assertTrue("same Wi-Fi" in text && "hotspot" in text, text)
        assertTrue(problem)
    }

    @Test
    fun withWiFiDirectItSaysWhatIsMissingOrThatItIsLooking() {
        val missing = connectionAdvice(offline.copy(direct = direct.copy(permitted = false)))!!
        assertTrue("Nearby devices" in missing.first && missing.second, missing.first)
        val wifiOff = connectionAdvice(offline.copy(direct = direct.copy(wifiOn = false)))!!
        assertTrue("Turn on Wi-Fi" in wifiOff.first && "No network is needed" in wifiOff.first && wifiOff.second, wifiOff.first)
        val taken = connectionAdvice(offline.copy(direct = direct.copy(busyElsewhere = true)))!!
        assertTrue("Another app" in taken.first && taken.second)
        val connecting = connectionAdvice(offline.copy(direct = direct.copy(phase = LinkPhase.JOINING)))!!
        assertEquals("Connecting phone to phone…" to false, connecting)
        val heard = connectionAdvice(offline.copy(direct = direct.copy(heard = setOf("0123456789abcdef"))))!!
        assertFalse(heard.second, "not a problem: phones are there")
        val looking = connectionAdvice(offline.copy(direct = direct))!!
        assertTrue("looking for phones nearby directly" in looking.first && !looking.second, looking.first)
    }

    @Test
    fun wifiDirectAddressesAreRecognised() {
        for (h in listOf("192.168.49.1", "192.168.49.0", "192.168.49.255", "192.168.49.37")) assertTrue(DirectRanges.isDirect(h), h)
        for (h in listOf("192.168.4.9", "192.168.490.1", "192.168.49", "192.168.49.256", "192.168.49.x", "10.0.2.2", "fe80::1%p2p0", "", "192.168.49.1.5")) assertFalse(DirectRanges.isDirect(h), h)
    }
}
