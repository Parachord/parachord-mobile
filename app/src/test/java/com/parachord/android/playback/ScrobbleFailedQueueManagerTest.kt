package com.parachord.android.playback

import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.model.Track
import com.parachord.shared.playback.scrobbler.FailedScrobbleQueue
import com.parachord.shared.playback.scrobbler.ScrobbleManager
import com.parachord.shared.playback.scrobbler.ScrobbleState
import com.parachord.shared.playback.scrobbler.ScrobbleSubmitException
import com.parachord.shared.playback.scrobbler.Scrobbler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.Collections

/**
 * #718: the manager queues every listen a scrobbler didn't take, and sends that
 * scrobbler's queue once a scrobble to it goes through.
 */
class ScrobbleFailedQueueManagerTest {

    private class FakeScrobbler(override val id: String) : Scrobbler {
        override val displayName = id
        /** Titles submitted (successfully or not), in order. */
        val tried: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var fail: ((Track) -> Exception?) = { null }
        override suspend fun isEnabled() = true
        override suspend fun sendNowPlaying(track: Track, durationMs: Long?) {}
        override suspend fun submitScrobble(track: Track, timestamp: Long, durationMs: Long?) {
            tried += track.title
            fail(track)?.let { throw it }
            sent += track.title
        }
    }

    @Volatile private var stored: String? = null
    private val queue = FailedScrobbleQueue(load = { stored }, save = { stored = it })
    private val scrobbler = FakeScrobbler("lastfm")
    private val notices = com.parachord.shared.playback.scrobbler.ScrobblerSignInNotices()
    private val state = MutableStateFlow(ScrobbleState(currentTrack = null, isPlaying = false, position = 0, duration = 0))

    private val manager = ScrobbleManager(
        settingsStore = mockk { every { scrobblingEnabled } returns flowOf(true) },
        playbackStateFlow = state,
        scrobblers = setOf(scrobbler),
        trackDao = mockk(relaxed = true),
        mbidEnrichment = mockk<MbidEnrichmentService> {
            coEvery { getCanonicalNames(any(), any()) } returns null
            coEvery { getRecordingMbid(any(), any(), any()) } returns null
            coEvery { lookupRecordingMbid(any(), any(), any(), any()) } returns com.parachord.shared.metadata.RecordingMbidLookup.NotFound
        },
        failedQueue = queue,
        signInNotices = notices,
    )

    private val song = Track(id = "t1", title = "Live", artist = "Act", recordingMbid = "m1", releaseMbid = "r1")

    /** Start observing, let the launch retry finish, then play [song] past its threshold. */
    private suspend fun playPastThreshold() {
        state.value = ScrobbleState(song, isPlaying = true, position = 0, duration = 200_000)
        delay(150)
        state.value = ScrobbleState(song, isPlaying = true, position = 120_000, duration = 200_000)
    }

    private suspend fun until(timeoutMs: Long = 3_000, check: suspend () -> Boolean) = withTimeout(timeoutMs) {
        while (!check()) delay(20)
    }

    @Test
    fun aPlainIOExceptionFromASubmitIsQueued() = runBlocking {
        scrobbler.fail = { IOException("offline") }
        manager.startObserving()
        delay(200)
        playPastThreshold()
        until { queue.count("lastfm") == 1 }
        assertEquals(1, queue.count("lastfm"))
    }

    @Test
    fun aSucceedingSubmitSendsThatScrobblersQueue() = runBlocking {
        manager.startObserving()
        delay(200)
        queue.add("lastfm", Track(id = "q", title = "Queued", artist = "Act"), 100L, 180_000L, "offline")
        playPastThreshold()
        until { scrobbler.sent.size == 2 }
        assertEquals(listOf("Live", "Queued"), scrobbler.sent.toList())
        assertEquals(0, queue.count())
    }

    @Test
    fun theRetryPassesOwnSendsDontStartAnotherPass() = runBlocking {
        manager.startObserving()
        delay(200)
        queue.add("lastfm", Track(id = "a", title = "A", artist = "Act"), 1L, null, null)
        queue.add("lastfm", Track(id = "b", title = "B", artist = "Act"), 2L, null, null)
        scrobbler.fail = { t -> if (t.title == "A") ScrobbleSubmitException(false, "500") else null }
        playPastThreshold()
        until { "B" in scrobbler.sent }
        delay(500)
        // One pass: A tried once (kept), B sent. A second pass, started by B's
        // send, would have tried A again.
        assertEquals(1, scrobbler.tried.count { it == "A" })
        assertEquals(1, queue.count("lastfm"))
    }

    @Test
    fun startingSendsWhatWasQueuedBefore() = runBlocking {
        queue.add("lastfm", Track(id = "q", title = "FromLastRun", artist = "Act"), 1L, null, null)
        manager.startObserving()
        until { scrobbler.sent.isNotEmpty() }
        assertEquals(listOf("FromLastRun"), scrobbler.sent.toList())
    }

    @Test
    fun retryQueuedSendsOneScrobblersItems() = runBlocking {
        queue.add("listenbrainz", Track(id = "x", title = "Other", artist = "Act"), 1L, null, null)
        queue.add("lastfm", Track(id = "y", title = "Mine", artist = "Act"), 2L, null, null)
        manager.retryQueued("lastfm")
        until { scrobbler.sent.isNotEmpty() }
        assertEquals(1, queue.count("listenbrainz"))
        assertEquals(0, queue.count("lastfm"))
    }

    @Test
    fun aHeldFailureFromAnotherServiceMarksItRejectedAndASuccessClearsIt() = runBlocking {
        val lb = FakeScrobbler("listenbrainz")
        val m = managerFor(lb)
        lb.fail = { ScrobbleSubmitException(true, "HTTP 401") }
        m.startObserving()
        delay(200)
        playPastThreshold()
        until { "listenbrainz" in notices.rejected.value }
        lb.fail = { null }
        state.value = ScrobbleState(null, false, 0, 0)
        val next = Track(id = "t2", title = "Next", artist = "Act", recordingMbid = "m2", releaseMbid = "r2")
        state.value = ScrobbleState(next, isPlaying = true, position = 0, duration = 200_000)
        delay(150)
        state.value = ScrobbleState(next, isPlaying = true, position = 120_000, duration = 200_000)
        until { notices.rejected.value.isEmpty() }
    }

    @Test
    fun aHeldFailureFromLastFmIsNotMarked() = runBlocking {
        scrobbler.fail = { ScrobbleSubmitException(true, "key refused") }
        manager.startObserving()
        delay(200)
        playPastThreshold()
        until { queue.count("lastfm") == 1 }
        assertEquals(emptySet<String>(), notices.rejected.value)
    }

    @Test
    fun aHeldFailureFromLibreFmIsNotMarked() = runBlocking {
        val fm = FakeScrobbler("librefm")
        fm.fail = { ScrobbleSubmitException(true, "error 9") }
        val m = managerFor(fm)
        m.startObserving()
        delay(200)
        playPastThreshold()
        until { queue.count("librefm") == 1 }
        assertEquals(emptySet<String>(), notices.rejected.value)
    }

    @Test
    fun retryQueuedAfterANewSignInClearsTheRejection() {
        notices.markRejected("listenbrainz")
        manager.retryQueued("listenbrainz")
        assertEquals(emptySet<String>(), notices.rejected.value)
    }

    private fun managerFor(s: Scrobbler) = ScrobbleManager(
        settingsStore = mockk { every { scrobblingEnabled } returns flowOf(true) },
        playbackStateFlow = state,
        scrobblers = setOf(s),
        trackDao = mockk(relaxed = true),
        mbidEnrichment = mockk<MbidEnrichmentService> {
            coEvery { getCanonicalNames(any(), any()) } returns null
            coEvery { getRecordingMbid(any(), any(), any()) } returns null
            coEvery { lookupRecordingMbid(any(), any(), any(), any()) } returns com.parachord.shared.metadata.RecordingMbidLookup.NotFound
        },
        failedQueue = queue,
        signInNotices = notices,
    )
}
