package com.parachord.shared.home

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListenedAlbumsTest {
    private val now = 1_800_000_000_000L
    private val la = ListenedAlbums
    private val tracks = (1..6).map { TrackSearchResult(title = "Song $it", artist = "A", album = "Road") }
    private fun k(n: Int) = RecentContexts.trackKey(Track(id = "", title = "Song $n", artist = "A", album = "Road"))!!

    /** Listens oldest → newest; the last is `now - 60s`, each earlier one a minute before. */
    private fun history(vararg ls: HistoryListen): List<HistoryListen> = ls.toList().reversed()
    private fun l(n: Int, ago: Int, album: String? = "Road", artist: String = "A") =
        HistoryListen(artist = artist, title = "Song $n", album = album, listenedAt = now - ago * 60_000L)

    private fun entry(vararg ls: HistoryListen, playingNow: HistoryListen? = null): RecentContext? {
        val run = la.candidates(history(*ls), now).firstOrNull() ?: return null
        return la.entryFor(run, tracks, playingNow)
    }

    @Test fun `two listens in order make an entry`() {
        val e = assertNotNull(entry(l(2, 2), l(3, 1)))
        assertEquals(listOf(k(2), k(3)), e.played)
        assertEquals(k(4), e.resumeKey)
        assertEquals(k(5), e.nextKey)
        assertEquals(6, e.total)
        assertEquals(PlaybackContext(ALBUM_CONTEXT, "Road", "A"), e.context)
        assertEquals(now - 60_000L, e.lastPlayedAt)
        assertEquals(RecentContexts.contextKey(e.context), e.key)
    }

    @Test fun `gaps in order still count`() {
        assertEquals(k(4), entry(l(1, 2), l(3, 1))?.resumeKey)
    }

    @Test fun `out of order is not an album`() {
        assertNull(entry(l(5, 2), l(2, 1)))
    }

    @Test fun `a single listen is not an album`() {
        assertTrue(la.candidates(history(l(2, 1)), now).isEmpty())
    }

    @Test fun `two albums alternating make no run`() {
        assertTrue(la.candidates(history(l(1, 3), l(1, 2, album = "Other"), l(2, 1)), now).isEmpty())
    }

    @Test fun `listen without album breaks the run`() {
        val runs = la.candidates(history(l(1, 3, album = null), l(2, 2), l(3, 1)), now)
        assertEquals(2, runs.single().listens.size)
        assertTrue(la.candidates(history(l(1, 2, album = null), l(2, 1, album = null)), now).isEmpty())
    }

    @Test fun `featured artist listen stays in the run`() {
        val e = assertNotNull(entry(l(2, 2, artist = "A feat. B"), l(3, 1)))
        assertEquals(listOf(k(2), k(3)), e.played)
    }

    @Test fun `restart from the top starts a new run`() {
        val e = assertNotNull(entry(l(1, 5), l(2, 4), l(3, 3), l(1, 2), l(2, 1)))
        assertEquals(listOf(k(1), k(2)), e.played)
        assertEquals(k(3), e.resumeKey)
    }

    @Test fun `last track played leaves no resume point`() {
        val e = assertNotNull(entry(l(5, 2), l(6, 1)))
        assertNull(e.resumeKey)
        assertTrue(RecentContexts.isFinished(e))
    }

    @Test fun `playing now later in the album is the resume point`() {
        val e = assertNotNull(entry(l(2, 2), l(3, 1), playingNow = l(5, 0)))
        assertEquals(k(5), e.resumeKey)
        assertEquals(k(6), e.nextKey)
    }

    @Test fun `older than fourteen days is ignored`() {
        val old = RecentContexts.MAX_AGE_MS + 60_000L
        val ls = listOf(
            HistoryListen("A", "Song 3", "Road", now - old),
            HistoryListen("A", "Song 2", "Road", now - old - 60_000L),
        )
        assertTrue(la.candidates(ls, now).isEmpty())
    }

    @Test fun `at most three candidates`() {
        val ls = (0 until 4).flatMap { i ->
            listOf(l(2, i * 10 + 2, album = "Album $i"), l(3, i * 10 + 1, album = "Album $i"))
        }.sortedByDescending { it.listenedAt }
        val runs = la.candidates(ls, now)
        assertEquals(listOf("Album 0", "Album 1", "Album 2"), runs.map { it.title })
    }

    // ── merge ──
    private val ctx = PlaybackContext(ALBUM_CONTEXT, "Road", "A")
    private val key = RecentContexts.contextKey(ctx)!!
    private fun rec(at: Long, played: List<Int>, resume: Int?, next: Int? = null) =
        RecentContext(key, ctx, at, 6, played.map(::k), resume?.let(::k), next?.let(::k))

    @Test fun `merge adds a missing entry`() {
        val r = rec(now - 1_000, listOf(1, 2), 3)
        assertEquals(listOf(r), la.merge(emptyList(), r, now))
    }

    @Test fun `merge keeps a newer local entry and adds remote plays`() {
        val local = rec(now - 1_000, listOf(3), 4, 5)
        val merged = la.merge(listOf(local), rec(now - 5_000, listOf(1, 2), 3), now).single()
        assertEquals(setOf(k(1), k(2), k(3)), merged.played.toSet())
        assertEquals(k(4), merged.resumeKey)
        assertEquals(now - 1_000, merged.lastPlayedAt)
    }

    @Test fun `merge takes a newer remote resume point`() {
        val local = rec(now - 5_000, listOf(1), 2, 3)
        val merged = la.merge(listOf(local), rec(now - 1_000, listOf(2, 3), 4, 5), now).single()
        assertEquals(setOf(k(1), k(2), k(3)), merged.played.toSet())
        assertEquals(k(4), merged.resumeKey)
        assertEquals(k(5), merged.nextKey)
        assertEquals(now - 1_000, merged.lastPlayedAt)
    }

    @Test fun `newer remote replaces a finished local entry`() {
        val local = rec(now - 5_000, (1..6).toList(), null)
        val remote = rec(now - 1_000, listOf(1, 2), 3, 4)
        assertEquals(remote, la.merge(listOf(local), remote, now).single())
    }

    @Test fun `older remote listens don't reopen a finished album`() {
        val local = rec(now - 1_000, (1..6).toList(), null)
        val merged = la.merge(listOf(local), rec(now - 5_000, listOf(1, 2), 3), now).single()
        assertTrue(RecentContexts.isFinished(merged))
        assertEquals(local, merged)
    }

    @Test fun `merge is idempotent`() {
        val local = rec(now - 5_000, listOf(1), 2, 3)
        val remote = rec(now - 1_000, listOf(2, 3), 4, 5)
        val once = la.merge(listOf(local), remote, now)
        assertEquals(once, la.merge(once, remote, now))
    }

    // ── review fixes ──
    @Test fun `two different guest credits stay in one run`() {
        val e = assertNotNull(entry(l(4, 2, artist = "A feat. B"), l(5, 1, artist = "A feat. C")))
        assertEquals(listOf(k(4), k(5)), e.played)
        assertEquals("A", e.context.id)
    }

    @Test fun `a name that starts another artist's is a different artist`() {
        assertTrue(la.candidates(history(l(2, 2, artist = "Air"), l(3, 1, artist = "Airiel")), now).isEmpty())
    }

    @Test fun `own plays under another spelling don't count twice`() {
        val remastered = (1..10).map { TrackSearchResult(title = "Song $it (Remastered)", artist = "A", album = "Road") }
        fun rk(n: Int) = RecentContexts.trackKey(Track(id = "", title = remastered[n - 1].title, artist = "A", album = "Road"))!!
        val local = RecentContext(key, ctx, now - 1_000, 10, (1..5).map(::rk), rk(6), rk(7))
        val older = RecentContext(key, ctx, now - 5_000, 10, (1..5).map(::k), k(6), k(7))
        val newer = older.copy(lastPlayedAt = now - 500)
        for (remote in listOf(older, newer)) {
            val merged = la.merge(listOf(local), remote, now).single()
            assertEquals(5, merged.played.size, "remote at ${remote.lastPlayedAt}")
            assertTrue(!RecentContexts.isFinished(merged))
        }
    }
}
