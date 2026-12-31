plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.local.tinyvt"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.local.tinyvt"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.2.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        // Keep the big model / engine files stored as-is inside the APK:
        // they are already compressed (.gz) or are loaded by the local server
        // with an exact Content-Length (AssetManager.openFd needs them uncompressed).
        noCompress += listOf("gz", "wasm")
    }
}

// No external library dependencies on purpose: the whole app is built on
// platform APIs only (android.app.Activity + android.webkit.WebView), so the
// GitHub Actions build has nothing else to download and cannot break on a
// dependency version.
