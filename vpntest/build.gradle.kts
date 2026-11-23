// A test tool, not part of GrabDrop: a VPN that captures every app's traffic and drops it, logging each
// packet (tag GrabDropTestVpn), so tools/vpn_check.py can see whether GrabDrop ever sends into a VPN.
// Never packaged into dist/.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "app.grabdrop.vpntest"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.grabdrop.vpntest"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
}
