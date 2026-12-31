import com.sun.management.OperatingSystemMXBean
import java.io.FileInputStream
import java.lang.management.ManagementFactory
import java.util.Properties

plugins {
    id("com.android.application")
}

val strictLint = providers.gradleProperty("mg4link.strictLint").orNull == "true"

// Parallelise unit-test JVM forks locally (up to 3 on 16 GiB / 4 on >=24 GiB hosts), stay at
// 1 fork on 7 GiB GitHub CI runners to avoid OOM, and allow overriding via -PtestForks=N.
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

// Robolectric downloads Android framework images outside Gradle's dependency resolver.
// Its default Maven Central endpoint has returned HTTP 429 on GitHub-hosted runners.
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    maxParallelForks = unitTestForks
    maxHeapSize = "1g"
}

android {
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    namespace = "com.andrerinas.openheadunit"

    buildFeatures {
        buildConfig = true
        aidl = true // needed for shizuku
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    val copyRootAssets = tasks.register<Copy>("copyRootAssets") {
        from("${project.rootDir}/CHANGELOG.md", "${project.rootDir}/LICENSE")
        into("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
    }

    // Scan available locales at configuration time and store as BuildConfig field
    val resDir = file("src/main/res")
    val availableLocales = resDir.listFiles { file ->
        file.isDirectory && file.name.startsWith("values-") &&
        // Filter out non-language qualifiers (night mode, screen size, etc.)
        !file.name.contains("night") &&
        !file.name.contains("land") &&
        !file.name.contains("port") &&
        !file.name.matches(Regex("values-[whsml]\\d+.*")) &&
        !file.name.matches(Regex("values-v\\d+")) &&
        // Check that it contains strings.xml (actual translation)
        file.resolve("strings.xml").exists()
    }?.map { dir ->
        // Extract locale code from directory name (e.g., "values-es" -> "es", "values-pt-rBR" -> "pt-rBR")
        dir.name.removePrefix("values-")
    }?.sorted() ?: emptyList()

    println("Detected available locales: $availableLocales")

    sourceSets {
        getByName("main") {
            assets.directories.add("${project.layout.buildDirectory.get().asFile}/generated/assets/root")
        }
    }

    tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
        dependsOn(copyRootAssets)
    }

    tasks.configureEach {
        if (name.contains("lint", ignoreCase = true)) {
            dependsOn(copyRootAssets)
        }
    }

    defaultConfig {
        // Installed as an update of the car's AllGo Android Auto so the stock launcher, rui and
        // MG4 Dash see DiAuto as the car's Android Auto (was com.drivehub.diauto.mg4 up to 2.0.0-beta24).
        // versionCode stays above AllGo's (1) and the former relay (1008).
        applicationId = "com.allgo.app.androidauto"
        minSdk = 28
        targetSdk = 36
        versionCode = 2285
        versionName = "2.3.3-beta4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        // Store available locales in BuildConfig for runtime access
        // This is scanned at build time from values-XX directories
        buildConfigField("String", "AVAILABLE_LOCALES", "\"${availableLocales.joinToString(",")}\"")

        // Official releases (published, no "-betaN") start with logs off; betas and local builds
        // keep them on, so testers' reports come with logs. A driver's own choice is kept either way.
        val officialRelease = System.getenv("MG4LINK_RELEASE") == "1" && versionName?.contains('-') == false
        buildConfigField("boolean", "LOGS_ON_BY_DEFAULT", (!officialRelease).toString())

        // MG4 HU uses 64-bit userspace on this unit; ship arm64 only.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags("")
            }
        }
    }

    // Only device flavors — names stay short: carDebug / phoneDebug.
    flavorDimensions += "device"
    productFlavors {
        // Platform-signed MG4 head unit (sharedUserId via src/car/AndroidManifest.xml).
        create("car") {
            dimension = "device"
        }
        // Normal phone / tablet desk testing — no system sharedUserId; use Demo battery.
        create("phone") {
            dimension = "device"
            applicationIdSuffix = ".phone"
            versionNameSuffix = "-phone"
        }
    }

    androidComponents {
        beforeVariants { variantBuilder ->
            // carRelease is the published car build: not debuggable (a debuggable system-UID app
            // lets anyone with ADB run code as the system user), built by .github/workflows/release.yml.
            val keep = variantBuilder.name == "carDebug" ||
                variantBuilder.name == "carRelease" ||
                variantBuilder.name == "phoneDebug"
            variantBuilder.enable = keep
        }
    }

    signingConfigs {
        getByName("debug") {
            // storeFile = file("../keystore.jkc")
            // storePassword = property("HEADUNIT_KEYSTORE_PASSWORD") as String
            // keyAlias = property("HEADUNIT_KEYSTORE_ALIAS") as String
            // keyPassword = property("HEADUNIT_KEYSTORE_PASSWORD") as String
        }
        create("release") {
            val defaultStoreFile = when {
                rootProject.file("headunit-release-key.jks").exists() -> rootProject.file("headunit-release-key.jks")
                file("../headunit-release-key.jks").exists() -> file("../headunit-release-key.jks")
                else -> null
            }
            if (defaultStoreFile != null) {
                storeFile = defaultStoreFile
            }
            keyAlias = "headunit-revived"

            val keyfile = rootProject.file("key.properties")
            val signingPropsFile = rootProject.file("secrets.properties")

            if (keyfile.exists()) {
                val keyprops = Properties()
                keyprops.load(FileInputStream(keyfile))

                if (keyprops.containsKey("storeFile")) storeFile = file(keyprops.getProperty("storeFile"))
                if (keyprops.containsKey("storePassword")) storePassword = keyprops.getProperty("storePassword")
                if (keyprops.containsKey("keyAlias")) keyAlias = keyprops.getProperty("keyAlias")
                if (keyprops.containsKey("keyPassword")) keyPassword = keyprops.getProperty("keyPassword")
            } else if (signingPropsFile.exists()) {
                val props = Properties()
                props.load(FileInputStream(signingPropsFile))

                storePassword = props.getProperty("HEADUNIT_KEYSTORE_PASSWORD")
                keyPassword = props.getProperty("HEADUNIT_KEY_PASSWORD")
            } else {
                val envStorePass = System.getenv("HEADUNIT_KEYSTORE_PASSWORD") ?: (project.findProperty("HEADUNIT_KEYSTORE_PASSWORD") as? String)
                val envKeyPass = System.getenv("HEADUNIT_KEY_PASSWORD") ?: (project.findProperty("HEADUNIT_KEY_PASSWORD") as? String)
                if (envStorePass != null) storePassword = envStorePass
                if (envKeyPass != null) keyPassword = envKeyPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            // A release built on this computer says so ("2.3.0-dev"): only the publishing
            // workflows (MG4LINK_RELEASE=1) build the bare version that goes to the cars.
            if (System.getenv("MG4LINK_RELEASE") != "1") versionNameSuffix = "-dev"
            // R8 shrinks and optimises the published build but keeps every name (see
            // proguard-project.txt): hidden APIs, the car's framework and DexMaker are reached by name.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-project.txt"
            )

            val relConfig = signingConfigs.getByName("release")
            if (relConfig.storeFile != null && relConfig.storeFile!!.exists()) {
                signingConfig = relConfig
            }
        }

        getByName("debug") {
            versionNameSuffix = "-debug"
        }
    }

    // Keep only MG4Dash's supported languages (plus Polish) from AndroidX/Material library resources too.
    androidResources {
        localeFilters += listOf("en", "cs", "de", "es", "fr", "it", "nl", "tr", "el", "pl")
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
        disable += "PackagedPrivateKey"
        // Regional locale packs intentionally fall back to English. The locale check
        // enforces full coverage for the core packs and validates every supplied format.
        warning += "MissingTranslation"
        if (strictLint) {
            val blockingChecks = setOf("NewApi", "WrongThread", "ResourceType", "DuplicateIds")
            checkOnly += blockingChecks
            error += blockingChecks
        }
    }

    testOptions {
        // ScreenshotTest renders the app's layouts.
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {

    implementation("com.google.protobuf:protobuf-javalite:3.25.9")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.media:media:1.6.0")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    // ViewModel and LiveData
    // lifecycle-extensions is deprecated; only LiveData and the runtime scopes are used.
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")

    // KTX
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")

    implementation(project(":contract"))
    implementation(project(":evhardware"))

    // Navigation Component
    implementation("androidx.navigation:navigation-fragment-ktx:2.3.5")
    implementation("androidx.navigation:navigation-ui-ktx:2.3.5")

    // DexMaker for runtime subclassing (Hotspot Fix)
    implementation("com.linkedin.dexmaker:dexmaker:2.28.3")

    // ZXing for QR Code generation
    implementation("com.google.zxing:core:3.5.3")

    // Installs the baseline profile (src/main/baseline-prof.txt) so the connection and video
    // paths are compiled ahead of time from the first start.
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The Android Auto protocol classes are generated from src/main/proto at each build, by the same
// protoc version that wrote the classes once kept in the repository (3.25, as the runtime above).
val protocTool: Configuration by configurations.creating { isTransitive = false }

dependencies {
    protocTool("com.google.protobuf:protoc:3.25.1:${protocClassifier()}@exe")
}

fun protocClassifier(): String {
    val os = System.getProperty("os.name").lowercase()
    val system = when {
        os.contains("win") -> "windows"
        os.contains("mac") -> "osx"
        else -> "linux"
    }
    val arm = System.getProperty("os.arch").lowercase().let { it == "aarch64" || it == "arm64" }
    return system + if (arm) "-aarch_64" else "-x86_64"
}

abstract class GenerateProtoJava : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val protoDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val protoc: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:javax.inject.Inject
    abstract val exec: org.gradle.process.ExecOperations

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        // Maven's protoc is not executable once downloaded on Linux and macOS: run a copy that is.
        val exe = File(temporaryDir, "protoc.exe").apply {
            protoc.singleFile.copyTo(this, overwrite = true)
            setExecutable(true)
        }
        val dir = protoDir.get().asFile
        val files = dir.listFiles { f -> f.extension == "proto" }.orEmpty().map { it.name }.sorted()
        // One file at a time: input.proto and media.proto both declare MsgType in the same package.
        files.forEach { file ->
            exec.exec {
                workingDir = dir
                commandLine(exe.absolutePath, "--java_out=lite:${out.absolutePath}", file)
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        val generate = tasks.register<GenerateProtoJava>(
            "generate${variant.name.replaceFirstChar { it.uppercase() }}ProtoJava") {
            protoDir.set(layout.projectDirectory.dir("src/main/proto"))
            protoc.from(protocTool)
        }
        variant.sources.java?.addGeneratedSourceDirectory(generate, GenerateProtoJava::outputDir)
    }
}
