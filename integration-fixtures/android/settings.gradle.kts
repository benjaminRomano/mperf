pluginManagement {
    repositories {
        google()
        if (providers.gradleProperty("mperf.centralMirror").isPresent) {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (providers.gradleProperty("mperf.centralMirror").isPresent) {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "mperf-android-integration-fixture"
include(":target", ":benchmark")
