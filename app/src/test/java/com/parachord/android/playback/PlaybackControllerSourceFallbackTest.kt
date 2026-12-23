package com.parachord.android.playback

import android.app.Application
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.drm.PluginDrmPlaybackException
import com.parachord.android.playback.handlers.EmbedPlaybackRefusedException
import com.parachord.android.playback.handlers.ExternalPlaybackHandler
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.android.playback.handlers.PlaybackStartFailedException
import com.parachord.android.playback.handlers.PluginStreamHandler
import com.parachord.android.playback.handlers.PluginStreamStartException
import com.parachord.android.resolver.trackKey
import com.parachord.shared.playback.AdvanceTrigger
import com.parachord.shared.playback.LoadOnPlay
import com.parachord.shared.playback.PLAY_START_FAILED_MESSAGE
import com.parachord.shared.playback.SoundCloudWidget
import com.parachord.shared.playback.checkPluginSettingsMessage
import com.parachord.shared.playback.drm.PluginDrmError
import com.parachord.shared.playback.drm.PluginDrmMessages
import com.parachord.shared.playback.drm.PluginDrmOutcome
import com.parachord.shared.playback.unreachableStreamServerMessage
import com.parachord.shared.resolver.ResolveReport
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * End-to-end tests for general pre-play terminal source fallback on [PlaybackController]:
 * Subsonic down, direct/localfiles/Spotify/Apple Music pre-play failures, multi-hop
 * fallbacks with cumulative excluded-resolver tracking, live re-resolve excluding all
 * failed resolvers, online advancing auto-skip (and Car 3-in-a-row stop), #1297 offline
 * stop, manual source switch rollback, and mid-song drop error reporting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PlaybackControllerSourceFallbackTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var f: PlaybackControllerFixture
    private val stream = mockk<PluginStreamHandler>(relaxed = true)
    private val spotifyHandler = mockk<ExternalPlaybackHandler>(relaxed = true)
    private val appleMusicHandler = mockk<ExternalPlaybackHandler>(relaxed = true)
    private val item = mockk<MediaItem>(relaxed = true)

    private val subsonicTrack = TrackEntity(
        id = "t1", title = "Pyramid Song", artist = "Radiohead",
        resolver = "subsonic", sourceUrl = "subsonic:track:1",
    )
    private val secondTrack = TrackEntity(
        id = "t2", title = "Everything", artist = "Radiohead",
        resolver = "spotify", sourceUrl = "spotify:track:t2", spotifyId = "t2", spotifyUri = "spotify:track:t2",
    )
    private val online = MutableStateFlow(true)
    private val cacheFlow = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    private val subsonicSrc = ResolvedSource(
        url = "subsonic:track:1", sourceType = "subsonic", resolver = "subsonic",
        pluginTrackId = "1", confidence = 0.95,
    )
    private val spotifySrc = ResolvedSource(
        url = "spotify:track:s1", sourceType = "spotify", resolver = "spotify",
        spotifyId = "s1", spotifyUri = "spotify:track:s1", confidence = 0.95,
    )
    private val appleMusicSrc = ResolvedSource(
        url = "https://music.apple.com/song/a1", sourceType = "applemusic", resolver = "applemusic",
        appleMusicId = "a1", confidence = 0.95,
    )

    private val netTimeout = PlaybackException(
        "timeout", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    )
    private val http503 = PlaybackException(
        "503",
        HttpDataSource.InvalidResponseCodeException(
            503, null, null, emptyMap(),
            DataSpec(Uri.parse("https://nav.example/rest/stream.view")), ByteArray(0),
        ),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        f = PlaybackControllerFixture()
        f.controller.attachControllerForTest(mockk(relaxed = true))
        val app = RuntimeEnvironment.getApplication()
        every { f.context.getSystemService(Context.POWER_SERVICE) } returns app.getSystemService(Context.POWER_SERVICE)
        every { f.context.getSystemService(Context.WIFI_SERVICE) } returns app.getSystemService(Context.WIFI_SERVICE)
        every { f.networkMonitor.isOnline } returns online
        every { f.trackResolverCache.trackSources } returns cacheFlow
        every { f.router.getPluginStreamHandler() } returns stream
        every { f.router.getPluginDrmHandler() } returns mockk(relaxed = true)
        every { f.router.isHtml5StreamResolver(any()) } answers { firstArg<String?>() == "subsonic" }
        every { stream.canHandle(any()) } answers { firstArg<TrackEntity>().resolver == "subsonic" }
        every { stream.serviceName("subsonic") } returns "Subsonic"
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers {
            firstArg<List<ResolvedSource>>().firstOrNull()
        }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun run() = dispatcher.scheduler.runCurrent()

    @Test
    fun `Subsonic getStreamUrl request error falls through to cached Spotify source`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, spotifySrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } throws
            PluginStreamStartException("check settings", isSettingsError = false)
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns
            PlaybackAction.ExternalPlayback(spotifyHandler)

        f.controller.playTrack(subsonicTrack)
        run()

        coVerify(exactly = 1) { f.router.route(match { it.resolver == "spotify" }) }
        coVerify(exactly = 1) { spotifyHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `Subsonic settings error stops immediately without falling through to other sources`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, spotifySrc))
        val msg = checkPluginSettingsMessage("subsonic")
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } throws
            PluginStreamStartException(msg, isSettingsError = true)

        f.controller.playTrack(subsonicTrack)
        run()

        coVerify(exactly = 0) { f.router.route(match { it.resolver == "spotify" }) }
        assertEquals(msg, f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `ExoPlayer pre-play NETWORK failure on Subsonic falls back via live re-resolve excluding subsonic`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        } returns ResolveReport(listOf(appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(subsonicTrack)
        run()
        assertFalse(f.controller.onStreamPlayerError(netTimeout, 0, 0))
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        coVerify(exactly = 1) {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        }
        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `HTTP 503 pre-play error on Subsonic does not call stale-source recovery and falls back to Spotify`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, spotifySrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns
            PlaybackAction.ExternalPlayback(spotifyHandler)

        f.controller.playTrack(subsonicTrack)
        run()
        assertFalse(f.controller.onStreamPlayerError(http503, 0, 0))
        assertTrue(f.controller.onPrePlayPlayerError(http503, 0, 0))
        run()

        coVerify(exactly = 0) { stream.recoverAfterPlayerError(any(), any(), any()) }
        coVerify(exactly = 1) { spotifyHandler.play(any()) }
    }

    @Test
    fun `multi-hop fallback accumulates excluded resolvers from Subsonic to Spotify to Apple Music`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, spotifySrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException("no device")
        coEvery {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic", "spotify")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        } returns ResolveReport(listOf(appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(subsonicTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        coVerify(exactly = 1) { spotifyHandler.play(any()) }
        coVerify(exactly = 1) {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic", "spotify")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        }
        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `non-Subsonic localfiles pre-play failure falls back to cached Apple Music`() {
        val localTrack = TrackEntity(
            id = "loc1", title = "Local Song", artist = "Band",
            resolver = "localfiles", sourceUrl = "file:///missing.mp3",
        )
        val localSrc = ResolvedSource(url = "file:///missing.mp3", sourceType = "localfiles", resolver = "localfiles", confidence = 1.0)
        cacheFlow.value = mapOf(trackKey(localTrack.title, localTrack.artist) to listOf(localSrc, appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "localfiles" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(localTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(
            PlaybackException("open failed", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND), 0, 0,
        ))
        run()

        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `exhausted Subsonic failure when tapped stops with unreachable server message`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        f.controller.playTrack(subsonicTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        assertEquals(unreachableStreamServerMessage("Subsonic"), f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
        assertEquals(LoadOnPlay.Why.FAILED, f.controller.pendingLoad?.why)
        assertFalse(f.controller.pendingLoad?.skipReselect ?: true)
    }

    @Test
    fun `live re-resolve runs once and reuses remaining candidates across fallback hops`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        } returns ResolveReport(listOf(spotifySrc, appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException("no device")
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(subsonicTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        coVerify(exactly = 1) {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        }
        coVerify(exactly = 1) { spotifyHandler.play(any()) }
        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `exhausted online failure while advancing auto-skips to the next track`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.id == "t1" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery { f.router.route(match { it.id == "t2" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        val seed = TrackEntity(id = "t0", title = "Seed", artist = "Band", resolver = "applemusic", appleMusicId = "a0")
        coEvery { f.router.route(match { it.id == "t0" }) } returns PlaybackAction.ExternalPlayback(appleMusicHandler)
        f.controller.playQueue(listOf(seed, subsonicTrack, secondTrack))
        run()
        f.controller.skipNextInternal(AdvanceTrigger.TRACK_ENDED)
        run()
        assertEquals("t1", f.stateHolder.state.value.currentTrack?.id)

        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        dispatcher.scheduler.advanceTimeBy(PlaybackController.AUTO_SKIP_DELAY_MS + 100)
        run()

        assertEquals("t2", f.stateHolder.state.value.currentTrack?.id)
        coVerify(exactly = 1) { spotifyHandler.play(match { it.id == "t2" }) }
    }

    @Test
    fun `offline pre-play failure while advancing stops on the track instead of skipping (#1297)`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.id == "t1" }) } returns PlaybackAction.ExoPlayerItem(item)
        val seed = TrackEntity(id = "t0", title = "Seed", artist = "Band", resolver = "applemusic", appleMusicId = "a0")
        coEvery { f.router.route(match { it.id == "t0" }) } returns PlaybackAction.ExternalPlayback(appleMusicHandler)
        f.controller.playQueue(listOf(seed, subsonicTrack, secondTrack))
        run()
        f.controller.skipNextInternal(AdvanceTrigger.TRACK_ENDED)
        run()

        online.value = false
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        dispatcher.scheduler.advanceTimeBy(PlaybackController.AUTO_SKIP_DELAY_MS + 500)
        run()

        assertEquals("t1", f.stateHolder.state.value.currentTrack?.id)
        assertEquals(PLAY_START_FAILED_MESSAGE, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `mid-song ExoPlayer failure replaces null error with PLAY_START_FAILED_MESSAGE`() {
        f.stateHolder.update { copy(currentTrack = subsonicTrack, playbackError = null) }
        f.controller.onLocalTrackPlaying()
        run()

        assertFalse(f.controller.onPrePlayPlayerError(netTimeout, 42_000L, 180_000L))
        f.controller.onLocalPlayerFailed(42_000L, 180_000L)

        assertEquals(PLAY_START_FAILED_MESSAGE, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
        assertEquals(42_000L, f.controller.pendingLoad?.positionMs)
    }

    @Test
    fun `three consecutive pre-play ExoPlayerItem failures in the car stop on the third track`() {
        f.controller.attachControllerForTest(mockk(relaxed = true))
        val carCtrl = Any()
        f.controller.carConnections.connected(CarConnections.ANDROID_AUTO_PACKAGE, carCtrl)
        f.controller.carConnectionState = { null }
        val seed = TrackEntity(id = "t0", title = "Seed", artist = "Band", resolver = "applemusic", appleMusicId = "a0")
        val f1 = TrackEntity(id = "f1", title = "Fail 1", artist = "Band", resolver = "subsonic", sourceUrl = "subsonic:track:f1")
        val f2 = TrackEntity(id = "f2", title = "Fail 2", artist = "Band", resolver = "subsonic", sourceUrl = "subsonic:track:f2")
        val f3 = TrackEntity(id = "f3", title = "Fail 3", artist = "Band", resolver = "subsonic", sourceUrl = "subsonic:track:f3")
        val f4 = TrackEntity(id = "f4", title = "Next Good", artist = "Band", resolver = "applemusic", appleMusicId = "a4")
        coEvery { f.router.route(match { it.id == "t0" || it.id == "f4" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        f.controller.playQueue(listOf(seed, f1, f2, f3, f4))
        run()
        f.controller.skipNextInternal(AdvanceTrigger.TRACK_ENDED)
        run()

        // f1 fails pre-play -> auto-skips to f2
        assertEquals("f1", f.stateHolder.state.value.currentTrack?.id)
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        dispatcher.scheduler.advanceTimeBy(PlaybackController.AUTO_SKIP_DELAY_MS + 100)
        run()

        // f2 fails pre-play -> auto-skips to f3 (carRun wasn't reset by ExoPlayerItem prepare)
        assertEquals("f2", f.stateHolder.state.value.currentTrack?.id)
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        dispatcher.scheduler.advanceTimeBy(PlaybackController.AUTO_SKIP_DELAY_MS + 100)
        run()

        // f3 fails pre-play -> 3rd consecutive unplayable stops in car instead of skipping to f4
        assertEquals("f3", f.stateHolder.state.value.currentTrack?.id)
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        dispatcher.scheduler.advanceTimeBy(PlaybackController.AUTO_SKIP_DELAY_MS + 500)
        run()

        assertEquals("f3", f.stateHolder.state.value.currentTrack?.id)
        assertEquals(com.parachord.shared.car.CarMessages.OPEN_PARACHORD_ON_PHONE, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
        coVerify(exactly = 0) { appleMusicHandler.play(match { it.id == "f4" }) }
    }

    @Test
    fun `hop 2 reuses remaining fallbackLiveSources even when cache holds an unselectable entry`() {
        val buyOnly = ResolvedSource(
            url = "https://band.bandcamp.com/track/x", sourceType = "bandcamp", resolver = "bandcamp",
            streamable = false, confidence = 0.95,
        )
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, buyOnly))
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers {
            firstArg<List<ResolvedSource>>().firstOrNull { !it.purchaseOnly }
        }
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(
                any(), any(), any(), excludeResolvers = eq(setOf("subsonic")),
                album = any(), targetIsrc = any(), targetMbid = any(),
            )
        } returns ResolveReport(listOf(spotifySrc, appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException("no device")
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns
            PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(subsonicTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        coVerify(exactly = 1) {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        }
        coVerify(exactly = 1) { spotifyHandler.play(any()) }
        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
    }

    @Test
    fun `PluginStreamStartException with OTHER failureKind shows PLAY_START_FAILED_MESSAGE`() {
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc))
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } throws
            PluginStreamStartException(
                checkPluginSettingsMessage("subsonic"),
                isSettingsError = false,
                failureKind = com.parachord.shared.playback.StreamFailureKind.OTHER,
            )
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        f.controller.playTrack(subsonicTrack)
        run()

        assertEquals(PLAY_START_FAILED_MESSAGE, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `Spotify PlaybackStartFailedException userMessage still tries fallback then surfaces specific message if exhausted`() {
        val spotifyOnlyTrack = TrackEntity(
            id = "sp1", title = "Karma Police", artist = "Radiohead",
            resolver = "spotify", sourceUrl = "spotify:track:sp1", spotifyId = "sp1", spotifyUri = "spotify:track:sp1",
        )
        val msg = "Spotify Premium is required for playback"
        cacheFlow.value = mapOf(trackKey(spotifyOnlyTrack.title, spotifyOnlyTrack.artist) to listOf(spotifySrc))
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException(msg, userMessage = msg)
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = eq(setOf("spotify")), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        f.controller.playTrack(spotifyOnlyTrack)
        run()

        coVerify(exactly = 1) {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = eq(setOf("spotify")), album = any(), targetIsrc = any(), targetMbid = any())
        }
        assertEquals(msg, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `Spotify PlaybackStartFailedException userMessage is suppressed when fallback source plays`() {
        val spotifyOnlyTrack = TrackEntity(
            id = "sp2", title = "Nude", artist = "Radiohead",
            resolver = "spotify", sourceUrl = "spotify:track:sp2", spotifyId = "sp2", spotifyUri = "spotify:track:sp2",
        )
        val msg = "Spotify device not responding. Try again."
        cacheFlow.value = mapOf(trackKey(spotifyOnlyTrack.title, spotifyOnlyTrack.artist) to listOf(spotifySrc, appleMusicSrc))
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException(msg, userMessage = msg)
        coEvery { f.router.route(match { it.resolver == "applemusic" }) } returns PlaybackAction.ExternalPlayback(appleMusicHandler)

        f.controller.playTrack(spotifyOnlyTrack)
        run()

        coVerify(exactly = 1) { appleMusicHandler.play(any()) }
        assertNull(f.stateHolder.state.value.playbackError)
        assertFalse(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `multi-hop ExoPlayerItem fallback does not mark fallback source as manual pick`() {
        val localSrc = ResolvedSource(
            url = "file:///music/song.flac", sourceType = "local", resolver = "localfiles", confidence = 0.85,
        )
        cacheFlow.value = mapOf(trackKey(subsonicTrack.title, subsonicTrack.artist) to listOf(subsonicSrc, localSrc))
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers {
            firstArg<List<ResolvedSource>>().firstOrNull()
        }
        coEvery { f.router.route(match { it.resolver == "subsonic" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery { f.router.route(match { it.resolver == "localfiles" }) } returns PlaybackAction.ExoPlayerItem(item)
        coEvery {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        } returns ResolveReport(emptyList())

        f.controller.playTrack(subsonicTrack)
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()
        assertTrue(f.controller.onPrePlayPlayerError(netTimeout, 0, 0))
        run()

        val load = f.controller.pendingLoad
        assertNotNull(load)
        assertFalse(load!!.skipReselect)
    }

    @Test
    fun `offline terminal failure when tapped stops with PLAY_START_FAILED_MESSAGE instead of server message`() {
        online.value = false
        val spotifyOnlyTrack = TrackEntity(
            id = "sp-off", title = "Karma Police", artist = "Radiohead",
            resolver = "spotify", sourceUrl = "spotify:track:sp-off", spotifyId = "sp-off", spotifyUri = "spotify:track:sp-off",
        )
        val msg = "Spotify Premium is required for playback"
        cacheFlow.value = mapOf(trackKey(spotifyOnlyTrack.title, spotifyOnlyTrack.artist) to listOf(spotifySrc))
        coEvery { f.router.route(match { it.resolver == "spotify" }) } returns PlaybackAction.ExternalPlayback(spotifyHandler)
        coEvery { spotifyHandler.play(any()) } throws PlaybackStartFailedException(msg, userMessage = msg)

        f.controller.playTrack(spotifyOnlyTrack)
        run()

        assertEquals(PLAY_START_FAILED_MESSAGE, f.stateHolder.state.value.playbackError)
        assertTrue(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `embed refusal does not trigger live re-resolve and stops with refused message`() {
        val scTrack = TrackEntity(
            id = "sc1", title = "Blocked", artist = "Artist",
            resolver = "soundcloud", sourceUrl = "https://soundcloud.com/a/blocked", soundcloudId = "1",
        )
        val scSrc = ResolvedSource(
            url = "https://soundcloud.com/a/blocked", sourceType = "soundcloud", resolver = "soundcloud",
            soundcloudId = "1", confidence = 0.95,
        )
        val scHandler = mockk<ExternalPlaybackHandler>(relaxed = true)
        cacheFlow.value = mapOf(trackKey(scTrack.title, scTrack.artist) to listOf(scSrc))
        coEvery { f.router.route(match { it.resolver == "soundcloud" }) } returns PlaybackAction.ExternalPlayback(scHandler)
        coEvery { scHandler.play(any()) } throws EmbedPlaybackRefusedException("SoundCloud", "https://soundcloud.com/a/blocked", "blocked")

        f.controller.playTrack(scTrack)
        run()

        coVerify(exactly = 0) {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        }
        assertEquals(
            SoundCloudWidget.refusedMessage("SoundCloud", scTrack.title, "blocked"),
            f.stateHolder.state.value.playbackError,
        )
        assertTrue(f.controller.needsLoadOnPlay)
    }

    @Test
    fun `DRM plan refusal does not trigger live re-resolve and stops with refused message`() {
        val amzTrack = TrackEntity(
            id = "amz1", title = "Locked", artist = "Artist",
            resolver = "amazonmusic", sourceUrl = "amazonmusic:track:amz1",
        )
        val amzSrc = ResolvedSource(
            url = "amazonmusic:track:amz1", sourceType = "amazonmusic", resolver = "amazonmusic",
            pluginTrackId = "amz1", confidence = 0.95,
        )
        val drmHandler = mockk<com.parachord.android.playback.drm.PluginDrmHandler>(relaxed = true)
        every { f.router.getPluginDrmHandler() } returns drmHandler
        every { drmHandler.serviceName("amazonmusic") } returns "Amazon Music"
        cacheFlow.value = mapOf(trackKey(amzTrack.title, amzTrack.artist) to listOf(amzSrc))
        coEvery { f.router.route(match { it.resolver == "amazonmusic" }) } throws
            PluginDrmPlaybackException("amazonmusic", PluginDrmError(reason = "plan-ineligible", message = "Unlimited required"))

        f.controller.playTrack(amzTrack)
        run()

        coVerify(exactly = 0) {
            f.resolverManager.resolveReport(any(), any(), any(), excludeResolvers = any(), album = any(), targetIsrc = any(), targetMbid = any())
        }
        assertEquals(
            PluginDrmMessages.refused(PluginDrmOutcome.PLAN_REFUSED, "Amazon Music", planMessage = "Unlimited required"),
            f.stateHolder.state.value.playbackError,
        )
        assertTrue(f.controller.needsLoadOnPlay)
    }
}
