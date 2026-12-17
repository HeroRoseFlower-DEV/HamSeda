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
allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }

    // Each project resolves its own configurations in its own task context.
    // Gradle 9 rejects resolving another project's configuration from a
    // root-project task because that bypasses the target project's exclusive lock.
    tasks.register("resolveAndLockProjectDependencies") {
        group = "verification"
        description = "Resolve all resolvable dependency configurations for this project."
        notCompatibleWithConfigurationCache(
            "The task enumerates this project's configurations during execution."
        )
        doLast {
            val targetProject = project
            targetProject.configurations
                .filter {
                    it.isCanBeResolved &&
                        // Android Test and Lint Checks configurations are AGP variant-aware;
                        // resolving their raw files bypasses the artifact
                        // attributes selected by the real build tasks.
                        !it.name.contains("AndroidTest") &&
                        !it.name.contains("LintChecks")
                }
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

// Aggregate the project-local resolution tasks without resolving another
// project's configurations from the root task itself.
tasks.register("resolveAndLockAll") {
    group = "verification"
    description = "Resolve project configurations with safe direct variant selection; build tasks resolve AndroidTest classpaths."
    dependsOn(
        allprojects.map { targetProject ->
            val projectPath = targetProject.path.takeIf { it != ":" }.orEmpty()
            "$projectPath:resolveAndLockProjectDependencies"
        }
    )
}
