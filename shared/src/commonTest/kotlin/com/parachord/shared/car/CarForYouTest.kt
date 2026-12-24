package com.parachord.shared.car

import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.RecommendationPageState
import com.parachord.shared.recommendations.RecommendationPageSection
import kotlinx.coroutines.test.runTest
import com.parachord.shared.ui.icons.AppIcon
import kotlin.test.assertNotNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun album(id: String, name: String = "Album $id", artist: String? = "Artist $id") =
    RecommendationItem(type = RecommendationType.ALBUM, id = id, name = name, artist = artist, imageUrl = "http://art/$id")

private fun artistItem(id: String) =
    RecommendationItem(type = RecommendationType.ARTIST, id = id, name = "Artist $id", imageUrl = "http://art/$id")

private fun song(id: String) =
    RecommendationItem(type = RecommendationType.SONG, id = id, name = "Song $id", artist = "Artist $id")

private fun row(key: String, type: RecommendationType, items: List<RecommendationItem>) =
    RecommendationRow(key = key, type = type, items = items)

private fun page(vararg sections: RecommendationPageSection) = RecommendationPageState(sections = sections.toList())

private fun section(type: RecommendationType?, title: String, vararg rows: RecommendationRow) =
    RecommendationPageSection(type = type, title = title, rows = rows.toList())

/** Answers with [state] and plays whatever [queue] says; records what it was asked. */
private class FakeRecommendations(
    var state: RecommendationPageState?,
    var answer: com.parachord.shared.recommendations.RecommendationPlay =
        com.parachord.shared.recommendations.RecommendationPlay.Play(CatalogQueue(
            tracks = listOf(Track(id = "t1", title = "One", artist = "A")),
            context = PlaybackContext(type = "album", name = "Album 1"),
        )),
) : CarRecommendationSource {
    var asked: Pair<String, String>? = null

    override suspend fun page() = state

    override suspend fun playItem(
        row: RecommendationRow,
        item: RecommendationItem,
        rowItems: List<RecommendationItem>,
    ): com.parachord.shared.recommendations.RecommendationPlay {
        asked = row.key to item.id
        return answer
    }
}

/** An empty library: these tests are about For You, not the shelves. */
internal class FakeSourceForYou : CarLibrarySource {
    override suspend fun playlists() = emptyList<com.parachord.shared.model.Playlist>()
    override suspend fun playlist(id: String) = null
    override suspend fun playlistTracks(playlistId: String) = emptyList<com.parachord.shared.model.PlaylistTrack>()
    override suspend fun collectionTracks() = emptyList<Track>()
    override suspend fun songs() = emptyList<Track>()
    override suspend fun collectionRadioTracks() =
        listOf(Track(id = "r1", title = "One", artist = "A"), Track(id = "r2", title = "Two", artist = "B"))
    override fun toTrack(row: com.parachord.shared.model.PlaylistTrack): Track = Track(id = "t", title = "", artist = "")
}

class CarForYouTest {

    @Test
    fun `the root lists Home then Recommendations then Collection then Playlists`() = runTest {
        val browse = CarBrowse(FakeSourceForYou(), FakeRecommendations(page()))
        val root = browse.children(CarIds.ROOT)
        assertEquals(listOf(CarIds.HOME, CarIds.RECOMMENDATIONS, CarIds.COLLECTION, CarIds.PLAYLISTS), root.map { it.id })
        assertEquals(listOf("Home", "Recommendations", "Collection", "Playlists"), root.map { it.title })
        assertEquals(CarItemLayout.GRID, root[0].layout)
        assertEquals(CarItemLayout.GRID, root[1].layout)
        assertEquals(
            listOf(CarTabIcon.HOME, CarTabIcon.RECOMMENDATIONS, CarTabIcon.COLLECTION, CarTabIcon.PLAYLISTS),
            root.map { carTabIcon(it.id) },
        )
        assertEquals(
            listOf(AppIcon.Home, AppIcon.Radar, AppIcon.Library, AppIcon.ListMusic),
            root.map { carTabAppIcon(carTabIcon(it.id)!!) },
        )
    }

    @Test
    fun `a car with no recommendation source has no Recommendations tab`() = runTest {
        val root = CarBrowse(FakeSourceForYou()).children(CarIds.ROOT)
        assertEquals(listOf(CarIds.HOME, CarIds.COLLECTION, CarIds.PLAYLISTS), root.map { it.id })
    }

    @Test
    fun `Recommendations holds only the page's cards`() = runTest {
        val state = page(
            section(
                RecommendationType.ALBUM, "Albums",
                row("type:album", RecommendationType.ALBUM, listOf(album("a"), album("b"))),
            ),
            section(
                RecommendationType.ARTIST, "Artists",
                row("type:artist", RecommendationType.ARTIST, listOf(artistItem("x"))),
            ),
        )
        val items = CarBrowse(FakeSourceForYou(), FakeRecommendations(state)).children(CarIds.RECOMMENDATIONS)

        assertTrue(items.all { it.id.startsWith("for-you:") })
        assertEquals(listOf("for-you:ALBUM:a", "for-you:ALBUM:b", "for-you:ARTIST:x"), items.map { it.id })
        assertEquals(listOf("Album a", "Album b", "Artist x"), items.map { it.title })
        assertEquals("Artist a", items[0].subtitle)
        assertEquals("http://art/a", items[0].artworkUrl)
        assertTrue(items.all { it.isPlayable && !it.isBrowsable && it.kind == CarItemKind.RECOMMENDATION })
        assertEquals("Album a", items[0].album)
        assertNull(items[2].album)
    }

    @Test
    fun `the Listeners row is not tiles and a repeated item shows once`() {
        val state = page(
            section(
                RecommendationType.ALBUM, "Albums",
                row("type:album", RecommendationType.ALBUM, listOf(album("a"), album("b"))),
            ),
            section(
                RecommendationType.SONG, "Tracks",
                row("type:song", RecommendationType.SONG, listOf(song("s1"), album("a"))),
            ),
            section(
                null, "Listeners",
                RecommendationRow(key = "friends:similar", type = null, listeners = emptyList()),
            ),
        )
        val tiles = carForYouTiles(state)
        // album a + album b + song s1: the repeat of album a is dropped, no listener row items exist.
        assertEquals(listOf("a", "b"), tiles.map { it.item.id })
    }

    @Test
    fun `a row of listeners alone contributes no tiles`() {
        val state = page(
            RecommendationPageSection(
                type = null,
                title = "Listeners",
                rows = listOf(
                    RecommendationRow(
                        key = "friends:similar",
                        type = null,
                        items = listOf(album("a")),
                        listeners = listOf(
                        com.parachord.shared.recommendations.ListenerItem(
                            id = "similar:listenbrainz:u", name = "u", service = "listenbrainz",
                            similarity = 0.9, avatarUrl = null, topArtists = emptyList(),
                            resolverId = "listenbrainz", sourceIds = emptyList(),
                        ),
                    ),
                    ),
                ),
            ),
        )
        assertEquals(emptyList(), carForYouTiles(state))
    }

    @Test
    fun `albums take their own budget — and songs cannot crowd them out`() {
        val many = (0 until 40).map { album("a$it") }
        val songs = (0 until 18).map { song("s$it") }
        val state = page(
            section(RecommendationType.SONG, "Tracks", row("type:song", RecommendationType.SONG, songs)),
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, many)),
        )
        val tiles = carForYouTiles(state)
        // The page lists its 18 songs before any album; the budget still shows albums.
        assertEquals(CAR_FOR_YOU_ALBUM_TILES, tiles.count { it.item.type == RecommendationType.ALBUM })
        assertEquals(CAR_FOR_YOU_SONG_TILES, tiles.count { it.item.type == RecommendationType.SONG })
        assertEquals(RecommendationType.ALBUM, tiles.first().item.type)
        assertTrue(tiles.size <= CAR_FOR_YOU_CAP)
    }

    @Test
    fun `each type is capped by its own budget and the whole list by the cap`() {
        val state = page(
            section(RecommendationType.ARTIST, "Artists", row("type:artist", RecommendationType.ARTIST, (0 until 40).map { artistItem("x$it") })),
            section(RecommendationType.PLAYLIST, "Playlists", row("type:playlist", RecommendationType.PLAYLIST, (0 until 40).map {
                RecommendationItem(type = RecommendationType.PLAYLIST, id = "p$it", name = "List $it")
            })),
        )
        val tiles = carForYouTiles(state)
        assertEquals(CAR_FOR_YOU_ARTIST_TILES, tiles.count { it.item.type == RecommendationType.ARTIST })
        assertEquals(CAR_FOR_YOU_PLAYLIST_TILES, tiles.count { it.item.type == RecommendationType.PLAYLIST })
        assertTrue(tiles.size <= CAR_FOR_YOU_CAP)
    }

    @Test
    fun `a tile plays the queue the source returns — with its context`() = runTest {
        val state = page(
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, listOf(album("a"), album("b")))),
        )
        val source = FakeRecommendations(state)
        val browse = CarBrowse(FakeSourceForYou(), source)
        val tiles = browse.children(CarIds.RECOMMENDATIONS)

        val request = browse.playRequest(tiles[1].id)!!
        assertEquals(listOf("t1"), request.tracks.map { it.id })
        assertEquals(0, request.startIndex)
        assertNull(request.shuffle)
        assertEquals("album", request.context?.type)
        assertEquals("Album 1", request.context?.name)
        assertEquals("type:album" to "b", source.asked)
    }

    @Test
    fun `a cold process finds the tile from the page — and plays nothing when there is none`() = runTest {
        val state = page(
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, listOf(album("a")))),
        )
        val cold = CarBrowse(FakeSourceForYou(), FakeRecommendations(state))
        // No children() call first: the id arrives on its own, as Media Center does.
        assertEquals("Album a", cold.item(CarIds.forYouItem("ALBUM", "a"))!!.title)

        val empty = CarBrowse(
            FakeSourceForYou(),
            FakeRecommendations(
                null,
                answer = com.parachord.shared.recommendations.RecommendationPlay.Message("nothing"),
            ),
        )
        assertNull(empty.playRequest(CarIds.forYouItem("ALBUM", "a")))
        assertNull(empty.item(CarIds.forYouItem("ALBUM", "gone")))
    }

    @Test
    fun `a tile rendered before the page reloaded still plays its own item — issue found on the car`() = runTest {
        val first = page(
            section(
                RecommendationType.ALBUM, "Albums",
                row("type:album", RecommendationType.ALBUM, listOf(album("a"), album("b"))),
            ),
        )
        val source = FakeRecommendations(first)
        val browse = CarBrowse(FakeSourceForYou(), source)
        val rendered = browse.children(CarIds.RECOMMENDATIONS)

        // The page reloads behind the grid, in a different order (the car's own
        // first browse asks for one): positional ids would now play another album.
        source.state = page(
            section(
                RecommendationType.ALBUM, "Albums",
                row("type:album", RecommendationType.ALBUM, listOf(album("b"), album("a"))),
            ),
        )

        browse.playRequest(rendered[1].id)
        assertEquals("type:album" to "b", source.asked)
    }

    @Test
    fun `tile ids round-trip and only For You tiles parse`() {
        assertEquals("ALBUM" to "a", CarIds.forYouItemKeyOrNull(CarIds.forYouItem("ALBUM", "a")))
        // A page item id may carry a colon of its own.
        assertEquals("PLAYLIST" to "listenbrainz:week-1", CarIds.forYouItemKeyOrNull(CarIds.forYouItem("PLAYLIST", "listenbrainz:week-1")))
        assertNull(CarIds.forYouItemKeyOrNull(CarIds.album("a:b")))
        assertNull(CarIds.forYouItemKeyOrNull("for-you:ALBUM"))
        assertNull(CarIds.forYouItemKeyOrNull("for-you::a"))
    }

    @Test
    fun `a source that throws plays nothing — the car stays quiet instead of crashing`() = runTest {
        val state = page(
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, listOf(album("a")))),
        )
        val throwing = object : CarRecommendationSource {
            override suspend fun page() = state
            override suspend fun playItem(
                row: RecommendationRow,
                item: RecommendationItem,
                rowItems: List<RecommendationItem>,
            ): com.parachord.shared.recommendations.RecommendationPlay = throw IllegalStateException("offline")
        }
        val browse = CarBrowse(FakeSourceForYou(), throwing)
        browse.children(CarIds.RECOMMENDATIONS)
        assertNull(browse.playRequest(CarIds.forYouItem("ALBUM", "a")))
    }

    @Test
    fun `an empty page leaves Recommendations empty and Home hides empty Collection Radio`() = runTest {
        val empty = CarBrowse(FakeSourceForYou(), FakeRecommendations(page()))
        assertEquals(emptyList(), empty.children(CarIds.RECOMMENDATIONS))
        assertEquals(emptyList(), empty.children(CarIds.HOME))

        val owned = listOf(Track(id = "r1", title = "One", artist = "A"))
        val library = object : CarLibrarySource {
            override suspend fun playlists() = emptyList<com.parachord.shared.model.Playlist>()
            override suspend fun playlist(id: String) = null
            override suspend fun playlistTracks(playlistId: String) = emptyList<com.parachord.shared.model.PlaylistTrack>()
            override suspend fun collectionTracks() = owned
            override suspend fun songs() = owned
            override suspend fun collectionRadioTracks() = owned
            override fun toTrack(row: com.parachord.shared.model.PlaylistTrack): Track = Track(id = "t", title = "", artist = "")
        }
        val items = CarBrowse(library, FakeRecommendations(page())).children(CarIds.HOME)
        assertEquals(listOf("action:collection-radio"), items.map { it.id })
        assertEquals("Collection Radio", items[0].title)
    }

    @Test
    fun `a cached For You id still opens as Home`() = runTest {
        val state = page(
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, listOf(album("a")))),
        )
        val source = FakeRecommendations(state)
        val browse = CarBrowse(FakeSourceForYou(), source)
        assertEquals(browse.children(CarIds.HOME), browse.children(CarIds.FOR_YOU))
        assertNotNull(browse.item(CarIds.FOR_YOU))
        assertNotNull(browse.item(CarIds.HOME))
        assertNotNull(browse.item(CarIds.RECOMMENDATIONS))
        assertNotNull(browse.item(CarIds.COLLECTION))
        // A for-you: tile still plays.
        browse.children(CarIds.RECOMMENDATIONS)
        assertNotNull(browse.playRequest(CarIds.forYouItem("ALBUM", "a")))
    }

    @Test
    fun `with tiles set to open — every recommendation opens a page and the page plays its queue`() = runTest {
        val owned = listOf(
            Track(id = "o1", title = "First", artist = "Artist o", album = "Owned", trackNumber = 1),
            Track(id = "o2", title = "Second", artist = "Artist o", album = "Owned", trackNumber = 2),
        )
        val library = object : CarLibrarySource {
            override suspend fun playlists() = emptyList<com.parachord.shared.model.Playlist>()
            override suspend fun playlist(id: String) = null
            override suspend fun playlistTracks(playlistId: String) = emptyList<com.parachord.shared.model.PlaylistTrack>()
            override suspend fun collectionTracks() = owned
            override suspend fun songs() = owned
            override suspend fun collectionRadioTracks() = owned
            override fun toTrack(row: com.parachord.shared.model.PlaylistTrack): Track = Track(id = "t", title = "", artist = "")
        }
        // As the ListenBrainz plug-in sends it: named by its week, its label beside it (#1018).
        val weekly = RecommendationItem(
            type = RecommendationType.PLAYLIST, id = "p", name = "This Week",
            weekly = com.parachord.shared.recommendations.WeeklyInfo("p", "weekly-exploration", "Weekly Exploration", "This Week"),
        )
        val state = page(
            section(
                RecommendationType.ALBUM, "Albums",
                row("type:album", RecommendationType.ALBUM, listOf(album("o", name = "Owned", artist = "Artist o"), album("n"))),
            ),
            section(RecommendationType.ARTIST, "Artists", row("type:artist", RecommendationType.ARTIST, listOf(artistItem("x")))),
            section(RecommendationType.PLAYLIST, "Playlists", row("type:playlist", RecommendationType.PLAYLIST, listOf(weekly))),
        )
        val queue = listOf(Track(id = "q1", title = "One", artist = "Artist n"), Track(id = "q2", title = "Two", artist = "Artist n"))
        val asked = mutableListOf<String>()
        val source = object : CarRecommendationSource {
            override suspend fun page() = state
            override suspend fun playItem(
                row: RecommendationRow,
                item: RecommendationItem,
                rowItems: List<RecommendationItem>,
            ): com.parachord.shared.recommendations.RecommendationPlay {
                asked += item.id
                return com.parachord.shared.recommendations.RecommendationPlay.Play(
                    CatalogQueue(queue, PlaybackContext(type = "album", name = item.name)),
                )
            }
        }
        val b = CarBrowse(
            library, source,
            artistTopSongs = { name -> CatalogQueue(queue, com.parachord.shared.playback.CatalogQueues.artistContext(name)) },
            homeTileTap = { CarHomeTileTap.OPEN },
        )

        val tiles = b.children(CarIds.RECOMMENDATIONS).filter { it.kind == CarItemKind.RECOMMENDATION }
        assertEquals(4, tiles.size)
        assertTrue(tiles.all { it.isBrowsable && !it.isPlayable })
        assertEquals("Weekly Exploration", tiles.single { it.id == CarIds.forYouItem("PLAYLIST", "p") }.title)
        // A car that cached a tile's id finds it opening too.
        val notOwned = CarIds.forYouItem("ALBUM", "n")
        assertTrue(b.item(notOwned)!!.isBrowsable)

        // An artist: their artist page.
        val artistPage = b.children(CarIds.forYouItem("ARTIST", "x"))
        assertEquals("Play top 10 tracks", artistPage.first().title)
        assertEquals(b.children(CarIds.artistNamed("Artist x")), artistPage)
        // An album you have: its album page.
        assertEquals(b.children(b.children(CarIds.ALBUMS).single().id), b.children(CarIds.forYouItem("ALBUM", "o")))
        assertTrue(asked.isEmpty())

        // An album you don't have: Play, Shuffle, then the tracks it would play.
        val rows = b.children(notOwned).filter { it.kind != CarItemKind.ARTIST }
        assertEquals(listOf("Play", "Shuffle", "One", "Two"), rows.map { it.title })
        assertEquals("2 tracks", rows[0].subtitle)
        val fromSecond = (b.tap(rows[3].id) as CarTap.Play).request
        assertEquals(listOf("q1", "q2"), fromSecond.tracks.map { it.id })
        assertEquals(1, fromSecond.startIndex)
        val shuffled = (b.tap(rows[1].id) as CarTap.Play).request
        assertEquals(true, shuffled.shuffle)
        assertEquals(com.parachord.shared.playback.PLAY_ALL_START, shuffled.startIndex)
        assertEquals(0, (b.tap(rows[0].id) as CarTap.Play).request.startIndex)
        // The page and its rows read one lookup.
        assertEquals(listOf("n"), asked)

        // A playlist: its tracks too.
        assertEquals(listOf("Play", "Shuffle", "One", "Two"), b.children(CarIds.forYouItem("PLAYLIST", "p")).map { it.title })
    }

    @Test
    fun `an opened recommendation with nothing to play says why when tapped`() = runTest {
        val state = page(
            section(RecommendationType.ALBUM, "Albums", row("type:album", RecommendationType.ALBUM, listOf(album("a")))),
        )
        val b = CarBrowse(
            FakeSourceForYou(),
            FakeRecommendations(state, answer = com.parachord.shared.recommendations.RecommendationPlay.Message("Couldn’t load Album a")),
            homeTileTap = { CarHomeTileTap.OPEN },
        )
        val id = CarIds.forYouItem("ALBUM", "a")
        val rows = b.children(id)
        assertEquals(listOf("Play"), rows.map { it.title })
        assertEquals("Couldn’t load Album a", rows.single().subtitle)
        assertEquals(CarTap.Say("Couldn’t load Album a"), b.tap(rows.single().id))
    }

    @Test
    fun `recommendation rows round-trip their tile — and other ids don't parse`() {
        val tile = CarIds.forYouItem("ALBUM", "mbid:with:colons")
        assertEquals(tile, CarIds.tilePlayTileOrNull(CarIds.tilePlay(tile)))
        assertEquals(tile, CarIds.tileShuffleTileOrNull(CarIds.tileShuffle(tile)))
        assertEquals(tile to 3, CarIds.parseTileTrack(CarIds.tileTrack(tile, 3)))
        assertNull(CarIds.forYouItemKeyOrNull(CarIds.tilePlay(tile)))
        assertNull(CarIds.tilePlayTileOrNull("tile-play:browse:home"))
        assertNull(CarIds.parseTileTrack("tile-track:x:$tile"))
    }
}
