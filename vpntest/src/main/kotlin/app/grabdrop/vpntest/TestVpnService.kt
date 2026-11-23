package app.grabdrop.vpntest

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import kotlin.concurrent.thread

/**
 * A black-hole VPN for testing: every app's IPv4 traffic is routed into it (0.0.0.0/0), read, logged one
 * line per packet (protocol, destination, destination port) and dropped. With extra "bypass" true it
 * lets apps go around it (allowBypass), as many VPN apps do; without it, apps cannot reach any other
 * network, as an always-on VPN that allows no bypass does. Extra "stop" true takes it down.
 */
class TestVpnService : VpnService() {
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var generation = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        close()
        if (intent?.getBooleanExtra("stop", false) == true) {
            Log.i(TAG, "down")
            stopSelf()
            return START_NOT_STICKY
        }
        val bypass = intent?.getBooleanExtra("bypass", false) == true
        val builder = Builder()
            .setSession(if (bypass) "GrabDrop test VPN (lets apps go around it)" else "GrabDrop test VPN (no way around it)")
            .addAddress("10.111.0.2", 24)
            .addRoute("0.0.0.0", 0)
            .setBlocking(true)
        if (bypass) builder.allowBypass()
        builder.addDisallowedApplication(packageName)  // this test app itself stays outside
        val fd = builder.establish()
        if (fd == null) {
            Log.w(TAG, "establish failed: consent missing")
            stopSelf()
            return START_NOT_STICKY
        }
        tun = fd
        val mine = ++generation
        thread(name = "test-vpn-reader", isDaemon = true) { read(fd, mine) }
        Log.i(TAG, "up bypass=$bypass")
        return START_STICKY
    }

    private fun read(fd: ParcelFileDescriptor, mine: Int) {
        val input = FileInputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        while (generation == mine) {
            val n = try {
                input.read(buf)
            } catch (e: Exception) {
                break
            }
            if (n < 20 || (buf[0].toInt() shr 4) != 4) continue
            val headerLength = (buf[0].toInt() and 0x0f) * 4
            val protocol = buf[9].toInt() and 0xff
            val destination = (16..19).joinToString(".") { (buf[it].toInt() and 0xff).toString() }
            val port = if ((protocol == 6 || protocol == 17) && n >= headerLength + 4) {
                ((buf[headerLength + 2].toInt() and 0xff) shl 8) or (buf[headerLength + 3].toInt() and 0xff)
            } else {
                -1
            }
            Log.i(TAG, "packet protocol=$protocol to=$destination port=$port bytes=$n")
        }
    }

    private fun close() {
        generation++
        try {
            tun?.close()
        } catch (e: Exception) {
            // already closed
        }
        tun = null
    }

    override fun onRevoke() {
        close()
        super.onRevoke()
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }

    companion object {
        const val TAG = "GrabDropTestVpn"
    }
}
