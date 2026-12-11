package io.github.johnnycube.taloskmp.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The constructor of 0.3 is hidden from source but stays in the bytecode, so that code compiled against 0.3 still
 * links. Source code cannot call it; this test calls it the way such code does.
 */
class TalosContextBinaryTest {
    @Test
    fun theConstructorOf03IsThereAndBuildsAContextWithoutSignIn() {
        val string = String::class.java
        val list = List::class.java
        val constructor = TalosContext::class.java.getConstructor(string, list, list, string, string, string)
        // Hidden: synthetic in the bytecode, so the compiler offers it to no one.
        assertTrue(constructor.isSynthetic)
        val context = constructor.newInstance("c", listOf("h"), listOf("n"), "ca", "crt", "key")
        assertEquals("c", context.name)
        assertEquals(listOf("h"), context.endpoints)
        assertEquals(listOf("n"), context.nodes)
        assertEquals("key", context.privateKeyPem)
        assertEquals(TalosSignIn.NONE, context.signIn)
        assertEquals(null, context.cluster)
    }
}
