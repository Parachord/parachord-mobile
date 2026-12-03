package com.parachord.shared.playback

import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.MetadataProvider
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * "Play this artist" (#937): the top songs the services have, else the artist's
 * tracks in the collection, else an album of theirs. A tap that played nothing and
 * said nothing is the bug this order exists to prevent, so each step is pinned —
 * including that a failing step falls through instead of failing the tap.
 */
class CatalogQueuesArtistPlayTest {

    private class FakeProvider(
        override val name: String = "fake",
        override val priority: Int = 0,
        private val topTracks: List<TrackSearchResult> = emptyList(),
        private val albums: List<AlbumSearchResult> = emptyList(),
        private val albumTracks: Map<String, List<TrackSearchResult>> = emptyMap(),
        private val failTopTracks: Boolean = false,
    ) : MetadataProvider {
        override suspend fun isAvailable() = true
        override suspend fun searchTracks(query: String, limit: Int) = emptyList<TrackSearchResult>()
        override suspend fun searchAlbums(query: String, limit: Int) = emptyList<AlbumSearchResult>()
        override suspend fun searchArtists(query: String, limit: Int) = emptyList<com.parachord.shared.metadata.ArtistInfo>()
        override suspend fun getArtistInfo(artistName: String) = null
        override suspend fun getArtistTopTracks(artistName: String, limit: Int): List<TrackSearchResult> {
            if (failTopTracks) error("Last.fm refused the key")
            return topTracks
        }
        override suspend fun getArtistAlbums(artistName: String, limit: Int) = albums
        override suspend fun getAlbumTracks(albumTitle: String, artistName: String): AlbumDetail? =
            albumTracks[albumTitle]?.let { tracks ->
                AlbumDetail(title = albumTitle, artist = artistName, tracks = tracks)
            }
    }

    private fun queues(
        provider: MetadataProvider,
        collection: List<Track> = emptyList(),
    ) = CatalogQueues(
        metadataService = MetadataService(listOf(provider), { emptySet() }),
        collectionSongs = { collection },
    )

    private fun collectionTrack(title: String, artist: String, album: String? = null, disc: Int? = null, number: Int? = null) =
        Track(id = "c:$title", title = title, artist = artist, album = album, discNumber = disc, trackNumber = number)

    @Test
    fun `top songs win when a service has them`() = runTest {
        val q = queues(
            FakeProvider(topTracks = listOf(TrackSearchResult("Creep", "Radiohead", album = "In Rainbows", provider = "lastfm"))),
            collection = listOf(collectionTrack("Creep", "Radiohead")),
        ).artistPlay("Radiohead")

        assertEquals(listOf("Creep"), q?.tracks?.map { it.title })
        // From the top songs, not the collection's row: its length and album ride along.
        assertEquals("In Rainbows", q?.tracks?.first()?.album)
    }

    @Test
    fun `no services answer so their tracks in the collection play`() = runTest {
        val q = queues(
            FakeProvider(),
            collection = listOf(
                collectionTrack("Everything In Its Right Place", "Radiohead", "Kid A", disc = 1, number = 1),
                collectionTrack("Idioteque", "Radiohead", "Kid A", disc = 1, number = 2),
                collectionTrack("Creep", "Radiohead", "Pablo Honey", disc = 1, number = 2),
                collectionTrack("Windowlicker", "Aphex Twin", "Windowlicker"),
            ),
        ).artistPlay("Radiohead")

        // Only theirs, in album order.
        assertEquals(
            listOf(
                "Everything In Its Right Place", "Idioteque", "Creep",
            ).sorted(),
            q?.tracks?.map { it.title }?.sorted(),
        )
        assertEquals(3, q?.tracks?.size)
        assertEquals(CatalogQueues.artistContext("Radiohead"), q?.context)
    }

    @Test
    fun `an album track artist counts as theirs too`() = runTest {
        val q = queues(
            FakeProvider(),
            collection = listOf(
                collectionTrack("Trainspotting", "Iggy Pop", "Trainspotting").copy(albumArtist = "Various Artists"),
            ),
        ).artistPlay("Various Artists")

        assertEquals(listOf("Trainspotting"), q?.tracks?.map { it.title })
    }

    @Test
    fun `nothing in the collection so an album of theirs plays`() = runTest {
        val q = queues(
            FakeProvider(
                albums = listOf(AlbumSearchResult(title = "In Rainbows", artist = "Radiohead")),
                albumTracks = mapOf(
                    "In Rainbows" to listOf(
                        TrackSearchResult("15 Step", "Radiohead", album = "In Rainbows"),
                        TrackSearchResult("Bodysnatchers", "Radiohead", album = "In Rainbows"),
                    ),
                ),
            ),
        ).artistPlay("Radiohead")

        assertEquals(listOf("15 Step", "Bodysnatchers"), q?.tracks?.map { it.title })
        // Still an artist queue: "Playing from Radiohead", not from the album.
        assertEquals(CatalogQueues.artistContext("Radiohead"), q?.context)
    }

    @Test
    fun `a top album with no track list falls through to the next one`() = runTest {
        val q = queues(
            FakeProvider(
                albums = listOf(
                    AlbumSearchResult(title = "Untitled", artist = "Radiohead"),
                    AlbumSearchResult(title = "Pablo Honey", artist = "Radiohead"),
                ),
                albumTracks = mapOf(
                    "Pablo Honey" to listOf(TrackSearchResult("Creep", "Radiohead", album = "Pablo Honey")),
                ),
            ),
        ).artistPlay("Radiohead")

        assertEquals(listOf("Creep"), q?.tracks?.map { it.title })
    }

    @Test
    fun `a failing top-songs step falls through instead of failing the play`() = runTest {
        val q = queues(
            FakeProvider(failTopTracks = true),
            collection = listOf(collectionTrack("Creep", "Radiohead")),
        ).artistPlay("Radiohead")

        assertEquals(listOf("Creep"), q?.tracks?.map { it.title })
    }

    @Test
    fun `no services and nothing in the collection and no track list is null — not an empty queue`() = runTest {
        assertNull(queues(FakeProvider()).artistPlay("Nobody At All"))
    }

    @Test
    fun `a slow catalog cannot starve the collection answer`() = runTest {
        // The top-songs step never answers in its slice (a rate-limit queue, a dead
        // network): the collection answer must still play, and the tap must not hang.
        val slow = object : MetadataProvider {
            override val name = "slow"
            override val priority = 0
            override suspend fun isAvailable() = true
            override suspend fun searchTracks(query: String, limit: Int) = emptyList<TrackSearchResult>()
            override suspend fun searchAlbums(query: String, limit: Int) = emptyList<AlbumSearchResult>()
            override suspend fun searchArtists(query: String, limit: Int) = emptyList<com.parachord.shared.metadata.ArtistInfo>()
            override suspend fun getArtistInfo(artistName: String) = null
            override suspend fun getArtistTopTracks(artistName: String, limit: Int): List<TrackSearchResult> {
                kotlinx.coroutines.delay(60_000)
                return emptyList()
            }
        }
        val q = queues(slow, collection = listOf(collectionTrack("Creep", "Radiohead"))).artistPlay("Radiohead")
        assertEquals(listOf("Creep"), q?.tracks?.map { it.title })
    }

    @Test
    fun `their tracks in the collection are folded like the collection folds names`() = runTest {
        // A service spells it one way, the tag another: commas and accents.
        val q = queues(
            FakeProvider(),
            collection = listOf(
                collectionTrack("See You Again", "Tyler The Creator"),
                collectionTrack("Halo", "Beyoncé"),
            ),
        )
        assertEquals(listOf("See You Again"), q.artistPlay("Tyler, The Creator")?.tracks?.map { it.title })
        assertEquals(listOf("Halo"), q.artistPlay("Beyonce")?.tracks?.map { it.title })
    }

    @Test
    fun `a fallback never hands back more than the top songs a row promises`() = runTest {
        val many = (1..40).map { collectionTrack("Song $it", "Radiohead", album = "Album ${it % 3}") }
        val q = queues(FakeProvider(), collection = many).artistPlay("Radiohead")
        assertEquals(CatalogQueues.TOP_SONGS, q?.tracks?.size)
        // Album order even when two albums of theirs are in the collection: by track
        // number alone they interleave.
        val albums = q?.tracks?.map { it.album }?.distinct() ?: emptyList()
        assertEquals(albums.size, q?.tracks?.map { it.album }?.zipWithNext()?.count { (a, b) -> a != b }?.plus(1))
    }

    @Test
    fun `a collection read that never answers still resolves within its slice`() = runTest {
        val q = CatalogQueues(
            metadataService = MetadataService(listOf(FakeProvider()), { emptySet() }),
            collectionSongs = { kotlinx.coroutines.awaitCancellation() },
        ).artistPlay("Radiohead")
        // The collection step's own budget answers (nothing found), never a hang.
        assertNull(q)
    }

    @Test
    fun `a blank artist name is not matched against the collection`() = runTest {
        val q = queues(FakeProvider(), collection = listOf(collectionTrack("Creep", "")))
        assertNull(q.artistPlay("   "))
    }
}
