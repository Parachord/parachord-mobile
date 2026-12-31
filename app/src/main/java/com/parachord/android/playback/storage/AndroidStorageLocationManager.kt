package com.parachord.android.playback.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.parachord.android.playback.cache.ExoPlayerStreamCache
import com.parachord.shared.offline.OfflinePlaylistManager
import com.parachord.shared.platform.Log
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.storage.StorageLocation
import com.parachord.shared.storage.StorageLocationRules
import com.parachord.shared.storage.StorageMigrationError
import com.parachord.shared.storage.StorageMigrationState
import com.parachord.shared.storage.StorageSwitchDecision
import com.parachord.shared.storage.StorageVolumeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Coordinates Android storage volume selection ("Internal storage" vs removable
 * "SD card") for both [ExoPlayerStreamCache] and offline playlist downloads
 * ([com.parachord.android.playback.offline.AndroidOfflineAudioIo]).
 *
 * Switching locations:
 * 1. Runs pre-flight checks via shared [StorageLocationRules.evaluateSwitch].
 * 2. Pauses offline downloads via [OfflinePlaylistManager.runExclusiveStorageOperation]
 *    and stops local ExoPlayer handles via [stopActiveLocalPlayback].
 * 3. Copies existing offline audio files atomically (`.part` + length check +
 *    rename), rolling back and preserving the original location on any error.
 * 4. Persists the new [StorageLocation], releases & deletes the old
 *    [ExoPlayerStreamCache] directory and redirects it to the new volume,
 *    deletes old offline copies, and resumes incomplete playlists if needed.
 */
class AndroidStorageLocationManager(
    private val settingsStore: SettingsStore,
    private val volumeProvider: StorageVolumeProvider,
    private val streamCache: Lazy<ExoPlayerStreamCache>,
    private val offlinePlaylistManager: Lazy<OfflinePlaylistManager>,
    private val stopActiveLocalPlayback: suspend () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fileCopier: suspend (source: File, tempDest: File) -> Unit = ::defaultCopyFile,
    private val migrationScheduler: StorageMigrationScheduler? = null,
) {
    companion object {
        private const val TAG = "AndroidStorageLocation"
        private const val COPY_BUFFER_SIZE = 64 * 1024

        private suspend fun defaultCopyFile(source: File, tempDest: File) {
            source.inputStream().use { input ->
                tempDest.outputStream().use { output ->
                    val buf = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }
        }
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught storage manager coroutine error: ${throwable::class.simpleName}")
    }
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher + exceptionHandler)
    private val migrationMutex = Mutex()
    private val initialReady = CompletableDeferred<Unit>()

    private val _selectedLocation = MutableStateFlow(StorageLocation.DEFAULT)
    val selectedLocation: StateFlow<StorageLocation> = _selectedLocation.asStateFlow()

    private val _internalVolume = MutableStateFlow(
        StorageVolumeStatus(StorageLocation.INTERNAL, available = true),
    )
    val internalVolume: StateFlow<StorageVolumeStatus> = _internalVolume.asStateFlow()

    private val _sdCardVolume = MutableStateFlow(
        StorageVolumeStatus(StorageLocation.SD_CARD, available = false),
    )
    val sdCardVolume: StateFlow<StorageVolumeStatus> = _sdCardVolume.asStateFlow()

    private val _migrationState = MutableStateFlow<StorageMigrationState>(StorageMigrationState.Idle)
    val migrationState: StateFlow<StorageMigrationState> = _migrationState.asStateFlow()

    @Volatile
    private var mediaReceiverRegistered = false

    @Volatile
    private var lastReconciledSdAvailable = false

    init {
        scope.launch {
            try {
                _selectedLocation.value = settingsStore.getStorageLocation()
                val (_, sd) = refreshVolumesInternal()
                lastReconciledSdAvailable = sd != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load initial storage location: ${e.message}")
            } finally {
                initialReady.complete(Unit)
            }

            settingsStore.storageLocationFlow
                .catch { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "storageLocationFlow error: ${e::class.simpleName}")
                }
                .collectLatest { loc ->
                    _selectedLocation.value = loc
                }
        }
    }

    /** Suspend until the persisted storage location has been loaded at startup. */
    suspend fun awaitReady() {
        if (!initialReady.isCompleted) {
            initialReady.await()
        }
    }

    /**
     * Current offline audio directory for the selected storage volume, or `null`
     * when SD card is selected but currently unmounted. Never silently falls
     * back to internal storage so a removed SD card cannot fill internal flash.
     */
    fun currentOfflineAudioDir(): File? = when (_selectedLocation.value) {
        StorageLocation.INTERNAL -> volumeProvider.internalVolume().offlineAudioDir
        StorageLocation.SD_CARD -> volumeProvider.sdCardVolume()?.offlineAudioDir
    }

    /**
     * Current stream cache directory for the selected storage volume, or `null`
     * when SD card is selected but currently unmounted.
     */
    fun currentStreamCacheDir(): File? = when (_selectedLocation.value) {
        StorageLocation.INTERNAL -> volumeProvider.internalVolume().streamCacheDir
        StorageLocation.SD_CARD -> volumeProvider.sdCardVolume()?.streamCacheDir
    }

    /** Re-query mounted storage volumes and available free space. */
    suspend fun refreshVolumes() {
        awaitReady()
        val needsReconcile = withContext(ioDispatcher) {
            val (_, sd) = refreshVolumesInternal()
            _selectedLocation.value == StorageLocation.SD_CARD && (sd != null) != lastReconciledSdAvailable
        }
        if (needsReconcile) {
            onExternalMediaStateChanged()
        }
    }

    private fun refreshVolumesInternal(): Pair<ResolvedStorageDirs, ResolvedStorageDirs?> {
        val internal = volumeProvider.internalVolume()
        val sd = volumeProvider.sdCardVolume()
        _internalVolume.value = internal.toStatus()
        _sdCardVolume.value = sd?.toStatus() ?: StorageVolumeStatus(
            location = StorageLocation.SD_CARD,
            available = false,
        )
        return internal to sd
    }

    /**
     * Run pre-flight checks for switching to [target] (volume availability,
     * bytes to move, and free-space safety margin).
     */
    suspend fun evaluateSwitch(target: StorageLocation): StorageSwitchDecision {
        awaitReady()
        return withContext(ioDispatcher) {
            val (internal, sd) = refreshVolumesInternal()
            val current = _selectedLocation.value
            val sourceDirs = dirsFor(current, internal, sd)
            val targetDirs = dirsFor(target, internal, sd)
            val targetStatus = targetDirs?.toStatus()
                ?: StorageVolumeStatus(location = target, available = false)
            val files = listMovableOfflineFiles(sourceDirs?.offlineAudioDir)
            val offlineBytes = files.sumOf { it.length() }
            val alreadyCopiedBytes = alreadyCopiedBytesOnTarget(files, targetDirs?.offlineAudioDir)
            val cacheBytes = streamCache.value.currentUsageBytes()

            StorageLocationRules.evaluateSwitch(
                current = current,
                target = target,
                targetStatus = targetStatus,
                sourceAvailable = sourceDirs != null,
                offlineBytesToMove = offlineBytes,
                offlineFilesToMove = files.size,
                streamCacheBytes = cacheBytes,
                alreadyOnTargetBytes = alreadyCopiedBytes,
            )
        }
    }

    /**
     * Schedule switching storage to [target] via [migrationScheduler] (WorkManager
     * in production, matching #957) so migrating offline files survives navigating
     * away from Settings, app backgrounding, and screen sleep. Falls back to the
     * application-scoped [scope] when no scheduler is injected (e.g. unit tests).
     */
    fun startSwitchLocation(target: StorageLocation) {
        val scheduler = migrationScheduler
        if (scheduler != null) {
            try {
                scheduler.enqueue(target)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to schedule storage migration to $target: ${e::class.simpleName}")
                _migrationState.value = StorageMigrationState.Failed(target, StorageMigrationError.IO_ERROR)
            }
        } else {
            scope.launch {
                switchLocationInternal(target)
            }
        }
    }

    /**
     * Execute a storage location migration directly on the caller's coroutine.
     * Invoked by [StorageMigrationWorker.doWork] so WorkManager tracks the full
     * lifetime of the copy/commit/cleanup.
     */
    suspend fun executeMigration(target: StorageLocation): StorageMigrationState =
        switchLocationInternal(target)

    /**
     * Move offline downloads to [target], switch & clear the stream cache to
     * [target], and persist the new setting. Executes on the application-scoped
     * [scope] so caller cancellation cannot abort a migration mid-commit.
     * Atomic with respect to failures: any I/O error cleans up partial target
     * files and leaves the original volume and setting intact.
     */
    suspend fun switchLocation(target: StorageLocation): StorageMigrationState =
        scope.async { switchLocationInternal(target) }.await()

    private suspend fun switchLocationInternal(target: StorageLocation): StorageMigrationState =
        migrationMutex.withLock {
            awaitReady()
            withContext(ioDispatcher) {
                val (internal, sd) = refreshVolumesInternal()
                val current = _selectedLocation.value
                val sourceDirs = dirsFor(current, internal, sd)
                val targetDirs = dirsFor(target, internal, sd)
                val targetStatus = targetDirs?.toStatus()
                    ?: StorageVolumeStatus(location = target, available = false)
                val preflightFiles = listMovableOfflineFiles(sourceDirs?.offlineAudioDir)
                val preflightBytes = preflightFiles.sumOf { it.length() }
                val preflightAlreadyCopied = alreadyCopiedBytesOnTarget(
                    preflightFiles,
                    targetDirs?.offlineAudioDir,
                )
                val cacheBytes = streamCache.value.currentUsageBytes()

                val decision = StorageLocationRules.evaluateSwitch(
                    current = current,
                    target = target,
                    targetStatus = targetStatus,
                    sourceAvailable = sourceDirs != null,
                    offlineBytesToMove = preflightBytes,
                    offlineFilesToMove = preflightFiles.size,
                    streamCacheBytes = cacheBytes,
                    alreadyOnTargetBytes = preflightAlreadyCopied,
                )

                when (decision) {
                    StorageSwitchDecision.AlreadySelected -> {
                        _migrationState.value = StorageMigrationState.Idle
                        return@withContext StorageMigrationState.Idle
                    }
                    StorageSwitchDecision.TargetUnavailable -> {
                        val failed = StorageMigrationState.Failed(target, StorageMigrationError.TARGET_UNAVAILABLE)
                        _migrationState.value = failed
                        return@withContext failed
                    }
                    is StorageSwitchDecision.InsufficientSpace -> {
                        val failed = StorageMigrationState.Failed(
                            target = target,
                            reason = StorageMigrationError.INSUFFICIENT_SPACE,
                            requiredBytes = decision.requiredBytes,
                            availableBytes = decision.availableBytes,
                        )
                        _migrationState.value = failed
                        return@withContext failed
                    }
                    is StorageSwitchDecision.Ready -> Unit
                }

                _migrationState.value = StorageMigrationState.Migrating(
                    target = target,
                    filesMoved = 0,
                    totalFiles = preflightFiles.size,
                    bytesMoved = 0L,
                    totalBytes = preflightBytes,
                )
                streamCache.value.setPausedForMigration(true)
                var outcome: StorageMigrationState? = null
                try {
                    // Run exclusively against OfflinePlaylistManager so no downloads can
                    // write or commit while files are being copied across volumes.
                    outcome = offlinePlaylistManager.value.runExclusiveStorageOperation(resumeAfter = true) {
                        // Release ExoPlayer file handles on old offline files / SimpleCache.
                        try {
                            stopActiveLocalPlayback()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "stopActiveLocalPlayback failed: ${e.message}")
                        }

                        // Re-scan source files now that all download workers have stopped.
                        val filesToMove = listMovableOfflineFiles(sourceDirs?.offlineAudioDir)
                        val totalBytes = filesToMove.sumOf { it.length() }
                        _migrationState.value = StorageMigrationState.Migrating(
                            target = target,
                            filesMoved = 0,
                            totalFiles = filesToMove.size,
                            bytesMoved = 0L,
                            totalBytes = totalBytes,
                        )

                        // Remove any abandoned `.part` files on the target volume before
                        // re-checking free space so a prior interrupted transfer cannot
                        // consume space or linger after a failed switch.
                        cleanPartialFiles(targetDirs?.offlineAudioDir)

                        // Re-verify target availability and free space after downloads
                        // stopped (in case the SD card was ejected or a download finished
                        // right before cancellation).
                        val (internalFresh, sdFresh) = refreshVolumesInternal()
                        val freshTarget = dirsFor(target, internalFresh, sdFresh)
                        if (freshTarget == null) {
                            return@runExclusiveStorageOperation StorageMigrationState.Failed(
                                target,
                                StorageMigrationError.TARGET_UNAVAILABLE,
                            )
                        }
                        val alreadyCopied = alreadyCopiedBytesOnTarget(
                            filesToMove,
                            freshTarget.offlineAudioDir,
                        )
                        val required = StorageLocationRules.remainingRequiredBytes(
                            totalBytes = totalBytes,
                            alreadyOnTargetBytes = alreadyCopied,
                        )
                        if (required > 0L && freshTarget.freeBytes < required) {
                            return@runExclusiveStorageOperation StorageMigrationState.Failed(
                                target = target,
                                reason = StorageMigrationError.INSUFFICIENT_SPACE,
                                requiredBytes = required,
                                availableBytes = freshTarget.freeBytes,
                            )
                        }

                        val targetOfflineDir = AndroidStorageVolumeProvider.ensureDirWithNoMedia(
                            freshTarget.offlineAudioDir,
                        )

                        // Copy files atomically via `.part` + length verification + rename,
                        // and persist the new setting inside the same rollback-protected block.
                        val createdOnTarget = mutableListOf<File>()
                        var bytesMoved = 0L
                        var filesMoved = 0
                        try {
                            for (srcFile in filesToMove) {
                                currentCoroutineContext().ensureActive()
                                val destFile = File(targetOfflineDir, srcFile.name)
                                val expectedLen = srcFile.length()
                                if (destFile.isFile && destFile.length() == expectedLen) {
                                    bytesMoved += expectedLen
                                    filesMoved++
                                    _migrationState.value = StorageMigrationState.Migrating(
                                        target = target,
                                        filesMoved = filesMoved,
                                        totalFiles = filesToMove.size,
                                        bytesMoved = bytesMoved,
                                        totalBytes = totalBytes,
                                    )
                                    continue
                                }

                                val tempDest = File(targetOfflineDir, "${srcFile.name}.part")
                                if (tempDest.exists()) tempDest.delete()
                                try {
                                    fileCopier(srcFile, tempDest)
                                    if (!tempDest.isFile || tempDest.length() != expectedLen) {
                                        throw IOException("Copied file size mismatch for ${srcFile.name}")
                                    }
                                    if (destFile.exists()) destFile.delete()
                                    if (!tempDest.renameTo(destFile)) {
                                        throw IOException("Failed to rename ${tempDest.name} to ${destFile.name}")
                                    }
                                    createdOnTarget += destFile
                                } catch (e: Throwable) {
                                    runCatching { if (tempDest.exists()) tempDest.delete() }
                                    throw e
                                }

                                bytesMoved += expectedLen
                                filesMoved++
                                _migrationState.value = StorageMigrationState.Migrating(
                                    target = target,
                                    filesMoved = filesMoved,
                                    totalFiles = filesToMove.size,
                                    bytesMoved = bytesMoved,
                                    totalBytes = totalBytes,
                                )
                            }

                            settingsStore.setStorageLocation(target)
                            _selectedLocation.value = target
                        } catch (e: CancellationException) {
                            // Keep completed renamed copies on the target volume so a WorkManager
                            // retry skips them (same name + length) and continues where this
                            // attempt stopped. Any in-progress `.part` file was already deleted
                            // in the inner catch block. Post-commit cleanup on the next move to
                            // this volume sweeps any unreferenced files if the move is abandoned.
                            throw e
                        } catch (e: Throwable) {
                            // Roll back any newly created target files on a real failure; keep
                            // source & setting untouched.
                            for (f in createdOnTarget) {
                                runCatching { if (f.exists()) f.delete() }
                            }
                            Log.w(TAG, "Storage migration to $target failed: ${e::class.simpleName}: ${e.message}")
                            return@runExclusiveStorageOperation StorageMigrationState.Failed(
                                target,
                                StorageMigrationError.IO_ERROR,
                            )
                        }

                        // Post-commit cleanup runs under NonCancellable so once the new
                        // storage setting has been persisted, handles, stream cache, old
                        // source copies, and any stale target files are always reconciled.
                        withContext(NonCancellable) {
                            try {
                                stopActiveLocalPlayback()
                            } catch (e: Exception) {
                                Log.w(TAG, "post-commit stopActiveLocalPlayback failed: ${e.message}")
                            }
                            runCatching { streamCache.value.switchCacheDirectory(freshTarget.streamCacheDir) }
                                .onFailure { Log.w(TAG, "switchCacheDirectory failed: ${it.message}") }

                            // Clean any leftover `.part` files on target, and when we copied
                            // from an available source, remove any stale unreferenced files
                            // that were already sitting on the target volume.
                            cleanPartialFiles(targetOfflineDir)
                            val oldOfflineDir = sourceDirs?.offlineAudioDir
                            if (oldOfflineDir != null && !sameDirectory(oldOfflineDir, targetOfflineDir)) {
                                val expectedNames = filesToMove.mapTo(HashSet()) { it.name }
                                if (targetOfflineDir.isDirectory) {
                                    targetOfflineDir.listFiles()?.forEach { targetFile ->
                                        if (targetFile.isFile &&
                                            targetFile.name != AndroidStorageVolumeProvider.NO_MEDIA_FILE &&
                                            targetFile.name !in expectedNames
                                        ) {
                                            runCatching { targetFile.delete() }
                                        }
                                    }
                                }
                                if (oldOfflineDir.isDirectory) {
                                    oldOfflineDir.listFiles()?.forEach { oldFile ->
                                        if (oldFile.isFile && oldFile.name != AndroidStorageVolumeProvider.NO_MEDIA_FILE) {
                                            runCatching { oldFile.delete() }
                                        }
                                    }
                                }
                            }

                            runCatching {
                                val (_, postSd) = refreshVolumesInternal()
                                lastReconciledSdAvailable = postSd != null
                            }
                        }
                        StorageMigrationState.Completed(target, filesMoved)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "Storage migration to $target threw unexpectedly: ${e::class.simpleName}: ${e.message}")
                    outcome = StorageMigrationState.Failed(target, StorageMigrationError.IO_ERROR)
                } finally {
                    streamCache.value.setPausedForMigration(false)
                    val finalOutcome = outcome
                    if (finalOutcome != null) {
                        _migrationState.value = finalOutcome
                    } else if (_migrationState.value is StorageMigrationState.Migrating) {
                        _migrationState.value = StorageMigrationState.Idle
                    }
                }
                outcome!!
            }
        }

    fun clearMigrationFeedback() {
        val current = _migrationState.value
        if (current is StorageMigrationState.Completed || current is StorageMigrationState.Failed) {
            _migrationState.value = StorageMigrationState.Idle
        }
    }

    /**
     * Listen for Android external media mount/unmount events so volume status
     * updates immediately when an SD card is inserted or removed.
     */
    fun registerMediaReceiver(context: Context) {
        if (mediaReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onExternalMediaStateChanged()
            }
        }
        runCatching {
            // System storage broadcasts are <protected-broadcast> actions sent by
            // StorageManagerService; RECEIVER_EXPORTED is required across API 26–36.
            ContextCompat.registerReceiver(
                context.applicationContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onSuccess {
            mediaReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "Failed to register storage media receiver: ${it.message}")
        }
    }

    internal fun onExternalMediaStateChanged(): Job = scope.launch {
        try {
            awaitReady()
            val shouldResumeOffline = migrationMutex.withLock {
                val wasSdAvailable = lastReconciledSdAvailable
                val (_, sd) = refreshVolumesInternal()
                val isSdAvailable = sd != null
                lastReconciledSdAvailable = isSdAvailable
                val selected = _selectedLocation.value
                streamCache.value.refreshUsage()
                if (selected == StorageLocation.SD_CARD && !wasSdAvailable && isSdAvailable) {
                    // SD card came back: ensure ExoPlayerStreamCache points at it and
                    // resume any incomplete offline playlists.
                    runCatching {
                        streamCache.value.switchCacheDirectory(sd.streamCacheDir, deleteOldDir = false)
                    }.onFailure { Log.w(TAG, "Failed to reopen stream cache on mounted SD card: ${it.message}") }
                    true
                } else if (selected == StorageLocation.SD_CARD && wasSdAvailable && !isSdAvailable) {
                    // SD card was removed: stop local ExoPlayer handles and release SimpleCache
                    // cleanly without touching internal storage.
                    try {
                        stopActiveLocalPlayback()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "stopActiveLocalPlayback on SD eject failed: ${e.message}")
                    }
                    runCatching {
                        streamCache.value.switchCacheDirectory(null, deleteOldDir = false)
                    }.onFailure { Log.w(TAG, "Failed to release stream cache on SD eject: ${it.message}") }
                    false
                } else {
                    false
                }
            }
            if (shouldResumeOffline) {
                try {
                    offlinePlaylistManager.value.onStorageAvailableAgain()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "onStorageAvailableAgain failed: ${e.message}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "onExternalMediaStateChanged failed: ${e::class.simpleName}")
        }
    }

    private fun cleanPartialFiles(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".part")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun alreadyCopiedBytesOnTarget(files: List<File>, targetOfflineDir: File?): Long {
        if (targetOfflineDir == null || !targetOfflineDir.isDirectory) return 0L
        return files.sumOf { srcFile ->
            val destFile = File(targetOfflineDir, srcFile.name)
            val expectedLen = srcFile.length()
            if (destFile.isFile && destFile.length() == expectedLen) expectedLen else 0L
        }
    }

    private fun sameDirectory(a: File, b: File): Boolean {
        val aCanon = runCatching { a.canonicalFile }.getOrElse { a }
        val bCanon = runCatching { b.canonicalFile }.getOrElse { b }
        return aCanon == bCanon
    }

    private fun dirsFor(
        location: StorageLocation,
        internal: ResolvedStorageDirs,
        sd: ResolvedStorageDirs?,
    ): ResolvedStorageDirs? = when (location) {
        StorageLocation.INTERNAL -> internal
        StorageLocation.SD_CARD -> sd
    }

    private fun listMovableOfflineFiles(dir: File?): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter {
                it.isFile &&
                    it.length() > 0L &&
                    it.name != AndroidStorageVolumeProvider.NO_MEDIA_FILE &&
                    !it.name.endsWith(".part")
            }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /** Intended only for unit tests cleaning up background coroutines. */
    internal fun closeForTests() {
        scope.cancel()
    }
}
