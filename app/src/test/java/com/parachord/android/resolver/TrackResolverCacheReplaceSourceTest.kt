package com.parachord.android.resolver

import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.cache.PersistentJsonCache
import com.parachord.shared.resolver.ResolveReport
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TrackResolverCache.replaceSource] (#980): a plug-in's fresh source takes the
 * place of its dead one for the track, re-ranked, and is saved.
 */
class TrackResolverCacheReplaceSourceTest {

    private var disk: String? = null
    private var now = 1_000_000L
    private val resolverManager = mockk<ResolverManager>(relaxed = true)

    /** The plug-in first, so the re-rank is visible; YouTube is inactive. */
    private val order = listOf("subsonic", "spotify", "youtube")

    private fun cache(): TrackResolverCache {
        val settings = mockk<SettingsStore>(relaxed = true)
        coEvery { settings.isWrongSongPurgeDone() } returns true
        every { settings.getResolverOrderFlow() } returns flowOf(order)
        coEvery { settings.getResolverOrder() } returns order
        every { settings.getActiveResolversFlow() } returns flowOf(listOf("subsonic", "spotify"))
        coEvery { settings.getActiveResolvers() } returns listOf("subsonic", "spotify")
        every { settings.getDisabledPluginsFlow() } returns flowOf(emptySet())
        return TrackResolverCache(
            resolverManager = resolverManager,
            resolverScoring = ResolverScoring(settings),
            libraryRepository = mockk(relaxed = true),
            settingsStore = settings,
            mbidEnrichment = mockk(relaxed = true),
            playlistTrackDao = mockk(relaxed = true),
            persisted = PersistentJsonCache(
                ListSerializer(ResolvedSource.serializer()),
                read = { disk }, write = { disk = it },
                ttlMs = 7L * 24 * 60 * 60 * 1000, maxEntries = 100, saveDelayMs = 0,
            ),
            nowMs = { now },
        )
    }

    private suspend fun replace(cache: TrackResolverCache, fresh: ResolvedSource) =
        cache.replaceSource(trackKey(track.title, track.artist), fresh, track.title, track.artist, track.album)

    private fun subsonic(id: String) = ResolvedSource(
        url = "subsonic:track:$id", sourceType = "subsonic", resolver = "subsonic",
        pluginTrackId = id, confidence = 0.95,
    )
    private val spotify = ResolvedSource(url = "spotify:track:abc", sourceType = "spotify", resolver = "spotify", spotifyId = "abc", confidence = 0.95)
    private val track = com.parachord.android.data.db.entity.TrackEntity(id = "t1", title = "Pyramid Song", artist = "Radiohead")

    @Test fun `a fresh plug-in source replaces the dead one and is saved`() = runBlocking {
        coEvery { resolverManager.resolveWithHintsReport(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ResolveReport(listOf(spotify, subsonic("old")), asked = setOf("spotify", "subsonic"))
        val cache = cache()
        cache.awaitLoaded()
        cache.resolveInBackground(listOf(track), backfillDb = false).join()
        delay(100)

        replace(cache, subsonic("new"))

        assertEquals(
            listOf("subsonic:track:new", "spotify:track:abc"),
            cache.getSources(track.title, track.artist)?.map { it.url },
        )
        repeat(50) { if (disk?.contains("subsonic:track:new") != true) delay(20) }
        assertTrue("saved: $disk", disk?.contains("subsonic:track:new") == true)
        assertTrue("the dead id is gone from disk", disk?.contains("subsonic:track:old") != true)
    }

    @Test fun `the swap keeps entries the ranking would drop`() = runBlocking {
        val youtube = ResolvedSource(url = "youtube:x", sourceType = "youtube", resolver = "youtube", confidence = 0.95)
        val weak = ResolvedSource(url = "spotify:track:weak", sourceType = "spotify", resolver = "spotify", spotifyId = "weak", confidence = 0.4)
        coEvery { resolverManager.resolveWithHintsReport(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ResolveReport(listOf(youtube, weak, subsonic("old")), asked = setOf("spotify", "subsonic", "youtube"))
        val cache = cache()
        cache.awaitLoaded()
        cache.resolveInBackground(listOf(track), backfillDb = false).join()
        delay(100)

        replace(cache, subsonic("new"))

        // YouTube is inactive and Spotify's match is under the floor; both stay.
        assertEquals(
            listOf("subsonic:track:new", "spotify:track:weak", "youtube:x"),
            cache.getSources(track.title, track.artist)?.map { it.url },
        )
    }

    @Test fun `a track with no sources yet asks its other services later`() = runBlocking {
        coEvery {
            resolverManager.resolveReport(any(), any(), any(), any(), setOf("spotify"), any(), any(), any())
        } returns ResolveReport(listOf(spotify), asked = setOf("spotify"))
        val cache = cache()
        cache.awaitLoaded()
        delay(100) // the settings flows settle

        replace(cache, subsonic("new"))
        assertEquals(listOf("subsonic:track:new"), cache.getSources(track.title, track.artist)?.map { it.url })

        // Once the back-off passes, a resolve asks only the services the swap didn't.
        now += 2 * 60 * 1000
        cache.resolveInBackground(listOf(track), backfillDb = false).join()
        delay(100)
        coVerify(exactly = 1) {
            resolverManager.resolveReport(any(), any(), any(), any(), setOf("spotify"), any(), any(), any())
        }
        assertEquals(
            listOf("subsonic:track:new", "spotify:track:abc"),
            cache.getSources(track.title, track.artist)?.map { it.url },
        )
    }
}
