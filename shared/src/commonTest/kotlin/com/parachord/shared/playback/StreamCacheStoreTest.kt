package com.parachord.shared.playback

import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.ExperimentalSettingsApi
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSettingsApi::class, ExperimentalCoroutinesApi::class)
class StreamCacheStoreTest {

    private class FakeSecureStore : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private class FakeIo(var saved: String? = null) : StreamCacheIo {
        val deleted = mutableListOf<String>()
        var cleared = 0
        var writes = 0
        override suspend fun readIndex(): String? = saved
        override suspend fun writeIndex(json: String) { saved = json; writes++ }
        override suspend fun deleteFile(name: String) { deleted += name }
        override suspend fun clearFiles() { cleared++ }
        var files = listOf<String>()
        override suspend fun listFiles(): List<String> = files
    }

    private val mib = 1024L * 1024L
    private val url = "https://music.example.com/rest/stream?id=42&u=me&t=tok&s=salt"

    private suspend fun TestScope.make(
        on: Boolean = true,
        io: FakeIo = FakeIo(),
        limit: Long = PlaybackCacheLimitPreset.MB_100.bytes,
    ): Pair<StreamCacheStore, FakeIo> {
        val settings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        settings.setStreamCacheEnabled(on)
        settings.setStreamCacheMaxBytes(limit)
        return StreamCacheStore(settings, io, backgroundScope) { 1L } to io
    }

    @Test
    fun keyForIsNullWhenOff() = runTest {
        val (store, _) = make(on = false)
        assertNull(store.keyFor("subsonic", url, "42"))
    }

    @Test
    fun keyForIsSharedKeyWhenOn() = runTest {
        val (store, _) = make()
        assertEquals(PlaybackCacheRules.buildStreamCacheKey("subsonic", url, "42"), store.keyFor("subsonic", url, "42"))
        assertNull(store.keyFor("spotify", url, "42"))
    }

    @Test
    fun fileNameHasNoKeyText() = runTest {
        val (store, _) = make()
        val key = store.keyFor("subsonic", url, "42")!!
        assertTrue(Regex("^[0-9a-f]{64}\\.bin$").matches(store.fileName(key)))
    }

    @Test
    fun `activeKeyIsNeverEvicted — then evicted after end`() = runTest {
        val (store, io) = make()
        store.begin("big")
        store.setInfo("big", null, null, StreamCacheMode.RANGED)
        store.recordWritten("big", 0, 150 * mib)
        assertFalse(io.deleted.contains(store.fileName("big")))
        store.end("big")
        assertTrue(io.deleted.contains(store.fileName("big")))
    }

    private suspend fun fill(store: StreamCacheStore, key: String, size: Long) {
        store.begin(key)
        store.setInfo(key, null, null, StreamCacheMode.RANGED)
        store.recordWritten(key, 0, size)
    }

    @Test
    fun setMaxBytesTrimsAtOnce() = runTest {
        val clock = longArrayOf(1L)
        val settings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        settings.setStreamCacheMaxBytes(PlaybackCacheLimitPreset.GB_2.bytes)
        val io = FakeIo()
        val store = StreamCacheStore(settings, io, backgroundScope) { clock[0] }
        clock[0] = 1; fill(store, "old", 200 * mib); store.end("old")
        clock[0] = 2; fill(store, "new", 200 * mib); store.end("new")
        store.setMaxBytes(PlaybackCacheLimitPreset.MB_250.bytes)
        assertTrue(io.deleted.contains(store.fileName("old")))
        assertFalse(io.deleted.contains(store.fileName("new")))
        assertEquals(200 * mib, store.usageBytes.value)
    }

    @Test
    fun clearWhileActiveIgnoresLateWrites() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.clear()
        store.setInfo("k", null, null, StreamCacheMode.RANGED)
        store.recordWritten("k", 0, 10)
        assertEquals(0L, store.usageBytes.value)
        assertEquals(1, io.cleared)
    }

    @Test
    fun recordWrittenBeforeSetInfoIsIgnored() = runTest {
        val (store, _) = make()
        store.begin("k")
        store.recordWritten("k", 0, 10)
        assertEquals(0L, store.usageBytes.value)
    }

    @Test
    fun recordCompleteWithZeroLengthIsIgnored() = runTest {
        val (store, _) = make()
        store.begin("k")
        store.setInfo("k", null, null, StreamCacheMode.SEQUENTIAL)
        store.recordComplete("k", 0, null)
        assertTrue(store.plan("k", 0, 10).none { it.onDisk })
    }

    @Test
    fun discardRemovesEntryAndDeletesFile() = runTest {
        val (store, io) = make()
        fill(store, "k", 5 * mib)
        store.discard("k")
        assertTrue(io.deleted.contains(store.fileName("k")))
        assertEquals(0L, store.usageBytes.value)
    }

    @Test
    fun beginDropsPartialSequential() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.setInfo("k", 100, "audio/mpeg", StreamCacheMode.SEQUENTIAL)
        store.recordWritten("k", 0, 50)
        store.end("k")
        val start = store.begin("k")
        assertTrue(io.deleted.contains(store.fileName("k")))
        assertEquals(StreamCacheMode.SEQUENTIAL, start.mode)
        assertNull(start.totalLength)
        assertEquals(0L, store.usageBytes.value)
    }

    @Test
    fun beginKeepsPartialSequentialWhileAnotherSessionIsActive() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.setInfo("k", 100, null, StreamCacheMode.SEQUENTIAL)
        store.recordWritten("k", 0, 50)
        store.begin("k")
        assertFalse(io.deleted.contains(store.fileName("k")))
        assertEquals(50L, store.usageBytes.value)
    }

    @Test
    fun endDropsPartialSequentialWhenLastSessionEnds() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.setInfo("k", 100, "audio/mpeg", StreamCacheMode.SEQUENTIAL)
        store.end("k")
        assertTrue(io.deleted.contains(store.fileName("k")))
        assertEquals(0L, store.usageBytes.value)
        // The mode is remembered for the next play.
        val start = store.begin("k")
        assertEquals(StreamCacheMode.SEQUENTIAL, start.mode)
        assertNull(start.totalLength)
    }

    @Test
    fun endKeepsPartialSequentialWhileAnotherSessionIsActive() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.setInfo("k", 100, null, StreamCacheMode.SEQUENTIAL)
        store.begin("k")
        store.end("k")
        assertFalse(io.deleted.contains(store.fileName("k")))
        store.end("k")
        assertTrue(io.deleted.contains(store.fileName("k")))
    }

    @Test
    fun endKeepsCompleteSequential() = runTest {
        val (store, io) = make()
        store.begin("k")
        store.setInfo("k", 100, null, StreamCacheMode.SEQUENTIAL)
        store.recordComplete("k", 100, null)
        store.end("k")
        assertFalse(io.deleted.contains(store.fileName("k")))
        assertEquals(100L, store.usageBytes.value)
    }

    @Test
    fun indexIsRestoredFromIo() = runTest {
        val idx = StreamCacheIndex(
            mapOf("k" to StreamCacheEntry(1000, "audio/flac", StreamCacheMode.RANGED, spans = listOf(ByteSpan(0, 10)))),
        )
        val (store, _) = make(io = FakeIo(idx.encode()))
        val start = store.begin("k")
        assertEquals(1000L, start.totalLength)
        assertEquals("audio/flac", start.contentType)
    }

    @Test
    fun saveIsDebouncedAndImmediateOnEnd() = runTest {
        val (store, io) = make()
        fill(store, "k", 10)
        assertEquals(0, io.writes)
        advanceTimeBy(2_001)
        assertEquals(1, io.writes)
        store.end("k")
        assertEquals(2, io.writes)
        assertNotNull(io.saved)
    }

    @Test
    fun sweepKeepsIndexedAndActiveFilesAndDeletesOrphans() = runTest {
        val (store, io) = make()
        fill(store, "indexed", 10)
        store.begin("active")
        io.files = listOf(store.fileName("indexed"), store.fileName("active"), "orphan.bin", "index.json")
        store.sweepOrphans()
        assertEquals(listOf("orphan.bin"), io.deleted)
    }
}
