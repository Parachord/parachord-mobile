package com.parachord.android.playback

import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.ResolverScoring
import com.parachord.android.resolver.trackKey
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
import org.junit.Before
import org.junit.Test

/** A track stored with a Bandcamp route whose Bandcamp source turned out buy-only (#727). */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerPurchaseOnlyTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var f: PlaybackControllerFixture
    private val page = "https://t.bandcamp.com/track/clover"
    private val track = TrackEntity(id = "t", title = "Clover", artist = "Tundra 212", resolver = "bandcamp", sourceUrl = page)
    private val buyOnly =
        ResolvedSource(url = page, sourceType = "bandcamp", resolver = "bandcamp", confidence = 0.95, streamable = false)
    private val spotify = ResolvedSource(url = "spotify:track:1", sourceType = "spotify", resolver = "spotify", spotifyId = "1", confidence = 0.95)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        f = PlaybackControllerFixture()
        val real = ResolverScoring({ listOf("bandcamp", "spotify") }, { emptyList() })
        coEvery { f.resolverScoring.selectBest(any(), any()) } coAnswers { real.selectBest(firstArg(), secondArg()) }
        coEvery { f.router.route(any()) } returns PlaybackAction.ExternalPlayback(mockk(relaxed = true))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun play(vararg sources: ResolvedSource) {
        every { f.trackResolverCache.trackSources } returns
            MutableStateFlow(mapOf(trackKey(track.title, track.artist) to sources.toList()))
        f.controller.playTrack(track)
        dispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun itPlaysFromTheNextService() {
        play(buyOnly, spotify)
        coVerify { f.router.route(match { it.resolver == "spotify" }) }
        coVerify(exactly = 0) { f.router.route(match { it.resolver == "bandcamp" }) }
    }

    @Test
    fun withNothingElseItIsNeverSentToBandcamp() {
        play(buyOnly)
        coVerify(exactly = 0) { f.router.route(match { it.resolver == "bandcamp" || it.sourceUrl == page }) }
    }
}
