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

android {
    namespace = "com.hamseda.walkie"
    compileSdk = 37
    // Compose BOM 2026.11 requires Android API 37.1 metadata.
    compileSdkMinor = 1
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.hamseda.walkie"
        minSdk = 26
        targetSdk = 37
        versionCode = 4
        versionName = "1.3"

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

    // Instrumented tests: compiled and executed in CI on the API 35 emulator
    // via :app:assembleAndroidTest and :app:connectedDebugAndroidTest.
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
