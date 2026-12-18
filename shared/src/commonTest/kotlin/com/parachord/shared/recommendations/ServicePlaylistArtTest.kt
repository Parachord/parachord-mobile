package com.parachord.shared.recommendations

import com.parachord.shared.home.HistoryMix
import com.parachord.shared.model.Track
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ServicePlaylistArtTest {

    private fun mix(url: String, mosaic: List<String>) =
        HistoryMix(id = url, name = "Weekly Jams", title = "Weekly Jams", url = url, resolverId = "listenbrainz", resolverName = "ListenBrainz", mosaic = mosaic)

    private fun track(n: Int, art: String? = null, album: String? = "Album $n") =
        Track(id = "t$n", title = "T$n", artist = "Artist $n", album = album, artworkUrl = art)

    @Test fun theTilesMosaicIsFoundByItsLink() {
        val mixes = listOf(mix("https://listenbrainz.org/playlist/a/", listOf("1", "2", "3", "4")), mix("https://listenbrainz.org/playlist/b/", listOf("x")))
        assertEquals(listOf("1", "2", "3", "4"), mixMosaicFor(mixes, "https://listenbrainz.org/playlist/a"))
        assertEquals(emptyList(), mixMosaicFor(mixes, "https://listenbrainz.org/playlist/c/"))
    }

    @Test fun tracksWithCoversNeedNoLookups() = runTest {
        var asked = 0
        val covers = servicePlaylistMosaic(
            (1..6).map { track(it, art = "art$it") }, shown = emptyList(),
            albumArt = { _, _ -> asked++; null }, artistImage = { asked++; null },
        )
        assertEquals(listOf("art1", "art2", "art3", "art4"), covers)
        assertEquals(0, asked)
    }

    @Test fun coverlessTracksGetTheirAlbumCoverThenTheArtistsPhotoAsOnHome() = runTest {
        val covers = servicePlaylistMosaic(
            listOf(track(1), track(2, album = null), track(3, art = "own3")), shown = emptyList(),
            albumArt = { album, _ -> if (album == "Album 1") "album1" else null },
            artistImage = { artist -> "photo of $artist" },
        )
        assertEquals(listOf("album1", "photo of Artist 2", "own3"), covers)
    }

    @Test fun neverFewerCoversThanTheHeaderAlreadyShows() = runTest {
        val shown = listOf("1", "2", "3", "4")
        val covers = servicePlaylistMosaic(
            listOf(track(1)), shown = shown,
            albumArt = { _, _ -> throw IllegalStateException("offline") }, artistImage = { null },
        )
        assertEquals(shown, covers)
    }
}
