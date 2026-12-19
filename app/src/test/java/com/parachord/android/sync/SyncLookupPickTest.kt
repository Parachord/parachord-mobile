package com.parachord.android.sync

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.AppleMusicItem
import com.parachord.shared.api.AppleMusicLibraryClient
import com.parachord.shared.api.AppleMusicSearchResponse
import com.parachord.shared.api.SpAlbumRef
import com.parachord.shared.api.SpArtistRef
import com.parachord.shared.api.SpExternalIds
import com.parachord.shared.api.SpPaginated
import com.parachord.shared.api.SpSearchResponse
import com.parachord.shared.api.SpTrack
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.sync.AppleMusicSyncProvider
import com.parachord.shared.sync.SpotifySyncProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which recording a sync push writes for a track with no id on the service
 * (#1003). Port of desktop's `tests/sync/resolve-tracks-album-pick.test.js`.
 * A lookup nobody answered is covered by `HydrationUnreachableTest` (Spotify)
 * and `AppleMusicItunesBreakerTest` (Apple Music).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncLookupPickTest {

    private data class Hit(
        val id: Long,
        val title: String?,
        val artist: String?,
        val album: String?,
        val isrc: String? = null,
        val playable: Boolean? = null,
    )

    private val studio = Hit(1, "Leaders", "Katatonia", "The Great Cold Distance", "GBCQV0600001")
    private val live = Hit(2, "Leaders", "Katatonia", "Live Consternation", "GBCQV0700002")

    private fun spotifyClient(hits: List<Hit>) = mockk<SpotifyClient> {
        coEvery { search(any(), any(), any(), any(), any()) } returns SpSearchResponse(
            tracks = SpPaginated(items = hits.map {
                SpTrack(
                    id = it.id.toString(),
                    name = it.title,
                    artists = listOf(SpArtistRef(name = it.artist)),
                    album = SpAlbumRef(name = it.album),
                    isPlayable = it.playable,
                    externalIds = SpExternalIds(it.isrc),
                )
            }),
        )
    }

    private suspend fun spotify(
        hits: List<Hit>, title: String = "Leaders", album: String? = null, isrc: String? = null,
    ): Long? = SpotifySyncProvider(spotifyClient(hits))
        .searchForTrackId(title, "Katatonia", album, isrc)
        ?.removePrefix("spotify:track:")?.toLong()

    /** The exact ISRC lookup isn't asked (no ISRC), so the iTunes search decides. */
    private suspend fun itunes(hits: List<Hit>, title: String = "Leaders", album: String? = null): Long? {
        val catalog = mockk<AppleMusicClient> {
            coEvery { search(any(), any(), any(), any(), any()) } returns AppleMusicSearchResponse(
                results = hits.map {
                    AppleMusicItem(
                        kind = "song", trackId = it.id, trackName = it.title,
                        artistName = it.artist, collectionName = it.album,
                    )
                },
            )
        }
        return AppleMusicSyncProvider(
            api = mockk<AppleMusicLibraryClient>(relaxed = true), catalogClient = catalog, nowMs = { 0L },
        ).searchForTrackId(title, "Katatonia", album, isrc = null)?.toLong()
    }

    private suspend fun both(hits: List<Hit>, title: String = "Leaders", album: String? = null): List<Long?> =
        listOf(spotify(hits, title, album), itunes(hits, title, album))

    private fun onBoth(id: Long?) = listOf(id, id)

    @Test
    fun `the copy on the album asked for wins, whatever the order`() = runTest {
        for (hits in listOf(listOf(live, studio), listOf(studio, live))) {
            assertEquals(onBoth(1), both(hits, album = "The Great Cold Distance"))
            assertEquals(onBoth(2), both(hits, album = "Live Consternation"))
        }
    }

    @Test
    fun `Spotify — the ISRC settles it, over the album and the order`() = runTest {
        assertEquals(1L, spotify(listOf(live, studio), album = "Live Consternation", isrc = studio.isrc))
    }

    @Test
    fun `Spotify — a pick made on ISRC counts even when its names differ`() = runTest {
        val renamed = studio.copy(title = "Ledare", artist = "カタトニア")
        assertEquals(1L, spotify(listOf(renamed), isrc = studio.isrc))
    }

    @Test
    fun `another album's copy is still used when it is the only one`() = runTest {
        assertEquals(onBoth(2), both(listOf(live), album = "The Great Cold Distance"))
    }

    @Test
    fun `the right track is found behind another artist's song`() = runTest {
        val cover = Hit(3, "Leaders", "Someone Else", "Covers")
        assertEquals(onBoth(1), both(listOf(cover, studio)))
    }

    @Test
    fun `a wrong artist is dropped, even on the album asked for`() = runTest {
        val cover = studio.copy(id = 3, artist = "Someone Else")
        assertEquals(onBoth(null), both(listOf(cover), album = "The Great Cold Distance"))
    }

    @Test
    fun `symbol-only titles are never matched to each other`() = runTest {
        assertEquals(onBoth(null), both(listOf(studio.copy(title = "???")), title = "!!!", album = studio.album))
    }

    @Test
    fun `Spotify — a track that can't be played is never picked`() = runTest {
        assertNull(spotify(listOf(studio.copy(playable = false)), isrc = studio.isrc))
        assertEquals(2L, spotify(listOf(studio.copy(playable = false), live), album = studio.album))
    }

    @Test
    fun `Spotify is asked once, for 10 results, without the album in the query`() = runTest {
        val client = spotifyClient(listOf(studio))
        SpotifySyncProvider(client).searchForTrackId("Leaders", "Katatonia", "The Great Cold Distance", null)
        coVerify(exactly = 1) { client.search(any(), any(), any(), any(), any()) }
        coVerify {
            client.search(
                query = "track:\"Leaders\" artist:\"Katatonia\"", type = "track", limit = 10,
                market = any(), throwOnServerError = true,
            )
        }
    }
}
