package com.parachord.android.resolver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class IncrementalDerivedMapTest {
    private val computed = mutableListOf<String>()
    private val map = IncrementalDerivedMap<List<String>, String> { key, value, settings ->
        computed += key
        if (value.isEmpty()) null else "${value.joinToString()}@$settings"
    }

    @Test
    fun `a store recomputes only the entry it changed`() {
        val a = listOf("a")
        val b = listOf("b")
        val first = mapOf("x" to a, "y" to b)
        assertEquals(mapOf("x" to "a@1", "y" to "b@1"), map.derive(first, 1))
        assertEquals(setOf("x", "y"), computed.toSet())
        computed.clear()

        // A store: a new map that keeps y's instance and replaces x.
        val second = HashMap(first).apply { put("x", listOf("a2")); put("z", listOf("c")) }
        assertEquals(mapOf("x" to "a2@1", "y" to "b@1", "z" to "c@1"), map.derive(second, 1))
        assertEquals(listOf("x", "z").sorted(), computed.sorted())
        computed.clear()

        // The same map again: nothing recomputed, the same answer.
        val again = map.derive(second, 1)
        assertSame(again, map.derive(second, 1))
        assertEquals(emptyList<String>(), computed)
    }

    @Test
    fun `a removed or emptied key goes and a settings change recomputes all`() {
        val first = mapOf("x" to listOf("a"), "y" to listOf("b"))
        map.derive(first, 1)
        computed.clear()
        val second = mapOf("x" to first.getValue("x"), "y" to emptyList<String>())
        assertEquals(mapOf("x" to "a@1"), map.derive(second, 1))
        assertEquals(listOf("y"), computed)
        assertEquals(mapOf("x" to "a@1"), map.derive(mapOf("x" to first.getValue("x")), 1))
        computed.clear()
        assertEquals(mapOf("x" to "a@2"), map.derive(mapOf("x" to first.getValue("x")), 2))
        assertEquals(listOf("x"), computed)
    }
}
