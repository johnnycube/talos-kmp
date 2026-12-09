pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "talos-kmp"

include(
    ":talos-kmp-config",
    ":talos-kmp-api",
    ":talos-kmp-writes",
    ":talos-kmp-client",
)
