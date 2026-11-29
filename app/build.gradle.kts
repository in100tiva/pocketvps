plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.pocketvps"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.pocketvps"
        minSdk = 26
        // targetSdk 28 on purpose: from 29 on, Android forbids exec/mmap-exec of files in the app's data dir (W^X),
        // which is exactly how proot runs the container's binaries. Same choice as the Termux APK on F-Droid/GitHub.
        // Consequence: sideload only (Play Store requires a recent targetSdk).
        targetSdk = 28
        versionCode = 6
        versionName = "0.6.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    // Release signing comes from the environment (the release workflow sets it from GitHub Secrets).
    // Without it, local release builds fall back to the debug key so they still install.
    val keystore = System.getenv("PV_KEYSTORE")?.takeIf { it.isNotBlank() && file(it).exists() }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("PV_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("PV_KEY_ALIAS")
            keyPassword = System.getenv("PV_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        disable += listOf("ExpiredTargetSdkVersion", "OldTargetApi")
        abortOnError = false
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
