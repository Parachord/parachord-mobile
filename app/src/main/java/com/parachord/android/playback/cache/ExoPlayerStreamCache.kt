package com.parachord.android.playback.cache

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import com.parachord.shared.platform.Log
import com.parachord.shared.playback.DEFAULT_STREAM_CACHE_ENABLED
import com.parachord.shared.playback.PlaybackCacheLimitPreset
import com.parachord.shared.playback.PlaybackCacheRules
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.TreeSet

/**
 * Process-wide singleton managing Media3's [SimpleCache] for ExoPlayer streams.
 *
 * Caching is opt-in (disabled by default) and applies only to Subsonic
 * (`subsonic`) and Amazon Music (`amazonmusic`) playback paths. Keeping one
 * [SimpleCache] instance alive for the lifetime of the process prevents folder
 * lock collisions across player recreations while allowing live enable/disable,
 * live size-limit updates, and cache clearing from Settings.
 */
@OptIn(UnstableApi::class)
class ExoPlayerStreamCache(
    context: Context,
    private val settingsStore: SettingsStore,
    private val cacheDirOverride: File? = null,
    private val databaseProviderOverride: DatabaseProvider? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cacheDirProvider: (() -> File?)? = null,
    private val awaitStorageReady: (suspend () -> Unit)? = null,
) {
    companion object {
        private const val TAG = "ExoPlayerStreamCache"
        internal const val CACHE_DIR_NAME = "exo_stream_cache"
    }

    private val appContext = context.applicationContext
    private val defaultCacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
    @Volatile
    private var activeCacheDir: File? = cacheDirOverride ?: if (cacheDirProvider == null) defaultCacheDir else null
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val cacheLock = Any()

    @Volatile
    private var enabled: Boolean = DEFAULT_STREAM_CACHE_ENABLED

    @Volatile
    private var pausedForMigration: Boolean = false

    @Volatile
    private var maxBytes: Long = PlaybackCacheLimitPreset.DEFAULT.bytes

    private val initialSettingsReady = CompletableDeferred<Unit>()

    private var simpleCache: SimpleCache? = null
    private var evictor: DynamicLruCacheEvictor? = null
    private var databaseProvider: DatabaseProvider? = null

    private val _cacheUsageBytes = MutableStateFlow(0L)
    val cacheUsageBytes: StateFlow<Long> = _cacheUsageBytes.asStateFlow()

    init {
        scope.launch {
            try {
                // Load initial settings and storage volume together and apply maxBytes
                // BEFORE enabled so SimpleCache never opens on cold start with the wrong
                // volume or the default 250 MB cap.
                awaitStorageReady?.invoke()
                synchronized(cacheLock) {
                    if (cacheDirOverride == null && cacheDirProvider != null) {
                        activeCacheDir = cacheDirProvider.invoke()
                    }
                    _cacheUsageBytes.value = measureDiskUsageBytesLocked()
                }
                val initial = settingsStore.getStreamCacheSettings()
                applyMaxBytes(initial.maxBytes)
                enabled = initial.enabled
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load initial stream cache settings: ${e.message}")
            } finally {
                initialSettingsReady.complete(Unit)
            }

            launch {
                settingsStore.streamCacheEnabled.collectLatest { isEnabled ->
                    enabled = isEnabled
                }
            }
            launch {
                settingsStore.streamCacheMaxBytes.collectLatest { limit ->
                    applyMaxBytes(limit)
                }
            }
        }
    }

    private fun awaitInitialSettings() {
        if (!initialSettingsReady.isCompleted) {
            runBlocking { initialSettingsReady.await() }
        }
    }

    private suspend fun awaitInitialSettingsSuspend() {
        if (!initialSettingsReady.isCompleted) {
            initialSettingsReady.await()
        }
    }

    /**
     * Temporarily bypass [SimpleCache] while storage migration is running so
     * streams started mid-migration cannot reopen or hold locks on the old volume.
     */
    fun setPausedForMigration(paused: Boolean) {
        synchronized(cacheLock) {
            pausedForMigration = paused
        }
    }

    /**
     * Suspend until initial storage/settings load completes and return the
     * current cache size on disk (also updating [cacheUsageBytes]).
     */
    suspend fun currentUsageBytes(): Long = withContext(ioDispatcher) {
        awaitInitialSettingsSuspend()
        measureDiskUsageBytes().also { _cacheUsageBytes.value = it }
    }

    /**
     * Non-blocking check safe for main-thread [MediaSource.Factory] selection:
     * if settings haven't finished loading yet during cold start, routes
     * supported items through the cache wrapper so [DataSource.createDataSource]
     * can await initial settings on ExoPlayer's background loader thread.
     */
    internal fun isEnabledOrInitializing(): Boolean = !initialSettingsReady.isCompleted || enabled

    fun isEnabled(): Boolean {
        awaitInitialSettings()
        return enabled
    }

    fun currentMaxBytes(): Long {
        awaitInitialSettings()
        return maxBytes
    }

    fun refreshUsage() {
        scope.launch {
            awaitInitialSettingsSuspend()
            _cacheUsageBytes.value = measureDiskUsageBytes()
        }
    }

    /**
     * Wraps [upstream] for progressive plugin streams (Subsonic and Amazon Music
     * plain-stream fallback). Bypasses [SimpleCache] when caching is disabled or
     * when the request has no supported cache key.
     */
    fun wrapStreamDataSourceFactory(upstream: DataSource.Factory): DataSource.Factory =
        DataSource.Factory {
            awaitInitialSettings()
            if (!enabled || pausedForMigration) {
                upstream.createDataSource()
            } else {
                val cache = getOrCreateCache()
                if (cache == null) {
                    upstream.createDataSource()
                } else {
                    CacheDataSource.Factory()
                        .setCache(cache)
                        .setUpstreamDataSourceFactory(upstream)
                        .setCacheKeyFactory(CacheKeyFactory { dataSpec ->
                            dataSpec.key ?: PlaybackCacheRules.sanitizeFallbackKey(dataSpec.uri.toString())
                        })
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                        .createDataSource()
                }
            }
        }

    /**
     * Wraps [upstream] for Amazon Music Widevine DASH playback. Normalizes
     * segment URLs via [PlaybackCacheRules.buildAmazonDashSegmentCacheKey] so
     * ephemeral CDN signature parameters don't defeat cache hits.
     */
    fun wrapAmazonDashDataSourceFactory(upstream: DataSource.Factory): DataSource.Factory =
        DataSource.Factory {
            awaitInitialSettings()
            if (!enabled || pausedForMigration) {
                upstream.createDataSource()
            } else {
                val cache = getOrCreateCache()
                if (cache == null) {
                    upstream.createDataSource()
                } else {
                    CacheDataSource.Factory()
                        .setCache(cache)
                        .setUpstreamDataSourceFactory(upstream)
                        .setCacheKeyFactory(CacheKeyFactory { dataSpec ->
                            // DashUtil.buildDataSpec pre-populates dataSpec.key with the raw
                            // segment URL, so normalize unless it is already prefixed.
                            val existingKey = dataSpec.key
                            if (existingKey != null && existingKey.startsWith(PlaybackCacheRules.AMAZON_DASH_KEY_PREFIX)) {
                                existingKey
                            } else {
                                PlaybackCacheRules.buildAmazonDashSegmentCacheKey(
                                    dataSpec.uri.toString(),
                                )
                            }
                        })
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                        .createDataSource()
                }
            }
        }

    internal fun getOrCreateCache(): SimpleCache? {
        awaitInitialSettings()
        synchronized(cacheLock) {
            if (pausedForMigration) return null
            simpleCache?.let { return it }
            val dir = activeCacheDir ?: return null
            return try {
                if (!dir.exists()) dir.mkdirs()
                val db = databaseProviderOverride ?: databaseProvider ?: StandaloneDatabaseProvider(appContext).also {
                    databaseProvider = it
                }
                val ev = DynamicLruCacheEvictor(maxBytes) { size ->
                    _cacheUsageBytes.value = size
                }
                val cache = SimpleCache(dir, ev, db)
                evictor = ev
                simpleCache = cache
                _cacheUsageBytes.value = cache.cacheSpace
                cache
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open SimpleCache (${e.javaClass.simpleName}): ${e.message}")
                null
            }
        }
    }

    /**
     * Switch the stream cache directory to [newDir] (e.g. when moving storage
     * between Internal storage and a removable SD card, or when an SD card is
     * unmounted and [newDir] is `null`).
     *
     * Safely releases the current [SimpleCache] instance first so folder locks
     * are freed, optionally deletes the previous cache directory, and updates
     * live usage.
     */
    suspend fun switchCacheDirectory(newDir: File?, deleteOldDir: Boolean = true) = withContext(ioDispatcher) {
        awaitInitialSettingsSuspend()
        synchronized(cacheLock) {
            val oldDir = activeCacheDir
            val sameDir = sameDirectory(oldDir, newDir)
            if (sameDir && !deleteOldDir) {
                _cacheUsageBytes.value = measureDiskUsageBytesLocked()
                return@withContext
            }
            val oldCache = simpleCache
            if (oldCache != null) {
                try {
                    oldCache.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to release SimpleCache during directory switch: ${e.message}")
                }
                simpleCache = null
                evictor = null
            }
            if (deleteOldDir && oldDir != null && !sameDir && oldDir.exists()) {
                deleteCacheDirLocked(oldDir)
            }
            activeCacheDir = newDir
            _cacheUsageBytes.value = measureDiskUsageBytesLocked()
        }
    }

    private fun sameDirectory(a: File?, b: File?): Boolean {
        if (a == null || b == null) return a == b
        val aCanon = runCatching { a.canonicalFile }.getOrElse { a }
        val bCanon = runCatching { b.canonicalFile }.getOrElse { b }
        return aCanon == bCanon
    }

    private fun applyMaxBytes(newMaxBytes: Long) {
        val normalized = PlaybackCacheLimitPreset.normalizeBytes(newMaxBytes)
        synchronized(cacheLock) {
            maxBytes = normalized
            val cache = simpleCache
            val ev = evictor
            if (cache != null && ev != null) {
                ev.updateMaxBytes(normalized)
                synchronized(cache) {
                    ev.evictToMaxBytes(cache)
                }
                _cacheUsageBytes.value = cache.cacheSpace
            }
        }
    }

    suspend fun clearCache() = withContext(ioDispatcher) {
        awaitInitialSettingsSuspend()
        synchronized(cacheLock) {
            val cache = simpleCache
            if (cache != null) {
                synchronized(cache) {
                    for (key in cache.keys.toList()) {
                        try {
                            cache.removeResource(key)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to remove cached entry: ${e.message}")
                        }
                    }
                }
                _cacheUsageBytes.value = cache.cacheSpace
            } else {
                val dir = activeCacheDir
                if (dir != null && dir.exists()) {
                    deleteCacheDirLocked(dir)
                }
                _cacheUsageBytes.value = 0L
            }
        }
    }

    private fun deleteCacheDirLocked(dir: File) {
        var tempDb: StandaloneDatabaseProvider? = null
        try {
            val db = databaseProviderOverride
                ?: databaseProvider
                ?: StandaloneDatabaseProvider(appContext).also { tempDb = it }
            SimpleCache.delete(dir, db)
        } catch (e: Exception) {
            Log.w(TAG, "SimpleCache.delete failed, falling back to directory delete: ${e.message}")
            dir.deleteRecursively()
        } finally {
            try {
                tempDb?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun measureDiskUsageBytes(): Long = synchronized(cacheLock) {
        measureDiskUsageBytesLocked()
    }

    private fun measureDiskUsageBytesLocked(): Long {
        val cache = simpleCache
        if (cache != null) return cache.cacheSpace
        val dir = activeCacheDir ?: return 0L
        if (!dir.exists()) return 0L
        return dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".exo") }
            .sumOf { it.length() }
    }

    /** Intended only for unit tests cleaning up temporary cache directories. */
    internal fun releaseForTests() {
        scope.cancel()
        synchronized(cacheLock) {
            try {
                simpleCache?.release()
            } catch (_: Exception) {
            }
            simpleCache = null
            evictor = null
        }
    }
}

/**
 * LRU [CacheEvictor] whose byte cap can change at runtime while [SimpleCache]
 * remains open. All [CacheEvictor] callbacks run under [SimpleCache]'s intrinsic
 * monitor; callers of [evictToMaxBytes] must hold `synchronized(cache)`.
 */
@OptIn(UnstableApi::class)
internal class DynamicLruCacheEvictor(
    initialMaxBytes: Long,
    private val onSizeChanged: (Long) -> Unit = {},
) : CacheEvictor {

    companion object {
        private const val TAG = "DynamicLruCacheEvictor"

        private fun compareSpans(lhs: CacheSpan, rhs: CacheSpan): Int {
            val diff = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
            return if (diff == 0L) {
                lhs.compareTo(rhs)
            } else if (lhs.lastTouchTimestamp < rhs.lastTouchTimestamp) {
                -1
            } else {
                1
            }
        }
    }

    @Volatile
    private var maxBytes: Long = initialMaxBytes

    private val leastRecentlyUsed = TreeSet<CacheSpan>(::compareSpans)
    private var currentSize: Long = 0L

    fun updateMaxBytes(newMaxBytes: Long) {
        maxBytes = newMaxBytes
    }

    fun evictToMaxBytes(cache: Cache) {
        evictCache(cache, requiredSpace = 0L)
        onSizeChanged(currentSize)
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() {
        onSizeChanged(currentSize)
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) {
            evictCache(cache, length)
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.add(span)
        currentSize += span.length
        evictCache(cache, requiredSpace = 0L)
        onSizeChanged(currentSize)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (leastRecentlyUsed.remove(span)) {
            currentSize = (currentSize - span.length).coerceAtLeast(0L)
        }
        onSizeChanged(currentSize)
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        if (leastRecentlyUsed.remove(oldSpan)) {
            currentSize = (currentSize - oldSpan.length).coerceAtLeast(0L)
        }
        leastRecentlyUsed.add(newSpan)
        currentSize += newSpan.length
        evictCache(cache, requiredSpace = 0L)
        onSizeChanged(currentSize)
    }

    private fun evictCache(cache: Cache, requiredSpace: Long) {
        var lastCount = Int.MAX_VALUE
        while (currentSize + requiredSpace > maxBytes && leastRecentlyUsed.isNotEmpty()) {
            val currentCount = leastRecentlyUsed.size
            if (currentCount >= lastCount) break
            lastCount = currentCount
            val oldest = leastRecentlyUsed.first()
            try {
                cache.removeSpan(oldest)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to evict cached span: ${e.message}")
                break
            }
        }
    }
}
