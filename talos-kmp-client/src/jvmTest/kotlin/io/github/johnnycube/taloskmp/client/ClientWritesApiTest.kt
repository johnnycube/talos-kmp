package io.github.johnnycube.taloskmp.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The client's public API reaches the writes only through the writer: the committed ABI dumps, which checkKotlinAbi
 * ties to the compiled code, name a type of talos-kmp-writes only in the entries that hand out a writer, and those
 * return one. No public client class has a supertype from talos-kmp-writes. A defaulted parameter of a writes type on
 * a read would let a module without talos-kmp-writes call it, so it would carry a write past the fence: it is caught
 * like any other.
 */
class ClientWritesApiTest {
    private val apiDir = File(System.getProperty("taloskmp.client.apiDir") ?: fail("taloskmp.client.apiDir is not set"))
    private val jvm = apiDir.resolve("talos-kmp-client.api").readLines()
    private val klib = apiDir.resolve("talos-kmp-client.klib.api").readLines()

    @Test
    fun onlyTheWriterEntriesNameAWritesType() {
        assertEquals(emptyList(), violations(jvm, klib))
        assertEquals(GATED_JVM, gated(jvm), "the JVM entries that name a writes type")
        val klibGated = klibEntries(klib).filter { WRITES_KLIB.containsMatchIn(it.second) }.map { "${it.first}#${klibName(it.second)}" }
        assertEquals(GATED_KLIB, klibGated.toSet(), "the klib entries that name a writes type")
    }

    @Test
    fun theRuleSeesWhatItGuardsAgainst() {
        val reads = "public abstract interface class $CLIENT/TalosClient : java/lang/AutoCloseable {"
        // A read with a defaulted check parameter.
        val defaulted = "\tpublic static synthetic fun version\$default " +
            "(L$CLIENT/TalosClient;Ljava/lang/String;L$WRITES/SendCheck;ILjava/lang/Object;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, defaulted), klib).size)
        // A client entry that takes a reboot mode.
        val mode = "\tpublic abstract fun restart " +
            "(Ljava/lang/String;L$CLIENT/RebootMode;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, mode), klib).size)
        // A writer entry that hands out no writer.
        val leak = "\tpublic static final fun writer (L$CLIENT/TalosClient;L$WRITES/SendCheck;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, "public final class $CLIENT/WriterKt {", leak), klib).size)
        // A client class with a writes supertype, on the JVM and in the klib.
        val subtype = "public final class $CLIENT/Both : $CLIENT/TalosClient, $WRITES/TalosWriter {"
        assertEquals(1, violations(jvm + subtype + "}", klib).size)
        val klibSubtype =
            "abstract interface $CLIENT_DOTS/Both : $CLIENT_DOTS/TalosClient, $WRITES_DOTS/TalosWriter { // $CLIENT_DOTS/Both|null[0]"
        assertEquals(1, violations(jvm, klib + klibSubtype + "}").size)
        // A writer entry on another class, in the klib.
        val klibOther = "    abstract fun writer($WRITES_DOTS/SendCheck): $WRITES_DOTS/TalosWriter" +
            " // $CLIENT_DOTS/TalosClient.writer|writer(){}[0]"
        val klibReads = klib.indexOfFirst { it.startsWith("abstract interface $CLIENT_DOTS/TalosClient ") }
        assertEquals(1, violations(jvm, klib.take(klibReads + 1) + klibOther + klib.drop(klibReads + 1)).size)
        // A klib read with a defaulted check parameter.
        val klibDefaulted = "    abstract suspend fun version(kotlin/String, $WRITES_DOTS/SendCheck = ...): kotlin/String" +
            " // $CLIENT_DOTS/TalosClient.version|version(){}[0]"
        assertEquals(1, violations(jvm, klib + klibDefaulted).size)
    }

    /** Every dump line that names a writes type and is not a writer entry returning a writer. */
    private fun violations(jvm: List<String>, klib: List<String>): List<String> {
        val found = mutableListOf<String>()
        var owner = ""
        for (line in jvm) {
            val header = JVM_CLASS.find(line)
            if (header != null) {
                owner = header.groupValues[1]
                if (WRITES_JVM.containsMatchIn(line)) found += line
                continue
            }
            if (!WRITES_JVM.containsMatchIn(line)) continue
            val name = JVM_MEMBER.find(line)?.groupValues?.get(1)
            if ("$owner#$name" !in GATED_JVM || !line.endsWith(")L$WRITES/TalosWriter;")) found += line
        }
        for ((owner, line) in klibEntries(klib)) {
            if (!WRITES_KLIB.containsMatchIn(line)) continue
            val isHeader = KLIB_CLASS.containsMatchIn(line)
            if (isHeader || "$owner#${klibName(line)}" !in GATED_KLIB || !line.endsWith("): $WRITES_DOTS/TalosWriter")) found += line
        }
        return found
    }

    /** The declaration lines of the klib dump with the class they are in, `""` at the top level. */
    private fun klibEntries(klib: List<String>): List<Pair<String, String>> {
        var owner = ""
        return klibLines(klib).mapNotNull { line ->
            when {
                line == "}" -> null.also { owner = "" }
                !line.startsWith(" ") && KLIB_CLASS.containsMatchIn(line) ->
                    (owner to line).also { owner = KLIB_CLASS.find(line)!!.groupValues[1] }
                else -> owner to line
            }
        }
    }

    private fun gated(jvm: List<String>): Set<String> {
        var owner = ""
        return jvm.mapNotNull { line ->
            JVM_CLASS.find(line)?.let { owner = it.groupValues[1] }
            if (JVM_CLASS.containsMatchIn(line) ||
                !WRITES_JVM.containsMatchIn(line)
            ) {
                null
            } else {
                "$owner#${JVM_MEMBER.find(line)?.groupValues?.get(1)}"
            }
        }.toSet()
    }

    /** The declaration lines of the klib dump without their signature comments. */
    private fun klibLines(klib: List<String>): List<String> =
        klib.filterNot { it.startsWith("//") }.map { it.substringBefore(" // ").trimEnd() }.filter { it.isNotBlank() }

    /** The name a klib declaration is declared as: the part after `fun`, up to its parameters. */
    private fun klibName(line: String): String = KLIB_FUN.find(line)?.groupValues?.get(1) ?: line.trim()

    private fun plant(dump: List<String>, header: String, line: String): List<String> {
        val at = dump.indexOf(header)
        assertTrue(at >= 0, "no $header")
        return dump.take(at + 1) + line + dump.drop(at + 1)
    }

    private companion object {
        const val CLIENT = "io/github/johnnycube/taloskmp/client"
        const val WRITES = "io/github/johnnycube/taloskmp/writes"
        const val CLIENT_DOTS = "io.github.johnnycube.taloskmp.client"
        const val WRITES_DOTS = "io.github.johnnycube.taloskmp.writes"

        /** The JVM entries that hand out a writer, as `class#member`. */
        val GATED_JVM = setOf("$CLIENT/TalosWriterProvider#writer", "$CLIENT/WriterKt#writer", "$CLIENT/WriterKt#writer\$default")

        /** The klib entries that hand out a writer, as `class#` and what is declared before the parameters. */
        val GATED_KLIB = setOf("$CLIENT_DOTS/TalosWriterProvider#writer", "#($CLIENT_DOTS/TalosClient).$CLIENT_DOTS/writer")

        /** A writes type in a JVM signature: the writes package, or the two value types it keeps in the client package. */
        val WRITES_JVM = Regex("$WRITES/|$CLIENT/(RebootMode|WriteAccepted)\\b")
        val WRITES_KLIB =
            Regex("""io\.github\.johnnycube\.taloskmp\.writes/|io\.github\.johnnycube\.taloskmp\.client/(RebootMode|WriteAccepted)\b""")
        val JVM_CLASS = Regex("""^public .*\bclass (\S+)""")
        val JVM_MEMBER = Regex("""^\t.* (?:fun|field) (\S+) """)
        val KLIB_CLASS = Regex("""\b(?:class|interface|object) (\S+).*\{$""")
        val KLIB_FUN = Regex("""\bfun (?:<[^>]*> )?(\S+?)\(""")
    }
}
