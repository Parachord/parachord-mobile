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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [PluginStreamHandler.playSourceFor] reads the row's placeholder first, the
 * source cache only when the row has none (#980). The cache is keyed by title
 * and artist, so cache-first could play another album's recording; a recovery
 * heals the row, so the fresh id still plays next time.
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

    private fun subsonic(id: String, fields: Map<String, String>? = null) = ResolvedSource(
        url = "subsonic:track:$id", sourceType = "subsonic", resolver = "subsonic",
        pluginTrackId = id, confidence = 0.95, pluginFields = fields,
    )

    private val key = trackKey(track.title, track.artist)

    @Test
    fun `the row's id wins over a different cached id`() = runTest {
        val play = handler(mapOf(key to listOf(subsonic("new", mapOf("suffix" to "flac")))))
            .playSourceFor(track, "subsonic")!!
        assertEquals("old", play.trackId)
        assertNull("another id's fields don't ride along", play.fields)
        assertEquals("the failed source names the id that played", "old", play.played.pluginTrackId)
        assertEquals("subsonic:track:old", play.played.url)
    }

    @Test
    fun `the cache entry's fields ride along when its id is the row's`() = runTest {
        val cached = subsonic("old", mapOf("suffix" to "flac"))
        val play = handler(mapOf(key to listOf(cached))).playSourceFor(track, "subsonic")!!
        assertEquals("old", play.trackId)
        assertEquals(cached, play.fields)
        assertEquals(cached, play.played)
    }

    @Test
    fun `the cache is used when the row has no placeholder`() = runTest {
        val cached = subsonic("new")
        val play = handler(mapOf(key to listOf(cached))).playSourceFor(track.copy(sourceUrl = null), "subsonic")!!
        assertEquals("new", play.trackId)
        assertEquals(cached, play.played)
    }

    @Test
    fun `the row id plays with no cache entry`() = runTest {
        assertEquals("old", handler(emptyMap()).playSourceFor(track, "subsonic")?.trackId)
    }

    @Test
    fun `nothing names an id`() = runTest {
        assertNull(handler(emptyMap()).playSourceFor(track.copy(sourceUrl = null), "subsonic"))
    }

    @Test
    fun `another plug-in's cached id is ignored`() = runTest {
        val other = subsonic("x").copy(resolver = "plex", sourceType = "plex", url = "plex:track:x")
        assertEquals("old", handler(mapOf(key to listOf(other))).playSourceFor(track, "subsonic")?.trackId)
    }

    @Test
    fun `two rows with the same title and artist each play their own id`() = runTest {
        val h = handler(mapOf(key to listOf(subsonic("album-a"))))
        val a = track.copy(id = "a", album = "Amnesiac", sourceUrl = "subsonic:track:album-a")
        val b = track.copy(id = "b", album = "I Might Be Wrong", sourceUrl = "subsonic:track:album-b")
        assertEquals("album-a", h.playSourceFor(a, "subsonic")?.trackId)
        assertEquals("album-b", h.playSourceFor(b, "subsonic")?.trackId)
    }
}
