# Источники VPN-конфигураций

В приложении настроены открытые GitHub Raw feeds. Они предоставляют пользовательские share links, а не гарантированно живые серверы. Каждый кандидат проверяется локально; источник не подтверждает работоспособность конкретного узла.

## Подписки в приложении

| Источник | Raw URL | Поддерживаемые ссылки |
|---|---|---|
| Barry-far V2ray-Config — VLESS | https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vless.txt | VLESS |
| Barry-far V2ray-Config — VMess | https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vmess.txt | VMess |
| Barry-far V2ray-Config — Trojan | https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/trojan.txt | Trojan |
| ermaozi/get_subscribe | https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/v2ray.txt | VLESS / VMess / Trojan |
| MahdiBland/V2RayAggregator | https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/Eternity.txt | VLESS / VMess / Trojan, если присутствуют в текущем feed |

Ссылки настраиваются централизованно в `app/src/main/java/com/vpnfinder/app/servers/ServerSources.kt`.

## Правила допуска

- Скачивание выполняется обычным HTTPS GET; платные API не используются.
- Base64-подписки декодируются локально.
- В каталог не включаются неизвестные протоколы и неподдерживаемые транспорты.
- Сначала проверяется TCP endpoint, затем Xray outbound выполняет повторные HTTPS Real Delay проверки.
- Серверы с ошибкой или задержкой выше 1500 мс исключаются.
- Hysteria2 не поддерживается Xray-core и не объявляется рабочим протоколом.
- VPN Gate не используется в этой схеме. Не добавлять источники, требующие CAPTCHA bypass, массовой регистрации или нарушающие запрет автоматического сбора.
- Не записывать URI-конфиги, UUID и пароли в логи.
