package com.parachord.shared.car

import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.RecommendationPageState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two rules the Recommendations tab owes the car (#935 review):
 *
 * 1. **Ask for art only for what is shown.** A cover costs a MusicBrainz request,
 *    gated at 1 req/s, and the tab's pool is up to 200 tiles a type.
 * 2. **A sample never shows a blank square while covered tiles are waiting**:
 *    rotation stays among the tiles that have art.
 */
class CarRecommendationArtTest {

    private fun item(type: RecommendationType, id: String, art: String? = null) = RecommendationItem(
        type = type, id = id, name = "Name $id", artist = "Artist $id", imageUrl = art,
    )

    private fun page(items: List<RecommendationItem>): RecommendationPageState = RecommendationPageState(
        sections = listOf(
            RecommendationPageSection(
                type = null,
                title = "From your services",
                rows = items.groupBy { it.type }.map { (type, group) ->
                    RecommendationRow(key = "type:$type", type = type, items = group)
                },
            ),
        ),
    )

    /** Records every tile whose art was asked for; `page()` may be asked more than once. */
    private class Source(private val state: RecommendationPageState) : CarRecommendationSource {
        val asked = mutableListOf<String>()

        override suspend fun page() = state
        override suspend fun playItem(
            row: RecommendationRow,
            item: RecommendationItem,
            rowItems: List<RecommendationItem>,
        ): CatalogQueue = CatalogQueue(emptyList(), PlaybackContext("artist", "none"))

        override fun cardShown(item: RecommendationItem) {
            asked += item.id
        }
    }

    @Test
    fun `the tab asks for art only for the tiles it shows`() = runTest {
        val albums = (1..60).map { item(RecommendationType.ALBUM, "a$it") }
        val artists = (1..40).map { item(RecommendationType.ARTIST, "r$it") }
        val source = Source(page(albums + artists))
        val browse = CarBrowse(FakeSourceForYou(), source)

        val shown = browse.children(CarIds.RECOMMENDATIONS).filter { it.kind == CarItemKind.RECOMMENDATION }
        // Three categories at most, six tiles each — not the hundred the pool holds.
        assertTrue(shown.size <= 3 * CAR_SECTION_TILES, "shown ${shown.size}")
        assertEquals(
            shown.mapNotNull { CarIds.forYouItemKeyOrNull(it.id) }.map { it.second }.sorted().distinct(),
            source.asked.sorted().distinct(),
        )
        assertTrue(source.asked.size <= shown.size, "asked ${source.asked.size} for ${shown.size} tiles")
    }

    @Test
    fun `a See all folder asks for its own rows`() = runTest {
        val albums = (1..20).map { item(RecommendationType.ALBUM, "a$it") }
        val source = Source(page(albums))
        val browse = CarBrowse(FakeSourceForYou(), source)

        browse.children(CarIds.RECOMMENDATIONS)
        source.asked.clear()
        val rows = browse.children(CarIds.seeAll(CarSectionKeys.REC_ALBUM))
        assertEquals(20, rows.size)
        assertEquals(20, source.asked.distinct().size, "every row it lists is asked for")
    }

    @Test
    fun `a sample never shows a blank tile while covered ones are waiting`() = runTest {
        // Ten albums with art, ten without: every rotation of the day must draw covers.
        val covered = (1..10).map { item(RecommendationType.ALBUM, "cover$it", art = "https://art/$it") }
        val blank = (1..10).map { item(RecommendationType.ALBUM, "blank$it") }
        val source = Source(page(covered + blank))

        var now = 1_700_000_000_000L
        repeat(24) { hour ->
            // A new seed each 3-hour step, for eight windows.
            now += CAR_ROTATION_HOURS * 3_600_000L
            val browse = CarBrowse(FakeSourceForYou(), source, nowMs = { now })
            val albumsShown = browse.children(CarIds.RECOMMENDATIONS)
                .filter { it.kind == CarItemKind.RECOMMENDATION }
                .filter { CarIds.forYouItemKeyOrNull(it.id)?.first == RecommendationType.ALBUM.name }
            assertEquals(CAR_SECTION_TILES, albumsShown.size, "window $hour")
            assertTrue(
                albumsShown.all { it.artworkUrl != null },
                "window $hour drew a blank tile though ten have covers: ${albumsShown.map { it.title }}",
            )
        }
    }

    @Test
    fun `a category with fewer covers than tiles fills from the rest`() = runTest {
        // Two covers, ten blanks: the sample can't be all covers, and it must still
        // be a full six tiles with the covered ones first.
        val covered = (1..2).map { item(RecommendationType.ALBUM, "cover$it", art = "https://art/$it") }
        val blank = (1..10).map { item(RecommendationType.ALBUM, "blank$it") }
        val source = Source(page(covered + blank))
        val browse = CarBrowse(FakeSourceForYou(), source, nowMs = { 1_700_000_000_000L })

        val shown = browse.children(CarIds.RECOMMENDATIONS).filter { it.kind == CarItemKind.RECOMMENDATION }
        assertEquals(CAR_SECTION_TILES, shown.size)
        assertEquals(2, shown.count { it.artworkUrl != null })
    }

    @Test
    fun `a tile that already carries art needs no ask`() = runTest {
        val withArt = (1..30).map { item(RecommendationType.ALBUM, "a$it", art = "https://art/$it") }
        val source = Source(page(withArt))
        val browse = CarBrowse(FakeSourceForYou(), source)

        browse.children(CarIds.RECOMMENDATIONS)
        assertEquals(CAR_SECTION_TILES, source.asked.distinct().size)
        val tiles = browse.children(CarIds.RECOMMENDATIONS).filter { it.kind == CarItemKind.RECOMMENDATION }
        assertTrue(
            tiles.all { it.artworkUrl == "https://art/${it.title.removePrefix("Name a")}" },
            "each tile keeps its own cover: ${tiles.map { it.title to it.artworkUrl }}",
        )
    }
}
