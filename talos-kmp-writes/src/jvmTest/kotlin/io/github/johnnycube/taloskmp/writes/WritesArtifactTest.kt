package io.github.johnnycube.taloskmp.writes

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reads the committed ABI dumps of this artifact, which `checkKotlinAbi` ties to the compiled code, and holds them to
 * what the artifact is for. Above all: a writer is a view of a connected client and never sets up a session of its own
 * (see [TalosWriter]), so no type of the public API may name an endpoint, a credential, TLS or a transport. Only the
 * Kotlin standard library and the artifact's own types may appear.
 */
class WritesArtifactTest {
    private val jvmDump = File("api/talos-kmp-writes.api").readText()
    private val klibDump = File("api/talos-kmp-writes.klib.api").readText()

    private val ownClasses = setOf(
        "io/github/johnnycube/taloskmp/client/RebootMode",
        "io/github/johnnycube/taloskmp/client/WriteAccepted",
        "io/github/johnnycube/taloskmp/writes/OutgoingWrite",
        "io/github/johnnycube/taloskmp/writes/SendCheck",
        "io/github/johnnycube/taloskmp/writes/SendCheck\$Companion",
        "io/github/johnnycube/taloskmp/writes/TalosWriteApi",
        "io/github/johnnycube/taloskmp/writes/TalosWriter",
        "io/github/johnnycube/taloskmp/writes/TalosWriter\$Companion",
        "io/github/johnnycube/taloskmp/writes/TalosWriter\$DefaultImpls",
        "io/github/johnnycube/taloskmp/writes/WriteAction",
    )

    private val standardTypes = setOf(
        "java/lang/Object",
        "java/lang/String",
        "java/lang/Enum",
        "java/lang/annotation/Annotation",
        "kotlin/coroutines/Continuation",
        "kotlin/enums/EnumEntries",
    )

    @Test
    fun theArtifactHoldsTheWriterItsCheckAndTheWriteTypesOnly() {
        val classes = Regex("""^public .*?\bclass (\S+)""", RegexOption.MULTILINE)
            .findAll(jvmDump).map { it.groupValues[1] }.toSet()
        assertEquals(ownClasses, classes)
    }

    @Test
    fun noPublicSignatureNamesAnythingButTheStandardLibraryAndItsOwnTypes() {
        val foreign = foreignJvmTypes(jvmDump)
        assertTrue(foreign.isEmpty(), "the writes artifact names types from elsewhere: $foreign")
    }

    @Test
    fun theKlibDumpNamesNoOtherPackageEither() {
        val foreign = foreignKlibPackages(klibDump)
        assertTrue(foreign.isEmpty(), "the klib dump names packages from elsewhere: $foreign")
    }

    @Test
    fun aWayToConnectOrAuthenticateWouldBeSeen() {
        val connect = "\tpublic abstract fun connect (Lio/github/johnnycube/taloskmp/client/TalosEndpoint;Ljava/lang/String;)" +
            "Lio/github/johnnycube/taloskmp/writes/TalosWriter;\n"
        assertEquals(setOf("io/github/johnnycube/taloskmp/client/TalosEndpoint"), foreignJvmTypes(jvmDump + connect))
        val supertype = "public final class io/github/johnnycube/taloskmp/writes/Session : javax/net/ssl/X509KeyManager {\n}\n"
        assertEquals(setOf("javax/net/ssl/X509KeyManager"), foreignJvmTypes(jvmDump + supertype))
        val klib = "    abstract fun connect(io.github.johnnycube.taloskmp.config/TalosContext) // x|connect(){}[0]\n"
        assertEquals(setOf("io.github.johnnycube.taloskmp.config"), foreignKlibPackages(klibDump + klib))
    }

    private fun foreignJvmTypes(dump: String): Set<String> {
        val inSignatures = Regex("""L([A-Za-z0-9_/$]+);""").findAll(dump).map { it.groupValues[1] }
        val supertypes = Regex(""" : ([^{]+) \{""").findAll(dump).flatMap { it.groupValues[1].split(',') }.map { it.trim() }
        return (inSignatures + supertypes).toSet() - ownClasses - standardTypes
    }

    private fun foreignKlibPackages(dump: String): Set<String> {
        val declarations = dump.lineSequence().filterNot { it.startsWith("//") }.joinToString("\n")
        val packages = Regex("""([a-z][a-z0-9_.]*)/[A-Z]""").findAll(declarations).map { it.groupValues[1] }.toSet()
        return packages - setOf("kotlin", "kotlin.enums", "kotlin.time", CLIENT_PACKAGE, WRITES_PACKAGE)
    }

    @Test
    fun theWriterHasTheThreeWritesAndNothingElse() {
        val writer = jvmDump.substringAfter("public abstract interface class io/github/johnnycube/taloskmp/writes/TalosWriter {")
            .substringBefore("}")
        val members = Regex("""public (?:abstract |static )?(?:synthetic )?fun (\S+) """).findAll(writer).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "reboot",
                "reboot\$default",
                "shutdown",
                "shutdown\$default",
                "upgrade-x2RqbK4",
                "upgrade-x2RqbK4\$default",
            ),
            members,
            "a writer's members are its writes; it has no close, no session and no way to be given credentials",
        )
    }

    private companion object {
        const val CLIENT_PACKAGE = "io.github.johnnycube.taloskmp.client"
        const val WRITES_PACKAGE = "io.github.johnnycube.taloskmp.writes"
    }
}
