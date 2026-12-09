import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // Explicit API mode: every public declaration of a published library is a decision, not an accident.
    explicitApi()

    // The client implements the writes of talos-kmp-writes, so it opts in to them here, for the whole module.
    compilerOptions {
        optIn.add("io.github.johnnycube.taloskmp.writes.TalosWriteApi")
    }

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
            // RebootMode and WriteAccepted live there and TalosClient still names them, so every consumer of the
            // client keeps seeing them. Once TalosClient is read-only and the writes are reached only through the
            // writer, this becomes implementation: the classpath is then the fence around the writes.
            api(project(":talos-kmp-writes"))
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
