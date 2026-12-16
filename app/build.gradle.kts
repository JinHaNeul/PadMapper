plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.padmapper"
    // Highest stable platform the toolchain ships: Android 17 (API 37), minor release 2.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "dev.padmapper"
        minSdk = 31          // InputDevice.getSensorManager() needs API 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    // Optional stable debug signing for CI, so a newer APK installs over an older one.
    // Set PADMAPPER_DEBUG_KEYSTORE (path) + PADMAPPER_DEBUG_KEYSTORE_PASSWORD in CI; otherwise the
    // default per-machine debug key is used.
    val ciKeystore = System.getenv("PADMAPPER_DEBUG_KEYSTORE")
    if (!ciKeystore.isNullOrBlank() && file(ciKeystore).exists()) {
        signingConfigs {
            create("ciDebug") {
                storeFile = file(ciKeystore)
                storePassword = System.getenv("PADMAPPER_DEBUG_KEYSTORE_PASSWORD")?.ifBlank { null } ?: "android"
                keyAlias = System.getenv("PADMAPPER_DEBUG_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("PADMAPPER_DEBUG_KEY_PASSWORD") ?: storePassword
            }
        }
        buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("ciDebug")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**")
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.hiddenapibypass)
    testImplementation(libs.junit)
}
