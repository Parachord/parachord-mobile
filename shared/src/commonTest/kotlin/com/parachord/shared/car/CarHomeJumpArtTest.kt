package com.parachord.shared.car

import com.parachord.shared.home.HistoryMix
import com.parachord.shared.home.HomeFeed
import com.parachord.shared.home.HomeQueues
import com.parachord.shared.home.JumpTile
import com.parachord.shared.home.JumpTileArt
import com.parachord.shared.home.JumpTileArtLookup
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
import kotlin.test.assertNull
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
    fun `CarBrowse item handles unknown keys — unsaved playlists — albums — mixes — and skips lookup`() = runTest {
        val albumEntry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now - 1_000L,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        val weeklyEntry = RecentContext(
            key = "playlist-lb:wj-1",
            context = PlaybackContext(WEEKLY_JAM_CONTEXT, "Weekly Jams", "wj-1"),
            lastPlayedAt = now - 2_000L,
            total = 20,
            played = listOf("a|b"),
            resumeKey = "c|d",
        )
        val mix = HistoryMix(
            id = "m1", name = "m1", title = "Daily Mix", url = "https://example.com/m1",
            resolverId = "listenbrainz", resolverName = "ListenBrainz",
        )
        val mixEntry = RecentContext(
            key = "mix:m1",
            context = PlaybackContext("mix", "Daily Mix", "m1"),
            lastPlayedAt = now - 3_000L,
            total = 10,
            played = listOf("x|y"),
            resumeKey = "z|w",
        )
        var albumCalls = 0
        var unsavedCalls = 0
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState(flat = listOf(mix)) },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(albumEntry, weeklyEntry, mixEntry) },
            lookupAlbumArt = { _, _ -> albumCalls++; "https://art/unused.jpg" },
            unsavedPlaylistArt = { unsavedCalls++; JumpTileArt(imageUrl = "https://art/unused-pl.jpg") },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val openBrowse = CarBrowse(
            TestLibrarySource(),
            home = home,
            nowMs = { now },
            homeTileTap = { CarHomeTileTap.OPEN },
        )

        assertNull(openBrowse.item(CarIds.jump("does-not-exist")))

        val tiles = home.rows().jump
        val albumId = CarIds.jump(jumpTileKey(tiles.single { it is JumpTile.Album }))
        val albumItem = openBrowse.item(albumId)
        assertNotNull(albumItem)
        assertEquals(CarItemKind.RECOMMENDATION, albumItem.kind)
        assertTrue(albumItem.isBrowsable && !albumItem.isPlayable)

        val unsavedId = CarIds.jump(jumpTileKey(tiles.single { it is JumpTile.UnsavedPlaylist }))
        val unsavedItem = openBrowse.item(unsavedId)
        assertNotNull(unsavedItem)
        assertEquals(CarItemKind.PLAYLIST, unsavedItem.kind)
        assertTrue(unsavedItem.isPlayable && !unsavedItem.isBrowsable)

        val mixId = CarIds.jump(jumpTileKey(tiles.single { it is JumpTile.Mix }))
        val mixItem = openBrowse.item(mixId)
        assertNotNull(mixItem)
        assertTrue(mixItem.isPlayable && !mixItem.isBrowsable)

        // item() is a pure getter and must not kick off async art lookups.
        runCurrent()
        assertEquals(0, albumCalls)
        assertEquals(0, unsavedCalls)
    }

    @Test
    fun `shared JumpTileArtLookup deduplicates lookups across phone and car Home`() = runTest {
        val albumEntry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now - 1_000L,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        var calls = 0
        val sharedLookup = JumpTileArtLookup(
            scope = backgroundScope,
            unsavedArt = { JumpTileArt() },
            lookup = { _, _ -> calls++; "https://art/shared.jpg" },
        )
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(albumEntry) },
            tileArtLookup = sharedLookup,
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(), home = home, nowMs = { now })

        // Simulate phone Home discovering the tile first.
        val tile = home.rows().jump.single { it is JumpTile.Album }
        sharedLookup.shown(tile, JumpTileArt())
        runCurrent()
        assertEquals(1, calls)

        // Car Home gets the art immediately and makes no second lookup.
        val carTile = browse.children(CarIds.HOME).single { it.title == "Cardinal" }
        assertEquals("https://art/shared.jpg", carTile.artworkUrl)
        runCurrent()
        assertEquals(1, calls)
    }

    @Test
    fun `tileArtUpdates emits even if art landed before subscribing`() = runTest {
        val albumEntry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now - 1_000L,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            recentContexts = { listOf(albumEntry) },
            lookupAlbumArt = { _, _ -> "https://art/fast.jpg" },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(), home = home, nowMs = { now })

        // Browse and let lookup complete BEFORE subscribing to tileArtUpdates.
        browse.children(CarIds.HOME)
        runCurrent()

        var signals = 0
        val job = backgroundScope.launch { home.tileArtUpdates.collect { signals++ } }
        runCurrent()
        assertEquals(1, signals)
        job.cancel()
    }

    @Test
    fun `carHomeRefreshSignals notices real tileArtUpdates — recentContexts — and playlists`() = runTest {
        val mixes = MutableStateFlow(HistoryMixesState())
        val fresh = MutableStateFlow(HomeFeed<FreshDrop>())
        val critical = MutableStateFlow(HomeFeed<CriticsPickAlbum>())
        val friends = MutableStateFlow<List<Friend>>(emptyList())
        val recentContexts = MutableStateFlow<List<RecentContext>>(emptyList())
        val playlists = MutableStateFlow<List<Playlist>>(emptyList())

        val entry = RecentContext(
            key = "album:pinegrove|cardinal",
            context = PlaybackContext(ALBUM_CONTEXT, "Cardinal", "Pinegrove"),
            lastPlayedAt = now,
            total = 8,
            played = listOf("pinegrove|old friends"),
            resumeKey = "pinegrove|aphasia",
        )
        val home = RepositoryCarHome(
            playlists = { playlists.value },
            collectionTracks = { emptyList() },
            mixesSnapshot = { mixes.value },
            loadMixes = {},
            playing = { null },
            recentContexts = { recentContexts.value },
            lookupAlbumArt = { _, _ -> "https://art/cardinal.jpg" },
            queues = emptyQueues(),
            scope = backgroundScope,
            nowMs = { now },
        )
        val browse = CarBrowse(TestLibrarySource(), home = home, nowMs = { now })

        var signals = 0
        val job = backgroundScope.launch {
            carHomeRefreshSignals(
                mixes = mixes,
                freshDrops = fresh,
                criticalDarlings = critical,
                friends = friends,
                tileArtUpdates = browse.homeTileArtUpdates,
                recentContexts = recentContexts,
                playlists = playlists,
                debounceMs = 0L,
            ).collect {
                signals++
            }
        }
        runCurrent()
        assertEquals(0, signals)

        recentContexts.value = listOf(entry)
        runCurrent()
        assertEquals(1, signals)

        // Browsing triggers the real RepositoryCarHome.tileArtUpdates signal.
        browse.children(CarIds.HOME)
        runCurrent()
        assertEquals(2, signals)

        val playlist = Playlist(id = "p1", name = "Mix", ownerName = "Alice", tracksChangedAt = 1L, artworkUrl = null, updatedAt = 10L)
        playlists.value = listOf(playlist)
        runCurrent()
        assertEquals(3, signals)

        // Untracked updatedAt change alone must not trigger a refresh.
        playlists.value = listOf(playlist.copy(updatedAt = 20L))
        runCurrent()
        assertEquals(3, signals)

        // Owner change triggers a refresh (shown in subtitle when tracksChangedAt is null).
        playlists.value = listOf(playlist.copy(ownerName = "Bob"))
        runCurrent()
        assertEquals(4, signals)

        // Artwork change triggers a refresh.
        playlists.value = listOf(playlist.copy(ownerName = "Bob", artworkUrl = "file:/data/playlist_mosaics/p1.jpg?v=1"))
        runCurrent()
        assertEquals(5, signals)

        assertFalse(carHomeParents.isEmpty())
        job.cancel()
    }
}
