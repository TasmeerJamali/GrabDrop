package app.grabdrop.vpntest

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log

/**
 * Starts or stops [TestVpnService] and closes. The consent Android asks for before a VPN may start is
 * granted by the test beforehand (appops ACTIVATE_VPN); without it this only logs that it is needed.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = Intent(this, TestVpnService::class.java).putExtras(intent)
        if (intent.getBooleanExtra("stop", false)) {
            startService(service)
        } else if (VpnService.prepare(this) != null) {
            Log.w(TestVpnService.TAG, "consent needed: grant ACTIVATE_VPN first")
        } else {
            startService(service)
        }
        finish()
    }
}
