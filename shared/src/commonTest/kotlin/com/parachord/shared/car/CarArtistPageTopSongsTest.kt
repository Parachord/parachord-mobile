package com.parachord.shared.car

import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.CatalogQueues
import com.parachord.shared.playback.PlaybackContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The car's artist page offers "Play top 10 tracks" only when a service really has
 * their top songs (#937 review). The page used to ask the *fallback* rule, which
 * answers with their collection tracks for every artist in the library — so the row
 * appeared, promised top songs, played their whole collection, and the page's own
 * song rows disappeared.
 */
class CarArtistPageTopSongsTest {

    private val tracks = listOf(
        Track(id = "1", title = "Roads", artist = "Portishead", album = "Dummy"),
        Track(id = "2", title = "Mysterons", artist = "Portishead", album = "Dummy"),
    )

    @Test
    fun `no top songs in the catalog lists their library songs instead`() = runTest {
        val source = LibrarySource(tracks)
        val b = CarBrowse(source, artistTopSongs = { null })
        val key = CarIds.artistKeyOrNull(b.children(CarIds.ARTISTS).single().id)!!
        val rows = b.children(CarIds.artist(key))

        assertTrue(rows.none { it.title == "Play top 10 tracks" })
        assertTrue(rows.any { it.title == "Roads" }, "their songs are the page: ${rows.map { it.title }}")
        assertTrue(rows.any { it.title == "Shuffle" })
    }

    @Test
    fun `top songs in the catalog offer the Play top 10 row and it plays them`() = runTest {
        val source = LibrarySource(tracks)
        val top = listOf(Track(id = "t", title = "Glory Box", artist = "Portishead"))
        val b = CarBrowse(
            source,
            artistTopSongs = { name ->
                CatalogQueue(top, PlaybackContext(type = "artist", name = name, id = name))
            },
        )
        val key = CarIds.artistKeyOrNull(b.children(CarIds.ARTISTS).single().id)!!
        val rows = b.children(CarIds.artist(key))

        assertEquals("Play top 10 tracks", rows.first().title)
        val play = b.playRequest(CarIds.artistTop(key))
        assertEquals(listOf("Glory Box"), play?.tracks?.map { it.title })
    }
}

/** A library with the given songs and nothing else. */
private class LibrarySource(private val library: List<Track>) : CarLibrarySource {
    override suspend fun playlists() = emptyList<com.parachord.shared.model.Playlist>()
    override suspend fun playlist(id: String) = null
    override suspend fun playlistTracks(playlistId: String) = emptyList<com.parachord.shared.model.PlaylistTrack>()
    override suspend fun collectionTracks() = library
    override suspend fun songs() = library
    override suspend fun collectionRadioTracks() = library
    override fun toTrack(row: com.parachord.shared.model.PlaylistTrack) =
        library.firstOrNull { it.title == row.trackTitle && it.artist == row.trackArtist }
            ?: Track(id = row.trackTitle, title = row.trackTitle, artist = row.trackArtist)
}
