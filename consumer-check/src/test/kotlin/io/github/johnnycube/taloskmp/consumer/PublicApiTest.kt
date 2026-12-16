package io.github.johnnycube.taloskmp.consumer

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.FieldVisitor
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * PublicApi.kt uses every public declaration of the published modules but the protocol types, so that a change of any of
 * them does not compile. The JVM dumps in api/, which checkKotlinAbi ties to the compiled code, say what there is; the
 * class files of PublicApi.kt say what it uses. Named arguments do not notice two parameters that change places, so what
 * has neighbours of one type is also called by position, in PositionalCallsTest.
 */
class PublicApiTest {
    private val root = File(System.getProperty("taloskmp.consumer.root") ?: fail("taloskmp.consumer.root is not set"))
    private val dumps = MODULES.associateWith { root.resolve("$it/api/$it.api").readLines() }
    private val sourceText = root.resolve("consumer-check/src/test/kotlin").walk().single { it.name == "PublicApi.kt" }.readText()
    private val classes = File(PublicApiTest::class.java.protectionDomain.codeSource.location.toURI()).walk()
        .filter { it.extension == "class" }.map { it.readBytes() }.toList()
    private val guard = Uses(classes, source = "PublicApi.kt")
    private val positional = Uses(classes, source = "PositionalCallsTest.kt")

    @Test
    fun everyPublicDeclarationIsUsed() {
        val missing = dumps.flatMap { (module, dump) -> declarations(dump).filterNot { it in guard }.map { "$module: $it" } }
        assertEquals(emptyList(), missing, "use them in PublicApi.kt")
    }

    @Test
    fun whatHasNeighbouringParametersOfOneTypeIsCalledByPosition() {
        val swappable = dumps.values.flatMap(::declarations).filter(::hasNeighboursOfOneType)
        assertTrue(swappable.size >= 25, "$swappable")
        assertEquals(emptyList(), swappable.filterNot { it in positional }, "call them by position in PositionalCallsTest")
    }

    /** Not the twins with a mask, which a call that leaves an argument out uses. */
    private fun hasNeighboursOfOneType(declaration: String): Boolean {
        if ("\$default(" in declaration || DEFAULTED_CONSTRUCTOR in declaration) return false
        return parameters(declaration).zipWithNext().any { (first, second) -> first == second }
    }

    @Test
    fun theLookupSeesEveryDumpAndWhatIsMissing() {
        for ((module, dump) in dumps) assertTrue(declarations(dump).size >= 20, "$module: ${declarations(dump)}")
        val disk = "io/github/johnnycube/taloskmp/client/Disk"
        val added = listOf(
            "public final class $disk {",
            "\tpublic final fun getId ()Ljava/lang/String;",
            "\tpublic final fun getMountId ()Ljava/lang/String;",
            "\tpublic final fun getSizeBytes ()Ljava/lang/Long;",
            "\tpublic fun toString ()Ljava/lang/String;",
            "}",
        )
        assertEquals(
            listOf("$disk.getMountId()Ljava/lang/String;", "$disk.getSizeBytes()Ljava/lang/Long;"),
            declarations(added).filterNot { it in guard },
        )
    }

    @Test
    fun aConstructorHiddenBehindAWiderOneAndItsDefaultsNeedNoUse() {
        val limits = "io/github/johnnycube/taloskmp/client/LogLimits"
        val grown = listOf(
            "public final class $limits {",
            "\tpublic fun <init> ()V",
            "\tpublic synthetic fun <init> (II)V",
            "\tpublic fun <init> (III)V",
            "\tpublic synthetic fun <init> (IIII$MARKER)V",
            "\tpublic synthetic fun <init> (III$MARKER)V",
            "}",
        )
        assertEquals(
            listOf("$limits.<init>(III)V", "$limits.<init>(IIII$MARKER)V"),
            declarations(grown),
        )
        // Beside a constructor that is not hidden the twin is the one that a call with defaults uses.
        val visible = grown.map { it.replace("synthetic fun <init> (II)V", "fun <init> (II)V") }
        assertContains(declarations(visible), "$limits.<init>(III$MARKER)V")
        // An unsigned parameter is a J with a marker.
        val unsigned = listOf("J$MARKER", "JI$MARKER", "JZ$MARKER", "JZI$MARKER").map { "\tpublic synthetic fun <init> ($it)V" }
        assertEquals(listOf("$limits.<init>(JZI$MARKER)V"), declarations(listOf(grown.first()) + unsigned + "}"))
        assertEquals(listOf("$limits.<init>(JI$MARKER)V"), declarations(listOf(grown.first()) + unsigned.take(2) + "}"))
    }

    /** The members of a JVM dump as `owner.name(descriptor)`, with the `$default` twins that stand for default arguments. */
    private fun declarations(dump: List<String>): List<String> {
        var owner = ""
        return dump.mapNotNull { line ->
            CLASS.find(line)?.let { owner = it.groupValues[1] }
            val (modifiers, name, descriptor) = MEMBER.find(line)?.destructured ?: return@mapNotNull null
            val constructor = name == "<init>"
            when {
                name in GENERATED -> null
                // For code compiled before the interface had its defaults itself; today's calls the twin of the interface.
                owner.endsWith("\$DefaultImpls") -> null
                // Its value is compiled into the caller, so only the source shows the use.
                CONSTANT.matches("$modifiers $descriptor") && Regex("\\b$name\\b").containsMatchIn(sourceText) -> null
                // What the compiler adds for Java when every parameter has a default; Kotlin calls the twin with the mask.
                constructor && descriptor == "()V" && DEFAULTED_CONSTRUCTOR in dump.constructorsOf(owner) -> null
                // Hidden: kept for compiled code, and no source can name it.
                constructor && "synthetic" in modifiers &&
                    (DEFAULTED_CONSTRUCTOR !in descriptor || isTwinOfHidden(descriptor, dump.constructorsOf(owner))) -> null
                else -> "$owner.$name$descriptor"
            }
        }
    }

    /**
     * The twin that stands for the defaults of a hidden constructor: hidden with it, though the dump does not say so. It has
     * the parameters, a mask for each 32 of them and the marker. With an unsigned parameter every constructor is `synthetic`
     * and has the marker; hidden is then the one that a wider constructor begins with, as rule 1 of the README has it.
     */
    private fun isTwinOfHidden(descriptor: String, constructors: String): Boolean {
        val all = parameters(descriptor).dropLast(1)
        val own = all.indices.map { all.take(it) }.first { it.size + (it.size + 31) / 32 == all.size }
        val others = constructors.lines().mapNotNull { MEMBER.find(it)?.destructured }.filter { (_, _, other) -> other != descriptor }
            .map { (modifiers, _, other) -> ("synthetic" in modifiers) to parameters(other) }
        val wider = others.map { (_, other) -> other - MARKER }.any { it.size > own.size && it.take(own.size) == own }
        return (true to own) in others || (wider && (true to own + MARKER) in others)
    }

    private fun parameters(declaration: String): List<String> =
        PARAMETER.findAll(declaration.substringAfter('(', "").substringBefore(')')).map { it.value }.toList()

    private fun List<String>.constructorsOf(owner: String): String {
        val start = indexOfFirst { CLASS.find(it)?.groupValues?.get(1) == owner }
        return drop(start).takeWhile { it != "}" }.filter { "fun <init>" in it }.joinToString("\n")
    }

    /** What the class files of one source file call, read and override. */
    private class Uses(classes: List<ByteArray>, source: String) {
        private val used = mutableSetOf<String>()

        init {
            for (bytes in classes) {
                val found = mutableSetOf<String>()
                var file: String? = null
                ClassReader(bytes).accept(Collector({ file = it }, found), 0)
                if (file == source) used += found
            }
            check(used.isNotEmpty()) { "no class of $source" }
        }

        operator fun contains(declaration: String): Boolean = declaration in used
    }

    private class Collector(
        private val source: (String?) -> Unit,
        private val found: MutableSet<String>,
    ) : ClassVisitor(Opcodes.ASM9) {
        private var supertypes = emptyList<String>()

        override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
            supertypes = listOfNotNull(superName) + interfaces.orEmpty()
        }

        override fun visitSource(source: String?, debug: String?) = source(source)

        override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? = null

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<String>?,
        ): MethodVisitor {
            // An override uses what it overrides.
            if (name != "<init>") supertypes.forEach { found += "$it.$name$descriptor" }
            return object : MethodVisitor(Opcodes.ASM9) {
                override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                    found += "$owner.$name$descriptor"
                }

                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                    found += "$owner.$name$descriptor"
                }

                override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg arguments: Any?) {
                    // A lambda that stands for an interface with one method.
                    found += "${descriptor.substringAfterLast(')').removePrefix("L").removeSuffix(";")}.$name${arguments.firstOrNull()}"
                }
            }
        }
    }

    private companion object {
        val MODULES = listOf("talos-kmp-config", "talos-kmp-writes", "talos-kmp-client", "talos-kmp-testing")
        val CLASS = Regex("""^public .*\b(?:class|interface) (io/\S+)""")
        val MEMBER = Regex("""^\tpublic (.*)\b(?:fun|field) (\S+) (\S+)$""")
        val CONSTANT = Regex("""static final +([ZBCSIJFD]|Ljava/lang/String;)""")
        val PARAMETER = Regex("""\[*(?:[ZBCSIJFD]|L[^;]+;)""")
        val GENERATED = setOf("equals", "hashCode", "toString", "values", "valueOf", "getEntries")
        const val MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
        const val DEFAULTED_CONSTRUCTOR = "I$MARKER"
    }
}
