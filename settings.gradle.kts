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
    ":talos-kmp-protocol",
    ":talos-kmp-writes",
    ":talos-kmp-client",
    ":talos-kmp-testing",
    // Not published: a consumer of the client, whose test compiles code that writes and must fail.
    ":consumer-check",
)
