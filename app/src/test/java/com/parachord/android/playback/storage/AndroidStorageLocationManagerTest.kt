package com.parachord.android.playback.storage

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.parachord.android.playback.cache.ExoPlayerStreamCache
import com.parachord.android.playback.offline.AndroidOfflineAudioIo
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.OfflineDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.offline.OfflinePlaylistManager
import com.parachord.shared.offline.OfflineRules
import com.parachord.shared.offline.OfflineSourceProvider
import com.parachord.shared.offline.OfflineTrackEntry
import com.parachord.shared.offline.OfflineTrackStatus
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.storage.StorageLocation
import com.parachord.shared.storage.StorageLocationRules
import com.parachord.shared.storage.StorageMigrationError
import com.parachord.shared.storage.StorageMigrationState
import com.parachord.shared.storage.StorageSwitchDecision
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.ExperimentalSettingsApi
import com.russhwolf.settings.MapSettings
import androidx.work.ListenableWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@OptIn(UnstableApi::class, ExperimentalSettingsApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AndroidStorageLocationManagerTest {

    private class FakeSecureStore : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private class FakeVolumeProvider(
        private val internalRoot: File,
        private val sdRoot: File,
        var internalFreeBytes: Long = 10L * 1024L * 1024L * 1024L,
        var sdCardMounted: Boolean = true,
        var sdFreeBytes: Long = 64L * 1024L * 1024L * 1024L,
    ) : StorageVolumeProvider {
        override fun internalVolume(): ResolvedStorageDirs = ResolvedStorageDirs(
            location = StorageLocation.INTERNAL,
            offlineAudioDir = File(internalRoot, "offline_audio"),
            streamCacheDir = File(internalRoot, "exo_stream_cache"),
            freeBytes = internalFreeBytes,
            totalBytes = 128L * 1024L * 1024L * 1024L,
        )

        override fun sdCardVolume(): ResolvedStorageDirs? {
            if (!sdCardMounted) return null
            return ResolvedStorageDirs(
                location = StorageLocation.SD_CARD,
                offlineAudioDir = File(sdRoot, "offline_audio"),
                streamCacheDir = File(sdRoot, "exo_stream_cache"),
                freeBytes = sdFreeBytes,
                totalBytes = 128L * 1024L * 1024L * 1024L,
            )
        }
    }

    private lateinit var tempRoot: File
    private lateinit var internalRoot: File
    private lateinit var sdRoot: File
    private lateinit var volumeProvider: FakeVolumeProvider
    private lateinit var settingsStore: SettingsStore
    private lateinit var driver: AndroidSqliteDriver
    private lateinit var db: ParachordDb
    private lateinit var offlineDao: OfflineDao
    private lateinit var playlistTrackDao: PlaylistTrackDao
    private lateinit var managerScope: CoroutineScope
    private lateinit var streamCache: ExoPlayerStreamCache
    private lateinit var offlineManager: OfflinePlaylistManager
    private lateinit var audioIo: AndroidOfflineAudioIo
    private lateinit var storageManager: AndroidStorageLocationManager
    private var stopPlaybackCalls = 0
    private var failCopyOnFileName: String? = null
    private var onCopyStarted: (() -> Unit)? = null
    private var copyGate: java.util.concurrent.CountDownLatch? = null
    private lateinit var isUnmeteredFlow: MutableStateFlow<Boolean>
    private var resolvedSourcesHandler: (PlaylistTrack, Set<String>) -> List<ResolvedSource> = { _, _ -> emptyList() }
    private var streamUrlHandler: suspend (String, String) -> String? = { _, _ -> null }
    private var httpDownloadBytes: ByteArray? = null
    private var httpDownloadCount: Int = 0

    private val subsonicPlugin = PluginManager.PluginInfo(
        id = "subsonic",
        name = "Subsonic",
        version = "1.0.0",
        type = "resolver",
        capabilities = mapOf("resolve" to true, "stream" to true, "html5Stream" to true, "offline" to true),
    )

    @Before
    fun setup() {
        tempRoot = kotlin.io.path.createTempDirectory("storage-loc-test").toFile()
        internalRoot = File(tempRoot, "internal").apply { mkdirs() }
        sdRoot = File(tempRoot, "sdcard").apply { mkdirs() }
        volumeProvider = FakeVolumeProvider(internalRoot, sdRoot)
        settingsStore = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        driver = AndroidSqliteDriver(
            schema = ParachordDb.Schema,
            context = RuntimeEnvironment.getApplication(),
            name = null,
        )
        db = ParachordDb(driver)
        offlineDao = OfflineDao(db)
        playlistTrackDao = PlaylistTrackDao(db)
        managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        stopPlaybackCalls = 0
        failCopyOnFileName = null
        onCopyStarted = null
        copyGate = null
        isUnmeteredFlow = MutableStateFlow(true)
        resolvedSourcesHandler = { _, _ -> emptyList() }
        streamUrlHandler = { _, _ -> null }
        httpDownloadBytes = null
        httpDownloadCount = 0

        lateinit var mgrRef: AndroidStorageLocationManager
        lateinit var cacheRef: ExoPlayerStreamCache
        lateinit var offlineRef: OfflinePlaylistManager

        storageManager = AndroidStorageLocationManager(
            settingsStore = settingsStore,
            volumeProvider = volumeProvider,
            streamCache = lazy { cacheRef },
            offlinePlaylistManager = lazy { offlineRef },
            stopActiveLocalPlayback = { stopPlaybackCalls++ },
            ioDispatcher = Dispatchers.Unconfined,
            fileCopier = { src, tmp ->
                onCopyStarted?.invoke()
                copyGate?.await()
                if (failCopyOnFileName != null && src.name == failCopyOnFileName) {
                    tmp.writeBytes(byteArrayOf(1, 2, 3))
                    throw IOException("Simulated SD write failure")
                }
                src.copyTo(tmp, overwrite = true)
            },
        )
        mgrRef = storageManager

        streamCache = ExoPlayerStreamCache(
            context = RuntimeEnvironment.getApplication(),
            settingsStore = settingsStore,
            databaseProviderOverride = StandaloneDatabaseProvider(RuntimeEnvironment.getApplication()),
            ioDispatcher = Dispatchers.Unconfined,
            cacheDirProvider = mgrRef::currentStreamCacheDir,
            awaitStorageReady = mgrRef::awaitReady,
        )
        cacheRef = streamCache

        val testHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val payload = httpDownloadBytes
                    ?: throw IOException("No mock HTTP audio payload configured")
                httpDownloadCount++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .addHeader("Content-Type", "audio/mpeg")
                    .body(payload.toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            }
            .build()

        audioIo = AndroidOfflineAudioIo(
            baseHttpClient = testHttpClient,
            directoryProvider = mgrRef::currentOfflineAudioDir,
            awaitReady = mgrRef::awaitReady,
        )

        offlineManager = OfflinePlaylistManager(
            offlineDao = offlineDao,
            playlistTrackDao = playlistTrackDao,
            settingsStore = settingsStore,
            audioIo = audioIo,
            sourceProvider = object : OfflineSourceProvider {
                override suspend fun resolveForOffline(
                    track: PlaylistTrack,
                    eligibleResolvers: Set<String>,
                ): List<ResolvedSource> = resolvedSourcesHandler(track, eligibleResolvers)
            },
            hostPaths = HostPlayback.ANDROID,
            getNotPlaying = { emptySet() },
            pluginsProvider = { listOf(subsonicPlugin) },
            streamUrlFetcher = { resolverId, trackJson -> streamUrlHandler(resolverId, trackJson) },
            scope = managerScope,
            isUnmeteredNetwork = isUnmeteredFlow,
        )
        offlineRef = offlineManager
    }

    @After
    fun tearDown() {
        if (::streamCache.isInitialized) streamCache.releaseForTests()
        if (::storageManager.isInitialized) storageManager.closeForTests()
        if (::managerScope.isInitialized) managerScope.cancel()
        if (::driver.isInitialized) driver.close()
        if (::tempRoot.isInitialized) tempRoot.deleteRecursively()
    }

    private fun writeSpan(cache: SimpleCache, key: String, bytes: ByteArray) {
        val lockSpan = cache.startReadWrite(key, 0L, bytes.size.toLong())
        val file = cache.startFile(key, 0L, bytes.size.toLong())
        file.writeBytes(bytes)
        cache.commitFile(file, bytes.size.toLong())
        cache.releaseHoleSpan(lockSpan)
    }

    private suspend fun seedDownloadedTrack(
        playlistId: String = "p1",
        title: String = "Track A",
        artist: String = "Artist A",
        fileName: String = "track_a.mp3",
        bytes: ByteArray = ByteArray(16 * 1024) { (it % 127).toByte() },
    ): File {
        PlaylistDao(db).insert(Playlist(id = playlistId, name = "Offline Mix"))
        playlistTrackDao.replaceAll(
            playlistId,
            listOf(PlaylistTrack(playlistId = playlistId, position = 0, trackTitle = title, trackArtist = artist)),
        )
        offlineDao.setPlaylistOffline(playlistId, 1000L)
        val dir = AndroidStorageVolumeProvider.ensureDirWithNoMedia(storageManager.currentOfflineAudioDir()!!)
        val f = File(dir, fileName)
        f.writeBytes(bytes)
        offlineDao.upsertTrack(
            OfflineTrackEntry(
                trackKey = OfflineRules.trackKey(title, artist),
                title = title,
                artist = artist,
                resolver = "subsonic",
                pluginTrackId = "s1",
                fileName = fileName,
                mimeType = "audio/mpeg",
                sizeBytes = bytes.size.toLong(),
                status = OfflineTrackStatus.DOWNLOADED,
                updatedAt = 1000L,
            ),
        )
        return f
    }

    @Test
    fun `switching to SD card moves downloads clears stream cache and updates URIs`() = runBlocking {
        val payload = ByteArray(24 * 1024) { (it * 7 % 251).toByte() }
        val oldOfflineFile = seedDownloadedTrack(fileName = "abc123.flac", bytes = payload)

        // Populate stream cache on internal storage.
        settingsStore.setStreamCacheEnabled(true)
        val internalCache = streamCache.getOrCreateCache()!!
        writeSpan(internalCache, "subsonic:https://server/rest/stream?id=1", ByteArray(8 * 1024) { 42 })
        assertTrue(streamCache.cacheUsageBytes.value > 0L)

        // Pre-flight check.
        val decision = storageManager.evaluateSwitch(StorageLocation.SD_CARD)
        assertTrue(decision is StorageSwitchDecision.Ready)
        decision as StorageSwitchDecision.Ready
        assertEquals(payload.size.toLong(), decision.bytesToMove)
        assertEquals(1, decision.filesToMove)
        assertTrue(decision.willClearStreamCache)
        assertTrue(decision.sourceAvailable)

        // Perform migration.
        val result = storageManager.switchLocation(StorageLocation.SD_CARD)
        assertTrue(result is StorageMigrationState.Completed)
        result as StorageMigrationState.Completed
        assertEquals(StorageLocation.SD_CARD, result.target)
        assertEquals(1, result.filesMoved)
        assertTrue(stopPlaybackCalls >= 1)

        // Setting persisted and active location updated.
        assertEquals(StorageLocation.SD_CARD, settingsStore.getStorageLocation())
        assertEquals(StorageLocation.SD_CARD, storageManager.selectedLocation.value)

        // Old offline file removed; new file exists on SD card with identical bytes + .nomedia.
        assertFalse(oldOfflineFile.exists())
        val sdOfflineDir = volumeProvider.sdCardVolume()!!.offlineAudioDir
        val newOfflineFile = File(sdOfflineDir, "abc123.flac")
        assertTrue(newOfflineFile.isFile)
        assertArrayEquals(payload, newOfflineFile.readBytes())
        assertTrue(File(sdOfflineDir, ".nomedia").exists())

        // OfflinePlaylistManager resolves downloadedFileFor directly to the new SD card URI.
        val downloaded = offlineManager.downloadedFileFor("Track A", "Artist A")
        assertNotNull(downloaded)
        assertTrue(downloaded!!.fileUri.contains(sdRoot.name))
        assertTrue(downloaded.fileUri.endsWith("/abc123.flac"))

        // Old stream cache dir cleared and new SimpleCache opens on SD card.
        val oldCacheDir = volumeProvider.internalVolume().streamCacheDir
        assertFalse(oldCacheDir.exists())
        assertEquals(0L, streamCache.cacheUsageBytes.value)

        val sdCache = streamCache.getOrCreateCache()!!
        writeSpan(sdCache, "subsonic:https://server/rest/stream?id=2", ByteArray(4 * 1024) { 9 })
        val sdCacheDir = volumeProvider.sdCardVolume()!!.streamCacheDir
        assertTrue(sdCacheDir.exists())
        assertTrue(streamCache.cacheUsageBytes.value >= 4 * 1024L)
        assertFalse(oldCacheDir.exists())
    }

    @Test
    fun `switching rejects insufficient space and keeps existing files intact`() = runBlocking {
        val oldFile = seedDownloadedTrack(bytes = ByteArray(1024 * 1024) { 1 })
        volumeProvider.sdFreeBytes = 1024 * 1024L + StorageLocationRules.SAFETY_MARGIN_BYTES - 1024L

        val decision = storageManager.evaluateSwitch(StorageLocation.SD_CARD)
        assertTrue(decision is StorageSwitchDecision.InsufficientSpace)

        val result = storageManager.switchLocation(StorageLocation.SD_CARD)
        assertTrue(result is StorageMigrationState.Failed)
        assertEquals(StorageMigrationError.INSUFFICIENT_SPACE, (result as StorageMigrationState.Failed).reason)

        assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())
        assertTrue(oldFile.exists())
        assertEquals(0, stopPlaybackCalls)
    }

    @Test
    fun `mid-copy IO failure rolls back target files and preserves original storage`() = runBlocking {
        PlaylistDao(db).insert(Playlist(id = "p_fail", name = "Rollback Mix"))
        playlistTrackDao.replaceAll(
            "p_fail",
            listOf(
                PlaylistTrack(playlistId = "p_fail", position = 0, trackTitle = "First", trackArtist = "Artist"),
                PlaylistTrack(playlistId = "p_fail", position = 1, trackTitle = "Second", trackArtist = "Artist"),
            ),
        )
        offlineDao.setPlaylistOffline("p_fail", 1000L)
        val dir = AndroidStorageVolumeProvider.ensureDirWithNoMedia(storageManager.currentOfflineAudioDir()!!)
        val f1 = File(dir, "01_first.mp3").apply { writeBytes(ByteArray(4096) { 11 }) }
        val f2 = File(dir, "02_second.mp3").apply { writeBytes(ByteArray(4096) { 22 }) }
        offlineDao.upsertTrack(
            OfflineTrackEntry(
                trackKey = OfflineRules.trackKey("First", "Artist"),
                title = "First",
                artist = "Artist",
                resolver = "subsonic",
                fileName = f1.name,
                sizeBytes = f1.length(),
                status = OfflineTrackStatus.DOWNLOADED,
                updatedAt = 1000L,
            ),
        )
        offlineDao.upsertTrack(
            OfflineTrackEntry(
                trackKey = OfflineRules.trackKey("Second", "Artist"),
                title = "Second",
                artist = "Artist",
                resolver = "subsonic",
                fileName = f2.name,
                sizeBytes = f2.length(),
                status = OfflineTrackStatus.DOWNLOADED,
                updatedAt = 1000L,
            ),
        )
        failCopyOnFileName = "02_second.mp3"

        val result = storageManager.switchLocation(StorageLocation.SD_CARD)
        assertTrue(result is StorageMigrationState.Failed)
        assertEquals(StorageMigrationError.IO_ERROR, (result as StorageMigrationState.Failed).reason)

        // Setting stayed INTERNAL, source files intact, partial target files cleaned up.
        assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())
        assertEquals(StorageLocation.INTERNAL, storageManager.selectedLocation.value)
        assertTrue(f1.exists())
        assertTrue(f2.exists())

        val sdOfflineDir = volumeProvider.sdCardVolume()!!.offlineAudioDir
        assertFalse(File(sdOfflineDir, "01_first.mp3").exists())
        assertFalse(File(sdOfflineDir, "02_second.mp3").exists())
        assertFalse(File(sdOfflineDir, "02_second.mp3.part").exists())
    }

    @Test
    fun `unmounted SD card pauses cache and offline without corrupting rows and allows switching back`() = runBlocking {
        seedDownloadedTrack(fileName = "song.mp3")
        settingsStore.setStreamCacheEnabled(true)
        assertTrue(storageManager.switchLocation(StorageLocation.SD_CARD) is StorageMigrationState.Completed)

        // Eject SD card.
        val stopsBeforeEject = stopPlaybackCalls
        volumeProvider.sdCardMounted = false
        storageManager.onExternalMediaStateChanged().join()
        storageManager.refreshVolumes()

        assertTrue(stopPlaybackCalls > stopsBeforeEject)
        assertFalse(storageManager.sdCardVolume.value.available)
        assertFalse(audioIo.isStorageAvailable())
        assertFalse(audioIo.exists("song.mp3"))
        assertNull(offlineManager.downloadedFileFor("Track A", "Artist A"))

        // Stream cache returns null instead of silently writing to internal flash.
        assertNull(streamCache.getOrCreateCache())
        assertFalse(volumeProvider.internalVolume().streamCacheDir.exists())

        // sweepOrphans must NOT wipe DOWNLOADED rows when SD card is missing.
        offlineManager.sweepOrphans()
        val row = offlineDao.getTrack(OfflineRules.trackKey("Track A", "Artist A"))
        assertNotNull(row)
        assertEquals(OfflineTrackStatus.DOWNLOADED, row!!.status)

        // User can switch back to Internal storage even while SD card is missing.
        val backDecision = storageManager.evaluateSwitch(StorageLocation.INTERNAL)
        assertTrue(backDecision is StorageSwitchDecision.Ready)
        assertFalse((backDecision as StorageSwitchDecision.Ready).sourceAvailable)

        val backResult = storageManager.switchLocation(StorageLocation.INTERNAL)
        assertTrue(backResult is StorageMigrationState.Completed)
        assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())
        assertTrue(audioIo.isStorageAvailable())
        assertNotNull(streamCache.getOrCreateCache())
    }

    @Test
    fun `cancelling caller mid-migration still completes cleanly and blocks handles during copy`() = runBlocking {
        // Use a real background IO manager so we can cancel the caller while copy is blocked.
        val bgManager = AndroidStorageLocationManager(
            settingsStore = settingsStore,
            volumeProvider = volumeProvider,
            streamCache = lazy { streamCache },
            offlinePlaylistManager = lazy { offlineManager },
            stopActiveLocalPlayback = { stopPlaybackCalls++ },
            ioDispatcher = Dispatchers.IO,
            fileCopier = { src, tmp ->
                onCopyStarted?.invoke()
                copyGate?.await()
                src.copyTo(tmp, overwrite = true)
            },
        )
        try {
            bgManager.awaitReady()
            seedDownloadedTrack(fileName = "in_flight.mp3")
            settingsStore.setStreamCacheEnabled(true)

            val copyEntered = CompletableDeferred<Unit>()
            val gate = java.util.concurrent.CountDownLatch(1)
            onCopyStarted = { copyEntered.complete(Unit) }
            copyGate = gate

            // Launch from a separate caller coroutine and cancel it while copying is in progress
            // (simulating the user navigating away from Settings mid-migration).
            val callerJob = launch(Dispatchers.Default) {
                bgManager.switchLocation(StorageLocation.SD_CARD)
            }

            withTimeout(5_000L) { copyEntered.await() }

            // While migration is active, playback queries must not open files or SimpleCache.
            assertTrue(bgManager.migrationState.value is StorageMigrationState.Migrating)
            assertNull(offlineManager.downloadedFileFor("Track A", "Artist A"))
            assertNull(streamCache.getOrCreateCache())

            // Cancel the caller coroutine; migration must continue on app-scoped manager scope.
            callerJob.cancel()
            callerJob.join()

            gate.countDown()

            val finalState = withTimeout(5_000L) {
                bgManager.migrationState.first {
                    it is StorageMigrationState.Completed || it is StorageMigrationState.Failed
                }
            }
            assertTrue(finalState is StorageMigrationState.Completed)
            assertEquals(StorageLocation.SD_CARD, settingsStore.getStorageLocation())
            assertEquals(StorageLocation.SD_CARD, bgManager.selectedLocation.value)
            assertTrue(File(volumeProvider.sdCardVolume()!!.offlineAudioDir, "in_flight.mp3").isFile)
            assertNotNull(streamCache.getOrCreateCache())
        } finally {
            copyGate?.countDown()
            bgManager.closeForTests()
        }
    }

    @Test
    fun `refreshVolumes before media broadcast does not swallow SD reinsert reconciliation`() = runBlocking {
        seedDownloadedTrack(fileName = "reinsert.mp3")
        settingsStore.setStreamCacheEnabled(true)
        assertTrue(storageManager.switchLocation(StorageLocation.SD_CARD) is StorageMigrationState.Completed)

        // Eject SD card and verify cache is released.
        volumeProvider.sdCardMounted = false
        storageManager.onExternalMediaStateChanged().join()
        assertNull(streamCache.getOrCreateCache())

        // Reinsert SD card: simulate Settings calling refreshVolumes() BEFORE any broadcast arrives.
        volumeProvider.sdCardMounted = true
        storageManager.refreshVolumes()
        storageManager.onExternalMediaStateChanged().join()

        // Cache must be reopened on SD card (not stuck at activeCacheDir == null).
        assertTrue(storageManager.sdCardVolume.value.available)
        assertNotNull(streamCache.getOrCreateCache())
        assertTrue(audioIo.isStorageAvailable())
    }

    @Test
    fun `startSwitchLocation delegates to injected migrationScheduler and completes via executeMigration`() = runBlocking {
        seedDownloadedTrack(fileName = "worker_track.mp3")
        val scheduledTargets = mutableListOf<StorageLocation>()
        val scheduledManager = AndroidStorageLocationManager(
            settingsStore = settingsStore,
            volumeProvider = volumeProvider,
            streamCache = lazy { streamCache },
            offlinePlaylistManager = lazy { offlineManager },
            stopActiveLocalPlayback = { stopPlaybackCalls++ },
            ioDispatcher = Dispatchers.Unconfined,
            migrationScheduler = StorageMigrationScheduler { target -> scheduledTargets += target },
        )
        try {
            scheduledManager.awaitReady()

            scheduledManager.startSwitchLocation(StorageLocation.SD_CARD)
            assertEquals(listOf(StorageLocation.SD_CARD), scheduledTargets)
            // Nothing ran in-process until the worker invokes executeMigration.
            assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())

            val outcome = scheduledManager.executeMigration(StorageLocation.SD_CARD)
            assertTrue(outcome is StorageMigrationState.Completed)
            assertEquals(StorageLocation.SD_CARD, settingsStore.getStorageLocation())
            assertTrue(File(volumeProvider.sdCardVolume()!!.offlineAudioDir, "worker_track.mp3").isFile)
        } finally {
            scheduledManager.closeForTests()
        }
    }

    @Test
    fun `migration cleans leftover part and unreferenced files on target volume`() = runBlocking {
        seedDownloadedTrack(fileName = "current_track.mp3")
        val sdOfflineDir = AndroidStorageVolumeProvider.ensureDirWithNoMedia(
            volumeProvider.sdCardVolume()!!.offlineAudioDir,
        )
        val stalePart = File(sdOfflineDir, "aborted_download.mp3.part").apply { writeBytes(ByteArray(2048) { 5 }) }
        val staleOrphan = File(sdOfflineDir, "stale_deleted_playlist.mp3").apply { writeBytes(ByteArray(4096) { 6 }) }
        val noMedia = File(sdOfflineDir, AndroidStorageVolumeProvider.NO_MEDIA_FILE)
        assertTrue(stalePart.exists())
        assertTrue(staleOrphan.exists())
        assertTrue(noMedia.exists())

        val result = storageManager.switchLocation(StorageLocation.SD_CARD)
        assertTrue(result is StorageMigrationState.Completed)

        // Leftover .part and stale unreferenced files removed; moved file and .nomedia preserved.
        assertFalse(stalePart.exists())
        assertFalse(staleOrphan.exists())
        assertTrue(File(sdOfflineDir, "current_track.mp3").isFile)
        assertTrue(noMedia.exists())
    }

    @Test
    fun `switching from unmounted SD card back to internal re-downloads pinned offline tracks`() = runBlocking {
        val redownloadedBytes = ByteArray(12 * 1024) { ((it * 13) % 251).toByte() }
        httpDownloadBytes = redownloadedBytes
        settingsStore.setActiveResolvers(listOf("subsonic"))
        settingsStore.setResolverOrder(listOf("subsonic"))
        resolvedSourcesHandler = { track, _ ->
            listOf(
                ResolvedSource(
                    url = "subsonic:track:sub_1",
                    resolver = "subsonic",
                    sourceType = "stream",
                    matchedTitle = track.trackTitle,
                    matchedArtist = track.trackArtist,
                    confidence = 1.0,
                    pluginTrackId = "sub_1",
                ),
            )
        }
        streamUrlHandler = { _, _ -> "https://subsonic.test/rest/stream?id=sub_1" }

        seedDownloadedTrack(fileName = "song.mp3")
        assertTrue(storageManager.switchLocation(StorageLocation.SD_CARD) is StorageMigrationState.Completed)

        // Eject SD card so source is unavailable when switching back to Internal.
        volumeProvider.sdCardMounted = false
        storageManager.onExternalMediaStateChanged().join()
        assertFalse(audioIo.isStorageAvailable())

        // Switch back to Internal; OfflinePlaylistManager should automatically re-download.
        val backResult = storageManager.switchLocation(StorageLocation.INTERNAL)
        assertTrue(backResult is StorageMigrationState.Completed)
        assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())

        val key = OfflineRules.trackKey("Track A", "Artist A")
        val redownloaded = withTimeout(5_000L) {
            offlineManager.offlineTracks.first { entries ->
                val entry = entries[key]
                entry != null &&
                    entry.status == OfflineTrackStatus.DOWNLOADED &&
                    entry.sizeBytes == redownloadedBytes.size.toLong()
            }[key]
        }
        assertNotNull(redownloaded)
        assertEquals(1, httpDownloadCount)
        val downloadedFile = offlineManager.downloadedFileFor("Track A", "Artist A")
        assertNotNull(downloadedFile)
        assertTrue(downloadedFile!!.fileUri.contains(internalRoot.name))
        val internalFile = File(volumeProvider.internalVolume().offlineAudioDir, downloadedFile.fileName)
        assertTrue(internalFile.isFile)
        assertArrayEquals(redownloadedBytes, internalFile.readBytes())
    }

    @Test
    fun `switching from unmounted SD card back to internal on metered network resets missing tracks to pending until wifi returns`() = runBlocking {
        val redownloadedBytes = ByteArray(8 * 1024) { ((it * 17) % 251).toByte() }
        httpDownloadBytes = redownloadedBytes
        settingsStore.setActiveResolvers(listOf("subsonic"))
        settingsStore.setResolverOrder(listOf("subsonic"))
        settingsStore.setOfflineWifiOnly(true)
        resolvedSourcesHandler = { track, _ ->
            listOf(
                ResolvedSource(
                    url = "subsonic:track:sub_2",
                    resolver = "subsonic",
                    sourceType = "stream",
                    matchedTitle = track.trackTitle,
                    matchedArtist = track.trackArtist,
                    confidence = 1.0,
                    pluginTrackId = "sub_2",
                ),
            )
        }
        streamUrlHandler = { _, _ -> "https://subsonic.test/rest/stream?id=sub_2" }

        seedDownloadedTrack(fileName = "song_metered.mp3")
        assertTrue(storageManager.switchLocation(StorageLocation.SD_CARD) is StorageMigrationState.Completed)

        // Start observers before dropping to cellular and ejecting SD card.
        offlineManager.start()
        isUnmeteredFlow.value = false
        volumeProvider.sdCardMounted = false
        storageManager.onExternalMediaStateChanged().join()

        // Switch back to Internal while metered: missing file must become PENDING (no download yet).
        val backResult = storageManager.switchLocation(StorageLocation.INTERNAL)
        assertTrue(backResult is StorageMigrationState.Completed)

        val key = OfflineRules.trackKey("Track A", "Artist A")
        val pendingRow = offlineDao.getTrack(key)
        assertNotNull(pendingRow)
        assertEquals(OfflineTrackStatus.PENDING, pendingRow!!.status)
        assertEquals(0, httpDownloadCount)

        // Reconnect to Wi-Fi: pending track automatically downloads to Internal storage.
        isUnmeteredFlow.value = true
        val redownloaded = withTimeout(5_000L) {
            offlineManager.offlineTracks.first { entries ->
                val entry = entries[key]
                entry != null &&
                    entry.status == OfflineTrackStatus.DOWNLOADED &&
                    entry.sizeBytes == redownloadedBytes.size.toLong()
            }[key]
        }
        assertNotNull(redownloaded)
        assertEquals(1, httpDownloadCount)
        assertNotNull(offlineManager.downloadedFileFor("Track A", "Artist A"))
    }

    @Test
    fun `cancelling executeMigration partway keeps completed copies and retry copies only remaining files`() = runBlocking {
        // Seed 3 files on Internal storage (30 KiB each, 90 KiB total).
        val bytes1 = ByteArray(30 * 1024) { ((it + 1) % 127).toByte() }
        val bytes2 = ByteArray(30 * 1024) { ((it + 2) % 127).toByte() }
        val bytes3 = ByteArray(30 * 1024) { ((it + 3) % 127).toByte() }
        val internalDir = AndroidStorageVolumeProvider.ensureDirWithNoMedia(
            storageManager.currentOfflineAudioDir()!!,
        )
        PlaylistDao(db).insert(Playlist(id = "p_resume", name = "Resume Mix"))
        playlistTrackDao.replaceAll(
            "p_resume",
            listOf(
                PlaylistTrack(playlistId = "p_resume", position = 0, trackTitle = "Track 1", trackArtist = "Artist 1"),
                PlaylistTrack(playlistId = "p_resume", position = 1, trackTitle = "Track 2", trackArtist = "Artist 2"),
                PlaylistTrack(playlistId = "p_resume", position = 2, trackTitle = "Track 3", trackArtist = "Artist 3"),
            ),
        )
        offlineDao.setPlaylistOffline("p_resume", 1000L)
        listOf(
            Triple("Track 1", "01_first.mp3", bytes1),
            Triple("Track 2", "02_second.mp3", bytes2),
            Triple("Track 3", "03_third.mp3", bytes3),
        ).forEachIndexed { idx, (title, fileName, content) ->
            File(internalDir, fileName).writeBytes(content)
            offlineDao.upsertTrack(
                OfflineTrackEntry(
                    trackKey = OfflineRules.trackKey(title, "Artist ${idx + 1}"),
                    title = title,
                    artist = "Artist ${idx + 1}",
                    resolver = "subsonic",
                    pluginTrackId = "s_${idx + 1}",
                    fileName = fileName,
                    mimeType = "audio/mpeg",
                    sizeBytes = content.size.toLong(),
                    status = OfflineTrackStatus.DOWNLOADED,
                    updatedAt = 1000L,
                ),
            )
        }

        val attempt1Copied = mutableListOf<String>()
        val attempt2Copied = mutableListOf<String>()
        var cancelOnSecond = true

        val resumableManager = AndroidStorageLocationManager(
            settingsStore = settingsStore,
            volumeProvider = volumeProvider,
            streamCache = lazy { streamCache },
            offlinePlaylistManager = lazy { offlineManager },
            stopActiveLocalPlayback = { stopPlaybackCalls++ },
            ioDispatcher = Dispatchers.Unconfined,
            fileCopier = { src, tmp ->
                if (cancelOnSecond) {
                    attempt1Copied += src.name
                    if (src.name == "02_second.mp3") {
                        // Simulate partial write before WorkManager stops the worker.
                        tmp.writeBytes(ByteArray(1024))
                        throw CancellationException("Simulated WorkManager 10-minute stop")
                    }
                } else {
                    attempt2Copied += src.name
                }
                src.copyTo(tmp, overwrite = true)
            },
        )
        try {
            resumableManager.awaitReady()

            // Attempt 1 copies 01_first.mp3, then gets cancelled mid-copy on 02_second.mp3.
            var caughtCancellation = false
            try {
                resumableManager.executeMigration(StorageLocation.SD_CARD)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
            assertTrue("executeMigration must rethrow CancellationException for WorkManager retry", caughtCancellation)

            val sdDir = volumeProvider.sdCardVolume()!!.offlineAudioDir
            // Completed copy is kept; in-progress `.part` file is deleted; remaining files not copied yet.
            assertTrue("Completed copy must be preserved across cancellation", File(sdDir, "01_first.mp3").isFile)
            assertArrayEquals(bytes1, File(sdDir, "01_first.mp3").readBytes())
            assertFalse("In-progress .part file must be cleaned on cancellation", File(sdDir, "02_second.mp3.part").exists())
            assertFalse(File(sdDir, "02_second.mp3").exists())
            assertFalse(File(sdDir, "03_third.mp3").exists())
            // Source files and persisted location stay intact until all files finish.
            assertEquals(StorageLocation.INTERNAL, settingsStore.getStorageLocation())
            assertEquals(StorageLocation.INTERNAL, resumableManager.selectedLocation.value)
            assertEquals(StorageMigrationState.Idle, resumableManager.migrationState.value)
            assertTrue(File(internalDir, "01_first.mp3").isFile)

            // Even if free space now only covers the remaining 2 files + safety margin
            // (less than all 3 files + safety margin), the retry must succeed instead of
            // double-counting the already-copied 01_first.mp3.
            volumeProvider.sdFreeBytes = bytes2.size.toLong() + bytes3.size.toLong() +
                StorageLocationRules.SAFETY_MARGIN_BYTES + 1024L

            // Attempt 2 completes and copies ONLY the remaining 2 files.
            cancelOnSecond = false
            val retryOutcome = resumableManager.executeMigration(StorageLocation.SD_CARD)
            assertEquals(StorageMigrationState.Completed(StorageLocation.SD_CARD, 3), retryOutcome)
            assertEquals(listOf("01_first.mp3", "02_second.mp3"), attempt1Copied)
            assertEquals(listOf("02_second.mp3", "03_third.mp3"), attempt2Copied)
            assertEquals(StorageLocation.SD_CARD, settingsStore.getStorageLocation())
            assertEquals(StorageLocation.SD_CARD, resumableManager.selectedLocation.value)
            assertArrayEquals(bytes1, File(sdDir, "01_first.mp3").readBytes())
            assertArrayEquals(bytes2, File(sdDir, "02_second.mp3").readBytes())
            assertArrayEquals(bytes3, File(sdDir, "03_third.mp3").readBytes())
            // Post-commit cleanup removed the old source files on Internal.
            assertFalse(File(internalDir, "01_first.mp3").exists())
            assertFalse(File(internalDir, "02_second.mp3").exists())
            assertFalse(File(internalDir, "03_third.mp3").exists())
        } finally {
            resumableManager.closeForTests()
        }
    }

    @Test
    fun `StorageMigrationWorker maps outcomes including Migrating to retry`() {
        assertEquals(
            ListenableWorker.Result.success(),
            StorageMigrationWorker.mapOutcomeToResult(StorageMigrationState.Completed(StorageLocation.SD_CARD, 2)),
        )
        assertEquals(
            ListenableWorker.Result.success(),
            StorageMigrationWorker.mapOutcomeToResult(StorageMigrationState.Idle),
        )
        assertEquals(
            ListenableWorker.Result.retry(),
            StorageMigrationWorker.mapOutcomeToResult(
                StorageMigrationState.Migrating(
                    target = StorageLocation.SD_CARD,
                    filesMoved = 1,
                    totalFiles = 4,
                    bytesMoved = 1024L,
                    totalBytes = 4096L,
                ),
            ),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            StorageMigrationWorker.mapOutcomeToResult(
                StorageMigrationState.Failed(StorageLocation.SD_CARD, StorageMigrationError.IO_ERROR),
            ),
        )
    }

    @Test
    fun `manifest declares FOREGROUND_SERVICE_DATA_SYNC and dataSync SystemForegroundService`() {
        val manifest = File("src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val toolsNs = "http://schemas.android.com/tools"

        val permissions = (0 until doc.getElementsByTagName("uses-permission").length)
            .map { doc.getElementsByTagName("uses-permission").item(it) as Element }
        assertTrue(
            "AndroidManifest.xml must declare FOREGROUND_SERVICE_DATA_SYNC for foreground storage migration",
            permissions.any {
                it.getAttributeNS(androidNs, "name") == "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
            },
        )

        val services = (0 until doc.getElementsByTagName("service").length)
            .map { doc.getElementsByTagName("service").item(it) as Element }
        assertTrue(
            "AndroidManifest.xml must declare WorkManager SystemForegroundService with foregroundServiceType=\"dataSync\"",
            services.any {
                it.getAttributeNS(androidNs, "name") == "androidx.work.impl.foreground.SystemForegroundService" &&
                    it.getAttributeNS(androidNs, "foregroundServiceType") == "dataSync" &&
                    it.getAttributeNS(toolsNs, "node") == "merge"
            },
        )
    }
}
