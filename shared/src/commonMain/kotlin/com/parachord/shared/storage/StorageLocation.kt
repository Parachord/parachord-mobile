package com.parachord.shared.storage

import com.parachord.shared.playback.PlaybackCacheCopy

/**
 * Storage volume used for both the stream cache and offline playlist downloads.
 *
 * Currently selectable on Android (Internal storage vs removable SD card);
 * shared models, decision rules, settings key, and copy live in `commonMain`
 * so both platforms share one contract.
 */
enum class StorageLocation(val key: String) {
    INTERNAL("internal"),
    SD_CARD("sd_card"),
    ;

    companion object {
        val DEFAULT: StorageLocation = INTERNAL

        fun fromKey(raw: String?): StorageLocation =
            entries.firstOrNull { it.key == raw } ?: DEFAULT
    }
}

/** Availability and capacity snapshot for a candidate storage volume. */
data class StorageVolumeStatus(
    val location: StorageLocation,
    val available: Boolean,
    val freeBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

/** Outcome of pre-flight checks before switching storage locations. */
sealed class StorageSwitchDecision {
    /** The requested volume is already selected. */
    data object AlreadySelected : StorageSwitchDecision()

    /** The requested volume is not mounted or writable. */
    data object TargetUnavailable : StorageSwitchDecision()

    /** The requested volume does not have enough free space for existing offline downloads. */
    data class InsufficientSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : StorageSwitchDecision()

    /** Ready to switch (and move existing offline downloads if [bytesToMove] > 0). */
    data class Ready(
        val bytesToMove: Long,
        val filesToMove: Int,
        val willClearStreamCache: Boolean,
        val sourceAvailable: Boolean,
    ) : StorageSwitchDecision()
}

/** Typed failure reasons for a storage location migration. */
enum class StorageMigrationError {
    TARGET_UNAVAILABLE,
    INSUFFICIENT_SPACE,
    IO_ERROR,
}

/** Live migration state observed by Settings UI. */
sealed class StorageMigrationState {
    data object Idle : StorageMigrationState()

    data class Migrating(
        val target: StorageLocation,
        val filesMoved: Int,
        val totalFiles: Int,
        val bytesMoved: Long,
        val totalBytes: Long,
    ) : StorageMigrationState()

    data class Completed(
        val target: StorageLocation,
        val filesMoved: Int,
    ) : StorageMigrationState()

    data class Failed(
        val target: StorageLocation,
        val reason: StorageMigrationError,
        val requiredBytes: Long = 0L,
        val availableBytes: Long = 0L,
    ) : StorageMigrationState()
}

/** Pure, platform-agnostic decision rules for switching storage locations. */
object StorageLocationRules {
    /**
     * Free-space headroom required above the moved download bytes so a
     * migration never fills the destination volume to 0 bytes.
     */
    const val SAFETY_MARGIN_BYTES: Long = 32L * 1024L * 1024L

    /** Scale ceiling for byte-weighted foreground notification progress bars. */
    const val PROGRESS_PERMILLE_MAX: Int = 1000

    /**
     * Compute additional free space required on the destination volume for a
     * migration, excluding files that already exist intact on the target (e.g.
     * from a previously cancelled WorkManager attempt). Returns `0L` when all
     * bytes are already present on the destination.
     */
    fun remainingRequiredBytes(
        totalBytes: Long,
        alreadyOnTargetBytes: Long = 0L,
    ): Long {
        val remaining = (totalBytes.coerceAtLeast(0L) - alreadyOnTargetBytes.coerceAtLeast(0L))
            .coerceAtLeast(0L)
        return if (remaining > 0L) remaining + SAFETY_MARGIN_BYTES else 0L
    }

    /**
     * Scale byte migration progress into `0..1000` so multi-GB transfers never
     * overflow 32-bit `Int` progress APIs. Returns `null` when [totalBytes] is
     * unknown (`<= 0L`) so callers render an indeterminate indicator.
     */
    fun migrationProgressPermille(bytesMoved: Long, totalBytes: Long): Int? {
        if (totalBytes <= 0L) return null
        val clamped = bytesMoved.coerceIn(0L, totalBytes)
        return ((clamped.toDouble() / totalBytes.toDouble()) * PROGRESS_PERMILLE_MAX)
            .toInt()
            .coerceIn(0, PROGRESS_PERMILLE_MAX)
    }

    /**
     * Evaluate whether the user can switch from [current] to [target] given
     * [targetStatus], whether the source volume is currently mounted, and the
     * size of existing offline downloads / stream cache.
     *
     * Pass [alreadyOnTargetBytes] when resuming an interrupted migration so
     * files already copied onto the destination volume are not double-counted
     * against remaining free space.
     */
    fun evaluateSwitch(
        current: StorageLocation,
        target: StorageLocation,
        targetStatus: StorageVolumeStatus,
        sourceAvailable: Boolean,
        offlineBytesToMove: Long,
        offlineFilesToMove: Int,
        streamCacheBytes: Long,
        alreadyOnTargetBytes: Long = 0L,
    ): StorageSwitchDecision {
        if (current == target) return StorageSwitchDecision.AlreadySelected
        if (!targetStatus.available) return StorageSwitchDecision.TargetUnavailable

        val safeOfflineBytes = if (sourceAvailable) offlineBytesToMove.coerceAtLeast(0L) else 0L
        val safeOfflineFiles = if (sourceAvailable) offlineFilesToMove.coerceAtLeast(0) else 0

        val required = remainingRequiredBytes(
            totalBytes = safeOfflineBytes,
            alreadyOnTargetBytes = if (sourceAvailable) alreadyOnTargetBytes else 0L,
        )
        if (required > 0L && targetStatus.freeBytes < required) {
            return StorageSwitchDecision.InsufficientSpace(
                requiredBytes = required,
                availableBytes = targetStatus.freeBytes.coerceAtLeast(0L),
            )
        }

        return StorageSwitchDecision.Ready(
            bytesToMove = safeOfflineBytes,
            filesToMove = safeOfflineFiles,
            willClearStreamCache = streamCacheBytes > 0L,
            sourceAvailable = sourceAvailable,
        )
    }

    /**
     * True when the user's selected storage volume (e.g. SD card) is currently
     * unmounted or missing.
     */
    fun isSelectedUnavailable(
        selected: StorageLocation,
        internalStatus: StorageVolumeStatus,
        sdCardStatus: StorageVolumeStatus,
    ): Boolean = when (selected) {
        StorageLocation.INTERNAL -> !internalStatus.available
        StorageLocation.SD_CARD -> !sdCardStatus.available
    }
}

/**
 * Shared user-facing copy for Settings -> General -> Storage.
 * Follows DESIGN_SYSTEM.md: Unicode ellipsis ("…"), "track" not "song", no raw error text.
 */
object StorageLocationCopy {
    const val SECTION_TITLE = "Storage"
    const val SUMMARY = "Choose where stream cache and offline downloads are stored."
    const val INTERNAL_LABEL = "Internal storage"
    const val SD_CARD_LABEL = "SD card"
    const val SD_CARD_NOT_DETECTED = "Not detected"
    const val VOLUME_UNAVAILABLE = "Unavailable"
    const val SD_CARD_UNAVAILABLE_NOTICE =
        "SD card is not available. Offline downloads and stream caching are paused until the SD card is reinserted, or you can switch back to internal storage."
    const val INTERNAL_UNAVAILABLE_NOTICE =
        "Internal storage is currently unavailable. Offline downloads and stream caching are paused."

    fun unavailableNotice(selected: StorageLocation): String = when (selected) {
        StorageLocation.SD_CARD -> SD_CARD_UNAVAILABLE_NOTICE
        StorageLocation.INTERNAL -> INTERNAL_UNAVAILABLE_NOTICE
    }

    const val CONFIRM_MOVE_BUTTON = "Move"
    const val CONFIRM_SWITCH_BUTTON = "Switch"
    const val CANCEL = "Cancel"
    const val OK = "OK"
    const val INSUFFICIENT_SPACE_TITLE = "Not enough free space"

    fun locationName(location: StorageLocation): String = when (location) {
        StorageLocation.INTERNAL -> INTERNAL_LABEL
        StorageLocation.SD_CARD -> SD_CARD_LABEL
    }

    fun locationLowerName(location: StorageLocation): String = when (location) {
        StorageLocation.INTERNAL -> "internal storage"
        StorageLocation.SD_CARD -> "SD card"
    }

    fun volumeSubtitle(status: StorageVolumeStatus): String {
        if (!status.available) {
            return if (status.location == StorageLocation.SD_CARD) {
                SD_CARD_NOT_DETECTED
            } else {
                VOLUME_UNAVAILABLE
            }
        }
        return "${PlaybackCacheCopy.formatBytes(status.freeBytes.coerceAtLeast(0L))} available"
    }

    fun confirmTitle(target: StorageLocation, hasDownloadsToMove: Boolean): String =
        if (hasDownloadsToMove) {
            "Move storage to ${locationLowerName(target)}?"
        } else {
            "Switch storage to ${locationLowerName(target)}?"
        }

    fun confirmBody(target: StorageLocation, decision: StorageSwitchDecision.Ready): String {
        val targetPhrase = locationLowerName(target)
        return when {
            decision.bytesToMove > 0L && decision.sourceAvailable -> {
                val moveSentence =
                    "${PlaybackCacheCopy.formatBytes(decision.bytesToMove)} of offline downloads will be moved to $targetPhrase."
                if (decision.willClearStreamCache) {
                    "$moveSentence The stream cache will be cleared and rebuilt there."
                } else {
                    moveSentence
                }
            }
            !decision.sourceAvailable ->
                "The previous storage is currently unavailable, so existing offline downloads cannot be moved. " +
                    "Offline playlists will be re-downloaded to $targetPhrase, and the stream cache will use $targetPhrase."
            decision.willClearStreamCache ->
                "Future offline downloads and stream cache will be stored on $targetPhrase. " +
                    "The existing stream cache will be cleared."
            else ->
                "Future offline downloads and stream cache will be stored on $targetPhrase."
        }
    }

    const val MIGRATION_CHANNEL_NAME = "Storage migration"

    fun migratingLabel(state: StorageMigrationState.Migrating): String =
        if (state.totalFiles > 0) {
            "Moving downloads (${state.filesMoved} of ${state.totalFiles})\u2026"
        } else {
            "Switching storage\u2026"
        }

    fun migrationNotificationSubtitle(state: StorageMigrationState.Migrating): String {
        val targetPhrase = locationLowerName(state.target)
        return if (state.totalBytes > 0L) {
            "${PlaybackCacheCopy.formatBytes(state.bytesMoved.coerceAtLeast(0L))} of " +
                "${PlaybackCacheCopy.formatBytes(state.totalBytes)} to $targetPhrase"
        } else {
            "Preparing $targetPhrase\u2026"
        }
    }

    fun insufficientSpaceMessage(
        requiredBytes: Long,
        availableBytes: Long,
        target: StorageLocation,
    ): String =
        "Not enough free space on ${locationLowerName(target)}. " +
            "Need ${PlaybackCacheCopy.formatBytes(requiredBytes)}, but only " +
            "${PlaybackCacheCopy.formatBytes(availableBytes)} is available."

    fun completedToast(target: StorageLocation): String =
        "Storage location set to ${locationLowerName(target)}"

    fun errorToast(
        error: StorageMigrationError,
        target: StorageLocation,
        requiredBytes: Long = 0L,
        availableBytes: Long = 0L,
    ): String = when (error) {
        StorageMigrationError.TARGET_UNAVAILABLE ->
            "${locationName(target)} is not available"
        StorageMigrationError.INSUFFICIENT_SPACE ->
            insufficientSpaceMessage(requiredBytes, availableBytes, target)
        StorageMigrationError.IO_ERROR ->
            "Could not move downloads to ${locationLowerName(target)}. Your existing downloads were kept where they were."
    }
}
