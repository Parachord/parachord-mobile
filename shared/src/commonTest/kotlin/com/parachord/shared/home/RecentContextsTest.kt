package com.parachord.shared.home

import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecentContextsTest {
    private val now = 1_800_000_000_000L
    private val rc = RecentContexts

    private fun t(n: Int, id: String = "t$n") = Track(id = id, title = "Song $n", artist = "A", album = "Al")
    private fun k(n: Int): String = rc.trackKey(t(n))!!
    private val pl = PlaybackContext("playlist", "Daily Brew", "p1")
    private val album = PlaybackContext("album", "Al", "A")

    private fun playThrough(start: List<RecentContext>, ctx: PlaybackContext, upto: Int, total: Int = 10): List<RecentContext> {
        var list = start
        for (i in 1..upto) {
            val upcoming = ((i + 1)..total).map { t(it) }
            list = rc.noteTrackStart(list, ctx, t(i), upcoming, now + i)
            list = rc.noteTrackPlayed(list, ctx, t(i), now + i)
        }
        return list
    }

    // contextKey

    @Test fun `a playlist with an id is keyed by its id — without one by its name`() {
        assertEquals("playlist:p1", rc.contextKey(pl))
        assertEquals("playlist-name:daily brew", rc.contextKey(PlaybackContext("playlist", "  Daily  Brew ")))
        assertEquals("playlist-name:two", rc.contextKey(PlaybackContext("playlist", "  Two  ")))
        assertEquals("playlist:p2", rc.contextKey(PlaybackContext("playlist", "Two", "p2")))
        assertNull(rc.contextKey(PlaybackContext("playlist", "  ")))
    }

    @Test fun `an album is keyed by artist and title — whatever page played it`() {
        assertEquals("album:hovvdy|hotbox", rc.contextKey(PlaybackContext("album", "Hotbox", "Hovvdy")))
        assertEquals("album:hovvdy|hotbox", rc.contextKey(PlaybackContext("album", "Hotbox"), t(1).copy(artist = "Hovvdy")))
        assertEquals(rc.contextKey(album), rc.contextKey(PlaybackContext("album", "Al"), t(1)))
        assertNull(rc.contextKey(PlaybackContext("album", "Al")))
    }

    @Test fun `a mix is keyed by its link — the same key as a service playlist of that link`() {
        assertEquals("playlist-url:https://lb/m1", rc.contextKey(PlaybackContext("mix", "Jams", "https://lb/m1")))
        assertEquals("playlist-url:https://x/jams", rc.contextKey(PlaybackContext("mix", "Jams", "https://x/jams")))
        assertEquals("playlist-url:https://x/jams", rc.contextKey(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Jams", "https://x/jams")))
        assertEquals("mix:m1", rc.contextKey(PlaybackContext("mix", "Jams", "m1")))
        assertNull(rc.contextKey(PlaybackContext("mix", "Jams")))
    }

    @Test fun `a weekly playlist is keyed by its ListenBrainz id — none without one`() {
        assertEquals("playlist-lb:lb-1", rc.contextKey(PlaybackContext(WEEKLY_JAM_CONTEXT, "Week 50's Weekly Jams", "lb-1")))
        assertEquals("playlist-lb:lb-1", rc.contextKey(PlaybackContext(WEEKLY_EXPLORATION_CONTEXT, "x", "lb-1")))
        assertNull(rc.contextKey(PlaybackContext(WEEKLY_JAM_CONTEXT, "Week 50's Weekly Jams")))
        assertNull(rc.contextKey(PlaybackContext(WEEKLY_EXPLORATION_CONTEXT, "x")))
    }

    @Test fun `a service playlist is keyed by its link`() {
        assertEquals(
            "playlist-url:https://open.spotify.com/playlist/xyz",
            rc.contextKey(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Indie Mix", "https://open.spotify.com/playlist/xyz")),
        )
        assertNull(rc.contextKey(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Indie Mix", "not a link")))
        assertNull(rc.contextKey(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Indie Mix")))
    }

    @Test fun `other contexts are not recorded`() {
        for (type in listOf("artist", "search", "loves", "recommendations", "aiChat", "listenAlong", "spinoff", "collection")) {
            assertNull(rc.contextKey(PlaybackContext(type, "x", "y")), type)
        }
        assertNull(rc.contextKey(null))
    }

    @Test fun `a ListenBrainz playlist link keys as its id in any spelling`() {
        val id = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
        for (link in listOf(
            "https://listenbrainz.org/playlist/$id/",
            "https://listenbrainz.org/playlist/$id",
            "https://www.listenbrainz.org/playlist/$id/",
            "HTTPS://ListenBrainz.org/playlist/${id.uppercase()}/",
        )) {
            assertEquals("playlist-lb:$id", rc.linkKey(link), link)
            assertEquals("playlist-lb:$id", rc.contextKey(PlaybackContext(MIX_CONTEXT, "Weekly Jams", link)), link)
            assertEquals("playlist-lb:$id", rc.contextKey(PlaybackContext(SERVICE_PLAYLIST_CONTEXT, "Weekly Jams", link)), link)
        }
        assertEquals("playlist-lb:$id", rc.contextKey(PlaybackContext(WEEKLY_JAM_CONTEXT, "Weekly Jams", id.uppercase())))
    }

    @Test fun `any other link keys as the link`() {
        assertEquals("playlist-url:https://open.spotify.com/playlist/xyz", rc.linkKey("https://open.spotify.com/playlist/xyz"))
        assertEquals("playlist-url:https://listenbrainz.org/user/x", rc.linkKey("https://listenbrainz.org/user/x"))
        assertNull(rc.linkKey("not a link"))
        assertNull(rc.linkKey(null))
    }

    // trackKey

    @Test fun `a song is matched by artist and title — not its id`() {
        assertEquals("a|song 3", k(3))
        assertEquals("a|song 3", rc.trackKey(t(3).copy(artist = "The A", title = "  Song   3 ")))
        assertEquals(k(3), rc.trackKey(t(3, id = "scraped-999")))
    }

    @Test fun `a track with no artist or title falls back to the queue key`() {
        assertEquals("x1", rc.trackKey(Track(id = "x1", title = "Only a title", artist = "")))
        assertEquals("!!!|x|al", rc.trackKey(Track(id = "", title = "X", artist = "!!!", album = "Al")))
        assertNull(rc.trackKey(Track(id = "", title = "", artist = "A")))
        assertEquals("only", rc.trackKey(Track(id = "only", title = "", artist = "")))
        assertNull(rc.trackKey(null))
    }

    // recording

    @Test fun `a start records the context — its size and where to resume`() {
        val list = rc.noteTrackStart(emptyList(), pl, t(1), listOf(t(2), t(3)), now)
        assertEquals(listOf(RecentContext("playlist:p1", pl, now, 3, emptyList(), k(1), k(2))), list)
    }

    @Test fun `a track counts once played — and the resume point moves past it`() {
        var list = rc.noteTrackStart(emptyList(), pl, t(1), listOf(t(2), t(3)), now)
        list = rc.noteTrackPlayed(list, pl, t(1), now + 1)
        assertEquals(listOf(k(1)), list[0].played)
        assertEquals(k(2), list[0].resumeKey)
    }

    @Test fun `a track started but not played is where Play resumes`() {
        var list = playThrough(emptyList(), pl, 3)
        list = rc.noteTrackStart(list, pl, t(4), listOf(t(5)), now + 10)
        assertEquals(k(4), list[0].resumeKey)
        assertEquals(listOf(k(1), k(2), k(3)), list[0].played)
    }

    @Test fun `a resumed context keeps the size it was first played at`() {
        var list = playThrough(emptyList(), pl, 3)
        list = rc.noteTrackStart(list, pl, t(4), listOf(t(5), t(6)), now + 10)
        assertEquals(10, list[0].total)
    }

    @Test fun `a track played twice counts once`() {
        var list = playThrough(emptyList(), pl, 1)
        list = rc.noteTrackStart(list, pl, t(1), listOf(t(2)), now + 5)
        list = rc.noteTrackPlayed(list, pl, t(1), now + 6)
        assertEquals(listOf(k(1)), list[0].played)
    }

    @Test fun `a played track with no start recorded is ignored`() {
        assertEquals(emptyList(), rc.noteTrackPlayed(emptyList(), pl, t(1), now))
    }

    @Test fun `the newest context is first`() {
        var list = playThrough(emptyList(), pl, 1)
        list = rc.noteTrackStart(list, album, t(1), listOf(t(2)), now + 50)
        assertEquals(listOf(rc.contextKey(album), "playlist:p1"), list.map { it.key })
        list = rc.noteTrackStart(list, pl, t(2), emptyList(), now + 60)
        assertEquals(listOf("playlist:p1", rc.contextKey(album)), list.map { it.key })
    }

    @Test fun `tracks outside a recorded context change nothing`() {
        val list = playThrough(emptyList(), pl, 1)
        assertSame(list, rc.noteTrackStart(list, PlaybackContext("artist", "A"), t(9), emptyList(), now))
    }

    @Test fun `an album context with no artist stores the track's artist as its id`() {
        val list = rc.noteTrackStart(emptyList(), PlaybackContext("album", "Al"), t(1), listOf(t(2)), now)
        assertEquals("A", list[0].context.id)
        assertEquals("album:a|al", list[0].key)
    }

    // finishing

    // A finished context is kept, for Jump back in's "the playlist you last played", but it is
    // no longer offered to resume.
    @Test fun `playing its last track finishes it — kept and not offered to resume`() {
        val list = playThrough(emptyList(), pl, 10)
        assertEquals(1, list.size)
        assertEquals("playlist:p1", list[0].key)
        assertEquals(emptyList(), rc.unfinishedContexts(list, now + 20))
        assertNull(rc.findRecentContext(list, pl, now + 20))
    }

    @Test fun `a finished context played again starts afresh`() {
        var list = playThrough(emptyList(), pl, 10)
        list = rc.noteTrackStart(list, pl, t(1), listOf(t(2), t(3)), now + 100)
        assertEquals(emptyList(), list[0].played)
        assertEquals(3, list[0].total)
        assertEquals(k(1), list[0].resumeKey)
        assertEquals(now + 100, list[0].lastPlayedAt)
        list = rc.noteTrackPlayed(list, pl, t(1), now + 101)
        assertEquals(1, rc.unfinishedContexts(list, now + 102).size)
        assertEquals(listOf(k(1)), list[0].played)
    }

    @Test fun `playing 90 percent of it finishes it — which covers shuffle`() {
        var list = emptyList<RecentContext>()
        val order = listOf(3, 7, 1, 9, 2, 10, 5, 4, 8)
        order.forEachIndexed { i, n ->
            val upcoming = (order.drop(i + 1) + 6).map { t(it) }
            list = rc.noteTrackStart(list, pl, t(n), upcoming, now + i)
            list = rc.noteTrackPlayed(list, pl, t(n), now + i)
        }
        assertEquals(1, list.size)
        assertEquals(emptyList(), rc.unfinishedContexts(list, now + 20))
    }

    @Test fun `a context with no track played yet is not offered`() {
        val list = rc.noteTrackStart(emptyList(), pl, t(1), listOf(t(2), t(3)), now)
        assertEquals(emptyList(), rc.unfinishedContexts(list, now + 1))
        assertEquals(1, rc.unfinishedContexts(rc.noteTrackPlayed(list, pl, t(1), now + 2), now + 3).size)
    }

    @Test fun `a context one short of 90 percent stays`() {
        assertEquals(1, rc.unfinishedContexts(playThrough(emptyList(), pl, 8), now + 100).size)
    }

    @Test fun `isFinished follows the same rule`() {
        val e = RecentContext("k", pl, now, 10, (1..9).map { "s$it" }, "s10", null)
        assertTrue(rc.isFinished(e))
        assertTrue(rc.isFinished(e.copy(played = listOf("s1"), resumeKey = null)))
        assertEquals(false, rc.isFinished(e.copy(played = (1..8).map { "s$it" })))
    }

    // limits

    @Test fun `keeps the 20 newest`() {
        var list = emptyList<RecentContext>()
        for (i in 0 until RecentContexts.MAX_ENTRIES + 5) {
            list = rc.noteTrackStart(list, PlaybackContext("playlist", "P$i", "p$i"), t(1), listOf(t(2)), now + i)
        }
        assertEquals(RecentContexts.MAX_ENTRIES, list.size)
        assertEquals("playlist:p${RecentContexts.MAX_ENTRIES + 4}", list[0].key)
    }

    @Test fun `drops what is older than 14 days`() {
        assertEquals(14L * 86400000, RecentContexts.MAX_AGE_MS)
        val list = playThrough(emptyList(), pl, 2)
        assertEquals(1, rc.unfinishedContexts(list, now + RecentContexts.MAX_AGE_MS - 1000).size)
        assertEquals(0, rc.unfinishedContexts(list, now + RecentContexts.MAX_AGE_MS + 1000).size)
        assertEquals(emptyList(), rc.pruneRecentContexts(list, now + RecentContexts.MAX_AGE_MS + 1000))
    }

    // find

    @Test fun `finds an unfinished context by the context Home plays it with`() {
        val list = playThrough(emptyList(), album, 2)
        assertEquals(list[0], rc.findRecentContext(list, PlaybackContext("album", "al", "a"), now + 10))
        assertNull(rc.findRecentContext(list, pl, now + 10))
    }

    // resumeTracks

    private val tracks = (1..6).map { t(it) }

    @Test fun `in order — Play starts at the resume point`() {
        val e = RecentContext("k", pl, now, 6, listOf(k(1), k(2), k(3)), k(4))
        assertEquals(listOf("t4", "t5", "t6"), rc.resumeTracks(tracks, e, false).map { it.id })
    }

    @Test fun `a resume point that has gone plays the whole list`() {
        val e = RecentContext("k", pl, now, 6, listOf(k(1)), "gone")
        assertEquals(tracks, rc.resumeTracks(tracks, e, false))
    }

    @Test fun `with shuffle on — Play takes every track not yet played`() {
        val e = RecentContext("k", pl, now, 6, listOf(k(1), k(4), k(6)), k(5))
        assertEquals(listOf("t2", "t3", "t5"), rc.resumeTracks(tracks, e, true).map { it.id })
    }

    @Test fun `a list fetched again with other ids still resumes`() {
        val refetched = tracks.mapIndexed { i, x -> x.copy(id = "scraped-999-$i") }
        val e = RecentContext("k", pl, now, 6, listOf(k(1), k(2)), k(3))
        assertEquals(listOf("Song 3", "Song 4", "Song 5", "Song 6"), rc.resumeTracks(refetched, e, false).map { it.title })
    }

    @Test fun `nothing to resume plays the list as it is`() {
        assertSame(tracks, rc.resumeTracks(tracks, null, false))
    }
}
