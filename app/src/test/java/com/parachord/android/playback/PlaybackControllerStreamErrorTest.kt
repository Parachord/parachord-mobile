package com.parachord.android.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.handlers.ExternalPlaybackHandler
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.android.playback.handlers.PluginStreamHandler
import com.parachord.android.resolver.trackKey
import com.parachord.shared.playback.StaleFailure
import com.parachord.shared.playback.StreamFailureKind
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ExoPlayer failing an `html5Stream` track before it played (#980): a server
 * that answered without audio re-asks the plug-in once; a fresh source
 * replays the track, nothing new plays the next source with no notice, and
 * anything else is the player's existing failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerStreamErrorTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var f: PlaybackControllerFixture
    private val stream = mockk<PluginStreamHandler>(relaxed = true)
    private val item = mockk<MediaItem>(relaxed = true)

    private val navTrack = TrackEntity(
        id = "t1", title = "Pyramid Song", artist = "Radiohead",
        resolver = "subsonic", sourceUrl = "subsonic:track:old",
    )
    private val next = TrackEntity(id = "t2", title = "Other", artist = "Band", resolver = "localfiles")

    private val subsonic = ResolvedSource(
        url = "subsonic:track:old", sourceType = "subsonic", resolver = "subsonic", pluginTrackId = "old", confidence = 0.95,
    )
    private val spotify = ResolvedSource(
        url = "spotify:track:x", sourceType = "spotify", resolver = "spotify", spotifyId = "x", confidence = 0.95,
    )

    private val notAudio = PlaybackException("not audio", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        f = PlaybackControllerFixture()
        every { f.router.getPluginStreamHandler() } returns stream
        every { f.router.getPluginDrmHandler() } returns mockk(relaxed = true)
        every { f.router.isHtml5StreamResolver(any()) } answers { firstArg<String?>() == "subsonic" }
        every { stream.canHandle(any()) } answers { firstArg<TrackEntity>().resolver == "subsonic" }
        every { stream.serviceName("subsonic") } returns "Subsonic"
        every { f.trackResolverCache.trackSources } returns
            MutableStateFlow(mapOf(trackKey(navTrack.title, navTrack.artist) to listOf(subsonic, spotify)))
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers { firstArg<List<ResolvedSource>>().firstOrNull() }
        coEvery { f.router.route(any()) } returns PlaybackAction.ExoPlayerItem(item)
        // ExoPlayer had the track and failed it.
        f.stateHolder.update { copy(currentTrack = navTrack) }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun run() = dispatcher.scheduler.runCurrent()

    @Test
    fun `nothing new from the plug-in plays the next source with no notice`() {
        coEvery { stream.recoverAfterPlayerError(any(), StreamFailureKind.NOT_AUDIO, true) } returns StaleFailure.NextSource
        val notices = mutableListOf<PlaybackNotice>()
        val collecting = CoroutineScope(dispatcher).launch { f.controller.notices.collect { notices += it } }

        assertTrue(f.controller.onStreamPlayerError(notAudio, 0, 0))
        run()

        coVerify(exactly = 1) { f.router.route(match { it.id == "t1" && it.resolver == "spotify" }) }
        coVerify(exactly = 0) { f.router.route(match { it.resolver == "subsonic" }) }
        assertTrue(notices.isEmpty())
        assertNull(f.stateHolder.state.value.playbackError)
        collecting.cancel()
    }

    @Test
    fun `a fresh source replays the track`() {
        coEvery { stream.recoverAfterPlayerError(any(), any(), any()) } returns
            StaleFailure.Replay(subsonic.copy(url = "subsonic:track:new", pluginTrackId = "new"))

        assertTrue(f.controller.onStreamPlayerError(notAudio, 0, 0))
        run()

        coVerify(exactly = 1) { f.router.route(match { it.id == "t1" && it.resolver == "subsonic" }) }
        coVerify(exactly = 0) { f.router.route(match { it.resolver == "spotify" }) }
    }

    @Test
    fun `a plug-in that could not be asked stops with the start-failed message`() {
        coEvery { stream.recoverAfterPlayerError(any(), any(), any()) } returns StaleFailure.StartFailed

        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()

        coVerify(exactly = 0) { f.router.route(any()) }
        assertNotNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `a recovery with nothing to offer is the player's existing failure`() {
        coEvery { stream.recoverAfterPlayerError(any(), any(), any()) } returns null

        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()

        coVerify(exactly = 0) { f.router.route(any()) }
        assertNotNull(f.controller.pendingLoad)
    }

    @Test
    fun `a failure that isn't stale is left to the existing path`() {
        val offline = PlaybackException("net", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertFalse(f.controller.onStreamPlayerError(offline, 0, 0))
        run()
        coVerify(exactly = 0) { stream.recoverAfterPlayerError(any(), any(), any()) }
    }

    @Test
    fun `a track that already played is left to the existing path`() {
        f.controller.onLocalTrackPlaying()
        run()
        assertFalse(f.controller.onStreamPlayerError(notAudio, 0, 0))
        coVerify(exactly = 1) { stream.trackPlayed("t1") }
    }

    @Test
    fun `a play asked for during the re-ask starts no other source`() {
        val reask = CompletableDeferred<StaleFailure?>()
        coEvery { stream.recoverAfterPlayerError(any(), any(), any()) } coAnswers { reask.await() }

        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()
        f.controller.playTrack(next)
        run()
        reask.complete(StaleFailure.NextSource)
        run()

        coVerify(exactly = 0) { f.router.route(match { it.id == "t1" }) }
        coVerify(exactly = 1) { f.router.route(match { it.id == "t2" }) }
    }

    // ── The foreground across a background recovery (#614) ──
    // No Parachord screen shows in these tests (CurrentActivityHolder is empty).

    private fun pendingReask(): CompletableDeferred<StaleFailure?> {
        val reask = CompletableDeferred<StaleFailure?>()
        coEvery { stream.recoverAfterPlayerError(any(), any(), any()) } coAnswers { reask.await() }
        return reask
    }

    @Test
    fun `the foreground is held during the re-ask and released when it leaves the failure to the player`() {
        val reask = pendingReask()
        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()
        assertTrue("held while the plug-in is asked", f.controller.holdsForegroundForPlay)

        reask.complete(null)
        run()
        assertFalse(f.controller.holdsForegroundForPlay)
    }

    @Test
    fun `a replay that does not start releases the held foreground`() {
        val reask = pendingReask()
        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()
        assertTrue(f.controller.holdsForegroundForPlay)
        // The fixture has no ExoPlayer, so the replay's local route plays nothing.
        reask.complete(StaleFailure.Replay(subsonic.copy(url = "subsonic:track:new", pluginTrackId = "new")))
        run()
        coVerify(exactly = 1) { f.router.route(match { it.id == "t1" }) }
        assertFalse(f.controller.holdsForegroundForPlay)
    }

    @Test
    fun `the next source takes the held foreground over and starts where the play failed`() {
        val external = mockk<ExternalPlaybackHandler>(relaxed = true)
        coEvery { f.router.route(any()) } answers {
            if (firstArg<TrackEntity>().resolver == "spotify") PlaybackAction.ExternalPlayback(external)
            else PlaybackAction.ExoPlayerItem(item)
        }
        val reask = pendingReask()
        f.controller.onStreamPlayerError(notAudio, 30_000, 200_000)
        run()
        assertTrue(f.controller.holdsForegroundForPlay)

        reask.complete(StaleFailure.NextSource)
        run()
        coVerify(exactly = 1) { f.router.route(match { it.id == "t1" && it.resolver == "spotify" }) }
        coVerify(exactly = 1) { external.startsAt(30_000) }
        assertFalse("external playback owns it now", f.controller.holdsForegroundForPlay)
    }

    @Test
    fun `a superseded recovery with nothing starting releases the held foreground`() {
        val reask = pendingReask()
        f.controller.onStreamPlayerError(notAudio, 0, 0)
        run()
        assertTrue(f.controller.holdsForegroundForPlay)
        // The current track changed without a play (the queue was cleared).
        f.stateHolder.update { copy(currentTrack = next) }
        reask.complete(StaleFailure.NextSource)
        run()
        coVerify(exactly = 0) { f.router.route(any()) }
        assertFalse(f.controller.holdsForegroundForPlay)
    }

    @Test
    fun `a second playing report does not clear the attempt again`() {
        f.controller.onLocalTrackPlaying()
        f.controller.onLocalTrackPlaying()
        run()
        coVerify(exactly = 1) { stream.trackPlayed("t1") }
    }
}
