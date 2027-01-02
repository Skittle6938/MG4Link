import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory

// MG4Play: Apple CarPlay head-unit replacement for MG4 (`com.allgo.carplay.service`).
// Built and distributed as a separate APK from MG4Link (`:app`) inside the same repository.
plugins {
    id("com.android.application")
}

val strictLint = providers.gradleProperty("mg4link.strictLint").orNull == "true"

val unitTestForks: Int = run {
    val override = providers.gradleProperty("testForks").orNull?.toIntOrNull()?.coerceAtLeast(1)
    if (override != null) return@run override
    val isCi = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true) ||
        providers.environmentVariable("GITHUB_ACTIONS").orNull.equals("true", ignoreCase = true)
    if (isCi) return@run 1
    val totalRamGiB = runCatching {
        val os = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
        (os?.totalMemorySize ?: 0L) / (1024L * 1024L * 1024L)
    }.getOrDefault(0L)
    val ramCap = when {
        totalRamGiB >= 24L -> 4
        totalRamGiB >= 12L -> 3
        totalRamGiB >= 7L || totalRamGiB == 0L -> 2
        else -> 1
    }
    (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, ramCap)
}

tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    maxParallelForks = unitTestForks
    maxHeapSize = "1g"
}

android {
    compileSdk = 36
    namespace = "com.mg4play.carplay"

    buildFeatures {
        buildConfig = true
    }

    val copyCarplayAssets = tasks.register<Copy>("copyCarplayAssets") {
        from(file("CHANGELOG.md"), file("THIRD_PARTY_NOTICES.md"), rootProject.file("LICENSE"))
        into("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
    }

    sourceSets {
        getByName("main") {
            assets.directories.add("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
        }
    }

    tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
        dependsOn(copyCarplayAssets)
    }

    tasks.configureEach {
        if (name.contains("lint", ignoreCase = true)) {
            dependsOn(copyCarplayAssets)
        }
    }

    defaultConfig {
        // Installed as an update over the MG4's stock AllGo CarPlay (`versionCode = 104`) so the
        // stock launcher, `com.allgo.rui`, steering-wheel buttons, and MG4Dash see MG4Play natively.
        applicationId = "com.allgo.carplay.service"
        minSdk = 28
        targetSdk = 36
        versionCode = 2004
        versionName = "0.1.0-beta5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        val officialRelease = System.getenv("MG4PLAY_RELEASE") == "1" && versionName?.contains('-') == false
        buildConfigField("boolean", "LOGS_ON_BY_DEFAULT", (!officialRelease).toString())

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    flavorDimensions += "device"
    productFlavors {
        // Platform-signed MG4 head unit (`sharedUserId="android.uid.system"` via src/car/AndroidManifest.xml).
        create("car") {
            dimension = "device"
        }
        // Desk testing build without system sharedUserId.
        create("phone") {
            dimension = "device"
            applicationIdSuffix = ".phone"
            versionNameSuffix = "-phone"
        }
    }

    androidComponents {
        beforeVariants { variantBuilder ->
            val keep = variantBuilder.name == "carDebug" ||
                variantBuilder.name == "carRelease" ||
                variantBuilder.name == "phoneDebug"
            variantBuilder.enable = keep
        }
    }

    buildTypes {
        getByName("release") {
            if (System.getenv("MG4PLAY_RELEASE") != "1") versionNameSuffix = "-dev"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }

        getByName("debug") {
            versionNameSuffix = "-debug"
        }
    }

    androidResources {
        localeFilters += listOf("en", "fr")
    }

    packaging {
        resources {
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/license.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/notice.txt"
            excludes += "META-INF/ASL2.0"
            excludes += "META-INF/*.kotlin_module"
        }
    }

    lint {
        abortOnError = strictLint
        warning += "MissingTranslation"
        if (strictLint) {
            val blockingChecks = setOf("NewApi", "WrongThread", "ResourceType", "DuplicateIds")
            checkOnly += blockingChecks
            error += blockingChecks
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":contract"))
    implementation(project(":evhardware"))

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("com.google.android.material:material:1.10.0")

    // Pure-JVM CarPlay protocol stack (AirPlay crypto, mDNS/Bonjour, Opus mic uplink).
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("org.jmdns:jmdns:3.6.3")
    implementation("io.github.jaredmdobson:concentus:1.0.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
