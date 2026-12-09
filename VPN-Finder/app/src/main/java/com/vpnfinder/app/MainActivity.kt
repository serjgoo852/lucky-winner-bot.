package com.vpnfinder.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ImageView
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
            connectButton.text = if (connected) "ОТКЛЮЧИТЬ VPN" else "ПОДКЛЮЧИТЬ"
            val duration = intent.getLongExtra(XrayVpnService.EXTRA_DURATION, 0L)
            val rx = intent.getDoubleExtra(XrayVpnService.EXTRA_RX_RATE, 0.0)
            val tx = intent.getDoubleExtra(XrayVpnService.EXTRA_TX_RATE, 0.0)
            if (connected || duration > 0L) {
                metrics.text = "Время: ${formatDuration(duration)}    ↓ ${formatRate(rx)} КБ/с    ↑ ${formatRate(tx)} КБ/с"
            }
            if (state.startsWith("Ошибка") || state == "Отключено") {
                connected = false
                connectButton.text = "ПОДКЛЮЧИТЬ"
            }
            updateActionButtons()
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
            setPadding(0, 0, 0, 0)
            setBackgroundColor(0xFF06162B.toInt())
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, dp(12))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(18))
        }
        val brandMark = ImageView(this).apply {
            setImageResource(R.drawable.sergex_brand)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "SERGEX shield and globe"
        }
        header.addView(brandMark, LinearLayout.LayoutParams(dp(112), dp(112)))
        val brandCopy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val title = TextView(this).apply {
            text = "SERGEX"
            textSize = 30f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(0xFFF4F8FF.toInt())
        }
        val vpnLabel = TextView(this).apply {
            text = "VPN  ·  SECURE GLOBAL CONNECTION"
            textSize = 10f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF36D7FF.toInt())
            setPadding(0, 2, 0, 5)
        }
        val expansion = TextView(this).apply {
            text = "Sergey’s Encrypted Global Exchange"
            textSize = 11f
            setTextColor(0xFF9FB8D5.toInt())
        }
        brandCopy.addView(title)
        brandCopy.addView(vpnLabel)
        brandCopy.addView(expansion)
        header.addView(brandCopy, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(header, matchWrap())

        val statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(15), dp(16), dp(14))
            background = roundedPanel(0xFF102B4A.toInt(), 0xFF1E78B7.toInt())
        }
        status = TextView(this).apply {
            text = "Отключено · нажмите «Обновить список»"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFFEAF6FF.toInt())
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        metrics = TextView(this).apply {
            text = "Время: 00:00    ↓ 0 КБ/с    ↑ 0 КБ/с"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xFF9EC5E8.toInt())
        }
        statusPanel.addView(status, matchWrap())
        statusPanel.addView(metrics, matchWrap())
        content.addView(statusPanel, matchWrap())

        connectButton = Button(this).apply {
            text = "ПОДКЛЮЧИТЬ"
            textSize = 17f
            letterSpacing = 0.04f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            isEnabled = false
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFF087CEB.toInt(), 0xFF05BFEF.toInt())
            ).apply { cornerRadius = 30f }
            setOnClickListener {
                if (connected) disconnectVpn() else selected?.let(::requestConnection)
            }
        }
        connectButton.minHeight = dp(60)
        connectButton.minimumHeight = dp(60)
        connectButton.setPadding(dp(12), dp(8), dp(12), dp(8))
        content.addView(connectButton, LinearLayout.LayoutParams(-1, dp(64)).apply {
            topMargin = dp(14)
            bottomMargin = dp(4)
        })

        autoButton = Button(this).apply {
            text = "⚡  Автовыбор из ТОП-5"
            isEnabled = false
            setOnClickListener { connectRandomTopFive() }
        }
        switchButton = Button(this).apply {
            text = "Настройки / исключения приложений"
            isEnabled = true
            setOnClickListener { showSplitTunnelingPicker() }
        }
        refreshButton = Button(this).apply {
            text = "Обновить список"
            setOnClickListener { refreshServers() }
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf(refreshButton, autoButton, switchButton).forEachIndexed { index, button ->
            button.isAllCaps = false
            button.textSize = 11f
            button.typeface = Typeface.DEFAULT_BOLD
            button.gravity = Gravity.CENTER
            button.minHeight = dp(56)
            button.minimumHeight = dp(56)
            button.setPadding(dp(5), dp(6), dp(5), dp(6))
            button.setTextColor(0xFFFFFFFF.toInt())
            button.background = roundedPanel(0xFF12436A.toInt(), 0xFF36B8E8.toInt())
            actionRow.addView(button, LinearLayout.LayoutParams(0, dp(68), 1f).apply {
                marginEnd = if (index == 2) 0 else dp(7)
            })
        }
        content.addView(actionRow, LinearLayout.LayoutParams(-1, dp(72)).apply {
            topMargin = dp(10)
            bottomMargin = dp(10)
        })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF22C8F5.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF173B5D.toInt())
            visibility = View.GONE
        }
        content.addView(progress, LinearLayout.LayoutParams(-1, dp(6)).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        })

        val serverHeading = TextView(this).apply {
            text = "ПРОВЕРЕННЫЕ СЕРВЕРЫ"
            textSize = 12f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF55D8FF.toInt())
            setPadding(dp(3), dp(14), dp(3), dp(8))
        }
        content.addView(serverHeading, matchWrap())
        countryFilter = Spinner(this).apply {
            background = roundedPanel(0xFF102B49.toInt(), 0xFF24547D.toInt())
            setPadding(10, 4, 10, 4)
        }
        countryFilter.minimumHeight = dp(56)
        countryFilter.setPadding(dp(12), dp(8), dp(12), dp(8))
        content.addView(countryFilter, LinearLayout.LayoutParams(-1, dp(58)).apply {
            topMargin = dp(3)
            bottomMargin = dp(12)
        })
        serversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(serversBox, matchWrap())

        val note = TextView(this).apply {
            text = "Показываются узлы, прошедшие TCP-проверку и два теста через Xray. Бесплатные серверы могут отключаться без предупреждения. Hysteria2 не поддерживается ядром Xray."
            textSize = 11f
            setTextColor(0xFF819BB8.toInt())
            setPadding(12, 12, 12, 12)
            background = roundedPanel(0xFF0B2038.toInt(), 0xFF1B3B59.toInt())
        }
        content.addView(note, matchWrap())

        scroll.addView(content)
        page.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        setContentView(page)
        updateActionButtons()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun displayCountry(node: ServerNode): String {
        val code = node.countryCode?.uppercase(Locale.ROOT)?.let { if (it == "UK") "GB" else it }
        val localized = code?.let { Locale("", it).getDisplayCountry(Locale("ru")) }
        return localized?.takeIf { it.isNotBlank() } ?: node.countryName?.takeIf { it.isNotBlank() } ?: "Неизвестно"
    }

    private fun roundedPanel(fill: Int, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = 20f
            if (stroke != 0) setStroke(1, stroke)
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
        val countries = verifiedServers.map { displayCountry(it.node) }
            .distinct().sorted()
        filterCountries = listOf("Все страны") + countries
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, filterCountries).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            setPadding(dp(10), dp(8), dp(10), dp(8))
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
            verifiedServers.filter { displayCountry(it.node) == chosenCountry }

        filtered.sortedBy { it.realDelayMs }.forEach(::addServerRow)
    }

    private fun addServerRow(server: VerifiedServer) {
        val node = server.node
        val country = displayCountry(node)
        val signalColor = when {
            server.realDelayMs <= 150L -> 0xFF22D58B.toInt()
            server.realDelayMs <= 400L -> 0xFFFFC857.toInt()
            else -> 0xFFFF657A.toInt()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = roundedPanel(
                if (selected?.id == node.id) 0xFF173F67.toInt() else 0xFF0D2540.toInt(),
                if (selected?.id == node.id) 0xFF22C8F5.toInt() else 0xFF1D4567.toInt()
            )
        }
        val signal = TextView(this).apply {
            text = "●"
            textSize = 21f
            setTextColor(signalColor)
            setPadding(0, 0, dp(12), 0)
        }
        val details = TextView(this).apply {
            text = "${node.flag}  $country\n${node.protocol.name}  ·  ${server.realDelayMs} ms\nTCP ${node.tcpPingMs} ms  ·  стабильность ${server.stabilityPercent}%"
            textSize = 12f
            setTextColor(0xFFE1EFFC.toInt())
            setLineSpacing(2f, 1.0f)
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
        serversBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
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
        val labels: Array<CharSequence> = apps.map { it.second as CharSequence }.toTypedArray()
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
        connectButton.text = if (connected) "ОТКЛЮЧИТЬ VPN" else "ПОДКЛЮЧИТЬ"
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
