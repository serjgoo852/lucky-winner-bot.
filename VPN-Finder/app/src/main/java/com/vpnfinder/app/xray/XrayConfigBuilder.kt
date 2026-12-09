package com.vpnfinder.app.xray

import com.vpnfinder.app.servers.ProxyProtocol
import com.vpnfinder.app.servers.ServerNode
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Converts the three supported share-link formats to Xray JSON.
 * Unsupported transports are rejected rather than silently misconfigured.
 */
object XrayConfigBuilder {
    private const val TEST_DNS = "1.1.1.1"

    fun buildProbeConfig(node: ServerNode): String = buildConfig(node, tun = false)

    fun buildTunConfig(node: ServerNode, endpointIp: String): String =
        buildConfig(node, tun = true, endpointIp = endpointIp)

    private fun buildConfig(node: ServerNode, tun: Boolean, endpointIp: String? = null): String {
        val link = when (node.protocol) {
            ProxyProtocol.VLESS -> parseVless(node.rawUri)
            ProxyProtocol.VMESS -> parseVmess(node.rawUri)
            ProxyProtocol.TROJAN -> parseTrojan(node.rawUri)
        }

        val outbound = link.first
        val stream = link.second
        applyHostFallbacks(stream, node.host)
        if (endpointIp != null) {
            when (node.protocol) {
                ProxyProtocol.VLESS, ProxyProtocol.VMESS ->
                    outbound.getJSONArray("vnext").getJSONObject(0).put("address", endpointIp)
                ProxyProtocol.TROJAN ->
                    outbound.getJSONArray("servers").getJSONObject(0).put("address", endpointIp)
            }
        }
        val stream = link.second
        val outbounds = JSONArray().put(
            JSONObject()
                .put("tag", "proxy")
                .put("protocol", node.protocol.name.lowercase())
                .put("settings", outbound)
                .put("streamSettings", stream)
        ).put(JSONObject().put("tag", "direct").put("protocol", "freedom").put("settings", JSONObject()))
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole").put("settings", JSONObject()))

        val root = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("outbounds", outbounds)
            .put("routing", JSONObject().put("domainStrategy", "AsIs")
                .put("rules", JSONArray().put(JSONObject()
                    .put("type", "field")
                    .put("outboundTag", "proxy")
                    .put("network", "tcp,udp"))))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8"))
                .put("queryStrategy", "UseIPv4"))

        if (tun) {
            val settings = JSONObject()
                .put("name", "vpnfinder0")
                .put("MTU", 1500)
                .put("gateway", JSONArray().put("10.77.0.1/30").put("fd00:77::1/126"))
                .put("dns", JSONArray().put(TEST_DNS).put("2606:4700:4700::1111"))
            root.put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "tun")
                .put("protocol", "tun")
                .put("settings", settings)))
        } else {
            root.put("inbounds", JSONArray())
        }
        return root.toString()
    }

    private fun parseVless(raw: String): Pair<JSONObject, JSONObject> {
        val uri = URI(raw)
        val uuid = requireNotNull(uri.rawUserInfo) { "В ссылке VLESS отсутствует UUID" }
        val q = query(uri.rawQuery)
        val user = JSONObject().put("id", decode(uuid)).put("encryption", q["encryption"] ?: "none")
        q["flow"]?.takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
        val settings = JSONObject().put("vnext", JSONArray().put(JSONObject()
            .put("address", requireNotNull(uri.host))
            .put("port", validPort(uri.port))
            .put("users", JSONArray().put(user))))
        return settings to streamSettings(q, q["type"] ?: "tcp")
    }

    private fun parseVmess(raw: String): Pair<JSONObject, JSONObject> {
        val encoded = raw.substringAfter("vmess://")
        val bytes = runCatching { android.util.Base64.decode(encoded, android.util.Base64.DEFAULT) }
            .recoverCatching { android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP) }
            .getOrThrow()
        val decoded = String(bytes, StandardCharsets.UTF_8)
        val vm = JSONObject(decoded)
        val host = vm.optString("add")
        val port = vm.optString("port").toInt()
        require(host.isNotBlank() && port in 1..65535) { "Неверный VMess endpoint" }
        val user = JSONObject()
            .put("id", vm.optString("id"))
            .put("alterId", vm.optInt("aid", 0))
            .put("security", vm.optString("scy").ifBlank { "auto" })
        val settings = JSONObject().put("vnext", JSONArray().put(JSONObject()
            .put("address", host).put("port", port).put("users", JSONArray().put(user))))
        val q = mutableMapOf<String, String>()
        q["type"] = vm.optString("net").ifBlank { "tcp" }
        q["security"] = vm.optString("tls").ifBlank { "none" }
        q["sni"] = vm.optString("sni").ifBlank { vm.optString("host") }
        q["host"] = vm.optString("host")
        q["path"] = vm.optString("path")
        q["fp"] = vm.optString("fp")
        q["serviceName"] = vm.optString("path")
        return settings to streamSettings(q, q["type"]!!)
    }

    private fun parseTrojan(raw: String): Pair<JSONObject, JSONObject> {
        val uri = URI(raw)
        val password = decode(requireNotNull(uri.rawUserInfo) { "В ссылке Trojan отсутствует пароль" })
        val q = query(uri.rawQuery)
        if (q["ws"] == "1" && q["type"].isNullOrBlank()) {
            q["type"] = "ws"
            q["path"] = q["wspath"].orEmpty()
        }
        if (q["security"].isNullOrBlank()) q["security"] = "tls"
        val settings = JSONObject().put("servers", JSONArray().put(JSONObject()
            .put("address", requireNotNull(uri.host))
            .put("port", validPort(uri.port))
            .put("password", password)))
        return settings to streamSettings(q, q["type"] ?: "tcp")
    }

    private fun streamSettings(q: Map<String, String>, network: String): JSONObject {
        val allowed = setOf("tcp", "ws", "grpc")
        require(network.lowercase() in allowed) { "Транспорт $network пока не поддерживается" }
        val stream = JSONObject().put("network", network.lowercase())
        val security = q["security"]?.lowercase().orEmpty()
        when (security) {
            "", "none" -> stream.put("security", "none")
            "tls" -> {
                stream.put("security", "tls")
                val tls = JSONObject().put("allowInsecure", false)
                q["sni"]?.takeIf { it.isNotBlank() }?.let { tls.put("serverName", it) }
                q["fp"]?.takeIf { it.isNotBlank() }?.let { tls.put("fingerprint", it) }
                q["alpn"]?.takeIf { it.isNotBlank() }?.let { tls.put("alpn", JSONArray(it.split(','))) }
                stream.put("tlsSettings", tls)
            }
            "reality" -> {
                stream.put("security", "reality")
                val reality = JSONObject()
                q["sni"]?.takeIf { it.isNotBlank() }?.let { reality.put("serverName", it) }
                q["fp"]?.takeIf { it.isNotBlank() }?.let { reality.put("fingerprint", it) }
                q["pbk"]?.takeIf { it.isNotBlank() }?.let { reality.put("publicKey", it) }
                q["sid"]?.takeIf { it.isNotBlank() }?.let { reality.put("shortId", it) }
                q["spx"]?.takeIf { it.isNotBlank() }?.let { reality.put("spiderX", it) }
                require(reality.has("publicKey") && reality.has("serverName")) {
                    "В REALITY отсутствует public key или SNI"
                }
                stream.put("realitySettings", reality)
            }
            else -> error("Неизвестный тип защиты: $security")
        }

        when (network.lowercase()) {
            "ws" -> {
                val ws = JSONObject()
                q["path"]?.takeIf { it.isNotBlank() }?.let { ws.put("path", decode(it)) }
                val host = q["host"] ?: q["authority"]
                host?.takeIf { it.isNotBlank() }?.let { ws.put("headers", JSONObject().put("Host", it)) }
                stream.put("wsSettings", ws)
            }
            "grpc" -> {
                val grpc = JSONObject()
                q["serviceName"]?.takeIf { it.isNotBlank() }?.let { grpc.put("serviceName", it) }
                q["authority"]?.takeIf { it.isNotBlank() }?.let { grpc.put("authority", it) }
                grpc.put("multiMode", q["mode"] == "multi")
                stream.put("grpcSettings", grpc)
            }
            "tcp" -> {
                if (q["headerType"] == "http" || q["type"] == "http") {
                    stream.put("tcpSettings", JSONObject().put("header", JSONObject().put("type", "http")))
                }
            }
        }
        return stream
    }

    private fun applyHostFallbacks(stream: JSONObject, host: String) {
        when (stream.optString("security")) {
            "tls" -> {
                val tls = stream.optJSONObject("tlsSettings") ?: JSONObject()
                if (tls.optString("serverName").isBlank()) tls.put("serverName", host)
                stream.put("tlsSettings", tls)
            }
            "reality" -> {
                val reality = stream.optJSONObject("realitySettings") ?: JSONObject()
                if (reality.optString("serverName").isBlank()) reality.put("serverName", host)
                stream.put("realitySettings", reality)
            }
        }
        if (stream.optString("network") == "ws") {
            val ws = stream.optJSONObject("wsSettings") ?: JSONObject()
            val headers = ws.optJSONObject("headers") ?: JSONObject()
            if (headers.optString("Host").isBlank()) headers.put("Host", host)
            ws.put("headers", headers)
            stream.put("wsSettings", ws)
        }
        if (stream.optString("network") == "grpc") {
            val grpc = stream.optJSONObject("grpcSettings") ?: JSONObject()
            if (grpc.optString("authority").isBlank()) grpc.put("authority", host)
            stream.put("grpcSettings", grpc)
        }
    }

    private fun query(raw: String?): MutableMap<String, String> {
        val result = linkedMapOf<String, String>()
        raw.orEmpty().split('&').filter { it.isNotBlank() }.forEach { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            result[decode(key)] = decode(value)
        }
        return result
    }

    private fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    private fun validPort(port: Int): Int = port.also { require(it in 1..65535) { "Неверный порт" } }
}
