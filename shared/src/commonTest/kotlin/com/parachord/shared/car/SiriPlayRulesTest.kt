package com.parachord.shared.car

import com.parachord.shared.model.Track
import com.parachord.shared.playback.PLAY_ALL_START
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Siri's "play" does to the queue (#932). */
class SiriPlayRulesTest {
    private fun action(
        kind: CarVoiceKind, next: Boolean = false, last: Boolean = false, current: Boolean = true, playing: Boolean = false,
    ) = siriPlayAction(kind, next = next, last = last, hasCurrentTrack = current, isPlaying = playing)

    @Test
    fun `carrying on never pauses what is playing`() {
        assertEquals(SiriPlayAction.KEEP_PLAYING, action(CarVoiceKind.RESUME, playing = true))
        assertEquals(SiriPlayAction.RESUME, action(CarVoiceKind.RESUME))
        // The queue went away between Siri's two calls: play something.
        assertEquals(SiriPlayAction.PLAY_NOW, action(CarVoiceKind.RESUME, current = false))
    }

    @Test
    fun `next and last join the queue when there is one`() {
        assertEquals(SiriPlayAction.PLAY_NEXT, action(CarVoiceKind.ARTIST, next = true))
        assertEquals(SiriPlayAction.PLAY_LAST, action(CarVoiceKind.ARTIST, last = true))
        assertEquals(SiriPlayAction.PLAY_NOW, action(CarVoiceKind.ARTIST, next = true, current = false))
        assertEquals(SiriPlayAction.PLAY_NOW, action(CarVoiceKind.ARTIST, last = true, current = false))
        assertEquals(SiriPlayAction.PLAY_NOW, action(CarVoiceKind.ARTIST, playing = true))
    }

    @Test
    fun `shuffle picks where to start`() {
        val request = CarPlayRequest(listOf(Track(id = "1", title = "T", artist = "A")), 0, null)
        assertEquals(request, siriShuffled(request, shuffle = false))
        assertEquals(request.copy(startIndex = PLAY_ALL_START, shuffle = true), siriShuffled(request, shuffle = true))
    }
}
