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

// WritesArtifactTest reads the committed ABI dumps, which checkKotlinAbi ties to the compiled code. talos-kmp filters
// nothing out of its dumps (no internal-API marker is excluded), so the test sees every public declaration.
// It also gets the dependencies declared for the main code of every source set: none but the standard library.
val mainDependencies: Provider<String> = provider {
    configurations.filter { Regex(".*Main(Api|Implementation|CompileOnly|RuntimeOnly)").matches(it.name) }
        .flatMap { configuration -> configuration.dependencies.map { "${configuration.name}=${it.group}:${it.name}" } }
        .sorted()
        .joinToString(",")
}

tasks.named<Test>("jvmTest") {
    inputs.property("mainDependencies", mainDependencies)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dtaloskmp.writes.mainDependencies=${mainDependencies.get()}") })
    val api = layout.projectDirectory.dir("api")
    inputs.dir(api).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    systemProperty("taloskmp.writes.apiDir", api.asFile.absolutePath)
    // After a dump update in the same build: `./gradlew updateKotlinAbi build` tests the dumps just written.
    mustRunAfter("updateKotlinAbi")
}
