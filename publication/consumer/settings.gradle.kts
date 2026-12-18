// A project outside the build that takes talos-kmp from the repository bundle.py made, as a user takes it from Maven Central.
// bundle.py copies it to build/publication/consumer, with PublicApi.kt, the version catalog and the sums of the dependencies
// beside it, and runs `check` there.
pluginManagement {
    val kotlin = Regex("""(?m)^kotlin = "(.+)"$""").find(file("gradle/libs.versions.toml").readText())!!.groupValues[1]
    repositories { mavenCentral() }
    // By the module, not by its marker, which has no sum: the main build applies the plugin another way.
    resolutionStrategy {
        eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlin") }
    }
}

rootProject.name = "talos-kmp-consumer"

// Reads Gradle's metadata; reads the POMs alone, as Maven does.
include(":gradle", ":maven")
rootProject.children.forEach { it.projectDir.mkdirs() }
