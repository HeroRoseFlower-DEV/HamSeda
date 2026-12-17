// Top-level build file — HamSeda
//
// Toolchain and stable dependency baseline (verified 2026-12-17):
//   Android Gradle Plugin 9.5.3; Gradle Wrapper 9.9.4.
//   Kotlin 2.5.0, including the matching Kotlin Compose compiler plugin.
//   JDK 17 (Eclipse Temurin), compileSdk 37.1, targetSdk 37, minSdk 26.
//   Compose BOM 2026.12.00; AndroidX Core 1.20.0; Lifecycle 2.11.1.
//   NDK 30.0.16248370 and CMake 3.31.6.
// Exact versions are maintained in gradle/libs.versions.toml and
// synchronized build metadata is recorded in docs/BUILD_METADATA.md.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}
