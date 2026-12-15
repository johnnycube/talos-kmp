package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

/**
 * The models are plain classes with an `equals`, `hashCode` and `toString` written by hand, so that a property can be
 * added without breaking the API. By hand means that one can be forgotten: here every property of every model is
 * changed on its own, and each change has to show in all three.
 */
class PublicModelsTest {
    private val models: List<Class<*>> = listOf(
        TalosVersion::class.java,
        UnmetCondition::class.java,
        MachineStatus::class.java,
        ServiceStatus::class.java,
        MemoryUsage::class.java,
        LoadAverage::class.java,
        EtcdMember::class.java,
        EtcdMemberStatus::class.java,
        ClusterMember::class.java,
        Disk::class.java,
        NetworkLink::class.java,
        NetworkAddress::class.java,
        Mount::class.java,
        ResourceMetadata::class.java,
        LogLine::class.java,
        WriteAccepted::class.java,
    )

    /** Properties computed from others. */
    private val derived = setOf("MemoryUsage.usedFraction", "EtcdMemberStatus.isLeader")

    /** Maps of any controller's text, of which `toString` gives the size only. */
    private val counted = setOf("ResourceMetadata.labels", "ResourceMetadata.annotations")

    private val dump =
        File(System.getProperty("taloskmp.client.apiDir") ?: fail("taloskmp.client.apiDir is not set"), "talos-kmp-client.api").readLines()

    @Test
    fun everyPropertyTakesPartInEqualsHashCodeAndToString() {
        for (model in models) {
            val constructor = constructorOf(model)
            val types = valueTypes(constructor)
            val values = types.mapIndexed { index, type -> sample(type, index) }
            val base = build(constructor, values)
            val same = build(constructor, types.mapIndexed { index, type -> sample(type, index) })
            assertEquals(base, same, model.simpleName)
            assertEquals(base.hashCode(), same.hashCode(), model.simpleName)
            assertNotEquals<Any?>(base, "another type")
            val properties = propertiesOf(model)
            assertEquals(types.size, properties.size, "${model.simpleName}: constructor parameters and properties ${properties.keys}")
            val seen = types.indices.map { index ->
                val changed = build(constructor, values.toMutableList().also { it[index] = sample(types[index], index, other = true) })
                val property = properties.entries.single { (_, get) -> get.invoke(base) != get.invoke(changed) }.key
                val name = "${model.simpleName}.$property"
                assertNotEquals(base, changed, "$name in equals")
                assertNotEquals(changed, base, "$name in equals, the other way round")
                assertNotEquals(base.hashCode(), changed.hashCode(), "$name in hashCode")
                if (name in counted) return@map property
                assertNotEquals(base.toString(), changed.toString(), "$name in toString")
                assertTrue("$property=${properties.getValue(property).invoke(base)}" in base.toString(), "$name by name in $base")
                property
            }
            assertEquals(properties.keys, seen.toSet(), model.simpleName)
        }
    }

    @Test
    fun theTextOfAResourceDoesNotSpillItsLabels() {
        val labels = mapOf("a-label" to "its value", "b" to "2")
        val metadata = ResourceMetadata("ns", "T", "id", "1", "", "running", null, null, labels, mapOf("a-note" to "long"))
        val text = metadata.toString()
        assertTrue(text.endsWith("labels: 2, annotations: 1)"), text)
        for (word in listOf("a-label", "its value", "a-note", "long")) assertTrue(word !in text, text)
    }

    @Test
    fun aLoadThatIsNotANumberEqualsItself() {
        // As in a data class, and as equals has to be: == of two Double values says otherwise.
        assertEquals(LoadAverage(Double.NaN, 0.0, 0.0), LoadAverage(Double.NaN, 0.0, 0.0))
    }

    @Test
    fun everyClassWithAConstructorIsAModelOrNamedHere() {
        val others = setOf("TalosEndpoint", "TalosResource", "LogLimits")
        val built = dump.indices.mapNotNull { index ->
            val name = PLAIN_CLASS.find(dump[index])?.groupValues?.get(1) ?: return@mapNotNull null
            name.takeIf { dump.drop(index + 1).takeWhile { it != "}" }.any { "fun <init> " in it } }
        }.toSet()
        // WriteAccepted is in the dump of talos-kmp-writes.
        assertEquals(models.map { it.simpleName }.toSet() - "WriteAccepted" + others, built)
    }

    @Test
    fun noPublicClassIsADataClass() {
        assertEquals(emptyList(), dump.filter { DATA_MEMBER.containsMatchIn(it) })
        for (type in models + listOf(Talosconfig::class.java, TalosContext::class.java)) {
            val members = type.declaredMethods.map { it.name }.filter { it == "copy" || it.startsWith("component") }
            assertEquals(emptyList(), members, type.simpleName)
        }
    }

    /**
     * The constructor with every property. One with an unsigned parameter is synthetic, with a marker at the end; the
     * one with a bit mask for the defaults has more parameters still.
     */
    private fun constructorOf(model: Class<*>): Constructor<*> {
        val (synthetic, plain) = model.constructors.partition { it.isSynthetic }
        return plain.maxByOrNull { it.parameterCount } ?: synthetic.minBy { it.parameterCount }
    }

    private fun valueTypes(constructor: Constructor<*>): List<Class<*>> =
        constructor.parameterTypes.toList().let { if (constructor.isSynthetic) it.dropLast(1) else it }

    private fun build(constructor: Constructor<*>, values: List<Any?>): Any =
        constructor.newInstance(*(if (constructor.isSynthetic) values + null else values).toTypedArray())

    private fun propertiesOf(model: Class<*>): Map<String, Method> = model.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 }
        .mapNotNull { method ->
            // The getter of an unsigned property has a suffix: getId-s-VKNKU.
            val name = method.name.substringBefore('-')
            when {
                name.startsWith("get") -> name.removePrefix("get").replaceFirstChar(Char::lowercase) to method
                name.startsWith("is") -> name to method
                else -> null
            }
        }
        .filterNot { (name, _) -> "${model.simpleName}.$name" in derived }
        .toMap()

    /** A value of [type] that no other [index] has, or with [other] one that differs from it. */
    private fun sample(type: Class<*>, index: Int, other: Boolean = false): Any {
        val number = index * 2 + (if (other) 1 else 0) + 1
        return when {
            type == String::class.java -> "text $number"
            type == Int::class.java || type == Int::class.javaObjectType -> number
            type == Long::class.java || type == Long::class.javaObjectType -> number.toLong()
            type == Double::class.java -> number + 0.5
            type == Boolean::class.java -> other
            type == List::class.java -> listOf("item $number")
            type == Map::class.java -> mapOf("key $number" to "value")
            type == Instant::class.java -> Instant.fromEpochSeconds(number.toLong())
            type.isEnum -> type.enumConstants[if (other) 1 else 0]
            else -> fail("no sample of $type")
        }
    }

    private companion object {
        val PLAIN_CLASS = Regex("""^public final class io/github/johnnycube/taloskmp/client/(\w+) \{$""")
        val DATA_MEMBER = Regex("""\bfun (component\d+|copy)\b""")
    }
}
