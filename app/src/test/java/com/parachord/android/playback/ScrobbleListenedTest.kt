package com.parachord.android.playback

import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.metadata.RecordingMbidLookup
import com.parachord.shared.model.Track
import com.parachord.shared.playback.scrobbler.ScrobbleManager
import com.parachord.shared.playback.scrobbler.ScrobbleState
import com.parachord.shared.playback.scrobbler.Scrobbler
import com.parachord.shared.settings.SettingsStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections

/** #977: `listened` fires at the scrobble threshold whether or not scrobbling is on. */
class ScrobbleListenedTest {

    private class RecordingScrobbler : Scrobbler {
        override val id = "fake"
        override val displayName = "Fake"
        val scrobbles: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        override suspend fun isEnabled() = true
        override suspend fun sendNowPlaying(track: Track, durationMs: Long?) {}
        override suspend fun submitScrobble(track: Track, timestamp: Long, durationMs: Long?) { scrobbles += timestamp }
    }

    private val scrobbler = RecordingScrobbler()
    private val enabled = MutableStateFlow(true)
    private val state = MutableStateFlow(ScrobbleState(currentTrack = null, isPlaying = false, position = 0, duration = 0))

    private val manager = ScrobbleManager(
        settingsStore = mockk<SettingsStore> { every { scrobblingEnabled } returns enabled },
        playbackStateFlow = state,
        scrobblers = setOf(scrobbler),
        trackDao = mockk(relaxed = true),
        mbidEnrichment = mockk<MbidEnrichmentService> {
            coEvery { getCanonicalNames(any(), any()) } returns null
            coEvery { getRecordingMbid(any(), any(), any()) } returns null
            coEvery { lookupRecordingMbid(any(), any(), any(), any()) } returns RecordingMbidLookup.NotFound
        },
    )

    private val song = Track(id = "t1", title = "Another Beautiful Day", artist = "Courtney Barnett", recordingMbid = "m1")

    private suspend fun emit(s: ScrobbleState) {
        state.value = s
        delay(150)
    }

    /** Plays a 200 s track (threshold 100 s) through [positions]; returns the listened emissions. */
    private suspend fun playThrough(vararg positions: Long): List<Track> {
        val seen = Collections.synchronizedList(mutableListOf<Track>())
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
            manager.listened.collect { seen += it }
        }
        manager.startObserving()
        emit(ScrobbleState(song, isPlaying = true, position = 0, duration = 200_000))
        for (p in positions) emit(ScrobbleState(song, isPlaying = true, position = p, duration = 200_000))
        delay(300)
        collector.cancel()
        return seen.toList()
    }

    @Test fun `listened fires at the threshold with scrobbling on`() = runBlocking {
        assertEquals(listOf(song), playThrough(99_000, 100_000))
        assertEquals(1, scrobbler.scrobbles.size)
    }

    @Test fun `listened fires at the threshold with scrobbling off and nothing is scrobbled`() = runBlocking {
        enabled.value = false
        assertEquals(listOf(song), playThrough(99_000, 100_000))
        assertEquals(0, scrobbler.scrobbles.size)
    }

    @Test fun `listened fires once per play`() = runBlocking {
        assertEquals(1, playThrough(100_000, 120_000, 150_000, 199_000).size)
    }

    @Test fun `a continued scrobbled listen does not fire listened`() = runBlocking {
        manager.continueScrobbledListen(song.id)
        assertEquals(0, playThrough(100_000, 120_000).size)
        assertEquals(0, scrobbler.scrobbles.size)
    }

    @Test fun `turning scrobbling on after the threshold does not scrobble that play`() = runBlocking {
        enabled.value = false
        assertEquals(1, playThrough(100_000).size)
        enabled.value = true
        emit(ScrobbleState(song, isPlaying = true, position = 150_000, duration = 200_000))
        delay(300)
        assertEquals(0, scrobbler.scrobbles.size)
    }

    @Test fun `scrobbling switched off mid-track still counts the listen`() = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<Track>())
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
            manager.listened.collect { seen += it }
        }
        manager.startObserving()
        emit(ScrobbleState(song, isPlaying = true, position = 0, duration = 200_000))
        emit(ScrobbleState(song, isPlaying = true, position = 50_000, duration = 200_000))
        enabled.value = false
        delay(150)
        emit(ScrobbleState(song, isPlaying = true, position = 100_000, duration = 200_000))
        delay(300)
        collector.cancel()
        assertEquals(1, seen.size)
        assertEquals(0, scrobbler.scrobbles.size)
    }
}
