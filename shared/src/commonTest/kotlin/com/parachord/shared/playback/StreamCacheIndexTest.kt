package com.parachord.shared.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamCacheIndexTest {
    private fun p(s: Long, e: Long, d: Boolean) = StreamCachePiece(s, e, d)

    @Test
    fun planOnEmptyIsOneFetchPiece() {
        assertEquals(listOf(p(0, 100, false)), StreamCacheIndex().plan("k", 0, 100))
    }

    @Test
    fun planSplitsAroundStoredSpans() {
        val i = StreamCacheIndex()
        i.recordWritten("k", 10, 20)
        i.recordWritten("k", 40, 50)
        assertEquals(
            listOf(p(0, 10, false), p(10, 20, true), p(20, 40, false), p(40, 50, true), p(50, 60, false)),
            i.plan("k", 0, 60),
        )
    }

    @Test
    fun planClampsToTotalLength() {
        val i = StreamCacheIndex()
        i.setInfo("k", 30, "audio/mpeg", StreamCacheMode.RANGED)
        assertEquals(listOf(p(20, 30, false)), i.plan("k", 20, 100))
    }

    @Test
    fun planOfEmptyOrPastEndRequestIsEmpty() {
        val i = StreamCacheIndex()
        i.setInfo("k", 30, null, StreamCacheMode.RANGED)
        assertEquals(emptyList(), i.plan("k", 0, 0))
        assertEquals(emptyList(), i.plan("k", 30, 10))
    }

    @Test
    fun recordWrittenMergesOverlapsWithoutDoubleCounting() {
        val i = StreamCacheIndex()
        i.recordWritten("k", 0, 10)
        i.recordWritten("k", 5, 15)
        i.recordWritten("k", 15, 20)
        i.recordWritten("k", 0, 20)
        assertEquals(listOf(ByteSpan(0, 20)), i.entry("k")!!.spans)
        assertEquals(20L, i.totalBytes())
    }

    @Test
    fun partialSequentialIsNeverServed() {
        val i = StreamCacheIndex()
        i.setInfo("k", null, null, StreamCacheMode.SEQUENTIAL)
        i.recordWritten("k", 0, 50)
        assertFalse(i.isServable("k"))
        assertEquals(listOf(p(0, 50, false)), i.plan("k", 0, 50))
    }

    @Test
    fun completeSequentialIsServed() {
        val i = StreamCacheIndex()
        i.setInfo("k", null, null, StreamCacheMode.SEQUENTIAL)
        i.recordWritten("k", 0, 50)
        i.recordComplete("k", 50, "audio/mpeg")
        assertTrue(i.isServable("k"))
        assertEquals(listOf(p(0, 50, true)), i.plan("k", 0, 50))
    }

    private fun threeKeys(): StreamCacheIndex {
        val i = StreamCacheIndex()
        listOf("a", "b", "c").forEachIndexed { n, k ->
            i.recordWritten(k, 0, 100)
            i.touch(k, (n + 1).toLong())
        }
        return i
    }

    @Test
    fun evictionsAreOldestFirstUntilUnderLimit() {
        assertEquals(listOf("a", "b"), threeKeys().evictionsFor(150, emptySet()))
    }

    @Test
    fun activeKeysAreNeverEvicted() {
        val r = threeKeys().evictionsFor(150, setOf("a"))
        assertFalse("a" in r)
        assertEquals(listOf("b", "c"), r)
    }

    @Test
    fun removeAndClearDropEntries() {
        val i = threeKeys()
        i.remove("a")
        i.remove("zzz")
        assertEquals(setOf("b", "c"), i.keys())
        i.clear()
        assertEquals(0L, i.totalBytes())
    }

    @Test
    fun encodeDecodeRoundTrips() {
        val i = StreamCacheIndex()
        i.setInfo("k", 100, "audio/mpeg", StreamCacheMode.RANGED)
        i.recordWritten("k", 0, 40)
        i.touch("k", 7)
        val back = StreamCacheIndex.decode(i.encode())
        assertEquals(i.entry("k"), back.entry("k"))
        assertNotNull(back.entry("k"))
    }

    @Test
    fun decodeOfCorruptJsonIsEmpty() {
        assertEquals(0L, StreamCacheIndex.decode("{nope").totalBytes())
        assertEquals(0L, StreamCacheIndex.decode(null).totalBytes())
    }
}
