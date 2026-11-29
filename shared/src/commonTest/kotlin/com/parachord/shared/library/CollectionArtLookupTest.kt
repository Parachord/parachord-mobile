package com.parachord.shared.library

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CollectionArtLookupTest {

    private fun album(title: String, artist: String, art: String? = null, isLocal: Boolean = true) =
        CollectionAlbum(
            album = Album(id = CollectionLibrary.collectionAlbumId(title, artist), title = title, artist = artist, artworkUrl = art),
            key = CollectionLibrary.albumIdentity(artist, title),
            savedIds = if (isLocal) emptyList() else listOf("x"),
            tracks = null,
            isLocal = isLocal,
        )

    private fun artist(name: String, image: String? = null) =
        CollectionArtist(Artist(id = "local-artist-$name", name = name, imageUrl = image), key = name.lowercase(), trackCount = 1, isLocal = true)

    @Test
    fun `keys fold case and spaces`() {
        assertEquals(CollectionArtLookup.albumArtKey(" Anything ", "Phoebe Bridgers"), CollectionArtLookup.albumArtKey("anything", "phoebe bridgers "))
        assertEquals(CollectionArtLookup.artistArtKey("Low "), CollectionArtLookup.artistArtKey("low"))
    }

    @Test
    fun `a stored cover wins over a looked-up one`() {
        val looked = mapOf(CollectionArtLookup.albumArtKey("A", "B") to "https://looked")
        assertEquals("https://stored", CollectionArtLookup.albumCover(album("A", "B", "https://stored"), looked))
        assertEquals("https://looked", CollectionArtLookup.albumCover(album("A", "B", " "), looked))
        assertNull(CollectionArtLookup.albumCover(album("C", "B"), looked))
    }

    @Test
    fun `an artist photo falls back to the looked-up one`() {
        val looked = mapOf(CollectionArtLookup.artistArtKey("Low") to "https://low")
        assertEquals("https://low", CollectionArtLookup.artistPhoto(artist("Low"), looked))
        assertEquals("https://own", CollectionArtLookup.artistPhoto(artist("Low", "https://own"), looked))
    }

    @Test
    fun `a shown card without a cover is looked up once and kept in memory`() = runTest {
        var asks = 0
        val lookup = CollectionArtLookup(
            albumArt = { _, _ -> asks++; "https://cover" },
            artistImage = { null },
            scope = backgroundScope,
        )
        lookup.albumShown(album("A", "B"))
        testScheduler.runCurrent()
        lookup.albumShown(album("A", "B"))
        testScheduler.runCurrent()
        assertEquals(1, asks)
        assertEquals("https://cover", lookup.looked.value[CollectionArtLookup.albumArtKey("A", "B")])
    }

    @Test
    fun `a card that has a cover asks nothing`() = runTest {
        var asks = 0
        val lookup = CollectionArtLookup(albumArt = { _, _ -> asks++; null }, artistImage = { asks++; null }, scope = backgroundScope)
        lookup.albumShown(album("A", "B", "https://stored"))
        lookup.artistShown(artist("Low", "https://own"))
        testScheduler.runCurrent()
        assertEquals(0, asks)
    }

    @Test
    fun `a lookup that threw is asked again`() = runTest {
        var asks = 0
        val lookup = CollectionArtLookup(
            albumArt = { _, _ -> null },
            artistImage = { asks++; if (asks == 1) throw IllegalStateException("offline") else "https://low" },
            scope = backgroundScope,
        )
        lookup.artistShown(artist("Low"))
        testScheduler.runCurrent()
        lookup.artistShown(artist("Low"))
        testScheduler.runCurrent()
        assertEquals(2, asks)
        assertEquals("https://low", lookup.looked.value[CollectionArtLookup.artistArtKey("Low")])
    }

    @Test
    fun `a lookup that found nothing is not asked again`() = runTest {
        var asks = 0
        val lookup = CollectionArtLookup(albumArt = { _, _ -> asks++; null }, artistImage = { null }, scope = backgroundScope)
        lookup.albumShown(album("A", "B"))
        testScheduler.runCurrent()
        lookup.albumShown(album("A", "B"))
        testScheduler.runCurrent()
        assertEquals(1, asks)
    }

    @Test
    fun `an album card plays its own tracks before the stored ones`() = runTest {
        val own = listOf(com.parachord.shared.model.Track(id = "local-1", title = "T", artist = "B"))
        val merged = album("A", "B").copy(tracks = own)
        var askedFor: String? = null
        assertEquals(own, CollectionLibrary.albumCardTracks(merged) { askedFor = it; emptyList() })
        assertNull(askedFor)
        val plain = album("A", "B", isLocal = false)
        val stored = listOf(com.parachord.shared.model.Track(id = "spotify-1", title = "T", artist = "B"))
        assertEquals(stored, CollectionLibrary.albumCardTracks(plain) { askedFor = it; stored })
        assertEquals(plain.album.id, askedFor)
    }
}
