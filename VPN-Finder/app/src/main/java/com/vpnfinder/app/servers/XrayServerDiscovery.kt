package com.vpnfinder.app.servers

import com.vpnfinder.app.xray.XrayOutboundProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class VerifiedServer(
    val node: ServerNode,
    val realDelayMs: Long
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
 * Two-stage filtering: TCP reachability first, then real Xray outbound HTTP probe.
 * Only nodes that pass the second stage are returned to the user interface.
 */
class XrayServerDiscovery(
    private val serverManager: ServerManager = ServerManager(),
    private val xrayProbe: XrayOutboundProbe = XrayOutboundProbe(),
    private val maxXrayCandidates: Int = 45,
    private val maxConcurrentXrayTests: Int = 3,
    private val maxResults: Int = 15
) {
    suspend fun refresh(): DiscoveryResult {
        val tcp = serverManager.refreshCandidates()
        val candidates = tcp.candidates.take(maxXrayCandidates)
        val semaphore = Semaphore(maxConcurrentXrayTests)

        val results = coroutineScope {
            candidates.map { node ->
                async(Dispatchers.IO) {
                    semaphore.withPermit { xrayProbe.test(node) }
                }
            }.awaitAll()
        }

        val verified = results
            .filter { it.error == null && it.delayMs >= 0L }
            .sortedBy { it.delayMs }
            .take(maxResults)
            .map { VerifiedServer(it.node, it.delayMs) }

        return DiscoveryResult(
            verified = verified,
            tcpCandidates = tcp.candidates.size,
            tcpTested = tcp.testedTcpCount,
            tcpSkippedByLimit = tcp.skippedByLimit,
            rejectedByTcp = tcp.rejectedCount,
            rejectedByXray = candidates.size - verified.size,
            sourceStats = tcp.sources
        )
    }
}
