package com.parachord.shared.ios

import com.parachord.shared.backup.BackupRules
import com.parachord.shared.platform.Log
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * Drops this device's derived caches after a restore, on the Kotlin side: the
 * JSON caches every repository and the plug-in library keep in
 * `Library/Caches`. They're rebuilt from the data the restore replaced, so
 * leaving them would hand the restored library the old one's sources, charts
 * and artwork. Which names count is shared with Android
 * ([BackupRules.isDerivedCacheFile]).
 *
 * The Swift shell clears its own image caches (`imgcache`, `localart`) and the
 * resolver cache it owns after the restore returns.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosBackupCaches {

    fun clear() {
        var removed = 0
        for (dir in directories()) {
            val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(dir, null) ?: continue
            @Suppress("UNCHECKED_CAST")
            for (name in names as List<String>) {
                if (!BackupRules.isDerivedCacheFile(name)) continue
                if (NSFileManager.defaultManager.removeItemAtPath("$dir/$name", error = null)) removed++
            }
        }
        Log.i(TAG, "cleared $removed derived cache files")
    }

    private fun directories(): List<String> = listOf(
        cachesDirectory(),
        applicationSupportDirectory(),
    ).filter { it.isNotEmpty() }

    internal fun cachesDirectory(): String = directory(NSCachesDirectory)

    internal fun applicationSupportDirectory(): String = directory(platform.Foundation.NSApplicationSupportDirectory)

    internal fun temporaryDirectory(): String = NSTemporaryDirectory()

    private fun directory(flag: platform.Foundation.NSSearchPathDirectory): String =
        NSSearchPathForDirectoriesInDomains(flag, NSUserDomainMask, true)
            .firstOrNull() as? String ?: ""

    private const val TAG = "IosBackupCaches"
}

/** A `ByteArray` as `NSData`, for writing a backup file. */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
internal fun ByteArray.toNSData(): NSData = memScoped {
    NSData.create(bytes = allocArrayOf(this@toNSData), length = this@toNSData.size.toULong())
}

/** `NSData` as a `ByteArray`, for reading a backup file. */
@OptIn(ExperimentalForeignApi::class)
internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return out
}

/** Reads a file's bytes, or null when it can't be opened. */
@OptIn(ExperimentalForeignApi::class)
internal fun readFileBytes(path: String): ByteArray? =
    NSData.dataWithContentsOfFile(path)?.toByteArray()

/** Writes [bytes] to [path]; false when it couldn't be written. */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
internal fun writeFileBytes(path: String, bytes: ByteArray): Boolean =
    bytes.toNSData().writeToFile(path, atomically = true)
