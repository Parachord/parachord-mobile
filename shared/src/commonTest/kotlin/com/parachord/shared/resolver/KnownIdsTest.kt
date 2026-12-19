package com.parachord.shared.resolver

import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class KnownIdsTest {
    private val order = listOf("soundcloud", "spotify", "applemusic", "localfiles")

    private fun KnownIds.names(order: List<String> = this@KnownIdsTest.order, playback: List<String> = order) =
        badges(order, playback).map { it.resolver }

    @Test
    fun `a link to a service shows that service`() {
        assertEquals(listOf("applemusic"), KnownIds(appleMusicId = "1440857781").names())
        assertEquals(listOf("spotify"), KnownIds(spotifyId = "abc").names())
        assertEquals(listOf("soundcloud"), KnownIds(soundcloudId = "42").names())
    }

    @Test
    fun `several show in the user's order`() {
        val ids = KnownIds(spotifyId = "abc", appleMusicId = "1", soundcloudId = "42")
        assertEquals(listOf("soundcloud", "spotify", "applemusic"), ids.names())
        assertEquals(listOf("applemusic", "spotify", "soundcloud"), ids.names(listOf("applemusic", "spotify", "soundcloud")))
    }

    @Test
    fun `a service the user cannot play from does not show`() {
        val ids = KnownIds(spotifyId = "abc", appleMusicId = "1")
        assertEquals(listOf("applemusic"), ids.names(playback = listOf("applemusic")))
        assertEquals(emptyList(), ids.names(playback = emptyList()))
    }

    @Test
    fun `the source a track was saved from shows once`() {
        assertEquals(listOf("localfiles"), KnownIds(resolver = "localfiles").names())
        assertEquals(listOf("spotify"), KnownIds(spotifyId = "abc", resolver = "spotify").names())
    }

    @Test
    fun `an Apple Music library id is not a match`() {
        // Nothing in the catalog plays it (#265); the search finds the song instead.
        assertEquals(emptyList(), KnownIds(appleMusicId = "i.abc123").names())
    }

    @Test
    fun `blank ids show nothing`() {
        assertEquals(emptyList(), KnownIds(spotifyId = "", appleMusicId = " ", soundcloudId = "", resolver = "").names())
    }

    @Test
    fun `a known match is certain so it is not dimmed`() {
        assertEquals(listOf(false), KnownIds(appleMusicId = "1").badges(order, order).map { it.dimmed })
    }

    @Test
    fun `what a resolve found replaces the known match`() {
        val found = listOf(ResolverBadge("bandcamp", 0.95))
        val ids = KnownIds(appleMusicId = "1")
        assertEquals(found, ids.orResolved(found, order, order))
        assertEquals(ids.badges(order, order), ids.orResolved(emptyList(), order, order))
    }

    @Test
    fun `a track and a playlist row carry the ids they store`() {
        val track = Track(
            id = "1", title = "T", artist = "A", resolver = "localfiles",
            spotifyId = "", spotifyUri = "spotify:track:abc", appleMusicId = "1", soundcloudId = "42",
        )
        val row = PlaylistTrack(
            playlistId = "p", position = 0, trackTitle = "T", trackArtist = "A", trackResolver = "localfiles",
            trackSpotifyUri = "spotify:track:abc", trackAppleMusicId = "1", trackSoundcloudId = "42",
        )
        val expected = KnownIds("abc", "1", "42", "localfiles")
        assertEquals(expected, track.knownIds)
        assertEquals(expected, row.knownIds)
    }
}
