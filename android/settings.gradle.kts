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
        maven { url = java.net.URI("https://jitpack.io") }
        maven { url = java.net.URI("https://raw.githubusercontent.com/Psiphon-Labs/psiphon-tunnel-core-Android-library/master") }
    }
}

rootProject.name = "AsanVPN"
include(":app")
