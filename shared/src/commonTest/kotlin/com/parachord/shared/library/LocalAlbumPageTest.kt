package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    // The files load beside the providers, never ahead of them (#713 review 1):
    // an album with no files asks its providers at once, as before the merge.

    @Test
    fun `the providers start at once while the files are still loading`() = runTest {
        val shownAt = mutableListOf<Long>()
        val shown = withLocalAlbumFallback(
            flowOf(answer("Local Album One", "A")),
            "Local Album One",
        ) { delay(3_000); null }.onEach { shownAt += testScheduler.currentTime }.toList()
        assertEquals(listOf(answer("Local Album One", "A")), shown)
        assertEquals(listOf(0L), shownAt)
    }

    @Test
    fun `an answer for another album shown before the files arrive is replaced by them`() = runTest {
        val local = localAlbum(file("A", "Local Album One"))
        val wrong = answer("Test Band Live", "x")
        val accepted = answer("Local Album One", "A", "B")
        val shown = withLocalAlbumFallback(
            flow { emit(wrong); delay(5_000); emit(answer("Test Band Live", "y")); emit(accepted) },
            "Local Album One",
        ) { delay(100); local }.toList()
        assertEquals(listOf(wrong, localAlbumDetail(local), accepted), shown)
    }

    @Test
    fun `an accepted answer before the files arrive keeps the page`() = runTest {
        val local = localAlbum(file("A", "Local Album One"))
        val accepted = answer("Local Album One", "A", "B")
        val shown = withLocalAlbumFallback(flowOf(accepted), "Local Album One") { delay(100); local }.toList()
        assertEquals(listOf(accepted), shown)
    }

    @Test
    fun `a provider failure while the files load still shows the files`() = runTest {
        val local = localAlbum(file("A", "Local Album One"))
        val shown = withLocalAlbumFallback(flow<AlbumDetail> { throw IllegalStateException("offline") }, "Local Album One") {
            delay(100); local
        }.toList()
        assertEquals(listOf(localAlbumDetail(local)), shown)
    }

    @Test
    fun `a provider failure with no files is still a failure`() = runTest {
        assertFailsWith<IllegalStateException> {
            withLocalAlbumFallback(flow<AlbumDetail> { throw IllegalStateException("offline") }, "Local Album One") { null }.toList()
        }
    }

    @Test
    fun `a files lookup that throws leaves the providers' answers`() = runTest {
        val a = answer("Local Album One", "A")
        val shown = withLocalAlbumFallback(flowOf(a), "Local Album One") { throw IllegalStateException("db") }.toList()
        assertEquals(listOf(a), shown)
    }

    @Test
    fun `the discography starts at once and the local albums join when nothing was found`() = runTest {
        val local = CollectionLibrary.deriveLocalAlbums(listOf(file("Old Friends", "Cardinal", artist = "Pinegrove")))
        val shownAt = mutableListOf<Long>()
        val shown = withLocalDiscography(flowOf(emptyList())) { delay(2_000); local }
            .onEach { shownAt += testScheduler.currentTime }.toList()
        assertEquals(listOf(emptyList(), listOf(localAlbumSearchResult(local.single()))), shown)
        assertEquals(listOf(0L, 2_000L), shownAt)
    }

    @Test
    fun `a found discography doesn't wait for the local albums`() = runTest {
        val found = listOf(AlbumSearchResult(title = "Skylight", artist = "Pinegrove"))
        var asked = false
        val shown = withLocalDiscography(flowOf(found)) { asked = true; delay(10_000); emptyList() }.toList()
        assertEquals(listOf(found), shown)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `the already-saved message names the album`() {
        assertEquals("“Anything” is already in your collection", CollectionCopy.albumAlreadySaved("Anything"))
    }

    @Test
    fun `a save says something only when nothing was written`() {
        assertNull(CollectionCopy.afterAlbumSave("Anything", saved = true))
        assertEquals("“Anything” is already in your collection", CollectionCopy.afterAlbumSave("Anything", saved = false))
    }
}
