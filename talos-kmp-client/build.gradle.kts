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
            // The writes, implemented here. Not exported: a module that does not declare talos-kmp-writes itself
            // cannot name what writer() returns, so on the JVM it cannot write. The classpath is the fence.
            implementation(project(":talos-kmp-writes"))
            implementation(project(":talos-kmp-protocol"))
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
        jvmTest {
            // FakeApid and its certificates, shared with the tests of talos-kmp-testing. Not published.
            kotlin.srcDir("src/apidTestSupport/kotlin")
            dependencies {
                implementation(libs.okhttp.mockwebserver)
            }
        }
        // The main code opts in to the writes only on GrpcTalosClient.newWriter; its inner class Writer carries the
        // marker itself. Code anywhere else that writes, or that builds a Writer, does not compile without an opt-in
        // of its own, which ClientWritesApiTest then refuses. The tests write freely.
        matching { it.name.endsWith("Test") }.configureEach {
            languageSettings.optIn("io.github.johnnycube.taloskmp.writes.TalosWriteApi")
        }
    }
}

// ClientWritesApiTest and ReadEntriesTest read the committed ABI dumps, which checkKotlinAbi ties to the compiled code,
// and api/public-api.txt, which classifies every entry of them; ClientWritesApiTest also reads the sources, for their
// opt-ins, and this build file. They read them as text, so each must be a declared input: otherwise a change to one
// of them leaves the cache key alone and the rule is taken FROM-CACHE without running.
tasks.named<Test>("jvmTest") {
    val api = layout.projectDirectory.dir("api")
    val sources = layout.projectDirectory.dir("src")
    inputs.dir(api).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("sourceRules")
    inputs.file(layout.projectDirectory.file("build.gradle.kts")).withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("clientBuildFile")
    systemProperty("taloskmp.client.apiDir", api.asFile.absolutePath)
    systemProperty("taloskmp.client.srcDir", sources.asFile.absolutePath)
    // LiveWriteSourceTest scans the sources of every module.
    inputs.files(rootProject.fileTree(rootDir) { include("*/src/**/*.kt", "*/src/**/*.java") })
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("everySource")
    systemProperty("taloskmp.rootDir", rootDir.absolutePath)
    systemProperty("taloskmp.client.buildDir", layout.buildDirectory.dir("public-api").get().asFile.absolutePath)
    mustRunAfter("updateKotlinAbi")
}
