package com.vpnfinder.app.xray

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.net.InetAddress
import androidx.core.app.NotificationCompat
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

class XrayVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> stopTunnel()
            ACTION_CONNECT -> {
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT_IP) ?: return START_NOT_STICKY
                startForeground(NOTIFICATION_ID, notification("Подключение к VPN…"))
                Thread { startTunnel(config, endpoint) }.start()
            }
        }
        return START_STICKY
    }

    private fun startTunnel(config: String, endpointIp: String) {
        try {
            stopCoreOnly()
            runCatching { tun?.close() }
            tun = null
            val builder = Builder()
                .setSession("VPN Finder")
                .setMtu(1500)
                .addAddress("10.77.0.2", 30)
                .addAddress("fd00:77::2", 126)
                .addDnsServer(InetAddress.getByName("1.1.1.1"))
                .addDnsServer(InetAddress.getByName("2606:4700:4700::1111"))
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
            if (Build.VERSION.SDK_INT >= 33) {
                builder.excludeRoute(IpPrefix(InetAddress.getByName(endpointIp), 32))
            } else {
                error("Для безопасного исключения VPN-сервера нужен Android 13 или новее")
            }
            tun = builder.establish() ?: error("Android не разрешил создать VPN-интерфейс")

            Seq.setContext(applicationContext)
            Libv2ray.initCoreEnv(filesDir.absolutePath, "")
            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0
                override fun shutdown(): Long = 0
                override fun onEmitStatus(code: Long, message: String): Long = 0
            }
            core = Libv2ray.newCoreController(callback)
            core!!.startLoop(config, tun!!.fd)
            verifyAndroidTunnel()
            sendState("VPN подключён — интернет проходит через Xray")
            updateNotification("VPN подключён")
        } catch (e: Exception) {
            stopCoreOnly()
            tun?.close()
            tun = null
            sendState("Ошибка: ${e.message ?: "не удалось запустить Xray"}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Checks traffic from the Android app process after TUN is established.
     * This is separate from the pre-connect Xray outbound probe.
     */
    private fun verifyAndroidTunnel() {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                val connection = java.net.URL("https://www.gstatic.com/generate_204")
                    .openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 7_000
                connection.readTimeout = 7_000
                connection.instanceFollowRedirects = false
                try {
                    check(connection.responseCode == 204) {
                        "Проверка интернета через VPN вернула HTTP ${connection.responseCode}"
                    }
                } finally {
                    connection.disconnect()
                }
                return
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) Thread.sleep(1_000)
            }
        }
        throw IllegalStateException("Xray запущен, но Android-трафик через TUN не прошёл проверку", lastError)
    }

    private fun stopTunnel() {
        stopCoreOnly()
        runCatching { tun?.close() }
        tun = null
        sendState("VPN отключён")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopCoreOnly() {
        runCatching { core?.stopLoop() }
        core = null
    }

    private fun sendState(message: String) {
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra(EXTRA_STATE, message))
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "VPN Finder", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("VPN Finder")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopCoreOnly()
        runCatching { tun?.close() }
        tun = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.vpnfinder.app.xray.CONNECT"
        const val ACTION_DISCONNECT = "com.vpnfinder.app.xray.DISCONNECT"
        const val ACTION_STATE = "com.vpnfinder.app.xray.STATE"
        const val EXTRA_CONFIG = "xray_config"
        const val EXTRA_ENDPOINT_IP = "endpoint_ip"
        const val EXTRA_STATE = "state"
        private const val CHANNEL_ID = "vpn_finder_vpn"
        private const val NOTIFICATION_ID = 101
    }
}
