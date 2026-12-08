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
        versionCode = 3
        versionName = "1.2"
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
    lint {
        checkReleaseBuilds = false // faster builds; nothing here needs lint to block a release
        abortOnError = false
    }
}
