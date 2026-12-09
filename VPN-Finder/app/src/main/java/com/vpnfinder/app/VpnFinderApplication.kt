package com.vpnfinder.app

import android.app.Application
import go.Seq
import libv2ray.Libv2ray

/**
 * Initializes gomobile context and Xray asset/certificate paths before the
 * first subscription probe. Without this, pre-connection Real Delay calls
 * can fail before the VPN service has ever been started.
 */
class VpnFinderApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
    }
}
