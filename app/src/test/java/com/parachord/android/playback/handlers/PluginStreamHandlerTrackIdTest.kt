package com.parachord.android.playback.handlers

import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PluginStreamHandler.trackIdFor] reads the source cache's `pluginTrackId`
 * first, then the row's placeholder (#980): a recovery updates the cache, so a
 * row still saved with a dead id plays the fresh one. iOS reads in this order.
 */
class PluginStreamHandlerTrackIdTest {

    private val track = TrackEntity(
        id = "t1", title = "Pyramid Song", artist = "Radiohead", album = "Amnesiac",
        resolver = "subsonic", sourceUrl = "subsonic:track:old",
    )

    private fun handler(sources: Map<String, List<ResolvedSource>>): PluginStreamHandler {
        val cache = mockk<TrackResolverCache>(relaxed = true)
        every { cache.trackSources } returns MutableStateFlow(sources)
        coEvery { cache.awaitLoaded() } returns Unit
        return PluginStreamHandler(mockk<PluginManager>(relaxed = true), cache, audioOnlyRecovery())
    }

    private fun subsonic(id: String) = ResolvedSource(
        url = "subsonic:track:$id", sourceType = "subsonic", resolver = "subsonic",
        pluginTrackId = id, confidence = 0.95,
    )

    @Test
    fun `trackIdFor prefers the cache`() = runTest {
        val h = handler(mapOf(trackKey(track.title, track.artist) to listOf(subsonic("new"))))
        assertEquals("new", h.trackIdFor(track, "subsonic"))
    }

    @Test
    fun `trackIdFor uses the row id with no cache entry`() = runTest {
        assertEquals("old", handler(emptyMap()).trackIdFor(track, "subsonic"))
    }

    @Test
    fun `trackIdFor ignores another plug-in's cached id`() = runTest {
        val other = subsonic("x").copy(resolver = "plex", sourceType = "plex", url = "plex:track:x")
        val h = handler(mapOf(trackKey(track.title, track.artist) to listOf(other)))
        assertEquals("old", h.trackIdFor(track, "subsonic"))
    }
}
