package com.vpnfinder.app

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var backend: GoBackend
    private lateinit var status: TextView
    private lateinit var selected: TextView
    private lateinit var importButton: Button
    private lateinit var connectButton: Button
    private var config: Config? = null
    private var tunnelUp = false

    private val tunnel = object : Tunnel {
        override fun getName(): String = "vpnfinder"
        override fun onStateChange(newState: Tunnel.State) {
            runOnUiThread {
                tunnelUp = newState == Tunnel.State.UP
                updateConnectionUi()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        backend = GoBackend(applicationContext)
        buildUi()
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(0xFFF4F7FB.toInt())
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val heading = TextView(this).apply {
            text = "VPN Finder"
            textSize = 30f
            setTextColor(0xFF14243A.toInt())
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Поиск и проверка VPN-соединений"
            textSize = 15f
            setTextColor(0xFF526176.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 24)
        }
        status = TextView(this).apply {
            text = "Статус: отключено"
            textSize = 17f
            setTextColor(0xFF14243A.toInt())
            gravity = Gravity.CENTER
            setPadding(12, 18, 12, 18)
        }
        selected = TextView(this).apply {
            text = "Сервер не выбран. Импортируйте WireGuard-конфигурацию (.conf)."
            textSize = 14f
            setTextColor(0xFF526176.toInt())
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 20)
        }
        importButton = Button(this).apply {
            text = "Добавить конфигурацию"
            setOnClickListener { chooseConfig() }
        }
        connectButton = Button(this).apply {
            text = "Подключить"
            isEnabled = false
            setOnClickListener { toggleConnection() }
        }
        val note = TextView(this).apply {
            text = "На первом этапе приложение уже умеет импортировать WireGuard-файл и управлять настоящим VPN-туннелем. Автоматический каталог серверов будет подключён после проверки разрешённых бесплатных источников. Непроверенные адреса не показываются."
            textSize = 13f
            setTextColor(0xFF64748B.toInt())
            setPadding(8, 28, 8, 8)
        }

        content.addView(heading, matchWrap())
        content.addView(subtitle, matchWrap())
        content.addView(status, matchWrap())
        content.addView(selected, matchWrap())
        content.addView(importButton, matchWrap())
        content.addView(connectButton, matchWrap())
        content.addView(note, matchWrap())
        scroll.addView(content)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        setContentView(page)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = 10 }

    private fun chooseConfig() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_CONFIG)
    }

    @Deprecated("Legacy callback kept for compatibility with the minimal Android activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return

        when (requestCode) {
            REQUEST_CONFIG -> {
                val uri = data?.data ?: return
                try {
                    val parsed = contentResolver.openInputStream(uri)?.use { input ->
                        Config.parse(BufferedReader(InputStreamReader(input, Charsets.UTF_8)))
                    } ?: throw IllegalStateException("Не удалось открыть файл")
                    config = parsed
                    selected.text = "Конфигурация загружена и проверена на корректность формата WireGuard."
                    status.text = "Статус: готово к подключению"
                    connectButton.isEnabled = true
                } catch (e: Exception) {
                    config = null
                    connectButton.isEnabled = false
                    status.text = "Ошибка конфигурации: ${e.message ?: "неизвестная ошибка"}"
                }
            }
            REQUEST_VPN_PERMISSION -> connectNow()
        }
    }

    private fun toggleConnection() {
        if (tunnelUp) {
            worker.execute {
                try {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                    runOnUiThread { status.text = "Статус: отключено" }
                } catch (e: Exception) {
                    runOnUiThread { status.text = "Ошибка отключения: ${e.message}" }
                }
            }
            return
        }

        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            startActivityForResult(permissionIntent, REQUEST_VPN_PERMISSION)
        } else {
            connectNow()
        }
    }

    private fun connectNow() {
        val loaded = config ?: return
        connectButton.isEnabled = false
        status.text = "Статус: подключение…"
        worker.execute {
            try {
                backend.setState(tunnel, Tunnel.State.UP, loaded)
                runOnUiThread { status.text = "Статус: VPN подключён" }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Не удалось подключиться: ${e.message ?: "ошибка VPN"}"
                    connectButton.isEnabled = true
                }
            }
        }
    }

    private fun updateConnectionUi() {
        status.text = if (tunnelUp) "Статус: VPN подключён" else "Статус: отключено"
        connectButton.text = if (tunnelUp) "Отключить" else "Подключить"
        connectButton.isEnabled = config != null
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_CONFIG = 4101
        private const val REQUEST_VPN_PERMISSION = 4102
    }
}
