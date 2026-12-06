import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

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
        commonMain.dependencies {
            api(project(":talos-kmp-config"))
            implementation(project(":talos-kmp-api"))
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // The transport: OkHttp for HTTP/2, Bouncy Castle's TLS (JSSE) because Talos servers sign with Ed25519,
        // which Android's own TLS stack does not offer.
        jvmMain.dependencies {
            implementation(libs.okhttp)
            implementation(libs.bouncycastle.tls)
            implementation(libs.bouncycastle.pkix)
            implementation(libs.bouncycastle.prov)
        }
        jvmTest.dependencies {
            implementation(libs.okhttp.mockwebserver)
        }
    }
}
