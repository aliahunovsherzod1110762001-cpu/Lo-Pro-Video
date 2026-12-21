import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.lopro.video"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.lopro.video"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "1.2"
        // Phones: 64- and 32-bit ARM. The PC emulator (x86_64) is added only with loPro.emulator=true
        // in gradle.properties, so the APK for people stays small.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            if (providers.gradleProperty("loPro.emulator").orNull == "true") abiFilters += "x86_64"
        }
    }

    // FFmpeg's libraries are big: keep them compressed inside the APK (about half the download size)
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // Release signing: put your upload key details in keystore.properties (next to settings.gradle.kts).
    // That file and the key itself must never be uploaded to GitHub. Without it, release builds
    // are signed with the debug key (fine for testing, NOT accepted by Google Play).
    val keystoreFile = rootProject.file("keystore.properties")
    val keystore = Properties().apply { if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) } }
    signingConfigs {
        if (keystoreFile.exists()) {
            create("upload") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystoreFile.exists()) signingConfigs.getByName("upload") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // Jetpack Media3: editing engine (Transformer), effects, real-time preview (CompositionPlayer)
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.common)
    implementation(libs.media3.ui.compose)
    // FFmpeg: the converter's engine for formats Android can't make itself (MP3, AVI, MKV, WMV, FLAC, OGG, GIF...)
    implementation(libs.ffmpeg.kit)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
