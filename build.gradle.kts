// Top-level build file — HamSeda
//
// Toolchain and stable dependency baseline (verified 2026-12-17):
//   Android Gradle Plugin 9.5.3; Gradle Wrapper 9.9.4.
//   Kotlin 2.5.0, including the matching Kotlin Compose compiler plugin.
//   JDK 17 (Eclipse Temurin), compileSdk 37.1, targetSdk 37, minSdk 26.
//   Compose BOM 2026.12.00; AndroidX Core 1.20.0; Lifecycle 2.11.1.
//   NDK 30.0.16248370 and CMake 4.5.1.
// Exact plugin/library versions are maintained in gradle/libs.versions.toml.
// Resolved project dependencies are recorded in committed Gradle lockfiles;
// downloaded artifacts and plugin artifacts are checked by verification-metadata.xml.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}

// Lock every resolvable configuration in the root project and all subprojects.
// Dependency versions (including transitives) cannot drift between builds.
allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}

// Resolve every resolvable configuration so a single command can validate or
// regenerate all project lock states and bootstrap dependency verification.
// This is intentionally not configuration-cache compatible: it inspects all
// projects' configurations during task execution.
tasks.register("resolveAndLockAll") {
    group = "verification"
    description = "Resolve every project configuration to verify or write dependency locks."
    notCompatibleWithConfigurationCache(
        "The task enumerates all project configurations during execution."
    )
    doLast {
        allprojects
            .sortedBy { it.path }
            .forEach { targetProject ->
                targetProject.configurations
                    .filter { it.isCanBeResolved }
                    .sortedBy { it.name }
                    .forEach { configuration ->
                        targetProject.logger.lifecycle(
                            "Resolving ${targetProject.path}:${configuration.name}"
                        )
                        configuration.resolve()
                    }
            }
    }
}
