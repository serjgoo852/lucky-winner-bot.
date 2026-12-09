plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vpnfinder.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vpnfinder.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Existing WireGuard engine is retained until Xray is fully integrated and verified.
    implementation("com.wireguard.android:tunnel:1.0.20260102")

    // Parallel HTTP subscription loading and bounded concurrent TCP probes.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Xray AAR is intentionally not wired until a pinned, reproducible AAR build is in CI.
    // implementation(files("libs/libv2ray.aar"))

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
