import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // Explicit API mode: every public declaration of a published library is a decision, not an accident.
    explicitApi()

    // The client implements the writes of talos-kmp-writes and hands out its writer, so it opts in to them.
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
            // The writes, implemented here. Not exported: a module that does not declare talos-kmp-writes itself
            // cannot name what writer() returns, so on the JVM it cannot write. The classpath is the fence.
            implementation(project(":talos-kmp-writes"))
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

// ClientWritesApiTest reads the committed ABI dumps, which checkKotlinAbi ties to the compiled code: only the writer
// entries name a type of talos-kmp-writes.
tasks.named<Test>("jvmTest") {
    val api = layout.projectDirectory.dir("api")
    inputs.dir(api).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("taloskmp.client.apiDir", api.asFile.absolutePath)
    mustRunAfter("updateKotlinAbi")
}
