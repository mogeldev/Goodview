import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.cryptoapp"
    compileSdk { version = release(37) { minorApiLevel = 1 } } // libmpv needs 37, Compose 1.13 needs 37.1
    defaultConfig {
        applicationId = "app.cryptoapp"
        minSdk = 28 // ImageDecoder (images + animated GIF) needs API 28
        targetSdk = 36
        versionCode = 7
        versionName = "2.2.1"
        // libmpv bundles ~12 MB of native libs per ABI; `-Pemulator` adds x86_64 for the Android emulator
        ndk { abiFilters += listOf("arm64-v8a") + if (providers.gradleProperty("emulator").isPresent) listOf("x86_64") else emptyList() }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Release key and passwords never live in the repo: a properties file named by the Gradle property goodview.keystore
    // (e.g. in ~/.gradle/gradle.properties), else a git-ignored keystore.properties next to settings.gradle.kts.
    // Without either, release builds fail to sign; debug builds don't need it.
    signingConfigs {
        create("release") {
            val f = providers.gradleProperty("goodview.keystore").map { file(it) }.getOrElse(rootProject.file("keystore.properties"))
            if (f.exists()) {
                val p = Properties().apply { f.inputStream().use(::load) }
                storeFile = file(p.getProperty("storeFile"))
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
    }
    // release = not debuggable, so run-as and debuggers can't reach the app's files or an open vault's key
    buildTypes { release { signingConfig = signingConfigs.getByName("release") } }
    buildFeatures { compose = true }
    packaging { resources { excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST", "META-INF/{AL2.0,LGPL2.1}") } }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1") // auto-lock watches start/stop
    implementation("dev.jdtech.mpv:libmpv:1.1.0") // libmpv + FFmpeg: hw decode, software fallback, nearly all formats
    implementation("org.cryptomator:cryptolib:2.4.0") // official Cryptomator crypto library
    implementation("com.google.code.gson:gson:2.15.0") // used directly by Vault, not only via cryptolib
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    testImplementation("junit:junit:4.13.2")
}
