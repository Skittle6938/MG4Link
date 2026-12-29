// Vendored MG4 EVHardware (from fatihdonmezdev/MG4ABRP EVHardware/lib).
// Embedded in DiAuto-MG4 so the full MG4ABRP tree is not required as a submodule.
import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory

plugins {
    id("com.android.library")
}

android {
    namespace = "com.evsuite.hardware"
    compileSdk = 36

    defaultConfig {
        minSdk = 27
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

// Parallelise unit-test JVM forks locally (capped at 2 here so :evhardware does not compete
// for workers while :app runs in parallel), stay at 1 fork on 7 GiB CI runners, -PtestForks=N overrides.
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
        totalRamGiB >= 7L || totalRamGiB == 0L -> 2
        else -> 1
    }
    (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, ramCap)
}

// As in :app: Robolectric's default endpoint has returned HTTP 429 on GitHub-hosted runners.
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    maxParallelForks = unitTestForks
    maxHeapSize = "1g"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.annotation:annotation:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    // The same Robolectric as :app, so CI keeps one set of Android images for both.
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.6.1")
}
