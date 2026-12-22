rootProject.name = "polis"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        // Kotlin y Compose, solo de Maven Central: el portal sirve otra versión de sus fichas (con otra
        // huella) y, si Central fallaba un momento, la comprobación de dependencias la rechazaba.
        gradlePluginPortal { content { excludeGroupByRegex("org\\.jetbrains.*") } }
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":core")
include(":composeApp")
include(":relay")
