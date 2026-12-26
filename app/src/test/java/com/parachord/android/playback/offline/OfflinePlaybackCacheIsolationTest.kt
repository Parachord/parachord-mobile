package com.parachord.android.playback.offline

import android.app.Application
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.MediaSource
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.playback.PlaybackRouter
import com.parachord.android.playback.drm.PluginDrmHandler
import com.parachord.android.playback.drm.PluginDrmMediaSourceFactory
import com.parachord.android.playback.handlers.AppleMusicPlaybackHandler
import com.parachord.android.playback.handlers.BandcampPlaybackHandler
import com.parachord.android.playback.handlers.OfflineFileHandler
import com.parachord.android.playback.handlers.PlaybackAction
import com.parachord.android.playback.handlers.PluginStreamHandler
import com.parachord.android.playback.handlers.SoundCloudPlaybackHandler
import com.parachord.android.playback.handlers.SpotifyPlaybackHandler
import com.parachord.android.plugin.PluginManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies the no-double-caching invariant on Android:
 * downloaded offline files (`sourceType == "offline"`, `file://` URI)
 * 1. Produce a MediaItem with `customCacheKey == null`
 * 2. Route to [OfflineFileHandler] ahead of [PluginStreamHandler] / [PluginDrmHandler]
 * 3. NEVER select `cachedFallback` (ExoPlayerStreamCache) in [PluginDrmMediaSourceFactory.fallbackFor]
 *    even when the stream cache is enabled (defense in depth).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OfflinePlaybackCacheIsolationTest {

    @Test
    fun `OfflineFileHandler builds file MediaItem without customCacheKey`() = runTest {
        val handler = OfflineFileHandler()
        val offlineTrack = TrackEntity(
            id = "t1",
            title = "Offline Song",
            artist = "Artist",
            resolver = "subsonic",
            sourceType = "offline",
            sourceUrl = "file:///data/user/0/com.parachord.android/files/offline_audio/abc.mp3",
        )
        assertTrue(handler.canHandle(offlineTrack))

        val item = handler.createMediaItem(offlineTrack)
        assertNotNull(item)
        assertEquals(Uri.parse(offlineTrack.sourceUrl), item!!.localConfiguration?.uri)
        assertNull("Offline files must never carry a stream-cache key", item.localConfiguration?.customCacheKey)

        // Non-offline or remote tracks must not be claimed by OfflineFileHandler
        val remoteTrack = offlineTrack.copy(sourceType = "stream", sourceUrl = "https://sub.example/stream?id=1")
        assertFalse(handler.canHandle(remoteTrack))
        val badSchemeTrack = offlineTrack.copy(sourceUrl = "https://sub.example/stream?id=1")
        assertFalse(handler.canHandle(badSchemeTrack))
    }

    @Test
    fun `PluginDrmMediaSourceFactory never uses stream cache for file or content URIs`() {
        val plainFallback = mockk<MediaSource.Factory>(relaxed = true)
        val cachedFallback = mockk<MediaSource.Factory>(relaxed = true)
        val factory = PluginDrmMediaSourceFactory(
            fallback = plainFallback,
            sessions = mockk(relaxed = true),
            dataSourceFactory = mockk(relaxed = true),
            drmSessionManagerFor = { mockk(relaxed = true) },
            cachedFallback = cachedFallback,
            isCacheEnabled = { true },
        )

        // Offline file:// item without cache key -> plainFallback
        val offlineItem = MediaItem.Builder()
            .setUri("file:///data/files/offline_audio/abc.mp3")
            .build()
        assertSame(plainFallback, factory.fallbackFor(offlineItem))

        // Defense in depth: even if a valid stream-cache key were accidentally attached to a file:// URI,
        // fallbackFor STILL refuses cachedFallback so it can never be written to ExoPlayerStreamCache.
        val validKey = com.parachord.shared.playback.PlaybackCacheRules.buildStreamCacheKey(
            "subsonic",
            "https://sub.example/rest/stream?id=123",
            "123",
        )!!
        val accidentalKeyFileItem = MediaItem.Builder()
            .setUri("file:///data/files/offline_audio/abc.mp3")
            .setCustomCacheKey(validKey)
            .build()
        assertSame(plainFallback, factory.fallbackFor(accidentalKeyFileItem))

        val contentItem = MediaItem.Builder()
            .setUri("content://media/external/audio/media/42")
            .setCustomCacheKey(validKey)
            .build()
        assertSame(plainFallback, factory.fallbackFor(contentItem))

        // Control: an https:// plugin stream with a valid cache key DOES still use cachedFallback when enabled.
        val httpStreamItem = MediaItem.Builder()
            .setUri("https://sub.example/rest/stream?id=123")
            .setCustomCacheKey(validKey)
            .build()
        assertSame(cachedFallback, factory.fallbackFor(httpStreamItem))
    }

    @Test
    fun `PlaybackRouter routes offline Subsonic track to OfflineFileHandler ahead of PluginStreamHandler`() = runTest {
        val spotifyHandler = mockk<SpotifyPlaybackHandler>(relaxed = true)
        val appleMusicHandler = mockk<AppleMusicPlaybackHandler>(relaxed = true)
        val soundCloudHandler = mockk<SoundCloudPlaybackHandler>(relaxed = true)
        val bandcampHandler = mockk<BandcampPlaybackHandler>(relaxed = true)
        val pluginStreamHandler = mockk<PluginStreamHandler>(relaxed = true)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val pluginDrmHandler = mockk<PluginDrmHandler>(relaxed = true)

        every { spotifyHandler.canHandle(any()) } returns false
        every { appleMusicHandler.canHandle(any()) } returns false
        every { soundCloudHandler.canHandle(any()) } returns false
        every { bandcampHandler.canHandle(any()) } returns false
        // Even if PluginStreamHandler / PluginDrmHandler claimed they could handle it,
        // OfflineFileHandler must win first.
        every { pluginStreamHandler.canHandle(any()) } returns true
        every { pluginDrmHandler.canHandle(any()) } returns true
        every { pluginManager.plugins } returns MutableStateFlow(emptyList())

        val router = PlaybackRouter(
            spotifyHandler = spotifyHandler,
            appleMusicHandler = appleMusicHandler,
            soundCloudHandler = soundCloudHandler,
            bandcampHandler = bandcampHandler,
            pluginStreamHandler = pluginStreamHandler,
            pluginManager = pluginManager,
            pluginDrmHandler = pluginDrmHandler,
        )

        val offlineTrack = TrackEntity(
            id = "t1",
            title = "Offline Song",
            artist = "Artist",
            resolver = "subsonic",
            sourceType = "offline",
            sourceUrl = "file:///data/files/offline_audio/abc.mp3",
        )

        val action = router.route(offlineTrack)
        assertTrue(action is PlaybackAction.ExoPlayerItem)
        val item = (action as PlaybackAction.ExoPlayerItem).mediaItem
        assertEquals("file", item.localConfiguration?.uri?.scheme)
        assertNull(item.localConfiguration?.customCacheKey)
    }
}
