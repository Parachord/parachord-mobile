package com.parachord.shared.offline

import com.parachord.shared.db.dao.OfflineDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.playback.PluginStreamUrl
import com.parachord.shared.playback.pluginStreamTrackJson
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.settings.SettingsStore
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Shared KMP coordinator for generic offline playlists across Android and iOS.
 *
 * Responsibilities:
 * - Mark / unmark saved playlists as "Available offline"
 * - Resolve playlist tracks and pick the highest-priority offline-capable
 *   source using the user's normal playback priority order (`resolver_order`),
 *   filtered to active, playing, offline-capable resolvers (including
 *   `localfiles` in its normal priority position)
 * - Enforce the Wi-Fi-only download policy (`SettingsStore.OFFLINE_WIFI_ONLY`,
 *   default ON) by pausing downloads on metered networks and automatically
 *   resuming when an unmetered network becomes available (or Wi-Fi-only is disabled)
 * - Download tracks from `capabilities.offline` plugins (e.g. Subsonic) into
 *   persistent app storage via [OfflineAudioIo] (never the stream cache)
 * - Keep offline playlists in sync automatically when tracks are added,
 *   removed, or replaced via [PlaylistTrackDao.changes], and prune files when
 *   playlists are deleted via any path (`PlaylistDao.delete`)
 * - Deduplicate tracks shared across multiple offline playlists and prune
 *   unreferenced files when playlists are unmarked or edited
 * - Answer playback queries ([pickPlayback], [downloadedFileFor]) so both
 *   Android and iOS share identical precedence and never double-cache
 */
class OfflinePlaylistManager(
    private val offlineDao: OfflineDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val settingsStore: SettingsStore,
    private val audioIo: OfflineAudioIo,
    private val sourceProvider: OfflineSourceProvider,
    private val hostPaths: Set<String> = HostPlayback.ANDROID,
    private val getNotPlaying: suspend () -> Set<String> = { settingsStore.getPlaybackOffResolvers() },
    private val pluginsProvider: () -> List<PluginManager.PluginInfo>,
    private val streamUrlFetcher: suspend (resolverId: String, trackJson: String) -> String?,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = ::currentTimeMillis,
    maxConcurrentDownloads: Int = 2,
    private val isUnmeteredNetwork: StateFlow<Boolean> = MutableStateFlow(true),
) {
    companion object {
        private const val TAG = "OfflinePlaylistManager"
    }

    constructor(
        offlineDao: OfflineDao,
        playlistTrackDao: PlaylistTrackDao,
        settingsStore: SettingsStore,
        pluginManager: PluginManager,
        audioIo: OfflineAudioIo,
        sourceProvider: OfflineSourceProvider,
        hostPaths: Set<String> = HostPlayback.ANDROID,
        getNotPlaying: suspend () -> Set<String> = { settingsStore.getPlaybackOffResolvers() },
        scope: CoroutineScope,
        nowMs: () -> Long = ::currentTimeMillis,
        maxConcurrentDownloads: Int = 2,
        isUnmeteredNetwork: StateFlow<Boolean> = MutableStateFlow(true),
    ) : this(
        offlineDao = offlineDao,
        playlistTrackDao = playlistTrackDao,
        settingsStore = settingsStore,
        audioIo = audioIo,
        sourceProvider = sourceProvider,
        hostPaths = hostPaths,
        getNotPlaying = getNotPlaying,
        pluginsProvider = { pluginManager.plugins.value },
        streamUrlFetcher = { resolverId, trackJson -> pluginManager.getStreamUrl(resolverId, trackJson) },
        scope = scope,
        nowMs = nowMs,
        maxConcurrentDownloads = maxConcurrentDownloads,
        isUnmeteredNetwork = isUnmeteredNetwork,
    )

    private val downloadSemaphore = Semaphore(maxConcurrentDownloads.coerceAtLeast(1))
    private val migrationMutex = Mutex()
    private val jobMutex = Mutex()
    private val stateMutex = Mutex()
    private val playlistJobs = mutableMapOf<String, Job>()
    private val trackJobs = mutableMapOf<String, Job>()
    private var cachedOfflinePlaylistIds: Set<String>? = null
    private var cachedReferencedTrackKeys: Set<String>? = null
    @Volatile
    private var storageMigrationActive = false
    private var started = false

    /** IDs of all playlists currently marked "Available offline". */
    val offlinePlaylistIds: StateFlow<Set<String>> =
        offlineDao.observeOfflinePlaylistIds()
            .stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** Current offline track states keyed by [OfflineRules.trackKey]. */
    val offlineTracks: StateFlow<Map<String, OfflineTrackEntry>> =
        offlineDao.observeAllTracks()
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Total bytes occupied by downloaded offline audio files. */
    val totalStorageBytes: StateFlow<Long> = offlineTracks
        .map { entries ->
            entries.values
                .filter { it.status == OfflineTrackStatus.DOWNLOADED }
                .sumOf { it.sizeBytes.coerceAtLeast(0L) }
        }
        .stateIn(scope, SharingStarted.Eagerly, 0L)

    /** Count of tracks currently downloaded to device storage. */
    val downloadedTrackCount: StateFlow<Int> = offlineTracks
        .map { entries -> entries.values.count { it.status == OfflineTrackStatus.DOWNLOADED } }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    /**
     * Start background observers for playlist track mutations, playlist
     * deletions, Wi-Fi-only policy / network transitions, and sweep any
     * orphaned files left from an earlier crash or interrupted removal.
     * Safe to call multiple times; subsequent calls are no-ops.
     */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            migrationMutex.withLock {
                try {
                    sweepOrphansInternal()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "sweepOrphans failed: ${e::class.simpleName}")
                }
                try {
                    resumeIncompletePlaylists()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "resumeIncompletePlaylists failed: ${e::class.simpleName}")
                }
            }
        }
        scope.launch {
            playlistTrackDao.changes.collect { playlistId ->
                    try {
                        invalidateReferencedCache()
                        if (offlineDao.isPlaylistOffline(playlistId)) {
                            scheduleSyncPlaylist(playlistId, retryFailed = false)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "playlistTrackDao.changes($playlistId) failed: ${e::class.simpleName}")
                    }
                }
        }
        scope.launch {
            var previousIds: Set<String>? = null
            offlineDao.observeOfflinePlaylistIds()
                .catch { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "offlinePlaylistIds stream error: ${e::class.simpleName}")
                }
                .collect { currentIds ->
                    try {
                        val prev = previousIds
                        previousIds = currentIds
                        if (prev != null && prev != currentIds) {
                            invalidateReferencedCache()
                            val removed = prev - currentIds
                            if (removed.isNotEmpty()) {
                                migrationMutex.withLock {
                                    for (pid in removed) {
                                        cancelPlaylistJob(pid)
                                    }
                                    pruneUnreferencedTracks()
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "offlinePlaylistIds change handling failed: ${e::class.simpleName}")
                    }
                }
        }
        scope.launch {
            var firstEmission = true
            combine(settingsStore.offlineWifiOnlyFlow, isUnmeteredNetwork) { wifiOnly, unmetered ->
                wifiOnly && !unmetered
            }
                .distinctUntilChanged()
                .catch { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "wifiPolicy stream error: ${e::class.simpleName}")
                }
                .collect { blocked ->
                    val isInitial = firstEmission
                    firstEmission = false
                    try {
                        if (blocked) {
                            pauseActiveDownloads()
                        } else if (!isInitial) {
                            migrationMutex.withLock {
                                resumeIncompletePlaylists()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "wifiPolicy transition(blocked=$blocked) failed: ${e::class.simpleName}")
                    }
                }
        }
    }

    /** Observe aggregated offline status/progress for [playlistId]. */
    fun observePlaylistProgress(playlistId: String): Flow<OfflinePlaylistProgress> =
        combine(
            offlinePlaylistIds,
            playlistTrackDao.getByPlaylistId(playlistId),
            offlineTracks,
            settingsStore.offlineWifiOnlyFlow,
            isUnmeteredNetwork,
        ) { enabledIds, tracks, entries, wifiOnly, unmetered ->
            val keys = tracks.map { OfflineRules.trackKey(it.trackTitle, it.trackArtist) }
            OfflineRules.computePlaylistProgress(
                playlistId = playlistId,
                enabled = playlistId in enabledIds,
                trackKeys = keys,
                entries = entries,
                waitingForWifi = wifiOnly && !unmetered,
            )
        }

    /** One-shot snapshot of [playlistId]'s current offline progress. */
    @Throws(Throwable::class)
    suspend fun getPlaylistProgress(playlistId: String): OfflinePlaylistProgress {
        val enabled = offlineDao.isPlaylistOffline(playlistId)
        val tracks = playlistTrackDao.getByPlaylistIdSync(playlistId)
        val entries = offlineDao.getAllTracks().associateBy { it.trackKey }
        val keys = tracks.map { OfflineRules.trackKey(it.trackTitle, it.trackArtist) }
        return OfflineRules.computePlaylistProgress(
            playlistId = playlistId,
            enabled = enabled,
            trackKeys = keys,
            entries = entries,
            waitingForWifi = isBlockedByWifiPolicy(),
        )
    }

    /**
     * Pause all active offline downloads, run [block] with exclusive access to
     * offline audio storage (e.g., moving downloaded files between Internal
     * storage and an SD card), and optionally resume any incomplete offline
     * playlists once the switch completes.
     */
    @Throws(Throwable::class)
    suspend fun <T> runExclusiveStorageOperation(
        resumeAfter: Boolean = true,
        block: suspend () -> T,
    ): T {
        val result = migrationMutex.withLock {
            val jobsToCancel = jobMutex.withLock {
                storageMigrationActive = true
                val snapshot = playlistJobs.values.toList() + trackJobs.values.toList()
                playlistJobs.clear()
                trackJobs.clear()
                snapshot
            }
            try {
                jobsToCancel.forEach { it.cancel() }
                for (job in jobsToCancel) {
                    job.join()
                }
                block()
            } finally {
                withContext(NonCancellable) {
                    jobMutex.withLock {
                        storageMigrationActive = false
                    }
                }
            }
        }
        if (resumeAfter) {
            withContext(NonCancellable) {
                onStorageAvailableAgain()
            }
        }
        return result
    }

    /**
     * Called when a previously unmounted storage volume (e.g. an SD card)
     * becomes mounted again so any pending/incomplete playlists resume cleanly.
     */
    @Throws(Throwable::class)
    suspend fun onStorageAvailableAgain() {
        migrationMutex.withLock {
            if (!audioIo.isStorageAvailable()) return
            try {
                sweepOrphansInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "onStorageAvailableAgain sweepOrphans failed: ${e::class.simpleName}")
            }
            try {
                resumeIncompletePlaylists()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "onStorageAvailableAgain resumeIncompletePlaylists failed: ${e::class.simpleName}")
            }
        }
    }

    /** Mark or unmark [playlistId] as available offline. */
    @Throws(Throwable::class)
    suspend fun setPlaylistOffline(playlistId: String, enabled: Boolean) {
        migrationMutex.withLock {
            if (enabled) {
                stateMutex.withLock {
                    offlineDao.setPlaylistOffline(playlistId, nowMs())
                    invalidateReferencedCacheLocked()
                }
                scheduleSyncPlaylist(playlistId, retryFailed = true)
            } else {
                stateMutex.withLock {
                    offlineDao.removeOfflinePlaylist(playlistId)
                    invalidateReferencedCacheLocked()
                }
                cancelPlaylistJob(playlistId)
                pruneUnreferencedTracks()
            }
        }
    }

    /** Retry any failed or unavailable tracks for an offline playlist. */
    @Throws(Throwable::class)
    suspend fun retryPlaylist(playlistId: String) {
        migrationMutex.withLock {
            if (!offlineDao.isPlaylistOffline(playlistId)) return
            val now = nowMs()
            val tracks = playlistTrackDao.getByPlaylistIdSync(playlistId)
            for (pt in tracks) {
                val key = OfflineRules.trackKey(pt.trackTitle, pt.trackArtist)
                val existing = offlineDao.getTrack(key) ?: continue
                if (existing.status == OfflineTrackStatus.FAILED || existing.status == OfflineTrackStatus.UNAVAILABLE) {
                    offlineDao.upsertTrack(
                        existing.copy(
                            status = OfflineTrackStatus.PENDING,
                            errorMessage = null,
                            updatedAt = now,
                        ),
                    )
                }
            }
            scheduleSyncPlaylist(playlistId, retryFailed = true)
        }
    }

    /**
     * Synchronize [playlistId] now (suspending until all track downloads in this
     * pass complete or fail). Also prunes any tracks no longer referenced by any
     * offline playlist.
     */
    @Throws(Throwable::class)
    suspend fun syncPlaylist(playlistId: String, retryFailed: Boolean = true) {
        if (storageMigrationActive) return
        if (!audioIo.isStorageAvailable()) return
        if (!offlineDao.isPlaylistOffline(playlistId)) return
        invalidateReferencedCache()
        val tracks = playlistTrackDao.getByPlaylistIdSync(playlistId)
        val distinctTracks = LinkedHashMap<String, PlaylistTrack>()
        for (pt in tracks) {
            val key = OfflineRules.trackKey(pt.trackTitle, pt.trackArtist)
            if (key !in distinctTracks) distinctTracks[key] = pt
        }

        val now = nowMs()
        val existingByKey = offlineDao.getAllTracks().associateBy { it.trackKey }
        val toProcess = mutableListOf<Pair<String, PlaylistTrack>>()
        val pendingToUpsert = mutableListOf<OfflineTrackEntry>()

        for ((key, pt) in distinctTracks) {
            val existing = existingByKey[key]
            val alreadyReady = when (existing?.status) {
                OfflineTrackStatus.DOWNLOADED -> {
                    val fn = existing.fileName
                    fn != null && audioIo.exists(fn)
                }
                OfflineTrackStatus.LOCAL -> true
                else -> false
            }
            if (alreadyReady) continue
            if (!retryFailed && (existing?.status == OfflineTrackStatus.FAILED || existing?.status == OfflineTrackStatus.UNAVAILABLE)) {
                continue
            }
            // Mark PENDING immediately so UI shows progress / "Waiting for Wi-Fi" right away.
            if (existing == null || existing.status != OfflineTrackStatus.DOWNLOADING) {
                pendingToUpsert += OfflineTrackEntry(
                    trackKey = key,
                    title = pt.trackTitle,
                    artist = pt.trackArtist,
                    resolver = existing?.resolver.orEmpty(),
                    pluginTrackId = existing?.pluginTrackId,
                    fileName = existing?.fileName,
                    mimeType = existing?.mimeType,
                    sizeBytes = existing?.sizeBytes ?: 0L,
                    status = OfflineTrackStatus.PENDING,
                    errorMessage = null,
                    updatedAt = now,
                )
            }
            toProcess += key to pt
        }

        if (pendingToUpsert.isNotEmpty()) {
            stateMutex.withLock {
                val referenced = getReferencedTrackKeysLocked()
                for (entry in pendingToUpsert) {
                    if (entry.trackKey in referenced) {
                        offlineDao.upsertTrack(entry)
                    }
                }
            }
        }

        // Respect Wi-Fi-only policy before touching remote resolvers or downloading bytes.
        if (isBlockedByWifiPolicy()) {
            pruneUnreferencedTracks()
            return
        }

        // Launch bounded concurrent downloads and wait for them to finish.
        val jobs = toProcess.mapNotNull { (key, pt) -> launchTrackDownload(key, pt) }
        for (job in jobs) {
            job.join()
        }

        pruneUnreferencedTracks()
    }

    /**
     * Remove every offline playlist flag, cancel all active downloads, clear
     * `offline_tracks`, and wipe the persistent offline audio directory.
     */
    @Throws(Throwable::class)
    suspend fun clearAllDownloads() {
        migrationMutex.withLock {
            // Clear offline playlist flags and cancel in-flight jobs atomically under
            // stateMutex so any racing worker sees isTrackStillReferenced == false and
            // cannot re-insert rows, then release stateMutex before joining jobs to
            // avoid deadlocking workers waiting on stateMutex during teardown.
            val jobsToCancel = stateMutex.withLock {
                offlineDao.clearAllOfflinePlaylists()
                invalidateReferencedCacheLocked()
                val all = jobMutex.withLock {
                    val snapshot = playlistJobs.values.toList() + trackJobs.values.toList()
                    playlistJobs.clear()
                    trackJobs.clear()
                    snapshot
                }
                all.forEach { it.cancel() }
                offlineDao.clearAllTracks()
                all
            }
            for (job in jobsToCancel) {
                job.join()
            }
            var shouldSweep = false
            stateMutex.withLock {
                if (offlineDao.getOfflinePlaylistIds().isEmpty()) {
                    offlineDao.clearAllTracks()
                    audioIo.clearAll()
                } else {
                    shouldSweep = true
                }
            }
            if (shouldSweep) {
                sweepOrphansInternal()
            }
        }
    }

    /**
     * Remove disk files not referenced by any `DOWNLOADED` row in `offline_tracks`,
     * and prune DB rows not referenced by any enabled offline playlist.
     */
    @Throws(Throwable::class)
    suspend fun sweepOrphans() {
        migrationMutex.withLock {
            sweepOrphansInternal()
        }
    }

    private suspend fun sweepOrphansInternal() {
        if (!audioIo.isStorageAvailable()) return
        pruneUnreferencedTracks()
        val entries = offlineDao.getAllTracks()
        val liveFileNames = entries
            .filter { it.status == OfflineTrackStatus.DOWNLOADED }
            .mapNotNull { it.fileName }
            .toSet()
        for (name in audioIo.listFiles()) {
            if (name !in liveFileNames) {
                runCatching { audioIo.deleteFile(name) }
            }
        }
    }

    /**
     * Look up a verified downloaded offline file on disk for ([title], [artist]).
     * Returns null if not downloaded or if the underlying file is missing.
     */
    @Throws(Throwable::class)
    suspend fun downloadedFileFor(title: String, artist: String): OfflineDownloadedFile? {
        val key = OfflineRules.trackKey(title, artist)
        return downloadedFileByKey(key)
    }

    /** Look up a verified downloaded offline file by canonical [trackKey]. */
    @Throws(Throwable::class)
    suspend fun downloadedFileByKey(trackKey: String): OfflineDownloadedFile? {
        if (storageMigrationActive) return null
        val entry = offlineDao.getTrack(trackKey) ?: return null
        if (entry.status != OfflineTrackStatus.DOWNLOADED) return null
        val fileName = entry.fileName ?: return null
        if (!audioIo.exists(fileName)) return null
        val fileUri = runCatching { audioIo.fileUri(fileName) }.getOrNull() ?: return null
        return OfflineDownloadedFile(
            trackKey = entry.trackKey,
            resolver = entry.resolver,
            pluginTrackId = entry.pluginTrackId,
            fileName = fileName,
            fileUri = fileUri,
            sizeBytes = entry.sizeBytes,
        )
    }

    /**
     * Shared playback decision combining [downloadedFileFor], the user's
     * "Prefer downloaded tracks over playback priority" setting, network state,
     * and [OfflineRules.pickPlaybackWithOffline].
     */
    @Throws(Throwable::class)
    suspend fun pickPlayback(
        title: String,
        artist: String,
        topRankedResolver: String?,
        online: Boolean,
        isManualSwitch: Boolean,
    ): OfflinePlaybackDecision {
        val downloaded = downloadedFileFor(title, artist)
            ?: return OfflinePlaybackDecision.UseNormal
        val preferDownloaded = settingsStore.getPreferDownloadedOverPriority()
        return OfflineRules.pickPlaybackWithOffline(
            downloaded = downloaded,
            topRankedResolver = topRankedResolver,
            online = online,
            preferDownloadedOverPriority = preferDownloaded,
            isManualSwitch = isManualSwitch,
        )
    }

    /** Return the current eligible offline resolver IDs in user playback priority order. */
    @Throws(Throwable::class)
    suspend fun currentEligibleResolvers(): Set<String> {
        val plugins = pluginsProvider()
        val active = settingsStore.getActiveResolvers()
        val notPlaying = getNotPlaying()
        val offlineOff = settingsStore.getOfflineOffResolvers()
        return OfflineRules.eligibleOfflineResolvers(
            plugins = plugins,
            activeResolvers = active,
            notPlaying = notPlaying,
            offlineOffResolvers = offlineOff,
            hostPaths = hostPaths,
        )
    }

    /* ---- Internal scheduling & download worker ---- */

    private suspend fun isBlockedByWifiPolicy(): Boolean =
        settingsStore.getOfflineWifiOnly() && !isUnmeteredNetwork.value

    private suspend fun pauseActiveDownloads() {
        val jobsToCancel = jobMutex.withLock {
            val snapshot = playlistJobs.values.toList() + trackJobs.values.toList()
            playlistJobs.clear()
            trackJobs.clear()
            snapshot
        }
        jobsToCancel.forEach { it.cancel() }
        for (job in jobsToCancel) {
            job.join()
        }
    }

    private fun scheduleSyncPlaylist(playlistId: String, retryFailed: Boolean) {
        scope.launch {
            val job = jobMutex.withLock {
                if (storageMigrationActive) return@withLock null
                playlistJobs[playlistId]?.cancel()
                lateinit var launched: Job
                launched = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        syncPlaylist(playlistId, retryFailed = retryFailed)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "syncPlaylist($playlistId) failed: ${e::class.simpleName}")
                    } finally {
                        withContext(NonCancellable) {
                            jobMutex.withLock {
                                if (playlistJobs[playlistId] === launched) {
                                    playlistJobs.remove(playlistId)
                                }
                            }
                        }
                    }
                }
                playlistJobs[playlistId] = launched
                launched.start()
                launched
            }
            job?.join()
        }
    }

    private suspend fun cancelPlaylistJob(playlistId: String) {
        val job = jobMutex.withLock { playlistJobs.remove(playlistId) }
        job?.cancel()
    }

    private suspend fun launchTrackDownload(trackKey: String, track: PlaylistTrack): Job? =
        jobMutex.withLock {
            if (storageMigrationActive) return@withLock null
            val existing = trackJobs[trackKey]
            if (existing != null && existing.isActive) return@withLock existing
            lateinit var launched: Job
            launched = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    downloadSemaphore.withPermit {
                        processTrack(trackKey, track)
                    }
                } finally {
                    withContext(NonCancellable) {
                        jobMutex.withLock {
                            if (trackJobs[trackKey] === launched) {
                                trackJobs.remove(trackKey)
                            }
                        }
                    }
                }
            }
            trackJobs[trackKey] = launched
            launched.start()
            launched
        }

    private suspend fun processTrack(trackKey: String, track: PlaylistTrack) {
        try {
            processTrackInternal(trackKey, track)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching { revertDownloadingToPendingIfReferenced(trackKey) }
            }
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (isBlockedByWifiPolicy()) {
                withContext(NonCancellable) {
                    runCatching { revertDownloadingToPendingIfReferenced(trackKey) }
                }
                return
            }
            Log.w(TAG, "processTrack($trackKey) unexpected failure: ${e::class.simpleName}")
            withContext(NonCancellable) {
                runCatching {
                    upsertTrackIfReferenced(
                        OfflineTrackEntry(
                            trackKey = trackKey,
                            title = track.trackTitle,
                            artist = track.trackArtist,
                            resolver = "",
                            status = OfflineTrackStatus.FAILED,
                            errorMessage = "Download failed",
                            updatedAt = nowMs(),
                        ),
                    )
                }
            }
        }
    }

    private suspend fun processTrackInternal(trackKey: String, track: PlaylistTrack) {
        // Re-check that at least one enabled offline playlist still needs this track.
        if (!isTrackStillReferenced(trackKey)) return
        if (isBlockedByWifiPolicy()) return

        val plugins = pluginsProvider()
        val eligible = currentEligibleResolvers()
        val resolverOrder = settingsStore.getResolverOrder()

        if (eligible.isEmpty()) {
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = "",
                    status = OfflineTrackStatus.UNAVAILABLE,
                    errorMessage = "No offline-capable service enabled",
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        if (isBlockedByWifiPolicy()) return

        val sources = try {
            sourceProvider.resolveForOffline(track, eligible)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (isBlockedByWifiPolicy()) {
                revertDownloadingToPendingIfReferenced(trackKey)
                return
            }
            Log.w(TAG, "resolveForOffline failed for '${track.trackTitle}': ${e::class.simpleName}")
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = "",
                    status = OfflineTrackStatus.FAILED,
                    errorMessage = "Could not find track source",
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        val winner = OfflineRules.selectOfflineSource(sources, resolverOrder, eligible)
        if (winner == null) {
            if (isBlockedByWifiPolicy()) {
                revertDownloadingToPendingIfReferenced(trackKey)
                return
            }
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = "",
                    status = OfflineTrackStatus.UNAVAILABLE,
                    errorMessage = null,
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        // Local files outranked downloadable resolvers -> already available offline, no copy needed.
        if (OfflineRules.isLocalResolverId(winner.resolver, plugins)) {
            val previousFile = stateMutex.withLock {
                if (!isTrackStillReferencedLocked(trackKey)) return@withLock null
                val prev = offlineDao.getTrack(trackKey)?.fileName
                offlineDao.upsertTrack(
                    OfflineTrackEntry(
                        trackKey = trackKey,
                        title = track.trackTitle,
                        artist = track.trackArtist,
                        resolver = winner.resolver,
                        fileName = null,
                        sizeBytes = 0L,
                        status = OfflineTrackStatus.LOCAL,
                        errorMessage = null,
                        updatedAt = nowMs(),
                    ),
                )
                prev
            }
            if (previousFile != null) {
                withContext(NonCancellable) {
                    runCatching { audioIo.deleteFile(previousFile) }
                }
            }
            return
        }

        val pluginTrackId = OfflineRules.pluginTrackIdForSource(winner)
        if (pluginTrackId.isNullOrBlank()) {
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = winner.resolver,
                    status = OfflineTrackStatus.FAILED,
                    errorMessage = "Missing track ID for ${winner.resolver}",
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        if (isBlockedByWifiPolicy()) return

        val stillReferenced = upsertTrackIfReferenced(
            OfflineTrackEntry(
                trackKey = trackKey,
                title = track.trackTitle,
                artist = track.trackArtist,
                resolver = winner.resolver,
                pluginTrackId = pluginTrackId,
                status = OfflineTrackStatus.DOWNLOADING,
                errorMessage = null,
                updatedAt = nowMs(),
            ),
        )
        if (!stillReferenced) return

        val trackJson = pluginStreamTrackJson(
            trackId = pluginTrackId,
            title = track.trackTitle,
            artist = track.trackArtist,
            album = track.trackAlbum,
            durationMs = track.trackDuration,
            resolverId = winner.resolver,
            pluginTrackId = pluginTrackId,
            source = winner,
        ).toString()

        val streamUrl = try {
            streamUrlFetcher(winner.resolver, trackJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (isBlockedByWifiPolicy()) {
                revertDownloadingToPendingIfReferenced(trackKey)
                return
            }
            Log.w(TAG, "getStreamUrl(${winner.resolver}) failed for '${track.trackTitle}': ${e::class.simpleName}")
            null
        }

        if (isBlockedByWifiPolicy()) {
            revertDownloadingToPendingIfReferenced(trackKey)
            return
        }

        if (streamUrl.isNullOrBlank() || !PluginStreamUrl.isPlayable(streamUrl)) {
            if (!streamUrl.isNullOrBlank()) {
                Log.w(TAG, "Skipping non-playable URL from ${winner.resolver}: ${PluginStreamUrl.redact(streamUrl)}")
            }
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = winner.resolver,
                    pluginTrackId = pluginTrackId,
                    status = OfflineTrackStatus.FAILED,
                    errorMessage = "Could not get stream URL",
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        val fileBase = OfflineRules.fileNameBaseForTrackKey(trackKey)
        val result = try {
            audioIo.downloadToFile(streamUrl, fileBase)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (isBlockedByWifiPolicy() || !audioIo.isStorageAvailable()) {
                revertDownloadingToPendingIfReferenced(trackKey)
                return
            }
            Log.w(
                TAG,
                "Download failed for '${track.trackTitle}' from ${winner.resolver} (${PluginStreamUrl.redact(streamUrl)}): ${e::class.simpleName}",
            )
            upsertTrackIfReferenced(
                OfflineTrackEntry(
                    trackKey = trackKey,
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    resolver = winner.resolver,
                    pluginTrackId = pluginTrackId,
                    status = OfflineTrackStatus.FAILED,
                    errorMessage = "Download failed",
                    updatedAt = nowMs(),
                ),
            )
            return
        }

        // Guard against a playlist having been unmarked while this download was in flight.
        // Serialized with pruneUnreferencedTracks() via stateMutex so an in-flight
        // commit can never resurrect a row/file after unmarking. Clean up under
        // NonCancellable so cancelling while awaiting stateMutex never leaks the
        // newly downloaded file on disk, and commit under NonCancellable so an
        // in-flight upsertTrack cannot commit DOWNLOADED and then delete the file.
        val fileToDeleteAfterCommit: String? = try {
            stateMutex.withLock {
                if (!isTrackStillReferencedLocked(trackKey)) {
                    result.fileName
                } else {
                    withContext(NonCancellable) {
                        val oldFile = offlineDao.getTrack(trackKey)?.fileName
                        offlineDao.upsertTrack(
                            OfflineTrackEntry(
                                trackKey = trackKey,
                                title = track.trackTitle,
                                artist = track.trackArtist,
                                resolver = winner.resolver,
                                pluginTrackId = pluginTrackId,
                                fileName = result.fileName,
                                mimeType = result.mimeType,
                                sizeBytes = result.sizeBytes,
                                status = OfflineTrackStatus.DOWNLOADED,
                                errorMessage = null,
                                updatedAt = nowMs(),
                            ),
                        )
                        if (oldFile != null && oldFile != result.fileName) oldFile else null
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching { audioIo.deleteFile(result.fileName) }
            }
            throw e
        }
        if (fileToDeleteAfterCommit != null) {
            withContext(NonCancellable) {
                runCatching { audioIo.deleteFile(fileToDeleteAfterCommit) }
            }
        }
    }

    private suspend fun revertDownloadingToPendingIfReferenced(trackKey: String) {
        stateMutex.withLock {
            if (!isTrackStillReferencedLocked(trackKey)) return
            val existing = offlineDao.getTrack(trackKey) ?: return
            if (existing.status == OfflineTrackStatus.DOWNLOADING) {
                offlineDao.upsertTrack(
                    existing.copy(
                        status = OfflineTrackStatus.PENDING,
                        errorMessage = null,
                        updatedAt = nowMs(),
                    ),
                )
            }
        }
    }

    private suspend fun upsertTrackIfReferenced(entry: OfflineTrackEntry): Boolean =
        stateMutex.withLock {
            if (!isTrackStillReferencedLocked(entry.trackKey)) return@withLock false
            offlineDao.upsertTrack(entry)
            true
        }

    private suspend fun invalidateReferencedCache() {
        stateMutex.withLock { invalidateReferencedCacheLocked() }
    }

    private fun invalidateReferencedCacheLocked() {
        cachedOfflinePlaylistIds = null
        cachedReferencedTrackKeys = null
    }

    private suspend fun isTrackStillReferenced(trackKey: String): Boolean =
        stateMutex.withLock { isTrackStillReferencedLocked(trackKey) }

    private suspend fun isTrackStillReferencedLocked(trackKey: String): Boolean =
        trackKey in getReferencedTrackKeysLocked()

    /**
     * Returns the set of canonical track keys referenced by all enabled offline
     * playlists. Cached under [stateMutex] and automatically invalidated whenever
     * the enabled offline playlist set changes (including direct `PlaylistDao.delete`),
     * `PlaylistTrackDao.changes` fires, or a sync/prune runs — avoiding O(N^2)
     * per-track table scans on large playlists.
     */
    private suspend fun getReferencedTrackKeysLocked(): Set<String> {
        val currentEnabled = offlineDao.getOfflinePlaylistIds()
        val cached = cachedReferencedTrackKeys
        if (cached != null && currentEnabled == cachedOfflinePlaylistIds) {
            return cached
        }
        val fresh = if (currentEnabled.isEmpty()) {
            emptySet()
        } else {
            offlineDao.getReferencedTrackPairs()
                .mapTo(HashSet()) { (title, artist) -> OfflineRules.trackKey(title, artist) }
        }
        cachedOfflinePlaylistIds = currentEnabled
        cachedReferencedTrackKeys = fresh
        return fresh
    }

    private suspend fun pruneUnreferencedTracks() {
        val filesToDelete = mutableListOf<String>()
        val jobsToJoin = mutableListOf<Job>()
        stateMutex.withLock {
            invalidateReferencedCacheLocked()
            val referenced = getReferencedTrackKeysLocked()

            val allEntries = offlineDao.getAllTracks()
            for (entry in allEntries) {
                if (entry.trackKey !in referenced) {
                    jobMutex.withLock { trackJobs.remove(entry.trackKey) }?.let { job ->
                        job.cancel()
                        jobsToJoin += job
                    }
                    offlineDao.deleteTrack(entry.trackKey)
                    entry.fileName?.let { filesToDelete += it }
                }
            }
        }
        try {
            for (job in jobsToJoin) {
                job.join()
            }
        } finally {
            if (filesToDelete.isNotEmpty()) {
                withContext(NonCancellable) {
                    for (fn in filesToDelete) {
                        runCatching { audioIo.deleteFile(fn) }
                    }
                }
            }
        }
    }

    private suspend fun resumeIncompletePlaylists() {
        if (!audioIo.isStorageAvailable()) return
        val enabledIds = offlineDao.getOfflinePlaylistIds()
        if (enabledIds.isEmpty()) return
        val entries = offlineDao.getAllTracks().associateBy { it.trackKey }
        val now = nowMs()
        val blockedByWifi = isBlockedByWifiPolicy()
        val resetKeys = mutableSetOf<String>()
        for (pid in enabledIds) {
            val tracks = playlistTrackDao.getByPlaylistIdSync(pid)
            var needsWork = false
            for (pt in tracks) {
                val key = OfflineRules.trackKey(pt.trackTitle, pt.trackArtist)
                val entry = entries[key]
                val missingFile = entry?.status == OfflineTrackStatus.DOWNLOADED &&
                    (entry.fileName == null || !audioIo.exists(entry.fileName))
                if (missingFile && entry != null) {
                    if (resetKeys.add(key)) {
                        upsertTrackIfReferenced(
                            entry.copy(
                                fileName = null,
                                sizeBytes = 0L,
                                status = OfflineTrackStatus.PENDING,
                                errorMessage = null,
                                updatedAt = now,
                            ),
                        )
                    }
                    needsWork = true
                } else if (entry == null ||
                    entry.status == OfflineTrackStatus.PENDING ||
                    entry.status == OfflineTrackStatus.DOWNLOADING
                ) {
                    needsWork = true
                }
            }
            if (needsWork && !blockedByWifi) {
                scheduleSyncPlaylist(pid, retryFailed = false)
            }
        }
    }
}
