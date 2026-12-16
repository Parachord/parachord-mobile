package com.parachord.shared.playback

import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.playlist.sha256Hex
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Platform file access for the stream cache. Implemented in Swift on iOS. */
interface StreamCacheIo {
    suspend fun readIndex(): String?
    suspend fun writeIndex(json: String)
    suspend fun deleteFile(name: String)
    suspend fun clearFiles()

    /** Names of the cache's `.bin` files on disk. */
    suspend fun listFiles(): List<String>
}

data class StreamCacheStart(
    val totalLength: Long?,
    val contentType: String?,
    val mode: StreamCacheMode?,
    val fileName: String,
)

/**
 * Coordinates the stream cache for a play: the saved index, active keys, eviction to the
 * size limit and the settings. A [Mutex] guards the index. File bytes are written by the
 * platform; this class only tracks them.
 */
class StreamCacheStore(
    private val settings: SettingsStore,
    private val io: StreamCacheIo,
    private val scope: CoroutineScope,
    private val now: () -> Long = { currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var index: StreamCacheIndex? = null
    private val activeCounts = mutableMapOf<String, Int>()
    private val beginGenerations = mutableMapOf<String, Int>()
    private var generation = 0
    private var saveJob: Job? = null

    private val _usageBytes = MutableStateFlow(0L)
    val usageBytes: StateFlow<Long> = _usageBytes.asStateFlow()

    private val _enabled = MutableStateFlow(DEFAULT_STREAM_CACHE_ENABLED)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _maxBytes = MutableStateFlow(PlaybackCacheLimitPreset.DEFAULT.bytes)
    val maxBytes: StateFlow<Long> = _maxBytes.asStateFlow()

    init {
        scope.launch { settings.streamCacheEnabled.collect { _enabled.value = it } }
        scope.launch { settings.streamCacheMaxBytes.collect { _maxBytes.value = it } }
    }

    fun fileName(key: String): String = sha256Hex(key) + ".bin"

    /** The shared key when the cache is on and the resolver is supported; otherwise null. */
    suspend fun keyFor(resolver: String?, url: String, trackId: String?): String? {
        val current = settings.getStreamCacheSettings()
        _enabled.value = current.enabled
        if (!current.enabled) return null
        return PlaybackCacheRules.buildStreamCacheKey(resolver, url, trackId)
    }

    /** A null `mode` in the result means new or unknown: probe the server, or pass through. */
    suspend fun begin(key: String): StreamCacheStart = mutex.withLock {
        val idx = loaded()
        beginGenerations[key] = generation
        val alreadyActive = (activeCounts[key] ?: 0) > 0
        activeCounts[key] = (activeCounts[key] ?: 0) + 1
        val file = fileName(key)
        val e = idx.entry(key)
        if (!alreadyActive && e != null && e.mode == StreamCacheMode.SEQUENTIAL && !e.complete) {
            // A partial whole-file download can't be resumed: drop it, remember the mode.
            // Not while another session on this key is still writing the file.
            idx.remove(key)
            safely { io.deleteFile(file) }
            idx.setInfo(key, null, e.contentType, StreamCacheMode.SEQUENTIAL)
            idx.touch(key, now())
            changed(idx)
            return@withLock StreamCacheStart(null, e.contentType, StreamCacheMode.SEQUENTIAL, file)
        }
        idx.touch(key, now())
        if (e != null) scheduleSave(idx)
        StreamCacheStart(e?.totalLength, e?.contentType, e?.mode, file)
    }

    suspend fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece> = mutex.withLock {
        loaded().plan(key, offset, length)
    }

    suspend fun recordWritten(key: String, start: Long, end: Long) = mutex.withLock {
        val idx = loaded()
        if (stale(key)) return@withLock
        if (idx.entry(key)?.mode == null) return@withLock
        idx.recordWritten(key, start, end)
        changed(idx)
    }

    suspend fun setInfo(key: String, totalLength: Long?, contentType: String?, mode: StreamCacheMode) =
        mutex.withLock {
            val idx = loaded()
            if (stale(key)) return@withLock
            idx.setInfo(key, totalLength, contentType, mode)
            changed(idx)
        }

    suspend fun recordComplete(key: String, totalLength: Long, contentType: String?) = mutex.withLock {
        val idx = loaded()
        if (stale(key) || totalLength <= 0L) return@withLock
        idx.recordComplete(key, totalLength, contentType)
        changed(idx)
    }

    suspend fun discard(key: String) = mutex.withLock {
        val idx = loaded()
        idx.remove(key)
        safely { io.deleteFile(fileName(key)) }
        changed(idx)
    }

    suspend fun end(key: String) = mutex.withLock {
        val idx = loaded()
        val n = (activeCounts[key] ?: 0) - 1
        if (n > 0) activeCounts[key] = n else {
            activeCounts.remove(key)
            beginGenerations.remove(key)
            val e = idx.entry(key)
            if (e != null && e.mode == StreamCacheMode.SEQUENTIAL && !e.complete) {
                // A whole-file download that stopped short (skipped, failed) has no spans,
                // so eviction can't see its file: drop it now and remember the mode, as begin does.
                idx.remove(key)
                safely { io.deleteFile(fileName(key)) }
                idx.setInfo(key, null, e.contentType, StreamCacheMode.SEQUENTIAL)
            }
        }
        evict(idx, settings.getStreamCacheSettings().maxBytes)
        _usageBytes.value = idx.totalBytes()
        saveNow(idx)
    }

    suspend fun clear() = mutex.withLock {
        val idx = loaded()
        generation++
        idx.clear()
        safely { io.clearFiles() }
        _usageBytes.value = 0L
        saveNow(idx)
    }

    /**
     * Deletes every cache file that is neither indexed nor held by an active play. Runs under
     * the index mutex, so no [begin] can interleave. Call once at app start, before the first play.
     */
    suspend fun sweepOrphans() = mutex.withLock {
        val keep = (loaded().keys() + activeCounts.keys).map { fileName(it) }.toSet()
        val names = try {
            io.listFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withLock
        }
        for (name in names) {
            if (name.endsWith(".bin") && name !in keep) safely { io.deleteFile(name) }
        }
    }

    suspend fun setEnabled(on: Boolean) {
        settings.setStreamCacheEnabled(on)
        _enabled.value = on
    }

    suspend fun setMaxBytes(bytes: Long) {
        val normalized = PlaybackCacheLimitPreset.normalizeBytes(bytes)
        settings.setStreamCacheMaxBytes(normalized)
        _maxBytes.value = normalized
        mutex.withLock {
            val idx = loaded()
            evict(idx, normalized)
            _usageBytes.value = idx.totalBytes()
            saveNow(idx)
        }
    }

    // Callers hold the mutex.

    private suspend fun loaded(): StreamCacheIndex {
        index?.let { return it }
        val text = try {
            io.readIndex()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return StreamCacheIndex.decode(text).also {
            index = it
            _usageBytes.value = it.totalBytes()
        }
    }

    private fun stale(key: String): Boolean {
        val g = beginGenerations[key] ?: return false
        return g != generation
    }

    private suspend fun evict(idx: StreamCacheIndex, limit: Long) {
        for (k in idx.evictionsFor(limit, activeCounts.keys.toSet())) {
            idx.remove(k)
            safely { io.deleteFile(fileName(k)) }
        }
    }

    private fun changed(idx: StreamCacheIndex) {
        _usageBytes.value = idx.totalBytes()
        scheduleSave(idx)
    }

    private fun scheduleSave(idx: StreamCacheIndex) {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DEBOUNCE_MS)
            mutex.withLock { safely { io.writeIndex(idx.encode()) } }
        }
    }

    private suspend fun saveNow(idx: StreamCacheIndex) {
        saveJob?.cancel()
        saveJob = null
        safely { io.writeIndex(idx.encode()) }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The cache never stops a track playing.
        }
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 2_000L
    }
}
