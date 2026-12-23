package com.parachord.android.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PrePlayTracker] (PlaybackService pre-play listener used by
 * `FastFailPrePlayLoadErrorHandlingPolicy`).
 */
class PrePlayTrackerTest {

    @Test
    fun `tracks pre-play state across media transitions, ready, playing, and idle`() {
        val tracker = PrePlayTracker()
        assertTrue(tracker.isPrePlay)

        tracker.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertTrue(tracker.isPrePlay)

        tracker.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(tracker.isPrePlay)

        tracker.onMediaItemTransition(MediaItem.EMPTY, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertTrue(tracker.isPrePlay)

        tracker.onIsPlayingChanged(true)
        assertFalse(tracker.isPrePlay)

        // Pausing mid-track keeps prePlay = false until IDLE or item transition.
        tracker.onIsPlayingChanged(false)
        assertFalse(tracker.isPrePlay)

        tracker.onPlaybackStateChanged(Player.STATE_IDLE)
        assertTrue(tracker.isPrePlay)
    }
}
