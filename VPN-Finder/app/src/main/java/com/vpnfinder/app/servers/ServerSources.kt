package com.vpnfinder.app.servers

/**
 * Публичные подписки. Ссылки проверены 2026-12-09.
 * Входящие записи недоверенные; поддерживаются только VLESS, VMess и Trojan.
 */
data class SubscriptionSource(
    val id: String,
    val title: String,
    val url: String
)

object ServerSources {
    val subscriptions = listOf(
        SubscriptionSource(
            "barry-vless",
            "Barry-far VLESS",
            "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vless.txt"
        ),
        SubscriptionSource(
            "barry-vmess",
            "Barry-far VMess",
            "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vmess.txt"
        ),
        SubscriptionSource(
            "barry-trojan",
            "Barry-far Trojan",
            "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/trojan.txt"
        ),
        SubscriptionSource(
            "ermaozi-mixed",
            "ermaozi mixed (VLESS / VMess / Trojan)",
            "https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/v2ray.txt"
        ),
        SubscriptionSource(
            "mahdibland-eternity",
            "MahdiBland Eternity (VMess / Trojan; other protocols ignored)",
            "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/Eternity.txt"
        )
    )
}
