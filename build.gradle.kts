import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

buildscript {
    dependencies {
        // Kover makes its HTML report with it. The version Kover asks for has known faults.
        constraints { classpath(libs.freemarker) }
    }
}

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.wire) apply false
    alias(libs.plugins.kover) apply false
    // Beside Kotlin's, as it has to be; applied for a publication alone, below.
    alias(libs.plugins.maven.publish) apply false
}

allprojects {
    group = "io.github.johnnycube"
    version = "1.0.0"
}

// What the published modules bring along: the SBOMs, the licences, and no dependency that nothing uses.
apply(from = "gradle/shipped-dependencies.gradle.kts")

// Set for a publication alone: it has the JVM artifacts only, see publication/publication.gradle.kts. The plugin is set up here,
// as the script compiles against Gradle's API alone.
val publication = providers.gradleProperty("taloskmp.publication").isPresent
if (publication) {
    subprojects {
        plugins.withId("org.jetbrains.kotlin.multiplatform") {
            // The base plugin does nothing until it is told to.
            apply(plugin = "com.vanniktech.maven.publish.base")
            extensions.configure<MavenPublishBaseExtension> {
                // The documentation jar is the script's: one with a pointer to the guide, not an empty one.
                configure(KotlinMultiplatform(javadocJar = JavadocJar.None(), sourcesJar = SourcesJar.Sources()))
                // The deployment waits, validated, in the portal until the maintainer presses Publish: that cannot be undone.
                publishToMavenCentral(automaticRelease = false)
                signAllPublications()
            }
        }
    }
    apply(from = "publication/publication.gradle.kts")
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<KotlinMultiplatformExtension> {
            // Compiled in every build and left out of a publication, which would name every target the module has.
            if (!publication) {
                iosArm64()
                iosSimulatorArm64()
            }
            // What a consumer needs: its compiler reads class files up to one version above its own, and the Android Gradle
            // plugin brings Kotlin 2.2. So the code and the standard library it asks for stay at 2.3 while the build's
            // compiler moves on. consumer-check compiles with that older Kotlin.
            compilerOptions {
                languageVersion = KotlinVersion.KOTLIN_2_3
                apiVersion = KotlinVersion.KOTLIN_2_3
            }
            coreLibrariesVersion = libs.versions.kotlin.consumer.stdlib.get()
            // The class library of Java 17, which the README promises, and not the one of the JDK that builds: what came later
            // would compile, pass every test here and be missing at run time. The tests may use it.
            targets.withType<KotlinJvmTarget>().configureEach {
                compilations.named("main") {
                    compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xjdk-release=17") }
                }
            }
            // Kotlin's built-in ABI validation: the public API of every module is recorded in api/ (a JVM dump and
            // a klib dump for the iOS targets) and `check` fails when it changes. After a deliberate API change, run
            // `./gradlew updateKotlinAbi` and commit the dumps.
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation { }
        }
        // So that `./gradlew updateKotlinAbi build` checks the dumps just written.
        tasks.named { it == "checkKotlinAbi" }.configureEach { mustRunAfter("updateKotlinAbi") }
    }
}

// The percentage of its lines that the tests of a module have to run (`./gradlew koverVerify`, part of `check`): a little below
// what they ran on 20 December 2026. Raise one when the tests got better; lower none without a reason in the commit. The
// protocol types are generated and have none.
val coverage = mapOf(
    "talos-kmp-config" to 95,
    "talos-kmp-writes" to 95,
    "talos-kmp-client" to 90,
    "talos-kmp-testing" to 96,
)

subprojects {
    val bound = coverage[name] ?: return@subprojects
    apply(plugin = "org.jetbrains.kotlinx.kover")
    extensions.configure<KoverProjectExtension> {
        // The classes of the libraries run as they are: looking at them too costs every test seconds.
        currentProject.instrumentation.includedClasses.add("io.github.johnnycube.*")
        reports.total.verify.rule { minBound(bound) }
    }
}

// ktlint runs from its Maven Central artifact (covered by gradle/verification-metadata.xml), not through a third-party
// Gradle plugin. The rules and their exceptions live in .editorconfig. `check`, and so `build`, runs ktlintCheck.
val ktlint: Configuration = configurations.create("ktlint") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    ktlint(libs.ktlint.cli)
}

val ktlintPatterns = listOf("**/src/**/*.kt", "*.kts", "*/*.kts", "!**/build/**")
val ktlintInputs = fileTree(rootDir) {
    include("**/src/**/*.kt", "*.kts", "*/*.kts", ".editorconfig")
    exclude("**/build/**")
}

val ktlintCheck = tasks.register<JavaExec>("ktlintCheck") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks the Kotlin sources and build scripts with ktlint."
    val report = layout.buildDirectory.file("reports/ktlint/ktlint.txt")
    inputs.files(ktlintInputs).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(report)
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    // ktlint embeds the IntelliJ PSI, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    // The forked JVM's heap; without a limit it may take a quarter of the machine's memory.
    maxHeapSize = "1g"
    workingDir = rootDir
    // The plain reporter prints to the console; the second one writes the report that makes the task up to date.
    args(listOf("--relative", "--reporter=plain", "--reporter=plain,output=${report.get().asFile}") + ktlintPatterns)
}

tasks.register<JavaExec>("ktlintFormat") {
    group = "formatting"
    description = "Fixes the ktlint findings that can be fixed automatically."
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    // ktlint embeds the IntelliJ PSI, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    // The forked JVM's heap; without a limit it may take a quarter of the machine's memory.
    maxHeapSize = "1g"
    workingDir = rootDir
    args(listOf("--relative", "--format") + ktlintPatterns)
}

// detekt looks for faults, with the rules of config/detekt.yml. It runs as ktlint does, from its Maven Central artifact, once
// over the main code of all published modules, with their classpath: most of its rules need the types. That takes a while, so
// `check` leaves it out; CI runs `./gradlew build detektCheck`.
val detekt: Configuration = configurations.create("detekt") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    detekt(libs.detekt.cli)
    // The versions detekt's Kotlin analysis asks for have known faults: guava is raised, and lz4 is not needed here.
    constraints { detekt(libs.guava) }
}
detekt.exclude(group = "org.lz4", module = "lz4-java")

val published = subprojects.filter { it.name.startsWith("${rootProject.name}-") }

// What the main code of the published modules is compiled against, the modules themselves included.
val detektClasspath: Configuration = configurations.create("detektClasspath") {
    isCanBeConsumed = false
    attributes {
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    published.forEach { detektClasspath(it) }
}

tasks.register<JavaExec>("detektCheck") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Looks for faults in the main code with detekt."
    val sources =
        files(published.flatMap { listOf(it.file("src/commonMain/kotlin"), it.file("src/jvmMain/kotlin")) }.filter { it.isDirectory })
    val config = layout.projectDirectory.file("config/detekt.yml")
    val baseline = layout.projectDirectory.file("config/detekt-baseline.xml")
    val report = layout.buildDirectory.file("reports/detekt/detekt.md")
    inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(config, baseline).withPathSensitivity(PathSensitivity.NAME_ONLY)
    inputs.files(detektClasspath).withNormalizer(ClasspathNormalizer::class.java)
    outputs.file(report)
    outputs.cacheIf { true }
    classpath = detekt
    mainClass.set("dev.detekt.cli.Main")
    // detekt embeds the Kotlin compiler, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    maxHeapSize = "1g"
    workingDir = rootDir
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf("--input", sources.joinToString(":"), "--config", config.asFile.path, "--baseline", baseline.asFile.path) +
                listOf("--analysis-mode", "full", "--classpath", detektClasspath.asPath, "--jvm-target", "17") +
                listOf("--base-path", rootDir.path, "--report", "markdown:${report.get().asFile}") +
                // For the compiler: the common and the JVM code are one module here.
                listOf("--", "-Xmulti-platform")
        },
    )
}

tasks.named("check") {
    dependsOn(ktlintCheck)
}

/**
 * docs/COMPATIBILITY.md shows the supported Talos minors and the pins of compatibility/versions.json, the file the
 * compatibility workflow builds its matrix from. Fails when they disagree: the minors of the matrix header (the closed
 * ones, then the supported ones), or the block between the markers, which the failure prints as it should read. The
 * pins of a preview, a minor that has only prereleases, stand in a table of their own in that block.
 */
abstract class CheckCompatibilityDoc : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val versions: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val doc: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    @Suppress("UNCHECKED_CAST")
    fun check() {
        val json = groovy.json.JsonSlurper().parse(versions.get().asFile) as Map<String, Any?>
        val talos = json["talos"] as List<Map<String, String>>
        val minors = talos.map { it.getValue("minor") }
        val closed = json["closed"] as List<String>? ?: emptyList()
        val preview = json["preview"] as List<Map<String, String>>? ?: emptyList()
        val expected = buildList {
            add(BEGIN)
            addAll(pins("Talos", talos))
            if (preview.isNotEmpty()) {
                add("")
                addAll(pins("Preview, not supported", preview))
            }
            add(END)
        }.joinToString("\n")

        val text = doc.get().asFile.readText()
        val problems = mutableListOf<String>()
        val start = text.indexOf(BEGIN)
        val end = text.indexOf(END)
        if (start < 0 || end < start) {
            problems += "The markers `$BEGIN` and `$END` are missing."
        } else if (text.substring(start, end + END.length) != expected) {
            problems += "The supported versions differ from compatibility/versions.json. They should read:\n\n$expected"
        }
        val header = text.lineSequence().firstOrNull { it.startsWith("| talos-kmp | older |") }
        val columns = header?.split("|")?.map { it.trim() }?.filter { it.isNotEmpty() }?.drop(2)
        if (columns != closed + minors) {
            problems += "The matrix header names $columns, compatibility/versions.json ${closed + minors}."
        }
        if (problems.isNotEmpty()) {
            throw GradleException("docs/COMPATIBILITY.md and compatibility/versions.json disagree.\n" + problems.joinToString("\n"))
        }
        report.get().asFile.writeText("docs/COMPATIBILITY.md matches compatibility/versions.json: $minors\n")
    }

    private fun pins(title: String, entries: List<Map<String, String>>): List<String> = buildList {
        add("| $title | talosctl | SHA-256 of `talosctl-linux-amd64` | Talos image |")
        add("| --- | --- | --- | --- |")
        entries.forEach {
            val cells = listOf(it.getValue("version"), it.getValue("talosctlSha256"), it.getValue("image"))
            add("| ${it.getValue("minor")} | " + cells.joinToString(" | ") { cell -> "`$cell`" } + " |")
        }
    }

    private companion object {
        const val BEGIN = "<!-- compatibility/versions.json: begin -->"
        const val END = "<!-- compatibility/versions.json: end -->"
    }
}

val checkCompatibilityDoc = tasks.register<CheckCompatibilityDoc>("checkCompatibilityDoc") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that docs/COMPATIBILITY.md shows the versions of compatibility/versions.json."
    versions.set(layout.projectDirectory.file("compatibility/versions.json"))
    doc.set(layout.projectDirectory.file("docs/COMPATIBILITY.md"))
    report.set(layout.buildDirectory.file("reports/compatibility/check.txt"))
}

tasks.named("check") {
    dependsOn(checkCompatibilityDoc)
}

// The matrix in docs/COMPATIBILITY.md and the table of the runs since the last release are generated from the committed
// result files (see the header of compatibility/matrix.py). The check runs the script with --check and the scripts' own
// tests; both need python3, the standard library only. After a new result file: `python3 compatibility/matrix.py`, then commit the rewrite.
val checkCompatibilityMatrix = tasks.register<Exec>("checkCompatibilityMatrix") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that the matrix of docs/COMPATIBILITY.md is what the committed result files give."
    inputs.files(
        "compatibility/matrix.py",
        "compatibility/rows.json",
        "compatibility/versions.json",
        "docs/COMPATIBILITY.md",
    )
    inputs.dir("docs/compatibility")
    outputs.file(layout.buildDirectory.file("reports/compatibility/matrix.txt"))
    val report = layout.buildDirectory.file("reports/compatibility/matrix.txt")
    workingDir = rootDir
    commandLine("python3", "-B", "compatibility/matrix.py", "--check")
    doLast { report.get().asFile.writeText("ok\n") }
}

val testCompatibilityScripts = tasks.register<Exec>("testCompatibilityScripts") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Runs the self-test of compatibility/matrix.py and compatibility/results.py."
    inputs.files(fileTree("compatibility") { include("*.py") })
    outputs.file(layout.buildDirectory.file("reports/compatibility/scripts.txt"))
    val report = layout.buildDirectory.file("reports/compatibility/scripts.txt")
    workingDir = rootDir.resolve("compatibility")
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", ".")
    doLast { report.get().asFile.writeText("ok\n") }
}

// checkKotlinAbi ties the dumps in api/ to the code, but passes after any change once updateKotlinAbi has run. This holds
// them to the dumps of a release (see the header of compatibility/api_baseline.py).
val checkApiBaseline = tasks.register<Exec>("checkApiBaseline") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that the public API still has what the baseline of the last releases has."
    inputs.files("compatibility/api_baseline.py", "build.gradle.kts").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("compatibility/api-baseline").withPathSensitivity(PathSensitivity.RELATIVE)
    // The dumps, and the sources for their opt-in markers.
    inputs.files(fileTree(rootDir) { include("talos-kmp-*/api/*.api", "talos-kmp-*/src/*Main/**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(layout.buildDirectory.file("reports/compatibility/api-baseline.txt"))
    val report = layout.buildDirectory.file("reports/compatibility/api-baseline.txt")
    workingDir = rootDir
    commandLine("python3", "-B", "compatibility/api_baseline.py", "check")
    doLast { report.get().asFile.writeText("ok\n") }
    // After a dump update in the same build.
    mustRunAfter(subprojects.filter { it.name != "consumer-check" }.map { "${it.path}:updateKotlinAbi" })
}

tasks.named("check") {
    dependsOn(checkCompatibilityMatrix, testCompatibilityScripts, checkApiBaseline)
}
