package com.vpnfinder.app.xray

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import java.net.InetAddress
import java.util.concurrent.Executors
import androidx.core.app.NotificationCompat
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

class XrayVpnService : VpnService() {
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var core: CoreController? = null
    @Volatile private var activeConfig: String? = null
    @Volatile private var activeCountry: String = "VPN"
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var startedAt = 0L
    private var lastRx = TrafficStats.UNSUPPORTED.toLong()
    private var lastTx = TrafficStats.UNSUPPORTED.toLong()
    @Volatile private var monitorRunning = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> worker.execute { stopTunnel() }
            ACTION_CONNECT -> {
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT_IP) ?: return START_NOT_STICKY
                activeCountry = intent.getStringExtra(EXTRA_COUNTRY) ?: "VPN"
                val bypassApps = intent.getStringArrayListExtra(EXTRA_BYPASS_APPS).orEmpty()
                startForeground(
                    NOTIFICATION_ID,
                    notification("Подключение · $activeCountry", includeDisconnect = false)
                )
                worker.execute { startTunnel(config, endpoint, bypassApps) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(config: String, endpointIp: String, bypassApps: List<String>) {
        try {
            monitorRunning = false
            handler.removeCallbacks(statsTicker)
            handler.removeCallbacks(healthTicker)
            stopCoreOnly()
            runCatching { tun?.close() }
            tun = null

            val builder = Builder()
                .setSession("SERGEX VPN · $activeCountry")
                .setMtu(1500)
                .addAddress("10.77.0.2", 30)
                .addAddress("fd00:77::2", 126)
                .addDnsServer(InetAddress.getByName("1.1.1.1"))
                .addDnsServer(InetAddress.getByName("2606:4700:4700::1111"))
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)

            // Keep SERGEX itself outside its own VPN. Android routes all other
            // applications through the TUN interface, preventing a proxy loop.
            builder.addDisallowedApplication(packageName)

            // Preserve the user's explicit per-app bypass selections.
            bypassApps
                .filter { it != packageName }
                .forEach { app ->
                    runCatching { builder.addDisallowedApplication(app) }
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
            activeConfig = config
            core!!.startLoop(config, tun!!.fd)
            verifyAndroidTunnel()

            startedAt = System.currentTimeMillis()
            lastRx = TrafficStats.getUidRxBytes(Process.myUid())
            lastTx = TrafficStats.getUidTxBytes(Process.myUid())
            monitorRunning = true
            sendState("Подключено · $activeCountry")
            updateNotification("Подключено · $activeCountry", includeDisconnect = true)
            handler.post(statsTicker)
            handler.postDelayed(healthTicker, HEALTH_CHECK_INTERVAL_MS)
        } catch (error: Exception) {
            monitorRunning = false
            handler.removeCallbacks(statsTicker)
            handler.removeCallbacks(healthTicker)
            stopCoreOnly()
            runCatching { tun?.close() }
            tun = null
            activeConfig = null
            sendState("Ошибка подключения: ${error.message ?: "не удалось запустить Xray"}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun verifyAndroidTunnel() {
        val delay = Libv2ray.measureOutboundDelay(
            requireNotNull(activeConfig),
            "https://www.gstatic.com/generate_204"
        )
        check(delay >= 0L) { "Xray не смог получить успешный ответ от gstatic.com" }
    }

    private val statsTicker = object : Runnable {
        override fun run() {
            if (!monitorRunning) return
            val rx = TrafficStats.getUidRxBytes(Process.myUid())
            val tx = TrafficStats.getUidTxBytes(Process.myUid())
            val rxRate = if (rx >= 0 && lastRx >= 0) ((rx - lastRx).coerceAtLeast(0) / 1024.0) else 0.0
            val txRate = if (tx >= 0 && lastTx >= 0) ((tx - lastTx).coerceAtLeast(0) / 1024.0) else 0.0
            lastRx = rx
            lastTx = tx
            val seconds = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0)
            val state = "Подключено · $activeCountry · ${formatDuration(seconds)} · ↓ ${"%.1f".format(java.util.Locale.US, rxRate)} КБ/с ↑ ${"%.1f".format(java.util.Locale.US, txRate)} КБ/с"
            sendState(state, seconds, rxRate, txRate)
            updateNotification(
                "$activeCountry · ↓ ${"%.1f".format(java.util.Locale.US, rxRate)} ↑ ${"%.1f".format(java.util.Locale.US, txRate)} КБ/с",
                includeDisconnect = true
            )
            handler.postDelayed(this, 1_000L)
        }
    }

    private val healthTicker: Runnable = object : Runnable {
        override fun run() {
            if (!monitorRunning) return
            Thread {
                val ok = runCatching {
                    val config = activeConfig ?: error("Нет активной конфигурации")
                    Libv2ray.measureOutboundDelay(
                        config,
                        "https://www.gstatic.com/generate_204"
                    ) >= 0L
                }.getOrDefault(false)
                if (!ok) {
                    sendState("Сервер не отвечает · можно быстро переключиться")
                    updateNotification("Нет ответа · $activeCountry", includeDisconnect = true)
                }
                if (monitorRunning) handler.postDelayed(healthTicker, HEALTH_CHECK_INTERVAL_MS)
            }.start()
        }
    }

    private fun stopTunnel() {
        monitorRunning = false
        handler.removeCallbacks(statsTicker)
        handler.removeCallbacks(healthTicker)
        stopCoreOnly()
        runCatching { tun?.close() }
        tun = null
        activeConfig = null
        sendState("Отключено")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopCoreOnly() {
        runCatching { core?.stopLoop() }
        core = null
    }

    private fun sendState(
        message: String,
        duration: Long = 0L,
        rx: Double = 0.0,
        tx: Double = 0.0
    ) {
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra(EXTRA_STATE, message)
                .putExtra(EXTRA_DURATION, duration)
                .putExtra(EXTRA_RX_RATE, rx)
                .putExtra(EXTRA_TX_RATE, tx)
        )
    }

    private fun updateNotification(text: String, includeDisconnect: Boolean) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text, includeDisconnect))
    }

    private fun notification(text: String, includeDisconnect: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "SERGEX VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("SERGEX VPN")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (includeDisconnect) {
            val stopIntent = Intent(this, XrayVpnService::class.java)
                .setAction(ACTION_DISCONNECT)
            val pending = PendingIntent.getService(
                this,
                12,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Отключить",
                pending
            )
        }
        return builder.build()
    }

    private fun formatDuration(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, secs)
        else "%02d:%02d".format(minutes, secs)
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        monitorRunning = false
        handler.removeCallbacks(statsTicker)
        handler.removeCallbacks(healthTicker)
        stopCoreOnly()
        runCatching { tun?.close() }
        tun = null
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.vpnfinder.app.xray.CONNECT"
        const val ACTION_DISCONNECT = "com.vpnfinder.app.xray.DISCONNECT"
        const val ACTION_STATE = "com.vpnfinder.app.xray.STATE"
        const val EXTRA_CONFIG = "xray_config"
        const val EXTRA_ENDPOINT_IP = "endpoint_ip"
        const val EXTRA_COUNTRY = "country"
        const val EXTRA_BYPASS_APPS = "bypass_apps"
        const val EXTRA_STATE = "state"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_RX_RATE = "rx_rate"
        const val EXTRA_TX_RATE = "tx_rate"
        private const val CHANNEL_ID = "sergex_vpn"
        private const val NOTIFICATION_ID = 101
        private const val HEALTH_CHECK_INTERVAL_MS = 30_000L
    }
}