package com.parachord.shared.offline

import app.cash.sqldelight.db.SqlDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.OfflineDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflinePlaylistManagerTest {

    private object NoSecrets : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private class FakeOfflineAudioIo : OfflineAudioIo {
        private val mutex = Mutex()
        private val files = mutableMapOf<String, ByteArray>()
        private val downloadedUrls = mutableListOf<String>()

        @Volatile var failForUrl: ((String) -> Throwable?)? = null
        @Volatile var beforeDownload: (suspend (String) -> Unit)? = null

        suspend fun plantFile(name: String, bytes: ByteArray) = mutex.withLock {
            files[name] = bytes
        }

        suspend fun hasFile(name: String): Boolean = mutex.withLock {
            files.containsKey(name)
        }

        suspend fun fileCount(): Int = mutex.withLock { files.size }

        suspend fun recordedUrls(): List<String> = mutex.withLock { downloadedUrls.toList() }

        override suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult {
            mutex.withLock { downloadedUrls += url }
            beforeDownload?.invoke(url)
            failForUrl?.invoke(url)?.let { throw it }
            val fileName = "$fileNameBase.mp3"
            val bytes = "audio:$url".encodeToByteArray()
            mutex.withLock { files[fileName] = bytes }
            return OfflineDownloadResult(fileName = fileName, sizeBytes = bytes.size.toLong(), mimeType = "audio/mpeg")
        }

        override suspend fun exists(fileName: String): Boolean = mutex.withLock {
            files[fileName]?.isNotEmpty() == true
        }

        override suspend fun fileSize(fileName: String): Long = mutex.withLock {
            files[fileName]?.size?.toLong() ?: 0L
        }

        override fun fileUri(fileName: String): String = "file:///fake-offline/$fileName"

        override suspend fun deleteFile(fileName: String) {
            mutex.withLock { files.remove(fileName) }
        }

        override suspend fun listFiles(): List<String> = mutex.withLock {
            files.keys.toList()
        }

        override suspend fun clearAll() {
            mutex.withLock { files.clear() }
        }
    }

    private lateinit var driver: SqlDriver
    private lateinit var db: ParachordDb
    private lateinit var offlineDao: OfflineDao
    private lateinit var playlistDao: PlaylistDao
    private lateinit var playlistTrackDao: PlaylistTrackDao
    private lateinit var settingsStore: SettingsStore
    private lateinit var audioIo: FakeOfflineAudioIo
    private lateinit var isUnmetered: MutableStateFlow<Boolean>
    private lateinit var scope: CoroutineScope

    private val sourcesByTrack = mutableMapOf<String, List<ResolvedSource>>()
    private val streamUrls = mutableMapOf<String, String?>()

    @Volatile private var sourceProviderError: (() -> Throwable?)? = null
    @Volatile private var pluginsProviderError: (() -> Throwable?)? = null

    private val subsonicPlugin = PluginManager.PluginInfo(
        id = "subsonic",
        name = "Subsonic",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "stream" to true, "html5Stream" to true, "offline" to true),
        hasStreamUrl = true,
    )
    private val spotifyPlugin = PluginManager.PluginInfo(
        id = "spotify",
        name = "Spotify",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "stream" to true),
    )
    private val localPlugin = PluginManager.PluginInfo(
        id = "localfiles",
        name = "Local Files",
        version = "1.0.0",
        capabilities = mapOf("resolve" to true, "local" to true, "stream" to true),
    )

    private lateinit var manager: OfflinePlaylistManager

    @BeforeTest
    fun setup() {
        driver = createOfflineTestSqlDriver()
        db = ParachordDb(driver)
        offlineDao = OfflineDao(db)
        playlistDao = PlaylistDao(db)
        playlistTrackDao = PlaylistTrackDao(db)
        settingsStore = SettingsStore(NoSecrets, KvStore(MapSettings()))
        audioIo = FakeOfflineAudioIo()
        isUnmetered = MutableStateFlow(true)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        manager = OfflinePlaylistManager(
            offlineDao = offlineDao,
            playlistTrackDao = playlistTrackDao,
            settingsStore = settingsStore,
            audioIo = audioIo,
            sourceProvider = object : OfflineSourceProvider {
                override suspend fun resolveForOffline(
                    track: PlaylistTrack,
                    eligibleResolvers: Set<String>,
                ): List<ResolvedSource> {
                    sourceProviderError?.invoke()?.let { throw it }
                    return sourcesByTrack[OfflineRules.trackKey(track.trackTitle, track.trackArtist)].orEmpty()
                }
            },
            hostPaths = HostPlayback.ANDROID,
            getNotPlaying = { settingsStore.getPlaybackOffResolvers() },
            pluginsProvider = {
                pluginsProviderError?.invoke()?.let { throw it }
                listOf(spotifyPlugin, subsonicPlugin, localPlugin)
            },
            streamUrlFetcher = { resolverId, trackJson ->
                val id = Regex("\"id\":\"([^\"]+)\"").find(trackJson)?.groupValues?.get(1) ?: ""
                streamUrls["$resolverId:$id"]
            },
            scope = scope,
            nowMs = { 1_000L },
            isUnmeteredNetwork = isUnmetered,
        )
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        driver.close()
    }

    private suspend fun insertPlaylist(id: String, tracks: List<Pair<String, String>>) {
        playlistDao.insert(Playlist(id = id, name = "Playlist $id", trackCount = tracks.size))
        playlistTrackDao.replaceAll(
            id,
            tracks.mapIndexed { idx, (title, artist) ->
                PlaylistTrack(
                    playlistId = id,
                    position = idx,
                    trackTitle = title,
                    trackArtist = artist,
                )
            },
        )
    }

    private suspend fun awaitIdle(playlistId: String) {
        withTimeout(5_000L) {
            while (manager.getPlaylistProgress(playlistId).isSyncing) {
                delay(20L)
            }
        }
    }

    @Test
    fun `downloads eligible tracks in playback priority order and marks localfiles without downloading`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("spotify", "localfiles", "subsonic"))
            settingsStore.setActiveResolvers(listOf("spotify", "localfiles", "subsonic"))

            insertPlaylist("p1", listOf("Track A" to "Artist", "Track B" to "Artist", "Track C" to "Artist"))

            // Track A: Spotify (#1, not offline) + Subsonic (#3, offline) -> downloads from Subsonic
            sourcesByTrack[OfflineRules.trackKey("Track A", "Artist")] = listOf(
                ResolvedSource(url = "spotify:track:spA", sourceType = "stream", resolver = "spotify", confidence = 0.99, spotifyId = "spA"),
                ResolvedSource(url = "subsonic:track:subA", sourceType = "stream", resolver = "subsonic", confidence = 0.90, pluginTrackId = "subA"),
            )
            streamUrls["subsonic:subA"] = "https://sub.example/rest/stream?id=subA"

            // Track B: LocalFiles (#2) + Subsonic (#3) -> LOCAL, no duplicate download
            sourcesByTrack[OfflineRules.trackKey("Track B", "Artist")] = listOf(
                ResolvedSource(url = "file:///local/b.flac", sourceType = "local", resolver = "localfiles", confidence = 0.90),
                ResolvedSource(url = "subsonic:track:subB", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "subB"),
            )
            streamUrls["subsonic:subB"] = "https://sub.example/rest/stream?id=subB"

            // Track C: Spotify only -> UNAVAILABLE
            sourcesByTrack[OfflineRules.trackKey("Track C", "Artist")] = listOf(
                ResolvedSource(url = "spotify:track:spC", sourceType = "stream", resolver = "spotify", confidence = 0.99, spotifyId = "spC"),
            )

            manager.setPlaylistOffline("p1", true)
            awaitIdle("p1")

            val progress = manager.getPlaylistProgress("p1")
            assertTrue(progress.enabled)
            assertEquals(3, progress.totalTracks)
            assertEquals(1, progress.downloadedTracks)
            assertEquals(1, progress.localTracks)
            assertEquals(1, progress.unavailableTracks)
            assertEquals(0, progress.failedTracks)
            assertEquals(listOf("https://sub.example/rest/stream?id=subA"), audioIo.recordedUrls())

            val downloadedA = manager.downloadedFileFor("Track A", "Artist")
            assertNotNull(downloadedA)
            assertEquals("subsonic", downloadedA.resolver)
            assertNull(manager.downloadedFileFor("Track B", "Artist"))

            // Verify missing file on disk causes downloadedFileFor to return null
            audioIo.deleteFile(downloadedA.fileName)
            assertNull(manager.downloadedFileFor("Track A", "Artist"))
        }
    }

    @Test
    fun `deduplicates shared tracks across offline playlists and prunes only unreferenced files`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))

            insertPlaylist("p1", listOf("Shared" to "Band", "OnlyOne" to "Band"))
            insertPlaylist("p2", listOf("Shared" to "Band", "OnlyTwo" to "Band"))

            sourcesByTrack[OfflineRules.trackKey("Shared", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:shared", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "shared"),
            )
            sourcesByTrack[OfflineRules.trackKey("OnlyOne", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:one", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "one"),
            )
            sourcesByTrack[OfflineRules.trackKey("OnlyTwo", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:two", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "two"),
            )
            streamUrls["subsonic:shared"] = "https://sub.example/stream/shared"
            streamUrls["subsonic:one"] = "https://sub.example/stream/one"
            streamUrls["subsonic:two"] = "https://sub.example/stream/two"

            manager.setPlaylistOffline("p1", true)
            awaitIdle("p1")
            manager.setPlaylistOffline("p2", true)
            awaitIdle("p2")

            // Shared track was downloaded only once across both playlists
            assertEquals(1, audioIo.recordedUrls().count { it == "https://sub.example/stream/shared" })
            assertEquals(3, audioIo.fileCount())

            // Unmarking p1 deletes OnlyOne but preserves Shared and OnlyTwo
            manager.setPlaylistOffline("p1", false)
            assertNull(manager.downloadedFileFor("OnlyOne", "Band"))
            assertNotNull(manager.downloadedFileFor("Shared", "Band"))
            assertNotNull(manager.downloadedFileFor("OnlyTwo", "Band"))
            assertEquals(2, audioIo.fileCount())

            // Unmarking p2 now deletes Shared and OnlyTwo as well
            manager.setPlaylistOffline("p2", false)
            assertNull(manager.downloadedFileFor("Shared", "Band"))
            assertNull(manager.downloadedFileFor("OnlyTwo", "Band"))
            assertEquals(0, audioIo.fileCount())
        }
    }

    @Test
    fun `auto syncs edits on offline playlists retries failures sweeps orphans and clears all`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))
            manager.start()

            // Plant a stray orphan file on disk before sweeping
            audioIo.plantFile("stray_orphan.mp3", byteArrayOf(1, 2, 3))
            manager.sweepOrphans()
            assertFalse(audioIo.hasFile("stray_orphan.mp3"))

            insertPlaylist("p1", listOf("RetrySong" to "Band"))
            sourcesByTrack[OfflineRules.trackKey("RetrySong", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:r1", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "r1"),
            )
            streamUrls["subsonic:r1"] = "https://sub.example/stream/r1"
            audioIo.failForUrl = { IllegalStateException("temporary error") }

            manager.setPlaylistOffline("p1", true)
            awaitIdle("p1")
            assertEquals(1, manager.getPlaylistProgress("p1").failedTracks)

            // Retry after server recovers
            audioIo.failForUrl = null
            manager.retryPlaylist("p1")
            awaitIdle("p1")
            assertEquals(1, manager.getPlaylistProgress("p1").downloadedTracks)
            assertEquals(0, manager.getPlaylistProgress("p1").failedTracks)

            // Check pickPlayback honors General Settings toggle
            settingsStore.setPreferDownloadedOverPriority(true)
            assertTrue(
                manager.pickPlayback("RetrySong", "Band", topRankedResolver = "spotify", online = true, isManualSwitch = false)
                    is OfflinePlaybackDecision.UseDownloaded,
            )
            settingsStore.setPreferDownloadedOverPriority(false)
            assertEquals(
                OfflinePlaybackDecision.UseNormal,
                manager.pickPlayback("RetrySong", "Band", topRankedResolver = "spotify", online = true, isManualSwitch = false),
            )
            assertTrue(
                manager.pickPlayback("RetrySong", "Band", topRankedResolver = "subsonic", online = true, isManualSwitch = false)
                    is OfflinePlaybackDecision.UseDownloaded,
            )

            // Replacing playlist tracks removes old track and prunes its file automatically
            playlistTrackDao.replaceAll("p1", emptyList())
            withTimeout(3_000L) {
                while (audioIo.fileCount() > 0) {
                    delay(20L)
                }
            }
            assertEquals(0, audioIo.fileCount())

            // Re-add track, download, then clearAllDownloads wipes everything
            playlistTrackDao.replaceAll(
                "p1",
                listOf(PlaylistTrack(playlistId = "p1", position = 0, trackTitle = "RetrySong", trackArtist = "Band")),
            )
            withTimeout(5_000L) {
                while (manager.getPlaylistProgress("p1").downloadedTracks != 1) {
                    delay(20L)
                }
            }
            manager.clearAllDownloads()
            assertEquals(0, audioIo.fileCount())
            assertTrue(offlineDao.getOfflinePlaylistIds().isEmpty())
            assertTrue(offlineDao.getAllTracks().isEmpty())
        }
    }

    @Test
    fun `unmarking and clearAllDownloads during in-flight downloads leave no zombie rows or files`() = runTest {
        withContext(Dispatchers.Default) {
            playlistDao.insert(Playlist(id = "p1", name = "In-Flight"))
            playlistTrackDao.replaceAll(
                "p1",
                listOf(PlaylistTrack(playlistId = "p1", position = 0, trackTitle = "SlowTrack", trackArtist = "Artist")),
            )
            sourcesByTrack[OfflineRules.trackKey("SlowTrack", "Artist")] = listOf(
                ResolvedSource(
                    url = "subsonic:track:slow1",
                    sourceType = "stream",
                    resolver = "subsonic",
                    confidence = 0.95,
                    pluginTrackId = "slow1",
                ),
            )
            streamUrls["subsonic:slow1"] = "https://music.example.com/rest/stream?id=slow1"

            val downloadStarted = CompletableDeferred<Unit>()
            val releaseDownload = CompletableDeferred<Unit>()
            audioIo.beforeDownload = {
                downloadStarted.complete(Unit)
                // Simulate a blocked I/O call throwing a non-cancellation exception on abort
                try {
                    releaseDownload.await()
                } catch (_: CancellationException) {
                    throw IllegalStateException("Socket closed on abort")
                }
            }

            manager.setPlaylistOffline("p1", true)
            withTimeout(3_000L) { downloadStarted.await() }

            // Unmarking while in-flight cancels the job and must NOT allow the error
            // handler to re-insert a FAILED row after pruneUnreferencedTracks().
            manager.setPlaylistOffline("p1", false)
            releaseDownload.complete(Unit)
            delay(100L)
            assertTrue(offlineDao.getAllTracks().isEmpty())
            assertEquals(0, audioIo.fileCount())

            // Repeat with clearAllDownloads() during an in-flight download that succeeds right at cancel.
            val started2 = CompletableDeferred<Unit>()
            val release2 = CompletableDeferred<Unit>()
            audioIo.beforeDownload = {
                started2.complete(Unit)
                try {
                    release2.await()
                } catch (_: CancellationException) {
                    // Simulate a download that already finished writing right before cancellation
                }
            }
            manager.setPlaylistOffline("p1", true)
            withTimeout(3_000L) { started2.await() }
            manager.clearAllDownloads()
            release2.complete(Unit)
            assertTrue(offlineDao.getOfflinePlaylistIds().isEmpty())
            assertTrue(offlineDao.getAllTracks().isEmpty())
            assertEquals(0, audioIo.fileCount())
        }
    }

    @Test
    fun `wifi only blocks downloads on metered network pauses in-flight and resumes when unblocked`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))
            isUnmetered.value = false
            manager.start()

            insertPlaylist("p1", listOf("CellularTrack" to "Band"))
            sourcesByTrack[OfflineRules.trackKey("CellularTrack", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:c1", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "c1"),
            )
            streamUrls["subsonic:c1"] = "https://sub.example/stream/c1"

            // Default offlineWifiOnly is true -> blocked on metered network
            manager.setPlaylistOffline("p1", true)
            delay(100L)
            val waiting = manager.getPlaylistProgress("p1")
            assertTrue(waiting.enabled)
            assertTrue(waiting.waitingForWifi)
            assertFalse(waiting.isSyncing)
            assertEquals(1, waiting.downloadingTracks)
            assertTrue(audioIo.recordedUrls().isEmpty())

            // Switching to unmetered Wi-Fi automatically resumes and completes the download
            isUnmetered.value = true
            withTimeout(5_000L) {
                while (manager.getPlaylistProgress("p1").downloadedTracks != 1) {
                    delay(20L)
                }
            }
            val done = manager.getPlaylistProgress("p1")
            assertFalse(done.waitingForWifi)
            assertEquals(1, done.downloadedTracks)

            // Add a second track that blocks mid-download, then switch to metered -> pauses to PENDING
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            audioIo.beforeDownload = { url ->
                if (url.endsWith("/c2")) {
                    started.complete(Unit)
                    release.await()
                }
            }
            sourcesByTrack[OfflineRules.trackKey("SecondTrack", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:c2", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "c2"),
            )
            streamUrls["subsonic:c2"] = "https://sub.example/stream/c2"
            playlistTrackDao.replaceAll(
                "p1",
                listOf(
                    PlaylistTrack(playlistId = "p1", position = 0, trackTitle = "CellularTrack", trackArtist = "Band"),
                    PlaylistTrack(playlistId = "p1", position = 1, trackTitle = "SecondTrack", trackArtist = "Band"),
                ),
            )
            withTimeout(3_000L) { started.await() }

            // Drop to metered network -> in-flight job is cancelled and marked waitingForWifi
            isUnmetered.value = false
            withTimeout(3_000L) {
                while (!manager.getPlaylistProgress("p1").waitingForWifi) {
                    delay(20L)
                }
            }
            assertFalse(manager.getPlaylistProgress("p1").isSyncing)

            // Turning Wi-Fi-only OFF resumes immediately even while still on metered network
            audioIo.beforeDownload = null
            release.complete(Unit)
            settingsStore.setOfflineWifiOnly(false)
            withTimeout(5_000L) {
                while (manager.getPlaylistProgress("p1").downloadedTracks != 2) {
                    delay(20L)
                }
            }
            assertFalse(manager.getPlaylistProgress("p1").waitingForWifi)
            assertEquals(2, manager.getPlaylistProgress("p1").downloadedTracks)
        }
    }

    @Test
    fun `socket error on wifi drop reverts track to pending and auto resumes on wifi`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))
            settingsStore.setOfflineWifiOnly(true)
            isUnmetered.value = true
            manager.start()

            insertPlaylist("p1", listOf("DropTrack" to "Band"))
            sourcesByTrack[OfflineRules.trackKey("DropTrack", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:d1", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "d1"),
            )
            streamUrls["subsonic:d1"] = "https://sub.example/stream/d1"

            // Case 1: Socket fails with a non-cancellation exception right as network flips to metered
            val started = CompletableDeferred<Unit>()
            val failSocket = CompletableDeferred<Unit>()
            audioIo.beforeDownload = {
                started.complete(Unit)
                try {
                    failSocket.await()
                } catch (_: CancellationException) {
                    throw IllegalStateException("Socket closed on Wi-Fi drop")
                }
                throw IllegalStateException("Socket closed on Wi-Fi drop")
            }

            manager.setPlaylistOffline("p1", true)
            withTimeout(3_000L) { started.await() }

            isUnmetered.value = false
            failSocket.complete(Unit)
            withTimeout(3_000L) {
                while (offlineDao.getTrack(OfflineRules.trackKey("DropTrack", "Band"))?.status != OfflineTrackStatus.PENDING) {
                    delay(20L)
                }
            }
            val waiting = manager.getPlaylistProgress("p1")
            assertEquals(0, waiting.failedTracks)
            assertTrue(waiting.waitingForWifi)

            // When Wi-Fi returns, the track auto-resumes without manual retry
            audioIo.beforeDownload = null
            isUnmetered.value = true
            withTimeout(5_000L) {
                while (manager.getPlaylistProgress("p1").downloadedTracks != 1) {
                    delay(20L)
                }
            }
            assertEquals(0, manager.getPlaylistProgress("p1").failedTracks)
            assertEquals(1, manager.getPlaylistProgress("p1").downloadedTracks)
        }
    }

    @Test
    fun `unexpected sourceProvider and pluginsProvider exceptions mark track failed without escaping`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))
            insertPlaylist("p1", listOf("BoomSong" to "Band"))
            sourceProviderError = { IllegalStateException("resolver exploded") }

            manager.setPlaylistOffline("p1", true)
            awaitIdle("p1")

            assertEquals(1, manager.getPlaylistProgress("p1").failedTracks)
            val row1 = offlineDao.getTrack(OfflineRules.trackKey("BoomSong", "Band"))
            assertNotNull(row1)
            assertEquals(OfflineTrackStatus.FAILED, row1.status)
            assertEquals("Could not find track source", row1.errorMessage)

            // Also cover an unexpected exception outside inner try/catch (pluginsProvider)
            sourceProviderError = null
            pluginsProviderError = { IllegalStateException("plugin bridge exploded") }
            manager.retryPlaylist("p1")
            awaitIdle("p1")

            assertEquals(1, manager.getPlaylistProgress("p1").failedTracks)
            val row2 = offlineDao.getTrack(OfflineRules.trackKey("BoomSong", "Band"))
            assertNotNull(row2)
            assertEquals(OfflineTrackStatus.FAILED, row2.status)
            assertEquals("Download failed", row2.errorMessage)
        }
    }

    @Test
    fun `deleting a playlist clears offline membership and prunes unreferenced files`() = runTest {
        withContext(Dispatchers.Default) {
            settingsStore.setResolverOrder(listOf("subsonic"))
            settingsStore.setActiveResolvers(listOf("subsonic"))
            manager.start()

            insertPlaylist("p1", listOf("GoneSong" to "Band"))
            sourcesByTrack[OfflineRules.trackKey("GoneSong", "Band")] = listOf(
                ResolvedSource(url = "subsonic:track:g1", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "g1"),
            )
            streamUrls["subsonic:g1"] = "https://sub.example/stream/g1"

            manager.setPlaylistOffline("p1", true)
            awaitIdle("p1")
            assertEquals(1, audioIo.fileCount())

            // Delete playlist directly via PlaylistDao (mirroring Sync / DJ chat / XSPF / UI delete)
            val playlist = playlistDao.getById("p1")
            assertNotNull(playlist)
            playlistDao.delete(playlist)

            assertTrue(offlineDao.getOfflinePlaylistIds().isEmpty())
            withTimeout(3_000L) {
                while (audioIo.fileCount() > 0 || offlineDao.getAllTracks().isNotEmpty()) {
                    delay(20L)
                }
            }
            assertEquals(0, audioIo.fileCount())
            assertTrue(offlineDao.getAllTracks().isEmpty())
        }
    }
}
