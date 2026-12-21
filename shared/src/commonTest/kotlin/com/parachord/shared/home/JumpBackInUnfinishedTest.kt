package com.parachord.shared.home

import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Port of desktop's `home-model.test.js` "unfinished contexts" (#977). */
class JumpBackInUnfinishedTest {
    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private val playlists = listOf(
        Playlist(id = "p1", name = "One", tracksChangedAt = 300),
        Playlist(id = "p2", name = "Two", tracksChangedAt = 200),
    )
    private val loves = listOf(Track(id = "A-T", title = "T", artist = "A", album = "Al"))
    private val mixList = listOf(
        HistoryMix("m1", "Jams", "Jams", url = "https://lb/m1", resolverId = "r", resolverName = "R"),
        HistoryMix("m2", "Exploration", "Exploration", url = "https://lb/m2", resolverId = "r", resolverName = "R"),
    )

    private fun entry(context: PlaybackContext, played: Int, total: Int, at: Long = now - day) = RecentContext(
        key = RecentContexts.contextKey(context)!!,
        context = context,
        lastPlayedAt = at,
        total = total,
        played = List(played) { "t$it" },
        resumeKey = "t$played",
        nextKey = "t${played + 1}",
    )

    // A finished play of a saved playlist (resumeKey null: nothing left).
    private fun lastPlayed(id: String, name: String, at: Long): RecentContext {
        val c = PlaybackContext(PLAYLIST_CONTEXT, name, id)
        return RecentContext(RecentContexts.contextKey(c)!!, c, at, total = 10, played = listOf("a", "b"))
    }

    private fun tiles(
        recent: List<RecentContext>,
        active: ActiveContexts = ActiveContexts(),
        mixes: List<HistoryMix> = mixList,
        pls: List<Playlist> = playlists,
    ) = jumpBackInTiles(pls, loves, mixes, active, now, recent)

    @Test
    fun `the unfinished playlist beats one you played since and finished — and says how far you got`() {
        val recent = listOf(lastPlayed("p1", "One", now - 1000), entry(PlaybackContext(PLAYLIST_CONTEXT, "Two", "p2"), 12, 40))
        val t = tiles(recent)[0] as JumpTile.Playlist
        assertEquals("p2", t.playlist.id)
        assertEquals("Playlist · 12 of 40 played", t.subtitle)
        assertSame(recent[1], t.resume)
    }

    @Test
    fun `a playlist context with only a name finds its playlist by title`() {
        val recent = listOf(entry(PlaybackContext(PLAYLIST_CONTEXT, "Two"), 3, 10))
        val t = jumpBackInTiles(playlists, loves, emptyList(), ActiveContexts(), now, recent)
        assertEquals("p2", (t[0] as JumpTile.Playlist).playlist.id)
    }

    @Test
    fun `an unfinished playlist that is gone or playing falls back to the one played before it`() {
        val before = lastPlayed("p1", "One", now - 2 * day)
        val gone = listOf(entry(PlaybackContext(PLAYLIST_CONTEXT, "Old", "deleted"), 3, 10), before)
        val g = tiles(gone)[0] as JumpTile.Playlist
        assertEquals("p1", g.playlist.id)
        assertEquals("Playlist · played 2d ago", g.subtitle)
        assertNull(g.resume)

        val playing = listOf(entry(PlaybackContext(PLAYLIST_CONTEXT, "Two", "p2"), 3, 10), before)
        val p = tiles(playing, ActiveContexts(playing = PlaybackContext(PLAYLIST_CONTEXT, "", "p2")))[0] as JumpTile.Playlist
        assertEquals("p1", p.playlist.id)
        assertNull(p.resume)
    }

    @Test
    fun `the unfinished album beats the album behind your latest love`() {
        val recent = listOf(entry(PlaybackContext(ALBUM_CONTEXT, "Hotbox", "Hovvdy"), 5, 11))
        val album = tiles(recent).filterIsInstance<JumpTile.Album>().single()
        assertEquals("Hotbox", album.album.album)
        assertEquals("Hovvdy", album.album.artist)
        assertEquals("Album · 5 of 11 played", album.subtitle)
        assertSame(recent[0], album.resume)
    }

    @Test
    fun `an unfinished album that is queued falls back to the latest love`() {
        val recent = listOf(entry(PlaybackContext(ALBUM_CONTEXT, "Hotbox", "Hovvdy"), 5, 11))
        val t = tiles(recent, ActiveContexts(queued = PlaybackContext(ALBUM_CONTEXT, "Hotbox", "Hovvdy")))
        val album = t.filterIsInstance<JumpTile.Album>().single()
        assertEquals("Al", album.album.album)
        assertNull(album.resume)
    }

    @Test
    fun `the unfinished mix beats the first mix if it is still among the mixes`() {
        val recent = listOf(entry(PlaybackContext(MIX_CONTEXT, "Exploration", "https://lb/m2"), 4, 50))
        val mix = tiles(recent).filterIsInstance<JumpTile.Mix>().single()
        assertEquals("m2", mix.mix.id)
        assertEquals("Made from your listening · 4 of 50 played", mix.subtitle)
        assertSame(recent[0], mix.resume)

        val gone = listOf(entry(PlaybackContext(MIX_CONTEXT, "Old", "https://lb/old"), 4, 50))
        val fallback = tiles(gone).filterIsInstance<JumpTile.Mix>().single()
        assertEquals("m1", fallback.mix.id)
        assertNull(fallback.resume)
    }

    @Test
    fun `an unsaved service playlist is offered`() {
        val ctx = PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Indie Mix", "https://open.spotify.com/playlist/xyz")
        val recent = listOf(entry(ctx, 6, 30))
        val t = tiles(recent)[0] as JumpTile.UnsavedPlaylist
        assertEquals(ctx, t.context)
        assertEquals("Playlist · 6 of 30 played", t.subtitle)
        assertSame(recent[0], t.resume)
        assertEquals("Indie Mix", jumpTileTitle(t))
        assertEquals(ctx, jumpTileContext(t))
        assertEquals("unsaved:playlist-url:https://open.spotify.com/playlist/xyz", jumpTileKey(t))
        assertEquals(JumpCandidate.Keyed("playlist-url:https://open.spotify.com/playlist/xyz"), jumpCandidate(t))
        assertTrue(jumpTileArt(t, loves).isEmpty)
    }

    @Test
    fun `a ListenBrainz Weekly Jams played from Recommendations is offered too`() {
        val ctx = PlaybackContext(WEEKLY_JAM_CONTEXT, "Week 50's Weekly Jams", "lb-1")
        val recent = listOf(entry(ctx, 3, 50))
        val t = jumpBackInTiles(playlists, emptyList(), emptyList(), ActiveContexts(), now, recent)[0] as JumpTile.UnsavedPlaylist
        assertEquals("lb-1", t.context.id)
        assertEquals(WEEKLY_JAM_CONTEXT, t.context.type)
    }

    // Desktop titles the tile with the playlist's label (its playlist ref's title), not the
    // queue's "This Week's Weekly Jams", which a tile cuts off after "This Week's" (#1030).
    @Test
    fun `a weekly tile is titled with the playlist's label — not the week`() {
        val jams = PlaybackContext(WEEKLY_JAM_CONTEXT, "This Week's Weekly Jams", "lb-1")
        val exploration = PlaybackContext(WEEKLY_EXPLORATION_CONTEXT, "Last Week's Weekly Exploration", "lb-2")
        fun tile(ctx: PlaybackContext) =
            jumpBackInTiles(playlists, emptyList(), emptyList(), ActiveContexts(), now, listOf(entry(ctx, 3, 50)))[0] as JumpTile.UnsavedPlaylist
        assertEquals("Weekly Jams", jumpTileTitle(tile(jams)))
        assertEquals("Weekly Exploration", jumpTileTitle(tile(exploration)))
        // What it plays under keeps the queue's full name.
        assertEquals(jams, jumpTileContext(tile(jams)))
    }

    @Test
    fun `Weekly Jams played from its own page is its mix card's entry`() {
        val id = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
        val lbMix = HistoryMix("jams", "Weekly Jams", "Weekly Jams", url = "https://listenbrainz.org/playlist/$id/", resolverId = "listenbrainz", resolverName = "ListenBrainz")
        val page = entry(PlaybackContext(WEEKLY_JAM_CONTEXT, "Last Week's Weekly Jams", id), 4, 50)
        val card = entry(PlaybackContext(MIX_CONTEXT, "Weekly Jams", lbMix.url), 4, 50)
        assertEquals(card.key, page.key)
        val t = tiles(listOf(page), mixes = listOf(lbMix))
        val mix = t.filterIsInstance<JumpTile.Mix>().single()
        assertEquals("jams", mix.mix.id)
        assertSame(page, mix.resume)
        assertTrue(t.none { it is JumpTile.UnsavedPlaylist })
    }

    @Test
    fun `a service playlist that is one of Home's mixes goes to the mix tile`() {
        val recent = listOf(entry(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Exploration", "https://lb/m2"), 4, 50))
        val t = tiles(recent)
        assertTrue(t.none { it is JumpTile.Playlist || it is JumpTile.UnsavedPlaylist })
        val mix = t.filterIsInstance<JumpTile.Mix>().single()
        assertEquals("m2", mix.mix.id)
        assertSame(recent[0], mix.resume)
    }

    @Test
    fun `an unsaved playlist that is playing is left out`() {
        val recent = listOf(entry(PlaybackContext(WEEKLY_JAM_CONTEXT, "Jams", "lb-1"), 3, 50))
        // Playing under another name, but the same key.
        val playing = PlaybackContext(WEEKLY_JAM_CONTEXT, "Weekly Jams", "lb-1")
        val t = jumpBackInTiles(playlists, emptyList(), emptyList(), ActiveContexts(playing = playing), now, recent)
        assertEquals(emptyList(), t)
    }

    @Test
    fun `the newest unfinished of each kind wins — and older than 14 days is ignored`() {
        val recent = listOf(
            entry(PlaybackContext(PLAYLIST_CONTEXT, "Two", "p2"), 2, 10, now - 1000),
            entry(PlaybackContext(PLAYLIST_CONTEXT, "One", "p1"), 2, 10, now - 2000),
        )
        assertEquals("p2", (tiles(recent)[0] as JumpTile.Playlist).playlist.id)
        val old = listOf(entry(PlaybackContext(PLAYLIST_CONTEXT, "Two", "p2"), 2, 10, now - 15 * day))
        assertTrue(tiles(old).none { it is JumpTile.Playlist })
    }

    @Test
    fun `with nothing unfinished the tiles are as before`() {
        val before = jumpBackInTiles(playlists, loves, mixList, ActiveContexts(), now)
        assertEquals(before, tiles(emptyList()))
        assertEquals(listOf("Loves", "Album", "Mix"), before.map { it::class.simpleName })
    }

    @Test
    fun `an unsaved playlist you last played and finished is the tile — from the top`() {
        val c = PlaybackContext(WEEKLY_JAM_CONTEXT, "Jams", "lb-1")
        val done = RecentContext(RecentContexts.contextKey(c)!!, c, now - 3 * 3_600_000L, total = 10, played = listOf("a"))
        val t = jumpBackInTiles(playlists, emptyList(), emptyList(), ActiveContexts(), now, listOf(done))
        val u = t.single() as JumpTile.UnsavedPlaylist
        assertEquals("Playlist · played 3h ago", u.subtitle)
        assertNull(u.resume)
        assertSame(done, u.entry)
    }
}
