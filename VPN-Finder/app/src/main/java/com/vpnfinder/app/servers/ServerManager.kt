package com.vpnfinder.app.servers

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class ProxyProtocol { VLESS, VMESS, TROJAN }

data class ServerNode(
    val id: String,
    val protocol: ProxyProtocol,
    val host: String,
    val port: Int,
    val remark: String,
    val countryCode: String?,
    val countryName: String?,
    val flag: String,
    val sourceId: String,
    val rawUri: String,
    // TCP connect time only; not proof of a working VPN tunnel.
    val tcpPingMs: Long
)

data class SourceLoadResult(
    val sourceId: String,
    val parsedCount: Int,
    val error: String? = null
)

data class RefreshResult(
    val candidates: List<ServerNode>,
    val sources: List<SourceLoadResult>,
    val rejectedCount: Int,
    val testedTcpCount: Int,
    val skippedByLimit: Int
)

data class GeoCountry(val countryCode: String, val countryName: String? = null)

fun interface GeoIpResolver {
    suspend fun lookup(ip: String): GeoCountry?
}

/**
 * Downloads public subscription text, parses supported share links and performs
 * a bounded TCP reachability test. A separate Xray full-tunnel probe is mandatory
 * before any candidate may be labelled as a working VPN in the UI.
 */
class ServerManager(
    private val sources: List<SubscriptionSource> = ServerSources.subscriptions,
    private val maxConcurrentChecks: Int = 24,
    private val maxCandidatesPerSource: Int = 150,
    private val maxTotalTcpCandidates: Int = 600,
    private val connectTimeoutMs: Int = 1_800,
    private val geoIpResolver: GeoIpResolver = IpWhoGeoIpResolver()
) {
    private val geoCache = ConcurrentHashMap<String, GeoCountry>()

    suspend fun refreshCandidates(): RefreshResult = coroutineScope {
        val loaded = sources.map { source ->
            async(Dispatchers.IO) {
                try {
                    source to decodeSubscription(download(source.url))
                        .lineSequence()
                        .mapNotNull { parseConfigLine(it, source.id) }
                        .toList()
                } catch (_: Exception) {
                    source to emptyList()
                }
            }
        }.awaitAll()

        val stats = loaded.map { (source, nodes) ->
            SourceLoadResult(
                sourceId = source.id,
                parsedCount = nodes.size,
                error = if (nodes.isEmpty()) "Источник недоступен или не содержит поддерживаемых конфигураций" else null
            )
        }

        val all = loaded.flatMap { it.second }
        val unique = all.distinctBy {
            "${it.protocol}|${it.host.lowercase(Locale.ROOT)}|${it.port}|${it.rawUri}"
        }

        // Sample each source evenly: one very large feed must not starve other protocols.
        val sourceGroups = unique.groupBy { it.sourceId }.values
            .map { group -> sampleEvenly(group, maxCandidatesPerSource) }
        val toCheck = mutableListOf<ServerNode>()
        var offset = 0
        while (toCheck.size < maxTotalTcpCandidates && sourceGroups.any { offset < it.size }) {
            for (group in sourceGroups) {
                if (offset < group.size && toCheck.size < maxTotalTcpCandidates) {
                    toCheck += group[offset]
                }
            }
            offset++
        }

        val semaphore = Semaphore(maxConcurrentChecks)
        val checked = toCheck.map { node ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    // Resolve GeoIP only for reachable endpoints to avoid thousands of lookups.
                    val ping = tcpConnectTime(node.host, node.port)
                    if (ping == null) null else resolveCountry(node).copy(tcpPingMs = ping)
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.tcpPingMs }

        RefreshResult(
            candidates = checked,
            sources = stats,
            rejectedCount = toCheck.size - checked.size,
            testedTcpCount = toCheck.size,
            skippedByLimit = unique.size - toCheck.size
        )
    }

    private fun sampleEvenly(nodes: List<ServerNode>, limit: Int): List<ServerNode> {
        if (nodes.size <= limit) return nodes
        return (0 until limit).map { index ->
            nodes[(index.toLong() * nodes.size / limit).toInt()]
        }
    }

    private fun download(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "VPN-Finder-Android/0.2")
        connection.setRequestProperty("Accept", "text/plain,*/*")
        try {
            val status = connection.responseCode
            require(status in 200..299) { "HTTP $status" }
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_SUBSCRIPTION_BYTES) { "Подписка превышает лимит 4 MiB" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return String(bytes, StandardCharsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private fun decodeSubscription(text: String): String {
        val trimmed = text.trim()
        if (containsSupportedUri(trimmed)) return trimmed
        // Some subscription files add comment/header lines before a Base64 payload.
        val compact = trimmed.lineSequence()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("")
            .filterNot(Char::isWhitespace)
        if (compact.isEmpty()) return ""
        val decoded = runCatching { Base64.decode(compact, Base64.DEFAULT) }
            .recoverCatching { Base64.decode(compact, Base64.URL_SAFE or Base64.NO_WRAP) }
            .getOrNull()
            ?.let { String(it, StandardCharsets.UTF_8) }
            ?: return trimmed
        return if (containsSupportedUri(decoded)) decoded else trimmed
    }

    private fun containsSupportedUri(text: String): Boolean =
        Regex("(?im)^\\s*(vless|vmess|trojan)://").containsMatchIn(text)

    private fun parseConfigLine(input: String, sourceId: String): ServerNode? {
        val line = input.trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        return when {
            line.startsWith("vless://", true) -> parseUriConfig(line, sourceId, ProxyProtocol.VLESS)
            line.startsWith("trojan://", true) -> parseUriConfig(line, sourceId, ProxyProtocol.TROJAN)
            line.startsWith("vmess://", true) -> parseVmess(line, sourceId)
            else -> null
        }
    }

    private fun parseUriConfig(line: String, sourceId: String, protocol: ProxyProtocol): ServerNode? =
        runCatching {
            val uri = java.net.URI(line)
            val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() } ?: return null
            val port = uri.port.takeIf { it in 1..65535 } ?: return null
            val tag = uri.rawFragment?.let { URLDecoder.decode(it, "UTF-8") }.orEmpty()
            val country = countryFromTag(tag)
            ServerNode(
                id = stableId(protocol, host, port, line),
                protocol = protocol,
                host = host,
                port = port,
                remark = tag.ifBlank { "${protocol.name} · $host" },
                countryCode = country,
                countryName = country?.let(::countryName),
                flag = country?.let(::countryFlag) ?: "🌐",
                sourceId = sourceId,
                rawUri = line,
                tcpPingMs = -1L
            )
        }.getOrNull()

    private fun parseVmess(line: String, sourceId: String): ServerNode? =
        runCatching {
            val encoded = line.substringAfter("vmess://").trim()
            val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }
                .recoverCatching { Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP) }
                .getOrThrow()
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val host = json.optString("add").takeIf { it.isNotBlank() } ?: return null
            val port = json.optString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val tag = json.optString("ps")
            val country = countryFromTag(tag)
            ServerNode(
                id = stableId(ProxyProtocol.VMESS, host, port, line),
                protocol = ProxyProtocol.VMESS,
                host = host,
                port = port,
                remark = tag.ifBlank { "VMESS · $host" },
                countryCode = country,
                countryName = country?.let(::countryName),
                flag = country?.let(::countryFlag) ?: "🌐",
                sourceId = sourceId,
                rawUri = line,
                tcpPingMs = -1L
            )
        }.getOrNull()

    private suspend fun resolveCountry(node: ServerNode): ServerNode {
        if (node.countryCode != null) return node
        val ip = withContext(Dispatchers.IO) {
            runCatching {
                InetAddress.getAllByName(node.host).firstOrNull { it is Inet4Address && isPublicAddress(it) }?.hostAddress
            }.getOrNull()
        } ?: return node

        val geo = geoCache[ip] ?: runCatching { geoIpResolver.lookup(ip) }.getOrNull()
            ?.also { geoCache[ip] = it }
        val code = geo?.countryCode?.uppercase(Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{2}")) }
            ?: return node

        return node.copy(
            countryCode = code,
            countryName = countryName(code),
            flag = countryFlag(code)
        )
    }

    private suspend fun tcpConnectTime(host: String, port: Int): Long? =
        withContext(Dispatchers.IO) {
            runCatching {
                withTimeout(connectTimeoutMs.toLong() + 700L) {
                    val address = InetAddress.getAllByName(host)
                        .firstOrNull { it is Inet4Address && isPublicAddress(it) }
                        ?: error("Нет публичного IPv4-адреса")
                    val started = System.nanoTime()
                    Socket().use { socket ->
                        socket.tcpNoDelay = true
                        socket.connect(InetSocketAddress(address, port), connectTimeoutMs)
                    }
                    (System.nanoTime() - started) / 1_000_000L
                }
            }.getOrNull()
        }

    private fun countryFromTag(tag: String): String? {
        val codePoints = tag.codePoints().toArray()
        for (index in 0 until codePoints.size - 1) {
            val first = codePoints[index]
            val second = codePoints[index + 1]
            if (first in 0x1F1E6..0x1F1FF && second in 0x1F1E6..0x1F1FF) {
                val code = buildString {
                    append((first - 0x1F1E6 + 'A'.code).toChar())
                    append((second - 0x1F1E6 + 'A'.code).toChar())
                }
                if (code in COUNTRY_NAMES) return code
            }
        }
        val upper = tag.uppercase(Locale.ROOT)
        COUNTRY_NAMES.keys.sortedByDescending(String::length).firstOrNull { code ->
            Regex("(^|[^A-Z])$code([^A-Z]|$)").containsMatchIn(upper)
        }?.let { return if (it == "UK") "GB" else it }

        val names = mapOf(
            "FRANCE" to "FR", "GERMANY" to "DE", "DEUTSCHLAND" to "DE",
            "UNITED STATES" to "US", "USA" to "US", "UNITED KINGDOM" to "GB",
            "ENGLAND" to "GB", "NETHERLANDS" to "NL", "HOLLAND" to "NL",
            "JAPAN" to "JP", "SINGAPORE" to "SG", "CANADA" to "CA",
            "SWEDEN" to "SE", "FINLAND" to "FI", "POLAND" to "PL",
            "ITALY" to "IT", "SPAIN" to "ES", "TURKEY" to "TR", "AUSTRALIA" to "AU"
        )
        return names.entries.firstOrNull { upper.contains(it.key) }?.value
    }

    private fun stableId(protocol: ProxyProtocol, host: String, port: Int, raw: String) =
        "${protocol.name}|${host.lowercase(Locale.ROOT)}|$port|${raw.hashCode()}"

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress
        ) return false

        if (address is Inet4Address) {
            val b = address.address.map { it.toInt() and 0xff }
            val a = b[0]; val second = b[1]; val third = b[2]
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false
            if (a == 100 && second in 64..127) return false
            if (a == 169 && second == 254) return false
            if (a == 172 && second in 16..31) return false
            if (a == 192 && (second == 168 || (second == 0 && third == 0) ||
                    (second == 0 && third == 2) || (second == 88 && third == 99))) return false
            if (a == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) return false
            if (a == 203 && second == 0 && third == 113) return false
        } else if (address is Inet6Address) {
            val first = address.address[0].toInt() and 0xff
            if (first and 0xE0 != 0x20) return false
        }
        return true
    }

    private fun countryName(code: String): String {
        val normalized = if (code == "UK") "GB" else code.uppercase(Locale.ROOT)
        return COUNTRY_NAMES[normalized]
            ?: Locale("", normalized).getDisplayCountry(Locale("ru")).takeIf { it.isNotBlank() }
            ?: normalized
    }

    private fun countryFlag(code: String): String {
        val normalized = if (code == "UK") "GB" else code
        if (normalized.length != 2) return "🌐"
        val first = 0x1F1E6 + (normalized[0].uppercaseChar() - 'A')
        val second = 0x1F1E6 + (normalized[1].uppercaseChar() - 'A')
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    companion object {
        private const val MAX_SUBSCRIPTION_BYTES = 4 * 1024 * 1024
        private val COUNTRY_NAMES = mapOf(
            "FR" to "Франция", "DE" to "Германия", "US" to "США", "GB" to "Великобритания",
            "UK" to "Великобритания", "NL" to "Нидерланды", "CA" to "Канада", "JP" to "Япония",
            "SG" to "Сингапур", "SE" to "Швеция", "FI" to "Финляндия", "PL" to "Польша",
            "IT" to "Италия", "ES" to "Испания", "TR" to "Турция", "AU" to "Австралия",
            "CH" to "Швейцария", "AT" to "Австрия", "BE" to "Бельгия", "CZ" to "Чехия",
            "DK" to "Дания", "NO" to "Норвегия", "IE" to "Ирландия", "RO" to "Румыния",
            "BG" to "Болгария", "BR" to "Бразилия", "IN" to "Индия", "KR" to "Южная Корея",
            "HK" to "Гонконг", "TW" to "Тайвань", "UA" to "Украина", "RU" to "Россия",
            "AE" to "ОАЭ", "IL" to "Израиль", "IR" to "Иран", "KZ" to "Казахстан"
        )
    }
}

class IpWhoGeoIpResolver : GeoIpResolver {
    override suspend fun lookup(ip: String): GeoCountry? = withContext(Dispatchers.IO) {
        runCatching {
            val encodedIp = java.net.URLEncoder.encode(ip, "UTF-8")
            val connection = URL("https://ipwho.is/$encodedIp").openConnection() as HttpURLConnection
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "GET"
            try {
                if (connection.responseCode !in 200..299) return@runCatching null
                val json = connection.inputStream.bufferedReader().use { it.readText() }
                val obj = JSONObject(json)
                if (!obj.optBoolean("success", false)) return@runCatching null
                val code = obj.optString("country_code").takeIf { it.length == 2 } ?: return@runCatching null
                GeoCountry(code, obj.optString("country").takeIf { it.isNotBlank() })
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }
}
