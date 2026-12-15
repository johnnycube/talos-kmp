package io.github.johnnycube.taloskmp.consumer

import org.jetbrains.kotlin.cli.common.ExitCode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every Kotlin example of README.md compiles as a consumer with talos-kmp-writes and the opt-in would compile it. An
 * example is the body of a function; what it leaves open (`talos`, `node`, `confirmed`, ...) comes from [PRELUDE] and
 * the function's parameters. An excerpt of a build file is left out: its first line says what it is.
 */
class ReadmeExamplesTest {
    private val readme = File(System.getProperty("taloskmp.consumer.readme") ?: fail("taloskmp.consumer.readme is not set")).readText()

    private val examples: List<String> =
        FENCED.findAll(readme).map { it.groupValues[2].trimIndent() }.filterNot { it.startsWith("// build.gradle.kts") }.toList()

    @Test
    fun theExamplesCompile() {
        assertTrue(examples.size >= 6, "the README has its examples: ${examples.size}")
        examples.forEachIndexed { index, example ->
            val (code, output) = compileAsConsumer(source(example), consumerClasspath(withWrites = true), WRITES_OPT_IN)
            assertEquals(ExitCode.OK, code, "example ${index + 1} of README.md:\n$example\n$output")
        }
    }

    @Test
    fun anExampleThatDoesNotCompileIsFound() {
        val (code, output) = compileAsConsumer(source("talos.restart(node)"), consumerClasspath(withWrites = true), WRITES_OPT_IN)
        assertEquals(ExitCode.COMPILATION_ERROR, code, output)
    }

    private fun source(example: String) = "$PRELUDE\nprivate suspend fun example($PARAMETERS) {\n$example\n}\n"

    private companion object {
        val FENCED = Regex("""^( *)```kotlin\n(.*?)^\1```$""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

        const val PARAMETERS = "talos: TalosClient, node: String, confirmed: Confirmed, endpoints: List<TalosEndpoint>, " +
            "caPem: String, identity: TalosIdentity"

        val PRELUDE = """
            package probe

            import io.github.johnnycube.taloskmp.client.*
            import io.github.johnnycube.taloskmp.config.*
            import io.github.johnnycube.taloskmp.testing.*
            import io.github.johnnycube.taloskmp.writes.*
            import java.io.File
            import kotlin.time.Duration.Companion.seconds

            private class Confirmed(val node: String, val caSha256: List<String>)

            private fun stillAllowed(): Boolean = true
        """.trimIndent()
    }
}
