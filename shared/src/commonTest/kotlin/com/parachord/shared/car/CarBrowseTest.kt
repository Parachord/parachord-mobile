package com.parachord.shared.car

import com.parachord.shared.home.HomeCopy
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.recommendations.RecommendationCopy
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.repository.RecommendationPageState
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeSource(
    var playlists: List<Playlist> = emptyList(),
    var rows: Map<String, List<PlaylistTrack>> = emptyMap(),
    var collection: List<Track> = emptyList(),
    var radio: (suspend () -> List<Track>)? = null,
    var library: List<Track>? = null,
) : CarLibrarySource {
    override suspend fun playlists() = playlists
    override suspend fun playlist(id: String) = playlists.firstOrNull { it.id == id }
    override suspend fun playlistTracks(playlistId: String) = rows[playlistId].orEmpty()
    override suspend fun collectionTracks() = collection
    override suspend fun songs() = library ?: collection
    override suspend fun collectionRadioTracks() = radio?.invoke() ?: collection
    override fun toTrack(row: PlaylistTrack) =
        Track(id = "t-${row.playlistId}-${row.position}", title = row.trackTitle, artist = row.trackArtist)
}

private fun pl(
    id: String,
    name: String = id,
    updatedAt: Long = 0,
    owner: String? = null,
    art: String? = null,
    tracksChangedAt: Long? = null,
    lastChangeAdded: Int = 0,
) = Playlist(
    id = id, name = name, updatedAt = updatedAt, ownerName = owner, artworkUrl = art,
    tracksChangedAt = tracksChangedAt, lastChangeAdded = lastChangeAdded,
)

private const val NOW = 1_800_000_000_000L
private const val HOUR = 3_600_000L

private fun row(pid: String, pos: Int) =
    PlaylistTrack(playlistId = pid, position = pos, trackTitle = "T$pos", trackArtist = "A$pos", trackAlbum = "Al$pos")

private fun tr(id: String) = Track(id = id, title = "Title $id", artist = "Artist $id", album = "Album $id", artworkUrl = "http://art/$id")

class CarBrowseTest {

    @Test
    fun `root lists Home — Collection — Playlists and the layouts the car draws them with`() = runTest {
        val items = CarBrowse(FakeSource()).children(CarIds.ROOT)
        assertEquals(listOf("browse:home", "browse:collection", "browse:playlists"), items.map { it.id })
        assertEquals(listOf("Home", "Collection", "Playlists"), items.map { it.title })
        assertTrue(items.all { it.isBrowsable && !it.isPlayable })
        // A folder of album covers is a grid; of artists, a grid of round icons.
        assertEquals(
            listOf(CarItemLayout.GRID, CarItemLayout.LIST, CarItemLayout.LIST),
            items.map { it.layout },
        )
    }

    @Test
    fun `playlists are freshest first — by when their tracks changed — with Home's line`() = runTest {
        val src = FakeSource(playlists = listOf(
            // A sync stamps updatedAt on every pull; it never orders the list.
            pl("old", updatedAt = NOW, art = "file:/x", tracksChangedAt = NOW - 30 * 24 * HOUR),
            pl("new", updatedAt = 1, owner = "Jane", art = "http://a", tracksChangedAt = NOW - 2 * HOUR, lastChangeAdded = 3),
            pl("undated", owner = "Bob"),
        ))
        // The tab leads with Loved Songs, then the playlists.
        val items = CarBrowse(src, nowMs = { NOW }).children(CarIds.PLAYLISTS).drop(1)
        assertEquals(listOf("playlist:new", "playlist:old", "playlist:undated"), items.map { it.id })
        assertEquals("Δ 3 · Refreshed 2h ago", items[0].subtitle)
        assertEquals("Refreshed 1mo ago", items[1].subtitle)
        // No date at all: who made it, never "Refreshed 56y ago".
        assertEquals("Bob", items[2].subtitle)
        assertEquals("file:/x", items[1].artworkUrl)
        assertTrue(items.all { it.kind == CarItemKind.PLAYLIST && it.isBrowsable && !it.isPlayable })
    }

    @Test
    fun `a playlist opens to Play and Shuffle then its tracks`() = runTest {
        val src = FakeSource(playlists = listOf(pl("p1", "Road")), rows = mapOf("p1" to listOf(row("p1", 0), row("p1", 1))))
        val items = CarBrowse(src).children("playlist:p1")
        assertEquals(
            listOf("playlist-play:p1", "playlist-shuffle:p1", "playlist-track:0:p1", "playlist-track:1:p1"),
            items.map { it.id },
        )
        assertEquals("Play", items[0].title)
        assertEquals("Road", items[0].subtitle)
        assertTrue(items[0].isPlayable && !items[0].isBrowsable)
        assertEquals("Shuffle", items[1].title)
        assertEquals("Road", items[1].subtitle)
        assertEquals(CarItemKind.TRACK, items[2].kind)
        assertEquals("T0", items[2].title)
        assertEquals("A0", items[2].subtitle)
        assertEquals("Al0", items[2].album)
    }

    @Test
    fun `a missing playlist row labels Shuffle with the track count`() = runTest {
        val src = FakeSource(rows = mapOf("gone" to listOf(row("gone", 0), row("gone", 1))))
        assertEquals("2 tracks", CarBrowse(src).children("playlist:gone")[0].subtitle)
    }

    @Test
    fun `an empty playlist has no Play or Shuffle row`() = runTest {
        val src = FakeSource(playlists = listOf(pl("p1")))
        assertEquals(emptyList(), CarBrowse(src).children("playlist:p1"))
    }

    @Test
    fun `a playlist's tracklist is capped at 500`() = runTest {
        val rows = FakeSource(rows = mapOf("p" to (0 until 600).map { row("p", it) }))
        assertEquals(502, CarBrowse(rows).children("playlist:p").size) // Play + Shuffle + 500
    }

    @Test
    fun `more than 500 playlists are all listed`() = runTest {
        val src = FakeSource(playlists = (0 until 600).map { pl("p$it", updatedAt = it.toLong()) })
        assertEquals(601, CarBrowse(src).children(CarIds.PLAYLISTS).size) // + Loved Songs
    }

    @Test
    fun `loved songs are the 100 most recent`() = runTest {
        val src = FakeSource(collection = (0 until 150).map { tr("$it") })
        val items = CarBrowse(src).children(CarIds.LOVED)
        assertEquals(100, items.size)
        assertEquals("loved-track:0", items[0].id)
        assertEquals("loved-track:99", items.last().id)
        assertTrue(items.all { it.isPlayable && !it.isBrowsable })
        assertEquals("http://art/0", items[0].artworkUrl)
    }

    @Test
    fun `loved songs leave out local files nobody hearted`() = runTest {
        val file = tr("f").copy(inCollection = false)
        val src = FakeSource(collection = listOf(tr("a"), file, tr("b")))
        assertEquals(listOf("loved-track:a", "loved-track:b"), CarBrowse(src).children(CarIds.LOVED).map { it.id })
        // Collection Radio still plays the whole library, files included.
        assertEquals(3, CarBrowse(src).playRequest(CarIds.COLLECTION_RADIO)!!.tracks.size)
    }

    @Test
    fun `collection radio plays every row when the merged list never arrives`() = runTest {
        val repo = com.parachord.shared.library.CollectionRepository(
            tracks = kotlinx.coroutines.flow.MutableStateFlow(listOf(tr("a"))),
            albums = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            artists = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            kv = com.parachord.shared.store.KvStore(com.russhwolf.settings.MapSettings()),
            deleteSavedAlbum = {},
            scope = backgroundScope,
            dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        repo.rebuild = { _, _, _, _, _ -> throw IllegalStateException("never builds") }
        val tracks = mergedOrEveryRow(merged = { repo.awaitSongs() }, everyRow = { listOf(tr("a"), tr("b")) })
        assertEquals(listOf("a", "b"), tracks.map { it.id })
    }

    @Test
    fun `collection radio uses the merged list when it arrives`() = runTest {
        val tracks = mergedOrEveryRow(merged = { listOf(tr("m")) }, everyRow = { error("not asked") })
        assertEquals(listOf("m"), tracks.map { it.id })
    }

    @Test
    fun `collection radio plays the merged collection — one track per song`() = runTest {
        val savedRoads = Track(id = "spotify-r", title = "Roads", artist = "Portishead", album = "Dummy", resolver = "spotify")
        val fileRoads = Track(
            id = "local-1", title = "Roads", artist = "Portishead", album = "Dummy",
            resolver = "localfiles", inCollection = false,
        )
        val fileOther = Track(
            id = "local-2", title = "Mysterons", artist = "Portishead", album = "Dummy",
            resolver = "localfiles", inCollection = false,
        )
        val repo = com.parachord.shared.library.CollectionRepository(
            tracks = kotlinx.coroutines.flow.MutableStateFlow(listOf(savedRoads, fileRoads, fileOther)),
            albums = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            artists = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            kv = com.parachord.shared.store.KvStore(com.russhwolf.settings.MapSettings()),
            deleteSavedAlbum = {},
            scope = backgroundScope,
            dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        val src = FakeSource(collection = listOf(savedRoads, fileRoads, fileOther), radio = { repo.awaitSongs() })
        val req = CarBrowse(src).playRequest(CarIds.COLLECTION_RADIO)!!
        assertEquals(setOf("spotify-r", "local-2"), req.tracks.map { it.id }.toSet())
        assertEquals(true, req.shuffle)
        // Loved Songs stays loves only.
        assertEquals(listOf("loved-track:spotify-r"), CarBrowse(src).children(CarIds.LOVED).map { it.id })
    }

    @Test
    fun `playlist track ids round-trip when the playlist id contains a colon`() {
        assertEquals("hosted:xspf:abc" to 3, CarIds.parsePlaylistTrack(CarIds.playlistTrack("hosted:xspf:abc", 3)))
        assertNull(CarIds.parsePlaylistTrack("playlist:local-1"))
        assertNull(CarIds.parsePlaylistTrack("playlist-shuffle:local-1"))
        assertNull(CarIds.parsePlaylistTrack("playlist-track:x:local-1"))
        assertNull(CarIds.parsePlaylistTrack("playlist-track:3:"))
        assertNull(CarIds.parsePlaylistTrack("loved-track:abc"))
    }

    @Test
    fun `albums group the library's songs — one card per album — ordered by title`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", artworkUrl = "http://art/dummy", addedAt = 5),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy", addedAt = 9),
                Track(id = "3", title = "Glory Box", artist = "Portishead", album = "Dummy", addedAt = 1),
                Track(id = "4", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine", addedAt = 7),
            ),
        )
        val b = CarBrowse(src)
        val items = b.children(CarIds.ALBUMS)
        assertEquals(listOf("Dummy", "Mezzanine"), items.map { it.title })
        assertEquals(listOf("Portishead", "Massive Attack"), items.map { it.subtitle })
        assertEquals("http://art/dummy", items[0].artworkUrl)
        assertTrue(items.all { it.isBrowsable && !it.isPlayable })
        // Opening the album: Go to the artist, Play, Shuffle, then its three songs.
        val children = b.children(items[0].id)
        assertEquals(listOf("Portishead", "Play", "Shuffle"), children.take(3).map { it.title })
        assertEquals("Artist", children[0].subtitle)
        assertEquals("3 tracks", children[1].subtitle)
        assertEquals("artist:portishead", children[0].id)
        assertTrue(children[0].isBrowsable)
        assertEquals(3, children.drop(3).size)
        assertTrue(children.drop(3).all { it.kind == CarItemKind.TRACK })
        // Play is the album from its first track, unshuffled.
        val play = b.playRequest(children[1].id)!!
        assertEquals(0, play.startIndex)
        assertEquals(false, play.shuffle)
    }

    @Test
    fun `an album's play request plays all its songs — shuffled or not`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy"),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy"),
            ),
        )
        val b = CarBrowse(src)
        val key = b.children(CarIds.ALBUMS).single().id
        val whole = b.playRequest(key)!!
        assertEquals(listOf("1", "2"), whole.tracks.map { it.id })
        assertEquals(0, whole.startIndex)
        assertNull(whole.shuffle)
        assertEquals(true, b.playRequest(CarIds.albumShuffle(key.removePrefix("album:")))!!.shuffle)
    }

    @Test
    fun `a placeholder album gets no card — as on the phone`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "One", artist = "A", album = "Single"),
                Track(id = "2", title = "Two", artist = "A", album = "Unknown Album"),
                Track(id = "3", title = "Three", artist = "A", album = null),
            ),
        )
        assertEquals(emptyList(), CarBrowse(src).children(CarIds.ALBUMS))
    }

    @Test
    fun `an EP and its album are the one card — album identity drops the store suffix`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "A", artist = "X", album = "Blue"),
                Track(id = "2", title = "B", artist = "X", album = "Blue - EP"),
            ),
        )
        val albums = CarBrowse(src).children(CarIds.ALBUMS)
        assertEquals(1, albums.size)
        assertEquals("Blue", albums[0].title)
        assertEquals(2, CarBrowse(src).children(albums[0].id).count { it.kind == CarItemKind.TRACK })
    }

    @Test
    fun `artists group the library's songs — one card per artist — ordered by name`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", artworkUrl = "http://art/p"),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy"),
                Track(id = "3", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine"),
            ),
        )
        val b = CarBrowse(src)
        val items = b.children(CarIds.ARTISTS)
        assertEquals(listOf("Massive Attack", "Portishead"), items.map { it.title })
        assertEquals("http://art/p", items[1].artworkUrl)
        assertTrue(items.all { it.isBrowsable && !it.isPlayable })
        val children = b.children(items[1].id)
        assertEquals("Shuffle", children[0].title)
        assertEquals(2, children.count { it.kind == CarItemKind.TRACK })
    }

    @Test
    fun `placeholder artists get no card — as on the phone`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "One", artist = "Various Artists", album = "Mix"),
                Track(id = "2", title = "Two", artist = "Unknown Artist", album = "Mix"),
                Track(id = "3", title = "Three", artist = " ", album = "Mix"),
            ),
        )
        assertEquals(emptyList(), CarBrowse(src).children(CarIds.ARTISTS))
    }

    @Test
    fun `an artist's play request plays all their songs`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy"),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy"),
                Track(id = "3", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine"),
            ),
        )
        val b = CarBrowse(src)
        val key = CarIds.artistKeyOrNull(b.children(CarIds.ARTISTS)[1].id)!!
        val whole = b.playRequest(CarIds.artist(key))!!
        assertEquals(listOf("1", "2"), whole.tracks.map { it.id })
        assertNull(whole.shuffle)
        assertEquals(true, b.playRequest(CarIds.artistShuffle(key))!!.shuffle)
    }

    @Test
    fun `a tap with nothing to play says so instead of going unanswered`() = runTest {
        // A playlist that emptied under a rendered screen: its row is still there.
        val src = FakeSource(
            library = listOf(Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy")),
            playlists = listOf(Playlist(id = "p1", name = "Empty", createdAt = 0, updatedAt = 0)),
        )
        val b = CarBrowse(src)
        val key = CarIds.albumKeyOrNull(b.children(CarIds.ALBUMS).first().id)!!
        // The album's songs are gone, so its Play row has nothing — and says so.
        val gone = CarBrowse(FakeSource(library = emptyList()))
        assertEquals(
            CarTap.Say(CarMessages.NOTHING_TO_PLAY),
            gone.tap(CarIds.albumPlay(key)),
        )
        // An id the car doesn't play at all (a folder) stays unanswered.
        assertNull(b.tap(CarIds.ALBUMS))
        assertNull(b.tap("not-a-parachord-id"))
    }

    @Test
    fun `a second ask for the same row is answered from the tap that just ran`() = runTest {
        // CarPlay asks twice — playRequest, then why — and the second ask must not
        // resolve the whole rule again (catalog lookups, MusicBrainz).
        var now = 1_000L
        val b = CarBrowse(FakeSource(library = emptyList()), nowMs = { now })
        val id = CarIds.albumPlay("portishead:dummy")

        assertNull(b.recentlySaid(id), "nothing has been said yet")
        assertEquals(CarTap.Say(CarMessages.NOTHING_TO_PLAY), b.tap(id))
        assertEquals(CarMessages.NOTHING_TO_PLAY, b.recentlySaid(id))

        // Another row is not described by that answer.
        assertNull(b.recentlySaid(CarIds.albumPlay("other:album")))
        // …and the answer expires, so a later tap of the same row looks again.
        now += 6_000
        assertNull(b.recentlySaid(id))
    }

    @Test
    fun `a recommendation tap passes the service's own reason on`() = runTest {
        val page = RecommendationPageState(
            sections = listOf(
                RecommendationPageSection(
                    type = RecommendationType.ARTIST,
                    title = "Artists you might love",
                    rows = listOf(
                        RecommendationRow(
                            key = "type:artist",
                            type = RecommendationType.ARTIST,
                            items = listOf(
                                RecommendationItem(type = RecommendationType.ARTIST, id = "a1", name = "Nobody"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        fun source(answer: com.parachord.shared.recommendations.RecommendationPlay) =
            object : CarRecommendationSource {
                override suspend fun page() = page
                override suspend fun playItem(
                    row: RecommendationRow,
                    item: RecommendationItem,
                    rowItems: List<RecommendationItem>,
                ) = answer
            }
        val id = CarIds.forYouItem(RecommendationType.ARTIST.name, "a1")

        // The artist rule's own words ("Nothing by X to play"), not a silent null.
        assertEquals(
            CarTap.Say(RecommendationCopy.artistNoTracks("Nobody")),
            CarBrowse(FakeSourceForYou(), source(
                com.parachord.shared.recommendations.RecommendationPlay.Message(
                    RecommendationCopy.artistNoTracks("Nobody"),
                ),
            )).tap(id),
        )
        // A queue plays, even when the row it came from is gone from the page.
        val play = CarBrowse(FakeSourceForYou(), source(
            com.parachord.shared.recommendations.RecommendationPlay.Play(
                CatalogQueue(listOf(Track(id = "t", title = "T", artist = "Nobody")), PlaybackContext("artist", "Nobody")),
            ),
        )).tap(id)
        assertTrue(play is CarTap.Play)
        // A lookup that threw names the item rather than vanishing.
        assertEquals(
            CarTap.Say(RecommendationCopy.couldntLoad("Nobody")),
            CarBrowse(FakeSourceForYou(), object : CarRecommendationSource {
                override suspend fun page() = page
                override suspend fun playItem(
                    row: RecommendationRow,
                    item: RecommendationItem,
                    rowItems: List<RecommendationItem>,
                ): com.parachord.shared.recommendations.RecommendationPlay = error("offline")
            }).tap(id),
        )
    }

    @Test
    fun `the folders and library items answer as items — and unknown keys do not`() = runTest {
        val src = FakeSource(
            library = listOf(Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy")),
        )
        val b = CarBrowse(src)
        assertEquals("Albums", b.item(CarIds.ALBUMS)!!.title)
        assertEquals("Artists", b.item(CarIds.ARTISTS)!!.title)
        assertEquals("Dummy", b.item(b.children(CarIds.ALBUMS).single().id)!!.title)
        assertEquals("Portishead", b.item(b.children(CarIds.ARTISTS).single().id)!!.title)
        assertNull(b.item(CarIds.album("nobody:nothing")))
        assertNull(b.item(CarIds.artist("nobody")))
    }

    @Test
    fun `only the long folders are paged`() {
        assertTrue(CarIds.isPaged("playlist:p1"))
        assertTrue(CarIds.isPaged(CarIds.album("a:b")))
        assertTrue(CarIds.isPaged(CarIds.artist("a")))
        assertFalse(CarIds.isPaged(CarIds.ROOT))
        assertFalse(CarIds.isPaged(CarIds.ALBUMS))
        assertFalse(CarIds.isPaged(CarIds.ARTISTS))
        assertFalse(CarIds.isPaged(CarIds.PLAYLISTS))
        assertFalse(CarIds.isPaged(CarIds.LOVED))
        assertFalse(CarIds.isPaged("search-track:1"))
    }

    @Test
    fun `a row inside an album plays that album from that row — not the whole library`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", trackNumber = 1),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy", trackNumber = 2),
                Track(id = "3", title = "Glory Box", artist = "Portishead", album = "Dummy", trackNumber = 3),
                Track(id = "4", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine", trackNumber = 1),
            ),
        )
        val b = CarBrowse(src)
        val album = b.children(CarIds.ALBUMS).first { it.title == "Dummy" }
        val rows = b.children(album.id).filter { it.kind == CarItemKind.TRACK }
        assertEquals(3, rows.size)
        val req = b.playRequest(rows[1].id)!!
        assertEquals(listOf("1", "2", "3"), req.tracks.map { it.id })
        assertEquals(1, req.startIndex)
        assertNull(req.shuffle)
    }

    @Test
    fun `a row inside an artist plays that artist from that row`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", trackNumber = 2),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy", trackNumber = 1),
            ),
        )
        val b = CarBrowse(src)
        val artist = b.children(CarIds.ARTISTS).single()
        // No catalog: the library's tracks, after Shuffle, then the albums.
        val rows = b.children(artist.id).filter { it.kind == CarItemKind.TRACK }
        // Album order, not the merge order.
        assertEquals(listOf("Mysterons", "Roads"), rows.map { it.title })
        val req = b.playRequest(rows[1].id)!!
        assertEquals(listOf("2", "1"), req.tracks.map { it.id })
        assertEquals(1, req.startIndex)
    }

    @Test
    fun `album and artist row ids round-trip — and only for their own folder`() {
        // Keyed by the track, never by its position: a rebuilt grouping can't shift it.
        assertEquals("a:b" to "t1", CarIds.parseAlbumTrack(CarIds.albumTrack("a:b", "t1")))
        assertEquals("a:b" to "t1", CarIds.parseArtistTrack(CarIds.artistTrack("a:b", "t1")))
        assertNull(CarIds.parseAlbumTrack(CarIds.artistTrack("a", "t1")))
        assertNull(CarIds.parseArtistTrack(CarIds.album("a:b")))
        assertNull(CarIds.parseAlbumTrack("album-track:a"))
        assertNull(CarIds.parseAlbumTrack("album-track::t1"))
    }

    @Test
    fun `album and artist cards say what they are so a browser can draw their cover`() = runTest {
        val src = FakeSource(
            library = listOf(Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", artworkUrl = "http://a")),
        )
        val b = CarBrowse(src)
        val album = b.children(CarIds.ALBUMS).single()
        val artist = b.children(CarIds.ARTISTS).single()
        assertEquals(CarItemKind.ALBUM, album.kind)
        assertEquals(CarItemKind.ARTIST, artist.kind)
        assertEquals("http://a", album.artworkUrl)
        assertEquals("http://a", artist.artworkUrl)
        // A folder with no art of its own stays FOLDER, on every platform.
        assertEquals(CarItemKind.FOLDER, b.children(CarIds.ROOT).first { it.id == CarIds.COLLECTION }.kind)
    }

    /** A Home source with nothing but the feeds, so the row sections exist. */
    private fun emptyHome(fresh: List<CarAlbumCard> = emptyList()) = object : CarHomeSource {
        override suspend fun rows() = CarHomeRows(
            jump = emptyList(), loves = emptyList(), mixes = emptyList(), freshDrops = fresh,
        )
        override suspend fun playTile(tile: com.parachord.shared.home.JumpTile) =
            com.parachord.shared.home.HomeQueue.Failed("no")
        override suspend fun playMix(mix: com.parachord.shared.home.HistoryMix) =
            com.parachord.shared.home.HomeQueue.Failed("no")
        override suspend fun playAlbum(title: String, artist: String) =
            com.parachord.shared.home.HomeQueue.Failed("no")
        override suspend fun playLoves() = com.parachord.shared.home.HomeQueue.Failed("no")
        override suspend fun playPlaylist(id: String, name: String) =
            com.parachord.shared.home.HomeQueue.Failed("no")
    }

    @Test
    fun `a See all folder lists the whole category and answers as a folder`() = runTest {
        val src = FakeSource(playlists = (1..9).map { pl("q$it", tracksChangedAt = NOW - it * HOUR) })
        val b = CarBrowse(src, home = emptyHome(), nowMs = { NOW })
        val tile = b.children(CarIds.HOME).single { it.id == CarIds.seeAll(CarSectionKeys.HOME_PLAYLISTS) }

        val rows = b.children(tile.id)
        assertEquals(tile.subtitle, com.parachord.shared.format.countOf(rows.size, "item"))
        assertEquals(9, rows.size)
        assertEquals(rows.size, rows.distinctBy { it.id }.size)

        val folder = b.item(tile.id)!!
        assertTrue(folder.isBrowsable && !folder.isPlayable)
        assertEquals("Your playlists, freshest first", folder.title)
    }

    @Test
    fun `an unknown See all key answers nothing`() = runTest {
        val b = CarBrowse(FakeSource())
        assertEquals(emptyList(), b.children(CarIds.seeAll("home:nope")))
        assertNull(b.item(CarIds.seeAll("home:nope")))
    }

    @Test
    fun `a rotating category is stable for one seed and moves for another`() = runTest {
        // Critical Darlings rotates over its whole pool, so a seed change must be able
        // to reorder it (a single pair can coincide, so compare a few).
        val darlings = (1..20).map { CarAlbumCard("Darling $it", "Artist $it", null, "2026") }
        val home = object : CarHomeSource by emptyHome() {
            override suspend fun rows() = CarHomeRows(
                jump = emptyList(), loves = emptyList(), mixes = emptyList(), criticalDarlings = darlings,
            )
        }
        suspend fun browse(seed: Long) = CarBrowse(
            FakeSource(), home = home, nowMs = { NOW }, rotationSeed = { seed },
        ).children(CarIds.HOME).filter { it.group == CarGroups.CRITICAL_DARLINGS }.map { it.id }

        val first = browse(5)
        assertEquals(first, browse(5))
        val others = (6L..12L).map { browse(it) }
        assertTrue(others.any { it != first }, "rotation never moved across seven seeds")
        // Within the pool, never inventing or losing a tile.
        assertEquals(first.size, first.distinct().size)
    }

    @Test
    fun `an ordered category is the same whatever the seed is`() = runTest {
        val playlists = (1..9).map { pl("q$it", tracksChangedAt = NOW - it * HOUR) }
        suspend fun browse(seed: Long) = CarBrowse(
            FakeSource(playlists = playlists), home = emptyHome(), nowMs = { NOW }, rotationSeed = { seed },
        ).children(CarIds.HOME).filter { it.group == HomeCopy.PLAYLISTS_TITLE && it.kind != CarItemKind.FOLDER }

        assertEquals(browse(1).map { it.id }, browse(99).map { it.id })
        assertEquals((1..CAR_SECTION_TILES).map { CarIds.homePlaylist("q$it") }, browse(1).map { it.id })
    }

    @Test
    fun `unknown parents have no children`() = runTest {
        assertEquals(emptyList(), CarBrowse(FakeSource()).children("nope"))
    }

    @Test
    fun `collection radio plays the whole collection shuffled`() = runTest {
        val src = FakeSource(collection = (0 until 150).map { tr("$it") })
        val req = CarBrowse(src).playRequest(CarIds.COLLECTION_RADIO)!!
        assertEquals(150, req.tracks.size)
        assertEquals(com.parachord.shared.playback.PLAY_ALL_START, req.startIndex)
        assertEquals(true, req.shuffle)
    }

    @Test
    fun `a shuffle row picks no start track`() = runTest {
        val src = FakeSource(collection = (0 until 50).map { tr("$it") })
        val req = CarBrowse(src).playRequest(CarIds.TRACKS_SHUFFLE)!!
        assertEquals(com.parachord.shared.playback.PLAY_ALL_START, req.startIndex)
        assertEquals(true, req.shuffle)
    }

    @Test
    fun `a loved track plays the capped list from its index keeping shuffle`() = runTest {
        val src = FakeSource(collection = (0 until 150).map { tr("$it") })
        val req = CarBrowse(src).playRequest("loved-track:7")!!
        assertEquals(100, req.tracks.size)
        assertEquals(7, req.startIndex)
        assertNull(req.shuffle)
    }

    @Test
    fun `playlist requests play every row`() = runTest {
        val rows = (0 until 600).map { row("p", it) }
        val b = CarBrowse(FakeSource(rows = mapOf("p" to rows)))
        val whole = b.playRequest("playlist:p")!!
        assertEquals(600, whole.tracks.size)
        assertEquals(0, whole.startIndex)
        assertEquals(false, whole.shuffle)
        assertEquals(true, b.playRequest("playlist-shuffle:p")!!.shuffle)
        // The page's Play row: every row, in order, from the top.
        val play = b.playRequest(CarIds.playlistPlay("p"))!!
        assertEquals(600, play.tracks.size)
        assertEquals(0, play.startIndex)
        assertEquals(false, play.shuffle)
        assertTrue(b.isBrowseTreeId(CarIds.playlistPlay("p")))
    }

    @Test
    fun `a playlist track starts at its stored position — or 0 when it's gone`() = runTest {
        // positions 5, 8, 9: the stored position is not the index
        val src = FakeSource(rows = mapOf("p" to listOf(row("p", 5), row("p", 8), row("p", 9))))
        val b = CarBrowse(src)
        val req = b.playRequest(CarIds.playlistTrack("p", 8))!!
        assertEquals(1, req.startIndex)
        assertEquals(false, req.shuffle)
        assertEquals(0, b.playRequest(CarIds.playlistTrack("p", 42))!!.startIndex)
    }

    @Test
    fun `stale ids play nothing`() = runTest {
        val b = CarBrowse(FakeSource(collection = listOf(tr("a"))))
        assertNull(b.playRequest("loved-track:zzz"))
        assertNull(b.playRequest("playlist:missing"))
        assertNull(b.playRequest("playlist-shuffle:missing"))
        assertNull(b.playRequest("playlist-play:missing"))
        assertNull(b.playRequest(CarIds.playlistTrack("missing", 0)))
        assertNull(CarBrowse(FakeSource()).playRequest(CarIds.COLLECTION_RADIO))
        assertNull(b.playRequest("browse:playlists"))
    }

    @Test
    fun `item answers for the root — folders — radio — a playlist and a loved track`() = runTest {
        val src = FakeSource(playlists = listOf(pl("p1", "Road", owner = "Jane")), collection = listOf(tr("a")))
        val b = CarBrowse(src)
        val root = b.item(CarIds.ROOT)!!
        assertEquals("Parachord", root.title)
        assertTrue(root.isBrowsable && !root.isPlayable)
        assertEquals(CarItemKind.FOLDER, b.item(CarIds.PLAYLISTS)!!.kind)
        assertEquals("Loved Songs", b.item(CarIds.LOVED)!!.title)
        assertEquals("Shuffle everything in your library", b.item(CarIds.COLLECTION_RADIO)!!.subtitle)
        val p = b.item("playlist:p1")!!
        assertEquals("Road", p.title)
        assertEquals("Jane", p.subtitle) // undated: who made it
        val t = b.item("loved-track:a")!!
        assertEquals("Title a", t.title)
        assertEquals("Album a", t.album)
        assertNull(b.item("loved-track:zzz"))
        assertNull(b.item("playlist:nope"))
        assertNull(b.item("something-else"))
    }

    @Test
    fun `unknown ids are not browse-tree ids`() {
        val b = CarBrowse(FakeSource())
        assertTrue(b.isBrowseTreeId("action:collection-radio"))
        assertTrue(b.isBrowseTreeId("album:x:y"))
        assertTrue(b.isBrowseTreeId("album-shuffle:x:y"))
        assertTrue(b.isBrowseTreeId("artist:x"))
        assertTrue(b.isBrowseTreeId("artist-shuffle:x"))
        assertTrue(b.isBrowseTreeId("playlist:x"))
        assertTrue(b.isBrowseTreeId("playlist-shuffle:x"))
        assertTrue(b.isBrowseTreeId("playlist-track:1:x"))
        assertTrue(b.isBrowseTreeId("loved-track:x"))
        // A For You tile reaches playback only through this check.
        assertTrue(b.isBrowseTreeId("for-you:ALBUM:a1"))
        assertTrue(b.isBrowseTreeId("for-you:PLAYLIST:listenbrainz:week-1"))
        assertFalse(b.isBrowseTreeId("for-you:ALBUM"))
        assertFalse(b.isBrowseTreeId("search-track:1"))
        assertFalse(b.isBrowseTreeId("something"))
        assertFalse(b.isBrowseTreeId("playlist-track:x:y"))
    }
}

class CarArtistPageTest {
    private val library = listOf(
        Track(id = "1", title = "Old Friends", artist = "Pinegrove", album = "Cardinal", year = 2016, trackNumber = 1),
        Track(id = "2", title = "Intrepid", artist = "Pinegrove", album = "Skylight", year = 2018, trackNumber = 1),
        Track(id = "3", title = "Need 2", artist = "Pinegrove", album = "Everything So Far", trackNumber = 1),
        Track(id = "4", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine", year = 1998),
    )
    private val top = (1..10).map { Track(id = "top$it", title = "Top $it", artist = "Pinegrove") }

    private fun browse(answer: (suspend (String) -> com.parachord.shared.playback.CatalogQueue?)?) =
        CarBrowse(FakeSource(library = library), artistTopSongs = answer)

    @Test
    fun `an artist page is Play top 10 tracks — then their albums newest first`() = runTest {
        val b = browse { name ->
            com.parachord.shared.playback.CatalogQueue(top, com.parachord.shared.playback.CatalogQueues.artistContext(name))
        }
        val rows = b.children(CarIds.artist("pinegrove"))
        assertEquals("Play top 10 tracks", rows[0].title)
        assertTrue(rows[0].isPlayable)
        // No list of the tracks themselves: just the button, then the albums.
        assertEquals(listOf(CarItemKind.ACTION, CarItemKind.ALBUM, CarItemKind.ALBUM, CarItemKind.ALBUM), rows.map { it.kind })
        val albums = rows.filter { it.group == CarGroups.ALBUMS }
        // Newest first; an album with no year last. Massive Attack's isn't theirs.
        assertEquals(listOf("Skylight", "Cardinal", "Everything So Far"), albums.map { it.title })
        assertEquals(listOf("2018", "2016", "Pinegrove"), albums.map { it.subtitle })
        assertTrue(albums.all { it.itemLayout == CarItemLayout.GRID && it.isBrowsable })
        val play = b.playRequest(rows[0].id)!!
        assertEquals(top.map { it.id }, play.tracks.map { it.id })
        assertEquals(0, play.startIndex)
        assertEquals("artist", play.context?.type)
    }

    @Test
    fun `with no top tracks the page lists their library tracks after Shuffle`() = runTest {
        for (b in listOf(browse(null), browse { null }, browse { throw IllegalStateException("offline") })) {
            val rows = b.children(CarIds.artist("pinegrove"))
            assertEquals("Shuffle", rows[0].title)
            assertEquals(
                listOf("Old Friends", "Need 2", "Intrepid"),
                rows.filter { it.group == CarGroups.IN_YOUR_LIBRARY }.map { it.title },
            )
            assertEquals(3, rows.count { it.group == CarGroups.ALBUMS })
            // No "Play top 10 tracks" row, but its id can still be tapped (a stale
            // tree): it plays their library songs rather than claiming nothing plays
            // (#937 review: the second look can be refused by a cooldown).
            val fallback = b.playRequest(CarIds.artistTop("pinegrove"))!!
            assertEquals(
                listOf("Old Friends", "Need 2", "Intrepid"),
                fallback.tracks.map { it.title },
            )
        }
    }

}

class CarForYouHomeRowsTest {
    private val playlist = Playlist(id = "p1", name = "Road Trip", tracksChangedAt = 5, artworkUrl = "https://art/p1")
    private val love = Track(id = "t1", title = "Old Friends", artist = "Pinegrove", album = "Cardinal", addedAt = 9, artworkUrl = "https://art/cardinal")
    private val mix = com.parachord.shared.home.HistoryMix(
        id = "dj", name = "Daily Jams", title = "Daily Jams", url = "https://lb/dj",
        resolverId = "listenbrainz", resolverName = "ListenBrainz", imageUrl = "https://art/dj",
    )
    private val played = mutableListOf<String>()

    private val home = object : CarHomeSource {
        override suspend fun rows() = CarHomeRows(
            jump = listOf(com.parachord.shared.home.JumpTile.Playlist(playlist, "Playlist")),
            loves = listOf(love),
            mixes = listOf(mix),
        )
        override suspend fun playTile(tile: com.parachord.shared.home.JumpTile): com.parachord.shared.home.HomeQueue {
            played += "tile"
            return com.parachord.shared.home.HomeQueue.Play(listOf(love), com.parachord.shared.home.jumpTileContext(tile))
        }
        override suspend fun playMix(mix: com.parachord.shared.home.HistoryMix): com.parachord.shared.home.HomeQueue {
            played += "mix:${mix.id}"
            return com.parachord.shared.home.HomeQueue.Failed("Could not load Daily Jams")
        }
        override suspend fun playAlbum(title: String, artist: String): com.parachord.shared.home.HomeQueue {
            played += "album:$title"
            return com.parachord.shared.home.HomeQueue.Play(listOf(love), com.parachord.shared.playback.CatalogQueues.albumContext(title, artist))
        }
        override suspend fun playLoves(): com.parachord.shared.home.HomeQueue {
            played += "loves"
            return com.parachord.shared.home.HomeQueue.Play(listOf(love), com.parachord.shared.playback.PlaybackContext("loves", "Recent Loves"), null)
        }
        override suspend fun playPlaylist(id: String, name: String): com.parachord.shared.home.HomeQueue {
            played += "playlist:$id"
            return com.parachord.shared.home.HomeQueue.Play(
                listOf(love), com.parachord.shared.playback.PlaybackContext("playlist", name, id),
            )
        }
    }

    @Test
    fun `a playlist on Home plays when tapped — the Playlists tab still opens it`() = runTest {
        val b = CarBrowse(FakeSource(playlists = listOf(playlist), collection = listOf(love)), home = home, nowMs = { NOW })
        val tile = b.children(CarIds.HOME).single { it.group == HomeCopy.PLAYLISTS_TITLE }
        assertEquals(CarIds.homePlaylist(playlist.id), tile.id)
        assertEquals(playlist.name, tile.title)
        assertTrue(tile.isPlayable && !tile.isBrowsable)
        assertEquals(CarItemKind.PLAYLIST, tile.kind)
        // A car that cached the id finds the same playable tile.
        assertEquals(tile.copy(group = null), b.item(tile.id))

        val tap = b.tap(tile.id) as CarTap.Play
        assertEquals(listOf("playlist:${playlist.id}"), played)
        assertEquals(com.parachord.shared.playback.PlaybackContext("playlist", playlist.name, playlist.id), tap.request.context)
        assertEquals(null, tap.request.shuffle)

        val row = b.children(CarIds.PLAYLISTS).single { it.id == CarIds.playlist(playlist.id) }
        assertTrue(row.isBrowsable && !row.isPlayable)
    }

    @Test
    fun `with Home tiles set to open — tiles with a page open it and the rest still play`() = runTest {
        val feeds = object : CarHomeSource by home {
            override suspend fun rows() = CarHomeRows(
                jump = listOf(
                    com.parachord.shared.home.JumpTile.Playlist(playlist, "Playlist"),
                    com.parachord.shared.home.JumpTile.Album(com.parachord.shared.home.LoveAlbum("Cardinal", "Pinegrove", "Old Friends", null)),
                ),
                loves = listOf(love),
                mixes = listOf(mix),
                freshDrops = listOf(CarAlbumCard("Cardinal", "Pinegrove", null, "2016"), CarAlbumCard("Fresh", "Artist F", null, "2026")),
            )
        }
        val b = CarBrowse(
            FakeSource(playlists = listOf(playlist), collection = listOf(love)), home = feeds, nowMs = { NOW },
            homeTileTap = { CarHomeTileTap.OPEN },
        )
        val items = b.children(CarIds.HOME)
        fun opens(id: String) = items.single { it.id == id }.let { it.isBrowsable && !it.isPlayable }
        fun plays(id: String) = items.single { it.id == id }.let { it.isPlayable && !it.isBrowsable }

        // Your playlists, and a playlist in Jump back in: the playlist's page.
        assertTrue(opens(CarIds.homePlaylist(playlist.id)))
        assertEquals(b.children(CarIds.playlist(playlist.id)), b.children(CarIds.homePlaylist(playlist.id)))
        val jumpPlaylist = items.single { it.group == HomeCopy.JUMP_BACK_IN && it.title == playlist.name }
        assertTrue(jumpPlaylist.isBrowsable && !jumpPlaylist.isPlayable)
        assertEquals(b.children(CarIds.playlist(playlist.id)), b.children(jumpPlaylist.id))
        // Recent Loves: Loved Songs.
        assertTrue(opens(CarIds.HOME_LOVES))
        assertEquals(b.children(CarIds.LOVED), b.children(CarIds.HOME_LOVES))
        // An album you have opens its page, from Jump back in or a feed.
        val jumpAlbum = items.single { it.group == HomeCopy.JUMP_BACK_IN && it.title == "Cardinal" }
        assertTrue(jumpAlbum.isBrowsable)
        val albumPage = b.children(jumpAlbum.id)
        assertTrue(albumPage.isNotEmpty())
        assertTrue(opens(CarIds.homeAlbum("Cardinal", "Pinegrove")))
        assertEquals(albumPage, b.children(CarIds.homeAlbum("Cardinal", "Pinegrove")))
        // An album you don't have: the tracks it would play, from Home's own queue.
        val fresh = CarIds.homeAlbum("Fresh", "Artist F")
        assertTrue(opens(fresh))
        val freshPage = b.children(fresh).filter { it.kind != CarItemKind.ARTIST }
        assertEquals(listOf("Play", "Shuffle", love.title), freshPage.map { it.title })
        val fromTrack = (b.tap(freshPage[2].id) as CarTap.Play).request
        assertEquals(listOf(love.id), fromTrack.tracks.map { it.id })
        assertEquals(0, fromTrack.startIndex)
        assertEquals(true, (b.tap(freshPage[1].id) as CarTap.Play).request.shuffle)
        // The page and its rows read Home's queue once.
        assertEquals(1, played.count { it.startsWith("album:") })
        // No page in the car: a mix, Collection Radio.
        assertTrue(plays(CarIds.mix(mix.id)))
        assertTrue(plays(CarIds.COLLECTION_RADIO))
        assertTrue(b.children(CarIds.mix(mix.id)).isEmpty())
        // A car that cached the playlist tile's id finds it opening too.
        assertTrue(b.item(CarIds.homePlaylist(playlist.id))!!.isBrowsable)
        // The Playlists tab is unchanged.
        assertTrue(b.children(CarIds.PLAYLISTS).single { it.id == CarIds.playlist(playlist.id) }.isBrowsable)
    }

    @Test
    fun `Home tiles play when the setting is play`() = runTest {
        val b = CarBrowse(
            FakeSource(playlists = listOf(playlist), collection = listOf(love)), home = home, nowMs = { NOW },
            homeTileTap = { CarHomeTileTap.PLAY },
        )
        val items = b.children(CarIds.HOME).filter { it.kind != CarItemKind.FOLDER }
        assertTrue(items.isNotEmpty())
        assertTrue(items.all { it.isPlayable && !it.isBrowsable })
    }

    @Test
    fun `the Home tile setting reads an unknown value as play`() {
        assertEquals(CarHomeTileTap.PLAY, CarHomeTileTap.fromKey(null))
        assertEquals(CarHomeTileTap.PLAY, CarHomeTileTap.fromKey("bogus"))
        assertEquals(CarHomeTileTap.OPEN, CarHomeTileTap.fromKey("open"))
    }

    @Test
    fun `a Home playlist that's gone says there's nothing to play`() = runTest {
        val b = CarBrowse(FakeSource(), home = home, nowMs = { NOW })
        assertEquals(CarTap.Say(CarMessages.NOTHING_TO_PLAY), b.tap(CarIds.homePlaylist("gone")))
        assertTrue(played.isEmpty())
    }

    @Test
    fun `Home opens with the radio — then Jump back in — then Made from your listening`() = runTest {
        val b = CarBrowse(FakeSource(collection = listOf(love)), home = home)
        assertEquals(listOf("browse:home", "browse:collection", "browse:playlists"), b.children(CarIds.ROOT).map { it.id })
        val items = b.children(CarIds.HOME)
        assertEquals(CarIds.COLLECTION_RADIO, items[0].id)
        // Collection Radio leads the Jump back in row rather than sitting alone.
        assertEquals(listOf("Collection Radio", "Road Trip"), items.filter { it.group == "Jump back in" }.map { it.title })
        assertEquals(
            listOf("Recent Loves", "Daily Jams"),
            items.filter { it.group == "Made from your listening" }.map { it.title },
        )
        assertEquals(null, items[0].artworkUrl) // the purple radio tile
        assertEquals("https://art/p1", items[1].artworkUrl)
        assertEquals("ListenBrainz", items.first { it.title == "Daily Jams" }.subtitle)
    }

    @Test
    fun `Home lists Collection Radio then Jump back in then mixes then playlists then feeds then on air`() = runTest {
        val feeds = object : CarHomeSource by home {
            override suspend fun rows() = CarHomeRows(
                jump = listOf(com.parachord.shared.home.JumpTile.Playlist(playlist, "Playlist")),
                loves = listOf(love),
                mixes = listOf(mix),
                freshDrops = listOf(CarAlbumCard("Fresh", "Artist F", null, "2026")),
                criticalDarlings = listOf(CarAlbumCard("Darling", "Artist D", null, "2026")),
            )
        }
        val playlists = (1..8).map { pl("q$it", tracksChangedAt = NOW - it * HOUR) } + pl("old", tracksChangedAt = 1)
        val friend = com.parachord.shared.model.Friend(
            id = "f1", username = "kutx", service = "listenbrainz", displayName = "KUTX", addedAt = 0,
            cachedTrackName = "Song", cachedTrackArtist = "Band",
            cachedTrackTimestamp = com.parachord.shared.platform.currentTimeMillis() / 1000 - 30,
        )
        val b = CarBrowse(FakeSource(playlists = playlists), home = feeds, friends = { listOf(friend) }, nowMs = { NOW }, backgroundScope = backgroundScope)
        val items = b.children(CarIds.HOME)
        assertEquals(
            listOf(
                "Jump back in", "Made from your listening", HomeCopy.PLAYLISTS_TITLE,
                CarGroups.FRESH_DROPS, CarGroups.CRITICAL_DARLINGS, CarGroups.ON_AIR,
            ),
            items.mapNotNull { it.group }.distinct(),
        )
        // Nine playlists: six shown, still freshest first (this category is ordered),
        // then the See all tile that opens the rest.
        val yours = items.filter { it.group == HomeCopy.PLAYLISTS_TITLE && it.kind != CarItemKind.FOLDER }
        assertEquals(CAR_SECTION_TILES, yours.size)
        assertTrue(yours.all { it.id.startsWith("home-playlist:") && it.isPlayable && !it.isBrowsable })
        val seeAll = items.single { it.group == HomeCopy.PLAYLISTS_TITLE && it.kind == CarItemKind.FOLDER }
        assertEquals(CarIds.seeAll(CarSectionKeys.HOME_PLAYLISTS), seeAll.id)
        assertEquals("See all", seeAll.title)
        assertEquals("9 items", seeAll.subtitle)
    }

    @Test
    fun `Recommendations holds no Home rows`() = runTest {
        val b = CarBrowse(FakeSource(collection = listOf(love)), home = home)
        val items = b.children(CarIds.RECOMMENDATIONS)
        assertTrue(items.none { it.id.startsWith("jump:") || it.id.startsWith("home-album:") || it.id.startsWith("listen-along:") })
        assertTrue(items.none { it.id == CarIds.COLLECTION_RADIO })
        assertTrue(items.all { it.id.startsWith("for-you:") })
    }

    @Test
    fun `a cached For You id gives Home's children`() = runTest {
        val b = CarBrowse(FakeSource(collection = listOf(love)), home = home)
        assertEquals(b.children(CarIds.HOME), b.children(CarIds.FOR_YOU))
        assertNotNull(b.item(CarIds.FOR_YOU))
    }

    @Test
    fun `a home tile plays its queue — and one that failed plays nothing`() = runTest {
        val b = CarBrowse(FakeSource(collection = listOf(love)), home = home)
        val tile = b.playRequest(CarIds.jump("playlist:p1"))!!
        assertEquals(listOf("t1"), tile.tracks.map { it.id })
        assertEquals("playlist", tile.context?.type)
        assertEquals("loves", b.playRequest(CarIds.HOME_LOVES)!!.context?.type)
        assertNull(b.playRequest(CarIds.mix("dj")))
        assertNull(b.playRequest(CarIds.jump("playlist:gone")))
        assertEquals(listOf("tile", "loves", "mix:dj"), played)
        assertTrue(b.isBrowseTreeId(CarIds.mix("dj")))
        assertTrue(b.isBrowseTreeId(CarIds.HOME_LOVES))
    }

    @Test
    fun `a search lists albums that play and artists that open — never Various Artists`() = runTest {
        val extras = carSearchExtras(
            albums = listOf(com.parachord.shared.metadata.AlbumSearchResult(title = "Cardinal: Deluxe", artist = "Pinegrove")),
            artists = listOf(
                com.parachord.shared.metadata.ArtistInfo(name = "Pinegrove"),
                com.parachord.shared.metadata.ArtistInfo(name = "Various Artists"),
            ),
        )
        assertEquals(listOf("Cardinal: Deluxe", "Pinegrove"), extras.map { it.title })
        assertEquals(listOf(CarGroups.ALBUMS, CarGroups.ARTISTS), extras.map { it.group })
        val b = CarBrowse(FakeSource(collection = listOf(love)), home = home)
        // The album's title has a ':' of its own, and still plays as itself.
        assertEquals("album", b.playRequest(extras[0].id)!!.context?.type)
        assertEquals("album:Cardinal: Deluxe", played.last())
        // An artist not in the library still has a page, with their name as written.
        assertEquals("Pinegrove", b.item(extras[1].id)!!.title)
        assertTrue(extras[1].isBrowsable)
    }

    @Test
    fun `recommendations sit under a section named for what they are`() {
        assertEquals("Albums you might love", carForYouGroup(com.parachord.shared.recommendations.RecommendationType.ALBUM))
        assertEquals("Tracks for you", carForYouGroup(com.parachord.shared.recommendations.RecommendationType.SONG))
    }
}

class CarPlaceholderArtTest {
    private fun item(id: String, kind: CarItemKind) = CarItem(id, "x", null, null, null, false, true, kind)

    @Test
    fun `nothing is a blank square — and play and shuffle rows read as buttons`() {
        assertEquals(CarArt.SHUFFLE, carPlaceholderArt(item(CarIds.albumShuffle("a"), CarItemKind.ACTION)))
        assertEquals(CarArt.RADIO, carPlaceholderArt(item(CarIds.COLLECTION_RADIO, CarItemKind.ACTION)))
        assertEquals(CarArt.PLAY, carPlaceholderArt(item(CarIds.artistTop("a"), CarItemKind.ACTION)))
        assertEquals(CarArt.PLAY, carPlaceholderArt(item(CarIds.albumPlay("a"), CarItemKind.ACTION)))
        assertEquals(CarArt.MUSIC, carPlaceholderArt(item("album:a", CarItemKind.ALBUM)))
        assertEquals(CarArt.ARTIST, carPlaceholderArt(item("artist:a", CarItemKind.ARTIST)))
        assertEquals(CarArt.PLAYLIST, carPlaceholderArt(item("playlist:a", CarItemKind.PLAYLIST)))
        assertEquals(null, carPlaceholderArt(item(CarIds.ALBUMS, CarItemKind.FOLDER)))
        assertEquals(CarArt.LOVED, carPlaceholderArt(item(CarIds.LOVED, CarItemKind.FOLDER)))
        assertEquals(CarArt.ARTIST, carPlaceholderArt(item(CarIds.listenAlong("kutx"), CarItemKind.RECOMMENDATION)))
    }
}

class CarArtistPhotoTest {
    @Test
    fun `artist rows show the artist's photo — and their cover when none answers`() = runTest {
        val library = listOf(
            Track(id = "1", title = "Spin Our Wheels", artist = "Sloan", album = "12", artworkUrl = "https://art/12"),
            Track(id = "2", title = "Old Friends", artist = "Pinegrove", album = "Cardinal", artworkUrl = "https://art/cardinal"),
        )
        val b = CarBrowse(
            FakeSource(library = library),
            artistImage = { name -> if (name == "Sloan") "https://photo/sloan" else null },
        )
        val artists = b.children(CarIds.ARTISTS)
        assertEquals(listOf("https://art/cardinal", "https://photo/sloan"), artists.map { it.artworkUrl })
        val goTo = b.children(b.children(CarIds.ALBUMS).first { it.title == "12" }.id).first()
        assertEquals("Sloan", goTo.title)
        assertEquals("https://photo/sloan", goTo.artworkUrl)
    }
}

class CarArtistDiscographyTest {
    @Test
    fun `an artist page lists their discography newest first — owned albums open — others play`() = runTest {
        val library = listOf(Track(id = "1", title = "Spin Our Wheels", artist = "Sloan", album = "12", year = 2018, artworkUrl = "https://art/12"))
        val disco = listOf(
            com.parachord.shared.metadata.AlbumSearchResult(title = "Twice Removed", artist = "Sloan", year = 1994),
            com.parachord.shared.metadata.AlbumSearchResult(title = "12", artist = "Sloan", year = 2018),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Steady", artist = "Sloan", year = 2022),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Steady - EP", artist = "Sloan", year = 2022),
        )
        val b = CarBrowse(FakeSource(library = library), artistAlbums = { disco })
        val albums = b.children(CarIds.artist("sloan")).filter { it.group == CarGroups.ALBUMS }
        assertEquals(listOf("Steady", "12", "Twice Removed"), albums.map { it.title })
        assertEquals(listOf("2022", "2018", "1994"), albums.map { it.subtitle })
        // "12" is in the library, so it opens its page; the others play.
        assertTrue(albums[1].isBrowsable && !albums[1].isPlayable)
        assertTrue(albums[0].isPlayable && !albums[0].isBrowsable)
    }
}

class CarOnAirFriendsTest {
    private val nowSec = com.parachord.shared.platform.currentTimeMillis() / 1000

    private fun friend(id: String, track: String?, secondsAgo: Long, hides: Boolean = false) =
        com.parachord.shared.model.Friend(
            id = id, username = id, service = "listenbrainz", displayName = id.uppercase(), addedAt = 0,
            cachedTrackName = track, cachedTrackArtist = "Artist $id", cachedTrackTimestamp = nowSec - secondsAgo,
            hidesListening = hides,
        )

    @Test
    fun `on air friends close For You — with what they're playing — and a tap names who to follow`() = runTest {
        val list = listOf(
            friend("kutx", "Overthrown", 30),
            friend("old", "Gone", 3_600),
            friend("hidden", "Secret", 10, hides = true),
            friend("newer", "Spin Our Wheels", 5),
        )
        val b = CarBrowse(FakeSource(), home = null, friends = { list }, recommendations = null, backgroundScope = backgroundScope)
        assertEquals(listOf("kutx", "newer").sorted(), carOnAirFriends(list).map { it.id }.sorted())
        assertEquals("newer", carOnAirFriends(list).first().id)
        val items = b.children(CarIds.HOME).filter { it.group == CarGroups.ON_AIR }
        assertEquals(listOf("NEWER", "KUTX"), items.map { it.title })
        assertEquals("Spin Our Wheels · Artist newer", items[0].subtitle)
        assertEquals("kutx", b.listenAlongFriend(items[1].id)?.id)
        // A tile tapped after its friend went quiet still follows them.
        assertEquals("old", b.listenAlongFriend(CarIds.listenAlong("old"))?.id)
        assertNull(b.listenAlongFriend(CarIds.listenAlong("nobody")))
        assertNull(b.playRequest(items[0].id))
        assertTrue(b.isBrowseTreeId(items[0].id))
    }
}

class CarArtistReleaseSectionsTest {
    @Test
    fun `an artist page splits Albums — EPs — Singles — each newest first`() = runTest {
        val disco = listOf(
            com.parachord.shared.metadata.AlbumSearchResult(title = "Steady", artist = "Sloan", year = 2022, releaseType = "album"),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Spin Our Wheels", artist = "Sloan", year = 2018, releaseType = "single"),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Peppermint", artist = "Sloan", year = 1992, releaseType = "EP"),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Twice Removed", artist = "Sloan", year = 1994, releaseType = "album"),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Live", artist = "Sloan", year = 2001, releaseType = "compilation"),
            com.parachord.shared.metadata.AlbumSearchResult(title = "Unknown", artist = "Sloan"),
        )
        val items = carArtistPageAlbums(disco, emptyList())
        assertEquals(
            listOf("Steady", "Live", "Twice Removed", "Unknown", "Peppermint", "Spin Our Wheels"),
            items.map { it.title },
        )
        assertEquals(
            listOf(CarGroups.ALBUMS, CarGroups.ALBUMS, CarGroups.ALBUMS, CarGroups.ALBUMS, CarGroups.EPS, CarGroups.SINGLES),
            items.map { it.group },
        )
    }
}

class CarCoverUrlTest {
    @Test
    fun `cover art archive thumbnails are asked for at 500 px — other covers as given`() {
        assertEquals(
            "https://coverartarchive.org/release-group/668a1591-ea69-35da-8f88-82d01a329ccf/front-500",
            carCoverUrl("https://coverartarchive.org/release-group/668a1591-ea69-35da-8f88-82d01a329ccf/front-250"),
        )
        assertEquals(
            "https://coverartarchive.org/release/abc-123/front-500",
            carCoverUrl("https://coverartarchive.org/release/abc-123/front-250.jpg"),
        )
        assertEquals("https://i.scdn.co/image/ab67", carCoverUrl("https://i.scdn.co/image/ab67"))
        assertEquals(
            "https://coverartarchive.org/release/abc/front",
            carCoverUrl("https://coverartarchive.org/release/abc/front"),
        )
    }
}

class CarAlbumsFromCollectionTest {
    @Test
    fun `the albums tab is the collection's cards — not every loved song's album`() = runTest {
        val loved = Track(id = "1", title = "Spin Our Wheels", artist = "Sloan", album = "12")
        val card = com.parachord.shared.library.CollectionAlbum(
            album = com.parachord.shared.model.Album(id = "a1", title = "Cardinal", artist = "Pinegrove", artworkUrl = "https://art/cardinal"),
            key = "pinegrove:cardinal", savedIds = listOf("a1"),
            tracks = listOf(Track(id = "2", title = "Old Friends", artist = "Pinegrove", album = "Cardinal")),
            isLocal = false,
        )
        val source = object : CarLibrarySource by FakeSource(library = listOf(loved)) {
            override suspend fun albums() = listOf(card)
        }
        val items = CarBrowse(source).children(CarIds.ALBUMS)
        assertEquals(listOf("Cardinal"), items.map { it.title })
        assertEquals(listOf("Old Friends"), CarBrowse(source).children(items[0].id).filter { it.kind == CarItemKind.TRACK }.map { it.title })
    }

    @Test
    fun `a recommended playlist's tile names its service`() {
        val item = com.parachord.shared.recommendations.RecommendationItem(
            type = com.parachord.shared.recommendations.RecommendationType.PLAYLIST, id = "p", name = "Get Up!",
            resolverId = "applemusic",
        )
        assertEquals("Apple Music", carForYouSubtitle(item))
        assertEquals("Amazon Music", carForYouSubtitle(item.copy(resolverName = "Amazon Music")))
    }
}

class CarArtistsFromCollectionTest {
    @Test
    fun `the artists tab is the collection's cards — not every loved song's artist`() = runTest {
        val loved = Track(id = "1", title = "Spin Our Wheels", artist = "Sloan", album = "12")
        val pg = Track(id = "2", title = "Old Friends", artist = "Pinegrove", album = "Cardinal")
        val card = com.parachord.shared.library.CollectionArtist(
            artist = com.parachord.shared.model.Artist(id = "ar1", name = "Pinegrove", imageUrl = "https://photo/pg"),
            key = "pinegrove", trackCount = null, isLocal = false,
        )
        val source = object : CarLibrarySource by FakeSource(library = listOf(loved, pg)) {
            override suspend fun artists() = listOf(card)
        }
        val items = CarBrowse(source).children(CarIds.ARTISTS)
        assertEquals(listOf("Pinegrove"), items.map { it.title })
        assertEquals("https://photo/pg", items[0].artworkUrl)
    }
}

class CarTabIconTest {
    @Test
    fun `each root tab has its icon — nothing else does`() {
        assertEquals(CarTabIcon.HOME, carTabIcon(CarIds.HOME))
        assertEquals(CarTabIcon.RECOMMENDATIONS, carTabIcon(CarIds.RECOMMENDATIONS))
        assertEquals(CarTabIcon.COLLECTION, carTabIcon(CarIds.COLLECTION))
        assertEquals(null, carTabIcon(CarIds.FOR_YOU))
        assertEquals(CarTabIcon.PLAYLISTS, carTabIcon(CarIds.PLAYLISTS))
        assertEquals(null, carTabIcon(CarIds.LOVED))
    }
}

class CarCollectionTabTest {
    private fun song(id: String, title: String) = Track(id = id, title = title, artist = "Artist", album = "Album")

    @Test
    fun `Collection lists radio then Artists Albums Tracks Friends`() = runTest {
        val items = CarBrowse(FakeSource(collection = listOf(song("a", "A")))).children(CarIds.COLLECTION)
        assertEquals(
            listOf(CarIds.COLLECTION_RADIO, CarIds.ARTISTS, CarIds.ALBUMS, CarIds.TRACKS, CarIds.FRIENDS),
            items.map { it.id },
        )
        assertTrue(items.none { it.id == CarIds.LOVED })
        assertEquals(listOf("Artists", "Albums", "Tracks", "Friends"), items.drop(1).map { it.title })
        assertEquals(CarItemLayout.LIST, CarBrowse(FakeSource()).item(CarIds.COLLECTION)?.layout)
        assertEquals(CarItemLayout.LIST, items.first { it.id == CarIds.TRACKS }.layout)
        assertEquals(CarIds.FRIENDS, CarBrowse(FakeSource()).item(CarIds.FRIENDS)?.id)
        assertTrue(CarBrowse(FakeSource()).children(CarIds.FRIENDS).isEmpty())
    }

    @Test
    fun `Collection hides radio when empty and tapping stale radio says nothing to play`() = runTest {
        val browse = CarBrowse(FakeSource())
        val items = browse.children(CarIds.COLLECTION)
        assertEquals(
            listOf(CarIds.ARTISTS, CarIds.ALBUMS, CarIds.TRACKS, CarIds.FRIENDS),
            items.map { it.id },
        )
        assertEquals(emptyList(), browse.children(CarIds.HOME))
        assertEquals(CarTap.Say(CarMessages.NOTHING_TO_PLAY), browse.tap(CarIds.COLLECTION_RADIO))
        assertEquals(null, browse.playRequest(CarIds.COLLECTION_RADIO))
    }

    @Test
    fun `Tracks is Shuffle then songs A-Z`() = runTest {
        val src = FakeSource(library = listOf(song("1", "banana"), song("2", "Apple"), song("3", "cherry")))
        val items = CarBrowse(src).children(CarIds.TRACKS)
        assertEquals(CarIds.TRACKS_SHUFFLE, items[0].id)
        assertEquals(CarItemKind.ACTION, items[0].kind)
        assertEquals(listOf("Apple", "banana", "cherry"), items.drop(1).map { it.title })
        assertEquals(listOf("track:2", "track:1", "track:3"), items.drop(1).map { it.id })
        assertTrue(CarIds.isPaged(CarIds.TRACKS))
        assertTrue(CarBrowse(src).isBrowseTreeId("track:1"))
        assertTrue(CarBrowse(src).isBrowseTreeId(CarIds.TRACKS_SHUFFLE))
        assertEquals(CarArt.SHUFFLE, carPlaceholderArt(items[0]))
    }

    @Test
    fun `Tracks is capped`() = runTest {
        val many = (0 until CAR_TRACKS_CAP + 20).map { song("s$it", "t${it.toString().padStart(4, '0')}") }
        val items = CarBrowse(FakeSource(library = many)).children(CarIds.TRACKS)
        assertEquals(CAR_TRACKS_CAP, items.size - 1)
    }

    @Test
    fun `a track tap plays the list from that song`() = runTest {
        val src = FakeSource(library = listOf(song("1", "banana"), song("2", "Apple"), song("3", "cherry")))
        val browse = CarBrowse(src)
        val req = browse.playRequest(CarIds.track("1"))!!
        assertEquals(listOf("2", "1", "3"), req.tracks.map { it.id })
        assertEquals(1, req.startIndex)
        assertEquals("Tracks", req.context?.name)
        val shuffle = browse.playRequest(CarIds.TRACKS_SHUFFLE)!!
        assertEquals(true, shuffle.shuffle)
        assertEquals(3, shuffle.tracks.size)
    }

    @Test
    fun `an unknown track id plays nothing`() = runTest {
        assertNull(CarBrowse(FakeSource(library = listOf(song("1", "A")))).playRequest(CarIds.track("nope")))
    }
}

class CarFriendsTest {
    private val nowSec = com.parachord.shared.platform.currentTimeMillis() / 1000

    private fun friend(id: String, name: String, onAir: Boolean = false, playedSecondsAgo: Long? = 3_600) =
        com.parachord.shared.model.Friend(
            id = id, username = id, service = "listenbrainz", displayName = name, addedAt = 0,
            cachedTrackName = if (onAir) "Song" else null,
            cachedTrackArtist = if (onAir) "Band" else null,
            cachedTrackTimestamp = if (onAir) nowSec - 30 else playedSecondsAgo?.let { nowSec - it } ?: 0,
        )

    private val kutx = friend("kutx", "kutx", onAir = true)
    private val ann = friend("ann", "Ann", playedSecondsAgo = 3_600)
    private val zed = friend("zed", "Zed", playedSecondsAgo = 7_200)
    private val olga = friend("olga", "Olga", playedSecondsAgo = 20L * 24 * 60 * 60)
    private val nil = friend("nil", "Nil", playedSecondsAgo = null)

    private fun isTop(i: CarItem) = i.group?.startsWith(CarGroups.TOP_TRACKS) == true
    private fun song(title: String, artist: String = "Band") = Track(id = "x-$title", title = title, artist = artist)

    private fun kotlinx.coroutines.test.TestScope.browse(
        recent: (suspend (com.parachord.shared.model.Friend) -> List<Track>)? = { listOf(song("R1"), song("R2")) },
        top: (suspend (com.parachord.shared.model.Friend) -> List<Track>)? = { listOf(song("T1"), song("T2"), song("T3")) },
        cover: (suspend (Track) -> String?)? = null,
        friends: List<com.parachord.shared.model.Friend> = listOf(zed, kutx, ann, olga, nil),
        scope: kotlinx.coroutines.CoroutineScope? = null,
        changed: (String) -> Unit = {},
        topPeriod: String = "7day",
    ) = CarBrowse(
        FakeSource(), friends = { friends },
        friendRecentTracks = recent,
        friendTopTracks = top?.let { t -> { f -> com.parachord.shared.repository.ListenerTopTracks(t(f), topPeriod) } },
        trackCover = cover,
        onChildrenChanged = changed,
        backgroundScope = scope ?: this.backgroundScope,
    )

    private fun lastFm(id: String, name: String, onAir: Boolean) =
        friend(id, name, onAir).copy(service = "lastfm")

    @Test
    fun `the Friends list names each service off air and on air`() = runTest {
        val fred = lastFm("fred", "Fred McIntyre", onAir = false)
        val lucy = lastFm("lucy", "Lucy", onAir = true).copy(
            cachedTrackName = "Fruits Of My Labor", cachedTrackArtist = "Lucinda Williams",
        )
        val items = browse(friends = listOf(fred, lucy, ann, kutx)).children(CarIds.FRIENDS)
        val bySub = items.associate { CarIds.friendIdOrNull(it.id) to it.subtitle }
        assertEquals("Last.fm", bySub["fred"])
        assertEquals("Last.fm · Fruits Of My Labor · Lucinda Williams", bySub["lucy"])
        assertEquals("ListenBrainz", bySub["ann"])
        assertEquals("ListenBrainz · Song · Band", bySub["kutx"])
    }

    @Test
    fun `On air now keeps the track and artist line`() = runTest {
        assertEquals("Song · Band", carFriendSubtitle(kutx))
    }

    @Test
    fun `a friend's top tracks get covers within the wait`() = runTest {
        val rows = browse(cover = { t -> "https://art/${t.title}" }).children(CarIds.friend("ann"))
        val top = rows.filter { isTop(it) }
        assertEquals(listOf("https://art/T1", "https://art/T2", "https://art/T3"), top.map { it.artworkUrl })
    }

    @Test
    fun `a slow cover lookup keeps the placeholder and does not hold the page`() = runTest {
        val rows = browse(cover = { kotlinx.coroutines.delay(CAR_ARTIST_PHOTO_WAIT_MS + 1); "https://late" })
            .children(CarIds.friend("ann"))
        val top = rows.filter { isTop(it) }
        assertEquals(3, top.size)
        assertTrue(top.all { it.artworkUrl == null })
    }

    @Test
    fun `a cover lookup that throws or finds nothing keeps that track's placeholder`() = runTest {
        val rows = browse(cover = { t ->
            when (t.title) { "T1" -> error("boom"); "T2" -> null; else -> "https://art/T3" }
        }).children(CarIds.friend("ann"))
        assertEquals(listOf(null, null, "https://art/T3"), rows.filter { isTop(it) }.map { it.artworkUrl })
    }

    @Test
    fun `only the first fifteen tracks are looked up`() = runTest {
        var asked = 0
        val many = (1..60).map { song("S$it") }
        browse(top = { many }, cover = { asked++; "u" }).children(CarIds.friend("ann"))
        assertEquals(CAR_FRIEND_TRACK_COVERS, asked)
        assertEquals(15, CAR_FRIEND_TRACK_COVERS)
    }

    @Test
    fun `a second visit to a friend asks no cover again — hits and misses are kept`() = runTest {
        var asked = 0
        val b = browse(cover = { t -> asked++; if (t.title == "T2") null else "https://art/${t.title}" })
        val first = b.children(CarIds.friend("ann")).filter { isTop(it) }
        assertEquals(3, asked)
        val second = b.children(CarIds.friend("ann")).filter { isTop(it) }
        assertEquals(3, asked)
        assertEquals(first.map { it.artworkUrl }, second.map { it.artworkUrl })
    }

    @Test
    fun `a cover lookup that threw is asked again next time`() = runTest {
        var asked = 0
        val b = browse(cover = { asked++; error("down") })
        b.children(CarIds.friend("ann"))
        b.children(CarIds.friend("ann"))
        assertEquals(6, asked)
    }

    @Test
    fun `concurrent cover lookups all land`() = runTest {
        val many = (1..15).map { song("S$it") }
        val rows = browse(top = { many }, cover = { t -> kotlinx.coroutines.delay(10); "u-${t.title}" })
            .children(CarIds.friend("ann")).filter { isTop(it) }
        assertEquals(15, rows.count { it.artworkUrl != null })
    }

    @Test
    fun `top tracks show within 2 s of the first answer when recent listens are slow`() = runTest {
        val rows = browse(recent = { kotlinx.coroutines.delay(6_000); listOf(song("R1")) }, scope = backgroundScope)
            .children(CarIds.friend("ann"))
        assertEquals(CAR_FRIEND_SECOND_SOURCE_WAIT_MS, currentTime)
        assertEquals(3, rows.count { isTop(it) })
        assertTrue(rows.none { it.title == "Play recent listens" })
    }

    @Test
    fun `recent listens slower than the wait appear later and the car is told`() = runTest {
        val changed = mutableListOf<String>()
        val b = browse(
            recent = { kotlinx.coroutines.delay(5_000); listOf(song("R1")) },
            scope = backgroundScope, changed = { changed += it },
        )
        val first = b.children(CarIds.friend("ann"))
        assertTrue(first.none { it.title == "Play recent listens" })
        assertEquals(3, first.count { isTop(it) })
        assertTrue(changed.isEmpty())
        kotlinx.coroutines.delay(4_000)
        assertEquals(listOf(CarIds.friend("ann")), changed)
        val next = b.children(CarIds.friend("ann"))
        assertEquals("Play recent listens", next.first { it.id == CarIds.friendRecent("ann") }.title)
        val req = b.playRequest(CarIds.friendRecent("ann"))
        assertEquals(1, req?.tracks?.size)
        assertEquals(1, changed.size)
    }

    @Test
    fun `a source slower than 8 s never lands and nobody is told`() = runTest {
        val changed = mutableListOf<String>()
        val b = browse(
            recent = { kotlinx.coroutines.delay(CAR_FRIEND_TRACKS_WAIT_MS + 1_000); listOf(song("R1")) },
            scope = backgroundScope, changed = { changed += it },
        )
        b.children(CarIds.friend("ann"))
        kotlinx.coroutines.delay(CAR_FRIEND_TRACKS_WAIT_MS * 2)
        assertTrue(changed.isEmpty())
        assertTrue(b.children(CarIds.friend("ann")).none { it.title == "Play recent listens" })
    }

    @Test
    fun `a lookup cancelled by someone else's timeout leaves the friend page working and is asked again`() = runTest {
        var calls = 0
        val b = browse(
            recent = {
                calls++
                if (calls == 1) kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(1_000); listOf(song("R1")) }
                else listOf(song("R1"))
            },
            scope = backgroundScope,
        )
        val first = b.children(CarIds.friend("ann"))
        assertTrue(first.none { it.title == "Play recent listens" })
        assertEquals(3, first.count { isTop(it) })
        // A play asks again (the failed answer kept nothing) and keeps what it gets for the page.
        assertEquals(1, b.playRequest(CarIds.friendRecent("ann"))?.tracks?.size)
        val second = b.children(CarIds.friend("ann"))
        assertTrue(second.any { it.title == "Play recent listens" })
        assertEquals(2, calls)
        assertEquals(1, b.playRequest(CarIds.friendRecent("ann"))?.tracks?.size)
    }

    @Test
    fun `a second source that answers inside the 2 s is on the page`() = runTest {
        val rows = browse(recent = { kotlinx.coroutines.delay(1_500); listOf(song("R1")) }, scope = backgroundScope)
            .children(CarIds.friend("ann"))
        assertTrue(rows.any { it.title == "Play recent listens" })
        assertEquals(1_500L, currentTime)
    }

    @Test
    fun `a Last_fm friend's recent listens that take 5 s still get the Play recent listens row`() = runTest {
        val fred = lastFm("fred", "Fred McIntyre", onAir = false)
        // The Last.fm gate is shared with the friends' activity refresh: the request queues behind it.
        val rows = browse(friends = listOf(fred), top = { kotlinx.coroutines.delay(5_000); listOf(song("T1")) }, recent = { kotlinx.coroutines.delay(5_000); listOf(song("R1")) }, scope = backgroundScope)
            .children(CarIds.friend("fred"))
        assertEquals("Play recent listens", rows.first().title)
        val req = browse(friends = listOf(fred), recent = { kotlinx.coroutines.delay(5_000); listOf(song("R1")) }, scope = backgroundScope)
            .playRequest(CarIds.friendRecent("fred"))
        assertEquals(1, req?.tracks?.size)
    }

    @Test
    fun `recents slower than the wait leave no row but top tracks still show`() = runTest {
        val fred = lastFm("fred", "Fred McIntyre", onAir = false)
        val rows = browse(friends = listOf(fred), recent = { kotlinx.coroutines.delay(CAR_FRIEND_TRACKS_WAIT_MS + 1); listOf(song("R1")) })
            .children(CarIds.friend("fred"))
        assertTrue(rows.none { it.title == "Play recent listens" })
        assertEquals(3, rows.count { isTop(it) })
    }

    @Test
    fun `the friend wait is at most 8 s`() {
        assertTrue(CAR_FRIEND_TRACKS_WAIT_MS in 5_000L..8_000L)
    }

    @Test
    fun `Friends lists the recently active friends newest first with on-air subtitles`() = runTest {
        val items = browse().children(CarIds.FRIENDS)
        assertEquals(listOf(CarIds.friend("kutx"), CarIds.friend("ann"), CarIds.friend("zed")), items.map { it.id })
        assertEquals(listOf("ListenBrainz · Song · Band", "ListenBrainz", "ListenBrainz"), items.map { it.subtitle })
        assertTrue(items.all { it.isBrowsable && !it.isPlayable })
        assertEquals(CarArt.ARTIST, carPlaceholderArt(items[0]))
        assertEquals("kutx", CarIds.friendIdOrNull(items[0].id))
    }

    @Test
    fun `Friends leaves out a friend quiet for over 14 days or never heard from`() = runTest {
        val ids = browse().children(CarIds.FRIENDS).map { CarIds.friendIdOrNull(it.id) }
        assertTrue("olga" !in ids)
        assertTrue("nil" !in ids)
        val justInside = friend("in", "In", playedSecondsAgo = com.parachord.shared.library.CollectionSort.ACTIVE_WITHIN_SECONDS - 60)
        assertEquals(listOf("in"), browse(friends = listOf(justInside, olga)).children(CarIds.FRIENDS).map { CarIds.friendIdOrNull(it.id) })
    }

    @Test
    fun `a Friends row carries the friend's avatar and service line`() = runTest {
        val adam = friend("adam", "Adam").copy(service = "lastfm", avatarUrl = "https://lastfm-img/adam.png")
        val row = browse(friends = listOf(adam)).children(CarIds.FRIENDS).single()
        assertEquals("https://lastfm-img/adam.png", row.artworkUrl)
        assertEquals("Last.fm", row.subtitle)
        assertEquals(CarItemKind.FOLDER, row.kind)
        assertEquals(row, browse(friends = listOf(adam)).item(CarIds.friend("adam")))
    }

    @Test
    fun `two Friends rows with one name add each username after the service`() = runTest {
        val a1 = friend("a1", "Adam Reyer").copy(service = "lastfm", username = "adamreyer")
        val a2 = friend("a2", "Adam Reyer", onAir = true).copy(service = "lastfm", username = "areyer2")
        val subs = browse(friends = listOf(a1, a2, ann)).children(CarIds.FRIENDS)
            .associate { CarIds.friendIdOrNull(it.id) to it.subtitle }
        assertEquals("Last.fm · adamreyer", subs["a1"])
        assertEquals("Last.fm · areyer2 · Song · Band", subs["a2"])
        assertEquals("ListenBrainz", subs["ann"])
        assertEquals("Last.fm · adamreyer", browse(friends = listOf(a1, a2)).item(CarIds.friend("a1"))?.subtitle)
    }

    @Test
    fun `a page whose late covers all find none is no longer waited on`() = runTest {
        val changed = mutableListOf<String>()
        val b = browse(
            cover = { kotlinx.coroutines.delay(CAR_ARTIST_PHOTO_WAIT_MS + 1_000); null },
            scope = backgroundScope, changed = { changed += it },
        )
        b.children(CarIds.friend("ann"))
        assertEquals(setOf(CarIds.friend("ann")), b.pagesWaitingOnCovers())
        kotlinx.coroutines.delay(2_000)
        assertTrue(changed.isEmpty())
        assertTrue(b.pagesWaitingOnCovers().isEmpty())
    }

    @Test
    fun `at most four cover lookups run at once`() = runTest {
        var running = 0
        var most = 0
        val many = (1..15).map { song("S$it") }
        browse(top = { many }, cover = {
            running++; most = maxOf(most, running)
            kotlinx.coroutines.delay(100); running--; "u"
        }, scope = backgroundScope).children(CarIds.friend("ann"))
        kotlinx.coroutines.delay(5_000)
        assertEquals(4, most)
    }

    @Test
    fun `an on-air friend is always in Friends`() = runTest {
        val ids = browse(friends = listOf(kutx, olga)).children(CarIds.FRIENDS).map { CarIds.friendIdOrNull(it.id) }
        assertEquals(listOf("kutx"), ids)
    }

    @Test
    fun `an old friend's page still opens by its id`() = runTest {
        val b = browse()
        assertEquals("Olga", b.item(CarIds.friend("olga"))?.title)
        val rows = b.children(CarIds.friend("olga"))
        assertEquals(3, rows.count { isTop(it) })
        assertNotNull(b.playRequest(CarIds.friendRecent("olga")))
    }

    @Test
    fun `top tracks name the week they cover`() = runTest {
        val rows = browse(topPeriod = "7day").children(CarIds.friend("ann")).filter { isTop(it) }
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.group == "Top tracks · This week" })
    }

    @Test
    fun `top tracks name the month when the week was empty`() = runTest {
        val rows = browse(topPeriod = "1month").children(CarIds.friend("ann")).filter { isTop(it) }
        assertTrue(rows.all { it.group == "Top tracks · This month" })
        assertEquals("Top tracks", carTopTracksTitle("overall"))
    }

    @Test
    fun `covers that land after the wait tell the car and show on the next read`() = runTest {
        val changed = mutableListOf<String>()
        val b = browse(
            cover = { t -> kotlinx.coroutines.delay(CAR_ARTIST_PHOTO_WAIT_MS + 1_000); "https://late/${t.title}" },
            scope = backgroundScope, changed = { changed += it },
        )
        val first = b.children(CarIds.friend("ann")).filter { isTop(it) }
        assertTrue(first.all { it.artworkUrl == null })
        assertTrue(changed.isEmpty())
        kotlinx.coroutines.delay(2_000)
        assertEquals(listOf(CarIds.friend("ann")), changed)
        val next = b.children(CarIds.friend("ann")).filter { isTop(it) }
        assertEquals(listOf("https://late/T1", "https://late/T2", "https://late/T3"), next.map { it.artworkUrl })
        kotlinx.coroutines.delay(CAR_TRACK_COVER_LATE_MS)
        assertEquals(1, changed.size)
    }

    @Test
    fun `a late cover lookup is not asked twice while it runs`() = runTest {
        var asked = 0
        val b = browse(cover = { asked++; kotlinx.coroutines.delay(CAR_ARTIST_PHOTO_WAIT_MS * 3); "u" }, scope = backgroundScope)
        b.children(CarIds.friend("ann"))
        b.children(CarIds.friend("ann"))
        assertEquals(3, asked)
    }

    @Test
    fun `a cover lookup that timed out is not kept and is asked again next time`() = runTest {
        var asked = 0
        val changed = mutableListOf<String>()
        val b = browse(
            cover = { asked++; kotlinx.coroutines.delay(CAR_TRACK_COVER_LATE_MS + 1_000); "u" },
            scope = backgroundScope, changed = { changed += it },
        )
        b.children(CarIds.friend("ann"))
        kotlinx.coroutines.delay(CAR_TRACK_COVER_LATE_MS * 2)
        assertEquals(3, asked)
        assertTrue(changed.isEmpty())
        b.children(CarIds.friend("ann"))
        assertEquals(6, asked)
    }

    @Test
    fun `a friend on air leads with Listen Along`() = runTest {
        val rows = browse().children(CarIds.friend("kutx"))
        assertEquals(CarIds.listenAlong("kutx"), rows[0].id)
        assertEquals("Listen Along", rows[0].title)
        assertEquals(CarIds.friendRecent("kutx"), rows[1].id)
        assertEquals("Play recent listens", rows[1].title)
        assertTrue(rows[0].isPlayable && rows[1].isPlayable)
        val top = rows.drop(2)
        assertEquals(listOf("T1", "T2", "T3"), top.map { it.title })
        assertTrue(top.all { isTop(it) && it.isPlayable })
    }

    @Test
    fun `a friend off air has no Listen Along row`() = runTest {
        val rows = browse().children(CarIds.friend("ann"))
        assertTrue(rows.none { CarIds.listenAlongFriendIdOrNull(it.id) != null })
        assertEquals(CarIds.friendRecent("ann"), rows[0].id)
    }

    @Test
    fun `a top track tap plays their top tracks from it`() = runTest {
        val b = browse()
        val id = b.children(CarIds.friend("ann")).first { it.title == "T2" }.id
        val req = assertNotNull(b.playRequest(id))
        assertEquals(listOf("T1", "T2", "T3"), req.tracks.map { it.title })
        assertEquals(1, req.startIndex)
        assertEquals("friend", req.context?.type)
        assertEquals("Ann", req.context?.name)
        assertEquals("ann", CarIds.parseFriendTrack(id)?.first)
    }

    @Test
    fun `Play recent listens plays the recent tracks from the first`() = runTest {
        val req = assertNotNull(browse().playRequest(CarIds.friendRecent("ann")))
        assertEquals(listOf("R1", "R2"), req.tracks.map { it.title })
        assertEquals(0, req.startIndex)
        assertEquals("Ann", req.context?.name)
    }

    @Test
    fun `a failing or slow friend source still gives Listen Along`() = runTest {
        val b = browse(recent = { error("down") }, top = { kotlinx.coroutines.delay(CAR_FRIEND_TRACKS_WAIT_MS * 2); listOf(song("T")) })
        val rows = b.children(CarIds.friend("kutx"))
        assertEquals(listOf(CarIds.listenAlong("kutx")), rows.map { it.id })
        assertNull(b.playRequest(CarIds.friendRecent("kutx")))
        assertNull(browse(recent = { emptyList() }).playRequest(CarIds.friendRecent("kutx")))
    }

    @Test
    fun `friend ids are browse tree ids and the friend item resolves`() = runTest {
        val b = browse()
        assertTrue(b.isBrowseTreeId(CarIds.friend("ann")))
        assertTrue(b.isBrowseTreeId(CarIds.friendRecent("ann")))
        assertEquals("Ann", b.item(CarIds.friend("ann"))?.title)
        val t = CarIds.friendTrack("a:b", "x|y")
        assertEquals("a:b" to "x|y", CarIds.parseFriendTrack(t))
    }

    @Test
    fun `every row but a Play or Shuffle row shows its own picture`() {
        for (kind in CarItemKind.entries) {
            assertEquals(kind != CarItemKind.ACTION, carRowShowsOwnArtwork(kind), kind.name)
        }
        assertTrue(carRowShowsOwnArtwork(CarItemKind.RECOMMENDATION))
        assertTrue(carRowShowsOwnArtwork(CarItemKind.FOLDER))
    }

    @Test
    fun `a song listened to twice is two recent tracks with their own ids`() {
        val listens = listOf(
            com.parachord.shared.model.RecentTrack(title = "Creep", artist = "Radiohead", timestamp = 2),
            com.parachord.shared.model.RecentTrack(title = "Creep", artist = "Radiohead", timestamp = 1),
        )
        val ids = listens.mapIndexed { i, t -> t.toTrack(i).id }
        assertEquals(2, ids.toSet().size)
    }
}
