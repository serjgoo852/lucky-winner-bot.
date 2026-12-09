# Android-приложение

Исходный Android Gradle-проект находится в каталоге `../app`.

- Язык: Kotlin
- minSdk: 33 (Android 13)
- compileSdk / targetSdk: 35
- Java: 17
- VPN: Android VpnService + AndroidLibXrayLite (Xray-core, LGPL-3.0)
- Протоколы: VLESS, VMess, Trojan; Hysteria2 не поддерживается Xray-core.
- Нативный AAR собирается в GitHub Actions из зафиксированного исходного коммита, а не берётся из неизвестного бинарного источника.

Сборка выполняется из корня `VPN-Finder` командой `gradle assembleDebug` после создания `app/libs/libv2ray.aar` по workflow.
