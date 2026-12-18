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
    fun theTransportLayerIsNotPartOfTheApi() {
        // Wire's, OkHttp's and Bouncy Castle's types are how the client works, not what it offers: an update of one of
        // them must not be a change of this API. The generated protocol types are outside its promise altogether.
        assertEquals(emptyList(), transportTypes(jvm + klib))
        assertEquals(1, transportTypes(jvm + "\tpublic final fun raw ()Lcom/squareup/wire/GrpcClient;").size)
        assertEquals(1, transportTypes(klib + "    final fun status(): cosi.resource/Resource // x|x(){}[0]").size)
    }

    private fun transportTypes(dump: List<String>): List<String> =
        dump.filterNot { it.startsWith("//") }.filter { TRANSPORT_TYPES.containsMatchIn(it) }

    @Test
    fun theMainCodeUsesNoInternalClassOfAnotherLibrary() {
        // An app may bring a newer OkHttp, Wire or Okio than this build has: what they call internal may be gone there, and
        // only a call at run time would show it.
        val found = sources.flatMap { (name, text) -> text.lines().filter(OTHERS_INTERNAL::containsMatchIn).map { "$name: ${it.trim()}" } }
        assertEquals(emptyList(), found)
        assertTrue(OTHERS_INTERNAL.containsMatchIn("import okhttp3.internal.tls.OkHostnameVerifier"))
    }

    /** The client's main sources, by file name, and its build file. */
    private val sources: Map<String, String> = File(
        System.getProperty("taloskmp.client.srcDir") ?: fail("taloskmp.client.srcDir is not set"),
    )
        .walk()
        .filter { it.isFile && it.extension == "kt" && it.invariantSeparatorsPath.contains("Main/kotlin/") }
        .associate { it.name to it.readText() }
    private val buildFile: String =
        File(System.getProperty("taloskmp.client.srcDir")!!).resolveSibling("build.gradle.kts").readText()

    @Test
    fun theMainCodeOptsInOnlyWhereTheWriterIsBuilt() {
        val mentions = sources.flatMap { (name, text) ->
            text.lines().filter { "TalosWriteApi" in it && !it.trimStart().startsWith("*") }.map { "$name: ${it.trim()}" }
        }
        assertEquals(OPT_INS, mentions.sorted(), "the mentions of TalosWriteApi in the client's main code")
        val inBuild = buildFile.lines().map { it.trim() }.filter { "TalosWriteApi" in it && !it.startsWith("//") }
        assertEquals(listOf("""languageSettings.optIn("io.github.johnnycube.taloskmp.writes.TalosWriteApi")"""), inBuild)
        assertEquals(emptyList(), BUILD_FORBIDDEN.findAll(buildFile).map { it.value }.toList(), "compiler options in the build file")
    }

    @Test
    fun theMainCodeWritesOnlyInTheWriter() {
        assertEquals(emptyList(), sourceViolations(sources))
    }

    @Test
    fun theSourceRulesSeeWhatTheyGuardAgainst() {
        fun caught(name: String, text: String) = sourceViolations(sources + (name to text)).isNotEmpty()

        fun caughtInClient(code: String): Boolean {
            val client = sources.getValue("GrpcTalosClient.kt")
            val at = client.indexOf("    override fun close() {")
            return sourceViolations(
                sources + ("GrpcTalosClient.kt" to client.substring(0, at) + code + "\n" + client.substring(at)),
            ).isNotEmpty()
        }
        // A blocking function that writes through a client of its own, its opt-in error suppressed.
        val sup = """
            package io.github.johnnycube.taloskmp.client
            import kotlinx.coroutines.runBlocking
            @Suppress("OPT_IN_USAGE_ERROR")
            public fun rebootBlocking(endpoints: List<TalosEndpoint>, ca: String, node: String): String =
                runBlocking { TalosClients.create(endpoints, ca, null).use { it.writer().reboot(node).actorId } }
        """.trimIndent()
        assertTrue(caught("Maintenance.kt", sup))
        assertTrue(caught("Maintenance.kt", sup.replace("@Suppress(\"OPT_IN_USAGE_ERROR\")", "")), "runBlocking alone")
        // The suppression in other spellings: split, through a constant, through an alias, fully qualified, for a file.
        for (suppression in listOf(
            "@Suppress(\"OPT_IN_\" + \"USAGE_ERROR\")",
            "@Suppress(NAME)\nprivate const val NAME = \"OPT_IN_USAGE_ERROR\"",
            "@Quiet(\"OPT_IN_USAGE\")\ntypealias Quiet = Suppress",
            "@kotlin.Suppress(\"OPT_IN_USAGE_ERROR\")",
            "@Suppress(names = [\"DEPRECATION\", \"OPT_IN_USAGE_ERROR\"])",
            "@Suppress(\"INVISIBLE_REFERENCE\")",
        )) {
            assertTrue(
                caught("Quiet.kt", "package io.github.johnnycube.taloskmp.client\n$suppression\npublic fun quiet(): Int = 1"),
                suppression,
            )
        }
        assertTrue(caught("Quiet.kt", "@file:Suppress(\"OPT_IN_USAGE_ERROR\")\npackage io.github.johnnycube.taloskmp.client"))
        // A read overload of GrpcTalosClient that sends Reboot over the raw transport.
        assertTrue(
            caughtInClient(
                "    public suspend fun version(node: String?, fresh: Boolean): String {\n        transports.first().streams.newCall(REBOOT)\n        return \"\"\n    }",
            ),
        )
        assertTrue(
            caughtInClient(
                "    private val raw = GrpcMethod(\"/machine.MachineService/Reboot\", RebootRequest.ADAPTER, RebootResponse.ADAPTER)",
            ),
        )
        assertTrue(caughtInClient("    private fun request() = ShutdownRequest(force = true)"))
        assertTrue(caughtInClient("    private val path = \"/machine.MachineService/Up\" + \"grade\""))
        // A Wire alias, a path built at run time and a raw newCall, in a file of their own, and a read
        // overload that uses them. Each part on its own is caught.
        val fv = """
            package io.github.johnnycube.taloskmp.client
            import com.squareup.wire.GrpcMethod
            import com.squareup.wire.ProtoAdapter
            internal typealias Method<S, R> = GrpcMethod<S, R>
            private val REFRESH: Method<Unit, Unit> =
                Method("/machine.MachineService/" + "toobeR".reversed(), ProtoAdapter.EMPTY, ProtoAdapter.EMPTY)
            internal suspend fun TalosTransport.refresh(metadata: Map<String, String>) {
                val call = streams.newCall(REFRESH)
                call.requestMetadata = metadata
                call.execute(Unit)
            }
        """.trimIndent()
        assertTrue(caught("Refresh.kt", fv))
        for (part in listOf(
            "internal typealias Method<S, R> = com.squareup.wire.GrpcMethod<S, R>",
            "import com.squareup.wire.GrpcClient\ninternal typealias Channel = GrpcClient",
            "import com.squareup.wire.GrpcMethod as Method",
            "internal fun TalosTransport.raw(method: Any) = streams.newStreamingCall(method as Nothing)",
            "internal fun TalosTransport.raw() = calls.newCall(TODO())",
        )) {
            assertTrue(caught("Refresh.kt", "package io.github.johnnycube.taloskmp.client\n$part"), part)
        }
        // FV's logIds(node, fresh) overload names nothing these rules know: ReadEntriesTest finds it as a READ entry
        // without a call, and its Reboot is refused at run time (PathGuardTest).
        assertTrue(caughtInClient("    private fun gate() = WRITE_GATE"), "the write gate outside write")
        // A read overload that builds the Writer itself and writes through write and its gate.
        assertTrue(
            caughtInClient(
                "    public suspend fun logIds(node: String?, fresh: Boolean): List<String> {\n" +
                    "        if (fresh) Writer(SendCheck.Always).reboot(node ?: \"\")\n        return logIds(node)\n    }",
            ),
        )
        assertTrue(caughtInClient("    private fun again(m: GrpcMethod<Unit, Unit>) = transports.first().streams.newCall(m)"))
    }

    /**
     * Where the client's main code breaks a source rule:
     * - a suppression other than the allowed ones (each a plain string literal), or any other mention of `Suppress`
     *   (an alias, an import, a qualified name), or `OPT_IN_` anywhere, also split or through a template;
     * - the write methods (`REBOOT`, `SHUTDOWN`), their request and response types, their method paths and
     *   the write gate anywhere but in GrpcTalosClient's inner class `Writer`, its `write`, the imports of those types,
     *   the two method declarations and the gate's own declarations; the method paths of the two are the only
     *   ones of the main code, also split;
     * - `GrpcMethod` in any form (a type, a type argument, an alias), `newCall`, `newStreamingCall` or `newWebSocket`
     *   anywhere but at their sites today ([TRANSPORT_SITES]): the import, write's parameter and its one `newCall`,
     *   and the two declarations, and those of the wrapper that checks the answers ([WRAPPER_SITES]). The reads go through the generated clients of talos-kmp-protocol;
     * - a `typealias` of a Wire type, or a Wire type imported under another name;
     * - `runBlocking`: the main code never blocks, so no function that is not `suspend` runs a call;
     * - the Writer built anywhere but in `newWriter`. The compiler refuses that too, as the Writer carries the marker.
     *
     * Text rules see what is written, not what runs: a path built at run time passes them. The transports of
     * `TalosClients` refuse such a request (PathGuardTest).
     */
    private fun sourceViolations(sources: Map<String, String>): List<String> {
        val found = mutableListOf<String>()
        for ((name, text) in sources) {
            val code = text.lines().map { line ->
                line.takeUnless { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
                    ?: ""
            }
            val joined = code.joinToString("\n").replace(CONCATENATION, "").replace(TEMPLATE_LITERAL, "$1")
            if ("OPT_IN_" in joined) found += "$name: OPT_IN_"
            for (match in Regex("""\bSuppress\b""").findAll(joined)) {
                val at = match.range.first
                val start = when {
                    joined.startsWith("@file:", at - 6) -> at - 6
                    at >= 1 && joined[at - 1] == '@' -> at - 1
                    else -> -1
                }
                val annotation = if (start < 0) null else SUPPRESS.find(joined, start)?.takeIf { it.range.first == start }
                val allowed = annotation != null && annotation.groupValues[1].split(',').map { it.trim() }.all { it in SUPPRESSIONS }
                if (!allowed) found += "$name: ${joined.substring(maxOf(0, at - 20), minOf(joined.length, match.range.last + 40)).trim()}"
            }
            val paths = WRITE_PATH.findAll(joined).count()
            if (paths != if (name == "GrpcTalosClient.kt") 2 else 0) found += "$name: $paths write method paths"
            val client = name == "GrpcTalosClient.kt"
            val writer = if (client) block(code, "private inner class Writer(") else IntRange.EMPTY
            val write = if (client) block(code, "private suspend fun <S : Any, R : Any> write(") else IntRange.EMPTY
            val wire = Regex("""^import com\.squareup\.wire\.(\w+)""", RegexOption.MULTILINE).findAll(joined).map {
                it.groupValues[1]
            }.toSet()
            for (alias in TYPEALIAS.findAll(joined)) {
                val target = alias.groupValues[1]
                if (target.startsWith("com.squareup.wire.") || target.substringBefore('.') in wire) found += "$name: ${alias.value.trim()}"
            }
            Regex("""^import com\.squareup\.wire\.\S+ as \w+""", RegexOption.MULTILINE).findAll(joined).forEach {
                found +=
                    "$name: ${it.value}"
            }
            code.forEachIndexed { index, line ->
                val bare = line.substringBefore("//")
                val site = "$name: ${bare.trim()}"
                if (WRITE_TOKENS.containsMatchIn(bare) && index !in writer && index !in write &&
                    !(client && WRITE_DECLARATIONS.matches(bare))
                ) {
                    found += "$name:${index + 1}: ${bare.trim()}"
                }
                if (TRANSPORT_TOKENS.containsMatchIn(bare)) {
                    val inWrite = site in WRITE_SITES && index in write
                    val listed = site in WRAPPER_SITES || (site in TRANSPORT_SITES && (site !in WRITE_SITES || inWrite))
                    if (!listed) found += "$name:${index + 1}: ${bare.trim()}"
                }
                if ("runBlocking" in bare) found += "$name:${index + 1}: ${bare.trim()}"
                if (WRITER_CONSTRUCTION.containsMatchIn(bare) && site !in WRITER_SITES) found += "$name:${index + 1}: ${bare.trim()}"
            }
            val sites = code.count { TRANSPORT_TOKENS.containsMatchIn(it.substringBefore("//")) }
            val wanted = when (name) {
                "GrpcTalosClient.kt" -> TRANSPORT_SITES.size
                "Answers.kt" -> WRAPPER_SITES.size
                else -> sites
            }
            if (sites != wanted) found += "$name: $sites sites of the transport, not $wanted"
        }
        return found
    }

    /** The lines of the declaration of GrpcTalosClient that starts with [header], up to its closing brace. */
    private fun block(code: List<String>, header: String): IntRange {
        val start = code.indexOfFirst { header in it }
        assertTrue(start >= 0, "GrpcTalosClient has no $header")
        var depth = 0
        var opened = false
        for (index in start until code.size) {
            val opens = code[index].count { it == '{' }
            depth += opens - code[index].count { it == '}' }
            opened = opened || opens > 0
            if (opened && depth == 0) return start..index
        }
        fail("$header does not end")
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
            "(Ljava/lang/String;L$WRITES/RebootMode;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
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

        // A write that looks like a read: it is READ, and must be listed as one.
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
            "GrpcTalosClient.kt: @TalosWriteApi",
            "GrpcTalosClient.kt: import io.github.johnnycube.taloskmp.writes.TalosWriteApi",
            "Writer.kt: @TalosWriteApi",
            "Writer.kt: @TalosWriteApi",
            "Writer.kt: import io.github.johnnycube.taloskmp.writes.TalosWriteApi",
        ).sorted()

        /** The suppressions the client's main code may have, each as a string literal. */
        val SUPPRESSIONS = setOf("\"DEPRECATION\"")
        val SUPPRESS = Regex("""@(?:file:)?Suppress\(([^)]*)\)""")
        val CONCATENATION = Regex(""""\s*\+\s*"""")
        val TEMPLATE_LITERAL = Regex("""\$\{"([^"]*)"}""")
        val WRITE_TOKENS =
            Regex(
                """\b(REBOOT|SHUTDOWN|UPGRADE)\b|\b(Reboot|Shutdown|Upgrade)(Request|Response)\b|""" +
                    """MachineService/(Reboot|Shutdown|Upgrade)\b|\bWRITE_(GATE|PATHS)\b""",
            )
        val WRITE_PATH = Regex("""MachineService/(Reboot|Shutdown|Upgrade)\b""")

        /**
         * What may name the write methods or the write gate outside the Writer and write: their imports, the two
         * method declarations, the declarations of the gate and its one check in `admits`.
         */
        val WRITE_DECLARATIONS = Regex(
            """import dev\.talos\.api\.machine\.(Reboot|Shutdown)(Request|Response)|""" +
                """private val (REBOOT|SHUTDOWN) = GrpcMethod\("/machine\.MachineService/(Reboot|Shutdown)", """ +
                """(Reboot|Shutdown)Request\.ADAPTER, (Reboot|Shutdown)Response\.ADAPTER\)|""" +
                """private val WRITE_PATHS = setOf\(REBOOT\.path, SHUTDOWN\.path\)|""" +
                """private val WRITE_GATE: String = .*|""" +
                """ +return gate == WRITE_GATE && path in WRITE_PATHS""",
        )

        /** What opens a call on a transport, or describes a method to call. */
        val TRANSPORT_TOKENS = Regex("""\b(GrpcMethod|newCall|newStreamingCall|newWebSocket)\b""")

        /** The only lines of the main code with a [TRANSPORT_TOKENS] token; those of [WRITE_SITES] only inside write. */
        val WRITE_SITES = setOf(
            "GrpcTalosClient.kt: method: GrpcMethod<S, R>,",
            "GrpcTalosClient.kt: val grpcCall = transport.streams.newCall(method)",
        )

        /** The wrapper around Wire's client that checks how an answer is decoded: it passes every call on, and opens none. */
        val WRAPPER_SITES = setOf(
            "Answers.kt: import com.squareup.wire.GrpcMethod",
            "Answers.kt: private fun <S : Any, R : Any> checked(method: GrpcMethod<S, R>) =",
            "Answers.kt: GrpcMethod(method.path, method.requestAdapter, CheckedAdapter(method.responseAdapter))",
            "Answers.kt: override fun <S : Any, R : Any> newCall(method: GrpcMethod<S, R>): GrpcCall<S, R> = CheckedCall(client.newCall(checked(method)))",
            "Answers.kt: override fun <S : Any, R : Any> newStreamingCall(method: GrpcMethod<S, R>) = client.newStreamingCall(checked(method))",
            "Answers.kt: override fun <S : Any, R : Any> newClientStreamingCall(method: GrpcMethod<S, R>) = client.newClientStreamingCall(checked(method))",
            "Answers.kt: override fun <S : Any, R : Any> newServerStreamingCall(method: GrpcMethod<S, R>) = client.newServerStreamingCall(checked(method))",
        )
        val TRANSPORT_SITES = WRITE_SITES + setOf(
            "GrpcTalosClient.kt: import com.squareup.wire.GrpcMethod",
            "GrpcTalosClient.kt: private val REBOOT = GrpcMethod(\"/machine.MachineService/Reboot\", RebootRequest.ADAPTER, RebootResponse.ADAPTER)",
            "GrpcTalosClient.kt: private val SHUTDOWN = GrpcMethod(\"/machine.MachineService/Shutdown\", ShutdownRequest.ADAPTER, ShutdownResponse.ADAPTER)",
        )
        val OTHERS_INTERNAL = Regex("""\b(okhttp3|okio|com\.squareup\.wire|kotlinx\.coroutines)\.internal\b""")
        val WRITER_CONSTRUCTION = Regex("""\bWriter\(""")
        val WRITER_SITES = setOf(
            "GrpcTalosClient.kt: internal fun newWriter(check: SendCheck): TalosWriter = Writer(check)",
            "GrpcTalosClient.kt: private inner class Writer(private val check: SendCheck) : TalosWriter {",
        )
        val TYPEALIAS = Regex("""typealias\s+\w+(?:\s*<[^>=]*>)?\s*=\s*([\w.]+)""")

        /** Compiler options the client's build file must not set for its main code. */
        val BUILD_FORBIDDEN = Regex("""OPT_IN|-opt-in|freeCompilerArgs|-Xsuppress|-Xwarning-level|-Xdont-warn""")

        /** A writes type in a signature: one of the writes package. */
        val WRITES_JVM = Regex("$WRITES/")
        val WRITES_KLIB = Regex("""io\.github\.johnnycube\.taloskmp\.writes/""")

        /** A client or channel type in a JVM signature. */
        val CHANNEL_JVM = Regex("L$CLIENT/(TalosClient|GrpcTalosClient|TalosTransport);|Lcom/squareup/wire/GrpcClient;|Lokhttp3/")
        val CHANNEL_KLIB =
            Regex(
                """io\.github\.johnnycube\.taloskmp\.client/(TalosClient|GrpcTalosClient|TalosTransport)\b|""" +
                    """com\.squareup\.wire/GrpcClient\b|okhttp3""",
            )

        /** Types of the transport layer and of the generated protocol, in either dump. */
        val TRANSPORT_TYPES =
            Regex("com[/.]squareup|okhttp3|okio[/.]|bouncycastle|cosi[/.]resource|dev[/.]talos[/.]api|GrpcTalosClient|TalosTransport")
        val JVM_CLASS = Regex("""^public .*\bclass (\S+)""")
        val JVM_MEMBER = Regex("""^\t((?:public|protected)(?: \S+)*?) (?:fun|field) (\S+) (.*)$""")
        val KLIB_CLASS = Regex("""\b(?:class|interface|object) (\S+).*\{$""")
    }
}
