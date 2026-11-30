plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.davidleemartins.crtprobe"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.davidleemartins.crtprobe"
        minSdk = 30
        targetSdk = 36
        versionCode = 12
        versionName = "0.10.0"
    }

    // A fixed, public debug key is committed to the repo so that builds made
    // on any machine (local or GitHub Actions) can be installed over each
    // other with `adb install -r`. It is NOT a secret and must never be used
    // to sign a store release.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
