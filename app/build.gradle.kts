import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val gitCommitCount: Int = runCatching {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1).coerceAtLeast(1)

val gitShortHash: String = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "--short=12", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("").ifEmpty { "local" }

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun secret(name: String): String? = System.getenv(name) ?: localProperties.getProperty(name)

val androidNdkVersion = providers.gradleProperty("amrNdkVersion").getOrElse("30.0.15729638")

// The engine that enlarges artwork, with its models, is built from the tools repository:
// the submodule, or another checkout with -Pamr.tools=<folder>.
val toolsRoot: File = providers.gradleProperty("amr.tools").orNull?.let(::File) ?: rootProject.file("vendor/arknights-tools")
val engineSource: File = toolsRoot.resolve("native/upscale")
val hasEngine: Boolean = engineSource.resolve("CMakeLists.txt").isFile && toolsRoot.resolve("vendor/ncnn/CMakeLists.txt").isFile
val engineModels: List<File> = if (!hasEngine) emptyList()
    else engineSource.resolve("models").listFiles().orEmpty().filter { it.extension == "param" || it.extension == "bin" }.sortedBy { it.name }

/** Names the models in the app, so pages made with others are made again. */
val modelsHash: String = if (engineModels.isEmpty()) "" else MessageDigest.getInstance("SHA-256").let { md ->
    for (file in engineModels) {
        md.update(file.name.toByteArray())
        md.update(file.readBytes())
    }
    md.digest().take(6).joinToString("") { "%02x".format(it) }
}

val updatesDir = layout.buildDirectory.dir("generated/updates")
val stageUpdates = tasks.register<Sync>("stageUpdates") {
    from(rootProject.layout.projectDirectory.dir("docs/updates")) {
        include("*.md")
        into("docs/updates")
    }
    into(updatesDir)
}

@Suppress("UnstableApiUsage")
android {
    namespace = "org.qaqrevival.amr"
    sourceSets["main"].resources.srcDir(updatesDir.get().asFile)
    ndkVersion = androidNdkVersion
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/rustJni").get().asFile)
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/engineJni").get().asFile)
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/engineAssets").get().asFile)
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "org.qaqrevival.amr"
        minSdk = 31
        ndk { abiFilters += "arm64-v8a" }
        targetSdk = 37
        versionCode = gitCommitCount
        versionName = "1.2.4"
        buildConfigField("String", "SOURCE_COMMIT", "\"$gitShortHash\"")
        buildConfigField("String", "REPOSITORY", "\"Mira-Tools/AMR\"")
        buildConfigField("String", "HD_MODELS", "\"$modelsHash\"")
    }

    val keystore = secret("AMR_KEYSTORE_PATH")
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = secret("AMR_KEYSTORE_PASSWORD")
                keyAlias = secret("AMR_KEY_ALIAS")
                keyPassword = secret("AMR_KEY_PASSWORD")
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    androidResources {
        generateLocaleConfig = true
        // Keep only the languages the app is translated into, library strings included.
        localeFilters += listOf("en", "zh", "zh-rCN", "zh-rTW", "zh-rHK", "b+zh+Hant")
    }

    packaging {
        // Compress the DEX in the standalone APK. Keep native code directly mappable.
        dex.useLegacyPackaging = true
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/versions/**",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                // Commons Compress brings in Codec. R8 removes its phonetic
                // encoders, but their language tables are Java resources.
                "/org/apache/commons/codec/language/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
        // Exclude the unused libraries from Compose (path iteration before Android 14)
        // and DataStore (multi-process stores); the app uses neither and R8 drops their Java side.
        jniLibs {
            excludes += setOf("**/libandroidx.graphics.path.so", "**/libdatastore_shared_counter.so")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll(
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-Xannotation-default-target=param-property",
        )
    }
}

val rustTarget = "aarch64-linux-android"
val rustRoot = rootProject.layout.projectDirectory.dir("native")
val rustOutput = rootProject.layout.buildDirectory.dir("rust")
val rustLib = rustOutput.map { it.file("$rustTarget/release/libamr_native.so") }
val sdkRoot: String by lazy {
    localProperties.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: error("Missing Android SDK")
}
val onWindows = System.getProperty("os.name").startsWith("Windows")
val buildRust by tasks.registering(Exec::class) {
    val host = System.getProperty("os.name")
    val toolchain = if (onWindows) "windows-x86_64" else if (host.startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
    val tools = File(sdkRoot, "ndk/$androidNdkVersion/toolchains/llvm/prebuilt/$toolchain/bin")
    val exe = if (onWindows) ".exe" else ""
    val clang = File(tools, "clang$exe")
    inputs.files(rustRoot.file("Cargo.toml"), rustRoot.file("Cargo.lock"), rustRoot.file("build.rs"), rustRoot.dir("src"), rustRoot.dir("cpp"), rustRoot.dir("astcenc"))
    inputs.property("ndk", androidNdkVersion)
    outputs.file(rustLib)
    workingDir(rustRoot)
    environment("CARGO_TARGET_DIR", rustOutput.get().asFile.absolutePath)
    environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", clang.absolutePath)
    // The ASTC codec is C++.
    environment("CXX_aarch64_linux_android", File(tools, "clang++$exe").absolutePath)
    environment("AR_aarch64_linux_android", File(tools, "llvm-ar$exe").absolutePath)
    environment("CXXFLAGS_aarch64_linux_android", "--target=aarch64-linux-android31")
    environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS",
        "-Clink-arg=--target=aarch64-linux-android31 -Clink-arg=-Wl,-z,max-page-size=16384")
    commandLine("cargo", "build", "--release", "--target", rustTarget, "--locked")
    if (gradle.startParameter.isOffline) args("--offline")
}
val stageRust by tasks.registering(Sync::class) {
    dependsOn(buildRust)
    from(rustLib)
    into(layout.buildDirectory.dir("generated/rustJni/arm64-v8a"))
}

val engineOutput = rootProject.layout.buildDirectory.dir("upscale")
val engineLib = engineOutput.map { it.file("libArkUpscale.so") }
val engineSources = files(engineSource, toolsRoot.resolve("vendor/ncnn/src"), toolsRoot.resolve("vendor/ncnn/CMakeLists.txt"))
// The newest CMake of the SDK brings its own Ninja. Without one the tools on the path are used.
val cmakeFolder: File? by lazy {
    File(sdkRoot, "cmake").listFiles().orEmpty().filter { it.resolve("bin").isDirectory }
        .maxByOrNull { dir -> dir.name.split('.').joinToString("") { it.padStart(4, '0') } }?.resolve("bin")
}
fun tool(name: String): String = cmakeFolder?.resolve(if (onWindows) "$name.exe" else name)?.takeIf { it.isFile }?.absolutePath ?: name
val configureEngine by tasks.registering(Exec::class) {
    enabled = hasEngine
    inputs.file(engineSource.resolve("CMakeLists.txt")).optional()
    inputs.property("ndk", androidNdkVersion)
    outputs.file(engineOutput.map { it.file("build.ninja") })
    commandLine(tool("cmake"), "-S", engineSource.absolutePath, "-B", engineOutput.get().asFile.absolutePath, "-G", "Ninja",
        "-DCMAKE_MAKE_PROGRAM=${tool("ninja")}", "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_TOOLCHAIN_FILE=${File(sdkRoot, "ndk/$androidNdkVersion/build/cmake/android.toolchain.cmake").absolutePath}",
        "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-31", "-DANDROID_STL=c++_static",
        "-DNCNN_DIR=${toolsRoot.resolve("vendor/ncnn").absolutePath.replace('\\', '/')}")
}
val buildEngine by tasks.registering(Exec::class) {
    enabled = hasEngine
    dependsOn(configureEngine)
    inputs.files(engineSources).optional()
    outputs.file(engineLib)
    commandLine(tool("cmake"), "--build", engineOutput.get().asFile.absolutePath, "--target", "ArkUpscale")
}
val stageEngine by tasks.registering(Sync::class) {
    dependsOn(buildEngine)
    if (hasEngine) from(engineLib)
    into(layout.buildDirectory.dir("generated/engineJni/arm64-v8a"))
}
val stageModels by tasks.registering(Sync::class) {
    from(engineModels) { into("hd") }
    // The terms of everything that is compiled into the two libraries or stands beside them.
    from(rootProject.file("native/astcenc/LICENSE.txt")) { into("licenses"); rename { "astcenc.txt" } }
    if (hasEngine) {
        from(File(toolsRoot, "native/upscale/models")) { include("*-LICENSE.txt"); into("licenses") }
        from(File(toolsRoot, "vendor/ncnn/LICENSE.txt")) { into("licenses"); rename { "ncnn.txt" } }
        from(File(toolsRoot, "vendor/ncnn/glslang/LICENSE.txt")) { into("licenses"); rename { "glslang.txt" } }
    }
    into(layout.buildDirectory.dir("generated/engineAssets"))
}
tasks.named("preBuild") { dependsOn(stageRust, stageUpdates, stageEngine, stageModels) }

// Ship precisely these arm64 libraries in both build types. A debug build can do without the engine.
val expectedLibraries = listOfNotNull("lib/arm64-v8a/libArkUpscale.so".takeIf { hasEngine }, "lib/arm64-v8a/libamr_native.so")
val engineReady = hasEngine
tasks.matching { it.name == "packageRelease" || it.name == "packageDebug" }.configureEach {
    // Copies the task can keep, for the configuration cache.
    val expected = expectedLibraries.sorted()
    val complete = engineReady || name == "packageDebug"
    doLast {
        outputs.files.asFileTree.matching { include("**/*.apk") }.forEach { apk ->
            ZipFile(apk).use { zip ->
                check(complete) { "The engine is missing: check out vendor/arknights-tools with its submodule vendor/ncnn" }
                val native = zip.entries().asSequence().filter { it.name.startsWith("lib/") }.toList()
                check(native.map { it.name }.sorted() == expected) { "Unexpected native payload in ${apk.name}: ${native.map { it.name }}" }
                for (entry in native) {
                    // Mapped straight from the APK: stored, and with pages that fit a phone with 16 KB of them.
                    check(entry.method == ZipEntry.STORED) { "${entry.name} is compressed" }
                    val elf = ByteBuffer.wrap(zip.getInputStream(entry).use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)
                    val table = elf.getLong(32).toInt()
                    for (i in 0 until elf.getShort(56)) {
                        val at = table + i * elf.getShort(54)
                        if (elf.getInt(at) == 1) check(elf.getLong(at + 48) >= 16384) { "${entry.name} is not aligned to 16 KB pages" }
                    }
                }
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    // ./gradlew :app:testDebugUnitTest -Pamr.bundles=<folder with Arknights bundles>
    providers.gradleProperty("amr.bundles").orNull?.let { systemProperty("amr.bundles", it) }
    providers.gradleProperty("amr.android").orNull?.let { systemProperty("amr.android", it) }
    providers.gradleProperty("amr.cuts").orNull?.let { systemProperty("amr.cuts", it) }
    providers.gradleProperty("amr.large").orNull?.let { systemProperty("amr.large", it) }
    providers.gradleProperty("amr.originals").orNull?.let { systemProperty("amr.originals", it) }
    // The library for this computer, built by :unity:hostNative with -Pamr.native.
    if (providers.gradleProperty("amr.native").isPresent) {
        dependsOn(":unity:hostNative")
        val name = if (onWindows) "amr_native.dll" else if (System.getProperty("os.name").startsWith("Mac")) "libamr_native.dylib" else "libamr_native.so"
        systemProperty("amr.nativeTest", rootProject.layout.buildDirectory.file("rust/release/$name").get().asFile.absolutePath)
    }
    providers.gradleProperty("amr.samples").orNull?.let { systemProperty("amr.samples", it) }
    // Or one built by hand: -Pamr.nativeTest=<path of the library>.
    providers.gradleProperty("amr.nativeTest").orNull?.let { systemProperty("amr.nativeTest", it) }
    maxHeapSize = providers.gradleProperty("amr.heap").orNull ?: "2g"
}

dependencies {
    implementation(project(":unity"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.glass)
    implementation(libs.miuix.nav)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)

    implementation(libs.porter.sdk)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)

    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.junrar)

    testImplementation(libs.junit)
    testImplementation(libs.zip4j)
}
