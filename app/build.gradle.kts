import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mohamed.livetranslate"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mohamed.livetranslate"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        resourceConfigurations += listOf("ar", "en")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Self-signed certificate bundled for personal/direct APK installs so updates
    // always install cleanly over previous versions. Override with GitHub Secrets for Play Store.
    val defaultStorePassword = "LiveTranslate@2026"
    val keystoreDir = rootProject.layout.buildDirectory.dir("signing").get().asFile
    keystoreDir.mkdirs()
    val fallbackKeystore = File(keystoreDir, "release.jks")
    val b64FromEnv = System.getenv("SIGNING_KEYSTORE_BASE64")
    val b64FromFile = rootProject.file("keystore/release-keystore.jks.base64")
        .takeIf { it.exists() }?.readText()?.trim()
    val rawBase64 = b64FromEnv?.takeIf { it.isNotBlank() } ?: b64FromFile
    if (!rawBase64.isNullOrBlank()) {
        fallbackKeystore.writeBytes(Base64.getMimeDecoder().decode(rawBase64.filter { !it.isWhitespace() }))
    }

    signingConfigs {
        create("release") {
            if (fallbackKeystore.exists()) {
                storeFile = fallbackKeystore
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: defaultStorePassword
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "livetranslate"
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: defaultStorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (fallbackKeystore.exists()) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = false
    }

    packaging {
        resources {
            excludes += listOf("META-INF/DEPENDENCIES", "META-INF/AL2.0", "META-INF/LGPL2.1")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    // Google ML Kit On-Device Translation (no API key required)
    implementation("com.google.mlkit:translate:17.0.3")
}
