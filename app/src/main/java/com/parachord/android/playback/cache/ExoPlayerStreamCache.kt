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
import com.parachord.shared.playback.DEFAULT_EXOPLAYER_CACHE_ENABLED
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
    cacheDirOverride: File? = null,
    private val databaseProviderOverride: DatabaseProvider? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        private const val TAG = "ExoPlayerStreamCache"
        internal const val CACHE_DIR_NAME = "exo_stream_cache"
    }

    private val appContext = context.applicationContext
    private val cacheDir = cacheDirOverride ?: File(appContext.cacheDir, CACHE_DIR_NAME)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val cacheLock = Any()

    @Volatile
    private var enabled: Boolean = DEFAULT_EXOPLAYER_CACHE_ENABLED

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
                // Load initial settings together and apply maxBytes BEFORE enabled
                // so SimpleCache never opens on cold start with the default 250 MB cap
                // when the user configured a larger limit.
                val initial = settingsStore.getExoPlayerCacheSettings()
                applyMaxBytes(initial.maxBytes)
                enabled = initial.enabled
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load initial stream cache settings: ${e.message}")
            } finally {
                initialSettingsReady.complete(Unit)
            }

            _cacheUsageBytes.value = measureDiskUsageBytes()

            launch {
                settingsStore.exoPlayerCacheEnabled.collectLatest { isEnabled ->
                    enabled = isEnabled
                }
            }
            launch {
                settingsStore.exoPlayerCacheMaxBytes.collectLatest { limit ->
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
            if (!enabled) {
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
            if (!enabled) {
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
            simpleCache?.let { return it }
            return try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val db = databaseProviderOverride ?: databaseProvider ?: StandaloneDatabaseProvider(appContext).also {
                    databaseProvider = it
                }
                val ev = DynamicLruCacheEvictor(maxBytes) { size ->
                    _cacheUsageBytes.value = size
                }
                val cache = SimpleCache(cacheDir, ev, db)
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
                var tempDb: StandaloneDatabaseProvider? = null
                try {
                    if (cacheDir.exists()) {
                        val db = databaseProviderOverride
                            ?: databaseProvider
                            ?: StandaloneDatabaseProvider(appContext).also { tempDb = it }
                        SimpleCache.delete(cacheDir, db)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "SimpleCache.delete failed, falling back to directory delete: ${e.message}")
                    cacheDir.deleteRecursively()
                } finally {
                    try {
                        tempDb?.close()
                    } catch (_: Exception) {
                    }
                }
                _cacheUsageBytes.value = 0L
            }
        }
    }

    private fun measureDiskUsageBytes(): Long = synchronized(cacheLock) {
        val cache = simpleCache
        if (cache != null) return@synchronized cache.cacheSpace
        if (!cacheDir.exists()) return@synchronized 0L
        return@synchronized cacheDir.walkTopDown()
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
