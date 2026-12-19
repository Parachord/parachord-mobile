package com.parachord.shared.home

import com.parachord.shared.deeplink.ProtocolTrack
import com.parachord.shared.deeplink.ResolvedProtocolPlay
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An unsaved playlist tile's art: its own cover, else a mosaic of its tracks' covers. */
class UnsavedPlaylistArtTest {

    private val weekly = PlaybackContext(WEEKLY_EXPLORATION_CONTEXT, "Weekly Exploration", "lb-1")
    private val service = PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Road Trip", "https://example.com/pl")

    private fun track(n: Int, art: String?) =
        Track(id = "t$n", title = "T$n", artist = "Artist $n", album = "Album $n", artworkUrl = art)

    private fun play(albumArt: String?, vararg art: String?) = ResolvedProtocolPlay(
        displayName = "Road Trip",
        tracks = art.mapIndexed { i, url -> ProtocolTrack("Artist $i", "T$i", album = "Album $i", artworkUrl = url) },
        albumArt = albumArt,
        providerId = "spotify",
    )

    private suspend fun art(
        context: PlaybackContext,
        albumArt: suspend (String, String) -> String? = { _, _ -> null },
        artistImage: suspend (String) -> String? = { null },
        weeklyTracks: suspend (String) -> List<Track> = { error("the weekly playlist was asked") },
        resolve: suspend (String) -> ResolvedProtocolPlay? = { error("the link was asked") },
    ) = unsavedPlaylistArt(context, albumArt, artistImage, weeklyTracks, resolve)

    @Test
    fun `a weekly playlist gets a mosaic of its tracks by its id`() = runTest {
        val got = art(
            weekly,
            albumArt = { album, artist -> "$album by $artist" },
            weeklyTracks = { id -> assertEquals("lb-1", id); listOf(track(1, "a"), track(2, null), track(3, "c"), track(4, "d"), track(5, "e")) },
        )
        assertEquals(JumpTileArt(mosaic = listOf("a", "Album 2 by Artist 2", "c", "d")), got)
    }

    @Test
    fun `a service playlist shows its own cover over its tracks'`() = runTest {
        val got = art(service, resolve = { url -> assertEquals("https://example.com/pl", url); play("own", "a", "b", "c", "d") })
        assertEquals(JumpTileArt(imageUrl = "own"), got)
    }

    @Test
    fun `a service playlist with no cover gets a mosaic of its tracks`() = runTest {
        val got = art(service, artistImage = { "photo of $it" }, resolve = { play(" ", "a", "b", "c", null) })
        assertEquals(JumpTileArt(mosaic = listOf("a", "b", "c", "photo of Artist 3")), got)
    }

    @Test
    fun `a playlist that could not be loaded throws so it is asked again`() = runTest {
        // Both loads answer a failed request with nothing.
        assertFailsWith<IllegalStateException> { art(weekly, weeklyTracks = { emptyList() }) }
        assertFailsWith<IllegalStateException> { art(service, resolve = { null }) }
    }

    @Test
    fun `no covers because a lookup failed throws — no covers found is final`() = runTest {
        val tracks = listOf(track(1, null))
        assertFailsWith<IllegalStateException> { art(weekly, albumArt = { _, _ -> error("offline") }, weeklyTracks = { tracks }) }
        assertEquals(JumpTileArt(), art(weekly, weeklyTracks = { tracks }))
    }
}
