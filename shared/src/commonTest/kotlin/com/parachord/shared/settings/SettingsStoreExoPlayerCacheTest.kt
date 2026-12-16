package com.parachord.shared.settings

import com.parachord.shared.playback.PlaybackCacheLimitPreset
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.ExperimentalSettingsApi
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalSettingsApi::class)
class SettingsStoreExoPlayerCacheTest {

    private class FakeSecureStore : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private fun store(): SettingsStore =
        SettingsStore(FakeSecureStore(), KvStore(MapSettings()))

    @Test
    fun defaultsAreDisabledAnd250Mb() = runTest {
        val s = store()
        assertFalse(s.exoPlayerCacheEnabled.first())
        assertEquals(PlaybackCacheLimitPreset.MB_250.bytes, s.exoPlayerCacheMaxBytes.first())
        val snapshot = s.getExoPlayerCacheSettings()
        assertFalse(snapshot.enabled)
        assertEquals(PlaybackCacheLimitPreset.MB_250.bytes, snapshot.maxBytes)
    }

    @Test
    fun setEnabledAndMaxBytesPersistAndNormalize() = runTest {
        val s = store()
        s.setExoPlayerCacheEnabled(true)
        s.setExoPlayerCacheMaxBytes(PlaybackCacheLimitPreset.GB_1.bytes)

        assertTrue(s.exoPlayerCacheEnabled.first())
        assertEquals(PlaybackCacheLimitPreset.GB_1.bytes, s.exoPlayerCacheMaxBytes.first())
        val snapshot = s.getExoPlayerCacheSettings()
        assertTrue(snapshot.enabled)
        assertEquals(PlaybackCacheLimitPreset.GB_1.bytes, snapshot.maxBytes)

        // Invalid or non-positive values normalize to default 250 MB.
        s.setExoPlayerCacheMaxBytes(-5L)
        assertEquals(PlaybackCacheLimitPreset.MB_250.bytes, s.exoPlayerCacheMaxBytes.first())
    }
}
