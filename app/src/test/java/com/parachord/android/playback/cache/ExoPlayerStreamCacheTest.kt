package com.parachord.android.playback.cache

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import com.parachord.shared.playback.PlaybackCacheLimitPreset
import com.parachord.shared.playback.PlaybackCacheRules
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.ExperimentalSettingsApi
import com.russhwolf.settings.MapSettings
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@OptIn(UnstableApi::class, ExperimentalSettingsApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ExoPlayerStreamCacheTest {

    private class FakeSecureStore : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private lateinit var cacheDir: File
    private lateinit var settingsStore: SettingsStore
    private lateinit var streamCache: ExoPlayerStreamCache

    @Before
    fun setup() {
        cacheDir = kotlin.io.path.createTempDirectory("exo-cache-test").toFile()
        settingsStore = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        streamCache = ExoPlayerStreamCache(
            context = RuntimeEnvironment.getApplication(),
            settingsStore = settingsStore,
            cacheDirOverride = cacheDir,
            databaseProviderOverride = StandaloneDatabaseProvider(RuntimeEnvironment.getApplication()),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        streamCache.releaseForTests()
        cacheDir.deleteRecursively()
    }

    private fun writeSpan(cache: SimpleCache, key: String, bytes: ByteArray) {
        val lockSpan = cache.startReadWrite(key, 0L, bytes.size.toLong())
        val file = cache.startFile(key, 0L, bytes.size.toLong())
        file.writeBytes(bytes)
        cache.commitFile(file, bytes.size.toLong())
        cache.releaseHoleSpan(lockSpan)
    }

    @Test
    fun `disabled by default returns upstream data source without initializing cache`() {
        assertFalse(streamCache.isEnabled())
        assertEquals(0L, streamCache.cacheUsageBytes.value)

        val upstreamSource = mockk<DataSource>(relaxed = true)
        val upstreamFactory = DataSource.Factory { upstreamSource }

        val streamDs = streamCache.wrapStreamDataSourceFactory(upstreamFactory).createDataSource()
        val dashDs = streamCache.wrapAmazonDashDataSourceFactory(upstreamFactory).createDataSource()

        assertSame(upstreamSource, streamDs)
        assertSame(upstreamSource, dashDs)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `enabling wraps upstream in CacheDataSource and uses normalized amazon dash keys`() = runBlocking {
        settingsStore.setExoPlayerCacheEnabled(true)
        assertTrue(streamCache.isEnabled())

        val upstreamFactory = DataSource.Factory { mockk<DataSource>(relaxed = true) }
        val streamDs = streamCache.wrapStreamDataSourceFactory(upstreamFactory).createDataSource()
        val dashDs = streamCache.wrapAmazonDashDataSourceFactory(upstreamFactory).createDataSource()

        assertTrue(streamDs is CacheDataSource)
        assertTrue(dashDs is CacheDataSource)

        val cacheDataSource = dashDs as CacheDataSource
        val rawUrl = "https://d123.cloudfront.net/track.mp4?r=31a82e17-45f4-424b-9256-8d3e7069e40c&ql=UHD_48&Expires=123&Signature=abc&Key-Pair-Id=K1"
        val key = cacheDataSource.cacheKeyFactory.buildCacheKey(
            DataSpec(Uri.parse(rawUrl)),
        )
        assertEquals("pcache:amazonmusic:dash:https://d123.cloudfront.net/track.mp4?ql=UHD_48", key)

        // DashUtil.buildDataSpec pre-populates dataSpec.key with the raw URL; verify it is still normalized.
        val keyFromDashUtil = cacheDataSource.cacheKeyFactory.buildCacheKey(
            DataSpec.Builder().setUri(Uri.parse(rawUrl)).setKey(rawUrl).build(),
        )
        assertEquals(key, keyFromDashUtil)
    }

    @Test
    fun `evictor shrinks cache when max bytes limit is lowered and tracks usage`() = runBlocking {
        settingsStore.setExoPlayerCacheEnabled(true)
        settingsStore.setExoPlayerCacheMaxBytes(PlaybackCacheLimitPreset.MB_250.bytes)

        val cache = streamCache.getOrCreateCache()
        assertNotNull(cache)
        cache!!

        val chunk = ByteArray(1024) { 1 }
        writeSpan(cache, "pcache:subsonic:track1", chunk)
        writeSpan(cache, "pcache:subsonic:track2", chunk)
        assertEquals(2048L, cache.cacheSpace)
        assertEquals(2048L, streamCache.cacheUsageBytes.value)

        // Lowering SettingsStore limit to 100 MB updates live cap and preserves items under 100 MB.
        settingsStore.setExoPlayerCacheMaxBytes(PlaybackCacheLimitPreset.MB_100.bytes)
        assertEquals(PlaybackCacheLimitPreset.MB_100.bytes, streamCache.currentMaxBytes())
        assertEquals(2048L, streamCache.cacheUsageBytes.value)

        // DynamicLruCacheEvictor trims down when cap drops below current usage.
        val evictor = DynamicLruCacheEvictor(initialMaxBytes = 2048L)
        val localDir = kotlin.io.path.createTempDirectory("exo-evict-test").toFile()
        val localCache = SimpleCache(
            localDir,
            evictor,
            StandaloneDatabaseProvider(RuntimeEnvironment.getApplication()),
        )
        try {
            writeSpan(localCache, "pcache:subsonic:old", ByteArray(1500) { 1 })
            Thread.sleep(5)
            writeSpan(localCache, "pcache:subsonic:new", ByteArray(1500) { 2 })
            // Total 3000 > 2048 -> oldest span evicted automatically.
            assertTrue(localCache.cacheSpace <= 2048L)
            assertFalse(localCache.isCached("pcache:subsonic:old", 0L, 1500L))
            assertTrue(localCache.isCached("pcache:subsonic:new", 0L, 1500L))

            // Lower cap to 1000 bytes and evict immediately.
            evictor.updateMaxBytes(1000L)
            synchronized(localCache) { evictor.evictToMaxBytes(localCache) }
            assertEquals(0L, localCache.cacheSpace)
        } finally {
            localCache.release()
            localDir.deleteRecursively()
        }
    }

    @Test
    fun `clearCache removes all entries and resets usage to zero`() = runBlocking {
        settingsStore.setExoPlayerCacheEnabled(true)
        val cache = streamCache.getOrCreateCache()!!
        writeSpan(cache, "pcache:subsonic:track1", ByteArray(2048) { 3 })
        writeSpan(cache, "pcache:amazonmusic:dash:seg1", ByteArray(1024) { 4 })
        assertEquals(3072L, streamCache.cacheUsageBytes.value)

        streamCache.clearCache()
        assertEquals(0L, cache.cacheSpace)
        assertEquals(0L, streamCache.cacheUsageBytes.value)
        assertTrue(cache.keys.isEmpty())
    }

    @Test
    fun `clearCache works even when SimpleCache has not been opened in process`() = runBlocking {
        // Pre-populate a file on disk without opening SimpleCache inside streamCache.
        val subDir = File(cacheDir, "0")
        subDir.mkdirs()
        File(subDir, "0.0.1.v3.exo").writeBytes(ByteArray(4096) { 7 })
        streamCache.refreshUsage()
        assertEquals(4096L, streamCache.cacheUsageBytes.value)

        streamCache.clearCache()
        assertEquals(0L, streamCache.cacheUsageBytes.value)
        assertNull(cacheDir.listFiles()?.firstOrNull { it.isDirectory })
    }

    @Test
    fun `cold start with Dispatchers IO loads enabled and maxBytes before opening cache`() = runBlocking {
        val prePopulatedDir = kotlin.io.path.createTempDirectory("exo-cold-start").toFile()
        val prePopulatedSettings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        prePopulatedSettings.setExoPlayerCacheEnabled(true)
        prePopulatedSettings.setExoPlayerCacheMaxBytes(PlaybackCacheLimitPreset.GB_1.bytes)

        val coldCache = ExoPlayerStreamCache(
            context = RuntimeEnvironment.getApplication(),
            settingsStore = prePopulatedSettings,
            cacheDirOverride = prePopulatedDir,
            databaseProviderOverride = StandaloneDatabaseProvider(RuntimeEnvironment.getApplication()),
            ioDispatcher = Dispatchers.IO,
        )
        try {
            assertTrue(coldCache.isEnabled())
            assertEquals(PlaybackCacheLimitPreset.GB_1.bytes, coldCache.currentMaxBytes())
            val opened = coldCache.getOrCreateCache()
            assertNotNull(opened)
        } finally {
            coldCache.releaseForTests()
            prePopulatedDir.deleteRecursively()
        }
    }

    @Test
    fun `subsonic streams with different salts hit the same SimpleCache entry`() = runBlocking {
        settingsStore.setExoPlayerCacheEnabled(true)
        val payload = ByteArray(4096) { i -> (i % 97).toByte() }
        var upstreamOpens = 0
        val upstreamFactory = DataSource.Factory {
            val delegate = ByteArrayDataSource(payload)
            object : DataSource by delegate {
                override fun open(dataSpec: DataSpec): Long {
                    upstreamOpens += 1
                    return delegate.open(dataSpec)
                }
            }
        }

        val cachedFactory = streamCache.wrapStreamDataSourceFactory(upstreamFactory)
        val urlPlay1 = "https://nav.example/rest/stream.view?u=alice&t=aaa&s=salt1&id=tr42"
        val urlPlay2 = "https://nav.example/rest/stream.view?u=alice&t=bbb&s=salt2&id=tr42"
        val key1 = PlaybackCacheRules.buildStreamCacheKey("subsonic", urlPlay1, "tr42")!!
        val key2 = PlaybackCacheRules.buildStreamCacheKey("subsonic", urlPlay2, "tr42")!!
        assertEquals(key1, key2)

        fun readAll(url: String, key: String): ByteArray {
            val ds = cachedFactory.createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse(url)).setKey(key).build()
            ds.open(spec)
            try {
                val out = mutableListOf<Byte>()
                val buf = ByteArray(1024)
                while (true) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    for (i in 0 until n) out.add(buf[i])
                }
                return out.toByteArray()
            } finally {
                ds.close()
            }
        }

        val firstRead = readAll(urlPlay1, key1)
        val secondRead = readAll(urlPlay2, key2)

        assertTrue(firstRead.contentEquals(payload))
        assertTrue(secondRead.contentEquals(payload))
        assertEquals(1, upstreamOpens)
        assertEquals(payload.size.toLong(), streamCache.cacheUsageBytes.value)
    }
}
