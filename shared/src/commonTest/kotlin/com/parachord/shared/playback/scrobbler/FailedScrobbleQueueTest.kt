package com.parachord.shared.playback.scrobbler

import com.parachord.shared.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The failed-scrobble queue every scrobbler shares (#718, desktop's scrobbler-loader.js). */
class FailedScrobbleQueueTest {

    private class FakeScrobbler(
        override val id: String,
        var enabled: Boolean = true,
        /** Thrown by each submit while set. */
        var failWith: (() -> Exception)? = null,
        /** Suspends inside the submit, so two passes would overlap. */
        val slow: Boolean = false,
    ) : Scrobbler {
        override val displayName: String = id
        val sent = mutableListOf<Pair<String, Long>>()
        var tries = 0
        override suspend fun isEnabled(): Boolean = enabled
        override suspend fun sendNowPlaying(track: Track, durationMs: Long?) {}
        override suspend fun submitScrobble(track: Track, timestamp: Long, durationMs: Long?) {
            tries++
            if (slow) { yield(); delay(10) }
            failWith?.let { throw it() }
            sent += track.title to timestamp
        }
    }

    private class Store(var value: String? = null) {
        val load: suspend () -> String? = { value }
        val save: suspend (String) -> Unit = { value = it }
    }

    private var clock = 1_000_000_000_000L
    private fun queue(store: Store) = FailedScrobbleQueue(store.load, store.save, nowMs = { clock })
    private fun track(title: String) = Track(id = title, title = title, artist = "Artist", album = "Album")
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun a_queued_listen_is_sent_once_and_the_queue_empties() = runTest {
        val q = queue(Store())
        val lfm = FakeScrobbler("lastfm")
        q.add("lastfm", track("One"), timestamp = 1700000000L, durationMs = 200_000, error = "offline")
        assertEquals(1, q.retry(mapOf("lastfm" to lfm)))
        assertEquals(listOf("One" to 1700000000L), lfm.sent)
        assertEquals(0, q.count())
        assertEquals(0, q.retry(mapOf("lastfm" to lfm)))
        assertEquals(1, lfm.sent.size)
    }

    @Test
    fun the_501st_add_drops_the_oldest() = runTest {
        val q = queue(Store())
        repeat(501) { q.add("lastfm", track("T$it"), it.toLong(), null, null) }
        assertEquals(500, q.count())
        val lfm = FakeScrobbler("lastfm")
        q.retry(mapOf("lastfm" to lfm))
        assertEquals("T1", lfm.sent.first().first)
        assertEquals("T500", lfm.sent.last().first)
    }

    @Test
    fun an_item_queued_14_days_ago_is_dropped_without_sending() = runTest {
        val q = queue(Store())
        q.add("lastfm", track("Old"), 1L, null, null)
        clock += 14 * day
        val lfm = FakeScrobbler("lastfm")
        assertEquals(0, q.retry(mapOf("lastfm" to lfm)))
        assertEquals(0, lfm.tries)
        assertEquals(0, q.count())
    }

    @Test
    fun an_item_failing_10_times_is_dropped() = runTest {
        val q = queue(Store())
        q.add("lastfm", track("Bad"), 1L, null, "first failure")
        val lfm = FakeScrobbler("lastfm", failWith = { ScrobbleSubmitException(false, "500") })
        repeat(8) { q.retry(mapOf("lastfm" to lfm)) }
        assertEquals(1, q.count())
        q.retry(mapOf("lastfm" to lfm))
        assertEquals(9, lfm.tries)
        assertEquals(0, q.count())
    }

    @Test
    fun a_holding_failure_keeps_the_item_and_stops_that_scrobblers_pass() = runTest {
        val store = Store()
        val q = queue(store)
        q.add("lastfm", track("A"), 1L, null, null)
        q.add("lastfm", track("B"), 2L, null, null)
        val lfm = FakeScrobbler("lastfm", failWith = { ScrobbleSubmitException(true, "key refused") })
        repeat(12) { q.retry(mapOf("lastfm" to lfm)) }
        assertEquals(12, lfm.tries)
        assertEquals(2, q.count())
        assertTrue(store.value!!.contains("\"attempts\":1"))
        assertTrue(!store.value!!.contains("\"attempts\":2"))
    }

    @Test
    fun a_scrobbler_that_isnt_enabled_keeps_its_items() = runTest {
        val q = queue(Store())
        q.add("librefm", track("A"), 1L, null, null)
        val libre = FakeScrobbler("librefm", enabled = false)
        assertEquals(0, q.retry(mapOf("librefm" to libre)))
        assertEquals(0, libre.tries)
        assertEquals(1, q.count("librefm"))
        // A scrobbler the app doesn't know (yet) keeps them too.
        assertEquals(0, q.retry(mapOf()))
        assertEquals(1, q.count("librefm"))
    }

    @Test
    fun a_pass_for_one_scrobbler_leaves_the_others_items() = runTest {
        val q = queue(Store())
        q.add("listenbrainz", track("LB"), 1L, null, null)
        q.add("lastfm", track("LFM"), 2L, null, null)
        val lfm = FakeScrobbler("lastfm")
        val lb = FakeScrobbler("listenbrainz")
        assertEquals(1, q.retry(mapOf("lastfm" to lfm, "listenbrainz" to lb), only = "lastfm"))
        assertEquals(0, lb.tries)
        assertEquals(1, q.count("listenbrainz"))
        assertEquals(0, q.count("lastfm"))
    }

    @Test
    fun two_passes_together_send_each_item_once() = runTest {
        val q = queue(Store())
        repeat(5) { q.add("lastfm", track("T$it"), it.toLong(), null, null) }
        val lfm = FakeScrobbler("lastfm", slow = true)
        val map = mapOf("lastfm" to lfm)
        val sent = listOf(async { q.retry(map) }, async { q.retry(map) }).awaitAll()
        assertEquals(5, sent.sum())
        assertEquals(5, lfm.sent.size)
        assertEquals(5, lfm.sent.map { it.first }.toSet().size)
    }

    @Test
    fun a_stored_value_that_doesnt_parse_is_an_empty_queue() = runTest {
        val store = Store("garbage")
        val q = queue(store)
        assertEquals(0, q.count())
        q.add("lastfm", track("A"), 1L, null, null)
        assertEquals(1, q.count())
        assertTrue(store.value!!.startsWith("["))
    }

    @Test
    fun the_retry_resends_the_stored_identity() = runTest {
        val q = queue(Store())
        val t = Track(
            id = "x", title = "Song", artist = "Act", album = "LP",
            recordingMbid = "rec", releaseMbid = "rel", artistMbid = "art", isrc = "USABC1234567",
        )
        q.add("listenbrainz", t, 42L, 123_000L, null)
        var got: Triple<Track, Long, Long?>? = null
        val lb = object : Scrobbler {
            override val id = "listenbrainz"
            override val displayName = "LB"
            override suspend fun isEnabled() = true
            override suspend fun sendNowPlaying(track: Track, durationMs: Long?) {}
            override suspend fun submitScrobble(track: Track, timestamp: Long, durationMs: Long?) {
                got = Triple(track, timestamp, durationMs)
            }
        }
        q.retry(mapOf("listenbrainz" to lb))
        val (sentTrack, ts, dur) = got!!
        assertEquals(42L, ts)
        assertEquals(123_000L, dur)
        assertEquals("Song", sentTrack.title)
        assertEquals("Act", sentTrack.artist)
        assertEquals("LP", sentTrack.album)
        assertEquals("rec", sentTrack.recordingMbid)
        assertEquals("rel", sentTrack.releaseMbid)
        assertEquals("art", sentTrack.artistMbid)
        assertEquals("USABC1234567", sentTrack.isrc)
    }
}
