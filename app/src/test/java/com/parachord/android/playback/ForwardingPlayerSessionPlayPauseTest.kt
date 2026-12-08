package com.parachord.android.playback

import android.app.Application
import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The media session's play and pause on the local player (lock screen,
 * headphones, the car) reach ExoPlayer without `togglePlayPause`, so the
 * forwarding player tells the controller ([PlaybackController.onSessionPlayPause])
 * and skips the resume when the listener started something else instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ForwardingPlayerSessionPlayPauseTest {

    private fun wrapper(
        external: Boolean = false,
        needsLoad: Boolean = false,
        listenerTakesResume: Boolean = false,
        controllerExternal: Boolean = external,
        stateHolder: PlaybackStateHolder = PlaybackStateHolder().apply { update { copy(isPlaying = true) } },
    ):
        Triple<PlaybackService.ExternalPlaybackForwardingPlayer, androidx.media3.exoplayer.ExoPlayer, PlaybackController> {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.playbackState } returns Player.STATE_READY
        every { delegate.isCommandAvailable(any()) } returns true
        val controller = mockk<PlaybackController>(relaxed = true)
        every { controller.needsLoadOnPlay } returns needsLoad
        every { controller.wasRecentlyUserPaused() } returns false
        every { controller.onSessionPlayPause(true) } returns listenerTakesResume
        every { controller.isExternalPlaybackActive } returns controllerExternal
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.externalMode = external
        return Triple(wrapper, delegate, controller)
    }

    @Test fun `a session play the listener takes doesn't resume ExoPlayer`() {
        val (wrapper, delegate, controller) = wrapper(listenerTakesResume = true)
        wrapper.play()
        verify(exactly = 1) { controller.onSessionPlayPause(true) }
        verify(exactly = 0) { delegate.play() }
    }

    @Test fun `a session play the listener leaves resumes ExoPlayer`() {
        val (wrapper, delegate, controller) = wrapper()
        wrapper.play()
        verify(exactly = 1) { controller.onSessionPlayPause(true) }
        verify(exactly = 1) { delegate.play() }
    }

    @Test fun `a session pause is told to the controller and pauses ExoPlayer`() {
        val (wrapper, delegate, controller) = wrapper()
        wrapper.pause()
        verify(exactly = 1) { controller.onSessionPlayPause(false) }
        verify(exactly = 1) { delegate.pause() }
    }

    @Test fun `a play waiting for a load and external mode go through togglePlayPause only`() {
        val (loadWrapper, _, loadController) = wrapper(needsLoad = true)
        loadWrapper.play()
        verify(exactly = 0) { loadController.onSessionPlayPause(any()) }

        val (extWrapper, _, extController) = wrapper(external = true)
        extWrapper.pause()
        extWrapper.play()
        verify(exactly = 0) { extController.onSessionPlayPause(any()) }
    }

    @Test fun `external mode left on while the controller is already local sends play and pause to ExoPlayer`() {
        val (wrapper, delegate, controller) = wrapper()
        wrapper.externalMode = true
        // The controller's own ctrl.play() for a local track, arriving before
        // the external-mode-off intent: togglePlayPause would answer it with
        // ctrl.play() again, on the main thread, forever (an ANR on a Pixel 9a).
        wrapper.play()
        verify(exactly = 0) { controller.togglePlayPause() }
        verify(exactly = 1) { delegate.play() }
        wrapper.pause()
        verify(exactly = 0) { controller.togglePlayPause() }
        verify(exactly = 1) { delegate.pause() }
    }

    // ── External mode left on while the controller is local (#550 idle
    //    timeout, a LEAVE_EXTERNAL failure, Listen Along's hold) ─────────

    @Test fun `a play on a track waiting for a load still goes to togglePlayPause once`() {
        val (wrapper, delegate, controller) = wrapper(external = true, controllerExternal = false, needsLoad = true)
        // The session answers a play on an idle player with prepare(), then play().
        wrapper.prepare()
        wrapper.play()
        verify(exactly = 1) { controller.togglePlayPause() }
        verify(exactly = 0) { delegate.play() }
        verify(exactly = 0) { delegate.prepare() }
    }

    @Test fun `a play the listener holds is told to it and doesn't resume ExoPlayer`() {
        val (wrapper, delegate, controller) = wrapper(external = true, controllerExternal = false, listenerTakesResume = true)
        wrapper.play()
        verify(exactly = 1) { controller.onSessionPlayPause(true) }
        verify(exactly = 0) { controller.togglePlayPause() }
        verify(exactly = 0) { delegate.play() }
    }

    @Test fun `a play with no slot and a local controller goes to ExoPlayer once and never loops`() {
        val (wrapper, delegate, controller) = wrapper(external = true, controllerExternal = false)
        wrapper.play()
        verify(exactly = 1) { delegate.play() }
        verify(exactly = 0) { controller.togglePlayPause() }
    }

    @Test fun `external mode on both sides sends play and pause to togglePlayPause`() {
        val state = PlaybackStateHolder().apply { update { copy(isPlaying = true) } }
        val (wrapper, delegate, controller) = wrapper(external = true, stateHolder = state)
        wrapper.pause()
        state.update { copy(isPlaying = false) }
        wrapper.play()
        verify(exactly = 2) { controller.togglePlayPause() }
        verify(exactly = 0) { delegate.play() }
        verify(exactly = 0) { delegate.pause() }
    }

    @Test fun `an external play while the engine plays doesn't toggle it to pause`() {
        // Android Auto's autoplay arriving after playback already resumed.
        val (wrapper, delegate, controller) = wrapper(external = true)
        wrapper.play()
        verify(exactly = 0) { controller.togglePlayPause() }
        verify(exactly = 0) { delegate.play() }
    }

    @Test fun `an external pause while paused doesn't toggle it to play`() {
        val (wrapper, _, controller) = wrapper(external = true, stateHolder = PlaybackStateHolder())
        wrapper.pause()
        verify(exactly = 0) { controller.togglePlayPause() }
    }

    @Test fun `a session play that comes back during togglePlayPause goes to ExoPlayer once`() {
        // A user's play while paused; the controller's own play echoes back.
        val (wrapper, delegate, controller) = wrapper(external = true, stateHolder = PlaybackStateHolder())
        var calls = 0
        every { controller.togglePlayPause() } answers {
            calls++
            // The controller's play echoed synchronously through the session.
            wrapper.play()
        }
        wrapper.play()
        assertEquals(1, calls)
        verify(exactly = 1) { delegate.play() }
    }

    @Test fun `sessionPlayPauseAction reports a user's resume and pause only`() {
        assertEquals(UserPlaybackAction.RESUME, sessionPlayPauseAction(play = true, isPlaying = false, isPlayStarting = false))
        // The controller's own play coming back through the session.
        assertNull(sessionPlayPauseAction(play = true, isPlaying = false, isPlayStarting = true))
        assertNull(sessionPlayPauseAction(play = true, isPlaying = true, isPlayStarting = false))
        assertEquals(UserPlaybackAction.PAUSE, sessionPlayPauseAction(play = false, isPlaying = true, isPlayStarting = false))
        assertNull(sessionPlayPauseAction(play = false, isPlaying = false, isPlayStarting = false))
    }

    private fun voiceMissWrapper(external: Boolean, now: Long = 100L): Pair<PlaybackService.ExternalPlaybackForwardingPlayer, androidx.media3.exoplayer.ExoPlayer> {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.playbackState } returns Player.STATE_READY
        every { delegate.isCommandAvailable(any()) } returns true
        val controller = mockk<PlaybackController>(relaxed = true)
        every { controller.needsLoadOnPlay } returns false
        every { controller.wasRecentlyUserPaused() } returns false
        every { controller.onSessionPlayPause(true) } returns false
        every { controller.isExternalPlaybackActive } returns false
        val w = PlaybackService.ExternalPlaybackForwardingPlayer(
            delegate, controller, PlaybackStateHolder(),
            callerIsExternalController = { external }, nowMs = { now },
        )
        w.swallowPlayUntilMs = 1_000L
        return w to delegate
    }

    @Test fun `after a voice miss the car's play within the window is swallowed once`() {
        val (w, delegate) = voiceMissWrapper(external = true)
        w.play()
        verify(exactly = 0) { delegate.play() }
        w.play()
        verify(exactly = 1) { delegate.play() }
    }

    @Test fun `after a voice miss a play from an own or unidentified caller is not swallowed`() {
        val (w, delegate) = voiceMissWrapper(external = false)
        w.play()
        verify(exactly = 1) { delegate.play() }
    }

    @Test fun `after a voice miss a seek ends the window`() {
        val (w, delegate) = voiceMissWrapper(external = true)
        w.seekTo(5_000L)
        w.play()
        verify(exactly = 1) { delegate.play() }
    }

    @Test fun `a play after the window is not swallowed`() {
        val (w, delegate) = voiceMissWrapper(external = true, now = 2_000L)
        w.play()
        verify(exactly = 1) { delegate.play() }
    }

    private fun voiceEchoWrapper(external: Boolean, playing: Boolean = false, now: Long = 100L): Triple<PlaybackService.ExternalPlaybackForwardingPlayer, androidx.media3.exoplayer.ExoPlayer, PlaybackController> {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.playbackState } returns Player.STATE_IDLE
        every { delegate.isCommandAvailable(any()) } returns true
        val controller = mockk<PlaybackController>(relaxed = true)
        every { controller.needsLoadOnPlay } returns false
        every { controller.wasRecentlyUserPaused() } returns false
        every { controller.onSessionPlayPause(true) } returns false
        every { controller.isExternalPlaybackActive } returns true
        val holder = PlaybackStateHolder()
        holder.update { copy(isPlaying = playing) }
        val w = PlaybackService.ExternalPlaybackForwardingPlayer(
            delegate, controller, holder,
            callerIsExternalController = { external }, nowMs = { now },
        )
        w.externalMode = true
        return Triple(w, delegate, controller)
    }

    private val snapshot = listOf(
        androidx.media3.common.MediaItem.Builder().setMediaId("q0").setUri("spotify:track:x").build(),
        androidx.media3.common.MediaItem.Builder().setMediaId("q1").setUri("").build(),
    )

    @Test fun `after a voice miss the car's set items prepare and seek leave ExoPlayer untouched`() {
        val (w, delegate, controller) = voiceEchoWrapper(external = true)
        w.ignoreItemsUntilMs = 1_000L
        w.swallowPlayUntilMs = 1_000L
        w.setMediaItems(snapshot.toMutableList(), 0, 0L)
        w.setMediaItems(snapshot.toMutableList(), true)
        w.prepare()
        w.seekToDefaultPosition()
        w.play()
        verify(exactly = 0) { delegate.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), any<Int>(), any<Long>()) }
        verify(exactly = 0) { delegate.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), any<Boolean>()) }
        verify(exactly = 0) { delegate.prepare() }
        verify(exactly = 0) { delegate.seekToDefaultPosition() }
        verify(exactly = 0) { delegate.play() }
        verify(exactly = 0) { controller.togglePlayPause() }
    }

    @Test fun `Parachord's own set items during the window still reach ExoPlayer`() {
        val (w, delegate, _) = voiceEchoWrapper(external = false)
        w.ignoreItemsUntilMs = 1_000L
        w.setMediaItems(snapshot.toMutableList(), 0, 0L)
        verify(exactly = 1) { delegate.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), 0, 0L) }
    }

    @Test fun `the play ends the ignored sequence so a later set is real`() {
        val (w, delegate, _) = voiceEchoWrapper(external = true)
        w.ignoreItemsUntilMs = 1_000L
        w.play()
        w.setMediaItems(snapshot.toMutableList(), 0, 0L)
        verify(exactly = 1) { delegate.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), 0, 0L) }
    }

    @Test fun `a voice resume while external playback plays swallows the toggle`() {
        val (w, _, controller) = voiceEchoWrapper(external = true, playing = true)
        w.ignoreItemsUntilMs = 1_000L
        w.swallowPlayUntilMs = 1_000L
        w.play()
        verify(exactly = 0) { controller.togglePlayPause() }
    }

    @Test fun `a voice resume while paused lets the play resume`() {
        val (w, _, controller) = voiceEchoWrapper(external = true, playing = false)
        w.ignoreItemsUntilMs = 1_000L
        w.play()
        verify(exactly = 1) { controller.togglePlayPause() }
    }
}
