// Módulo :core:rustbridge — Compila automáticamente el núcleo Rust con `cargo-ndk`
// para las arquitecturas de 32 bits (armeabi-v7a, x86) y 64 bits (arm64-v8a, x86_64)
// e integra las librerías .so resultantes en el APK sin omitir ningún paso nativo.
plugins {
    alias(libs.plugins.android.library)
}

val rustProjectDir = file("${rootProject.projectDir}/../rust")
val jniLibsDir = file("${projectDir}/src/main/jniLibs")

android {
    namespace = "com.velocerec.core.rustbridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 28

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs(jniLibsDir)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val cargoNdkBuild by tasks.registering(Exec::class) {
    group = "rust"
    description = "Compila velocerec_core en Rust para 32 y 64 bits usando cargo-ndk"
    workingDir = rustProjectDir

    val isRelease = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
    val args = mutableListOf(
        "cargo", "ndk",
        "-t", "armeabi-v7a",
        "-t", "arm64-v8a",
        "-t", "x86",
        "-t", "x86_64",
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
