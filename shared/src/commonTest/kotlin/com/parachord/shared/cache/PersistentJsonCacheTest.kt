package com.parachord.shared.cache

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersistentJsonCacheTest {
    private var disk: String? = null
    private var now = 1_000_000L

    private fun kotlinx.coroutines.test.TestScope.cache(ttl: Long = 10_000L, max: Int = 3) = PersistentJsonCache(
        String.serializer(), read = { disk }, write = { disk = it },
        ttlMs = ttl, maxEntries = max, scope = backgroundScope, nowMs = { now },
    )

    @Test
    fun survivesARestart() = runTest {
        val first = cache()
        first.put("a", "tracklist A")
        first.flush()
        assertEquals("tracklist A", cache().get("a"))
    }

    @Test
    fun putsAreSavedWithoutAnExplicitFlush() = runTest {
        cache().put("a", "A")
        // The debounced save runs on the background scope once its delay passes.
        testScheduler.advanceTimeBy(3_000L)
        testScheduler.runCurrent()
        assertEquals("A", cache().get("a"))
    }

    @Test
    fun expiredEntriesAreMisses() = runTest {
        val c = cache(ttl = 10_000L)
        c.put("a", "A")
        now += 10_000L
        assertNull(c.get("a"))
    }

    @Test
    fun theOldestEntriesGoOverTheCap() = runTest {
        val c = cache(max = 2)
        c.put("a", "A"); now += 1
        c.put("b", "B"); now += 1
        c.put("c", "C")
        assertNull(c.get("a"))
        assertEquals("B", c.get("b"))
        assertEquals("C", c.get("c"))
    }

    @Test
    fun anUnreadableBlobStartsEmpty() = runTest {
        disk = "{not json"
        assertNull(cache().get("a"))
    }

    @Test
    fun allReturnsTheLiveEntriesAfterARestart() = runTest {
        val first = cache(ttl = 10_000L)
        first.put("old", "O")
        now += 6_000L
        first.put("new", "N")
        first.flush()
        now += 5_000L
        assertEquals(mapOf("new" to "N"), cache(ttl = 10_000L).all())
    }

    @Test
    fun concurrentFlushesCannotOverwriteNewerSnapshot() = runTest {
        val firstWriteStarted = CompletableDeferred<Unit>()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val c = PersistentJsonCache(
            String.serializer(),
            read = { disk },
            write = { blob ->
                if (writes.isEmpty()) {
                    firstWriteStarted.complete(Unit)
                    releaseFirstWrite.await()
                }
                writes += blob
                disk = blob
            },
            ttlMs = 10_000L,
            maxEntries = 10,
            scope = backgroundScope,
            nowMs = { now },
        )

        c.put("a", "A")
        val firstFlush = launch { c.flush() }
        firstWriteStarted.await()

        // put() must not block on disk I/O, and the second flush must wait for
        // the first write to finish before encoding and writing its snapshot.
        c.put("b", "B")
        val secondFlush = launch { c.flush() }
        testScheduler.runCurrent()
        assertFalse(secondFlush.isCompleted)

        releaseFirstWrite.complete(Unit)
        firstFlush.join()
        secondFlush.join()

        assertEquals(2, writes.size)
        assertTrue(writes[1].contains("\"a\"") && writes[1].contains("\"b\""))
        assertEquals(mapOf("a" to "A", "b" to "B"), cache().all())
    }

    @Test
    fun flushRethrowsCancellationException() = runTest {
        val c = PersistentJsonCache(
            String.serializer(),
            read = { null },
            write = { throw CancellationException("cancelled") },
            ttlMs = 10_000L,
            maxEntries = 10,
            scope = backgroundScope,
            nowMs = { now },
        )
        c.put("a", "A")
        assertFailsWith<CancellationException> { c.flush() }
    }

    @Test
    fun zeroDelaySaveOnUnconfinedDispatcherPersists() = runTest {
        val unconfined = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val c = PersistentJsonCache(
                String.serializer(),
                read = { disk },
                write = { disk = it },
                ttlMs = 10_000L,
                maxEntries = 10,
                saveDelayMs = 0L,
                scope = unconfined,
                nowMs = { now },
            )
            c.put("a", "A")
            c.put("b", "B")
            assertEquals(mapOf("a" to "A", "b" to "B"), cache().all())
        } finally {
            unconfined.cancel()
        }
    }
}
