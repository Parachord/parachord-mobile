package com.parachord.shared.sync

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** Album and artist removal markers (#1037, desktop parachord#1815 / #1819). */
class CollectionTombstonesTest {
    private class FakeStore : TombstoneStore {
        var data: MutableMap<String, MutableMap<String, Tombstone>> = mutableMapOf()
        override fun read() = data.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
        override fun write(d: Map<String, Map<String, Tombstone>>) {
            data = d.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
        }
    }

    @Test fun `the store keys match desktop's`() {
        assertEquals("removed_track_tombstones", TombstoneKind.TRACKS.storeKey)
        assertEquals("removed_album_tombstones", TombstoneKind.ALBUMS.storeKey)
        assertEquals("removed_artist_tombstones", TombstoneKind.ARTISTS.storeKey)
        assertEquals(KvTombstoneStore.KEY, TombstoneKind.TRACKS.storeKey)
    }

    @Test fun `each kind keeps its own markers`() = runTest {
        val tracks = FakeStore(); val albums = FakeStore(); val artists = FakeStore()
        val svc = TrackTombstoneService(tracks, mapOf(TombstoneKind.ALBUMS to albums, TombstoneKind.ARTISTS to artists))
        svc.forKind(TombstoneKind.ALBUMS).addAll(listOf(TombstoneEntry("spotify", "x")))

        assertEquals(listOf("x"), svc.filterRemote(listOf("x"), "spotify") { it }.filtered, "a song with the same id is not hidden")
        assertEquals(listOf("x"), svc.forKind(TombstoneKind.ARTISTS).filterRemote(listOf("x"), "spotify") { it }.filtered)
        assertEquals(emptyList<String>(), svc.forKind(TombstoneKind.ALBUMS).filterRemote(listOf("x"), "spotify") { it }.filtered)
        assertEquals<Set<String>?>(setOf("x"), albums.data["spotify"]?.keys)
        assertEquals(emptyMap<String, Map<String, Tombstone>>(), tracks.data)
    }

    @Test fun `forKind tracks is the service itself and other kinds are reused`() {
        val svc = TrackTombstoneService(FakeStore(), mapOf(TombstoneKind.ALBUMS to FakeStore()))
        assertSame(svc, svc.forKind(TombstoneKind.TRACKS))
        assertSame(svc.forKind(TombstoneKind.ALBUMS), svc.forKind(TombstoneKind.ALBUMS))
        assertNotSame(svc.forKind(TombstoneKind.ALBUMS), svc.forKind(TombstoneKind.ARTISTS))
    }

    @Test fun `pruneAll sweeps every kind`() = runTest {
        val old = Tombstone(removedAt = 1L)
        val tracks = FakeStore().apply { data = mutableMapOf("spotify" to mutableMapOf("t" to old)) }
        val albums = FakeStore().apply { data = mutableMapOf("spotify" to mutableMapOf("a" to old)) }
        val artists = FakeStore().apply { data = mutableMapOf("applemusic" to mutableMapOf("r" to old)) }
        val svc = TrackTombstoneService(tracks, mapOf(TombstoneKind.ALBUMS to albums, TombstoneKind.ARTISTS to artists))
        assertEquals(3, svc.pruneAll())
        assertEquals(emptyMap<String, Map<String, Tombstone>>(), albums.data)
        assertEquals(emptyMap<String, Map<String, Tombstone>>(), artists.data)
    }

    @Test fun `an album's entries come from its Spotify id and its synced id`() {
        assertEquals(
            listOf(TombstoneEntry("spotify", "sp1")),
            TrackTombstoneService.deriveAlbumEntries(Album(id = "spotify-sp1", title = "T", artist = "A", spotifyId = "sp1")),
        )
        assertEquals(
            listOf(TombstoneEntry("applemusic", "l.123")),
            TrackTombstoneService.deriveAlbumEntries(Album(id = "applemusic-l.123", title = "T", artist = "A")),
        )
        assertEquals(
            listOf(TombstoneEntry("spotify", "sp2")),
            TrackTombstoneService.deriveAlbumEntries(Album(id = "search-x", title = "T", artist = "A", spotifyId = "sp2")),
        )
        assertEquals(emptyList<TombstoneEntry>(), TrackTombstoneService.deriveAlbumEntries(Album(id = "local-x", title = "T", artist = "A")))
    }

    @Test fun `an artist's entries come from its Spotify id and its synced id`() {
        assertEquals(
            listOf(TombstoneEntry("applemusic", "r.9")),
            TrackTombstoneService.deriveArtistEntries(Artist(id = "applemusic-r.9", name = "A")),
        )
        assertEquals(
            listOf(TombstoneEntry("spotify", "sp")),
            TrackTombstoneService.deriveArtistEntries(Artist(id = "spotify-sp", name = "A", spotifyId = "sp")),
        )
    }
}
