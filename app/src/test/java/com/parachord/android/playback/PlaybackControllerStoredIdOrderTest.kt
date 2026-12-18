package com.parachord.android.playback

import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.handlers.ExternalPlaybackHandler
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A track with nothing resolved plays from the user's order, not from the
 * service whose ID it carries (an Apple Music playlist's track in the car,
 * with Amazon ranked above Apple Music).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerStoredIdOrderTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var f: PlaybackControllerFixture

    private val track = TrackEntity(
        id = "t", title = "Overthrown", artist = "Pinegrove", resolver = "applemusic", appleMusicId = "123",
    )
    private val amazon = ResolvedSource(url = "amz", sourceType = "stream", resolver = "amazonmusic", confidence = 0.95)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        f = PlaybackControllerFixture()
        coEvery { f.settingsStore.getAppleMusicUserToken() } returns "mut"
        coEvery { f.settingsStore.getSpotifyAccessToken() } returns null
        coEvery { f.resolverScoring.selectBest(any(), any()) } answers { firstArg<List<ResolvedSource>>().firstOrNull() }
        coEvery { f.router.route(any()) } returns PlaybackAction.ExternalPlayback(mockk<ExternalPlaybackHandler>(relaxed = true))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun run() = dispatcher.scheduler.advanceUntilIdle()

    @Test
    fun aHigherRankedServiceWaitsForTheResolveAndPlaysFromIt() {
        coEvery { f.resolverScoring.storedIdPlaysAtOnce("applemusic") } returns false
        coEvery { f.trackResolverCache.resolveTrack(any(), any(), any(), any(), any(), any(), any(), any()) } returns listOf(amazon)

        f.controller.playTrack(track)
        run()

        assertEquals("amazonmusic", f.stateHolder.state.value.currentTrack?.resolver)
        coVerify { f.trackResolverCache.resolveTrack("Overthrown", "Pinegrove", null, "123", null, null, null, null) }
    }

    @Test
    fun anEmptyResolveFallsBackToTheStoredId() {
        coEvery { f.resolverScoring.storedIdPlaysAtOnce("applemusic") } returns false
        coEvery { f.trackResolverCache.resolveTrack(any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()

        f.controller.playTrack(track)
        run()

        assertEquals("applemusic", f.stateHolder.state.value.currentTrack?.resolver)
    }

    @Test
    fun theTopPlayingServicesStoredIdPlaysWithoutWaiting() {
        f.controller.playTrack(track)
        run()

        assertEquals("applemusic", f.stateHolder.state.value.currentTrack?.resolver)
        coVerify(exactly = 0) { f.trackResolverCache.resolveTrack(any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
