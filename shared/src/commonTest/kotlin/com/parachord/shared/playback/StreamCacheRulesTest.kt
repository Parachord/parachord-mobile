package com.parachord.shared.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamCacheRulesTest {

    private val r = StreamCacheRules

    @Test
    fun probeRangedWithTotal() {
        assertEquals(StreamCacheProbe(StreamCacheProbeKind.RANGED, 1000), r.probe(206, "bytes 0-999/1000", 1000))
    }

    @Test
    fun probeSequentialOnPlain200WithLength() {
        assertEquals(StreamCacheProbe(StreamCacheProbeKind.SEQUENTIAL, 500), r.probe(200, null, 500))
    }

    @Test
    fun `probe 206 with an unknown total is sequential from its length`() {
        assertEquals(StreamCacheProbe(StreamCacheProbeKind.SEQUENTIAL, 700), r.probe(206, "bytes 0-699/*", 700))
    }

    @Test
    fun `probe with no length is direct`() {
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(200, null, -1).kind)
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(200, null, 0).kind)
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(206, "bytes 0-9/*", -1).kind)
    }

    @Test
    fun `probe 206 not starting at 0 or unreadable is direct`() {
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(206, "bytes 100-999/1000", 900).kind)
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(206, "garbage", 900).kind)
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(206, null, 900).kind)
    }

    @Test
    fun `probe with a non-2xx status is direct`() {
        assertEquals(StreamCacheProbeKind.DIRECT, r.probe(304, null, 100).kind)
    }

    @Test
    fun contentRangeParsing() {
        assertEquals(0L, r.contentRangeStart("bytes 0-99/1000"))
        assertEquals(1000L, r.contentRangeTotal("bytes 0-99/1000"))
        assertEquals(512L, r.contentRangeStart("bytes 512-1023/*"))
        assertNull(r.contentRangeTotal("bytes 512-1023/*"))
        assertNull(r.contentRangeStart("bytes */1000"))
        assertEquals(1000L, r.contentRangeTotal("bytes */1000"))
        assertNull(r.contentRangeStart(null))
        assertNull(r.contentRangeTotal(null))
        assertNull(r.contentRangeStart("nonsense"))
        assertNull(r.contentRangeTotal("bytes 0-99"))
        assertNull(r.contentRangeTotal("bytes 0-99/0"))
        assertNull(r.contentRangeStart("bytes 9-3/100"))
        assertNull(r.contentRangeStart("bytes a-b/100"))
        assertEquals(7L, r.contentRangeStart("  bytes 7-8/9 "))
    }

    @Test
    fun completenessNeedsExactlyTheDeclaredLength() {
        assertTrue(r.isComplete(1000, 1000))
        assertFalse(r.isComplete(999, 1000))
        assertFalse(r.isComplete(1001, 1000))
        assertFalse(r.isComplete(0, 0))
        assertFalse(r.isComplete(10, -1))
    }

    @Test
    fun `range check — aligned 206 is written`() {
        assertEquals(StreamCacheRangeCheck(0, write = true, refetchWhole = false), r.checkRange(206, "bytes 100-199/1000", 100))
    }

    @Test
    fun `range check — 206 starting early is skipped and not written`() {
        assertEquals(StreamCacheRangeCheck(60, write = false, refetchWhole = false), r.checkRange(206, "bytes 40-199/1000", 100))
    }

    @Test
    fun `range check — 206 starting late is refetched whole`() {
        assertEquals(StreamCacheRangeCheck(0, write = false, refetchWhole = true), r.checkRange(206, "bytes 150-199/1000", 100))
    }

    @Test
    fun `range check — unreadable 206 is served but not written`() {
        assertEquals(StreamCacheRangeCheck(0, write = false, refetchWhole = false), r.checkRange(206, null, 100))
    }

    @Test
    fun `range check — 200 ignoring Range skips to the offset`() {
        assertEquals(StreamCacheRangeCheck(100, write = true, refetchWhole = false), r.checkRange(200, null, 100))
        assertEquals(StreamCacheRangeCheck(0, write = true, refetchWhole = false), r.checkRange(200, null, 0))
    }

    @Test
    fun retryDelaysStopAfterThree() {
        assertEquals(1_000L, r.retryDelayMs(0))
        assertEquals(3_000L, r.retryDelayMs(1))
        assertEquals(6_000L, r.retryDelayMs(2))
        assertEquals(-1L, r.retryDelayMs(3))
    }
}
