plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.smuk.smuknet"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smuk.smuknet"
        minSdk = 29
        targetSdk = 35
        versionCode = 14
        versionName = "2.6.1"
    }

    // Same key for local builds and GitHub builds, so updates install over each other.
    signingConfigs {
        create("smuk") {
            storeFile = file("smuknet.keystore")
            storePassword = "smuknet"
            keyAlias = "smuknet"
            keyPassword = "smuknet"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("smuk")
        }
        debug {
            signingConfig = signingConfigs.getByName("smuk")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        jniLibs.useLegacyPackaging = false
    }
    lint {
        checkReleaseBuilds = false // faster builds; nothing here needs lint to block a release
        abortOnError = false
    }
}

dependencies {
    // hev-socks5-tunnel (MIT): the tunnel engine for "Get internet from another phone"
    implementation(files("libs/hev-socks5-tunnel.aar"))
    // QR pairing: make the code (ZXing) and scan it (Google's scanner, no camera permission needed)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
