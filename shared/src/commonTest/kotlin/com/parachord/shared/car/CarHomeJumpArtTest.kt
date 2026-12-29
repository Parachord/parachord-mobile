package com.parachord.shared.car

import com.parachord.shared.home.HomeFeed
import com.parachord.shared.home.HomeQueues
import com.parachord.shared.home.JumpTile
import com.parachord.shared.home.JumpTileArt
import com.parachord.shared.home.RecentContext
import com.parachord.shared.home.WEEKLY_JAM_CONTEXT
import com.parachord.shared.home.jumpTileKey
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.model.Friend
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueues
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.repository.CriticsPickAlbum
import com.parachord.shared.repository.FreshDrop
import com.parachord.shared.repository.HistoryMixesState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CarHomeJumpArtTest {

    private val now = 1_700_000_000_000L

    private class TestLibrarySource(
        private val playlists: List<Playlist> = emptyList(),
        private val collection: List<Track> = emptyList(),
    ) : CarLibrarySource {
        override suspend fun playlists() = playlists
        override suspend fun playlist(id: String) = playlists.firstOrNull { it.id == id }
        override suspend fun playlistTracks(playlistId: String): List<PlaylistTrack> = emptyList()
        override suspend fun collectionTracks() = collection
        override suspend fun songs() = collection
        override suspend fun collectionRadioTracks() = collection
        override fun toTrack(row: PlaylistTrack) = Track(
            id = "${row.playlistId}:${row.position}",
            title = row.trackTitle,
            artist = row.trackArtist,
            album = row.trackAlbum,
            addedAt = row.addedAt,
        )
    }

    private fun emptyQueues() = HomeQueues(
        lovedTracks = { emptyList() },
        playlistTracks = { emptyList() },
        mixTracks = { emptyList() },
        catalogQueues = CatalogQueues(MetadataService(emptyList(), { emptySet() })),
        collectionRadio = { null },
    )

    @Test
    fun `album tile without cover looks up art and updates the car Home row`() = runTest {
        val albumEntry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now - 1_000L,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        var albumCalls = 0
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(albumEntry) },
            lookupAlbumArt = { album, artist ->
                albumCalls++
                assertEquals("Cardinal", album)
                assertEquals("Pinegrove", artist)
                "https://art/cardinal-lookup.jpg"
            },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(), home = home, nowMs = { now })

        var artSignals = 0
        val job = backgroundScope.launch { home.tileArtUpdates.collect { artSignals++ } }
        runCurrent()
        assertEquals(0, artSignals)

        val first = browse.children(CarIds.HOME).single { it.title == "Cardinal" }
        assertEquals(null, first.artworkUrl)
        assertEquals(CarItemKind.RECOMMENDATION, first.kind)

        runCurrent()
        assertEquals(1, albumCalls)
        assertEquals(1, artSignals)

        val second = browse.children(CarIds.HOME).single { it.title == "Cardinal" }
        assertEquals("https://art/cardinal-lookup.jpg", second.artworkUrl)

        // Cached for the session — re-browsing does not look it up again.
        runCurrent()
        assertEquals(1, albumCalls)
        job.cancel()
    }

    @Test
    fun `unsaved playlist tile looks up art — uses playlist kind and emits refresh`() = runTest {
        val weeklyEntry = RecentContext(
            key = "playlist-lb:wj-1",
            context = PlaybackContext(WEEKLY_JAM_CONTEXT, "Weekly Jams", "wj-1"),
            lastPlayedAt = now - 1_000L,
            total = 20,
            played = listOf("a|b"),
            resumeKey = "c|d",
        )
        var unsavedCalls = 0
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(weeklyEntry) },
            unsavedPlaylistArt = { ctx ->
                unsavedCalls++
                assertEquals("wj-1", ctx.id)
                JumpTileArt(mosaic = listOf("https://art/1.jpg", "https://art/2.jpg"))
            },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(), home = home, nowMs = { now })

        var artSignals = 0
        val job = backgroundScope.launch { home.tileArtUpdates.collect { artSignals++ } }
        runCurrent()

        val first = browse.children(CarIds.HOME).single { it.title == "Weekly Jams" }
        assertEquals(null, first.artworkUrl)
        assertEquals(CarItemKind.PLAYLIST, first.kind)
        assertEquals(CarArt.PLAYLIST, carPlaceholderArt(first))

        runCurrent()
        assertEquals(1, unsavedCalls)
        assertEquals(1, artSignals)

        val second = browse.children(CarIds.HOME).single { it.title == "Weekly Jams" }
        assertEquals("https://art/1.jpg", second.artworkUrl)
        assertEquals(CarItemKind.PLAYLIST, second.kind)
        job.cancel()
    }

    @Test
    fun `album tile covered by Recent Loves skips lookup`() = runTest {
        val love = Track(
            id = "t1", title = "Old Friends", artist = "Pinegrove",
            album = "Cardinal", addedAt = now, inCollection = true,
            artworkUrl = "https://art/cardinal-loved.jpg",
        )
        var albumCalls = 0
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { listOf(love) },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            lookupAlbumArt = { _, _ -> albumCalls++; "https://art/unused.jpg" },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(collection = listOf(love)), home = home, nowMs = { now })

        val tile = browse.children(CarIds.HOME).single { it.title == "Cardinal" }
        assertEquals("https://art/cardinal-loved.jpg", tile.artworkUrl)
        runCurrent()
        assertEquals(0, albumCalls)
    }

    @Test
    fun `saved playlist Jump back in tile uses playlist kind and CarBrowse item resolves jump ids`() = runTest {
        val playlist = Playlist(id = "p1", name = "Road Trip", tracksChangedAt = 5, artworkUrl = null)
        val entry = RecentContext(
            key = "playlist:p1",
            context = PlaybackContext("playlist", "Road Trip", "p1"),
            lastPlayedAt = now - 1_000L,
            total = 5,
            played = listOf("a|b"),
            resumeKey = "c|d",
        )
        val home = RepositoryCarHome(
            playlists = { listOf(playlist) },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(entry) },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val jumpId = CarIds.jump(jumpTileKey(JumpTile.Playlist(playlist, "Playlist")))
        val playBrowse = CarBrowse(TestLibrarySource(playlists = listOf(playlist)), home = home, nowMs = { now })
        val playItem = playBrowse.item(jumpId)
        assertNotNull(playItem)
        assertEquals(CarItemKind.PLAYLIST, playItem.kind)
        assertEquals(CarArt.PLAYLIST, carPlaceholderArt(playItem))
        assertTrue(playItem.isPlayable && !playItem.isBrowsable)

        val openBrowse = CarBrowse(
            TestLibrarySource(playlists = listOf(playlist)),
            home = home,
            nowMs = { now },
            homeTileTap = { CarHomeTileTap.OPEN },
        )
        val openItem = openBrowse.item(jumpId)
        assertNotNull(openItem)
        assertTrue(openItem.isBrowsable && !openItem.isPlayable)
    }

    @Test
    fun `carHomeRefreshSignals notices tileArtUpdates — recentContexts — and playlists`() = runTest {
        val mixes = MutableStateFlow(HistoryMixesState())
        val fresh = MutableStateFlow(HomeFeed<FreshDrop>())
        val critical = MutableStateFlow(HomeFeed<CriticsPickAlbum>())
        val friends = MutableStateFlow<List<Friend>>(emptyList())
        val tileArtUpdates = MutableStateFlow(0)
        val recentContexts = MutableStateFlow<List<RecentContext>>(emptyList())
        val playlists = MutableStateFlow<List<Playlist>>(emptyList())

        var signals = 0
        val job = backgroundScope.launch {
            carHomeRefreshSignals(
                mixes = mixes,
                freshDrops = fresh,
                criticalDarlings = critical,
                friends = friends,
                tileArtUpdates = kotlinx.coroutines.flow.flow {
                    var first = true
                    tileArtUpdates.collect {
                        if (first) first = false else emit(Unit)
                    }
                },
                recentContexts = recentContexts,
                playlists = playlists,
                debounceMs = 0L,
            ).collect {
                signals++
            }
        }
        runCurrent()
        assertEquals(0, signals)

        tileArtUpdates.value = 1
        runCurrent()
        assertEquals(1, signals)

        val entry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        recentContexts.value = listOf(entry)
        runCurrent()
        assertEquals(2, signals)

        val playlist = Playlist(id = "p1", name = "Mix", tracksChangedAt = 1L, artworkUrl = null)
        playlists.value = listOf(playlist)
        runCurrent()
        assertEquals(3, signals)

        playlists.value = listOf(playlist.copy(artworkUrl = "file:/data/playlist_mosaics/p1.jpg?v=1"))
        runCurrent()
        assertEquals(4, signals)

        assertFalse(carHomeParents.isEmpty())
        job.cancel()
    }
}
