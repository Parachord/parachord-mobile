package com.parachord.shared.car

import com.parachord.shared.recommendations.ListenerItem
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.RecommendationPageState
import kotlin.test.Test
import kotlin.test.assertEquals

class CarForYouTest {

    private fun item(id: String, type: RecommendationType, name: String = id) =
        RecommendationItem(id = id, type = type, name = name, artist = "Artist")

    @Test
    fun `drops song rows and song items while keeping albums artists and playlists`() {
        val songRow = RecommendationRow(
            key = "type:song",
            type = RecommendationType.SONG,
            title = "Tracks",
            items = listOf(item("s1", RecommendationType.SONG)),
        )
        val albumRow = RecommendationRow(
            key = "albums:new",
            type = RecommendationType.ALBUM,
            category = "new",
            title = "New for you",
            items = listOf(
                item("a1", RecommendationType.ALBUM, "Record"),
                item("s2", RecommendationType.SONG, "Stray Track"),
            ),
        )
        val artistRow = RecommendationRow(
            key = "type:artist",
            type = RecommendationType.ARTIST,
            title = "Artists",
            items = listOf(item("r1", RecommendationType.ARTIST, "Band")),
        )
        val playlistRow = RecommendationRow(
            key = "type:playlist",
            type = RecommendationType.PLAYLIST,
            title = "Playlists",
            items = listOf(item("p1", RecommendationType.PLAYLIST, "Mix")),
        )
        val listenersRow = RecommendationRow(
            key = "friends:similar",
            type = null,
            title = "Listeners",
            listeners = listOf(
                ListenerItem(
                    id = "similar:lastfm:alice",
                    name = "Alice",
                    service = "lastfm",
                    similarity = 0.8,
                    avatarUrl = null,
                    topArtists = emptyList(),
                    resolverId = "lastfm",
                    sourceIds = listOf("lastfm"),
                ),
            ),
        )
        val state = RecommendationPageState(
            sections = listOf(
                RecommendationPageSection(RecommendationType.SONG, "Tracks", listOf(songRow)),
                RecommendationPageSection(RecommendationType.ALBUM, "Albums", listOf(albumRow)),
                RecommendationPageSection(RecommendationType.ARTIST, "Artists", listOf(artistRow)),
                RecommendationPageSection(RecommendationType.PLAYLIST, "Playlists", listOf(playlistRow)),
                RecommendationPageSection(null, "Listeners", listOf(listenersRow)),
            ),
        )

        val result = carForYouSections(state)
        assertEquals(listOf("New for you", "Artists", "Playlists"), result.map { it.title })
        assertEquals(listOf(CarForYouShape.SQUARE, CarForYouShape.CIRCLE, CarForYouShape.SQUARE), result.map { it.shape })
        assertEquals(listOf("a1"), result[0].items.map { it.id })
        assertEquals(listOf("r1"), result[1].items.map { it.id })
        assertEquals(listOf("p1"), result[2].items.map { it.id })
    }

    @Test
    fun `blank title falls back to For You and all-artist row gets circle shape`() {
        val row = RecommendationRow(
            key = "custom:artists",
            type = null,
            title = "   ",
            items = listOf(item("r1", RecommendationType.ARTIST, "Band")),
        )
        val state = RecommendationPageState(
            sections = listOf(RecommendationPageSection(null, "", listOf(row))),
        )
        val result = carForYouSections(state)
        assertEquals(1, result.size)
        assertEquals("For You", result[0].title)
        assertEquals(CarForYouShape.CIRCLE, result[0].shape)
    }

    @Test
    fun `keeps full card rows and preserves artists and playlists when trimming sections under a budget`() {
        val albumRows = (1..8).map { idx ->
            RecommendationRow(
                key = "albums:cat$idx",
                type = RecommendationType.ALBUM,
                category = "cat$idx",
                title = "Albums $idx",
                items = (1..12).map { item("a${idx}_$it", RecommendationType.ALBUM, "Album $idx-$it") },
            )
        }
        val artists = RecommendationRow(
            key = "type:artist",
            type = RecommendationType.ARTIST,
            title = "Artists",
            items = (1..12).map { item("r$it", RecommendationType.ARTIST, "Artist $it") },
        )
        val playlists = RecommendationRow(
            key = "type:playlist",
            type = RecommendationType.PLAYLIST,
            title = "Playlists",
            items = (1..12).map { item("p$it", RecommendationType.PLAYLIST, "Playlist $it") },
        )
        val state = RecommendationPageState(
            sections = listOf(
                RecommendationPageSection(RecommendationType.ALBUM, "Albums", albumRows),
                RecommendationPageSection(RecommendationType.ARTIST, "Artists", listOf(artists)),
                RecommendationPageSection(RecommendationType.PLAYLIST, "Playlists", listOf(playlists)),
            ),
        )

        // Wide parked AAOS budget (60) -> 7 full 8-card rows, keeping Artists & Playlists.
        val parked = carForYouSections(state, totalLimit = 60, maxPerSection = 8)
        assertEquals(
            listOf("Albums 1", "Albums 2", "Albums 3", "Albums 4", "Albums 5", "Artists", "Playlists"),
            parked.map { it.title },
        )
        assertEquals(List(7) { 8 }, parked.map { it.items.size })

        // Tighter budget (24) -> 3 full 8-card rows (Albums 1 + Artists + Playlists), never 2-card stubs.
        val tight = carForYouSections(state, totalLimit = 24, maxPerSection = 8)
        assertEquals(listOf("Albums 1", "Artists", "Playlists"), tight.map { it.title })
        assertEquals(listOf(8, 8, 8), tight.map { it.items.size })

        // Driving budget (12) -> 2 full 6-card rows (leading album row + Artists).
        val driving = carForYouSections(state, totalLimit = 12, maxPerSection = 8)
        assertEquals(listOf("Albums 1", "Artists"), driving.map { it.title })
        assertEquals(listOf(6, 6), driving.map { it.items.size })

        // Large maxPerSection does not overflow totalLimit comparison.
        val largeMax = carForYouSections(state, totalLimit = 20, maxPerSection = Int.MAX_VALUE)
        assertEquals(listOf(6, 6, 6), largeMax.map { it.items.size })
    }

    @Test
    fun `empty state returns no sections`() {
        assertEquals(emptyList(), carForYouSections(RecommendationPageState()))
    }
}
