package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocalAlbumPageTest {

    private fun file(title: String, album: String, artist: String = "Test Band", disc: Int? = null, n: Int? = null, year: Int? = null, art: String? = null) =
        Track(
            id = "local-$album-$title", title = title, artist = artist, album = album,
            resolver = "localfiles", discNumber = disc, trackNumber = n, year = year, artworkUrl = art,
            duration = 180_000L,
        )

    private fun localAlbum(vararg tracks: Track): CollectionAlbum =
        CollectionLibrary.deriveLocalAlbums(tracks.toList()).single()

    @Test
    fun `a provider answer for another album is refused`() {
        assertFalse(providerAlbumAccepted("Local Album One", "Test Band Live"))
        assertFalse(providerAlbumAccepted("Local Album One", null))
    }

    @Test
    fun `a provider answer for the same album with a store suffix is accepted`() {
        assertTrue(providerAlbumAccepted("Local Album One", "Local Album One - EP"))
        assertTrue(providerAlbumAccepted("Local Album One", "local album one"))
    }

    @Test
    fun `the page from files lists disc 1 before disc 2 with the files cover and year`() {
        val album = localAlbum(
            file("Second Disc Opener", "Local Album One", disc = 2, n = 1),
            file("Last of Disc One", "Local Album One", disc = 1, n = 9, year = 2019, art = "file:/cover.jpg"),
            file("First", "Local Album One", disc = 1, n = 1),
        )
        val detail = localAlbumDetail(album)
        assertEquals(listOf("First", "Last of Disc One", "Second Disc Opener"), detail.tracks.map { it.title })
        assertEquals("Local Album One", detail.title)
        assertEquals("Test Band", detail.artist)
        assertEquals("file:/cover.jpg", detail.artworkUrl)
        assertEquals(2019, detail.year)
        assertEquals(LOCAL_FILES_SOURCE, detail.catalogSource)
        assertEquals(180_000L, detail.tracks.first().duration)
    }

    @Test
    fun `an artist's local albums are found by folded name`() {
        val albums = CollectionLibrary.deriveLocalAlbums(
            listOf(
                file("Old Friends", "Cardinal", artist = "Pinegrove"),
                file("Other", "Other Album", artist = "Someone Else"),
            ),
        )
        val found = localArtistAlbums("pinegrove", albums)
        assertEquals(listOf("Cardinal"), found.map { it.album.title })
        assertTrue(localArtistAlbums("", albums).isEmpty())
    }

    @Test
    fun `the page album prefers the merged card with the same identity`() {
        val local = localAlbum(file("A", "Local Album One"))
        val merged = local.copy(savedIds = listOf("album-1"), isLocal = false, tracks = local.tracks!! + file("B", "Local Album One"))
        assertSame(merged, pageAlbum(local, listOf(merged)))
        assertSame(local, pageAlbum(local, emptyList()))
        assertNull(pageAlbum(null, listOf(merged)))
    }

    private fun answer(title: String, vararg tracks: String) =
        AlbumDetail(title = title, artist = "Test Band", tracks = tracks.map { TrackSearchResult(title = it, artist = "Test Band") }, provider = "musicbrainz")

    @Test
    fun `with no files the providers' answers pass unchanged`() = runTest {
        val answers = listOf(answer("Something Else", "x"), answer("Local Album One"))
        assertEquals(answers, withLocalAlbumFallback(flowOf(*answers.toTypedArray()), "Local Album One", null).toList())
    }

    @Test
    fun `with files the page shows them and only an accepted answer with tracks replaces them`() = runTest {
        val local = localAlbum(file("A", "Local Album One"))
        val accepted = answer("Local Album One - EP", "A", "B")
        val shown = withLocalAlbumFallback(
            flowOf(answer("Test Band Live", "x", "y"), answer("Local Album One"), accepted),
            "Local Album One",
            local,
        ).toList()
        assertEquals(listOf(localAlbumDetail(local), accepted), shown)
    }

    @Test
    fun `with files a failing provider still leaves the files on the page`() = runTest {
        val local = localAlbum(file("A", "Local Album One"))
        val shown = withLocalAlbumFallback(flow { throw IllegalStateException("offline") }, "Local Album One", local).toList()
        assertEquals(listOf(localAlbumDetail(local)), shown)
    }

    @Test
    fun `an artist the providers don't know gets the local albums`() = runTest {
        val local = CollectionLibrary.deriveLocalAlbums(listOf(file("Old Friends", "Cardinal", artist = "Pinegrove", year = 2016)))
        val shown = withLocalDiscography(flowOf(emptyList()), local).toList()
        assertEquals(listOf(emptyList(), listOf(localAlbumSearchResult(local.single()))), shown)
        val result = shown.last().single()
        assertEquals("Cardinal", result.title)
        assertEquals(2016, result.year)
        assertEquals("album", result.releaseType)
    }

    @Test
    fun `a failed discography with local albums shows them instead of the error`() = runTest {
        val local = CollectionLibrary.deriveLocalAlbums(listOf(file("Old Friends", "Cardinal", artist = "Pinegrove")))
        val shown = withLocalDiscography(flow<List<AlbumSearchResult>> { throw IllegalStateException("503") }, local).toList()
        assertEquals(listOf(listOf(localAlbumSearchResult(local.single()))), shown)
    }

    @Test
    fun `a known artist's discography is left as the providers gave it`() = runTest {
        val local = CollectionLibrary.deriveLocalAlbums(listOf(file("Old Friends", "Cardinal", artist = "Pinegrove")))
        val found = listOf(AlbumSearchResult(title = "Skylight", artist = "Pinegrove"))
        assertEquals(listOf(found), withLocalDiscography(flowOf(found), local).toList())
        assertEquals(listOf(emptyList<AlbumSearchResult>()), withLocalDiscography(flowOf(emptyList()), emptyList()).toList())
    }

    @Test
    fun `the already-saved message names the album`() {
        assertEquals("“Anything” is already in your collection", CollectionCopy.albumAlreadySaved("Anything"))
    }
}
