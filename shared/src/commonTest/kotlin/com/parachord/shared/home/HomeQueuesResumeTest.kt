package com.parachord.shared.home

import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.ArtistInfo
import com.parachord.shared.metadata.MetadataProvider
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueues
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeQueuesResumeTest {
    private fun track(t: String) = Track(id = t, title = t, artist = "A")
    private val abc = listOf(track("a"), track("b"), track("c"))

    private fun entry(
        context: PlaybackContext,
        played: List<String> = emptyList(),
        resumeKey: String? = null,
    ) = RecentContext("k", context, 1L, 3, played, resumeKey)

    private fun key(t: String) = RecentContexts.trackKey(track(t))!!

    private fun queues(
        playlist: List<Track> = abc,
        mix: List<Track> = emptyList(),
        weekly: suspend (String) -> List<Track> = { emptyList() },
        shuffle: Boolean = false,
    ) = HomeQueues(
        lovedTracks = { emptyList() },
        playlistTracks = { playlist },
        mixTracks = { mix },
        catalogQueues = CatalogQueues(MetadataService(emptyList(), { emptySet() })),
        collectionRadio = { null },
        weeklyTracks = weekly,
        shuffleOn = { shuffle },
    )

    private val playlistTile = Playlist(id = "p", name = "P")

    @Test
    fun `a resumed playlist plays from the resume point`() = runTest {
        val ctx = PlaybackContext(PLAYLIST_CONTEXT, "P", "p")
        val tile = JumpTile.Playlist(playlistTile, "x", entry(ctx, listOf(key("a")), key("b")))
        val r = queues().tile(tile)
        assertEquals(HomeQueue.Play(listOf(track("b"), track("c")), ctx), r)
    }

    @Test
    fun `a resumed playlist with shuffle on plays only the unplayed tracks`() = runTest {
        val ctx = PlaybackContext(PLAYLIST_CONTEXT, "P", "p")
        val tile = JumpTile.Playlist(playlistTile, "x", entry(ctx, listOf(key("a"), key("c")), key("b")))
        val r = queues(shuffle = true).tile(tile)
        assertEquals(HomeQueue.Play(listOf(track("b")), ctx), r)
    }

    @Test
    fun `a resume point that has gone plays the whole playlist`() = runTest {
        val ctx = PlaybackContext(PLAYLIST_CONTEXT, "P", "p")
        val tile = JumpTile.Playlist(playlistTile, "x", entry(ctx, listOf(key("z")), key("z")))
        val r = queues().tile(tile)
        assertEquals(HomeQueue.Play(abc, ctx), r)
    }

    @Test
    fun `an unsaved weekly playlist loads by its ListenBrainz id and plays under its own context`() = runTest {
        val ctx = PlaybackContext(WEEKLY_JAM_CONTEXT, "Jams", "lb-1")
        var asked: String? = null
        val q = queues(weekly = { id -> asked = id; abc })
        val r = q.tile(JumpTile.UnsavedPlaylist(ctx, entry(ctx, listOf(key("a")), key("b")), "x"))
        assertEquals("lb-1", asked)
        assertEquals(HomeQueue.Play(listOf(track("b"), track("c")), ctx), r)
    }

    @Test
    fun `an unsaved service playlist loads by its link`() = runTest {
        val ctx = PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Mix", "https://x/pl")
        var asked: String? = null
        val q = HomeQueues(
            lovedTracks = { emptyList() },
            playlistTracks = { emptyList() },
            mixTracks = { url -> asked = url; abc },
            catalogQueues = CatalogQueues(MetadataService(emptyList(), { emptySet() })),
            collectionRadio = { null },
        )
        val r = q.tile(JumpTile.UnsavedPlaylist(ctx, entry(ctx), "x"))
        assertEquals("https://x/pl", asked)
        assertEquals(HomeQueue.Play(abc, ctx), r)
    }

    @Test
    fun `an unsaved playlist you last played rather than left unfinished plays from the top`() = runTest {
        val ctx = PlaybackContext(WEEKLY_JAM_CONTEXT, "Jams", "lb-1")
        val q = queues(weekly = { abc })
        val r = q.tile(JumpTile.UnsavedPlaylist(ctx, entry(ctx, listOf(key("a")), key("b")), "x", resumes = false))
        assertEquals(HomeQueue.Play(abc, ctx), r)
    }

    @Test
    fun `an unsaved playlist that loads nothing fails with could not load`() = runTest {
        val ctx = PlaybackContext(WEEKLY_JAM_CONTEXT, "Jams", "lb-1")
        val r = queues().tile(JumpTile.UnsavedPlaylist(ctx, entry(ctx), "x"))
        assertEquals(HomeQueue.Failed(HomeCopy.couldNotLoad("Jams")), r)
    }

    private class AlbumProvider(private val titles: List<String>) : MetadataProvider {
        override val name = "fake"
        override val priority = 0
        override suspend fun isAvailable() = true
        override suspend fun searchTracks(query: String, limit: Int) = emptyList<TrackSearchResult>()
        override suspend fun searchAlbums(query: String, limit: Int) = emptyList<AlbumSearchResult>()
        override suspend fun searchArtists(query: String, limit: Int) = emptyList<ArtistInfo>()
        override suspend fun getArtistInfo(artistName: String) = null
        override suspend fun getArtistTopTracks(artistName: String, limit: Int) = emptyList<TrackSearchResult>()
        override suspend fun getArtistAlbums(artistName: String, limit: Int) = emptyList<AlbumSearchResult>()
        override suspend fun getAlbumTracks(albumTitle: String, artistName: String) = AlbumDetail(
            title = albumTitle,
            artist = artistName,
            tracks = titles.mapIndexed { i, t -> TrackSearchResult(t, artistName, album = albumTitle, provider = "fake") },
        )
    }

    @Test
    fun `a resumed album plays from the resume point under the album context`() = runTest {
        val q = HomeQueues(
            lovedTracks = { emptyList() },
            playlistTracks = { emptyList() },
            mixTracks = { emptyList() },
            catalogQueues = CatalogQueues(MetadataService(listOf(AlbumProvider(listOf("a", "b", "c"))), { emptySet() })),
            collectionRadio = { null },
        )
        val album = LoveAlbum("Alb", "A", "a", null)
        val ctx = jumpTileContext(JumpTile.Album(album))
        val r = q.tile(JumpTile.Album(album, entry(ctx, listOf(key("a")), key("b"))))
        val play = r as HomeQueue.Play
        assertEquals(listOf("b", "c"), play.tracks.map { it.title })
        assertEquals(ctx, play.context)
    }

    @Test
    fun `a resumed mix plays from the resume point under the mix context`() = runTest {
        val mix = HistoryMix("m", "m", "Mix", url = "https://x/mix", resolverId = null, resolverName = null)
        val ctx = jumpTileContext(JumpTile.Mix(mix))
        val r = queues(mix = abc).tile(JumpTile.Mix(mix, resume = entry(ctx, listOf(key("a")), key("b"))))
        assertEquals(HomeQueue.Play(listOf(track("b"), track("c")), ctx), r)
    }

    @Test
    fun `a tile with no resume entry plays the whole queue unchanged`() = runTest {
        val ctx = PlaybackContext(PLAYLIST_CONTEXT, "P", "p")
        val r = queues().tile(JumpTile.Playlist(playlistTile, "x", null))
        assertEquals(HomeQueue.Play(abc, ctx), r)
    }
}
