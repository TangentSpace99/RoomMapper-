// The Android app needs an Android SDK; the pure-Kotlin :core builds/tests without one.
pluginManagement {
    val sdk = System.getenv("ANDROID_HOME") != null || System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
    repositories {
        if (sdk) google()
        mavenCentral()
        gradlePluginPortal()
    }
}
val hasSdk = System.getenv("ANDROID_HOME") != null || System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        if (hasSdk) google()
        mavenCentral()
    }
}
rootProject.name = "RoomMapper"
include(":core")
if (hasSdk) include(":app") else println("No Android SDK found: skipping :app (core only)")
