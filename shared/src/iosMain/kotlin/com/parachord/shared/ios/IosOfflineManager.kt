package com.parachord.shared.ios

import com.parachord.shared.offline.OfflineCopy
import com.parachord.shared.offline.OfflinePlaybackDecision
import com.parachord.shared.offline.OfflinePlaylistManager
import com.parachord.shared.offline.OfflinePlaylistProgress
import com.parachord.shared.platform.Log
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine

/**
 * Flat Swift-friendly DTO representing a verified downloaded offline file to
 * play directly through `AVPlayer` with `cacheKey: nil` (never stream-cached).
 */
data class IosOfflinePlaybackPick(
    val resolver: String,
    val filePath: String,
    val fileUri: String,
)

/**
 * Swift-facing facade over the shared [OfflinePlaylistManager] (mirroring [IosStreamCache]).
 *
 * Every suspend function carries `@Throws(Throwable::class)` and guards against
 * unexpected I/O exceptions so no uncaught Kotlin exception aborts the process
 * across the Swift bridge.
 */
class IosOfflineManager internal constructor(
    private val manager: OfflinePlaylistManager,
    private val audioIo: IosOfflineAudioIo,
    private val settingsStore: SettingsStore,
    private val scope: CoroutineScope,
) {
    /** Start watching playlist track changes and sweep orphaned offline files. */
    fun start() = manager.start()

    @Throws(Throwable::class)
    suspend fun setPlaylistOffline(playlistId: String, enabled: Boolean) =
        guarded("setPlaylistOffline", Unit) { manager.setPlaylistOffline(playlistId, enabled) }

    @Throws(Throwable::class)
    suspend fun retryPlaylist(playlistId: String) =
        guarded("retryPlaylist", Unit) { manager.retryPlaylist(playlistId) }

    @Throws(Throwable::class)
    suspend fun playlistProgress(playlistId: String): OfflinePlaylistProgress =
        guarded(
            "playlistProgress",
            OfflinePlaylistProgress(
                playlistId = playlistId,
                enabled = false,
                totalTracks = 0,
                readyTracks = 0,
                downloadedTracks = 0,
                localTracks = 0,
                downloadingTracks = 0,
                unavailableTracks = 0,
                failedTracks = 0,
                totalBytes = 0L,
            ),
        ) { manager.getPlaylistProgress(playlistId) }

    fun statusLine(progress: OfflinePlaylistProgress): String =
        OfflineCopy.playlistStatusLine(progress)

    fun isPlaylistOffline(playlistId: String): Boolean =
        playlistId in manager.offlinePlaylistIds.value

    fun offlinePlaylistIds(): List<String> =
        manager.offlinePlaylistIds.value.toList()

    @Throws(Throwable::class)
    suspend fun preferDownloadedOverPriority(): Boolean =
        guarded("preferDownloadedOverPriority", true) { settingsStore.getPreferDownloadedOverPriority() }

    @Throws(Throwable::class)
    suspend fun setPreferDownloadedOverPriority(prefer: Boolean) =
        guarded("setPreferDownloadedOverPriority", Unit) { settingsStore.setPreferDownloadedOverPriority(prefer) }

    @Throws(Throwable::class)
    suspend fun wifiOnly(): Boolean =
        guarded("wifiOnly", true) { settingsStore.getOfflineWifiOnly() }

    @Throws(Throwable::class)
    suspend fun setWifiOnly(wifiOnly: Boolean) =
        guarded("setWifiOnly", Unit) { settingsStore.setOfflineWifiOnly(wifiOnly) }

    fun storageSummaryText(): String = OfflineCopy.storageSummary(
        totalBytes = manager.totalStorageBytes.value,
        downloadedTrackCount = manager.downloadedTrackCount.value,
        offlinePlaylistCount = manager.offlinePlaylistIds.value.size,
    )

    fun hasOfflineDownloads(): Boolean =
        manager.totalStorageBytes.value > 0L ||
            manager.downloadedTrackCount.value > 0 ||
            manager.offlinePlaylistIds.value.isNotEmpty()

    @Throws(Throwable::class)
    suspend fun clearAllDownloads() =
        guarded("clearAllDownloads", Unit) { manager.clearAllDownloads() }

    /**
     * Decide whether playback should use a verified downloaded file on disk.
     * Returns null when normal online routing should proceed.
     */
    @Throws(Throwable::class)
    suspend fun pickPlayback(
        title: String,
        artist: String,
        topRankedResolver: String?,
        online: Boolean,
        isManualSwitch: Boolean,
    ): IosOfflinePlaybackPick? = guarded("pickPlayback", null) {
        when (val d = manager.pickPlayback(title, artist, topRankedResolver, online, isManualSwitch)) {
            is OfflinePlaybackDecision.UseDownloaded -> IosOfflinePlaybackPick(
                resolver = d.file.resolver,
                filePath = audioIo.filePath(d.file.fileName),
                fileUri = d.file.fileUri,
            )
            OfflinePlaybackDecision.UseNormal -> null
        }
    }

    /** Look up a verified downloaded file on disk (for fallback or stream-cache bypass). */
    @Throws(Throwable::class)
    suspend fun downloadedFile(title: String, artist: String): IosOfflinePlaybackPick? =
        guarded("downloadedFile", null) {
            val f = manager.downloadedFileFor(title, artist) ?: return@guarded null
            IosOfflinePlaybackPick(
                resolver = f.resolver,
                filePath = audioIo.filePath(f.fileName),
                fileUri = f.fileUri,
            )
        }

    /** Fires when offline playlist set, downloads, storage usage, or preference changes. */
    fun watch(onChange: () -> Unit): Cancellable =
        FlowWatcher(scope).watch(
            combine(
                manager.offlinePlaylistIds,
                manager.offlineTracks,
                settingsStore.preferDownloadedOverPriorityFlow,
                settingsStore.offlineWifiOnlyFlow,
            ) { a, b, c, d -> listOf(a, b, c, d) },
        ) { onChange() }

    /** Fires whenever [playlistId]'s offline progress changes. */
    fun watchPlaylist(playlistId: String, onChange: (OfflinePlaylistProgress) -> Unit): Cancellable =
        FlowWatcher(scope).watch(manager.observePlaylistProgress(playlistId)) { value ->
            (value as? OfflinePlaylistProgress)?.let(onChange)
        }

    private suspend fun <T> guarded(op: String, fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosOfflineManager", "$op failed: ${e::class.simpleName}")
        fallback
    }
}
