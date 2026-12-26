package com.parachord.shared.offline

import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.resolver.ResolvedSource

/**
 * Download / availability status for a track belonging to one or more
 * playlists marked "Available offline".
 */
enum class OfflineTrackStatus(val storageKey: String) {
    /** Queued to be resolved and downloaded. */
    PENDING("pending"),
    /** Actively downloading audio bytes. */
    DOWNLOADING("downloading"),
    /** Downloaded to persistent offline storage (`fileName` is set). */
    DOWNLOADED("downloaded"),
    /** Already available on-device via a `capabilities.local` resolver (no duplicate copy needed). */
    LOCAL("local"),
    /** No eligible offline-capable resolver matched this track. */
    UNAVAILABLE("unavailable"),
    /** Download failed (network / server error); retryable. */
    FAILED("failed");

    val isReady: Boolean get() = this == DOWNLOADED || this == LOCAL
    val isInFlight: Boolean get() = this == PENDING || this == DOWNLOADING

    companion object {
        fun fromStorage(raw: String?): OfflineTrackStatus =
            entries.firstOrNull { it.storageKey == raw } ?: PENDING
    }
}

/**
 * Persistent record of a track's offline state in `offline_tracks`.
 *
 * [fileName] is always a relative file name (never an absolute path) so iOS
 * container UUID moves never invalidate stored entries.
 */
data class OfflineTrackEntry(
    val trackKey: String,
    val title: String,
    val artist: String,
    val resolver: String,
    val pluginTrackId: String? = null,
    val fileName: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long = 0L,
    val status: OfflineTrackStatus = OfflineTrackStatus.PENDING,
    val errorMessage: String? = null,
    val updatedAt: Long = 0L,
)

/**
 * A verified downloaded offline audio file on disk, ready to play directly
 * without touching the stream cache.
 */
data class OfflineDownloadedFile(
    val trackKey: String,
    val resolver: String,
    val pluginTrackId: String?,
    val fileName: String,
    /** Platform `file://` URI to pass directly to ExoPlayer / AVPlayer. */
    val fileUri: String,
    val sizeBytes: Long,
)

/** Decision from [OfflineRules.pickPlaybackWithOffline]. */
sealed class OfflinePlaybackDecision {
    /** Play the downloaded file directly from local storage (never stream-cached). */
    data class UseDownloaded(val file: OfflineDownloadedFile) : OfflinePlaybackDecision()

    /** Follow normal playback routing (resolver priority / manual selection). */
    data object UseNormal : OfflinePlaybackDecision()
}

/**
 * Aggregated offline status for a single playlist.
 * Safe for Swift bridging (no property named `description` or `hash`).
 */
data class OfflinePlaylistProgress(
    val playlistId: String,
    val enabled: Boolean,
    val totalTracks: Int,
    val readyTracks: Int,
    val downloadedTracks: Int,
    val localTracks: Int,
    val downloadingTracks: Int,
    val unavailableTracks: Int,
    val failedTracks: Int,
    val totalBytes: Long,
    val waitingForWifi: Boolean = false,
) {
    val isComplete: Boolean
        get() = enabled && totalTracks > 0 && downloadingTracks == 0 && readyTracks == totalTracks

    val isSyncing: Boolean
        get() = enabled && downloadingTracks > 0 && !waitingForWifi

    val hasIssues: Boolean
        get() = enabled && downloadingTracks == 0 && (unavailableTracks > 0 || failedTracks > 0)
}

/** Outcome of a platform HTTP download to persistent offline storage. */
data class OfflineDownloadResult(
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String? = null,
)

/**
 * Platform file storage and streaming download contract for offline audio.
 *
 * Implementations MUST store files in persistent app storage (Android
 * `filesDir/offline_audio`, iOS `Application Support/OfflineAudio` excluded
 * from iCloud backup) — NEVER in temporary cache directories — and write
 * atomically via a temporary file rename so partial downloads are never exposed.
 */
interface OfflineAudioIo {
    /**
     * Download [url] into persistent offline storage using [fileNameBase]
     * (without extension, e.g. SHA-256 hex) and return the final relative
     * file name (with extension inferred from response headers via
     * [OfflineRules.extensionForResponse]), byte count, and detected MIME type.
     */
    suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult

    /** True if [fileName] exists on disk and is non-empty. */
    suspend fun exists(fileName: String): Boolean

    /** Size in bytes of [fileName] on disk, or 0 if missing. */
    suspend fun fileSize(fileName: String): Long

    /** Platform `file://` URI for [fileName]. */
    fun fileUri(fileName: String): String

    /** Delete a single file by relative [fileName]; no-op if missing. */
    suspend fun deleteFile(fileName: String)

    /** List all relative file names currently in the offline audio directory. */
    suspend fun listFiles(): List<String>

    /** Delete every file in the offline audio directory. */
    suspend fun clearAll()

    /**
     * True when the currently configured storage volume is mounted and usable.
     * Returns false when e.g. the user selected SD card storage and the card is
     * currently unmounted, so the manager avoids failing or wiping existing rows.
     */
    suspend fun isStorageAvailable(): Boolean = true
}

/**
 * Platform bridge supplying track sources (cached + on-the-fly resolve) to
 * [OfflinePlaylistManager] so offline sync stays 100% shared across Android & iOS.
 */
interface OfflineSourceProvider {
    /**
     * Return all known [ResolvedSource]s for [track], resolving live if needed
     * (at minimum across [eligibleResolvers]). Implementations should return
     * sources including any already-cached matches plus live matches from
     * eligible offline resolvers.
     */
    suspend fun resolveForOffline(
        track: PlaylistTrack,
        eligibleResolvers: Set<String>,
    ): List<ResolvedSource>
}
