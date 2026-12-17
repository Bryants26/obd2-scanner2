// Used only when SKIP_ANDROID is set: builds/tests the core engine without the Android Gradle plugin.
plugins {
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
}
