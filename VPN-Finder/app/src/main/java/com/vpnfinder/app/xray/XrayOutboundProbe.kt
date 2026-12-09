package com.vpnfinder.app.xray

import com.vpnfinder.app.servers.ServerNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import libv2ray.Libv2ray

data class XrayProbeResult(val node: ServerNode, val delayMs: Long, val error: String? = null)

/**
 * Real Xray outbound check. AndroidLibXrayLite creates a temporary Xray instance
 * and requests a 204 endpoint through the configured outbound. TCP-only nodes never
 * enter the verified list. One probe is bounded to 3.5 seconds.
 */
class XrayOutboundProbe(
    private val url: String = "https://www.gstatic.com/generate_204",
    private val timeoutMs: Long = 3_500L
) {
    suspend fun test(node: ServerNode): XrayProbeResult = withContext(Dispatchers.IO) {
        try {
            val config = XrayConfigBuilder.buildProbeConfig(node)
            val delay = withTimeout(timeoutMs) {
                Libv2ray.measureOutboundDelay(config, url)
            }
            if (delay >= 0L) XrayProbeResult(node, delay)
            else XrayProbeResult(node, -1L, "Xray не получил успешный HTTP-ответ")
        } catch (e: Exception) {
            XrayProbeResult(node, -1L, e.message ?: "Ошибка проверки Xray")
        }
    }
}
