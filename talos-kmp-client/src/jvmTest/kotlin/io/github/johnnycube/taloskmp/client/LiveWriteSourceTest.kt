package io.github.johnnycube.taloskmp.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Holds every later test behind the guards: a test that reaches a real cluster or machine gets a writer from
 * [LiveWriters] or not at all, and no other test reaches one. It scans the names in every Kotlin and Java source of the
 * repository, with comments and the text of strings left out and the code in string templates kept.
 *
 * - Only the two live tests read the environment, where a path to a talosconfig comes from.
 * - The test sources that name what opens a talosconfig or makes a client are listed. Those that connect work against
 *   `FakeApid`, and none of them reads both a talosconfig and a file.
 * - The test sources that name a writer in any form (a call, a reference, an import under another name) are listed. The
 *   live tests name none but [LiveWriters] and the type `TalosWriter`, and nothing of reflection.
 * - [LiveWriters] takes a client's writer in two places; that it asks the guard first is tested in [LiveWritersTest].
 *
 * What names cannot show, so a reviewer must: what a listed test does with the names it may use (a new test method in one
 * could dial a fixed address with a certificate from its own text; a function in one that hands a writer out under a
 * harmless name is seen by nobody); reflection outside the live tests; a system property set to a path; generated code.
 */
class LiveWriteSourceTest {
    @Test
    fun `no test gets a writer to a real machine past a guard`() {
        assertEquals(emptyList(), problems(sources))
    }

    @Test
    fun `the scan sees each way around it`() {
        val anchor = "    /** Copies bytes between this computer"
        fun live(test: String) = changed(VM_TEST, anchor, "    @Test\n    fun gPast() = runBlocking<Unit> { $test }\n\n$anchor")
        fun added(name: String, text: String) = sources + ("$CLIENT_TESTS$name" to "package io.github.johnnycube.taloskmp.client\n$text")
        val ways = mapOf(
            "a writer through with" to live("with(client(port).first) { writer { true } }.reboot(VmWriteGuard.NODE)"),
            "a plain second writer" to live("client(port).first.writer { true }.reboot(VmWriteGuard.NODE)"),
            "a second VmWriter with a made-up process" to live(
                "val (talos, e) = client(port); VmWriter({ \"\" }, { VmFacts.read(talos, context, e, 1) }, { emptyList() }, talos::writer).reboot()",
            ),
            "a reference" to live("val w = TalosClient::writer"),
            "a name in backticks" to live("client(port).first.`writer` { true }"),
            "a writer inside a string" to live("println(\"\${client(port).first.writer { true }.shutdown(VmWriteGuard.NODE)}\")"),
            "an import under another name" to
                changed(
                    VM_TEST,
                    "import java.io.File\n",
                    "import io.github.johnnycube.taloskmp.client.writer as send\nimport java.io.File\n",
                ),
            "reflection" to live("Class.forName(\"x\").methods"),
            "the docker test asks for a writer itself" to
                changed(DOCKER_TEST, "val docker = LiveWriters.docker(talos)", "val docker = talos.writer { true }"),
            "a new test with a fixed path" to added(
                "PastTest.kt",
                "suspend fun go() = TalosClients.fromContext(Talosconfig.parse(File(\"/x\").readText()).context()).writer { true }.reboot(\"x\")",
            ),
            "a new test that names the client under another name" to
                added("PastTest.kt", "import io.github.johnnycube.taloskmp.client.TalosClients as C\nval c = C.create(e, ca, id)"),
            "a helper that hands a writer out" to added("Helper.kt", "fun TalosClient.w() = writer { true }"),
            "a helper that reads the environment" to added("Helper.kt", "import java.lang.System.getenv as e\nval path = e(\"X\")"),
            "the environment read in a main source" to
                sources + ("talos-kmp-testing/src/commonMain/kotlin/Env.kt" to "val path = System.getenv(\"X\")"),
            "a test against the fake that opens a talosconfig" to
                changed(
                    "${CLIENT_TESTS}UrlEndpointTest.kt",
                    "class UrlEndpointTest",
                    "val t = java.io.File(\"/x\").readText()\n\nclass UrlEndpointTest",
                ),
            "a listed test without the fake" to
                sources + ("${CLIENT_TESTS}ThreadNamesTest.kt" to "val c = TalosClients.create(e, ca, id)"),
            "a third writer of the guarded place" to
                changed(
                    GUARDED,
                    "    suspend fun docker(",
                    "    fun raw(talos: TalosClient) = talos.writer { true }\n\n    suspend fun docker(",
                ),
            "a test in Java" to
                sources + ("talos-kmp-client/src/jvmTest/java/Past.java" to "class Past { Object c = WriterKt.writer(null, null); }"),
        )
        for ((way, changed) in ways) assertTrue(problems(changed).isNotEmpty(), way)
        // What only talks about a writer is none.
        assertEquals(emptyList(), problems(changed(VM_TEST, anchor, "    // talos.writer { true }\n    val x = \"writer\"\n\n$anchor")))
    }

    private val sources: Map<String, String> by lazy {
        val root = File(System.getProperty("taloskmp.rootDir"))
        assertTrue(root.resolve("settings.gradle.kts").isFile, "$root")
        root.walkTopDown().onEnter { it.name != "build" && !it.name.startsWith(".") }
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    }

    private fun changed(path: String, from: String, to: String): Map<String, String> {
        val text = sources.getValue(path)
        assertTrue(from in text, "$path has no $from")
        return sources + (path to text.replace(from, to))
    }

    private fun problems(sources: Map<String, String>): List<String> = buildList {
        val code = sources.mapValues { KotlinSource.code(it.value) }
        val tests = code.filterKeys { path -> Regex("""/src/\w*[tT]est\w*/""").containsMatchIn(path) && path != THIS }
        fun differs(what: String, found: Set<String>, expected: Set<String>) {
            if (found != expected) add("$what: not listed ${found - expected}, listed for nothing ${expected - found}")
        }
        differs("the environment", code.filterValues(ENVIRONMENT::containsMatchIn).keys - THIS, LIVE)
        val connecting = tests.filterValues(CONNECTS::containsMatchIn)
        differs("a client or a talosconfig", connecting.keys, LIVE + CONNECTING + OFFLINE + COMPILED)
        for ((path, text) in connecting - LIVE - OFFLINE - COMPILED) {
            if (!FAKE.containsMatchIn(text)) add("$path works against no FakeApid")
            if (TALOSCONFIG.containsMatchIn(text) && READS_FILES.containsMatchIn(text)) add("$path reads a file and a talosconfig")
        }
        for (path in OFFLINE) if (MAKES_CLIENT.containsMatchIn(code[path].orEmpty())) add("$path makes a client")
        if (Regex("""\b(Test|runBlocking|runTest)\b""").containsMatchIn(code[COMPILED].orEmpty())) add("$COMPILED runs")
        differs("a writer", tests.filterValues(WRITER::containsMatchIn).keys, LIVE + WRITING)
        for (path in LIVE) {
            val names = WRITER.findAll(code[path].orEmpty()).map { it.value }.toSet() - setOf("LiveWriters", "TalosWriter")
            if (names.isNotEmpty()) add("$path names $names")
            if (REFLECTS.containsMatchIn(code[path].orEmpty())) add("$path uses reflection")
        }
        val taken = Regex("""\bwriter\b""").findAll(code[GUARDED].orEmpty()).count()
        // `talos.writer` twice, and the name of VmWriter's parameter.
        if (taken != 3) add("$GUARDED names a writer $taken times, not 3")
    }

    private companion object {
        const val CLIENT_TESTS = "talos-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/taloskmp/client/"
        const val TESTING_TESTS = "talos-kmp-testing/src/jvmTest/kotlin/io/github/johnnycube/taloskmp/testing/"
        const val CONSUMER = "consumer-check/src/test/kotlin/io/github/johnnycube/taloskmp/consumer/"
        const val THIS = "${CLIENT_TESTS}LiveWriteSourceTest.kt"
        const val VM_TEST = "${CLIENT_TESTS}LiveVmWriteTest.kt"
        const val DOCKER_TEST = "${CLIENT_TESTS}LiveTalosTest.kt"
        const val GUARDED = "${CLIENT_TESTS}LiveWriters.kt"
        val LIVE = setOf(VM_TEST, DOCKER_TEST)

        val ENVIRONMENT = Regex("""\bgetenv\b|\benvironment\s*\(|\bProcessEnvironment\b""")
        val MAKES_CLIENT = Regex("""\b(TalosClients|GrpcTalosClient)\b""")
        val TALOSCONFIG = Regex("""\bTalosconfig\b""")
        val CONNECTS = Regex("""\b(TalosClients|GrpcTalosClient|Talosconfig)\b""")
        val FAKE = Regex("""\bFakeApid\b""")
        val READS_FILES = Regex("""\b(Files?|Paths?|FileInputStream|FileReader|RandomAccessFile|read(Text|Bytes|Lines)|getResource\w*)\b""")
        val WRITER = Regex("""\b\w*[wW]riter\w*\b""")
        val REFLECTS = Regex("""\b(reflect|forName|getMethods?|getDeclaredMethods?|methods|declaredMethods|MethodHandles?)\b""")

        /** Against `FakeApid`. */
        val CONNECTING = setOf(
            "${CLIENT_TESTS}AnswersTest.kt",
            "${CLIENT_TESTS}CallerThreadTest.kt",
            "${CLIENT_TESTS}ClientClosedTest.kt",
            "${CLIENT_TESTS}ClientSettingsTest.kt",
            "${CLIENT_TESTS}KeyBytesTest.kt",
            "${CLIENT_TESTS}LiveWritersTest.kt",
            "${CLIENT_TESTS}PathGuardTest.kt",
            "${CLIENT_TESTS}ReadEntriesTest.kt",
            "${CLIENT_TESTS}ServerNameTest.kt",
            "${CLIENT_TESTS}SystemProxyTest.kt",
            "${CLIENT_TESTS}TalosClientTest.kt",
            "${CLIENT_TESTS}TalosLogStreamTest.kt",
            "${CLIENT_TESTS}TalosResourcesTest.kt",
            "${CLIENT_TESTS}TalosTlsVersionTest.kt",
            "${CLIENT_TESTS}TalosWriteCheckTest.kt",
            "${CLIENT_TESTS}TalosWriteTest.kt",
            "${CLIENT_TESTS}ThreadNamesTest.kt",
            "${CLIENT_TESTS}UrlEndpointTest.kt",
            "${CLIENT_TESTS}WriteTrustTest.kt",
            "${TESTING_TESTS}GrpcWriterContractTest.kt",
        )

        /** Parse a talosconfig of their own text, and make no client. */
        val OFFLINE = setOf(
            "${CLIENT_TESTS}PublicModelsTest.kt",
            "talos-kmp-config/src/commonTest/kotlin/io/github/johnnycube/taloskmp/config/TalosconfigTest.kt",
        )

        /** Uses every public declaration so that it compiles; nothing runs it. */
        const val COMPILED = "${CONSUMER}PublicApi.kt"

        /** Against `FakeApid` or a fake client, the fakes themselves, the scans of the API, and the guarded writers. */
        val WRITING = setOf(
            "${CLIENT_TESTS}AnswersTest.kt",
            "${CLIENT_TESTS}ClientClosedTest.kt",
            "${CLIENT_TESTS}ClientWritesApiTest.kt",
            "${CLIENT_TESTS}LiveWriters.kt",
            "${CLIENT_TESTS}LiveWritersTest.kt",
            "${CLIENT_TESTS}PathGuardTest.kt",
            "${CLIENT_TESTS}ReadEntriesTest.kt",
            "${CLIENT_TESTS}ServerNameTest.kt",
            "${CLIENT_TESTS}TalosClientTest.kt",
            "${CLIENT_TESTS}TalosResourcesTest.kt",
            "${CLIENT_TESTS}TalosTlsVersionTest.kt",
            "${CLIENT_TESTS}TalosWriteCheckTest.kt",
            "${CLIENT_TESTS}TalosWriteTest.kt",
            "${CLIENT_TESTS}VmWriteGuard.kt",
            "${CLIENT_TESTS}VmWriteGuardTest.kt",
            "${CLIENT_TESTS}WriteTrustTest.kt",
            "${TESTING_TESTS}FakeTalosClientTest.kt",
            "${TESTING_TESTS}FakeWriterContractTest.kt",
            "${TESTING_TESTS}GrpcWriterContractTest.kt",
            "${TESTING_TESTS}TalosWriterContract.kt",
            "${CONSUMER}PublicApi.kt",
            "talos-kmp-client/src/apidTestSupport/kotlin/io/github/johnnycube/taloskmp/client/TestPki.kt",
            "talos-kmp-writes/src/commonTest/kotlin/io/github/johnnycube/taloskmp/writes/TalosWriterTest.kt",
            "talos-kmp-writes/src/jvmTest/kotlin/io/github/johnnycube/taloskmp/writes/WritesArtifactTest.kt",
        )
    }
}
