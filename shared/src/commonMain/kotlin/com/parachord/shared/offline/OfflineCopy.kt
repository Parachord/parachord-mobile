package com.parachord.shared.offline

import com.parachord.shared.format.countOf
import com.parachord.shared.playback.PlaybackCacheCopy

/**
 * Shared user-facing copy for offline playlists and Settings -> General ->
 * Offline Playback (DESIGN_SYSTEM-compliant: "plugin/service/source", "track"
 * not "song", Unicode ellipsis "…", "Try again").
 */
object OfflineCopy {
    // Playlist detail actions & menu
    const val MAKE_AVAILABLE_OFFLINE = "Make available offline"
    const val REMOVE_OFFLINE = "Remove offline downloads"
    const val AVAILABLE_OFFLINE = "Available offline"
    const val RETRY_DOWNLOADS = "Try again"
    const val WAITING_FOR_WIFI = "Waiting for Wi-Fi"

    // Settings -> General -> Offline Playback
    const val SETTINGS_SECTION_TITLE = "Offline Playback"
    const val SETTINGS_DESCRIPTION =
        "Download tracks from supported services for offline playlists. " +
            "Downloaded tracks play directly from device storage without using the stream cache."
    const val WIFI_ONLY_LABEL = "Download on Wi-Fi only"
    const val WIFI_ONLY_HINT =
        "Pause offline downloads when using mobile data"
    const val PREFER_DOWNLOADED_LABEL = "Prefer downloaded tracks over playback priority"
    const val PREFER_DOWNLOADED_HINT =
        "Play downloaded tracks from device storage even when a higher-priority online service is available"
    const val STORAGE_TITLE = "Offline downloads"
    const val CLEAR_ALL_ACTION = "Remove all"
    const val CLEAR_ALL_CONFIRM_TITLE = "Remove all offline downloads?"
    const val CLEAR_ALL_CONFIRM_BODY =
        "All playlists will stop being available offline and their downloaded audio files will be removed from this device."
    const val CLEAR_ALL_CONFIRM_BUTTON = "Remove all"
    const val CANCEL = "Cancel"
    const val CLEARED_TOAST = "Offline downloads removed"

    /** Concise status line shown under a playlist header while offline is enabled. */
    fun playlistStatusLine(progress: OfflinePlaylistProgress): String {
        if (!progress.enabled) return ""
        if (progress.totalTracks == 0) return AVAILABLE_OFFLINE
        val sizeSuffix = if (progress.totalBytes > 0L) {
            " \u00B7 ${PlaybackCacheCopy.formatBytes(progress.totalBytes)}"
        } else {
            ""
        }
        if (progress.isComplete) {
            return "$AVAILABLE_OFFLINE$sizeSuffix"
        }
        if (progress.waitingForWifi) {
            return if (progress.readyTracks > 0) {
                "$WAITING_FOR_WIFI \u00B7 ${progress.readyTracks} of ${progress.totalTracks}$sizeSuffix"
            } else {
                WAITING_FOR_WIFI
            }
        }
        if (progress.isSyncing) {
            return "Downloading ${progress.readyTracks} of ${progress.totalTracks}\u2026"
        }
        val parts = mutableListOf<String>()
        parts += "${progress.readyTracks} of ${progress.totalTracks} available offline"
        if (progress.failedTracks > 0) {
            parts += "${progress.failedTracks} failed"
        }
        if (progress.unavailableTracks > 0) {
            parts += "${progress.unavailableTracks} unavailable"
        }
        return parts.joinToString(" \u00B7 ") + sizeSuffix
    }

    /** Storage summary shown in Settings -> General -> Offline Playback. */
    fun storageSummary(totalBytes: Long, downloadedTrackCount: Int, offlinePlaylistCount: Int): String {
        if (downloadedTrackCount == 0 && offlinePlaylistCount == 0) {
            return "No offline downloads"
        }
        val tracksLabel = countOf(downloadedTrackCount, "track")
        val playlistsLabel = countOf(offlinePlaylistCount, "playlist")
        return "${PlaybackCacheCopy.formatBytes(totalBytes)} \u00B7 $tracksLabel across $playlistsLabel"
    }
}
