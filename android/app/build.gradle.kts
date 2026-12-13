import org.gradle.api.tasks.Exec
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val repositoryRoot = rootProject.projectDir.parentFile
val rustJniLibs = layout.buildDirectory.dir("generated/rust-jni-libs")

val buildRustCore = tasks.register<Exec>("buildRustCore") {
    group = "build"
    description = "Builds the Kitcord Rust JNI core for Android arm64-v8a."

    workingDir = repositoryRoot
    val ndkHome = System.getenv("ANDROID_NDK_HOME")
    if (!ndkHome.isNullOrBlank()) {
        val ndkBin = file("$ndkHome/toolchains/llvm/prebuilt/linux-x86_64/bin")
        environment("CC_aarch64_linux_android", ndkBin.resolve("aarch64-linux-android26-clang").absolutePath)
        environment("AR_aarch64_linux_android", ndkBin.resolve("llvm-ar").absolutePath)
        environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", ndkBin.resolve("aarch64-linux-android26-clang").absolutePath)
        val bindgenArgs = "--target=aarch64-linux-android26 --sysroot=$ndkHome/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
        environment("API_LEVEL", "26")
        environment("BINDGEN_EXTRA_CLANG_ARGS", bindgenArgs)
        environment("BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android", bindgenArgs)
        environment("BINDGEN_EXTRA_CLANG_ARGS_aarch64-linux-android", bindgenArgs)
    }
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-o", rustJniLibs.get().asFile.absolutePath,
        "build", "--release",
        "-p", "kitcord-android-core",
    )

    inputs.dir(repositoryRoot.resolve("crates/kitcord-android-core"))
    inputs.dir(repositoryRoot.resolve("crates/model"))
    inputs.dir(repositoryRoot.resolve("crates/discord-protocol"))
    inputs.file(repositoryRoot.resolve("Cargo.toml"))
    inputs.file(repositoryRoot.resolve("Cargo.lock"))
    outputs.file(
        layout.buildDirectory.file(
            "generated/rust-jni-libs/arm64-v8a/libkitcord_android_core.so"
        )
    )
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

android {
    namespace = "dev.kitcord.app"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "dev.kitcord.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    buildFeatures {
        compose = true
    }

    sourceSets.named("main") {
        jniLibs.directories.add(rustJniLibs.get().asFile.absolutePath)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.named("preBuild").configure {
    dependsOn(buildRustCore)
}
