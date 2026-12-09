package com.vpnfinder.app.xray

import com.vpnfinder.app.servers.ServerNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.Libv2ray

data class XrayProbeResult(val node: ServerNode, val delayMs: Long, val error: String? = null)

/**
 * Measures the real Xray outbound delay using the existing AndroidLibXrayLite API.
 * Kotlin bounds the coroutine wait; the native blocking call itself may not be
 * interruptible until AndroidLibXrayLite returns.
 */
class XrayOutboundProbe(
    private val url: String = "https://www.gstatic.com/generate_204",
    private val timeoutMs: Long = 3_000L
) {
    suspend fun test(node: ServerNode): XrayProbeResult = withContext(Dispatchers.IO) {
        try {
            val config = XrayConfigBuilder.buildProbeConfig(node)
            val delay = withTimeoutOrNull(timeoutMs) {
                Libv2ray.measureOutboundDelay(config, url)
            } ?: return@withContext XrayProbeResult(
                node,
                -1L,
                "Превышено время ожидания проверки Xray (${timeoutMs} мс)"
            )

            if (delay >= 0L) {
                XrayProbeResult(node, delay)
            } else {
                XrayProbeResult(node, -1L, "Xray не получил успешный HTTP-ответ")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            XrayProbeResult(node, -1L, error.message ?: "Ошибка проверки Xray")
        }
    }
}