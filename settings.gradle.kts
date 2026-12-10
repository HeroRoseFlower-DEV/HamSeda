pluginManagement {
    repositories {
        google()
        // Google-hosted Maven Central mirror reduces exposure to transient
        // Maven Central HTTP 429 responses in CI. Keep Central as fallback.
        maven {
            name = "googleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Keep this mirror before Maven Central for ordinary dependencies and
        // tool-generated configurations such as Compose mapping production.
        maven {
            name = "googleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}
rootProject.name = "HamSeda"
include(":app")
