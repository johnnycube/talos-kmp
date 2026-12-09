package io.github.johnnycube.taloskmp.writes

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Holds talos-kmp-writes to what it is for, over its committed ABI dumps, which `checkKotlinAbi` ties to the compiled
 * code (JVM, and the klib of the iOS targets). talos-kmp filters nothing out of its dumps, so they show every public
 * declaration.
 *
 * One session for reads and writes (the owner's decision Q94 of 9 December 2026): a writer is a view of a connected
 * client, never a second connection or login. This artifact can only keep that true if it offers no other way to a
 * writer. So:
 * - it declares the marker, `SendCheck`, `OutgoingWrite`, `WriteAction`, `ConnectionTrust`, `TrustKind`, `TalosWriter`,
 *   and the moved `RebootMode` and `WriteAccepted`, and nothing else, also at top level;
 * - no declaration names a type of the client, the transport, TLS or the talosconfig: nothing here takes an endpoint,
 *   a credential, a key, a CA or a client. The only client-package types it may name are `RebootMode` and
 *   `WriteAccepted`;
 * - nothing here returns a `TalosWriter`, also not wrapped (`List<TalosWriter>`, `TalosWriter?`, a lambda), and the
 *   writer has no companion: a writer comes from a client only;
 * - `TalosWriter` has no supertype, so no `close`: it owns nothing; its members are its three writes;
 * - `SendCheck.allows` is not `suspend`, and `SendCheck` and its companion have no other member: a check cannot start
 *   a login or ask the user at the last moment;
 * - `OutgoingWrite` holds only strings, flags, numbers, enums and its `ConnectionTrust`, which holds an enum and a
 *   read-only list of strings: nothing a check could change.
 *
 * A change that breaks one of these is a change of the design (M4-5, section 5.2), not of this test.
 */
class WritesArtifactTest {
    private val dir = File(System.getProperty("taloskmp.writes.apiDir") ?: fail("taloskmp.writes.apiDir is not set"))
    private val jvm = File(dir, "talos-kmp-writes.api").readLines()
    private val rawKlib = File(dir, "talos-kmp-writes.klib.api").readLines().filterNot { it.startsWith("//") }

    /** The declarations of the klib dump, without their signature comments. */
    private val klib = rawKlib.map { it.substringBefore(" // ") }

    /** The fully qualified signature of every klib declaration, `package/Class.member`. */
    private val klibNames = rawKlib.mapNotNull { line -> line.substringAfter(" // ", "").substringBefore('|').ifEmpty { null } }

    @Test
    fun theArtifactDeclaresTheWriteApiAndNothingElse() {
        val classes = jvm.mapNotNull { CLASS_LINE.find(it)?.groupValues?.get(1) }.toSet()
        assertEquals(
            setOf(
                "$CLIENT/RebootMode",
                "$CLIENT/WriteAccepted",
                "$WRITES/ConnectionTrust",
                "$WRITES/OutgoingWrite",
                "$WRITES/SendCheck",
                "$WRITES/SendCheck\$Companion",
                "$WRITES/TalosWriteApi",
                "$WRITES/TalosWriter",
                "$WRITES/TalosWriter\$DefaultImpls",
                "$WRITES/TrustKind",
                "$WRITES/WriteAction",
            ),
            classes,
        )
        val topLevel = klibNames.filter { '.' !in it.substringAfter('/') }.toSet()
        assertEquals(
            setOf(
                "${CLIENT.dots()}/RebootMode",
                "${CLIENT.dots()}/WriteAccepted",
                "${WRITES.dots()}/ConnectionTrust",
                "${WRITES.dots()}/OutgoingWrite",
                "${WRITES.dots()}/SendCheck",
                "${WRITES.dots()}/TalosWriteApi",
                "${WRITES.dots()}/TalosWriter",
                "${WRITES.dots()}/TrustKind",
                "${WRITES.dots()}/WriteAction",
            ),
            topLevel,
            "the top-level declarations of the klib",
        )
    }

    @Test
    fun noDeclarationNamesAnEndpointACredentialOrAClient() {
        val foreign = foreignTypes(jvm + klib)
        assertTrue(foreign.isEmpty(), "talos-kmp-writes names types it must not: $foreign")
        assertTrue(TYPE.findAll(jvm.joinToString("\n")).any { it.groupValues[2] == "RebootMode" }, "the type scan reads the dumps")
    }

    @Test
    fun nothingHereMakesAWriter() {
        val makers = writerMakers(jvm, klib)
        assertTrue(makers.isEmpty(), "a writer comes only from a client: $makers")
        assertTrue(jvm.none { "TalosWriter\$Companion" in it }, "the writer has no companion")
        assertTrue(klibNames.none { it.startsWith("${WRITES.dots()}/TalosWriter.Companion") }, "the writer has no companion")
    }

    @Test
    fun aWriterOwnsNothingAndOnlyWrites() {
        assertTrue("public abstract interface class $WRITES/TalosWriter {" in jvm, "TalosWriter has no supertype")
        assertEquals(
            setOf("reboot", "reboot\$default", "shutdown", "shutdown\$default", "upgrade-x2RqbK4", "upgrade-x2RqbK4\$default"),
            jvmMembers("$WRITES/TalosWriter"),
        )
        assertEquals(setOf("reboot", "shutdown", "upgrade"), klibMembers("TalosWriter"))
    }

    @Test
    fun theCheckCannotSuspendAndDoesNothingElse() {
        assertEquals(setOf("Companion", "allows"), jvmMembers("$WRITES/SendCheck"))
        assertTrue("public abstract fun allows (L$WRITES/OutgoingWrite;)Z" in jvm.map { it.trim() })
        assertEquals(setOf("getAlways"), jvmMembers("$WRITES/SendCheck\$Companion"))
        assertEquals(setOf("allows", "Companion", "Companion.Always", "Companion.Always.<get-Always>"), klibMembers("SendCheck"))
        assertTrue(jvm.none { "SendCheck" in it && "Continuation" in it }, "SendCheck.allows is not suspend")
        assertTrue(klib.none { "suspend" in it && "allows" in it }, "SendCheck.allows is not suspend")
    }

    @Test
    fun aWriteDescriptionHoldsNothingACheckCouldChange() {
        val getters = jvmBlock("$WRITES/OutgoingWrite").filter { " fun get" in it }
        val types = getters.map { it.substringAfterLast(')') }.toSet()
        assertEquals(
            setOf("Ljava/lang/String;", "Z", "I", "L$WRITES/WriteAction;", "L$CLIENT/RebootMode;", "L$WRITES/ConnectionTrust;"),
            types,
        )
        assertEquals(
            setOf(
                "<init>",
                "getAction",
                "getAttempt",
                "getEndpoint",
                "getForce",
                "getImage",
                "getNode",
                "getRebootMode",
                "getStage",
                "getTrust",
                "toString",
            ),
            jvmMembers("$WRITES/OutgoingWrite"),
        )
        assertEquals(
            setOf("<init>", "equals", "getCaCertificatesSha256", "getKind", "hashCode", "toString"),
            jvmMembers("$WRITES/ConnectionTrust"),
        )
        val trustGetters = jvmBlock("$WRITES/ConnectionTrust").filter { " fun get" in it }.map { it.substringAfterLast(')') }.toSet()
        assertEquals(setOf("Ljava/util/List;", "L$WRITES/TrustKind;"), trustGetters, "an enum and a read-only list of strings")
    }

    @Test
    fun theWriterIsExactlyItsThreeWrites() {
        val committed = javaClass.getResource("/talos-writer-lines.txt")?.readText() ?: fail("talos-writer-lines.txt is missing")
        val expected = committed.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(expected, writerLines(jvm, klib), "the lines of TalosWriter in the dumps")
    }

    @Test
    fun theValueTypesHaveTheirMembersOnly() {
        assertEquals(setOf("DEFAULT", "POWERCYCLE", "getEntries", "valueOf", "values"), jvmMembers("$CLIENT/RebootMode"))
        assertEquals(
            setOf("<init>", "component1", "component2", "copy", "copy\$default", "equals", "getAck", "getActorId", "hashCode", "toString"),
            jvmMembers("$CLIENT/WriteAccepted"),
        )
        assertEquals(setOf("REBOOT", "SHUTDOWN", "UPGRADE", "getEntries", "valueOf", "values"), jvmMembers("$WRITES/WriteAction"))
        assertEquals(emptySet(), jvmMembers("$WRITES/TalosWriteApi"))
        assertEquals(
            setOf("DEFAULT", "POWERCYCLE", "entries", "entries.<get-entries>", "valueOf", "values"),
            klibMembers("RebootMode", CLIENT),
        )
        assertEquals(
            setOf(
                "<init>",
                "ack",
                "ack.<get-ack>",
                "actorId",
                "actorId.<get-actorId>",
                "component1",
                "component2",
                "copy",
                "equals",
                "hashCode",
                "toString",
            ),
            klibMembers("WriteAccepted", CLIENT),
        )
        assertEquals(
            setOf("REBOOT", "SHUTDOWN", "UPGRADE", "entries", "entries.<get-entries>", "valueOf", "values"),
            klibMembers("WriteAction"),
        )
        assertEquals(setOf("<init>"), klibMembers("TalosWriteApi"))
        assertEquals(setOf("CUSTOM_CA", "UNKNOWN", "getEntries", "valueOf", "values"), jvmMembers("$WRITES/TrustKind"))
        assertEquals(setOf("CUSTOM_CA", "UNKNOWN", "entries", "entries.<get-entries>", "valueOf", "values"), klibMembers("TrustKind"))
    }

    @Test
    fun theArtifactDependsOnTheStandardLibraryOnly() {
        val declared = System.getProperty("taloskmp.writes.mainDependencies") ?: fail("taloskmp.writes.mainDependencies is not set")
        val foreign = declared.split(',').filter { it.isNotBlank() }.filterNot {
            it.substringAfter('=') ==
                "org.jetbrains.kotlin:kotlin-stdlib"
        }
        assertTrue(foreign.isEmpty(), "talos-kmp-writes declares main dependencies: $foreign")
    }

    /** Each rule above sees what it is meant to see: signatures planted into the real dumps. */
    @Test
    fun theRulesSeeWhatTheyGuardAgainst() {
        val connect = "\tpublic abstract fun connect (L$CLIENT/TalosEndpoint;Ljava/lang/String;)L$WRITES/TalosWriter;"
        assertEquals(setOf("$CLIENT/TalosEndpoint"), foreignTypes(jvm + connect))
        assertEquals(listOf(connect), writerMakers(jvm + connect, klib))
        val keyManager = "public final class $WRITES/Session : javax/net/ssl/X509KeyManager {"
        assertEquals(setOf("javax/net/ssl/X509KeyManager"), foreignTypes(jvm + keyManager))
        val context = "    abstract fun connect(io.github.johnnycube.taloskmp.config/TalosContext): kotlin/Unit"
        assertEquals(setOf("io/github/johnnycube/taloskmp/config/TalosContext"), foreignTypes(klib + context))
        val wrapped = listOf(
            "    final fun writers(): kotlin.collections/List<${WRITES.dots()}/TalosWriter>",
            "    final val maybe: ${WRITES.dots()}/TalosWriter?",
            "    final fun later(): kotlin/Function0<${WRITES.dots()}/TalosWriter>",
        )
        assertEquals(wrapped, writerMakers(jvm, klib + wrapped))
        val nullable = "\tpublic final fun maybe ()L$WRITES/TalosWriter;"
        assertEquals(listOf(nullable), writerMakers(jvm + nullable, klib))

        // A credential overload inside the writer (the kube-kmp re-review's t6), on the JVM and in the klib.
        val header = "public abstract interface class $WRITES/TalosWriter {"
        val overload = "\tpublic abstract fun reboot " +
            "(Ljava/lang/String;Ljava/lang/String;ILkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        val planted = writerLines(plant(jvm, header, overload), klib)
        assertTrue(overload.trim() in planted && planted != writerLines(jvm, klib), "the overload is seen")
        val klibOverload = "    abstract suspend fun reboot(kotlin/String, kotlin/String, kotlin/Int): ${CLIENT.dots()}/WriteAccepted"
        val klibPlanted = writerLines(jvm, plant(klib, "abstract interface ${WRITES.dots()}/TalosWriter {", klibOverload))
        assertTrue(klibOverload.trim() in klibPlanted, "the overload is seen in the klib")

        // A way to a session on a value type (the review's D3).
        val open = "\tpublic final fun open (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;"
        val withOpen = plant(jvm, "public final class $WRITES/WriteAction : java/lang/Enum {", open)
        assertTrue("open" in jvmMembers("$WRITES/WriteAction", withOpen), "the member is seen")
    }

    /** Lines that return or hold a writer: on the JVM by their return type, in the klib by any mention, generics too. */
    private fun writerMakers(jvm: List<String>, klib: List<String>): List<String> {
        val writer = "L$WRITES/TalosWriter;"
        val onJvm = jvm.filter { line ->
            (" fun " in line && writer in line.substringAfterLast(')')) || (" field " in line && line.trimEnd().endsWith(writer))
        }
        val header = "abstract interface ${WRITES.dots()}/TalosWriter {"
        val inKlib = klib.filter { "${WRITES.dots()}/TalosWriter" in it && it.trim() != header }
        return onJvm + inKlib
    }

    private fun foreignTypes(lines: List<String>): Set<String> =
        lines.flatMap { line -> TYPE.findAll(line).map { it.groupValues[1].replace('.', '/') to it.groupValues[2] } }
            .filterNot { (pkg, name) -> allowed(pkg, name) }
            .map { (pkg, name) -> "$pkg/$name" }
            .toSet()

    private fun allowed(pkg: String, name: String): Boolean = when {
        pkg == "kotlin" || pkg.startsWith("kotlin/") -> true
        pkg in setOf("java/lang", "java/lang/annotation") -> true
        pkg == "java/util" -> name == "List"
        pkg == WRITES -> true
        pkg == CLIENT -> name in setOf("RebootMode", "WriteAccepted")
        else -> false
    }

    private fun jvmBlock(name: String, dump: List<String> = jvm): List<String> =
        dump.dropWhile { CLASS_LINE.find(it)?.groupValues?.get(1) != name }.drop(1).takeWhile { it != "}" }.filter { it.isNotBlank() }

    private fun jvmMembers(name: String, dump: List<String> = jvm): Set<String> =
        jvmBlock(name, dump).map { MEMBER.find(it)?.groupValues?.get(1) ?: fail("not a member: $it") }.toSet()

    /** The members of a class in the klib, by their signature below the class; [pkg] in slashes. */
    private fun klibMembers(name: String, pkg: String = WRITES): Set<String> {
        val prefix = "${pkg.dots()}/$name."
        return klibNames.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.toSet()
    }

    /** The JVM blocks of TalosWriter and its DefaultImpls and the klib block of TalosWriter, as in the resource. */
    private fun writerLines(jvm: List<String>, klib: List<String>): List<String> {
        fun block(lines: List<String>, header: String) =
            lines.dropWhile { it != header }.let { rest -> rest.take(rest.indexOf("}") + 1) }.map { it.trim() }
        return block(jvm, "public abstract interface class $WRITES/TalosWriter {") +
            block(jvm, "public final class $WRITES/TalosWriter\$DefaultImpls {") +
            block(klib, "abstract interface ${WRITES.dots()}/TalosWriter {")
    }

    /** [line] put into [dump] right after [header], as a member of that class. */
    private fun plant(dump: List<String>, header: String, line: String): List<String> {
        val at = dump.indexOf(header)
        assertTrue(at >= 0, "no $header")
        return dump.take(at + 1) + line + dump.drop(at + 1)
    }

    private fun String.dots() = replace('/', '.')

    private companion object {
        const val WRITES = "io/github/johnnycube/taloskmp/writes"
        const val CLIENT = "io/github/johnnycube/taloskmp/client"
        val CLASS_LINE = Regex("""^public .*\bclass (\S+)""")
        val MEMBER = Regex("""\b(?:fun|field) (\S+) """)
        val TYPE = Regex("""([a-z][a-z0-9_]*(?:[./][a-z][a-z0-9_]*)*)/([A-Z][A-Za-z0-9_$]*)""")
    }
}
