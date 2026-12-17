package com.parachord.android.playback

import androidx.media3.common.MediaItem
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.android.playback.handlers.PluginStreamHandler
import com.parachord.android.playback.handlers.StaleStreamSourceException
import com.parachord.android.resolver.trackKey
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * A dead `html5Stream` plug-in stream with nothing new falls through to the
 * next source (#980), but never for a play the person already left: a newer
 * play during the check cuts it, so no other source starts for it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerStaleSourceTest {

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

    /** Released when the check (HEAD, re-ask) under way for [navTrack] ends. */
    private val checkEnds = CompletableDeferred<Unit>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        f = PlaybackControllerFixture()
        every { f.router.getPluginStreamHandler() } returns stream
        every { f.router.getPluginDrmHandler() } returns mockk(relaxed = true)
        every { stream.canHandle(any()) } answers { firstArg<TrackEntity>().resolver == "subsonic" }
        every { f.trackResolverCache.trackSources } returns
            MutableStateFlow(mapOf(trackKey(navTrack.title, navTrack.artist) to listOf(subsonic, spotify)))
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers { firstArg<List<ResolvedSource>>().firstOrNull() }
        coEvery { f.router.route(match { it.id == "t1" && it.resolver == "subsonic" }) } coAnswers {
            checkEnds.await()
            throw StaleStreamSourceException("Subsonic", "subsonic", couldNotAsk = false)
        }
        coEvery { f.router.route(match { it.id == "t2" || it.resolver == "spotify" }) } returns
            PlaybackAction.ExoPlayerItem(item)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun run() = dispatcher.scheduler.runCurrent()

    @Test
    fun `a dead stream with nothing new plays the next source`() {
        f.controller.playTrack(navTrack)
        run()
        checkEnds.complete(Unit)
        run()

        coVerify(exactly = 1) { f.router.route(match { it.id == "t1" && it.resolver == "spotify" }) }
    }

    @Test
    fun `a play superseded during the check starts no other source`() {
        f.controller.playTrack(navTrack)
        run()
        f.controller.playTrack(next)
        run()
        checkEnds.complete(Unit)
        run()

        coVerify(exactly = 0) { f.router.route(match { it.id == "t1" && it.resolver == "spotify" }) }
        coVerify(exactly = 1) { f.router.route(match { it.id == "t2" }) }
    }
}
