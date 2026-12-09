package com.vpnfinder.app.servers

import com.vpnfinder.app.xray.XrayOutboundProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max

data class VerifiedServer(
    val node: ServerNode,
    val realDelayMs: Long,
    val stabilityPercent: Int
)

data class DiscoveryResult(
    val verified: List<VerifiedServer>,
    val tcpCandidates: Int,
    val tcpTested: Int,
    val tcpSkippedByLimit: Int,
    val rejectedByTcp: Int,
    val rejectedByXray: Int,
    val sourceStats: List<SourceLoadResult>
)

/**
 * Prioritizes VLESS Reality and Trojan, then performs two independent Xray
 * outbound checks. Hysteria2 is intentionally not accepted: Xray-core does
 * not implement Hysteria2; that protocol requires a sing-box engine.
 */
class XrayServerDiscovery(
    private val serverManager: ServerManager = ServerManager(),
    private val xrayProbe: XrayOutboundProbe = XrayOutboundProbe(),
    private val maxXrayCandidates: Int = 60,
    private val maxConcurrentXrayTests: Int = 3,
    private val maxResults: Int = 15,
    private val maxAllowedDelayMs: Long = 1_500L
) {
    suspend fun refresh(
        onProgress: suspend (Int, Int, String) -> Unit = { _, _, _ -> }
    ): DiscoveryResult {
        onProgress(0, 0, "Загружаю подписки и проверяю TCP-доступность…")
        val tcp = serverManager.refreshCandidates()
        val priorityBuckets = tcp.candidates.groupBy { protocolPriority(it) }.toSortedMap()
        val perProtocolSample = (maxXrayCandidates / priorityBuckets.size.coerceAtLeast(1)).coerceAtLeast(5)
        val balancedCandidates = priorityBuckets.values.flatMap { bucket ->
            bucket.sortedBy { it.tcpPingMs }.take(perProtocolSample)
        }
        val candidates = (balancedCandidates + tcp.candidates
            .sortedWith(compareBy<ServerNode> { protocolPriority(it) }.thenBy { it.tcpPingMs }))
            .distinctBy { it.id }
            .take(maxXrayCandidates)
        onProgress(0, candidates.size, "TCP проверено: ${tcp.testedTcpCount}; живых адресов: ${tcp.candidates.size}. Проверяю Xray…")
        val semaphore = Semaphore(maxConcurrentXrayTests)
        val completed = AtomicInteger(0)

        val results = coroutineScope {
            candidates.map { node ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val first = xrayProbe.test(node)
                        val second = if (first.error == null && first.delayMs in 0..maxAllowedDelayMs) {
                            xrayProbe.test(node)
                        } else {
                            first
                        }
                        val done = completed.incrementAndGet()
                        withContext(Dispatchers.Main.immediate) {
                            onProgress(done, candidates.size, "Проверка Xray: $done/${candidates.size}")
                        }
                        if (first.error != null || second.error != null ||
                            first.delayMs !in 0..maxAllowedDelayMs ||
                            second.delayMs !in 0..maxAllowedDelayMs
                        ) null else {
                            val average = (first.delayMs + second.delayMs) / 2L
                            val spread = abs(first.delayMs - second.delayMs)
                            val stability = (100L - (spread * 100L / max(1L, max(first.delayMs, second.delayMs))))
                                .coerceIn(0L, 100L).toInt()
                            VerifiedServer(node, average, stability)
                        }
                    }
                }
            }.awaitAll()
        }

        val passedXray = results.filterNotNull()
        val verified = passedXray
            .sortedWith(compareBy<VerifiedServer> { it.realDelayMs }.thenByDescending { it.stabilityPercent })
            .take(maxResults)

        return DiscoveryResult(
            verified = verified,
            tcpCandidates = tcp.candidates.size,
            tcpTested = tcp.testedTcpCount,
            tcpSkippedByLimit = tcp.skippedByLimit,
            rejectedByTcp = tcp.rejectedCount,
            rejectedByXray = candidates.size - passedXray.size,
            sourceStats = tcp.sources
        )
    }

    private fun protocolPriority(node: ServerNode): Int {
        val raw = node.rawUri.lowercase()
        val query = raw.substringAfter('?', "").substringBefore('#')
        return when {
            node.protocol == ProxyProtocol.VLESS && Regex("(^|&)security=reality(&|$)").containsMatchIn(query) -> 0
            node.protocol == ProxyProtocol.TROJAN -> 1
            node.protocol == ProxyProtocol.VLESS -> 2
            node.protocol == ProxyProtocol.VMESS -> 3
            else -> 4
        }
    }
}
