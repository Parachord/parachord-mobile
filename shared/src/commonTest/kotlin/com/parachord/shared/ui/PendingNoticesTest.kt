package com.parachord.shared.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PendingNoticesTest {
    @Test
    fun `a message waits until it is taken and is kept once`() {
        val n = PendingNotices()
        n.post("gone A")
        n.post("gone B")
        n.post("gone A")
        assertEquals(listOf("gone A", "gone B"), n.pending.value)
        assertEquals("gone A", n.take())
        assertEquals("gone B", n.peek())
        n.shown("gone B")
        assertNull(n.take())
        assertEquals(emptyList(), n.pending.value)
    }
}
