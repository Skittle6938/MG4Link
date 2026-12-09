// Pico TTS: a standard Android speech engine built from the SVOX Pico sources (Apache 2.0).
// Built and distributed separately from MG4Link.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.mg4link.picotts"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.mg4link.picotts"
        minSdk = 28
        targetSdk = 36
        // Raise on every release of the standalone engine.
        versionCode = 1
        versionName = "1.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cFlags("-O2", "-Wno-everything")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
    }
}
