package com.vpnfinder.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.vpnfinder.app.servers.ServerNode
import com.vpnfinder.app.servers.VerifiedServer
import com.vpnfinder.app.servers.XrayServerDiscovery
import com.vpnfinder.app.xray.XrayConfigBuilder
import com.vpnfinder.app.xray.XrayVpnService
import com.vpnfinder.app.xray.XrayOutboundProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val discovery = XrayServerDiscovery()
    private lateinit var status: TextView
    private lateinit var serversBox: LinearLayout
    private lateinit var refreshButton: Button
    private lateinit var connectButton: Button
    private var selected: ServerNode? = null
    private var pendingConfig: String? = null
    private var pendingEndpointIp: String? = null
    private var receiverRegistered = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            status.text = intent?.getStringExtra(XrayVpnService.EXTRA_STATE) ?: "Статус изменён"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val filter = IntentFilter(XrayVpnService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(stateReceiver, filter)
        receiverRegistered = true
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(0xFFF4F7FB.toInt())
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(this).apply {
            text = "VPN Finder · Xray"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(0xFF14243A.toInt())
        }
        status = TextView(this).apply {
            text = "Нажмите «Обновить серверы»"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFF526176.toInt())
            setPadding(8, 18, 8, 18)
        }
        refreshButton = Button(this).apply {
            text = "Обновить серверы"
            setOnClickListener { refreshServers() }
        }
        serversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        connectButton = Button(this).apply {
            text = "Подключить"
            isEnabled = false
            setOnClickListener { requestConnection() }
        }
        val disconnect = Button(this).apply {
            text = "Отключить"
            setOnClickListener {
                startService(Intent(this@MainActivity, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_DISCONNECT))
            }
        }
        val info = TextView(this).apply {
            text = "В список попадают только серверы, прошедшие TCP-проверку и реальный запрос через Xray. Бесплатные узлы могут перестать работать в любой момент."
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setPadding(8, 20, 8, 8)
        }

        listOf(title, status, refreshButton, serversBox, connectButton, disconnect, info).forEach {
            content.addView(it, matchWrap())
        }
        scroll.addView(content)
        page.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        setContentView(page)
    }

    private fun refreshServers() {
        refreshButton.isEnabled = false
        connectButton.isEnabled = false
        selected = null
        serversBox.removeAllViews()
        status.text = "Загружаю подписки и проверяю серверы…"
        scope.launch {
            try {
                val result = discovery.refresh()
                result.verified.forEach(::addServerRow)
                status.text = "Источники: ${result.sourceStats.count { it.parsedCount > 0 }} из ${result.sourceStats.size}; TCP проверено: ${result.tcpTested}; живых TCP: ${result.tcpCandidates}; пропущено по лимиту: ${result.tcpSkippedByLimit}; Xray прошло: ${result.verified.size}; Xray не прошло: ${result.rejectedByXray}"
                if (result.verified.isEmpty()) status.text = "Рабочих серверов сейчас не найдено. Попробуйте обновить позже."
            } catch (e: Exception) {
                status.text = "Ошибка обновления: ${e.message ?: "неизвестная ошибка"}"
            } finally {
                refreshButton.isEnabled = true
            }
        }
    }

    private fun addServerRow(server: VerifiedServer) {
        val node = server.node
        val country = node.countryName ?: node.countryCode ?: "Страна неизвестна"
        val label = "${node.flag} $country · ${node.protocol} · TCP ${node.tcpPingMs} мс · Xray ${server.realDelayMs} мс"
        val row = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener {
                selected = node
                connectButton.isEnabled = true
                status.text = "Выбран сервер: $label"
            }
        }
        serversBox.addView(row, matchWrap())
    }

    private fun requestConnection() {
        val node = selected ?: return
        connectButton.isEnabled = false
        status.text = "Подготавливаю соединение…"
        scope.launch {
            try {
                val probe = withContext(Dispatchers.IO) { XrayOutboundProbe().test(node) }
                require(probe.error == null && probe.delayMs >= 0L) {
                    "Сервер перестал отвечать на проверку Xray. Обновите список."
                }
                val ip = withContext(Dispatchers.IO) { resolvePublicIpv4(node.host) }
                val config = XrayConfigBuilder.buildTunConfig(node, ip)
                pendingConfig = config
                pendingEndpointIp = ip
                val permission = VpnService.prepare(this@MainActivity)
                if (permission != null) {
                    startActivityForResult(permission, REQUEST_VPN_PERMISSION)
                } else {
                    startXrayService()
                }
            } catch (e: Exception) {
                status.text = "Не удалось подготовить сервер: ${e.message}"
                connectButton.isEnabled = true
            }
        }
    }

    private fun startXrayService() {
        val config = pendingConfig ?: return
        val endpoint = pendingEndpointIp ?: return
        val intent = Intent(this, XrayVpnService::class.java)
            .setAction(XrayVpnService.ACTION_CONNECT)
            .putExtra(XrayVpnService.EXTRA_CONFIG, config)
            .putExtra(XrayVpnService.EXTRA_ENDPOINT_IP, endpoint)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        status.text = "Запускаю Xray-туннель…"
    }

    @Deprecated("VPN permission callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) startXrayService()
            else {
                status.text = "Разрешение на VPN не предоставлено"
                connectButton.isEnabled = selected != null
            }
        }
    }

    private fun resolvePublicIpv4(host: String): String {
        val address = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
            ?: error("Не удалось определить IPv4-адрес сервера")
        require(!address.isAnyLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isSiteLocalAddress && !address.isMulticastAddress) {
            "Адрес сервера не является публичным"
        }
        val bytes = address.address.map { it.toInt() and 0xff }
        require(bytes[0] != 0 && bytes[0] != 10 && bytes[0] != 127 && bytes[0] < 224 &&
            !(bytes[0] == 100 && bytes[1] in 64..127) &&
            !(bytes[0] == 172 && bytes[1] in 16..31) &&
            !(bytes[0] == 192 && bytes[1] == 168)) { "Сервер использует непубличный IPv4" }
        return address.hostAddress ?: error("Неизвестный IP")
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = 10 }

    override fun onDestroy() {
        if (receiverRegistered) unregisterReceiver(stateReceiver)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_VPN_PERMISSION = 4102
    }
}
