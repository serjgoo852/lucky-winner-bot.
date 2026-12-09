package com.vpnfinder.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.vpnfinder.app.servers.ServerNode
import com.vpnfinder.app.servers.VerifiedServer
import com.vpnfinder.app.servers.XrayServerDiscovery
import com.vpnfinder.app.xray.XrayConfigBuilder
import com.vpnfinder.app.xray.XrayOutboundProbe
import com.vpnfinder.app.xray.XrayVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import kotlin.random.Random

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val discovery = XrayServerDiscovery()
    private lateinit var status: TextView
    private lateinit var metrics: TextView
    private lateinit var serversBox: LinearLayout
    private lateinit var refreshButton: Button
    private lateinit var connectButton: Button
    private lateinit var autoButton: Button
    private lateinit var switchButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var countryFilter: Spinner
    private var selected: ServerNode? = null
    private var verifiedServers: List<VerifiedServer> = emptyList()
    private var currentNode: ServerNode? = null
    private var connected = false
    private var receiverRegistered = false
    private var filterCountries: List<String> = listOf("Все страны")
    private val preferences by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val bypassPackages: MutableSet<String>
        get() = preferences.getStringSet(KEY_BYPASS_APPS, emptySet())?.toMutableSet() ?: mutableSetOf()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getStringExtra(XrayVpnService.EXTRA_STATE) ?: return
            status.text = state
            connected = state.startsWith("Подключено")
            connectButton.text = if (connected) "Отключить VPN" else "Подключить"
            val duration = intent.getLongExtra(XrayVpnService.EXTRA_DURATION, 0L)
            val rx = intent.getDoubleExtra(XrayVpnService.EXTRA_RX_RATE, 0.0)
            val tx = intent.getDoubleExtra(XrayVpnService.EXTRA_TX_RATE, 0.0)
            if (connected || duration > 0L) {
                metrics.text = "Время: ${formatDuration(duration)}    ↓ ${formatRate(rx)} КБ/с    ↑ ${formatRate(tx)} КБ/с"
            }
            if (state.startsWith("Ошибка") || state == "Отключено") {
                connected = false
                connectButton.text = "Подключить"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val filter = IntentFilter(XrayVpnService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(stateReceiver, filter)
        receiverRegistered = true
        requestNotificationPermission()
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 24)
            setBackgroundColor(0xFFF3F6FB.toInt())
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(this).apply {
            text = "VPN Finder"
            textSize = 27f
            gravity = Gravity.CENTER
            setTextColor(0xFF14243A.toInt())
            setPadding(0, 8, 0, 4)
        }
        val subtitle = TextView(this).apply {
            text = "Бесплатные узлы · Xray"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(0xFF64748B.toInt())
            setPadding(0, 0, 0, 14)
        }
        status = TextView(this).apply {
            text = "Отключено · нажмите «Обновить список»"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFF334155.toInt())
            setPadding(8, 14, 8, 8)
        }
        metrics = TextView(this).apply {
            text = "Время: 00:00    ↓ 0 КБ/с    ↑ 0 КБ/с"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(0xFF64748B.toInt())
            setPadding(4, 4, 4, 14)
        }
        connectButton = Button(this).apply {
            text = "Подключить"
            textSize = 17f
            isEnabled = false
            setOnClickListener {
                if (connected) disconnectVpn() else selected?.let(::requestConnection)
            }
        }
        autoButton = Button(this).apply {
            text = "⚡ Автовыбор · случайный из ТОП-5"
            isEnabled = false
            setOnClickListener { connectRandomTopFive() }
        }
        switchButton = Button(this).apply {
            text = "Быстро переключить сервер"
            isEnabled = false
            setOnClickListener { connectNextServer() }
        }
        refreshButton = Button(this).apply {
            text = "Обновить список серверов"
            setOnClickListener { refreshServers() }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        countryFilter = Spinner(this)
        serversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val splitButton = Button(this).apply {
            text = "Раздельное туннелирование · исключения приложений"
            setOnClickListener { showSplitTunnelingPicker() }
        }
        val splitInfo = TextView(this).apply {
            text = "Отмеченные приложения будут работать напрямую, вне VPN."
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setPadding(8, 0, 8, 12)
        }
        val note = TextView(this).apply {
            text = "Показываются только узлы, прошедшие TCP-проверку и два теста доступа через Xray. Бесплатные серверы могут отключаться без предупреждения. Hysteria2 не поддерживается ядром Xray и не включается в список."
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setPadding(8, 18, 8, 8)
        }

        listOf(
            title, subtitle, status, metrics, connectButton, autoButton, switchButton,
            refreshButton, progress, countryFilter, serversBox, splitButton, splitInfo, note
        ).forEach { content.addView(it, matchWrap()) }
        scroll.addView(content)
        page.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        setContentView(page)
        updateActionButtons()
    }

    private fun refreshServers() {
        refreshButton.isEnabled = false
        connectButton.isEnabled = false
        autoButton.isEnabled = false
        switchButton.isEnabled = false
        selected = null
        verifiedServers = emptyList()
        serversBox.removeAllViews()
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        progress.progress = 0
        status.text = "Загружаю подписки…"
        scope.launch {
            try {
                val result = discovery.refresh { done, total, message ->
                    status.text = message
                    if (total > 0) {
                        progress.isIndeterminate = false
                        progress.progress = (done * 100 / total).coerceIn(0, 100)
                    }
                }
                verifiedServers = result.verified
                renderServerList()
                val sourceCount = result.sourceStats.count { it.parsedCount > 0 }
                status.text = "Найдено рабочих: ${result.verified.size} · источники: $sourceCount/${result.sourceStats.size}"
                metrics.text = "TCP: ${result.tcpTested} проверено · ${result.tcpCandidates} живых · Xray: ${result.rejectedByXray} отклонено"
                if (result.verified.isEmpty()) status.text = "Рабочих серверов не найдено. Попробуйте обновить позже."
            } catch (e: Exception) {
                status.text = "Ошибка обновления: ${e.message ?: "неизвестная ошибка"}"
            } finally {
                progress.visibility = View.GONE
                refreshButton.isEnabled = true
                updateActionButtons()
            }
        }
    }

    private fun renderServerList() {
        val countries = verifiedServers.map { it.node.countryName ?: it.node.countryCode ?: "Неизвестно" }
            .distinct().sorted()
        filterCountries = listOf("Все страны") + countries
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, filterCountries).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        countryFilter.adapter = adapter
        countryFilter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                renderFilteredRows()
            }
        }
        renderFilteredRows()
    }

    private fun renderFilteredRows() {
        serversBox.removeAllViews()
        val chosenCountry = countryFilter.selectedItem?.toString() ?: "Все страны"
        val filtered = if (chosenCountry == "Все страны") verifiedServers else
            verifiedServers.filter { (it.node.countryName ?: it.node.countryCode ?: "Неизвестно") == chosenCountry }

        filtered.groupBy { it.node.countryName ?: it.node.countryCode ?: "Неизвестно" }
            .toSortedMap().forEach { (country, rows) ->
                val heading = TextView(this).apply {
                    text = country
                    textSize = 15f
                    setTextColor(0xFF24364B.toInt())
                    setPadding(8, 14, 8, 4)
                }
                serversBox.addView(heading, matchWrap())
                rows.sortedBy { it.realDelayMs }.forEach { addServerRow(it) }
            }
    }

    private fun addServerRow(server: VerifiedServer) {
        val node = server.node
        val country = node.countryName ?: node.countryCode ?: "Страна неизвестна"
        val signalColor = when {
            server.realDelayMs <= 150L -> 0xFF16A34A.toInt()
            server.realDelayMs <= 400L -> 0xFFEAB308.toInt()
            else -> 0xFFDC2626.toInt()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(10, 8, 10, 8)
            setBackgroundColor(if (selected?.id == node.id) 0xFFE0ECFF.toInt() else 0xFFFFFFFF.toInt())
        }
        val signal = TextView(this).apply {
            text = "●"
            textSize = 20f
            setTextColor(signalColor)
            setPadding(0, 0, 10, 0)
        }
        val details = TextView(this).apply {
            text = "${node.flag} $country\n${node.protocol.name} · ${server.realDelayMs} ms · TCP ${node.tcpPingMs} ms · стабильность ${server.stabilityPercent}%"
            textSize = 13f
            setTextColor(0xFF1E293B.toInt())
        }
        row.addView(signal)
        row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener {
            selected = node
            connectButton.isEnabled = true
            status.text = "Выбран: ${node.flag} $country · ${server.realDelayMs} ms"
            renderFilteredRows()
            updateActionButtons()
        }
        serversBox.addView(row, matchWrap())
    }

    private fun connectRandomTopFive() {
        val top = verifiedServers.take(5)
        val choice = top.randomOrNull(Random(System.nanoTime())) ?: return
        selected = choice.node
        requestConnection(choice.node)
    }

    private fun connectNextServer() {
        if (verifiedServers.isEmpty()) return
        val currentIndex = verifiedServers.indexOfFirst { it.node.id == currentNode?.id }
        val next = verifiedServers[(currentIndex + 1).mod(verifiedServers.size)]
        selected = next.node
        requestConnection(next.node)
    }

    private fun requestConnection(node: ServerNode) {
        currentNode = node
        connectButton.isEnabled = false
        autoButton.isEnabled = false
        switchButton.isEnabled = false
        status.text = "Повторно проверяю сервер перед подключением…"
        scope.launch {
            try {
                val probe = withContext(Dispatchers.IO) { XrayOutboundProbe().test(node) }
                require(probe.error == null && probe.delayMs in 0..1_500L) {
                    "Сервер больше не проходит проверку. Выберите другой или обновите список."
                }
                val ip = withContext(Dispatchers.IO) { resolvePublicIpv4(node.host) }
                val config = XrayConfigBuilder.buildTunConfig(node, ip)
                val intent = Intent(this@MainActivity, XrayVpnService::class.java)
                    .setAction(XrayVpnService.ACTION_CONNECT)
                    .putExtra(XrayVpnService.EXTRA_CONFIG, config)
                    .putExtra(XrayVpnService.EXTRA_ENDPOINT_IP, ip)
                    .putExtra(XrayVpnService.EXTRA_COUNTRY, "${node.flag} ${node.countryName ?: node.countryCode ?: "VPN"}")
                    .putStringArrayListExtra(XrayVpnService.EXTRA_BYPASS_APPS, ArrayList(bypassPackages))
                val permission = VpnService.prepare(this@MainActivity)
                if (permission != null) {
                    pendingConnectIntent = intent
                    startActivityForResult(permission, REQUEST_VPN_PERMISSION)
                } else {
                    startXrayService(intent)
                }
            } catch (e: Exception) {
                status.text = "Не удалось подключиться: ${e.message ?: "ошибка"}"
                updateActionButtons()
            }
        }
    }

    private var pendingConnectIntent: Intent? = null

    private fun startXrayService(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        status.text = "Запускаю VPN-туннель…"
    }

    private fun disconnectVpn() {
        startService(Intent(this, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_DISCONNECT))
        connected = false
        connectButton.text = "Подключить"
        status.text = "Отключение…"
    }

    private fun showSplitTunnelingPicker() {
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
            .mapNotNull { info ->
                val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
                if (packageName == packageNameOfThisApp()) return@mapNotNull null
                packageName to (info.loadLabel(packageManager)?.toString() ?: packageName)
            }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase(Locale.ROOT) }
        if (apps.isEmpty()) {
            Toast.makeText(this, "Не удалось получить список приложений", Toast.LENGTH_LONG).show()
            return
        }
        val selectedPackages = bypassPackages
        val labels = apps.map { it.second }.toTypedArray()
        val checked = BooleanArray(apps.size) { apps[it].first in selectedPackages }
        AlertDialog.Builder(this)
            .setTitle("Работать напрямую без VPN")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = apps[which].first
                if (isChecked) selectedPackages.add(pkg) else selectedPackages.remove(pkg)
            }
            .setPositiveButton("Сохранить") { _, _ ->
                preferences.edit().putStringSet(KEY_BYPASS_APPS, selectedPackages).apply()
                Toast.makeText(this, "Исключений: ${selectedPackages.size}. Применится при следующем подключении.", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun packageNameOfThisApp() = applicationContext.packageName

    private fun updateActionButtons() {
        val hasServers = verifiedServers.isNotEmpty()
        autoButton.isEnabled = hasServers && !connected
        switchButton.isEnabled = hasServers
        connectButton.isEnabled = connected || selected != null
        connectButton.text = if (connected) "Отключить VPN" else "Подключить"
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION_PERMISSION)
    }

    @Deprecated("VPN permission callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                pendingConnectIntent?.let(::startXrayService)
                pendingConnectIntent = null
            } else {
                status.text = "Разрешение на VPN не предоставлено"
                updateActionButtons()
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

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun formatRate(value: Double) = "%.1f".format(Locale.US, value)

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = 8 }

    override fun onDestroy() {
        if (receiverRegistered) unregisterReceiver(stateReceiver)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_VPN_PERMISSION = 4102
        private const val REQUEST_NOTIFICATION_PERMISSION = 4103
        private const val PREFS = "vpn_finder_settings"
        private const val KEY_BYPASS_APPS = "bypass_apps"
    }
}
