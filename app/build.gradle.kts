import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// CI-only R8 smoke build (round-7 L24): -PhamsedaMinify=true exercises
// proguard-rules.pro on every PR even though the shipped variant keeps
// minify off. Read at script top level; `providers` does not resolve
// inside the android {} configuration lambdas.
val minifyRelease = providers.gradleProperty("hamsedaMinify")
    .map { it.toBoolean() }
    .getOrElse(false)

// Release signing is injected only by the tag-triggered release workflow.
 // Pull-request CI deliberately builds an unsigned release variant.
val releaseKeystorePath = System.getenv("HAMSEDA_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("HAMSEDA_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("HAMSEDA_KEY_ALIAS")
val releaseKeyPassword = System.getenv("HAMSEDA_KEY_PASSWORD")
val releaseSigningConfigured = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

val generatedHamSedaRes = layout.buildDirectory.dir("generated/hamSedaUi/res")
val hamSedaFontUrls = mapOf(
    "vazirmatn_regular.ttf" to "https://fonts.gstatic.com/s/vazirmatn/v16/Dxx78j6PP2D_kU2muijPEe1n2vVbfJRklWgzOReZ72DF_QY.ttf",
    "vazirmatn_bold.ttf" to "https://fonts.gstatic.com/s/vazirmatn/v16/Dxx78j6PP2D_kU2muijPEe1n2vVbfJRklY80OReZ72DF_QY.ttf",
)
// SHA-256 values are for the exact binary responses served by the pinned Google Fonts v16 TTF URLs.
// Google Fonts serves derived files; do not substitute hashes from the upstream source-release TTFs.
val hamSedaFontSha256 = mapOf(
    "vazirmatn_regular.ttf" to "443e920a022a89a93d4764a06e853342b9008fba880eb827d814160f1e459c05",
    "vazirmatn_bold.ttf" to "214a28e6c3a8283e30c60cd17d31470709e2f85da6fb547dc29c56e524ea1046",
)
val downloadHamSedaFonts = tasks.register("downloadHamSedaFonts") {
    inputs.properties(
        hamSedaFontUrls.mapKeys { (name, _) -> "url.$name" } +
            hamSedaFontSha256.mapKeys { (name, _) -> "sha256.$name" }
    )
    outputs.dir(generatedHamSedaRes)
    // Always execute the cheap digest check; do not restore unverified font outputs from build cache.
    outputs.upToDateWhen { false }
    outputs.cacheIf("Font integrity must be checked on every build") { false }
    doLast {
        val fontDir = generatedHamSedaRes.get().dir("font").asFile
        fontDir.mkdirs()

        fun sha256(file: java.io.File): String =
            MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes())
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

        hamSedaFontUrls.forEach { (fileName, sourceUrl) ->
            val destination = fontDir.resolve(fileName)
            val expectedSha256 = hamSedaFontSha256.getValue(fileName)
            val existingIsValid = destination.isFile &&
                destination.length() > 1_024L &&
                sha256(destination).equals(expectedSha256, ignoreCase = true)

            if (!existingIsValid) {
                val temporary = fontDir.resolve("$fileName.download")
                temporary.delete()
                val connection = URL(sourceUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = true
                try {
                    connection.connect()
                    check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                        "Font download failed for $fileName: HTTP ${connection.responseCode}"
                    }
                    connection.inputStream.use { input ->
                        temporary.outputStream().use { output -> input.copyTo(output) }
                    }
                } finally {
                    connection.disconnect()
                }

                check(temporary.length() > 1_024L) {
                    "Downloaded UI font is missing or incomplete: $fileName"
                }
                val downloadedSha256 = sha256(temporary)
                check(downloadedSha256.equals(expectedSha256, ignoreCase = true)) {
                    "SHA-256 mismatch for $fileName: expected $expectedSha256, got $downloadedSha256"
                }
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }

            val actualSha256 = sha256(destination)
            check(actualSha256.equals(expectedSha256, ignoreCase = true)) {
                "Cached UI font failed SHA-256 verification: $fileName (expected $expectedSha256, got $actualSha256)"
            }
        }
    }
}

android {
    namespace = "com.hamseda.walkie"
    compileSdk = 37
    // Compose BOM 2026.12 requires Android API 37.1 metadata.
    compileSdkMinor = 1
    ndkVersion = "30.0.16248370"
    sourceSets.getByName("main").res.srcDir(generatedHamSedaRes.get().asFile)

    defaultConfig {
        applicationId = "com.hamseda.walkie"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "1.2"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DOPUS_BUILD_PROGRAMS=OFF",
                    "-DOPUS_BUILD_TESTING=OFF",
                    "-DOPUS_DRED=OFF",
                    "-DOPUS_OSCE=OFF",
                )
            }
        }
    }

    signingConfigs {
        create("release") {
            if (releaseSigningConfigured) {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword!!
                keyAlias = releaseKeyAlias!!
                keyPassword = releaseKeyPassword!!
            }
        }
    }

    buildTypes {
        release {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = minifyRelease
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    // Retain legacy Concentus source for provenance, but exclude it from Java compilation.
    // SourceSet.java.exclude is not exposed consistently by AGP's Kotlin DSL; excluding
    // at the JavaCompile task level works with the Android Gradle Plugin used here.

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // AGP 9's built-in Kotlin compiler defaults to the Java targetCompatibility.
    // Keep Java/Kotlin bytecode aligned at JVM 17 without the legacy kotlinOptions DSL.
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // android.util.Log is shadowed by app/src/test/java/android/util/Log.kt
        // (explicit no-op). Do NOT re-enable isReturnDefaultValues: it would
        // silently stub every android.* call and hide real failures.
    }
}

tasks.named("preBuild").configure {
    dependsOn(downloadHamSedaFonts)
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation(libs.androidx.core)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)

    // Offline messaging store (Room 2.8.5 via KSP).
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Unit tests (JVM): :app:testDebugUnitTest
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Instrumented tests: compiled in CI via :app:assembleAndroidTest
    // (execution requires an emulator/device; see docs/TEST_PLAN.md)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.room.testing)
    // MessageMigrationTest declares a Room @Database for the v1 schema
    // in the androidTest source set, so the Room compiler must process
    // androidTest too (round-7 L23).
    kspAndroidTest(libs.androidx.room.compiler)
    // Declared explicitly (not via the ui-test-junit4 transitive edge):
    // MessageDaoTest and ProfilePhotoStoreTest use runTest directly.
    androidTestImplementation(libs.kotlinx.coroutines.test)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// The old Concentus port is kept in Git for provenance, not compiled into the APK.
tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    exclude("org/concentus/**")
}


// Stable metadata output for the tag-triggered release workflow's version gate.
tasks.register("printReleaseMetadata") {
    group = "help"
    description = "Print versionName|versionCode for release tag validation."
    doLast {
        println("${android.defaultConfig.versionName}|${android.defaultConfig.versionCode}")
    }
}
