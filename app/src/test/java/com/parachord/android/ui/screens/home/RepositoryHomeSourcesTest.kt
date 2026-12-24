package com.parachord.android.ui.screens.home

import com.parachord.android.playback.PlaybackState
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.shared.ai.AiRecommendationService
import com.parachord.shared.home.RepositoryHomeSources
import com.parachord.shared.home.serviceConnected
import com.parachord.shared.home.stepOnePlugins
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginManager.PluginInfo
import com.parachord.shared.plugin.pluginIsOn
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.settings.SettingsStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Android's mapping of its data onto Home's sources. */
class RepositoryHomeSourcesTest {

    /** The bundled plug-ins step 1 offers, shaped as their manifests load. */
    private val bundled = listOf(
        PluginInfo("spotify", "Spotify", "1", type = "resolver", capabilities = mapOf("resolve" to true, "stream" to true), requiresAuth = true, authType = "oauth"),
        PluginInfo("applemusic", "Apple Music", "1", type = "resolver", capabilities = mapOf("resolve" to true, "stream" to true), requiresAuth = true),
        PluginInfo("soundcloud", "SoundCloud", "1", type = "resolver", capabilities = mapOf("resolve" to true, "stream" to true), requiresAuth = true, authType = "oauth"),
        PluginInfo("subsonic", "Subsonic", "1", type = "resolver", capabilities = mapOf("resolve" to true, "stream" to true, "html5Stream" to true), requiresAuth = true),
        PluginInfo("bandcamp", "Bandcamp", "1", type = "resolver", capabilities = mapOf("resolve" to true, "embedPlayer" to true)),
        PluginInfo("localfiles", "Local Files", "1", type = "resolver", capabilities = mapOf("resolve" to true, "stream" to true)),
        PluginInfo("lastfm", "Last.fm", "1", type = "meta-service"),
    )

    private fun TestScope.sources(
        configured: Boolean,
        ai: AiRecommendationService = mockk(relaxed = true),
        tracks: kotlinx.coroutines.flow.Flow<List<com.parachord.shared.model.Track>> = flowOf(emptyList()),
        /** The loaded plug-ins, when a test needs one of its own. */
        pluginList: List<PluginInfo> = bundled,
        refreshListened: () -> Unit = {},
        /** That plug-in's own settings (an `.axe` AI plug-in's config, #398). */
        userConfig: com.parachord.shared.plugin.PluginUserConfig = mockk(relaxed = true),
        pluginStatuses: kotlinx.coroutines.flow.Flow<Map<String, com.parachord.shared.plugin.PluginStatusEntry>> = flowOf(emptyMap()),
    ): RepositoryHomeSources {
        // Home's AI check follows the plug-ins and their settings, so both flows
        // must emit: a relaxed mock's never would (nothing to combine).
        every { userConfig.revision } returns MutableStateFlow(0L)
        val settings = mockk<SettingsStore>(relaxed = true)
        every { settings.getSpotifyAccessTokenFlow() } returns flowOf(null)
        every { settings.getSoundCloudTokenFlow() } returns flowOf(null)
        coEvery { settings.getAppleMusicUserToken() } returns null
        every { settings.getDisabledPluginsFlow() } returns flowOf(emptySet())
        every { settings.getDisabledMetaProvidersFlow() } returns flowOf(emptySet())
        every { settings.getActiveResolversFlow() } returns flowOf(emptyList())
        val plugins = mockk<PluginManager>(relaxed = true)
        every { plugins.plugins } returns MutableStateFlow(pluginList)
        coEvery { plugins.isPluginConfiguredOrNull(any()) } returns true
        coEvery { plugins.isPluginConfiguredOrNull("subsonic") } returns configured
        val holder = mockk<PlaybackStateHolder>(relaxed = true)
        every { holder.state } returns MutableStateFlow(PlaybackState())
        val library = mockk<LibraryRepository>(relaxed = true)
        every { library.getAllTracks() } returns tracks
        every { library.getAllAlbums() } returns flowOf(emptyList())
        every { library.getAllArtists() } returns flowOf(emptyList())
        every { library.getAllPlaylists() } returns flowOf(emptyList())
        return RepositoryHomeSources(
            library = library,
            settings = settings,
            pluginManager = plugins,
            pluginUserConfig = userConfig,
            announcementsRepository = mockk(relaxed = true),
            historyMixesRepository = mockk(relaxed = true),
            recommendationsRepository = mockk(relaxed = true),
            aiRecommendationService = ai,
            freshDropsRepository = mockk(relaxed = true),
            criticalDarlingsRepository = mockk(relaxed = true),
            chartsRepository = mockk(relaxed = true),
            concertsRepository = mockk(relaxed = true),
            concertArtistSeed = mockk(relaxed = true),
            concertArtistImages = com.parachord.shared.home.ConcertArtistImages { null },
            playingContext = holder.state.map { it.playbackContext }.distinctUntilChanged(),
            isPlaying = holder.state.map { it.isPlaying && !it.isBuffering }.distinctUntilChanged(),
            // androidPluginIsOn with no token anywhere: a plug-in needing an account
            // the host signs in is off; every other id reads as connected.
            pluginIsOn = { id, meta, needs ->
                val connected = id !in setOf("spotify", "applemusic", "soundcloud")
                pluginIsOn(id, meta, needs, connected, emptyList(), emptySet(), emptySet())
            },
            pluginStatuses = pluginStatuses,
            refreshListened = refreshListened,
            scope = backgroundScope,
        )
    }

    @Test
    fun `a new user with Subsonic not set up has nothing connected`() = runTest {
        val s = sources(configured = false)
        val accounts = s.accounts.first()
        val resolvers = s.playbackResolvers.first()
        assertEquals(false, accounts["subsonic"])
        assertFalse("subsonic" in resolvers)
        assertFalse(serviceConnected(stepOnePlugins(s.plugins.first()).services, accounts, playbackResolvers = resolvers))
    }

    @Test
    fun `a set-up Subsonic counts as connected`() = runTest {
        val s = sources(configured = true)
        val accounts = s.accounts.first()
        val resolvers = s.playbackResolvers.first()
        assertEquals(true, accounts["subsonic"])
        assertEquals(listOf("subsonic", "bandcamp", "localfiles"), resolvers)
    }

    @Test
    fun `chatAvailable is null until known, and false with no AI provider`() = runTest {
        val values = sources(configured = false).chatAvailable.take(2).toList()
        assertNull(values[0])
        assertEquals(false, values[1])
    }

    @Test
    fun `chatAvailable counts an axe AI plug-in switched on in its sheet`() = runTest {
        // Desktop's checkAiPlugins, the chat's own rule (#398): a plug-in whose
        // sheet switched it on can answer, so Home offers the Ask field instead
        // of "Set up Shuffleupagus".
        val customLlm = PluginInfo(
            "customllm", "Custom LLM", "1.1.6", type = "meta-service",
            capabilities = mapOf("chat" to true, "generate" to true),
            configFields = listOf(PluginManager.PluginConfigField("baseUrl", "text", "Base URL")),
        )
        val config = mockk<com.parachord.shared.plugin.PluginUserConfig>(relaxed = true)
        coEvery { config.configJson("customllm") } returns
            """{"enabled":true,"baseUrl":"http://localhost:1234/v1"}"""
        val values = sources(configured = false, pluginList = listOf(customLlm), userConfig = config)
            .chatAvailable.take(2).toList()
        assertNull(values[0])
        assertEquals(true, values[1])

        // Set up but never switched on: still no provider (a base URL is not consent).
        coEvery { config.configJson("customllm") } returns """{"baseUrl":"http://localhost:1234/v1"}"""
        assertEquals(
            false,
            sources(configured = false, pluginList = listOf(customLlm), userConfig = config)
                .chatAvailable.take(2).toList()[1],
        )
    }

    @Test
    fun `the collection is read once for every flow that needs it`() = runTest {
        var reads = 0
        val local = com.parachord.shared.model.Track(id = "local-1", title = "t", artist = "a", resolver = "localfiles")
        val tracks = kotlinx.coroutines.flow.flow { reads++; emit(listOf(local)); kotlinx.coroutines.awaitCancellation() }
        val s = sources(configured = false, tracks = tracks)
        val collected = kotlinx.coroutines.flow.combine(s.collectionTracks, s.hasCollection, s.folderAdded) { t, has, folder ->
            Triple(t.size, has, folder)
        }.first()
        assertEquals(Triple(1, true, true), collected)
        assertEquals(1, reads)
    }

    @Test
    fun `a Home visit asks for a listen refresh`() = runTest {
        var asked = 0
        sources(configured = true, refreshListened = { asked++ }).refresh()
        assertEquals(1, asked)
    }

    @Test
    fun `an Amazon Music web-session plug-in stays disconnected until getStatus says signed in`() = runTest {
        val amazon = PluginInfo(
            "amazonmusic", "Amazon Music", "1", type = "resolver",
            capabilities = mapOf("resolve" to true, "stream" to true, "status" to true),
            requiresAuth = false,
            authType = "web-session",
        )
        val statuses = MutableStateFlow<Map<String, com.parachord.shared.plugin.PluginStatusEntry>>(emptyMap())
        val s = sources(configured = false, pluginList = bundled + amazon, pluginStatuses = statuses)

        val initialAccounts = s.accounts.first()
        val initialResolvers = s.playbackResolvers.first()
        assertEquals(false, initialAccounts["amazonmusic"])
        assertFalse("amazonmusic" in initialResolvers)
        assertFalse(serviceConnected(stepOnePlugins(s.plugins.first()).services, initialAccounts, playbackResolvers = initialResolvers))

        statuses.value = mapOf("amazonmusic" to com.parachord.shared.plugin.PluginStatusEntry(signedIn = false))
        assertEquals(false, s.accounts.first { it["amazonmusic"] == false }["amazonmusic"])

        statuses.value = mapOf("amazonmusic" to com.parachord.shared.plugin.PluginStatusEntry(signedIn = true))
        val signedInAccounts = s.accounts.first { it["amazonmusic"] == true }
        val signedInResolvers = s.playbackResolvers.first { "amazonmusic" in it }
        assertEquals(true, serviceConnected(stepOnePlugins(s.plugins.first()).services, signedInAccounts, playbackResolvers = signedInResolvers))
    }
}
