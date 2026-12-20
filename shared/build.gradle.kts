import java.util.Properties

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    kotlin("plugin.compose")
    id("com.android.kotlin.multiplatform.library")
    id("app.cash.sqldelight")
    id("org.jetbrains.compose")
}

kotlin {
    applyDefaultHierarchyTemplate()

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.bloom.shared"
        compileSdk = 36
        minSdk = 24
        
        withHostTest {
            isReturnDefaultValues = true
        }
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
        packaging {
            jniLibs {
                useLegacyPackaging = false
            }
        }
    }
    
    

    sourceSets {
        commonMain.dependencies {
            implementation("app.cash.sqldelight:runtime:2.4.1")
            implementation("app.cash.sqldelight:coroutines-extensions:2.4.1")
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
            implementation(compose.components.resources)
            
            // Lifecycle
            implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
            
            // Serialization & Coroutines
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
            
            // QR Code Generation
            // implementation("io.github.g0dkar:qrcode-kotlin:4.5.0")
        }
        androidMain.dependencies {
            implementation("app.cash.sqldelight:android-driver:2.4.1")
            api("app.cash.sqldelight:sqlite-driver:2.4.1")
            api("net.zetetic:sqlcipher-android:4.22.0")
            implementation("androidx.sqlite:sqlite-framework:2.4.0")
            api("androidx.activity:activity-compose:1.8.1")
            api("androidx.appcompat:appcompat:1.8.0")
            api("androidx.core:core-ktx:1.20.0")
            api("androidx.graphics:graphics-path:1.1.0")
            api("androidx.biometric:biometric:1.4.0")
            
            implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

            // WorkManager for reliable background sync uploads
            implementation("androidx.work:work-runtime-ktx:2.12.0")
        }
        
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

sqldelight {
    databases.register("BloomDatabase") {
        packageName.set("com.bloom.db")
    }
}

// Rust Integration Tasks
val rustProjectDir = layout.projectDirectory.dir("../rust_core")
val jniLibsDir = layout.projectDirectory.dir("src/androidMain/jniLibs")

val localPropertiesFile = rootProject.file("local.properties")
val localPropertiesNdkDir = if (localPropertiesFile.exists()) {
    val properties = Properties()
    localPropertiesFile.inputStream().use { properties.load(it) }
    properties.getProperty("ndk.dir")
} else null

val defaultNdkDir = File(System.getProperty("user.home"), "Android/Sdk/ndk").let { ndkDir ->
    if (ndkDir.exists()) {
        ndkDir.listFiles()?.filter { it.isDirectory && (it.list()?.isNotEmpty() ?: false) }
            ?.sortedByDescending { it.name }?.firstOrNull()?.absolutePath
    } else null
} ?: File(System.getProperty("user.home"), "Android/Sdk/ndk-bundle").absolutePath

val resolvedNdkHome = System.getenv("ANDROID_NDK_HOME")
    ?: System.getenv("ANDROID_NDK_LATEST_HOME")
    ?: project.findProperty("ndk.dir") as? String
    ?: localPropertiesNdkDir
    ?: (System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT"))
        ?.let { File(it, "ndk") }
        ?.takeIf { it.exists() }
        ?.listFiles()
        ?.filter { it.isDirectory }
        ?.sortedByDescending { it.name }
        ?.firstOrNull()
        ?.absolutePath
    ?: defaultNdkDir

val cargoBinDir = File(System.getProperty("user.home"), ".cargo/bin").absolutePath
val rustExecPath = listOf(cargoBinDir, "/usr/bin", System.getenv("PATH") ?: "")
    .filter { it.isNotBlank() }
    .joinToString(File.pathSeparator)

tasks.register<Exec>("buildRustHost") {
    group = "build"
    description = "Builds Rust core library for host JVM tests"

    inputs.dir(rustProjectDir.dir("src")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rustProjectDir.file("Cargo.toml")).withPathSensitivity(PathSensitivity.RELATIVE)
    if (rustProjectDir.file("Cargo.lock").asFile.exists()) {
        inputs.file(rustProjectDir.file("Cargo.lock")).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    outputs.file(rootProject.file("rust_core/target/debug/${System.mapLibraryName("rust_core")}"))

    environment("PATH", rustExecPath)
    workingDir(rootProject.file("rust_core"))
    commandLine("cargo", "build", "--quiet", "--locked")
}

tasks.withType<Test>().configureEach {
    dependsOn("buildRustHost")
    systemProperty("java.library.path", rootProject.file("rust_core/target/debug").absolutePath)
}

tasks.register<Exec>("buildRustAndroid") {
    group = "build"
    description = "Builds Rust core library for Android targets using cargo-ndk"

    inputs.dir(rustProjectDir.dir("src")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rustProjectDir.file("Cargo.toml")).withPathSensitivity(PathSensitivity.RELATIVE)
    if (rustProjectDir.file("Cargo.lock").asFile.exists()) {
        inputs.file(rustProjectDir.file("Cargo.lock")).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    outputs.dir(jniLibsDir)

    environment("PATH", rustExecPath)
    environment("ANDROID_NDK_HOME", resolvedNdkHome)
    environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
    workingDir(rustProjectDir)
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "-t", "armeabi-v7a", "-t", "x86_64", "-t", "x86", "-o", jniLibsDir.asFile.absolutePath, "build", "--release", "--locked")
}

tasks.matching { it.name.startsWith("compile") && it.name.contains("Android") }.configureEach {
    dependsOn("buildRustAndroid")
}

tasks.matching { it.name.contains("JniLibFolders") }.configureEach {
    dependsOn("buildRustAndroid")
}

tasks.matching {
    it.name.contains("Lint", ignoreCase = true) && !it.name.contains("LintJar", ignoreCase = true)
}.configureEach {
    dependsOn(
        tasks.matching { t ->
            t.name.startsWith("generateResourceAccessors") ||
                t.name.startsWith("generateExpectResourceCollectors") ||
                t.name.startsWith("generateActualResourceCollectors") ||
                t.name == "generateComposeResClass"
        }
    )
}
