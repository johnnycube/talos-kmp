import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

// A JVM consumer of talos-kmp-client, as a module that only reads has it: the client and nothing else. Its test
// compiles code against that classpath, and against it with talos-kmp-writes added, and checks which code the
// compiler refuses. Not published.
plugins {
    kotlin("jvm")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The same bytecode level as the libraries (there is no Java source; Kotlin's check wants the two to agree).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The compile classpath of the tests of a module that only reads: the client and the fake, without talos-kmp-writes.
val readOnlyTests = configurations.create("readOnlyTests") {
    isCanBeConsumed = false
    extendsFrom(configurations.implementation.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
    }
}

dependencies {
    implementation(project(":talos-kmp-client"))
    testImplementation(project(":talos-kmp-writes"))
    testImplementation(project(":talos-kmp-testing"))
    readOnlyTests(project(":talos-kmp-testing"))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlin.compiler.embeddable)
}

// What a consumer with an older Kotlin has on its compile classpath, its standard library included: the one the modules ask
// for, not the one of this build.
val olderConsumer = configurations.create("olderConsumer") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
    }
}
val olderCompiler = configurations.create("olderCompiler") { isCanBeConsumed = false }

dependencies {
    olderConsumer(project(":talos-kmp-writes"))
    olderConsumer(project(":talos-kmp-testing"))
    olderCompiler(libs.kotlin.compiler.older)
}

// PublicApi.kt uses every public declaration, so this reads all of the API with that compiler.
val compileWithOlderKotlin = tasks.register<JavaExec>("compileWithOlderKotlin") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Compiles PublicApi.kt with the oldest Kotlin a consumer is tested with."
    val source = layout.projectDirectory.file("src/test/kotlin/io/github/johnnycube/taloskmp/consumer/PublicApi.kt")
    val classes = layout.buildDirectory.dir("older-kotlin")
    inputs.file(source).withPathSensitivity(PathSensitivity.NONE)
    inputs.files(olderConsumer).withNormalizer(ClasspathNormalizer::class.java)
    outputs.dir(classes)
    classpath = olderCompiler
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    maxHeapSize = "1g"
    argumentProviders.add(
        CommandLineArgumentProvider {
            // kotlin.time.Instant, the type of three properties, is stable since Kotlin 2.3.
            listOf("-opt-in=kotlin.time.ExperimentalTime", "-no-stdlib", "-no-reflect", "-jvm-target", "17") +
                listOf("-classpath", olderConsumer.asPath, "-d", classes.get().asFile.path, source.asFile.path)
        },
    )
}

tasks.check {
    dependsOn(compileWithOlderKotlin)
}

tasks.test {
    val readOnly = configurations.compileClasspath
    val withWrites = configurations.testCompileClasspath
    inputs.files(readOnly).withNormalizer(ClasspathNormalizer::class.java)
    inputs.files(readOnlyTests).withNormalizer(ClasspathNormalizer::class.java)
    inputs.files(withWrites).withNormalizer(ClasspathNormalizer::class.java)
    val readme = rootProject.layout.projectDirectory.file("README.md")
    inputs.file(readme).withPathSensitivity(PathSensitivity.NONE).withPropertyName("readme")
    systemProperty("taloskmp.consumer.readme", readme.asFile.absolutePath)
    // PublicApiTest holds PublicApi.kt to the dumps.
    inputs.files(rootProject.fileTree(".") { include("talos-kmp-*/api/*.api") })
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    systemProperty("taloskmp.consumer.root", rootProject.layout.projectDirectory.asFile.absolutePath)
    // After a dump update in the same build.
    mustRunAfter(rootProject.subprojects.map { "${it.path}:updateKotlinAbi" }.filter { it != ":consumer-check:updateKotlinAbi" })
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dtaloskmp.consumer.readOnly=${readOnly.get().asPath}",
                "-Dtaloskmp.consumer.readOnlyTests=${readOnlyTests.asPath}",
                "-Dtaloskmp.consumer.withWrites=${withWrites.get().asPath}",
            )
        },
    )
    maxHeapSize = "1g"
}
