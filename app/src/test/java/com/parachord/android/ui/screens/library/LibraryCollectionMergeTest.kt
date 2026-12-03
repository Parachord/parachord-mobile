package com.parachord.android.ui.screens.library

import androidx.lifecycle.SavedStateHandle
import com.parachord.android.data.metadata.ImageEnrichmentService
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.playback.PlaybackController
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.library.CollectionAlbum
import com.parachord.shared.library.CollectionArtist
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.library.CollectionRepository
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.parachord.shared.playback.CatalogQueues

/** The Collection tabs act on the records a merged row stands for (#713). */
class LibraryCollectionMergeTest {

    private val dispatcher = StandardTestDispatcher()
    private val library = mockk<LibraryRepository>(relaxed = true)
    private val playback = mockk<PlaybackController>(relaxed = true)
    private val collection = mockk<CollectionRepository>(relaxed = true)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { library.getAllPlaylists() } returns flowOf(emptyList())
        every { collection.songs } returns MutableStateFlow(emptyList())
        every { collection.albums } returns MutableStateFlow(emptyList())
        every { collection.artists } returns MutableStateFlow(emptyList())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(): LibraryViewModel {
        val cache = mockk<TrackResolverCache>(relaxed = true)
        every { cache.trackResolvers } returns MutableStateFlow(emptyMap())
        every { cache.trackResolverConfidences } returns MutableStateFlow(emptyMap())
        every { cache.inFlightKeys } returns MutableStateFlow(emptySet())
        val settings = mockk<SettingsStore>(relaxed = true)
        every { settings.getResolverOrderFlow() } returns flowOf(emptyList())
        coEvery { settings.getSortArtists() } returns null
        coEvery { settings.getSortAlbums() } returns null
        coEvery { settings.getSortTracks() } returns null
        coEvery { settings.getSortFriends() } returns null
        return LibraryViewModel(
            savedStateHandle = SavedStateHandle(),
            repository = library,
            playbackController = playback,
            imageEnrichmentService = mockk<ImageEnrichmentService>(relaxed = true),
            catalogQueues = CatalogQueues(mockk<MetadataService>(relaxed = true), collectionSongs = { emptyList() }),
            metadataService = mockk<MetadataService>(relaxed = true),
            resolverManager = mockk<ResolverManager>(relaxed = true),
            resolverScoring = mockk<ResolverScoring>(relaxed = true),
            settingsStore = settings,
            trackResolverCache = cache,
            collection = collection,
        )
    }

    private fun localCard(): CollectionAlbum {
        val tracks = listOf(
            Track(id = "local-1", title = "Mysterons", artist = "Portishead", album = "Dummy", resolver = "localfiles"),
            Track(id = "local-2", title = "Roads", artist = "Portishead", album = "Dummy", resolver = "localfiles"),
        )
        return CollectionAlbum(
            album = Album(id = CollectionLibrary.collectionAlbumId("Dummy", "Portishead"), title = "Dummy", artist = "Portishead"),
            key = CollectionLibrary.albumIdentity("Portishead", "Dummy"),
            savedIds = emptyList(),
            tracks = tracks,
            isLocal = true,
        )
    }

    @Test
    fun `an album card queues its own tracks without a stored lookup`() = runTest(dispatcher) {
        val model = vm()
        val card = localCard()
        model.queueAlbum(card)
        advanceUntilIdle()
        val queued = slot<List<Track>>()
        verify { playback.addToQueue(capture(queued)) }
        assertEquals(listOf("local-1", "local-2"), queued.captured.map { it.id })
        verify(exactly = 0) { library.getAlbumTracks(any()) }
    }

    @Test
    fun `a plain saved album card plays its stored tracks`() = runTest(dispatcher) {
        val saved = Track(id = "spotify-a", title = "Anything", artist = "Phoebe Bridgers", album = "Anything")
        every { library.getAlbumTracks("album-x") } returns flowOf(listOf(saved))
        val model = vm()
        model.queueAlbum(CollectionAlbum(Album(id = "album-x", title = "Anything", artist = "Phoebe Bridgers"), "k", listOf("album-x"), null, isLocal = false))
        advanceUntilIdle()
        verify { playback.addToQueue(listOf(saved)) }
    }

    @Test
    fun `remove on an album card goes to the merged repository — a local card is only hidden there`() = runTest(dispatcher) {
        val model = vm()
        val card = localCard()
        model.removeAlbumFromCollection(card)
        advanceUntilIdle()
        coVerify { collection.removeAlbum(card) }
        coVerify(exactly = 0) { library.deleteAlbumWithSync(any()) }
    }

    @Test
    fun `a local-only artist is followed under a new id — a saved one is removed`() = runTest(dispatcher) {
        val model = vm()
        val local = CollectionArtist(Artist(id = "local-artist-portishead", name = "Portishead"), "portishead", 2, isLocal = true)
        model.toggleArtistCollection(local)
        advanceUntilIdle()
        val added = slot<Artist>()
        coVerify { library.addArtistToCollection(capture(added)) }
        assertEquals("Portishead", added.captured.name)
        assertTrue(added.captured.id.startsWith("manual-"))

        val savedArtist = Artist(id = "spotify-x", name = "Air")
        model.toggleArtistCollection(CollectionArtist(savedArtist, "air", null, isLocal = false))
        advanceUntilIdle()
        coVerify { library.deleteArtistWithSync(savedArtist) }
    }
}
