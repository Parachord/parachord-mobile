package com.parachord.android.playback.storage

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import com.parachord.android.playback.cache.ExoPlayerStreamCache
import com.parachord.android.playback.offline.AndroidOfflineAudioIo
import com.parachord.shared.platform.Log
import com.parachord.shared.storage.StorageLocation
import com.parachord.shared.storage.StorageVolumeStatus
import java.io.File

/** Resolved app-specific directories and capacity for one Android storage volume. */
data class ResolvedStorageDirs(
    val location: StorageLocation,
    val offlineAudioDir: File,
    val streamCacheDir: File,
    val freeBytes: Long,
    val totalBytes: Long,
) {
    fun toStatus(): StorageVolumeStatus = StorageVolumeStatus(
        location = location,
        available = true,
        freeBytes = freeBytes,
        totalBytes = totalBytes,
    )
}

/**
 * Abstraction over Android storage volume discovery so [AndroidStorageLocationManager]
 * can be unit-tested on JVM without physical SD cards.
 */
interface StorageVolumeProvider {
    /** App-specific internal storage directories (`filesDir` / `cacheDir`). */
    fun internalVolume(): ResolvedStorageDirs

    /**
     * App-specific directories on a mounted removable SD card
     * (`getExternalFilesDirs(null)` / `getExternalCacheDirs()`), or `null`
     * when no removable SD card is mounted and writable.
     */
    fun sdCardVolume(): ResolvedStorageDirs?
}

/**
 * Android 8+ (API 26+) Scoped-Storage-compliant volume provider.
 *
 * Uses app-specific external storage (`Android/data/<pkg>/files/` and
 * `Android/data/<pkg>/cache/`) on removable SD cards — requires zero runtime
 * storage permissions and automatically cleans up on uninstall.
 */
class AndroidStorageVolumeProvider(
    context: Context,
) : StorageVolumeProvider {

    companion object {
        private const val TAG = "AndroidStorageVolumeProvider"
        internal const val NO_MEDIA_FILE = ".nomedia"

        /**
         * Ensure [dir] exists and contains a `.nomedia` marker so Android's
         * MediaStore (and Parachord's own `MediaScanner`) never ingests cached
         * or offline-downloaded tracks into the user's Local Files library.
         */
        fun ensureDirWithNoMedia(dir: File): File {
            if (!dir.exists()) dir.mkdirs()
            runCatching {
                val noMedia = File(dir, NO_MEDIA_FILE)
                if (!noMedia.exists()) noMedia.createNewFile()
            }
            return dir
        }

        internal fun statBytes(dir: File): Pair<Long, Long> {
            val target = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() }
                ?: return 0L to 0L
            return runCatching {
                val stat = StatFs(target.absolutePath)
                stat.availableBytes.coerceAtLeast(0L) to stat.totalBytes.coerceAtLeast(0L)
            }.getOrDefault(0L to 0L)
        }
    }

    private val appContext = context.applicationContext

    override fun internalVolume(): ResolvedStorageDirs {
        val offlineDir = File(appContext.filesDir, AndroidOfflineAudioIo.DIRECTORY_NAME)
        val cacheDir = File(appContext.cacheDir, ExoPlayerStreamCache.CACHE_DIR_NAME)
        val (free, total) = statBytes(appContext.filesDir)
        return ResolvedStorageDirs(
            location = StorageLocation.INTERNAL,
            offlineAudioDir = offlineDir,
            streamCacheDir = cacheDir,
            freeBytes = free,
            totalBytes = total,
        )
    }

    override fun sdCardVolume(): ResolvedStorageDirs? {
        val externalFilesDirs = runCatching { appContext.getExternalFilesDirs(null) }.getOrNull()
            ?: return null
        if (externalFilesDirs.size <= 1) return null

        val externalCacheDirs = runCatching { appContext.getExternalCacheDirs() }.getOrNull()
            ?: emptyArray()
        val storageManager = runCatching {
            appContext.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        }.getOrNull()

        // Index 0 is primary shared external storage (emulated internal flash on
        // modern Android devices). Secondary entries (index >= 1) are removable
        // volumes such as microSD cards.
        for (idx in 1 until externalFilesDirs.size) {
            val filesRoot = externalFilesDirs[idx] ?: continue
            if (!isMountedRemovableVolume(filesRoot, storageManager)) continue

            val filesUuid = runCatching { storageManager?.getStorageVolume(filesRoot)?.uuid }.getOrNull()
            val matchingCacheRoot = findMatchingCacheRoot(
                preferredIndex = idx,
                filesRoot = filesRoot,
                filesUuid = filesUuid,
                externalCacheDirs = externalCacheDirs,
                storageManager = storageManager,
            )

            // Ensure the app-specific files root exists so StatFs and writes succeed.
            runCatching { if (!filesRoot.exists()) filesRoot.mkdirs() }
            if (!filesRoot.exists() || !filesRoot.canWrite()) continue

            val (free, total) = statBytes(filesRoot)
            val cacheParent = matchingCacheRoot ?: File(filesRoot, "cache")
            return ResolvedStorageDirs(
                location = StorageLocation.SD_CARD,
                offlineAudioDir = File(filesRoot, AndroidOfflineAudioIo.DIRECTORY_NAME),
                streamCacheDir = File(cacheParent, ExoPlayerStreamCache.CACHE_DIR_NAME),
                freeBytes = free,
                totalBytes = total,
            )
        }
        return null
    }

    private fun isMountedRemovableVolume(dir: File, storageManager: StorageManager?): Boolean {
        val volume = runCatching { storageManager?.getStorageVolume(dir) }.getOrNull()
        if (volume != null) {
            if (!volume.isRemovable || volume.isPrimary) return false
            if (volume.state != Environment.MEDIA_MOUNTED) return false
            return true
        }
        return runCatching {
            Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED &&
                Environment.isExternalStorageRemovable(dir) &&
                !Environment.isExternalStorageEmulated(dir)
        }.onFailure {
            Log.w(TAG, "Failed to inspect storage volume: ${it.message}")
        }.getOrDefault(false)
    }

    private fun findMatchingCacheRoot(
        preferredIndex: Int,
        filesRoot: File,
        filesUuid: String?,
        externalCacheDirs: Array<File?>,
        storageManager: StorageManager?,
    ): File? {
        fun matches(candidate: File?): Boolean {
            if (candidate == null) return false
            if (!isMountedRemovableVolume(candidate, storageManager)) return false
            if (filesUuid != null) {
                val candUuid = runCatching { storageManager?.getStorageVolume(candidate)?.uuid }.getOrNull()
                if (candUuid != null && candUuid != filesUuid) return false
            }
            return true
        }

        val indexed = externalCacheDirs.getOrNull(preferredIndex)
        if (matches(indexed)) return indexed

        // Fallback: scan secondary cache dirs for the same storage volume UUID.
        if (filesUuid != null) {
            for (i in 1 until externalCacheDirs.size) {
                val cand = externalCacheDirs[i]
                if (matches(cand)) return cand
            }
        }
        // If Android didn't expose a matching external cache dir, keep cache inside
        // the SD card's app-specific files directory rather than internal flash.
        return File(filesRoot, "cache")
    }
}
