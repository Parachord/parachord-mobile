package com.parachord.shared.repository

import com.parachord.shared.metadata.TrackSearchResult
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
}
