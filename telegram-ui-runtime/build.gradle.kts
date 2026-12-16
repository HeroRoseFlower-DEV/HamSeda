plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.telegram.ui.runtime"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Keep this source module deliberately small. Add upstream source files
    // only after their dependency and licensing closure has been reviewed.
}

dependencies {
    implementation(libs.androidx.core)
}
