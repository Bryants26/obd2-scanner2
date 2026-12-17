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

rootProject.name = "OBD2Scanner"

// Pure-Kotlin diagnostics engine (protocol, code decoding, analysis). Testable on any JVM.
include(":core")

// Android phone app. Set SKIP_ANDROID=1 to build/test only the core without an Android SDK.
if (System.getenv("SKIP_ANDROID") == null) {
    include(":app")
} else {
    rootProject.buildFileName = "build.core-only.gradle.kts"
}
