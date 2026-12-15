import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// A client without a network for a consumer's tests. It belongs on test classpaths only: it writes nowhere, but it
// looks like a client that does.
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
        // The fake opts in to the writes only where it implements them; its tests write freely.
        matching { it.name.endsWith("Test") }.configureEach {
            languageSettings.optIn("io.github.johnnycube.taloskmp.writes.TalosWriteApi")
        }
        commonMain.dependencies {
            api(project(":talos-kmp-client"))
            // Not api, as in the client: a test set without talos-kmp-writes uses the fake for reads only.
            implementation(project(":talos-kmp-writes"))
        }
        jvmTest {
            // TalosWriterContract runs the client's writer too, against the client's own fake of apid.
            kotlin.srcDir(rootProject.file("talos-kmp-client/src/apidTestSupport/kotlin"))
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":talos-kmp-protocol"))
                implementation(libs.okhttp.mockwebserver)
                implementation(libs.bouncycastle.tls)
                implementation(libs.bouncycastle.pkix)
                implementation(libs.bouncycastle.prov)
            }
        }
    }
}
