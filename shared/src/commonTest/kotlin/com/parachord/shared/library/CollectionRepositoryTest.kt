package com.parachord.shared.library

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import com.parachord.shared.store.KvStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** How long a 100,000-track rebuild may take on this platform's test bench. */
internal expect val REBUILD_BUDGET_MS: Long

class CollectionRepositoryTest {

    private val tracks = MutableStateFlow<List<Track>>(emptyList())
    private val albums = MutableStateFlow<List<Album>>(emptyList())
    private val artists = MutableStateFlow<List<Artist>>(emptyList())
    private val feeds = MutableStateFlow<List<LibraryFeed>>(emptyList())
    private val kv = KvStore(MapSettings())
    private val deleted = mutableListOf<Album>()

    private fun TestScope.repo() = CollectionRepository(
        tracks = tracks,
        albums = albums,
        artists = artists,
        kv = kv,
        deleteSavedAlbum = { deleted += it },
        libraryFeeds = feeds,
        scope = backgroundScope,
        dispatcher = StandardTestDispatcher(testScheduler),
    )

    // The rebuild runs in backgroundScope, which advanceUntilIdle doesn't wait
    // for; move the clock past the debounce instead.
    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
    }

    private fun file(id: String, title: String, artist: String, album: String?, inCollection: Boolean = false, track: Int? = null) =
        Track(
            id = "local-$id", title = title, artist = artist, album = album,
            resolver = "localfiles", sourceUrl = "content://media/$id",
            inCollection = inCollection, trackNumber = track,
        )

    private fun saved(id: String, title: String, artist: String, album: String?) =
        Track(id = "spotify-$id", title = title, artist = artist, album = album, resolver = "spotify", spotifyId = id)

    private fun server(n: Int, title: String, artist: String, album: String?, track: Int? = null) =
        Track(
            id = "library:subsonic:$n", title = title, artist = artist, album = album,
            resolver = "subsonic", inCollection = false, fileAlbumArtist = artist,
            trackNumber = track, discNumber = 1,
        )

    private fun savedAlbum(title: String, artist: String) =
        Album(id = CollectionLibrary.collectionAlbumId(title, artist), title = title, artist = artist)

    @Test
    fun `the merged lists come from the stored rows`() = runTest {
        tracks.value = listOf(
            saved("a", "Roads", "Portishead", "Dummy"),
            file("1", "Roads", "Portishead", "Dummy", track = 2),
            file("2", "Mysterons", "Portishead", "Dummy", track = 1),
        )
        albums.value = listOf(savedAlbum("Dummy", "Portishead"))
        artists.value = emptyList()
        val repo = repo()
        settle()

        // One row per song: the saved Roads with the file folded in, plus Mysterons.
        assertEquals(setOf("spotify-a", "local-2"), repo.songs.value.map { it.id }.toSet())
        // The saved album and the local album are one card.
        assertEquals(1, repo.albums.value.size)
        val card = repo.albums.value.single()
        assertTrue(card.isSaved)
        assertEquals(listOf("Mysterons", "Roads"), card.tracks!!.map { it.title })
        // Portishead is known only from files, so listed unfollowed.
        assertEquals(listOf("Portishead"), repo.artists.value.map { it.artist.name })
        assertTrue(repo.artists.value.single().isLocal)
    }

    @Test
    fun `a hearted file is one row — not two`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy", inCollection = true))
        val repo = repo()
        settle()
        assertEquals(listOf("local-1"), repo.songs.value.map { it.id })
    }

    @Test
    fun `scanner album rows are never saved albums`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        albums.value = listOf(Album(id = "local-album-7", title = "Dummy", artist = "Portishead"))
        val repo = repo()
        settle()
        val card = repo.albums.value.single()
        assertTrue(card.isLocal)
        assertFalse(card.isSaved)
    }

    @Test
    fun `the lists follow a change`() = runTest {
        val repo = repo()
        settle()
        assertTrue(repo.songs.value.isEmpty())
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        settle()
        assertEquals(listOf("local-1"), repo.songs.value.map { it.id })
    }

    @Test
    fun `removing a saved album that has files deletes every saved copy and hides the files`() = runTest {
        tracks.value = listOf(file("1", "Anything", "Phoebe Bridgers", "Anything"))
        albums.value = listOf(savedAlbum("Anything", "Phoebe Bridgers"), savedAlbum("Anything - EP", "Phoebe Bridgers"))
        val repo = repo()
        settle()
        val card = repo.albums.value.single()
        assertEquals(2, card.savedIds.size)

        repo.removeAlbum(card)
        settle()

        assertEquals(setOf("Anything", "Anything - EP"), deleted.map { it.title }.toSet())
        assertEquals(setOf("phoebebridgers:anything"), HiddenLocalAlbums.read(kv))
        // Once the saved copies are gone, the local album stays hidden.
        albums.value = emptyList()
        settle()
        assertTrue(repo.albums.value.isEmpty())
    }

    @Test
    fun `removing a local-only album only hides it`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        settle()
        repo.removeAlbum(repo.albums.value.single())
        settle()
        assertTrue(deleted.isEmpty())
        assertEquals(setOf("portishead:dummy"), HiddenLocalAlbums.read(kv))
        assertTrue(repo.albums.value.isEmpty())
        // The files still list on Songs.
        assertEquals(listOf("local-1"), repo.songs.value.map { it.id })
    }

    @Test
    fun `unhiding brings a local album back`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        repo.hideLocalAlbum("portishead:dummy")
        settle()
        assertTrue(repo.albums.value.isEmpty())
        repo.unhideLocalAlbum("portishead:dummy")
        settle()
        assertEquals(1, repo.albums.value.size)
    }

    @Test
    fun `localAlbumFor finds the files' album by its identity`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        settle()
        assertNotNull(repo.localAlbumFor("Dummy - EP", "portishead"))
        assertNull(repo.localAlbumFor("Third", "Portishead"))
    }

    @Test
    fun `the album page's files are the merged songs`() = runTest {
        tracks.value = listOf(
            file("1", "Roads", "Portishead", "Dummy", track = 2),
            file("2", "Mysterons", "Portishead", "Dummy", track = 1),
            saved("s1", "Roads", "Portishead", "Dummy"),
        )
        val repo = repo()
        settle()
        val page = assertNotNull(repo.albumPageFiles("Dummy", "Portishead"))
        assertEquals(listOf("Mysterons", "Roads"), localAlbumDetail(page).tracks.map { it.title })
        assertNull(repo.albumPageFiles("Third", "Portishead"))
    }

    @Test
    fun `the artist page's local albums leave Various Artists and saved-only albums out`() = runTest {
        tracks.value = listOf(
            file("1", "Roads", "Portishead", "Dummy"),
            file("2", "Track", "Various Artists", "Mix"),
        )
        albums.value = listOf(savedAlbum("Third", "Portishead"))
        val repo = repo()
        settle()
        assertEquals(listOf("Dummy"), repo.artistPageAlbums("portishead").map { it.album.title })
        assertTrue(repo.artistPageAlbums("Various Artists").isEmpty())
    }

    @Test
    fun `removing an album from its page removes every saved copy and hides its files`() = runTest {
        tracks.value = listOf(file("1", "Anything", "Phoebe Bridgers", "Anything"))
        albums.value = listOf(savedAlbum("Anything", "Phoebe Bridgers"), savedAlbum("Anything - EP", "Phoebe Bridgers"))
        val repo = repo()
        settle()
        repo.removeAlbumNamed("Anything - EP", "Phoebe Bridgers")
        settle()
        assertEquals(setOf("Anything", "Anything - EP"), deleted.map { it.title }.toSet())
        assertEquals(setOf("phoebebridgers:anything"), HiddenLocalAlbums.read(kv))
    }

    @Test
    fun `removing a saved-only album from its page hides nothing`() = runTest {
        albums.value = listOf(savedAlbum("Third", "Portishead"))
        val repo = repo()
        settle()
        repo.removeAlbumNamed("Third", "Portishead")
        assertEquals(listOf("Third"), deleted.map { it.title })
        assertTrue(HiddenLocalAlbums.read(kv).isEmpty())
    }

    @Test
    fun `an album saved moments ago is removed from its page before the next rebuild`() = runTest {
        tracks.value = listOf(file("1", "Anything", "Phoebe Bridgers", "Anything"))
        val repo = repo()
        settle()
        // Saved just now: the last rebuild hasn't seen it.
        albums.value = listOf(savedAlbum("Anything - EP", "Phoebe Bridgers"))
        repo.removeAlbumNamed("Anything", "Phoebe Bridgers")
        assertEquals(listOf("Anything - EP"), deleted.map { it.title })
        assertEquals(setOf("phoebebridgers:anything"), HiddenLocalAlbums.read(kv))
    }

    @Test
    fun `an album is removed from its page while every rebuild fails`() = runTest {
        tracks.value = listOf(file("1", "Anything", "Phoebe Bridgers", "Anything"))
        albums.value = listOf(savedAlbum("Anything", "Phoebe Bridgers"))
        val repo = repo()
        repo.rebuild = { _, _, _, _, _ -> throw IllegalStateException("bad row") }
        repo.removeAlbumNamed("Anything", "Phoebe Bridgers")
        assertEquals(listOf("Anything"), deleted.map { it.title })
        assertEquals(setOf("phoebebridgers:anything"), HiddenLocalAlbums.read(kv))
    }

    @Test
    fun `a search hit for a local-only album plays the card's files`() = runTest {
        tracks.value = listOf(
            file("1", "Roads", "Portishead", "Dummy", track = 2),
            file("2", "Mysterons", "Portishead", "Dummy", track = 1),
        )
        val repo = repo()
        settle()
        val hit = repo.albums.value.single().album
        val played = repo.albumTracks(hit) { emptyList() }
        assertEquals(setOf("local-1", "local-2"), played.map { it.id }.toSet())
    }

    @Test
    fun `a saved album with no files plays its stored tracks`() = runTest {
        albums.value = listOf(savedAlbum("Third", "Portishead"))
        val repo = repo()
        settle()
        val stored = listOf(saved("x", "Silence", "Portishead", "Third"))
        val asked = mutableListOf<String>()
        assertEquals(stored, repo.albumTracks(repo.albums.value.single().album) { asked += it; stored })
        assertEquals(listOf(CollectionLibrary.collectionAlbumId("Third", "Portishead")), asked)
    }

    @Test
    fun `a rebuild that throws keeps the collector going`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        var calls = 0
        repo.rebuild = { t, al, ar, h, f ->
            calls++
            if (calls == 1) throw IllegalStateException("bad row")
            CollectionRepository.build(t, al, ar, h)
        }
        settle()
        assertTrue(repo.songs.value.isEmpty())
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"), file("2", "Mysterons", "Portishead", "Dummy"))
        settle()
        assertEquals(setOf("local-1", "local-2"), repo.songs.value.map { it.id }.toSet())
    }

    @Test
    fun `a rebuild that throws leaves the last good lists`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        settle()
        repo.rebuild = { _, _, _, _, _ -> throw IllegalStateException("bad row") }
        tracks.value = emptyList()
        settle()
        assertEquals(listOf("local-1"), repo.songs.value.map { it.id })
    }

    @Test
    fun `awaitSongs waits for the first build`() = runTest {
        tracks.value = listOf(file("1", "Roads", "Portishead", "Dummy"))
        val repo = repo()
        assertEquals(listOf("local-1"), repo.awaitSongs().map { it.id })
    }

    @Test
    fun `the scanner album rows are dropped once`() = runTest {
        val ran = mutableListOf<String>()
        assertTrue(LocalAlbumRowsMigration.runOnce(kv) { ran += it })
        assertFalse(LocalAlbumRowsMigration.runOnce(kv) { ran += it })
        assertEquals(listOf("DELETE FROM albums WHERE id LIKE 'local-album-%'"), ran)
        assertTrue(kv.getBoolean("local_album_rows_dropped_713"))
    }

    @Test
    fun `a failed drop is tried again next launch`() = runTest {
        assertFalse(LocalAlbumRowsMigration.runOnce(kv) { throw IllegalStateException("locked") })
        assertFalse(kv.getBoolean("local_album_rows_dropped_713"))
    }

    @Test
    fun `a server-only song album and artist show in the Collection`() = runTest {
        feeds.value = listOf(LibraryFeed("subsonic", listOf(
            server(1, "Roads", "Portishead", "Dummy", 2),
            server(2, "Mysterons", "Portishead", "Dummy", 1),
        )))
        val repo = repo()
        settle()
        assertEquals(setOf("library:subsonic:1", "library:subsonic:2"), repo.songs.value.map { it.id }.toSet())
        val card = repo.albums.value.single()
        assertEquals("Dummy", card.album.title)
        assertFalse(card.isSaved)
        assertEquals(listOf("Mysterons", "Roads"), card.tracks!!.map { it.title })
        assertEquals(listOf("Portishead"), repo.artists.value.map { it.artist.name })
    }

    @Test
    fun `a song saved and on the phone and on the server is one row`() = runTest {
        tracks.value = listOf(
            saved("a", "Roads", "Portishead", "Dummy"),
            file("1", "Roads", "Portishead", "Dummy", track = 2),
        )
        feeds.value = listOf(LibraryFeed("subsonic", listOf(server(1, "Roads", "Portishead", "Dummy", 2))))
        val repo = repo()
        settle()
        assertEquals(listOf("spotify-a"), repo.songs.value.map { it.id })
        assertEquals(1, repo.albums.value.size)
    }

    @Test
    fun `a server-only album removed from the Collection is hidden`() = runTest {
        feeds.value = listOf(LibraryFeed("subsonic", listOf(server(1, "Roads", "Portishead", "Dummy", 2))))
        val repo = repo()
        settle()
        val card = repo.albums.value.single()
        repo.removeAlbum(card)
        settle()
        assertTrue(repo.albums.value.isEmpty())
        assertTrue(deleted.isEmpty())
        assertTrue(CollectionLibrary.albumIdentity("Portishead", "Dummy")!! in HiddenLocalAlbums.read(kv))
    }

    @Test
    fun `a library read changes nothing saved`() = runTest {
        tracks.value = listOf(saved("a", "Roads", "Portishead", "Dummy"))
        albums.value = listOf(savedAlbum("Dummy", "Portishead"))
        val repo = repo()
        settle()
        val before = repo.songs.value.map { it.id }
        val savedBefore = tracks.value to albums.value
        feeds.value = listOf(LibraryFeed("subsonic", listOf(server(1, "Other", "Someone", "Else", 1))))
        settle()
        assertEquals(setOf("spotify-a", "library:subsonic:1"), repo.songs.value.map { it.id }.toSet())
        assertTrue(before.all { it in repo.songs.value.map { s -> s.id } })
        assertTrue(deleted.isEmpty())
        assertEquals(savedBefore, tracks.value to albums.value)
        assertTrue(artists.value.isEmpty())
        // The server leaving takes its rows with it and writes nothing.
        feeds.value = emptyList()
        settle()
        assertEquals(listOf("spotify-a"), repo.songs.value.map { it.id })
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `a rebuild of 100000 tracks and a 50000-track server stays under budget`() {
        val n = 100_000
        val library = ArrayList<Track>(n)
        val savedRows = ArrayList<Track>()
        for (i in 0 until n) {
            val f = file("$i", "Song $i", "Artist ${i % 5000}", "Album ${i % 9000}", track = i % 12)
            library += f
            if (i % 5 == 0) savedRows += saved("$i", "Song $i", "Artist ${i % 5000}", "Album ${i % 9000}")
        }
        val savedAlbums = (0 until 2000).map { savedAlbum("Album $it", "Artist ${it % 5000}") }
        val savedArtists = (0 until 1000).map { Artist(id = "manual-$it", name = "Artist $it") }
        val all = savedRows + library
        // Warm up once, as a running app has.
        val serverRows = (0 until 50_000).map { server(it, "Song $it", "Artist ${it % 5000}", "Album ${(it % 9000) + 100}", it % 12) }
        val feeds = listOf(LibraryFeed("subsonic", serverRows))
        CollectionRepository.build(all, savedAlbums, savedArtists, emptySet(), feeds)
        val mark = TimeSource.Monotonic.markNow()
        val snap = CollectionRepository.build(all, savedAlbums, savedArtists, emptySet(), feeds)
        val elapsed = mark.elapsedNow()
        println("CollectionRepository rebuild of $n tracks: $elapsed")
        assertTrue(snap.songs.size >= n)
        assertTrue(elapsed.inWholeMilliseconds < REBUILD_BUDGET_MS, "rebuild took $elapsed")
    }

    @Test
    fun `search finds each song once — the saved row with the file folded in`() = runTest {
        tracks.value = listOf(
            saved("a", "Roads", "Portishead", "Dummy"),
            file("1", "Roads", "Portishead", "Dummy"),
            file("2", "Mysterons", "Portishead", "Dummy"),
        )
        val repo = repo()
        settle()
        val hits = mutableListOf<List<Track>>()
        val job = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { repo.searchSongs("roads").collect { hits += it } }
        settle()
        assertEquals(listOf("spotify-a"), hits.last().map { it.id })
        job.cancel()
    }

    @Test
    fun `search finds local albums and leaves hidden ones out`() = runTest {
        tracks.value = listOf(
            file("1", "Roads", "Portishead", "Dummy"),
            file("2", "Machine Gun", "Portishead", "Third"),
        )
        albums.value = listOf(savedAlbum("Anything", "Phoebe Bridgers"))
        val repo = repo()
        settle()
        val hits = mutableListOf<List<Album>>()
        val job = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { repo.searchAlbums("portishead").collect { hits += it } }
        settle()
        assertEquals(setOf("Dummy", "Third"), hits.last().map { it.title }.toSet())
        repo.hideLocalAlbum(CollectionLibrary.albumIdentity("Portishead", "Third")!!)
        settle()
        assertEquals(listOf("Dummy"), hits.last().map { it.title })
        job.cancel()
    }
}
