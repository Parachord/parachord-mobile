package com.parachord.shared.car

import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.RecommendationPageState
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
    ) = RepositoryCarRecommendations(
        pageSnapshot = page,
        load = { loads += now() },
        playQueue = { _, _, _ -> com.parachord.shared.recommendations.RecommendationPlay.Message("nothing") },
        scope = scope,
        nowMs = now,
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
}
