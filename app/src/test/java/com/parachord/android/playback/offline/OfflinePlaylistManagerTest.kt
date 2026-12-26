package com.parachord.android.playback.offline

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.OfflineDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.offline.OfflineAudioIo
import com.parachord.shared.offline.OfflineDownloadResult
import com.parachord.shared.offline.OfflinePlaybackDecision
import com.parachord.shared.offline.OfflinePlaylistManager
import com.parachord.shared.offline.OfflineRules
import com.parachord.shared.offline.OfflineSourceProvider
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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
        val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val downloadedUrls = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var failForUrl: ((String) -> Throwable?)? = null
        @Volatile var beforeDownload: (suspend (String) -> Unit)? = null

        override suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult {
            downloadedUrls += url
            beforeDownload?.invoke(url)
            failForUrl?.invoke(url)?.let { throw it }
            val fileName = "$fileNameBase.mp3"
            val bytes = "audio:$url".encodeToByteArray()
            files[fileName] = bytes
            return OfflineDownloadResult(fileName = fileName, sizeBytes = bytes.size.toLong(), mimeType = "audio/mpeg")
        }

        override suspend fun exists(fileName: String): Boolean = files[fileName]?.isNotEmpty() == true
        override suspend fun fileSize(fileName: String): Long = files[fileName]?.size?.toLong() ?: 0L
        override fun fileUri(fileName: String): String = "file:///fake-offline/$fileName"
        override suspend fun deleteFile(fileName: String) { files.remove(fileName) }
        override suspend fun listFiles(): List<String> = files.keys.toList()
        override suspend fun clearAll() { files.clear() }
    }

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var db: ParachordDb
    private lateinit var offlineDao: OfflineDao
    private lateinit var playlistTrackDao: PlaylistTrackDao
    private lateinit var settingsStore: SettingsStore
    private lateinit var audioIo: FakeOfflineAudioIo
    private lateinit var scope: CoroutineScope

    private val sourcesByTrack = mutableMapOf<String, List<ResolvedSource>>()
    private val streamUrls = mutableMapOf<String, String?>()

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

    @Before
    fun setup() {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        db = ParachordDb(driver)
        offlineDao = OfflineDao(db)
        playlistTrackDao = PlaylistTrackDao(db)
        settingsStore = SettingsStore(NoSecrets, KvStore(MapSettings()))
        audioIo = FakeOfflineAudioIo()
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
                ): List<ResolvedSource> = sourcesByTrack[OfflineRules.trackKey(track.trackTitle, track.trackArtist)].orEmpty()
            },
            hostPaths = HostPlayback.ANDROID,
            getNotPlaying = { settingsStore.getPlaybackOffResolvers() },
            pluginsProvider = { listOf(spotifyPlugin, subsonicPlugin, localPlugin) },
            streamUrlFetcher = { resolverId, trackJson ->
                val id = Regex("\"id\":\"([^\"]+)\"").find(trackJson)?.groupValues?.get(1) ?: ""
                streamUrls["$resolverId:$id"]
            },
            scope = scope,
            nowMs = { 1_000L },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        driver.close()
    }

    private suspend fun insertPlaylist(id: String, tracks: List<Pair<String, String>>) {
        PlaylistDao(db).insert(Playlist(id = id, name = "Playlist $id", trackCount = tracks.size))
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
    fun `downloads eligible tracks in playback priority order and marks localfiles without downloading`() = runBlocking {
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
        assertEquals(listOf("https://sub.example/rest/stream?id=subA"), audioIo.downloadedUrls)

        val downloadedA = manager.downloadedFileFor("Track A", "Artist")
        assertNotNull(downloadedA)
        assertEquals("subsonic", downloadedA!!.resolver)
        assertNull(manager.downloadedFileFor("Track B", "Artist"))

        // Verify missing file on disk causes downloadedFileFor to return null
        audioIo.deleteFile(downloadedA.fileName)
        assertNull(manager.downloadedFileFor("Track A", "Artist"))
    }

    @Test
    fun `deduplicates shared tracks across offline playlists and prunes only unreferenced files`() = runBlocking {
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
        assertEquals(1, audioIo.downloadedUrls.count { it == "https://sub.example/stream/shared" })
        assertEquals(3, audioIo.files.size)

        // Unmarking p1 deletes OnlyOne but preserves Shared and OnlyTwo
        manager.setPlaylistOffline("p1", false)
        assertNull(manager.downloadedFileFor("OnlyOne", "Band"))
        assertNotNull(manager.downloadedFileFor("Shared", "Band"))
        assertNotNull(manager.downloadedFileFor("OnlyTwo", "Band"))
        assertEquals(2, audioIo.files.size)

        // Unmarking p2 now deletes Shared and OnlyTwo as well
        manager.setPlaylistOffline("p2", false)
        assertNull(manager.downloadedFileFor("Shared", "Band"))
        assertNull(manager.downloadedFileFor("OnlyTwo", "Band"))
        assertTrue(audioIo.files.isEmpty())
    }

    @Test
    fun `auto syncs edits on offline playlists retries failures sweeps orphans and clears all`() = runBlocking {
        settingsStore.setResolverOrder(listOf("subsonic"))
        settingsStore.setActiveResolvers(listOf("subsonic"))
        manager.start()

        // Plant a stray orphan file on disk before sweeping
        audioIo.files["stray_orphan.mp3"] = byteArrayOf(1, 2, 3)
        manager.sweepOrphans()
        assertFalse(audioIo.files.containsKey("stray_orphan.mp3"))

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
            while (audioIo.files.isNotEmpty()) {
                delay(20L)
            }
        }
        assertTrue(audioIo.files.isEmpty())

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
        assertTrue(audioIo.files.isEmpty())
        assertTrue(offlineDao.getOfflinePlaylistIds().isEmpty())
        assertTrue(offlineDao.getAllTracks().isEmpty())
    }

    @Test
    fun `unmarking and clearAllDownloads during in-flight downloads leave no zombie rows or files`() = runBlocking {
        PlaylistDao(db).insert(Playlist(id = "p1", name = "In-Flight"))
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
            // Ignore cancellation here to simulate a blocked I/O call throwing IOException on abort
            try {
                releaseDownload.await()
            } catch (_: kotlinx.coroutines.CancellationException) {
                throw java.io.IOException("Socket closed on abort")
            }
        }

        manager.setPlaylistOffline("p1", true)
        withTimeout(3_000L) { downloadStarted.await() }

        // Unmarking while in-flight cancels the job and must NOT allow the IOException
        // handler to re-insert a FAILED row after pruneUnreferencedTracks().
        manager.setPlaylistOffline("p1", false)
        releaseDownload.complete(Unit)
        delay(100L)
        assertTrue(offlineDao.getAllTracks().isEmpty())
        assertTrue(audioIo.files.isEmpty())

        // Repeat with clearAllDownloads() during an in-flight download that succeeds right at cancel.
        val started2 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()
        audioIo.beforeDownload = {
            started2.complete(Unit)
            try {
                release2.await()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Simulate a download that already finished writing right before cancellation
            }
        }
        manager.setPlaylistOffline("p1", true)
        withTimeout(3_000L) { started2.await() }
        manager.clearAllDownloads()
        release2.complete(Unit)
        assertTrue(offlineDao.getOfflinePlaylistIds().isEmpty())
        assertTrue(offlineDao.getAllTracks().isEmpty())
        assertTrue(audioIo.files.isEmpty())
    }
}
