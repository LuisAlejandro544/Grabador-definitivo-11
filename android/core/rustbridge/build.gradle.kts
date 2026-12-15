// Módulo :core:rustbridge — Compila automáticamente el núcleo Rust con `cargo-ndk`
// para las arquitecturas móviles ARM de 32 bits (armeabi-v7a) y 64 bits (arm64-v8a)
// e integra las librerías .so resultantes en el APK sin omitir ningún paso nativo.
plugins {
    alias(libs.plugins.android.library)
}

val rustProjectDir = file("${rootProject.projectDir}/../rust")
val jniLibsDir = file("${projectDir}/src/main/jniLibs")

android {
    namespace = "com.velocerec.core.rustbridge"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 28

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(jniLibsDir.absolutePath)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val cargoNdkBuild = tasks.register<Exec>("cargoNdkBuild") {
    group = "rust"
    description = "Compila velocerec_core en Rust para ARM 32 y 64 bits usando cargo-ndk"
    workingDir = rustProjectDir

    val isRelease = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
    val args = mutableListOf(
        "cargo", "ndk",
        "-t", "armeabi-v7a",
        "-t", "arm64-v8a",
        "--platform", "28",
        "-o", jniLibsDir.absolutePath,
        "build"
    )
    if (isRelease) {
        args.add("--release")
    }

    commandLine(args)

    inputs.dir(file("${rustProjectDir}/src"))
    inputs.file(file("${rustProjectDir}/Cargo.toml"))
    inputs.file(file("${rustProjectDir}/build.rs"))
    outputs.dir(jniLibsDir)
}

tasks.named("preBuild") {
    dependsOn(cargoNdkBuild)
}

dependencies {
    implementation(project(":core:model"))
    implementation(libs.kotlinx.coroutines.android)
}
