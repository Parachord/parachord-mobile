package com.parachord.shared.ios

import com.parachord.shared.platform.Log
import com.parachord.shared.playback.PlaybackCacheCopy
import com.parachord.shared.playback.StreamCacheIo
import com.parachord.shared.playback.StreamCacheMode
import com.parachord.shared.playback.StreamCachePiece
import com.parachord.shared.playback.StreamCacheStart
import com.parachord.shared.playback.StreamCacheStore
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile

/**
 * Swift-facing stream cache (#974): the shared [StreamCacheStore] over `Library/Caches/StreamCache`.
 * Swift writes the audio bytes (`AVAssetResourceLoader`); this tracks and evicts them.
 *
 * Every suspend function is `@Throws(Throwable::class)` yet never throws for cache I/O or
 * settings failures (an uncaught exception crossing a Swift-bridged suspend aborts the
 * process): it logs without any URL or key text and returns a safe fallback. Long values
 * arrive in Swift as Int64. Pieces come back as `[StreamCachePiece]` (start, end, onDisk).
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosStreamCache internal constructor(
    private val store: StreamCacheStore,
    private val directory: String,
    private val scope: CoroutineScope,
) {
    /** Library/Caches/StreamCache, created on first use. */
    val directoryPath: String get() { ensureDirectory(); return directory }

    @Throws(Throwable::class)
    suspend fun sweepOrphans() = guarded("sweep", Unit) {
        ensureDirectory()
        val keep = store.indexedFileNames()
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, null)
            ?.mapNotNull { it as? String } ?: return@guarded
        for (name in names) {
            if (name.endsWith(".bin") && name !in keep) {
                NSFileManager.defaultManager.removeItemAtPath("$directory/$name", null)
            }
        }
    }

    @Throws(Throwable::class)
    suspend fun keyFor(resolver: String, url: String, trackId: String): String? =
        guarded("keyFor", null) { store.keyFor(resolver, url, trackId.ifEmpty { null }) }

    @Throws(Throwable::class)
    suspend fun begin(key: String): StreamCacheStart =
        guarded("begin", StreamCacheStart(null, null, null, store.fileName(key))) { store.begin(key) }

    fun filePath(fileName: String): String = "$directory/$fileName"

    @Throws(Throwable::class)
    suspend fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece> =
        guarded("plan", listOf(StreamCachePiece(offset, offset + length, false))) {
            store.plan(key, offset, length)
        }

    @Throws(Throwable::class)
    suspend fun recordWritten(key: String, start: Long, end: Long) =
        guarded("recordWritten", Unit) { store.recordWritten(key, start, end) }

    /** [totalLength] -1 means unknown. */
    @Throws(Throwable::class)
    suspend fun setInfo(key: String, totalLength: Long, contentType: String?, sequential: Boolean) =
        guarded("setInfo", Unit) {
            store.setInfo(
                key,
                totalLength.takeIf { it >= 0L },
                contentType,
                if (sequential) StreamCacheMode.SEQUENTIAL else StreamCacheMode.RANGED,
            )
        }

    @Throws(Throwable::class)
    suspend fun recordComplete(key: String, totalLength: Long, contentType: String?) =
        guarded("recordComplete", Unit) { store.recordComplete(key, totalLength, contentType) }

    @Throws(Throwable::class)
    suspend fun discard(key: String) = guarded("discard", Unit) { store.discard(key) }

    @Throws(Throwable::class)
    suspend fun end(key: String) = guarded("end", Unit) { store.end(key) }

    @Throws(Throwable::class)
    suspend fun clear() = guarded("clear", Unit) { store.clear() }

    @Throws(Throwable::class)
    suspend fun setEnabled(on: Boolean) = guarded("setEnabled", Unit) { store.setEnabled(on) }

    @Throws(Throwable::class)
    suspend fun setMaxBytes(bytes: Long) = guarded("setMaxBytes", Unit) { store.setMaxBytes(bytes) }

    /** The shared usage line, e.g. "12.3 MB of 250 MB". */
    fun usageText(): String =
        PlaybackCacheCopy.usageSummary(store.usageBytes.value, store.maxBytes.value)

    /** Fires when the enabled switch, the size limit or the usage changes. */
    fun watch(onChange: () -> Unit): Cancellable =
        FlowWatcher(scope).watch(
            combine(store.enabled, store.maxBytes, store.usageBytes) { a, b, c -> listOf(a, b, c) },
        ) { onChange() }

    private fun ensureDirectory() {
        val fm = NSFileManager.defaultManager
        if (fm.fileExistsAtPath(directory)) return
        @Suppress("UNCHECKED_CAST")
        fm.createDirectoryAtPath(
            directory,
            withIntermediateDirectories = true,
            attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication),
            error = null,
        )
    }

    private suspend fun <T> guarded(op: String, fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosStreamCache", "$op failed: ${e::class.simpleName}")
        fallback
    }

    companion object {
        internal fun directoryPathDefault(): String {
            val caches = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
                .firstOrNull() as? String) ?: NSTemporaryDirectory()
            return "$caches/StreamCache"
        }

        internal fun create(settings: com.parachord.shared.settings.SettingsStore, scope: CoroutineScope): IosStreamCache {
            val dir = directoryPathDefault()
            val store = StreamCacheStore(settings, FileIo(dir), scope)
            return IosStreamCache(store, dir, scope)
        }
    }

    /** [StreamCacheIo] over NSFileManager. A missing index reads as null. */
    private class FileIo(private val dir: String) : StreamCacheIo {
        private val indexPath get() = "$dir/index.json"

        override suspend fun readIndex(): String? {
            val data: NSData = NSData.dataWithContentsOfFile(indexPath) ?: return null
            @Suppress("CAST_NEVER_SUCCEEDS")
            return NSString.create(data = data, encoding = NSUTF8StringEncoding) as? String
        }

        override suspend fun writeIndex(json: String) {
            ensure()
            @Suppress("CAST_NEVER_SUCCEEDS")
            val data = (json as NSString).dataUsingEncoding(NSUTF8StringEncoding)
            data?.writeToFile(indexPath, atomically = true)
        }

        override suspend fun deleteFile(name: String) {
            NSFileManager.defaultManager.removeItemAtPath("$dir/$name", null)
        }

        override suspend fun clearFiles() {
            NSFileManager.defaultManager.removeItemAtPath(dir, null)
            ensure()
        }

        private fun ensure() {
            val fm = NSFileManager.defaultManager
            if (fm.fileExistsAtPath(dir)) return
            fm.createDirectoryAtPath(
                dir,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication),
                error = null,
            )
        }
    }
}
