import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// The writes of the Talos API: the writer, the check a caller gives it, and the types only a write needs. A module
// that does not declare this artifact cannot call a write, so it depends on nothing but the Kotlin standard library:
// no endpoint, credential, TLS or transport type can appear in it, and a writer can only come from a connected
// client (see TalosWriter).
kotlin {
    // Explicit API mode: every public declaration of a published library is a decision, not an accident.
    explicitApi()

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
