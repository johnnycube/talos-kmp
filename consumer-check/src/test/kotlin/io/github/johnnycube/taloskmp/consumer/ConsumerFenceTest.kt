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
