package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Desktop's `savedRowFields` (parachord#1824): a saved row keeps only real MusicBrainz ids. */
class SavedRowFieldsTest {
    private val group = "5d2b2a2c-0f3e-4a6b-9a55-2b9c1d6e7f80"
    private val artistMbid = "b10bbbfc-cf9e-42e0-be17-e2c3e1d2600d"

    @Test
    fun `an album keeps its release group id`() {
        val saved = SavedRowFields.album(Album(id = "a", title = "T", artist = "A", releaseGroupMbid = group))
        assertEquals(group, saved.releaseGroupMbid)
    }

    @Test
    fun `an album with no group keeps none`() {
        assertNull(SavedRowFields.album(Album(id = "a", title = "T", artist = "A")).releaseGroupMbid)
    }

    @Test
    fun `a value not shaped like a MusicBrainz id is dropped`() {
        val saved = SavedRowFields.album(Album(id = "a", title = "T", artist = "A", releaseGroupMbid = "spotify-4aawyAB9vmqN3uQ7FjRGTy"))
        assertNull(saved.releaseGroupMbid)
    }

    @Test
    fun `an upper-case id is kept lower-cased`() {
        val saved = SavedRowFields.artist(Artist(id = "x", name = "N", mbid = artistMbid.uppercase()))
        assertEquals(artistMbid, saved.mbid)
    }

    @Test
    fun `an artist keeps its MBID and one without keeps none`() {
        assertEquals(artistMbid, SavedRowFields.artist(Artist(id = "x", name = "N", mbid = artistMbid)).mbid)
        assertNull(SavedRowFields.artist(Artist(id = "x", name = "N")).mbid)
        assertNull(SavedRowFields.artist(Artist(id = "x", name = "N", mbid = "  ")).mbid)
    }

    @Test
    fun `a search row gives its release group never its release`() {
        val release = "11111111-2222-3333-4444-555555555555"
        assertEquals(group, SavedRowFields.albumGroupOf(AlbumSearchResult(title = "T", artist = "A", mbid = release, releaseGroupMbid = group)))
        assertNull(SavedRowFields.albumGroupOf(AlbumSearchResult(title = "T", artist = "A", mbid = release)))
    }
}
