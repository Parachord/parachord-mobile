package com.parachord.shared.ui

import com.parachord.shared.store.KvStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    @Test
    fun `a message posted with no one showing is delivered once a screen arrives and only once`() = runTest {
        val n = PendingNotices()
        n.post("gone A")
        val shown = mutableListOf<String>()
        val first = launch { n.deliver { shown += it } }
        runCurrent()
        assertEquals(listOf("gone A"), shown)
        n.post("gone B")
        runCurrent()
        assertEquals(listOf("gone A", "gone B"), shown)
        first.cancel()
        // A later screen (a recreated activity) shows nothing again.
        val second = launch { n.deliver { shown += it } }
        runCurrent()
        assertEquals(listOf("gone A", "gone B"), shown)
        second.cancel()
    }

    @Test
    fun `a show that never finished leaves the message waiting`() = runTest {
        val n = PendingNotices()
        n.post("gone A")
        val never = CompletableDeferred<Unit>()
        val job = launch { n.deliver { never.await() } }
        runCurrent()
        job.cancel()
        runCurrent()
        assertEquals(listOf("gone A"), n.pending.value)
    }

    @Test
    fun `the list survives a restart until shown and stays bounded`() {
        val kv = KvStore(MapSettings())
        PendingNotices(kv).post("gone A")
        val restarted = PendingNotices(kv)
        assertEquals(listOf("gone A"), restarted.pending.value)
        restarted.shown("gone A")
        assertEquals(emptyList(), PendingNotices(kv).pending.value)

        val many = PendingNotices(kv)
        repeat(PendingNotices.MAX + 5) { many.post("m$it") }
        val kept = PendingNotices(kv).pending.value
        assertEquals(PendingNotices.MAX, kept.size)
        assertEquals("m${PendingNotices.MAX + 4}", kept.last())
    }
}
