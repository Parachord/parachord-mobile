package com.parachord.shared.home

import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The cover lookup for an album tile that came without one (both apps). */
class JumpTileArtLookupTest {

    private val tile = JumpTile.Album(LoveAlbum("OK Computer", "Radiohead", "Airbag", null))
    private val key = jumpTileKey(tile)

    private fun noArt(): JumpTileArt = error("an unsaved playlist was asked")

    private fun unsaved(type: String, id: String): JumpTile.UnsavedPlaylist {
        val context = PlaybackContext(type, "Road Trip", id)
        return JumpTile.UnsavedPlaylist(context, RecentContext("$type:$id", context, 1L, 3, emptyList()), "Playlist")
    }

    @Test
    fun `an album tile with no art is looked up once — and the cover joins its art`() = runTest {
        var calls = 0
        val lookup = JumpTileArtLookup(this, { noArt() }) { album, artist ->
            calls++
            assertEquals("OK Computer" to "Radiohead", album to artist)
            "https://cover"
        }
        lookup.shown(tile, JumpTileArt())
        lookup.shown(tile, JumpTileArt())
        advanceUntilIdle()
        lookup.shown(tile, JumpTileArt())
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(mapOf(key to JumpTileArt(imageUrl = "https://cover")), lookup.found.value)
        assertEquals(JumpTileArt(imageUrl = "https://cover"), jumpTilesArt(listOf(tile), emptyList(), lookup.found.value)[key])
    }

    @Test
    fun `a lookup that threw is asked again — a miss is not`() = runTest {
        var calls = 0
        val failing = JumpTileArtLookup(this, { noArt() }) { _, _ -> calls++; error("offline") }
        failing.shown(tile, JumpTileArt())
        advanceUntilIdle()
        failing.shown(tile, JumpTileArt())
        advanceUntilIdle()
        assertEquals(2, calls)
        assertTrue(failing.found.value.isEmpty())

        var missCalls = 0
        val missing = JumpTileArtLookup(this, { noArt() }) { _, _ -> missCalls++; null }
        missing.shown(tile, JumpTileArt())
        advanceUntilIdle()
        missing.shown(tile, JumpTileArt())
        advanceUntilIdle()
        assertEquals(1, missCalls)
    }

    @Test
    fun `tiles with art and other tiles never ask`() = runTest {
        var calls = 0
        val lookup = JumpTileArtLookup(this, { noArt() }) { _, _ -> calls++; "x" }
        lookup.shown(tile, JumpTileArt(imageUrl = "have"))
        lookup.shown(JumpTile.Playlist(Playlist(id = "p", name = "P"), "Playlist"), JumpTileArt())
        lookup.shown(JumpTile.Loves(emptyList<Track>()), JumpTileArt())
        advanceUntilIdle()
        assertEquals(0, calls)
    }

    @Test
    fun `tile art keeps its own cover over a found one`() {
        val loves = listOf(Track(id = "s", title = "Airbag", artist = "Radiohead", album = "OK Computer", artworkUrl = "own"))
        assertEquals(JumpTileArt(imageUrl = "own"), jumpTilesArt(listOf(tile), loves, mapOf(key to JumpTileArt(imageUrl = "found")))[key])
    }

    @Test
    fun `an unsaved playlist tile with no art is looked up once — and the mosaic is its art`() = runTest {
        val playlist = unsaved(WEEKLY_JAM_CONTEXT, "lb-1")
        val mosaic = JumpTileArt(mosaic = listOf("a", "b", "c", "d"))
        val asked = mutableListOf<PlaybackContext>()
        val lookup = JumpTileArtLookup(this, { asked += it; mosaic }) { _, _ -> error("an album was asked") }
        lookup.shown(playlist, JumpTileArt())
        lookup.shown(playlist, JumpTileArt())
        advanceUntilIdle()
        lookup.shown(playlist, JumpTileArt())
        advanceUntilIdle()
        assertEquals(listOf(playlist.context), asked)
        assertEquals(mosaic, jumpTilesArt(listOf(playlist), emptyList(), lookup.found.value)[jumpTileKey(playlist)])
    }

    @Test
    fun `an unsaved playlist whose lookup threw is asked again — one with no covers is not`() = runTest {
        val playlist = unsaved(SERVICE_PLAYLIST_CONTEXT, "https://example.com/pl")
        var calls = 0
        val lookup = JumpTileArtLookup(this, {
            calls++
            if (calls == 1) error("offline") else JumpTileArt()
        }) { _, _ -> null }
        repeat(3) {
            lookup.shown(playlist, JumpTileArt())
            advanceUntilIdle()
        }
        assertEquals(2, calls)
        assertTrue(lookup.found.value.isEmpty())
    }

    @Test
    fun `an unsaved playlist tile that has art never asks`() = runTest {
        val lookup = JumpTileArtLookup(this, { noArt() }) { _, _ -> null }
        lookup.shown(unsaved(WEEKLY_JAM_CONTEXT, "lb-1"), JumpTileArt(imageUrl = "have"))
        advanceUntilIdle()
        assertTrue(lookup.found.value.isEmpty())
    }
}
