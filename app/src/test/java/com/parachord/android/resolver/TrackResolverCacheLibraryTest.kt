package com.parachord.android.resolver

import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.cache.PersistentJsonCache
import com.parachord.shared.library.libraryTrackKey
import com.parachord.shared.resolver.ResolveReport
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A plug-in's library (#872) overlays the resolver cache: its sources show as
 * badges and play, but they never count as resolved and are never saved to
 * `track_sources_cache.json`.
 */
class TrackResolverCacheLibraryTest {

    private var disk: String? = null
    private val resolverManager = mockk<ResolverManager>(relaxed = true)
    private val overlay = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    private val librarySource = ResolvedSource(
        url = "subsonic:track:42", sourceType = "subsonic", resolver = "subsonic",
        confidence = 1.0, fromLibrary = true,
    )
    private val spotify = ResolvedSource(
        url = "spotify:track:abc", sourceType = "spotify", resolver = "spotify", spotifyId = "abc", confidence = 0.95,
    )

    private fun cache(): TrackResolverCache {
        val settings = mockk<SettingsStore>(relaxed = true)
        coEvery { settings.isTrackSourcesStoredIdPurgeDone() } returns true
        coEvery { settings.isWrongSongPurgeDone() } returns true
        every { settings.getResolverOrderFlow() } returns flowOf(emptyList())
        every { settings.getActiveResolversFlow() } returns flowOf(emptyList())
        every { settings.getDisabledPluginsFlow() } returns flowOf(emptySet())
        return TrackResolverCache(
            resolverManager = resolverManager,
            resolverScoring = mockk(relaxed = true),
            libraryRepository = mockk(relaxed = true),
            settingsStore = settings,
            mbidEnrichment = mockk(relaxed = true),
            playlistTrackDao = mockk(relaxed = true),
            persisted = PersistentJsonCache(
                ListSerializer(ResolvedSource.serializer()),
                read = { disk }, write = { disk = it },
                ttlMs = 7L * 24 * 60 * 60 * 1000, maxEntries = 100, saveDelayMs = 0,
            ),
            librarySources = overlay,
        )
    }

    private val track = TrackEntity(id = "t1", title = "Clover", artist = "Tundra 212")

    @Test fun `the track key is the library's key`() =
        assertEquals(libraryTrackKey(" Clover ", "TUNDRA 212"), trackKey(" Clover ", "TUNDRA 212"))

    @Test fun `a library source shows as a badge and in the sources`() = runBlocking {
        val cache = cache()
        cache.awaitLoaded()
        overlay.value = mapOf(libraryTrackKey("Clover", "Tundra 212") to listOf(librarySource))
        repeat(50) { if (cache.trackResolvers.value.isEmpty()) delay(20) }
        assertEquals(listOf("subsonic"), cache.trackResolvers.value[trackKey("Clover", "Tundra 212")])
        assertEquals(listOf("subsonic"), cache.getSources("Clover", "Tundra 212")?.map { it.resolver })
        assertNotNull(cache.trackSources.value[trackKey("Clover", "Tundra 212")])
    }

    @Test fun `a track with only a library source is still resolved and the library source is never saved`() = runBlocking {
        coEvery { resolverManager.resolveWithHintsReport(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ResolveReport(listOf(spotify), asked = setOf("spotify"))
        val cache = cache()
        cache.awaitLoaded()
        overlay.value = mapOf(libraryTrackKey("Clover", "Tundra 212") to listOf(librarySource))
        delay(50)
        cache.resolveInBackground(listOf(track), backfillDb = false).join()
        repeat(50) { if (disk == null) delay(20) }

        coVerify(exactly = 1) { resolverManager.resolveWithHintsReport(any(), any(), any(), any(), any(), any(), any(), any()) }
        val saved = disk.orEmpty()
        assertTrue("the resolved source is saved", saved.contains("spotify:track:abc"))
        assertFalse("the library source is never saved", saved.contains("subsonic:track:42"))
        assertFalse(saved.contains("\"fromLibrary\":true"))
        assertEquals(listOf("spotify", "subsonic"), cache.getSources("Clover", "Tundra 212")?.map { it.resolver })
    }

    @Test fun `a library source handed back to putSources is never kept or saved`() = runBlocking {
        val cache = cache()
        cache.awaitLoaded()
        cache.putSources("Clover", "Tundra 212", listOf(librarySource, spotify))
        repeat(50) { if (disk == null) delay(20) }
        assertFalse(disk.orEmpty().contains("subsonic:track:42"))
        assertEquals(listOf("spotify"), cache.getSources("Clover", "Tundra 212")?.map { it.resolver })
    }

    @Test fun `a store after a large overlay updates only its own key`() = runBlocking {
        val cache = cache()
        cache.awaitLoaded()
        overlay.value = (0 until 50_000).associate { i ->
            "song $i|artist" to listOf(librarySource.copy(url = "subsonic:track:$i"))
        }
        repeat(100) { if (cache.trackSources.value.size < 50_000) delay(20) }
        assertEquals(50_000, cache.trackSources.value.size)
        val untouched = cache.trackSources.value["song 1|artist"]

        cache.putSources("Song 2", "Artist", listOf(spotify))

        // Visible at once, merged with its own library source.
        assertEquals(listOf("spotify", "subsonic"), cache.trackSources.value["song 2|artist"]?.map { it.resolver })
        // Every other entry is the same instance: nothing else was re-merged.
        assertTrue(untouched === cache.trackSources.value["song 1|artist"])
    }
}
