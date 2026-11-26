pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "android-dev-guard-sdk"
include(":core")
include(":sdk")
// Capture plugin: Maven Central io.github.arsarsars1:android-crash-reporter (see :sdk deps).
