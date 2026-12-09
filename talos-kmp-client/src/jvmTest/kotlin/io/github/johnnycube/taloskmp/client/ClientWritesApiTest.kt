package io.github.johnnycube.taloskmp.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Nothing in the client's public API writes but the writer. The committed ABI dumps, which checkKotlinAbi ties to the
 * compiled code, list every public entry; `api/public-api.txt` classifies each:
 * - `GATED`: it returns a type of talos-kmp-writes: the writer entries. A module without talos-kmp-writes cannot use
 *   what it returns, so it cannot write through it.
 * - `INERT`: decided from the dump alone: not `suspend` and no client or channel type (TalosClient, GrpcTalosClient,
 *   TalosTransport, Wire's GrpcClient, OkHttp) as a parameter or receiver. Value types, constants, factories. A class
 *   all of whose entries are INERT is listed once, as a class, but for a file facade, an object and a companion, whose
 *   entries are listed one by one.
 * - `READ`: every other entry. ReadEntriesTest calls each one against FakeApid and allows only read methods.
 *
 * The test fails on an entry the file does not list or lists otherwise, a type of talos-kmp-writes in a parameter of
 * an entry that is not GATED (a defaulted parameter of such a type would let a module without talos-kmp-writes call
 * it), a public class with a supertype from talos-kmp-writes, and an entry that only the klib dump has (a
 * platform-only declaration, out of reach of the JVM-run behaviour test) unless it is INERT. And the main code opts in
 * to TalosWriteApi only where the writer is built, so a new file that writes does not compile, or shows here.
 */
class ClientWritesApiTest {
    private val apiDir = File(System.getProperty("taloskmp.client.apiDir") ?: fail("taloskmp.client.apiDir is not set"))
    private val jvm = apiDir.resolve("talos-kmp-client.api").readLines()
    private val klib = apiDir.resolve("talos-kmp-client.klib.api").readLines()
    private val listed = apiDir.resolve("public-api.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    @Test
    fun everyPublicEntryIsListedAsTheDumpSaysItIs() {
        val expected = classify(jvm)
        if (expected != listed) {
            val out = File(System.getProperty("taloskmp.client.buildDir") ?: fail("taloskmp.client.buildDir is not set"))
                .resolve("public-api.expected.txt")
            out.parentFile.mkdirs()
            out.writeText(expected.joinToString("\n", postfix = "\n"))
            val missing = expected - listed.toSet()
            val stale = listed - expected.toSet()
            fail(
                "api/public-api.txt differs from the dump (the dump's classification is in $out).\n" +
                    "not listed so: $missing\nlisted but not so: $stale",
            )
        }
    }

    @Test
    fun noWritesTypeOutsideTheGatedEntriesAndNoWritesSupertype() {
        assertEquals(emptyList(), violations(jvm, klib))
    }

    @Test
    fun theMainCodeOptsInOnlyWhereTheWriterIsBuilt() {
        val sources = File(System.getProperty("taloskmp.client.srcDir") ?: fail("taloskmp.client.srcDir is not set"))
        val mentions = sources.walk()
            .filter { it.isFile && it.extension == "kt" && !it.parentFile.path.contains("Test${File.separator}") }
            .filterNot { it.invariantSeparatorsPath.contains("Test/kotlin/") }
            .flatMap { file ->
                file.readLines().filter { "TalosWriteApi" in it && !it.trimStart().startsWith("*") }.map { "${file.name}: ${it.trim()}" }
            }
            .toList()
        assertEquals(OPT_INS, mentions.sorted(), "the mentions of TalosWriteApi in the client's main code")
    }

    @Test
    fun theRulesSeeWhatTheyGuardAgainst() {
        val reads = "public abstract interface class $CLIENT/TalosClient : java/lang/AutoCloseable {"
        // A read with a defaulted, and one with a nullable, check parameter: the JVM descriptor is the same.
        val defaulted = "\tpublic static synthetic fun version\$default " +
            "(L$CLIENT/TalosClient;Ljava/lang/String;L$WRITES/SendCheck;ILjava/lang/Object;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, defaulted), klib).size)
        // A client entry that takes a reboot mode.
        val mode = "\tpublic abstract fun restart " +
            "(Ljava/lang/String;L$CLIENT/RebootMode;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, mode), klib).size)
        // A client class with a writes supertype, on the JVM and in the klib.
        val subtype = "public final class $CLIENT/Both : $CLIENT/TalosClient, $WRITES/TalosWriter {"
        assertEquals(1, violations(jvm + subtype + "}", klib).size)
        val klibSubtype =
            "abstract interface $CLIENT_DOTS/Both : $CLIENT_DOTS/TalosClient, $WRITES_DOTS/TalosWriter { // $CLIENT_DOTS/Both|null[0]"
        assertEquals(1, violations(jvm, klib + klibSubtype + "}").size)
        // A klib read with a defaulted check parameter, and one with a nullable check.
        for (type in listOf("$WRITES_DOTS/SendCheck = ...", "$WRITES_DOTS/SendCheck? = ...")) {
            val line = "    abstract suspend fun version(kotlin/String, $type): kotlin/String" +
                " // $CLIENT_DOTS/TalosClient.version|version(){}[0]"
            assertEquals(1, violations(jvm, plant(klib, KLIB_READS, line)).size, line)
        }

        // A write that looks like a read (the review's T17): it is READ, and must be listed as one.
        val t17 = "\tpublic static final fun restartService (L$CLIENT/TalosClient;Ljava/lang/String;" +
            "Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        val withT17 = jvm + "public final class $CLIENT/RestartKt {" + t17 + "}"
        assertTrue(
            "READ   RestartKt.restartService (L$CLIENT/TalosClient;Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" in
                classify(withT17),
        )
        // An inline one is in the dump as well, with the same descriptor.
        // A suspend function filed as INERT, and a function taking a transport.
        val facade = "public final class $CLIENT/HelpersKt {"
        val suspending = "\tpublic static final fun quick (Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue(
            "READ   HelpersKt.quick (Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" in
                classify(jvm + facade + suspending + "}"),
        )
        val raw = "\tpublic static final fun raw (L$CLIENT/TalosTransport;)Ljava/lang/String;"
        assertTrue("READ   HelpersKt.raw (L$CLIENT/TalosTransport;)Ljava/lang/String;" in classify(jvm + facade + raw + "}"))
        // A value type that gains a member taking the client is no longer INERT as a whole.
        val member = "\tpublic final fun refresh (L$CLIENT/TalosClient;)V"
        val version = "public final class $CLIENT/TalosVersion {"
        assertTrue("INERT  class TalosVersion" !in classify(plant(jvm, version, member)))

        // A platform-only entry that is not INERT.
        val native =
            "final suspend fun ($CLIENT_DOTS/TalosClient).$CLIENT_DOTS/nativeOnly(): kotlin/String" +
                " // io.github.johnnycube.taloskmp.client/nativeOnly|nativeOnly@io.github.johnnycube.taloskmp.client.TalosClient(){}[0]"
        assertEquals(1, violations(jvm, klib + native).size)
    }

    /** The classification of every public entry of [jvm], one line each, in dump order. */
    private fun classify(jvm: List<String>): List<String> = jvmClasses(jvm).flatMap { cls ->
        val entries = cls.members.map { it to classOf(cls, it) }
        val wholeClass = !cls.name.endsWith("Kt") && !cls.name.endsWith("\$Companion") &&
            cls.members.none { it.name == "INSTANCE" } && entries.all { it.second == INERT }
        if (wholeClass) {
            listOf("$INERT  class ${cls.name.short()}")
        } else {
            entries.map { (member, kind) -> "${kind.padEnd(5)}  ${cls.name.short()}.${member.name} ${member.descriptor}" }
        }
    }

    private fun classOf(cls: JvmClass, member: JvmMember): String {
        val params = member.params
        return when {
            WRITES_JVM.containsMatchIn(member.returns) -> GATED
            CONTINUATION in params -> READ
            CHANNEL_JVM.containsMatchIn(params) -> READ
            !member.static && cls.name in CLIENT_CLASSES -> READ
            else -> INERT
        }
    }

    /** Every line of the dumps that breaks a rule. */
    private fun violations(jvm: List<String>, klib: List<String>): List<String> {
        val found = mutableListOf<String>()
        for (cls in jvmClasses(jvm)) {
            if (WRITES_JVM.containsMatchIn(cls.header)) found += cls.header
            for (member in cls.members) {
                if (WRITES_JVM.containsMatchIn(member.params) && !WRITES_JVM.containsMatchIn(member.returns)) found += member.line
            }
        }
        val jvmNames = jvmClasses(jvm).associate {
            it.name.replace('/', '.').replace('$', '.') to
                it.members.map { m -> m.name.substringBefore('-') }.toSet()
        }
        for ((_, line) in klibEntries(klib)) {
            if (KLIB_CLASS.containsMatchIn(line.substringBefore(" // ")) && !line.startsWith(" ")) {
                if (WRITES_KLIB.containsMatchIn(line)) found += line
                continue
            }
            if (WRITES_KLIB.containsMatchIn(line) && !klibReturnsWrites(line)) found += line
            if (!hasJvmCounterpart(line, jvmNames) && !klibInert(line)) found += line
        }
        return found
    }

    private fun klibReturnsWrites(line: String): Boolean {
        val declaration = line.substringBefore(" // ")
        val returns = declaration.substringAfterLast("): ", "")
        val receiver = Regex("""\bfun (?:<[^>]*> )?\(([^)]*)\)\.""").find(declaration)?.groupValues?.get(1).orEmpty()
        return WRITES_KLIB.containsMatchIn(returns) || WRITES_KLIB.containsMatchIn(receiver)
    }

    /** Not `suspend`, no client or channel type, and not a member of a client class, by the klib line's signature. */
    private fun klibInert(line: String): Boolean {
        val declaration = line.substringBefore(" // ")
        val owner = line.substringAfter(" // ", "").substringBefore('|').substringBeforeLast('.', "")
        return " suspend " !in " $declaration" && !CHANNEL_KLIB.containsMatchIn(declaration) &&
            CLIENT_CLASSES.none { owner == it.substringBeforeLast('/').replace('/', '.') + "/" + it.substringAfterLast('/') }
    }

    /** Whether the JVM dump has the entry of this klib line: its class and a member of its name, or its getter. */
    private fun hasJvmCounterpart(line: String, jvmNames: Map<String, Set<String>>): Boolean {
        val signature = line.substringAfter(" // ", "").substringBefore('|')
        if (signature.isEmpty()) return true
        val pkg = signature.substringBefore('/').replace('/', '.')
        val local = signature.substringAfter('/')
        val path = "$pkg.$local"
        if (path in jvmNames) return true
        fun accessors(name: String) = setOf(name, "get${name.replaceFirstChar(Char::uppercase)}")
        if ('.' !in local) {
            // A top-level declaration: a member of a file facade of its package.
            return jvmNames.filterKeys { it.startsWith("$pkg.") && it.endsWith("Kt") }.values.any { names ->
                names.any {
                    it in
                        accessors(local)
                }
            }
        }
        val cls = jvmNames.keys.filter { path.startsWith("$it.") }.maxByOrNull { it.length } ?: return false
        val name = path.removePrefix("$cls.").substringBefore('.')
        return jvmNames.getValue(cls).any { it in accessors(name) }
    }

    private class JvmClass(val name: String, val header: String, val members: List<JvmMember>)

    private class JvmMember(val line: String, val name: String, val descriptor: String, val static: Boolean) {
        val params: String get() = if (descriptor.startsWith("(")) descriptor.substringAfter('(').substringBeforeLast(')') else ""
        val returns: String get() = if (descriptor.startsWith("(")) descriptor.substringAfterLast(')') else descriptor
    }

    private fun jvmClasses(jvm: List<String>): List<JvmClass> {
        val classes = mutableListOf<JvmClass>()
        var header: String? = null
        var members = mutableListOf<JvmMember>()
        for (line in jvm) {
            when {
                JVM_CLASS.containsMatchIn(line) -> {
                    header = line
                    members = mutableListOf()
                }
                line == "}" && header != null -> {
                    classes += JvmClass(JVM_CLASS.find(header)!!.groupValues[1], header, members)
                    header = null
                }
                header != null && line.isNotBlank() -> {
                    val match = JVM_MEMBER.find(line) ?: fail("not a member: $line")
                    members += JvmMember(line, match.groupValues[2], match.groupValues[3], "static" in match.groupValues[1].split(' '))
                }
            }
        }
        return classes
    }

    /** The declaration lines of the klib dump with the class they are in, `""` at the top level. */
    private fun klibEntries(klib: List<String>): List<Pair<String, String>> {
        var owner = ""
        return klib.filterNot { it.startsWith("//") || it.isBlank() }.mapNotNull { line ->
            when {
                line == "}" -> null.also { owner = "" }
                !line.startsWith(" ") && KLIB_CLASS.containsMatchIn(line.substringBefore(" // ")) ->
                    (owner to line).also { owner = KLIB_CLASS.find(line.substringBefore(" // "))!!.groupValues[1].replace('/', '.') }
                else -> owner to line
            }
        }
    }

    private fun plant(dump: List<String>, header: String, line: String): List<String> {
        val at = dump.indexOfFirst { it == header || it.startsWith(header) }
        assertTrue(at >= 0, "no $header")
        return dump.take(at + 1) + line + dump.drop(at + 1)
    }

    private fun String.short() = removePrefix("$CLIENT/")

    private companion object {
        const val CLIENT = "io/github/johnnycube/taloskmp/client"
        const val WRITES = "io/github/johnnycube/taloskmp/writes"
        const val CLIENT_DOTS = "io.github.johnnycube.taloskmp.client"
        const val WRITES_DOTS = "io.github.johnnycube.taloskmp.writes"
        const val GATED = "GATED"
        const val INERT = "INERT"
        const val READ = "READ"
        const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
        const val KLIB_READS = "abstract interface $CLIENT_DOTS/TalosClient "

        /** The client's classes whose instance members reach the network. */
        val CLIENT_CLASSES = setOf("$CLIENT/TalosClient", "$CLIENT/GrpcTalosClient", "$CLIENT/TalosTransport")

        /** The only mentions of TalosWriteApi in the client's main code: the writer entries and the writer. */
        val OPT_INS = listOf(
            "GrpcTalosClient.kt: @OptIn(TalosWriteApi::class)",
            "GrpcTalosClient.kt: @OptIn(TalosWriteApi::class)",
            "GrpcTalosClient.kt: import io.github.johnnycube.taloskmp.writes.TalosWriteApi",
            "Writer.kt: @TalosWriteApi",
            "Writer.kt: @TalosWriteApi",
            "Writer.kt: import io.github.johnnycube.taloskmp.writes.TalosWriteApi",
        ).sorted()

        /** A writes type in a JVM signature: the writes package, or the two value types it keeps in the client package. */
        val WRITES_JVM = Regex("$WRITES/|$CLIENT/(RebootMode|WriteAccepted)\\b")
        val WRITES_KLIB =
            Regex("""io\.github\.johnnycube\.taloskmp\.writes/|io\.github\.johnnycube\.taloskmp\.client/(RebootMode|WriteAccepted)\b""")

        /** A client or channel type in a JVM signature. */
        val CHANNEL_JVM = Regex("L$CLIENT/(TalosClient|GrpcTalosClient|TalosTransport);|Lcom/squareup/wire/GrpcClient;|Lokhttp3/")
        val CHANNEL_KLIB =
            Regex(
                """io\.github\.johnnycube\.taloskmp\.client/(TalosClient|GrpcTalosClient|TalosTransport)\b|""" +
                    """com\.squareup\.wire/GrpcClient\b|okhttp3""",
            )
        val JVM_CLASS = Regex("""^public .*\bclass (\S+)""")
        val JVM_MEMBER = Regex("""^\t((?:public|protected)(?: \S+)*?) (?:fun|field) (\S+) (.*)$""")
        val KLIB_CLASS = Regex("""\b(?:class|interface|object) (\S+).*\{$""")
    }
}
