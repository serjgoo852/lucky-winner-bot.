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
 * Prioritizes VLESS Reality (especially WS/gRPC), Trojan, then other VLESS/VMess.
 * Candidates are shuffled inside each priority group to avoid testing the same
 * first endpoints on every refresh. Each candidate gets one Xray probe.
 */
class XrayServerDiscovery(
    private val serverManager: ServerManager = ServerManager(),
    private val xrayProbe: XrayOutboundProbe = XrayOutboundProbe(),
    private val maxXrayCandidates: Int = 200,
    private val xrayBatchSize: Int = 60,
    private val maxConcurrentXrayTests: Int = 3,
    private val targetVerifiedResults: Int = 10,
    private val maxResults: Int = 15,
    private val maxAllowedDelayMs: Long = 3_500L
) {
    suspend fun refresh(
        onProgress: suspend (Int, Int, String) -> Unit = { _, _, _ -> }
    ): DiscoveryResult {
        onProgress(0, 0, "Загружаю подписки и проверяю TCP-доступность…")
        val tcp = serverManager.refreshCandidates()

        // Keep protocol priority deterministic, but randomize nodes within each
        // bucket so repeated refreshes do not probe the same endpoints first.
        val candidates = tcp.candidates
            .groupBy { protocolPriority(it) }
            .toSortedMap()
            .values
            .flatMap { bucket -> bucket.shuffled() }
            .take(maxXrayCandidates)

        onProgress(
            0,
            candidates.size,
            "TCP проверено: ${tcp.testedTcpCount}; живых адресов: ${tcp.candidates.size}. Проверяю Xray…"
        )

        val semaphore = Semaphore(maxConcurrentXrayTests)
        val completed = AtomicInteger(0)
        val passedXray = mutableListOf<VerifiedServer>()
        var checkedCount = 0

        // Test in batches. Stop as soon as enough usable nodes are found, while
        // retaining a hard upper bound of maxXrayCandidates.
        for (batch in candidates.chunked(xrayBatchSize)) {
            if (passedXray.size >= targetVerifiedResults) break

            val batchResults = coroutineScope {
                batch.map { node ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val probe = xrayProbe.test(node)
                            val done = completed.incrementAndGet()
                            withContext(Dispatchers.Main.immediate) {
                                onProgress(done, candidates.size, "Проверка Xray: $done/${candidates.size}")
                            }
                            if (probe.error == null && probe.delayMs in 0..maxAllowedDelayMs) {
                                // A single successful probe is used by design; no
                                // second request is made just to estimate variance.
                                VerifiedServer(node, probe.delayMs, 100)
                            } else {
                                null
                            }
                        }
                    }
                }.awaitAll()
            }

            checkedCount += batch.size
            passedXray += batchResults.filterNotNull()
        }

        val verified = passedXray
            .sortedWith(compareBy<VerifiedServer> { it.realDelayMs }.thenByDescending { it.stabilityPercent })
            .take(maxResults)

        onProgress(checkedCount, checkedCount, "Проверка Xray завершена: найдено рабочих узлов — ${verified.size}")

        return DiscoveryResult(
            verified = verified,
            tcpCandidates = tcp.candidates.size,
            tcpTested = tcp.testedTcpCount,
            tcpSkippedByLimit = tcp.skippedByLimit,
            rejectedByTcp = tcp.rejectedCount,
            rejectedByXray = checkedCount - passedXray.size,
            sourceStats = tcp.sources
        )
    }

    private fun protocolPriority(node: ServerNode): Int {
        val raw = node.rawUri.lowercase()
        val query = raw.substringAfter('?', "").substringBefore('#')
        val isReality = Regex("(^|&)security=reality(&|$)").containsMatchIn(query)
        val isWsOrGrpc = Regex("(^|&)type=(ws|grpc)(&|$)").containsMatchIn(query)

        return when {
            node.protocol == ProxyProtocol.VLESS && isReality && isWsOrGrpc -> 0
            node.protocol == ProxyProtocol.VLESS && isReality -> 1
            node.protocol == ProxyProtocol.TROJAN -> 2
            node.protocol == ProxyProtocol.VLESS && isWsOrGrpc -> 3
            node.protocol == ProxyProtocol.VLESS -> 4
            node.protocol == ProxyProtocol.VMESS -> 5
            else -> 6
        }
    }
}
