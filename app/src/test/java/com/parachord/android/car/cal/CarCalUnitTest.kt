package com.parachord.android.car.cal

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.car.app.model.CarIcon
import com.parachord.android.deeplink.DeepLinkHandler
import com.parachord.android.deeplink.DeepLinkNavEvent
import com.parachord.android.deeplink.DeepLinkViewModel
import com.parachord.android.playback.PlaybackService
import com.parachord.android.ui.ParachordActivity
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.repository.WeeklyPlaylistsRepository
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.shared.car.CarBrowse
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.model.Track
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.recommendations.WeeklyInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarCalUnitTest {

    // ── CarLauncherMode ──────────────────────────────────────────────

    @Test fun `CarLauncherMode does nothing on phones without templates host feature`() {
        val pm = mockk<PackageManager>(relaxed = true)
        every { pm.hasSystemFeature(CarLauncherMode.TEMPLATES_HOST_FEATURE) } returns false
        val context = mockk<Context>()
        every { context.packageManager } returns pm
        every { context.packageName } returns "com.parachord.android"

        CarLauncherMode.apply(context)

        verify(exactly = 0) { pm.setComponentEnabledSetting(any(), any(), any()) }
    }

    @Test fun `CarLauncherMode flips components once and short-circuits when already applied`() {
        val pm = mockk<PackageManager>(relaxed = true)
        every { pm.hasSystemFeature(CarLauncherMode.TEMPLATES_HOST_FEATURE) } returns true
        val alias = ComponentName("com.parachord.android", CarLauncherMode.PHONE_LAUNCHER_ALIAS)
        val carService = ComponentName("com.parachord.android", CarLauncherMode.CAR_APP_SERVICE)
        val carActivity = ComponentName("com.parachord.android", CarLauncherMode.CAR_APP_ACTIVITY)
        every { pm.getComponentEnabledSetting(alias) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        every { pm.getComponentEnabledSetting(carService) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        every { pm.getComponentEnabledSetting(carActivity) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT

        val context = mockk<Context>()
        every { context.packageManager } returns pm
        every { context.packageName } returns "com.parachord.android"

        CarLauncherMode.apply(context)

        verify(exactly = 1) {
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        verify(exactly = 1) {
            pm.setComponentEnabledSetting(
                carService,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        verify(exactly = 1) {
            pm.setComponentEnabledSetting(
                carActivity,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        }

        // Second run sees all three components already in desired state — zero writes.
        every { pm.getComponentEnabledSetting(alias) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        every { pm.getComponentEnabledSetting(carService) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        every { pm.getComponentEnabledSetting(carActivity) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        CarLauncherMode.apply(context)

        verify(exactly = 1) { pm.setComponentEnabledSetting(alias, any(), any()) }
        verify(exactly = 1) { pm.setComponentEnabledSetting(carService, any(), any()) }
        verify(exactly = 1) { pm.setComponentEnabledSetting(carActivity, any(), any()) }
    }

    // ── CalArt ───────────────────────────────────────────────────────

    @Test fun `CalArt enforces bounded LRU cache and failure backoff`() {
        val art = CalArt()
        try {
            assertNull(art.icon(null))
            assertNull(art.icon(""))
            assertNull(art.icon("   "))

            // Cache must fit at least one full screen of list (50) or grid (60)
            // items so an open screen never evicts its own icons and re-invalidates.
            assertTrue("MAX_CACHED_ICONS must be >= carListLimit maxCap (50)", CalArt.MAX_CACHED_ICONS >= 50)
            assertTrue("MAX_CACHED_ICONS must be >= carGridLimit maxCap (60)", CalArt.MAX_CACHED_ICONS >= 60)

            // Insert more than MAX_CACHED_ICONS; oldest entries must be evicted.
            val total = CalArt.MAX_CACHED_ICONS + 10
            for (i in 0 until total) {
                art.putForTest("https://example.com/$i.jpg", CarIcon.APP_ICON)
            }
            assertNull("Oldest icon should have been evicted", art.icon("https://example.com/0.jpg"))
            assertNotNull("Newest icon should stay cached", art.icon("https://example.com/${total - 1}.jpg"))

            // Failure backoff holds for RETRY_MS then expires.
            val t0 = 1_000_000L
            art.recordFailure("https://example.com/bad.jpg", t0)
            assertTrue(art.isInFailureBackoff("https://example.com/bad.jpg", t0 + 1_000L))
            assertFalse(art.isInFailureBackoff("https://example.com/bad.jpg", t0 + CalArt.RETRY_MS + 1L))
        } finally {
            art.shutdown()
        }
    }

    // ── CalPlaybackBridge ────────────────────────────────────────────

    private fun makeBridge(
        testScope: TestScope,
        controller: PlaybackController = mockk(relaxed = true),
        stateHolder: PlaybackStateHolder = PlaybackStateHolder(),
        carBrowse: CarBrowse = mockk(relaxed = true),
        libraryRepository: LibraryRepository = mockk(relaxed = true),
        collectionRepository: com.parachord.shared.library.CollectionRepository = mockk(relaxed = true),
        metadataService: MetadataService = mockk(relaxed = true),
        weeklyPlaylistsRepository: WeeklyPlaylistsRepository = mockk(relaxed = true),
        providerPlaylistResolver: ProviderPlaylistResolver = mockk(relaxed = true),
    ) = CalPlaybackBridge(
        playbackController = controller,
        stateHolder = stateHolder,
        carBrowse = carBrowse,
        libraryRepository = libraryRepository,
        collectionRepository = collectionRepository,
        metadataService = metadataService,
        weeklyPlaylistsRepository = weeklyPlaylistsRepository,
        providerPlaylistResolver = providerPlaylistResolver,
        scope = testScope,
        postToMain = { it() },
    )

    @Test fun `a library album search hit plays the card's tracks, not an albumId lookup`() = runTest {
        // A local-only card's id names no stored tracks (#713 review 3).
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridgeScope = TestScope(dispatcher)
        val controller = mockk<PlaybackController>(relaxed = true)
        val files2 = listOf(Track(id = "local-1", title = "Roads", artist = "Portishead", album = "Dummy", resolver = "localfiles")) + Track(id = "local-2", title = "Mysterons", artist = "Portishead", album = "Dummy", resolver = "localfiles")
        val collection = com.parachord.shared.library.CollectionRepository(
            tracks = kotlinx.coroutines.flow.MutableStateFlow(files2.map { it.copy(sourceUrl = "content://media/${it.id}", inCollection = false) }),
            albums = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            artists = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
            kv = com.parachord.shared.store.KvStore(com.russhwolf.settings.MapSettings()),
            deleteSavedAlbum = {},
            scope = backgroundScope,
            dispatcher = dispatcher,
        )
        bridgeScope.testScheduler.advanceTimeBy(1_000)
        bridgeScope.testScheduler.runCurrent()
        val card = collection.albums.value.single().album
        val bridge = makeBridge(bridgeScope, controller = controller, collectionRepository = collection)
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { bridge.messages.collect { messages.add(it) } }
        bridge.playSearchLibraryAlbum(card)
        bridgeScope.advanceUntilIdle()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), messages)
        verify(exactly = 1) { controller.playQueue(match { q -> q.map { it.id }.toSet() == setOf("local-1", "local-2") }, 0, any(), any()) }
    }

    @Test fun `toggleSpinoff ignores tap while pool is loading`() = runTest {
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val bridge = makeBridge(this, controller = controller, stateHolder = stateHolder)

        stateHolder.update { copy(spinoffLoading = true) }
        bridge.toggleSpinoff()
        verify(exactly = 0) { controller.toggleSpinoff() }

        stateHolder.update { copy(spinoffLoading = false) }
        bridge.toggleSpinoff()
        verify(exactly = 1) { controller.toggleSpinoff() }
    }

    @Test fun `playRecommendation catches failures and emits error messages without crashing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridgeScope = TestScope(dispatcher)
        val metadataService = mockk<MetadataService>(relaxed = true)
        coEvery { metadataService.getAlbumTracks(any(), any()) } throws RuntimeException("network down")
        coEvery { metadataService.getArtistTopTracks(any(), any()) } throws RuntimeException("network down")
        val weeklyRepo = mockk<WeeklyPlaylistsRepository>(relaxed = true)
        coEvery { weeklyRepo.loadPlaylistTracks(any()) } throws RuntimeException("503")
        val providerResolver = mockk<ProviderPlaylistResolver>(relaxed = true)
        coEvery { providerResolver.resolve(any()) } throws RuntimeException("timeout")

        val bridge = makeBridge(
            bridgeScope,
            metadataService = metadataService,
            weeklyPlaylistsRepository = weeklyRepo,
            providerPlaylistResolver = providerResolver,
        )
        val messages = mutableListOf<String>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bridge.messages.collect { messages.add(it) }
        }

        val row = RecommendationRow(key = "r", title = "For You", type = RecommendationType.ALBUM, items = emptyList())
        bridge.playRecommendation(
            row,
            RecommendationItem(id = "alb-1", type = RecommendationType.ALBUM, name = "Broken Album", artist = "Band"),
            emptyList(),
        )
        bridge.playRecommendation(
            row,
            RecommendationItem(id = "art-1", type = RecommendationType.ARTIST, name = "Broken Artist"),
            emptyList(),
        )
        bridge.playRecommendation(
            row,
            RecommendationItem(
                id = "pl-wk-1",
                type = RecommendationType.PLAYLIST,
                name = "Weekly Mix",
                weekly = WeeklyInfo(
                    id = "wk-1",
                    contextType = "weekly-exploration",
                    label = "Weekly Mix",
                    weekLabel = "This Week",
                ),
            ),
            emptyList(),
        )
        bridge.playRecommendation(
            row,
            RecommendationItem(
                id = "pl-svc-1",
                type = RecommendationType.PLAYLIST,
                name = "Service List",
                url = "https://example.com/playlist/1",
            ),
            emptyList(),
        )
        bridgeScope.advanceUntilIdle()
        advanceUntilIdle()
        collectJob.cancel()

        assertEquals(
            listOf(
                "Couldn’t load Broken Album",
                "Couldn’t load Broken Artist",
                "Couldn’t load Weekly Mix",
                "Couldn’t load Service List",
            ),
            messages,
        )
    }

    @Test fun `playCarItem dispatches CarBrowse playRequest and reports empty`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridgeScope = TestScope(dispatcher)
        val controller = mockk<PlaybackController>(relaxed = true)
        val carBrowse = mockk<CarBrowse>(relaxed = true)
        coEvery { carBrowse.playRequest("action:collection-radio") } returns null

        val bridge = makeBridge(bridgeScope, controller = controller, carBrowse = carBrowse)
        val messages = mutableListOf<String>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bridge.messages.collect { messages.add(it) }
        }

        bridge.playCarItem("action:collection-radio")
        bridgeScope.advanceUntilIdle()
        advanceUntilIdle()
        assertEquals(listOf("Nothing to play yet"), messages)
        verify(exactly = 0) { controller.playQueue(any(), any(), any(), any()) }

        val tracks = listOf(Track(id = "t1", title = "Song", artist = "Band", inCollection = true))
        coEvery { carBrowse.playRequest("action:collection-radio") } returns
            com.parachord.shared.car.CarPlayRequest(tracks, 0, true)
        bridge.playCarItem("action:collection-radio")
        bridgeScope.advanceUntilIdle()
        advanceUntilIdle()
        verify(exactly = 1) { controller.playQueue(tracks, 0, null, true) }

        collectJob.cancel()
    }

    // ── Manifest AAOS trampoline & Media Center preferences ──────────

    @Test fun `PlaybackService declares CalMediaActivityComponent pointing at CarAppActivity`() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val serviceInfo = pm.getServiceInfo(
            ComponentName(app.packageName, PlaybackService::class.java.name),
            PackageManager.GET_META_DATA,
        )
        val raw = serviceInfo.metaData?.getString("androidx.car.app.media.CalMediaActivityComponent")
        assertNotNull("PlaybackService must declare CalMediaActivityComponent for AAOS MediaDispatcherActivity", raw)
        val target = ComponentName.unflattenFromString(raw!!)
        assertEquals(ComponentName(app.packageName, CarLauncherMode.CAR_APP_ACTIVITY), target)
        // Disabled by default so phones never offer CarAppActivity.
        assertNull("CarAppActivity must be disabled by default", pm.resolveActivity(Intent().setComponent(target), 0))
        // MediaDispatcherActivity resolves with MATCH_DISABLED_COMPONENTS (512).
        val resolved = pm.resolveActivity(Intent().setComponent(target), PackageManager.MATCH_DISABLED_COMPONENTS)
        assertNotNull("CarAppActivity must be resolvable with MATCH_DISABLED_COMPONENTS", resolved)
        // Official /training/cars/apps/media contract: SHOW_MEDIA_PLAYBACK on CarAppActivity
        // (resolvable implicitly with MATCH_DEFAULT_ONLY) and TintableAttributionIcon at application level.
        val showPlayback = Intent("androidx.car.app.media.action.SHOW_MEDIA_PLAYBACK").setPackage(app.packageName)
        val playbackResolved = pm.resolveActivity(
            showPlayback,
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DEFAULT_ONLY,
        )
        assertEquals(CarLauncherMode.CAR_APP_ACTIVITY, playbackResolved?.activityInfo?.name)
        val appInfo = pm.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        val attrIconRes = appInfo.metaData?.getInt("androidx.car.app.TintableAttributionIcon", 0) ?: 0
        assertTrue("TintableAttributionIcon must reference a drawable resource", attrIconRes != 0)
        val minCarApi = appInfo.metaData?.getInt("androidx.car.app.minCarApiLevel", 0) ?: 0
        assertEquals(
            "minCarApiLevel must be 6 so production AAOS hosts capping 3P apps at API 6 accept the service",
            6,
            minCarApi,
        )
    }

    @Test fun `supportsCal18MediaTemplates gates CAL 1_8 APIs to API 8+`() {
        val ctx6 = mockk<androidx.car.app.CarContext> { every { carAppApiLevel } returns 6 }
        val ctx7 = mockk<androidx.car.app.CarContext> { every { carAppApiLevel } returns 7 }
        val ctx8 = mockk<androidx.car.app.CarContext> { every { carAppApiLevel } returns 8 }
        assertFalse(ctx6.supportsCal18MediaTemplates())
        assertFalse(ctx7.supportsCal18MediaTemplates())
        assertTrue(ctx8.supportsCal18MediaTemplates())
    }

    @Test fun `CalPlaybackBridge transport controls and heart act on currentTrack`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridgeScope = TestScope(dispatcher)
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val track = Track(id = "t1", title = "Song", artist = "Band", inCollection = false)
        stateHolder.update { copy(currentTrack = track) }
        val libraryRepository = mockk<LibraryRepository>(relaxed = true)
        every { libraryRepository.isTrackInCollection("Song", "Band") } returns kotlinx.coroutines.flow.flowOf(false)

        val bridge = makeBridge(
            bridgeScope,
            controller = controller,
            stateHolder = stateHolder,
            libraryRepository = libraryRepository,
        )

        bridge.togglePlayPause()
        bridge.skipNext()
        bridge.skipPrevious()
        bridge.toggleLove()
        bridgeScope.advanceUntilIdle()
        advanceUntilIdle()

        verify(exactly = 1) { controller.togglePlayPause() }
        verify(exactly = 1) { controller.skipNext() }
        verify(exactly = 1) { controller.skipPrevious() }
        coVerify(exactly = 1) { libraryRepository.addToCollection(track) }
    }

    @Test fun `ACTION_APPLICATION_PREFERENCES resolves to exported parked-only ParachordActivity`() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(app.packageName)
        val resolved = pm.resolveActivity(intent, PackageManager.GET_META_DATA)
        assertNotNull("AAOS Media Center requires an APPLICATION_PREFERENCES activity", resolved)
        assertEquals(ParachordActivity::class.java.name, resolved!!.activityInfo.name)
        assertTrue(resolved.activityInfo.exported)
        assertFalse(
            "ParachordActivity must remain parked-only (no distractionOptimized=true)",
            resolved.activityInfo.metaData?.getBoolean("distractionOptimized", false) == true,
        )
    }

    @Test fun `ACTION_APPLICATION_PREFERENCES maps to parachord settings and buffers on cold launch`() = runTest {
        val uri = ParachordActivity.resolveLaunchUri(Intent(Intent.ACTION_APPLICATION_PREFERENCES))
        assertEquals(Uri.parse("parachord://settings"), uri)

        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val vm = DeepLinkViewModel(
                deepLinkHandler = DeepLinkHandler(),
                externalLinkResolver = mockk(relaxed = true),
                playbackController = mockk(relaxed = true),
                playbackStateHolder = PlaybackStateHolder(),
                queueManager = mockk(relaxed = true),
                resolverManager = mockk(relaxed = true),
                resolverScoring = mockk(relaxed = true),
                playlistImportManager = mockk(relaxed = true),
                chatService = mockk(relaxed = true),
                protocolPlayHandler = mockk(relaxed = true),
                protocolPlayTeardown = mockk(relaxed = true),
                playRadioDispatcher = mockk(relaxed = true),
                listenAlongDispatcher = mockk(relaxed = true),
                friendsRepository = mockk(relaxed = true),
                pluginManager = mockk(relaxed = true),
                trackResolverCache = mockk(relaxed = true),
                lockedLinkNotifier = mockk(relaxed = true),
            )
            // Cold launch: handleUri runs BEFORE navEvents is collected.
            vm.handleUri(uri!!)
            advanceUntilIdle()
            assertNull(vm.pendingConfirmation.value)
            assertEquals(DeepLinkNavEvent.Settings, vm.navEvents.first())
        } finally {
            Dispatchers.resetMain()
        }
    }
}
