// What goes to Maven Central. The root build applies this only with -Ptaloskmp.publication, which publication/bundle.py sets,
// so an ordinary build has no task that publishes. With the property the modules have no iOS target (see build.gradle.kts),
// and so neither the publications nor their Gradle metadata name one: what is left of each module is
//
//   talos-kmp-client        Gradle metadata that leads to the JVM artifact; what a build names
//   talos-kmp-client-jvm    the JVM artifact; a Maven build, which does not read the metadata, names this one
//
// iOS can come later beside them without a change for anybody. bundle.py checks what comes out.

val descriptions = mapOf(
    "talos-kmp-config" to "Reads a talosconfig, for the Talos API client talos-kmp-client.",
    "talos-kmp-protocol" to
        "The protocol types talos-kmp-client needs at run time. Not for use in your code: outside its compatibility promise.",
    "talos-kmp-writes" to "The calls of talos-kmp-client that change a machine, reboot and shutdown.",
    "talos-kmp-client" to "A client for the Talos API in pure Kotlin, without the talosctl binary.",
    "talos-kmp-testing" to "A fake of the Talos API client talos-kmp-client, for tests.",
)
val repository = "github.com/johnnycube/talos-kmp"

if (!providers.gradleProperty("signing.gnupg.keyName").isPresent) {
    throw GradleException("A publication is signed. Make it with: python3 publication/bundle.py --key FINGERPRINT")
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        apply(plugin = "maven-publish")
        apply(plugin = "signing")

        // The sources jars are of this type, the parent of the one a build script calls Jar.
        tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
            val texts = listOf(rootProject.file("LICENSE"), rootProject.file("NOTICE")) +
                listOf(project.file("src/commonMain/proto/LICENSE-MPL-2.0")).filter { project.name == "talos-kmp-protocol" }
            // A file that is not there would only be left out.
            texts.forEach { if (!it.isFile) throw GradleException("$it is missing: every jar has to have it") }
            into("META-INF") {
                from(texts)
                filesMatching("**/NOTICE") { filter { it.replace("tag of the version", "tag v$version") } }
            }
        }

        // Whichever artifact a build asks for at a higher version raises the others: TalosWriter is in one and implemented in
        // another, and a mix would lack the methods a later version adds. A constraint is no dependency: talos-kmp-writes still
        // brings the standard library alone.
        dependencies.constraints {
            (descriptions.keys - project.name).forEach { add("commonMainApi", project(":$it")) }
        }

        val publishing = extensions.getByType<PublishingExtension>()
        publishing.repositories.maven {
            name = "bundle"
            url = uri(rootProject.layout.buildDirectory.dir("publication/repository"))
        }
        publishing.publications.withType<MavenPublication>().all {
            val publication = this
            // Central asks for a documentation jar beside every jar. The KDoc is in the sources; a jar of its own for each
            // publication, because each is signed.
            val documentation = tasks.register<Jar>("${publication.name}DocumentationJar") {
                archiveAppendix = publication.name.lowercase()
                archiveClassifier = "javadoc"
                val text = "The documentation of ${project.name} is the KDoc in its sources jar, and the guide is\n" +
                    "https://$repository/blob/v$version/README.md\n"
                from(resources.text.fromString(text)) { rename { "README.md" } }
            }
            artifact(documentation)
            // What the JVM artifact brings along, see gradle/shipped-dependencies.gradle.kts. The other one has no code.
            if (publication.name == "jvm") {
                artifact(tasks.named("writeSbom")) {
                    classifier = "cyclonedx"
                    extension = "json"
                }
            }
            pom {
                name = project.name
                description = descriptions.getValue(project.name)
                url = "https://$repository"
                licenses {
                    license {
                        name = "Apache-2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                    }
                    // The Talos files that the protocol types are generated from.
                    if (project.name == "talos-kmp-protocol") {
                        license {
                            name = "MPL-2.0"
                            url = "https://www.mozilla.org/en-US/MPL/2.0/"
                        }
                    }
                }
                developers {
                    developer {
                        id = "johnnycube"
                        name = "Johannes Küber"
                        url = "https://github.com/johnnycube"
                    }
                }
                scm {
                    connection = "scm:git:https://$repository.git"
                    developerConnection = "scm:git:ssh://git@$repository.git"
                    url = "https://$repository"
                }
            }
        }
        extensions.configure<SigningExtension> {
            // With gpg itself, so that the key never leaves it.
            useGpgCmd()
            sign(publishing.publications)
        }
    }
}
