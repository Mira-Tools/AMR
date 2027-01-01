import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(libs.xz)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

// The native library for this computer, for tests of everything the phone does in it:
// ./gradlew :unity:test -Pamr.native
val hostNative by tasks.registering(Exec::class) {
    val root = rootProject.layout.projectDirectory.dir("native")
    val target = rootProject.layout.buildDirectory.dir("rust")
    val name = System.getProperty("os.name").let { if (it.startsWith("Windows")) "amr_native.dll" else if (it.startsWith("Mac")) "libamr_native.dylib" else "libamr_native.so" }
    inputs.files(root.file("Cargo.toml"), root.file("Cargo.lock"), root.file("build.rs"), root.dir("src"), root.dir("cpp"), root.dir("astcenc"))
    outputs.file(target.map { it.file("release/$name") })
    workingDir(root)
    environment("CARGO_TARGET_DIR", target.get().asFile.absolutePath)
    commandLine("cargo", "build", "--release", "--locked")
    if (gradle.startParameter.isOffline) args("--offline")
}

tasks.test {
    if (providers.gradleProperty("amr.native").isPresent) {
        dependsOn(hostNative)
        systemProperty("amr.nativeTest", hostNative.get().outputs.files.singleFile.absolutePath)
    }
    providers.gradleProperty("amr.nativeTest").orNull?.let { systemProperty("amr.nativeTest", it) }
    providers.gradleProperty("amr.android").orNull?.let { systemProperty("amr.android", it) }
    providers.gradleProperty("amr.engine").orNull?.let { systemProperty("amr.engine", it) }
    providers.gradleProperty("amr.models").orNull?.let { systemProperty("amr.models", it) }
    providers.gradleProperty("amr.originals").orNull?.let { systemProperty("amr.originals", it) }
    providers.gradleProperty("amr.chararts").orNull?.let { systemProperty("amr.chararts", it) }
    // Point at an Arknights bundle directory to run the real-data checks, e.g.
    // ./gradlew :unity:test -Pamr.bundles="D:/Games/Arknights/Arknights_Data/StreamingAssets/AB/Windows"
    providers.gradleProperty("amr.bundles").orNull?.let { systemProperty("amr.bundles", it) }
    providers.gradleProperty("amr.dump").orNull?.let { systemProperty("amr.dump", it) }
    providers.gradleProperty("amr.samples").orNull?.let { systemProperty("amr.samples", it) }
    // A folder with `<name>.ab`, `<name>.original.ab` and its record `<name>.json` for each mod to cut into parts:
    // ./gradlew :unity:test --tests "*BundleCutTest" -Pamr.cuts="D:/tmp/cuts"
    providers.gradleProperty("amr.cuts").orNull?.let { systemProperty("amr.cuts", it) }
    // A folder with `original.ab` and `mod.ab` of one large bundle, to merge under a phone-sized heap:
    // ./gradlew :unity:test --tests "*LargeMergeTest" -Pamr.large="D:/tmp/big" -Pamr.heap=512m
    providers.gradleProperty("amr.large").orNull?.let { systemProperty("amr.large", it) }
    maxHeapSize = providers.gradleProperty("amr.heap").orNull ?: "2g"
}

tasks.register<JavaExec>("stockIndex") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("org.qaqrevival.amr.unity.StockIndex")
    args(providers.gradleProperty("amr.pc").get(), rootProject.file("app/src/main/assets/stock_pc.bin"))
    maxHeapSize = "1g"
}
