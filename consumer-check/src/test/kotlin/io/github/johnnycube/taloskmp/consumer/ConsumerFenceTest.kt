package io.github.johnnycube.taloskmp.consumer

import org.jetbrains.kotlin.cli.common.ExitCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the compiler lets a consumer of talos-kmp-client do. A JVM module without talos-kmp-writes cannot write
 * (`MISSING_DEPENDENCY_CLASS`: the classpath is the fence), and one with it cannot write without opting in to
 * TalosWriteApi (`OPT_IN_USAGE_ERROR`: the second wall, and on Kotlin/Native, where talos-kmp-writes is visible
 * transitively, the only one). Each probe is compiled by the Kotlin compiler of the build, in this test's JVM.
 */
class ConsumerFenceTest {
    private val readOnly = consumerClasspath(withWrites = false)
    private val withWrites = consumerClasspath(withWrites = true)

    @Test
    fun theReadOnlyClasspathHasNoWritesArtifact() {
        assertTrue(readOnly.split(java.io.File.pathSeparator).none { "talos-kmp-writes" in it }, readOnly)
        assertTrue(withWrites.split(java.io.File.pathSeparator).any { "talos-kmp-writes" in it }, withWrites)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactReads() {
        assertCompiles(READ, readOnly)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactCannotWriteEvenWithTheOptIn() {
        assertRefused(WRITE, readOnly, "MISSING_DEPENDENCY_CLASS", WRITES_OPT_IN)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactCannotWriteThroughItsOwnProvider() {
        assertRefused(PROVIDER, readOnly, "MISSING_DEPENDENCY_CLASS", WRITES_OPT_IN)
    }

    @Test
    fun aModuleWithTheWritesArtifactCannotWriteWithoutTheOptIn() {
        assertRefused(WRITE, withWrites, "OPT_IN_USAGE_ERROR")
    }

    @Test
    fun aModuleWithTheWritesArtifactAndTheOptInWrites() {
        assertCompiles(WRITE, withWrites, WRITES_OPT_IN)
    }

    @Test
    fun onlyTheLibraryImplementsItsInterfaces() {
        val classes = listOf(
            "class Own(client: TalosClient) : TalosClient by client",
            "interface Wider : TalosClient",
            "class Own : TalosWriterProvider { override fun writer(check: SendCheck): TalosWriter = error(\"none\") }",
            "class Own(writer: TalosWriter) : TalosWriter by writer",
            "val own = object : TalosWriterProvider { override fun writer(check: SendCheck): TalosWriter = error(\"none\") }",
        )
        for (own in classes) {
            val source = "$IMPORTS\n$own\n"
            assertRefused(source, withWrites, "OPT_IN_TO_INHERITANCE_ERROR", WRITES_OPT_IN)
            // Whoever takes the consequences may.
            assertCompiles(source, withWrites, WRITES_OPT_IN, *IMPLEMENTS_OPT_IN)
        }
    }

    @Test
    fun theFakeNeedsNoOptInAndNoWritesArtifact() {
        assertCompiles(FAKE, withWrites)
        val readOnlyTests = consumerClasspath("readOnlyTests")
        assertTrue(readOnlyTests.split(java.io.File.pathSeparator).none { "talos-kmp-writes" in it }, readOnlyTests)
        assertCompiles(FAKE, readOnlyTests)
        assertRefused(
            WRITE.replace("client: TalosClient", "client: io.github.johnnycube.taloskmp.testing.FakeTalosClient"),
            withWrites,
            "OPT_IN_USAGE_ERROR",
        )
    }

    /** Doors of 0.4 that 1.0 does not have, and that a later version must not open by accident. */
    @Test
    fun whatLeftTheApiDoesNotCompile() {
        val uses = mapOf(
            "fun w(client: TalosClient) = client.writer()" to "NO_VALUE_FOR_PARAMETER",
            "suspend fun w(writer: TalosWriter) = writer.upgrade(\"n1\", \"image\")" to "UNRESOLVED_REFERENCE",
            "val action = WriteAction.UPGRADE" to "UNRESOLVED_REFERENCE",
            "val mode = io.github.johnnycube.taloskmp.client.RebootMode.DEFAULT" to "UNRESOLVED_REFERENCE",
            "fun c(load: LoadAverage) = load.copy(load1 = 1.0)" to "UNRESOLVED_REFERENCE",
            "fun c(load: LoadAverage): Double { val (one) = load; return one }" to "COMPONENT_FUNCTION_MISSING",
            "val type = GrpcTalosClient::class" to "INVISIBLE_REFERENCE",
            "class Own : TalosException.Unavailable(\"x\")" to "OPT_IN_TO_INHERITANCE_ERROR",
            "const val MAX = LogLimits.DEFAULT_MAX_LINE_BYTES" to "CONST_VAL_WITH_NON_CONST_INITIALIZER",
        )
        for ((use, diagnostic) in uses) assertRefused("$IMPORTS\n$use\n", withWrites, diagnostic, WRITES_OPT_IN)
    }

    private fun assertCompiles(source: String, classpath: String, vararg options: String) {
        val (code, output) = compileAsConsumer(source, classpath, *options)
        assertEquals(ExitCode.OK, code, output)
    }

    private fun assertRefused(source: String, classpath: String, diagnostic: String, vararg options: String) {
        val (code, output) = compileAsConsumer(source, classpath, *options)
        assertEquals(ExitCode.COMPILATION_ERROR, code, output)
        assertTrue("[$diagnostic]" in output, "expected $diagnostic in:\n$output")
    }

    private companion object {
        val IMPORTS = """
            package probe

            import io.github.johnnycube.taloskmp.client.*
            import io.github.johnnycube.taloskmp.writes.*
        """.trimIndent()

        val IMPLEMENTS_OPT_IN = arrayOf(
            "-opt-in=io.github.johnnycube.taloskmp.client.TalosClientImplementation",
            "-opt-in=io.github.johnnycube.taloskmp.writes.TalosWriterImplementation",
        )

        val FAKE = """
            package probe

            import io.github.johnnycube.taloskmp.client.TalosClient
            import io.github.johnnycube.taloskmp.testing.FakeTalosClient

            class Fake : FakeTalosClient() {
                override suspend fun hostname(node: String?): String = "cp-1"
            }

            suspend fun read(): String {
                val client: TalosClient = Fake()
                return client.hostname("n1").also { client.close() }
            }
        """.trimIndent()

        val READ = """
            package probe

            import io.github.johnnycube.taloskmp.client.TalosClient

            suspend fun read(client: TalosClient): String = client.version("n1").tag
        """.trimIndent()

        val WRITE = """
            package probe

            import io.github.johnnycube.taloskmp.client.TalosClient
            import io.github.johnnycube.taloskmp.client.writer

            suspend fun write(client: TalosClient): String = client.writer { true }.reboot("n1").actorId
        """.trimIndent()

        val PROVIDER = """
            package probe

            import io.github.johnnycube.taloskmp.client.TalosClient
            import io.github.johnnycube.taloskmp.client.TalosWriterProvider

            suspend fun write(client: TalosClient): String = (client as TalosWriterProvider).writer { true }.reboot("n1").actorId
        """.trimIndent()
    }
}
