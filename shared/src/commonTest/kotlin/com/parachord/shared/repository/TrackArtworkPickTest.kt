package com.parachord.shared.repository

import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.ArtistInfo
import com.parachord.shared.metadata.MetadataProvider
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.metadata.TrackSearchResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackArtworkPickTest {
    private fun r(title: String, artist: String, art: String?) = TrackSearchResult(title = title, artist = artist, artworkUrl = art)

    @Test
    fun `another song's first result is not taken`() {
        assertNull(pickTrackArtwork(listOf(r("212", "Azealia Banks", "https://wrong")), "Tundra 212", "Apples & Rain"))
    }

    @Test
    fun `the matching result is taken even when it is not first`() {
        val out = pickTrackArtwork(
            listOf(r("212", "Azealia Banks", "https://wrong"), r("Apples & Rain", "Tundra 212", "https://right")),
            "Tundra 212", "Apples & Rain",
        )
        assertEquals("https://right", out)
    }

    @Test
    fun `a match with no cover gives none`() {
        assertNull(pickTrackArtwork(listOf(r("Song", "Band", null)), "Band", "Song"))
    }

    @Test
    fun `a matching result with a cover wins over a matching one without`() {
        val out = pickTrackArtwork(
            listOf(r("Song", "Band", null), r("Song", "The Band", "https://art")),
            "Band", "Song",
        )
        assertEquals("https://art", out)
    }

    private class Provider(override val name: String, val delayMs: Long, val art: String?, val title: String = "Song") : MetadataProvider {
        override val priority = 0
        override suspend fun isAvailable() = true
        override suspend fun searchTracks(query: String, limit: Int): List<TrackSearchResult> {
            delay(delayMs)
            return listOf(TrackSearchResult(title, "Band", artworkUrl = art, provider = name))
        }
        override suspend fun searchAlbums(query: String, limit: Int): List<AlbumSearchResult> = emptyList()
        override suspend fun searchArtists(query: String, limit: Int): List<ArtistInfo> = emptyList()
        override suspend fun getArtistInfo(artistName: String): ArtistInfo? = null
    }

    @Test
    fun `a cover from a fast provider does not wait for MusicBrainz`() = runTest {
        val svc = MetadataService(
            listOf(Provider("musicbrainz", 30_000, null), Provider("spotify", 300, "https://fast")),
            getDisabledProviders = { emptySet() },
        )
        assertEquals("https://fast", svc.trackArtwork("Band", "Song"))
        assertEquals(300L, testScheduler.currentTime)
    }

    @Test
    fun `with no cover anywhere every provider is heard before giving none`() = runTest {
        val svc = MetadataService(
            listOf(Provider("musicbrainz", 3_000, null), Provider("spotify", 300, null)),
            getDisabledProviders = { emptySet() },
        )
        assertNull(svc.trackArtwork("Band", "Song"))
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test
    fun `an exact match from a slower provider beats an earlier live version`() = runTest {
        val svc = MetadataService(
            listOf(
                Provider("musicbrainz", 3_000, null),
                Provider("spotify", 300, "https://live", title = "Song (Live)"),
                Provider("lastfm", 1_000, "https://studio"),
            ),
            getDisabledProviders = { emptySet() },
        )
        assertEquals("https://studio", svc.trackArtwork("Band", "Song"))
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun `another version is taken only once every provider has answered`() = runTest {
        val svc = MetadataService(
            listOf(Provider("musicbrainz", 3_000, null), Provider("spotify", 300, "https://live", title = "Song (Live)")),
            getDisabledProviders = { emptySet() },
        )
        assertEquals("https://live", svc.trackArtwork("Band", "Song"))
        assertEquals(3_000L, testScheduler.currentTime)
    }
}
