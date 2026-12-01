package com.parachord.shared.car

import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

private fun pl(id: String, name: String = id, updatedAt: Long = 0, owner: String? = null, art: String? = null) =
    Playlist(id = id, name = name, updatedAt = updatedAt, ownerName = owner, artworkUrl = art)

private fun row(pid: String, pos: Int) =
    PlaylistTrack(playlistId = pid, position = pos, trackTitle = "T$pos", trackArtist = "A$pos", trackAlbum = "Al$pos")

private fun tr(id: String) = Track(id = id, title = "Title $id", artist = "Artist $id", album = "Album $id", artworkUrl = "http://art/$id")

class CarBrowseTest {

    @Test
    fun `root lists the library folders — Playlists — Loved Songs — Collection Radio`() = runTest {
        val items = CarBrowse(FakeSource()).children(CarIds.ROOT)
        assertEquals(
            listOf("browse:songs", "browse:albums", "browse:artists", "browse:playlists", "browse:loved", "action:collection-radio"),
            items.map { it.id },
        )
        assertEquals(
            listOf("Songs", "Albums", "Artists", "Playlists", "Loved Songs", "Collection Radio"),
            items.map { it.title },
        )
        assertTrue(items.take(5).all { it.isBrowsable && !it.isPlayable })
        assertTrue(items[5].isPlayable && !items[5].isBrowsable)
        assertEquals("Shuffle all loved tracks", items[5].subtitle)
    }

    @Test
    fun `playlists are newest-updated first with owner subtitle`() = runTest {
        val src = FakeSource(playlists = listOf(
            pl("old", updatedAt = 1, art = "file:/x"),
            pl("new", updatedAt = 9, owner = "Jane", art = "http://a"),
        ))
        val items = CarBrowse(src).children(CarIds.PLAYLISTS)
        assertEquals(listOf("playlist:new", "playlist:old"), items.map { it.id })
        assertEquals("Jane", items[0].subtitle)
        assertEquals("Parachord", items[1].subtitle)
        assertEquals("file:/x", items[1].artworkUrl)
        assertTrue(items.all { it.kind == CarItemKind.PLAYLIST && it.isBrowsable && !it.isPlayable })
    }

    @Test
    fun `a playlist opens to Shuffle then its tracks`() = runTest {
        val src = FakeSource(playlists = listOf(pl("p1", "Road")), rows = mapOf("p1" to listOf(row("p1", 0), row("p1", 1))))
        val items = CarBrowse(src).children("playlist:p1")
        assertEquals(listOf("playlist-shuffle:p1", "playlist-track:0:p1", "playlist-track:1:p1"), items.map { it.id })
        assertEquals("Shuffle", items[0].title)
        assertEquals("Road", items[0].subtitle)
        assertEquals(CarItemKind.TRACK, items[1].kind)
        assertEquals("T0", items[1].title)
        assertEquals("A0", items[1].subtitle)
        assertEquals("Al0", items[1].album)
    }

    @Test
    fun `a missing playlist row labels Shuffle with the track count`() = runTest {
        val src = FakeSource(rows = mapOf("gone" to listOf(row("gone", 0), row("gone", 1))))
        assertEquals("2 tracks", CarBrowse(src).children("playlist:gone")[0].subtitle)
    }

    @Test
    fun `an empty playlist has no Shuffle row`() = runTest {
        val src = FakeSource(playlists = listOf(pl("p1")))
        assertEquals(emptyList(), CarBrowse(src).children("playlist:p1"))
    }

    @Test
    fun `a playlist's tracklist is capped at 500`() = runTest {
        val rows = FakeSource(rows = mapOf("p" to (0 until 600).map { row("p", it) }))
        assertEquals(501, CarBrowse(rows).children("playlist:p").size) // Shuffle + 500
    }

    @Test
    fun `more than 500 playlists are all listed`() = runTest {
        val src = FakeSource(playlists = (0 until 600).map { pl("p$it", updatedAt = it.toLong()) })
        assertEquals(600, CarBrowse(src).children(CarIds.PLAYLISTS).size)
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
    fun `songs lists the library's songs and each plays the list from its index`() = runTest {
        val src = FakeSource(library = listOf(tr("a"), tr("b"), tr("c")))
        val b = CarBrowse(src)
        val items = b.children(CarIds.SONGS)
        assertEquals(listOf("song:a", "song:b", "song:c"), items.map { it.id })
        assertTrue(items.all { it.isPlayable && !it.isBrowsable && it.kind == CarItemKind.TRACK })
        val req = b.playRequest("song:b")!!
        assertEquals(listOf("a", "b", "c"), req.tracks.map { it.id })
        assertEquals(1, req.startIndex)
        assertNull(req.shuffle)
    }

    @Test
    fun `songs is capped at 500`() = runTest {
        val src = FakeSource(library = (0 until 700).map { tr("$it") })
        assertEquals(500, CarBrowse(src).children(CarIds.SONGS).size)
    }

    @Test
    fun `albums group the library's songs — one card per album — ordered by title`() = runTest {
        val src = FakeSource(
            library = listOf(
                Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy", artworkUrl = "http://art/dummy"),
                Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy"),
                Track(id = "3", title = "Glory Box", artist = "Portishead", album = "Dummy"),
                Track(id = "4", title = "Teardrop", artist = "Massive Attack", album = "Mezzanine"),
            ),
        )
        val b = CarBrowse(src)
        val items = b.children(CarIds.ALBUMS)
        assertEquals(listOf("Dummy", "Mezzanine"), items.map { it.title })
        assertEquals(listOf("Portishead", "Massive Attack"), items.map { it.subtitle })
        assertEquals("http://art/dummy", items[0].artworkUrl)
        assertTrue(items.all { it.isBrowsable && !it.isPlayable })
        // Opening the album: Shuffle + its three songs.
        val children = b.children(items[0].id)
        assertEquals(4, children.size)
        assertEquals("Shuffle", children[0].title)
        assertEquals("3 tracks", children[0].subtitle)
        assertTrue(children.drop(1).all { it.kind == CarItemKind.TRACK })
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
        // …and its songs still list under Songs.
        assertEquals(3, CarBrowse(src).children(CarIds.SONGS).size)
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
    fun `the folders and library items answer as items — and unknown keys do not`() = runTest {
        val src = FakeSource(
            library = listOf(Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy")),
        )
        val b = CarBrowse(src)
        assertEquals("Songs", b.item(CarIds.SONGS)!!.title)
        assertEquals("Albums", b.item(CarIds.ALBUMS)!!.title)
        assertEquals("Artists", b.item(CarIds.ARTISTS)!!.title)
        assertEquals("Dummy", b.item(b.children(CarIds.ALBUMS).single().id)!!.title)
        assertEquals("Portishead", b.item(b.children(CarIds.ARTISTS).single().id)!!.title)
        assertEquals("Roads", b.item("song:1")!!.title)
        assertNull(b.item("song:nope"))
        assertNull(b.item(CarIds.album("nobody:nothing")))
        assertNull(b.item(CarIds.artist("nobody")))
    }

    @Test
    fun `only the long folders are paged`() {
        assertTrue(CarIds.isPaged(CarIds.SONGS))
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
        val rows = b.children(album.id).drop(1) // past Shuffle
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
        val rows = b.children(artist.id).drop(1)
        // Album order, not the merge order.
        assertEquals(listOf("Mysterons", "Roads"), rows.map { it.title })
        val req = b.playRequest(rows[1].id)!!
        assertEquals(listOf("2", "1"), req.tracks.map { it.id })
        assertEquals(1, req.startIndex)
    }

    @Test
    fun `album and artist row ids round-trip — and only for their own folder`() {
        assertEquals("a:b" to 3, CarIds.parseAlbumTrack(CarIds.albumTrack("a:b", 3)))
        assertEquals("a:b" to 3, CarIds.parseArtistTrack(CarIds.artistTrack("a:b", 3)))
        assertNull(CarIds.parseAlbumTrack(CarIds.artistTrack("a", 1)))
        assertNull(CarIds.parseArtistTrack(CarIds.album("a:b")))
        assertNull(CarIds.parseAlbumTrack("album-track:x:a"))
        assertNull(CarIds.parseAlbumTrack("album-track:1:"))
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
        assertEquals(CarItemKind.FOLDER, b.children(CarIds.ROOT).first { it.id == CarIds.SONGS }.kind)
        assertEquals(CarItemKind.FOLDER, b.children(CarIds.ROOT).first { it.id == CarIds.ALBUMS }.kind)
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
        assertEquals(0, req.startIndex)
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
        assertEquals("Shuffle all loved tracks", b.item(CarIds.COLLECTION_RADIO)!!.subtitle)
        val p = b.item("playlist:p1")!!
        assertEquals("Road", p.title)
        assertEquals("Jane", p.subtitle)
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
        assertTrue(b.isBrowseTreeId("song:x"))
        assertTrue(b.isBrowseTreeId("album:x:y"))
        assertTrue(b.isBrowseTreeId("album-shuffle:x:y"))
        assertTrue(b.isBrowseTreeId("artist:x"))
        assertTrue(b.isBrowseTreeId("artist-shuffle:x"))
        assertTrue(b.isBrowseTreeId("playlist:x"))
        assertTrue(b.isBrowseTreeId("playlist-shuffle:x"))
        assertTrue(b.isBrowseTreeId("playlist-track:1:x"))
        assertTrue(b.isBrowseTreeId("loved-track:x"))
        assertFalse(b.isBrowseTreeId("search-track:1"))
        assertFalse(b.isBrowseTreeId("something"))
        assertFalse(b.isBrowseTreeId("playlist-track:x:y"))
    }
}
