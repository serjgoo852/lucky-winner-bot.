package com.vpnfinder.app.servers

import com.vpnfinder.app.xray.XrayOutboundProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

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
 * Loads TCP-reachable nodes, prioritizes useful protocols and checks at most
 * 200 shuffled candidates. A refresh cancels the previous refresh. Four workers
 * probe in parallel and the queue is stopped immediately after five successes.
 */
class XrayServerDiscovery(
    private val serverManager: ServerManager = ServerManager(),
    private val xrayProbe: XrayOutboundProbe = XrayOutboundProbe(),
    private val maxXrayCandidates: Int = 200,
    private val maxConcurrentXrayTests: Int = 4,
    private val targetVerifiedResults: Int = 5,
    private val maxAllowedDelayMs: Long = 3_500L
) {
    @Volatile
    private var searchJob: Job? = null

    suspend fun refresh(
        onProgress: suspend (Int, Int, String) -> Unit = { _, _, _ -> }
    ): DiscoveryResult {
        val current = currentCoroutineContext()[Job]
            ?: error("Поиск должен выполняться внутри корутины")
        searchJob?.takeIf { it !== current }?.cancel()
        searchJob = current

        return try {
            performRefresh(onProgress)
        } finally {
            if (searchJob === current) searchJob = null
        }
    }

    private suspend fun performRefresh(
        onProgress: suspend (Int, Int, String) -> Unit
    ): DiscoveryResult {
        onProgress(0, 0, "Загружаю подписки и проверяю TCP-доступность…")
        val tcp = serverManager.refreshCandidates()

        val candidates = tcp.candidates
            .groupBy(::protocolPriority)
            .toSortedMap()
            .values
            .flatMap { it.shuffled() }
            .shuffled()
            .take(maxXrayCandidates)

        onProgress(
            0,
            candidates.size,
            "TCP проверено: ${tcp.testedTcpCount}; живых адресов: ${tcp.candidates.size}. Проверяю Xray…"
        )

        if (candidates.isEmpty()) {
            onProgress(0, 0, "TCP-доступных серверов не найдено")
            return DiscoveryResult(
                verified = emptyList(),
                tcpCandidates = tcp.candidates.size,
                tcpTested = tcp.testedTcpCount,
                tcpSkippedByLimit = tcp.skippedByLimit,
                rejectedByTcp = tcp.rejectedCount,
                rejectedByXray = 0,
                sourceStats = tcp.sources
            )
        }

        val semaphore = Semaphore(maxConcurrentXrayTests)
        val candidateQueue = Channel<ServerNode>(Channel.UNLIMITED)
        val resultQueue = Channel<Pair<ServerNode, VerifiedServer?>>(Channel.UNLIMITED)
        val verified = mutableListOf<VerifiedServer>()
        var checkedCount = 0

        coroutineScope {
            val workers = List(maxConcurrentXrayTests) {
                async(Dispatchers.IO) {
                    for (node in candidateQueue) {
                        val result = semaphore.withPermit {
                            try {
                                val probe = xrayProbe.test(node)
                                if (probe.error == null && probe.delayMs in 0..maxAllowedDelayMs) {
                                    VerifiedServer(node, probe.delayMs, 100)
                                } else {
                                    null
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        resultQueue.send(node to result)
                    }
                }
            }

            try {
                candidates.forEach { candidateQueue.send(it) }
                candidateQueue.close()

                while (checkedCount < candidates.size && verified.size < targetVerifiedResults) {
                    val (node, result) = resultQueue.receive()
                    checkedCount++
                    if (result != null) verified += result

                    val count = checkedCount
                    val found = verified.size
                    withContext(Dispatchers.Main.immediate) {
                        onProgress(
                            count,
                            candidates.size,
                            "Проверка Xray: $count/${candidates.size} · найдено: $found/$targetVerifiedResults"
                        )
                    }
                }
            } finally {
                candidateQueue.close()
                workers.forEach { it.cancel() }
                resultQueue.close()
            }
        }

        val sorted = verified.sortedBy { it.realDelayMs }
        onProgress(
            checkedCount,
            candidates.size,
            "Проверка завершена: найдено рабочих серверов — ${sorted.size}"
        )

        return DiscoveryResult(
            verified = sorted,
            tcpCandidates = tcp.candidates.size,
            tcpTested = tcp.testedTcpCount,
            tcpSkippedByLimit = tcp.skippedByLimit,
            rejectedByTcp = tcp.rejectedCount,
            rejectedByXray = checkedCount - sorted.size,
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