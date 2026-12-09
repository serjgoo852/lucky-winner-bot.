# VPN Finder — Android (Xray)

Android-приложение для поиска и проверки бесплатных публичных VLESS / VMess / Trojan узлов из открытых GitHub-подписок.

## Текущая архитектура

1. Источники находятся в app/src/main/java/com/vpnfinder/app/servers/ServerSources.kt.
2. ServerManager параллельно скачивает подписки, декодирует Base64, разбирает VLESS / VMess / Trojan, определяет страну по тегу/флагу или бесплатному GeoIP lookup и проверяет TCP-доступность.
3. XrayServerDiscovery берёт ограниченный набор TCP-кандидатов и проверяет каждый через AndroidLibXrayLite методом measureOutboundDelay до https://www.gstatic.com/generate_204. Только успешный HTTP-ответ через Xray попадает в UI. Показывается до 15 лучших узлов.
4. XrayVpnService создаёт Android VpnService TUN, исключает публичный IPv4 выбранного сервера из маршрута VPN во избежание петли и запускает Xray через CoreController.startLoop.
5. MainActivity содержит кнопки «Обновить серверы», «Подключить», «Отключить» и список проверенных узлов.

## Подписки

- Barry-far V2ray-Config — отдельные raw-фиды VLESS, VMess и Trojan.
- ermaozi/get_subscribe — смешанный raw-фид; неподдерживаемые протоколы игнорируются.

Ссылки меняются в ServerSources.kt. Содержимое подписок считается недоверенным и может включать устаревшие/неработающие конфигурации.

## Xray engine и сборка

В CI из фиксированного коммита 2dust/AndroidLibXrayLite собирается app/libs/libv2ray.aar с помощью Go 1.27, Android NDK и gomobile. Лицензия LGPL-3.0 копируется в app/src/main/assets/ANDROIDLIBXRAYLITE-LICENSE.txt. Зависимость AAR не скачивается из платного или неизвестного Maven-репозитория.

Для локальной сборки сначала необходимо собрать AAR по инструкции upstream AndroidLibXrayLite, положить его в app/libs/libv2ray.aar, затем выполнить gradle assembleDebug.

## Ограничения, которые нельзя скрывать

- TCP connect — только быстрый первый фильтр, не подтверждение VPN.
- Xray outbound probe — реальный запрос через proxy outbound, но не полноценная проверка всего Android TUN на физическом устройстве. После подключения нужна проверка внешнего IP и доступа к нескольким HTTPS-сайтам на целевом телефоне.
- Поддерживаются transports tcp, ws, grpc; неподдерживаемые transports (например, xhttp) отбрасываются, а не показываются как рабочие.
- Для защиты от routing loop выбранный endpoint разрешается в публичный IPv4 и исключается из Android VPN-маршрута. Минимальная версия Android 13 (API 33), поскольку используется VpnService.Builder.excludeRoute.
- Бесплатные публичные узлы могут исчезнуть или перестать работать сразу после проверки. Нельзя обещать постоянную доступность.
- Реальные тесты Xray, VPN TUN, внешнего IP и HTTPS на Huawei nova 12s ещё должны быть выполнены до выпуска финального APK.

## Безопасность

Не добавлять источники, требующие обхода CAPTCHA, автоматического массового создания аккаунтов или использования чужих учётных данных. Не записывать URI-конфиги/UUID/пароли в журналы.