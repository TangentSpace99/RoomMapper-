// :core (pure Kotlin) builds anywhere. :app needs the Android SDK (Android Studio sets it up).
// Set ROOMMAPPER_CORE_ONLY=1 to skip :app and the Google Maven repository (e.g. on CI without an SDK).
pluginManagement {
    repositories {
        if (System.getenv("ROOMMAPPER_CORE_ONLY") == null) google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        if (System.getenv("ROOMMAPPER_CORE_ONLY") == null) google()
        mavenCentral()
    }
}
rootProject.name = "RoomMapper"
include(":core")
if (System.getenv("ROOMMAPPER_CORE_ONLY") == null) include(":app")
