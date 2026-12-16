package com.parachord.android.resolver

import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.cache.PersistentJsonCache
import com.parachord.shared.resolver.ResolveReport
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.coEvery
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
    private val resolverManager = mockk<ResolverManager>(relaxed = true)

    private fun cache(): TrackResolverCache {
        val settings = mockk<SettingsStore>(relaxed = true)
        coEvery { settings.isWrongSongPurgeDone() } returns true
        every { settings.getResolverOrderFlow() } returns flowOf(emptyList())
        val scoring = mockk<ResolverScoring>()
        // Ranked: the plug-in first, so the re-rank is visible.
        coEvery { scoring.selectRanked(any(), any()) } answers {
            firstArg<List<ResolvedSource>>().sortedBy { if (it.resolver == "subsonic") 0 else 1 }
        }
        return TrackResolverCache(
            resolverManager = resolverManager,
            resolverScoring = scoring,
            libraryRepository = mockk(relaxed = true),
            settingsStore = settings,
            mbidEnrichment = mockk(relaxed = true),
            playlistTrackDao = mockk(relaxed = true),
            persisted = PersistentJsonCache(
                ListSerializer(ResolvedSource.serializer()),
                read = { disk }, write = { disk = it },
                ttlMs = 7L * 24 * 60 * 60 * 1000, maxEntries = 100, saveDelayMs = 0,
            ),
        )
    }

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

        cache.replaceSource(trackKey(track.title, track.artist), subsonic("new"))

        assertEquals(
            listOf("subsonic:track:new", "spotify:track:abc"),
            cache.getSources(track.title, track.artist)?.map { it.url },
        )
        repeat(50) { if (disk?.contains("subsonic:track:new") != true) delay(20) }
        assertTrue("saved: $disk", disk?.contains("subsonic:track:new") == true)
        assertTrue("the dead id is gone from disk", disk?.contains("subsonic:track:old") != true)
    }
}
