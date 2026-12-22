package com.parachord.shared.home

import com.parachord.shared.metadata.AlbumCatalog
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext

/** One listen from the user's history (ListenBrainz or Last.fm). [listenedAt] is epoch ms. */
data class HistoryListen(val artist: String, val title: String, val album: String?, val listenedAt: Long)

/** Recent listens, newest first, and what is playing now (not yet a listen). */
data class ListenHistory(val listens: List<HistoryListen>, val playingNow: HistoryListen?)

/** Consecutive listens from one album, newest first. */
data class AlbumRun(val title: String, val artist: String, val listens: List<HistoryListen>)

/**
 * Albums in progress, worked out from listening history (#1034), so Jump back in can offer an
 * album started on another device or in another app. Pure.
 *
 * An album is in progress when the newest run of consecutive listens from it has at least
 * [MIN_LISTENS] listens at increasing positions in its track list (gaps allowed: 1 → 3 counts,
 * 5 → 2 doesn't), the newest within [RecentContexts.MAX_AGE_MS]. Positions come from the track
 * list Play loads, so the entry's keys are that list's [RecentContexts.trackKey]s and
 * [RecentContexts.resumeTracks] matches them.
 */
object ListenedAlbums {
    const val MIN_LISTENS = 2
    const val MAX_CANDIDATES = 3

    private fun album(s: String?) = AlbumCatalog.normalizeAlbumTitle(s)
    private fun artist(s: String?) = AlbumCatalog.normalizeArtistName(s)
    private fun title(s: String?) = AlbumCatalog.normalizeAlbumTitle(s)

    private val FEATURING = Regex("\\s+(?:feat\\.?|ft\\.?|featuring|with)\\s+.*$", RegexOption.IGNORE_CASE)

    /** The credit without its guests: "A feat. B" → "A"; "A & B" stays a duo. */
    private fun mainCredit(name: String): String = name.replace(FEATURING, "").trim()

    /** The lead name, for grouping: guests and later names in a list dropped ("A, B" → "A"). */
    private fun lead(name: String): String = artist(mainCredit(name).substringBefore(','))

    /** "A feat. B", "A feat. C" and "A, B" go with "A"; "Air" and "Airiel" don't. */
    private fun sameArtist(a: String, b: String): Boolean {
        val x = lead(a)
        return x.isNotEmpty() && x == lead(b)
    }

    private fun sameAlbum(a: HistoryListen, b: HistoryListen): Boolean =
        !a.album.isNullOrBlank() && album(a.album) == album(b.album) && sameArtist(a.artist, b.artist)

    /**
     * Runs of at least [MIN_LISTENS] consecutive listens from one album, newest run first, one per
     * album, at most [max]. [listens] are newest first. Track order isn't checked here.
     */
    fun candidates(listens: List<HistoryListen>, now: Long, max: Int = MAX_CANDIDATES): List<AlbumRun> {
        val runs = mutableListOf<AlbumRun>()
        val seen = mutableSetOf<String>()
        var i = 0
        while (i < listens.size && runs.size < max) {
            val first = listens[i]
            var end = i + 1
            if (!first.album.isNullOrBlank()) {
                while (end < listens.size && sameAlbum(first, listens[end])) end++
            }
            val run = listens.subList(i, end)
            i = end
            if (run.size < MIN_LISTENS || now - first.listenedAt > RecentContexts.MAX_AGE_MS) continue
            // The album's credit: the shortest one in the run, its guests dropped ("A", not "A feat. B").
            val credit = run.map { mainCredit(it.artist) }.minBy { artist(it).length }
            if (!seen.add("${album(first.album)}|${artist(credit)}")) continue
            runs += AlbumRun(title = first.album!!, artist = credit, listens = run.toList())
        }
        return runs
    }

    /**
     * The record entry for [run] against the album's [tracks], or null when fewer than
     * [MIN_LISTENS] of its newest listens sit at increasing positions. [playingNow], when it is
     * a later track of the same album, is the resume point.
     */
    fun entryFor(run: AlbumRun, tracks: List<TrackSearchResult>, playingNow: HistoryListen?): RecentContext? {
        if (tracks.isEmpty()) return null
        val titles = tracks.map { title(it.title) }
        fun position(l: HistoryListen) = titles.indexOf(title(l.title)).takeIf { it >= 0 }
        val positions = mutableListOf<Int>()
        for (l in run.listens) {
            val p = position(l) ?: break
            if (positions.isNotEmpty() && p >= positions.last()) break
            positions += p
        }
        if (positions.size < MIN_LISTENS) return null
        val furthest = positions.first()
        val now = playingNow?.takeIf { it.album.isNullOrBlank() || album(it.album) == album(run.title) }
            ?.let(::position)?.takeIf { it > furthest }
        val resume = now ?: (furthest + 1)
        val keys = tracks.map { RecentContexts.trackKey(Track(id = "", title = it.title, artist = it.artist, album = it.album)) }
        val context = PlaybackContext(ALBUM_CONTEXT, run.title, run.artist)
        return RecentContext(
            key = RecentContexts.contextKey(context) ?: return null,
            context = context,
            lastPlayedAt = run.listens.first().listenedAt,
            total = tracks.size,
            played = positions.sorted().mapNotNull { keys[it] },
            resumeKey = keys.getOrNull(resume),
            nextKey = keys.getOrNull(resume + 1),
        )
    }

    /**
     * Merges [remote] into [list]: added when missing; a newer local entry keeps its place and
     * gains the remote plays; a newer remote entry brings its resume point, keeping the union of
     * plays, or replaces a finished local entry (played again elsewhere starts afresh).
     */
    fun merge(list: List<RecentContext>, remote: RecentContext, now: Long): List<RecentContext> {
        val local = list.firstOrNull { it.key == remote.key }
        val merged = when {
            local == null -> remote
            remote.lastPlayedAt > local.lastPlayedAt && RecentContexts.isFinished(local) -> remote
            remote.lastPlayedAt > local.lastPlayedAt -> remote.copy(
                played = union(local.played, remote.played),
                total = maxOf(local.total, remote.total),
            )
            RecentContexts.isFinished(local) -> local
            else -> local.copy(played = union(local.played, remote.played))
        }
        if (merged == local) return list
        return RecentContexts.pruneRecentContexts(listOf(merged) + list.filter { it.key != remote.key }, now)
    }

    /**
     * [a] plus the keys of [b] for tracks [a] doesn't have. Tracks compare by normalized title,
     * so this device's own plays coming back from listening history under another spelling
     * ("Song (Remastered)" / "Song") don't count twice.
     */
    private fun union(a: List<String>, b: List<String>): List<String> {
        val have = a.map(::titleOf).toMutableSet()
        return a + b.filter { have.add(titleOf(it)) }
    }

    private fun titleOf(trackKey: String): String = title(trackKey.substringAfter('|'))
}
