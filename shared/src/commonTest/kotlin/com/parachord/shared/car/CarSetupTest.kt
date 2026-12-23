package com.parachord.shared.car

import com.parachord.shared.ai.AiAlbumSuggestion
import com.parachord.shared.api.Announcement
import com.parachord.shared.home.ConcertArtistImages
import com.parachord.shared.home.HomeFeed
import com.parachord.shared.home.HomeRecsLoad
import com.parachord.shared.home.HomeSources
import com.parachord.shared.home.PlaybackLimit
import com.parachord.shared.model.ChartAlbum
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.plugin.PluginManager.PluginInfo
import com.parachord.shared.recommendations.RecommendationPageSection
import com.parachord.shared.repository.ConcertEvent
import com.parachord.shared.repository.CriticsPickAlbum
import com.parachord.shared.repository.FreshDrop
import com.parachord.shared.repository.HistoryMixesState
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CarSetupTest {

    private val spotify = PluginInfo(
        id = "spotify",
        name = "Spotify",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "stream" to true),
        requiresAuth = true,
    )

    private val bandcamp = PluginInfo(
        id = "bandcamp",
        name = "Bandcamp",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "embedPlayer" to true),
    )

    private val soundcloud = PluginInfo(
        id = "soundcloud",
        name = "SoundCloud",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "embedPlayer" to true),
    )

    private class FakeHomeSources : HomeSources {
        override val playlists = MutableStateFlow<List<Playlist>>(emptyList())
        override val collectionTracks = MutableStateFlow<List<Track>>(emptyList())
        override val hasCollection = MutableStateFlow(false)
        override val playingContext = MutableStateFlow<PlaybackContext?>(null)
        override val isPlaying = MutableStateFlow(false)
        override val announcements = MutableStateFlow<List<Announcement>>(emptyList())
        override val historyMixes = MutableStateFlow(HistoryMixesState())
        override suspend fun loadHistoryMixes(force: Boolean) = HomeRecsLoad(0, 0, 0)
        override val recommendationSections = MutableStateFlow<List<RecommendationPageSection>?>(null)
        override val aiAlbums = MutableStateFlow<List<AiAlbumSuggestion>?>(null)
        override suspend fun loadRecommendations(force: Boolean) = HomeRecsLoad(0, 0, 0)
        override val freshDrops = MutableStateFlow(HomeFeed<FreshDrop>())
        override val criticalDarlings = MutableStateFlow(HomeFeed<CriticsPickAlbum>())
        override val charts = MutableStateFlow(HomeFeed<ChartAlbum>())
        override suspend fun loadFeeds(force: Boolean) {}
        override val concerts = MutableStateFlow(HomeFeed<ConcertEvent>())
        override suspend fun concertLocation(): SettingsStore.ConcertLocation? = null
        override suspend fun loadConcerts() {}
        override val concertArtistImages = ConcertArtistImages { null }
        override val chatAvailable = MutableStateFlow<Boolean?>(null)
        override val plugins = MutableStateFlow<List<PluginInfo>>(emptyList())
        override val accounts = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        override val playbackResolvers = MutableStateFlow<List<String>>(emptyList())
        override val playbackLimits = MutableStateFlow<Map<String, PlaybackLimit>>(emptyMap())
        override val folderAdded = MutableStateFlow(false)
        override val scrobblerAccounts = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        override fun nowMs() = 0L
        override fun hour() = 12
    }

    @Test
    fun `setup is false before plugins finish loading`() {
        assertFalse(
            needsCarSetup(
                pluginsLoaded = false,
                plugins = emptyList(),
                accounts = emptyMap(),
                playbackResolvers = emptyList(),
                folderAdded = false,
                hasCollection = false,
                hasPlaylists = false,
            ),
        )
    }

    @Test
    fun `free embed plugins alone still need setup`() {
        assertTrue(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = listOf(spotify, bandcamp, soundcloud),
                accounts = mapOf("spotify" to false),
                playbackResolvers = listOf("bandcamp", "soundcloud"),
                folderAdded = false,
                hasCollection = false,
                hasPlaylists = false,
            ),
        )
    }

    @Test
    fun `connected account backed service clears setup`() {
        assertFalse(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = listOf(spotify, bandcamp),
                accounts = mapOf("spotify" to true),
                playbackResolvers = listOf("spotify", "bandcamp"),
                folderAdded = false,
                hasCollection = false,
                hasPlaylists = false,
            ),
        )
    }

    @Test
    fun `blocked plan limit keeps setup required`() {
        assertTrue(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = listOf(spotify),
                accounts = mapOf("spotify" to true),
                playbackResolvers = listOf("spotify"),
                playbackLimits = mapOf("spotify" to PlaybackLimit(blocked = true, label = "Limited")),
                folderAdded = false,
                hasCollection = false,
                hasPlaylists = false,
            ),
        )
    }

    @Test
    fun `local folder collection or playlists clear setup`() {
        val base = listOf(spotify)
        assertFalse(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = base,
                accounts = emptyMap(),
                playbackResolvers = emptyList(),
                folderAdded = true,
                hasCollection = false,
                hasPlaylists = false,
            ),
        )
        assertFalse(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = base,
                accounts = emptyMap(),
                playbackResolvers = emptyList(),
                folderAdded = false,
                hasCollection = true,
                hasPlaylists = false,
            ),
        )
        assertFalse(
            needsCarSetup(
                pluginsLoaded = true,
                plugins = base,
                accounts = emptyMap(),
                playbackResolvers = emptyList(),
                folderAdded = false,
                hasCollection = false,
                hasPlaylists = true,
            ),
        )
    }

    @Test
    fun `carNeedsSetupFlow emits distinct transitions as sources change`() = runTest {
        val sources = FakeHomeSources()
        val seen = mutableListOf<Boolean>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            carNeedsSetupFlow(sources).collect { seen += it }
        }

        // Before plugins load: false.
        assertEquals(listOf(false), seen)

        // Plugins loaded with nothing connected: true.
        sources.plugins.value = listOf(spotify, bandcamp)
        sources.playbackResolvers.value = listOf("bandcamp")
        assertEquals(listOf(false, true), seen)

        // Account connects: false.
        sources.accounts.value = mapOf("spotify" to true)
        sources.playbackResolvers.value = listOf("spotify", "bandcamp")
        assertEquals(listOf(false, true, false), seen)

        // Account disconnects again: true.
        sources.accounts.value = mapOf("spotify" to false)
        sources.playbackResolvers.value = listOf("bandcamp")
        assertEquals(listOf(false, true, false, true), seen)

        // Adding a playlist clears it: false.
        sources.playlists.value = listOf(Playlist(id = "p1", name = "Mix", createdAt = 0, updatedAt = 0))
        assertEquals(listOf(false, true, false, true, false), seen)

        job.cancel()
    }

    @Test
    fun `failed tap clears silence placeholder only when current and idle`() {
        assertTrue(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = false, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = true, isStartingPlay = false, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = true, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = false, isCurrentGeneration = false))
    }

    @Test
    fun `error uses setup resolution only when unconfigured with no track and nonblank text`() {
        assertTrue(carErrorUsesSetupResolution(needsSetup = true, hasCurrentTrack = false, message = "Nothing here"))
        assertFalse(carErrorUsesSetupResolution(needsSetup = false, hasCurrentTrack = false, message = "Nothing here"))
        assertFalse(carErrorUsesSetupResolution(needsSetup = true, hasCurrentTrack = true, message = "Nothing here"))
        assertFalse(carErrorUsesSetupResolution(needsSetup = true, hasCurrentTrack = false, message = "   "))
        assertFalse(carErrorUsesSetupResolution(needsSetup = true, hasCurrentTrack = false, message = null))
    }

    @Test
    fun `browse empty message follows setup state`() {
        assertEquals(CarMessages.SETUP_REQUIRED, carBrowseEmptyMessage(needsSetup = true))
        assertEquals("Nothing here yet", carBrowseEmptyMessage(needsSetup = false))
        assertEquals("No items", carBrowseEmptyMessage(needsSetup = false, defaultMessage = "No items"))
    }

    @Test
    fun `setup player and browse error predicates gate on active playback`() {
        assertTrue(carShouldShowSetupError(needsSetup = true, hasCurrentTrack = false, hasPlaybackError = false))
        assertFalse(carShouldShowSetupError(needsSetup = false, hasCurrentTrack = false, hasPlaybackError = false))
        assertFalse(carShouldShowSetupError(needsSetup = true, hasCurrentTrack = true, hasPlaybackError = false))
        assertFalse(carShouldShowSetupError(needsSetup = true, hasCurrentTrack = false, hasPlaybackError = true))

        assertTrue(carShouldReturnSetupBrowseError(needsSetup = true, hasCurrentTrack = false, isRecent = false))
        assertFalse(carShouldReturnSetupBrowseError(needsSetup = false, hasCurrentTrack = false, isRecent = false))
        assertFalse(carShouldReturnSetupBrowseError(needsSetup = true, hasCurrentTrack = true, isRecent = false))
        assertFalse(carShouldReturnSetupBrowseError(needsSetup = true, hasCurrentTrack = false, isRecent = true))
    }

    @Test
    fun `carRadioAvailableFlow reacts to either merged songs or db tracks`() = runTest {
        val merged = MutableStateFlow<List<Track>>(emptyList())
        val db = MutableStateFlow<List<Track>>(emptyList())
        val seen = mutableListOf<Boolean>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            carRadioAvailableFlow(merged, db).collect { seen += it }
        }
        val track = Track(id = "t1", title = "One", artist = "A")

        assertEquals(listOf(false), seen)
        merged.value = listOf(track)
        assertEquals(listOf(false, true), seen)
        db.value = listOf(track)
        assertEquals(listOf(false, true), seen)
        merged.value = emptyList()
        assertEquals(listOf(false, true), seen)
        db.value = emptyList()
        assertEquals(listOf(false, true, false), seen)

        job.cancel()
    }
}
