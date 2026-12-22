package com.parachord.shared.car

import com.parachord.shared.home.HistoryMix
import com.parachord.shared.home.HomeFeed
import com.parachord.shared.model.Friend
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.recommendations.WeeklyCovers
import com.parachord.shared.recommendations.WeeklyInfo
import com.parachord.shared.repository.CriticsPickAlbum
import com.parachord.shared.repository.FreshDrop
import com.parachord.shared.repository.HistoryMixesState
import com.parachord.shared.repository.RecommendationPageState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CarRecommendationsTest {

    private fun loadedPage(): RecommendationPageState = RecommendationPageState(
        sections = listOf(
            RecommendationPageSection(
                type = RecommendationType.ALBUM,
                title = "Albums",
                rows = listOf(RecommendationRow(key = "type:album", type = RecommendationType.ALBUM)),
            ),
        ),
    )

    private fun source(
        scope: TestScope,
        page: () -> RecommendationPageState,
        now: () -> Long,
        loads: MutableList<Long>,
        configEpoch: () -> Long = { 0L },
    ) = RepositoryCarRecommendations(
        pageSnapshot = page,
        load = { loads += now() },
        playQueue = { _, _, _ -> com.parachord.shared.recommendations.RecommendationPlay.Message("nothing") },
        scope = scope,
        nowMs = now,
        configEpoch = configEpoch,
    )

    @Test
    fun `a cold empty page asks for a load once and answers at once`() = runTest {
        val loads = mutableListOf<Long>()
        var now = 0L
        val subject = source(this, { RecommendationPageState() }, { now }, loads)

        val first = subject.page()
        assertEquals(emptyList(), first.sections)
        advanceUntilIdle()
        assertEquals(listOf(0L), loads)

        // A second browse inside the window does not ask again.
        now = 1_000
        subject.page()
        advanceUntilIdle()
        assertEquals(1, loads.size)
    }

    @Test
    fun `after the window a still empty page is asked again`() = runTest {
        val loads = mutableListOf<Long>()
        var now = 0L
        val subject = source(this, { RecommendationPageState() }, { now }, loads)

        subject.page()
        advanceUntilIdle()
        now = RepositoryCarRecommendations.RETRY_WINDOW_MS
        subject.page()
        advanceUntilIdle()

        assertEquals(2, loads.size)
    }

    @Test
    fun `a page with sections is never re-asked`() = runTest {
        val loads = mutableListOf<Long>()
        var now = 0L
        val subject = source(this, { loadedPage() }, { now }, loads)

        subject.page()
        now = 10 * RepositoryCarRecommendations.RETRY_WINDOW_MS
        subject.page()
        advanceUntilIdle()

        assertEquals(emptyList(), loads)
    }

    @Test
    fun `a page that is already loading is not asked again`() = runTest {
        val loads = mutableListOf<Long>()
        val subject = source(this, { RecommendationPageState(loading = true) }, { 0L }, loads)

        subject.page()
        advanceUntilIdle()

        assertEquals(emptyList(), loads)
    }

    @Test
    fun `configEpoch change clears retry window so car re-asks immediately`() = runTest {
        val loads = mutableListOf<Long>()
        var now = 0L
        var epoch = 0L
        val subject = source(this, { RecommendationPageState() }, { now }, loads, configEpoch = { epoch })

        subject.page()
        advanceUntilIdle()
        assertEquals(listOf(0L), loads)

        now = 1_000L
        epoch = 1L
        subject.page()
        advanceUntilIdle()

        assertEquals(listOf(0L, 1_000L), loads)
    }

    @Test
    fun `carRecommendationsSignature notices item or artwork updates with constant section count`() {
        fun albumPage(imageUrl: String? = null) = RecommendationPageState(
            sections = listOf(
                RecommendationPageSection(
                    type = RecommendationType.ALBUM,
                    title = "Albums",
                    rows = listOf(
                        RecommendationRow(
                            key = "type:album",
                            type = RecommendationType.ALBUM,
                            items = listOf(
                                RecommendationItem(
                                    type = RecommendationType.ALBUM,
                                    id = "alb-1",
                                    name = "Dummy",
                                    artist = "Portishead",
                                    imageUrl = imageUrl,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        assertNotEquals(
            carRecommendationsSignature(albumPage(null)),
            carRecommendationsSignature(albumPage("https://example.com/cover.jpg")),
        )
    }

    @Test
    fun `carRecommendationRefreshSignals drops initial empty snapshot and emits on populate then cover update then clear`() = runTest {
        val albumPage = RecommendationPageState(
            sections = listOf(
                RecommendationPageSection(
                    type = RecommendationType.PLAYLIST,
                    title = "Playlists",
                    rows = listOf(
                        RecommendationRow(
                            key = "type:playlist",
                            type = RecommendationType.PLAYLIST,
                            items = listOf(
                                RecommendationItem(
                                    type = RecommendationType.PLAYLIST,
                                    id = "w-1",
                                    name = "Weekly",
                                    weekly = WeeklyInfo("weekly-id", "weekly-jams", "Weekly Jams", "This week"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val pageFlow = MutableStateFlow(RecommendationPageState())
        val weekly = WeeklyCovers(backgroundScope) { listOf("https://example.com/1.jpg") }
        var signals = 0
        val job = backgroundScope.launch {
            carRecommendationRefreshSignals(pageFlow, weekly.updates, debounceMs = 0L).collect {
                signals++
            }
        }
        runCurrent()
        assertEquals(0, signals)

        pageFlow.value = albumPage
        runCurrent()
        assertEquals(1, signals)

        weekly.covers("weekly-id")
        runCurrent()
        assertEquals(2, signals)

        pageFlow.value = RecommendationPageState()
        runCurrent()
        assertEquals(3, signals)
        assertTrue(CarIds.seeAll(CarSectionKeys.REC_ALBUM) in carRecommendationParents)
        job.cancel()
    }

    @Test
    fun `carHomeRefreshSignals notices mix mosaic updates and on-air friend track changes`() = runTest {
        val mixes = MutableStateFlow(HistoryMixesState())
        val fresh = MutableStateFlow(HomeFeed<FreshDrop>())
        val critical = MutableStateFlow(HomeFeed<CriticsPickAlbum>())
        val friends = MutableStateFlow<List<Friend>>(emptyList())
        var signals = 0
        val job = backgroundScope.launch {
            carHomeRefreshSignals(mixes, fresh, critical, friends, debounceMs = 0L).collect {
                signals++
            }
        }
        runCurrent()
        assertEquals(0, signals)

        val mix = HistoryMix(
            id = "m1", name = "Mix 1", title = "Mix 1", url = "url", resolverId = "lb", resolverName = "LB",
        )
        mixes.value = HistoryMixesState(flat = listOf(mix))
        runCurrent()
        assertEquals(1, signals)

        // Mosaic cover arrives later -> still notifies even though flat.size stayed 1.
        mixes.value = HistoryMixesState(flat = listOf(mix.copy(mosaic = listOf("https://cover/1.jpg"))))
        runCurrent()
        assertEquals(2, signals)

        // Friend starts playing, then switches track -> both emit.
        val friend = Friend(
            id = "f1", username = "ann", service = "lastfm", displayName = "Ann", addedAt = 0L,
            cachedTrackName = "Track A", cachedTrackArtist = "Artist A",
            cachedTrackTimestamp = com.parachord.shared.platform.currentTimeMillis() / 1000L,
        )
        friends.value = listOf(friend)
        runCurrent()
        assertEquals(3, signals)

        friends.value = listOf(friend.copy(cachedTrackName = "Track B"))
        runCurrent()
        assertEquals(4, signals)
        assertTrue(CarIds.seeAll(CarSectionKeys.HOME_MIXES) in carHomeParents)
        job.cancel()
    }
}
