package com.parachord.shared.home

import com.parachord.shared.sync.ListenBrainzSyncProvider
import com.parachord.shared.metadata.AlbumCatalog
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import kotlinx.serialization.Serializable

/** Context types of a ListenBrainz weekly playlist's queue (its id is the ListenBrainz playlist id). */
const val WEEKLY_JAM_CONTEXT = "weekly-jam"
const val WEEKLY_EXPLORATION_CONTEXT = "weekly-exploration"

/**
 * One playlist, album or mix played lately (#977), for Home's Jump back in: one started and
 * not finished, to resume, or one finished (the playlist tile can name it as last played).
 * Port of an entry in desktop's `recent-contexts.js`.
 *
 * - [key]: [RecentContexts.contextKey]; one entry per playlist, album or mix, whichever page played it.
 * - [context]: the playback context as the queue had it (an album's gains the track's artist as its id).
 * - [lastPlayedAt]: epoch ms of its last track start.
 * - [total]: tracks it had when first played (the one starting plus those queued behind it).
 * - [played]: [RecentContexts.trackKey]s that reached the listened threshold, each once.
 * - [resumeKey]: the track Play starts on next time; null once finished.
 * - [nextKey]: the next track queued with this context when the playing one started; null for the last.
 */
@Serializable
data class RecentContext(
    val key: String,
    val context: PlaybackContext,
    val lastPlayedAt: Long,
    val total: Int,
    val played: List<String>,
    val resumeKey: String? = null,
    val nextKey: String? = null,
)

/**
 * Port of desktop's `recent-contexts.js`: the record of the playlists, albums and mixes played
 * lately. Pure. An entry is finished once its last queued track counts as played, or once 90%
 * of its tracks have (which covers shuffle). A finished entry stays in the list (Jump back in's
 * playlist tile falls back to the playlist you last played) but is never offered to resume,
 * and playing it again starts it afresh.
 *
 * Mobile's [PlaybackContext] is `(type, name, id)` and keeps desktop's `playlist` reference,
 * `url` and `artist` in `id`. [contextKey] maps it:
 *
 * | Context | Key |
 * |---|---|
 * | `playlist`, with an id | `playlist:<id>` |
 * | `playlist`, no id | `playlist-name:<name, trimmed, spaces collapsed, lowercase>` |
 * | `weekly-jam` / `weekly-exploration`, id = ListenBrainz id | `playlist-lb:<id, lowercase>` (no id: none) |
 * | `service-playlist`, id = link | the link's key ([linkKey]) |
 * | `mix`, id a link | the link's key ([linkKey]) |
 * | `mix`, id not a link | `mix:<id>` |
 * | `album`, id = artist (else the track's) | `album:<normalized artist>\|<normalized title>` |
 * | anything else | none |
 */
object RecentContexts {
    const val MAX_ENTRIES = 20
    const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    const val FINISHED_SHARE = 0.9

    private const val URL_PREFIX = "playlist-url:"
    private const val LB_PREFIX = "playlist-lb:"
    private val WHITESPACE = Regex("\\s+")

    private fun clean(s: String?): String = s.orEmpty().trim().replace(WHITESPACE, " ").lowercase()

    private fun isWebLink(v: String?): Boolean =
        v != null && (v.startsWith("https://", true) || v.startsWith("http://", true))

    /**
     * A song's key in the record: its artist and title, never its id (the same playlist or
     * album fetched again comes back with other ids). A track missing its artist or title
     * falls back to the queue's position key: the id, else `artist|title|album` lowercased.
     */
    fun trackKey(track: Track?): String? {
        if (track == null) return null
        val artist = AlbumCatalog.normalizeArtistName(track.artist)
        val title = clean(track.title)
        return if (artist.isNotEmpty() && title.isNotEmpty()) "$artist|$title" else positionKey(track)
    }

    private fun positionKey(track: Track): String? {
        if (track.id.isNotEmpty()) return track.id
        if (track.artist.isEmpty() || track.title.isEmpty()) return null
        return "${track.artist.lowercase()}|${track.title.lowercase()}|${track.album.orEmpty().lowercase()}"
    }

    /** The record's key for a playback context, or null for one it doesn't keep. */
    fun contextKey(context: PlaybackContext?, track: Track? = null): String? {
        if (context == null) return null
        val id = context.id?.takeIf { it.isNotEmpty() }
        return when (context.type) {
            PLAYLIST_CONTEXT -> when {
                id != null -> "playlist:$id"
                else -> clean(context.name).takeIf { it.isNotEmpty() }?.let { "playlist-name:$it" }
            }
            WEEKLY_JAM_CONTEXT, WEEKLY_EXPLORATION_CONTEXT -> id?.let { "$LB_PREFIX${it.lowercase()}" }
            SERVICE_PLAYLIST_CONTEXT -> linkKey(id)
            ALBUM_CONTEXT -> {
                val album = AlbumCatalog.normalizeAlbumTitle(context.name)
                val artist = AlbumCatalog.normalizeArtistName(id ?: track?.artist)
                if (album.isNotEmpty() && artist.isNotEmpty()) "album:$artist|$album" else null
            }
            MIX_CONTEXT -> when {
                isWebLink(id) -> linkKey(id)
                id != null -> "mix:$id"
                else -> null
            }
            else -> null
        }
    }

    /**
     * The key of a playlist played by its link: a ListenBrainz playlist link keys as its MBID,
     * `playlist-lb:<mbid>` lowercased, the same key as the playlist's own page (Weekly Jams from
     * Home's mix card and from its page are one entry, desktop parachord#1771 / #1772); any other
     * link is `playlist-url:<link>`. Null for no link.
     */
    fun linkKey(url: String?): String? {
        if (url == null || !isWebLink(url)) return null
        val lb = ListenBrainzSyncProvider.playlistIdIn(url)
        return if (lb != null) "$LB_PREFIX$lb" else "$URL_PREFIX$url"
    }

    private fun finished(e: RecentContext): Boolean =
        e.resumeKey == null || (e.total > 0 && e.played.size >= kotlin.math.ceil(e.total * FINISHED_SHARE).toInt())

    /** True once the entry's last queued track counts as played or 90% of it has. */
    fun isFinished(entry: RecentContext): Boolean = finished(entry)

    /** Newest first, none older than [MAX_AGE_MS], at most [MAX_ENTRIES]. */
    fun pruneRecentContexts(list: List<RecentContext>, now: Long): List<RecentContext> =
        list.filter { now - it.lastPlayedAt <= MAX_AGE_MS }
            .sortedByDescending { it.lastPlayedAt }
            .take(MAX_ENTRIES)

    /**
     * A track of [context] started; [upcoming] are the tracks queued behind it with the
     * same context, in queue order. Returns [list] itself when the context isn't kept.
     */
    fun noteTrackStart(
        list: List<RecentContext>,
        context: PlaybackContext,
        track: Track,
        upcoming: List<Track>,
        now: Long,
    ): List<RecentContext> {
        val key = contextKey(context, track) ?: return list
        val songKey = trackKey(track) ?: return list
        val old = list.firstOrNull { it.key == key }
        val rest = list.filter { it.key != key }
        val queued = upcoming.mapNotNull { trackKey(it) }
        // An album context with no artist takes the track's (mobile keeps it in id).
        val ctx = if (context.type == ALBUM_CONTEXT && context.id.isNullOrEmpty() && track.artist.isNotEmpty())
            context.copy(id = track.artist) else context
        // A finished one played again starts afresh: its old plays would finish it again at once.
        val carried = old?.takeUnless { finished(it) }
        val played = carried?.played ?: emptyList()
        val entry = RecentContext(
            key = key,
            context = ctx,
            lastPlayedAt = now,
            // A resumed context starts partway, so its first size stands; one that grew takes the larger.
            total = maxOf(carried?.total ?: 0, played.size + 1 + queued.size),
            played = played,
            resumeKey = songKey,
            nextKey = queued.firstOrNull(),
        )
        return pruneRecentContexts(listOf(entry) + rest, now)
    }

    /**
     * A track of [context] reached the listened threshold. Its entry counts it and moves the
     * resume point to the next track; one that this finishes stays in the list, finished (Jump
     * back in's playlist tile can still name it as the one you last played), but is never
     * offered to resume.
     */
    fun noteTrackPlayed(
        list: List<RecentContext>,
        context: PlaybackContext,
        track: Track,
        now: Long,
    ): List<RecentContext> {
        val key = contextKey(context, track) ?: return list
        val songKey = trackKey(track) ?: return list
        val old = list.firstOrNull { it.key == key } ?: return list
        val played = if (songKey in old.played) old.played else old.played + songKey
        val entry = old.copy(played = played, lastPlayedAt = now, resumeKey = old.nextKey)
        val rest = list.filter { it.key != key }
        return pruneRecentContexts(listOf(entry) + rest, now)
    }

    /** What Jump back in can offer: unfinished entries with at least one track played, newest first. */
    fun unfinishedContexts(list: List<RecentContext>, now: Long): List<RecentContext> =
        pruneRecentContexts(list, now).filter { it.played.isNotEmpty() && !finished(it) }

    /** The unfinished entry for the context a tile would play, or null. */
    fun findRecentContext(list: List<RecentContext>, context: PlaybackContext, now: Long): RecentContext? {
        val key = contextKey(context) ?: return null
        return unfinishedContexts(list, now).firstOrNull { it.key == key }
    }

    /**
     * The tracks Play resumes with. In order: from the resume point on (matched by track, so a
     * changed playlist still resumes at the right song). With [shuffle]: every track not yet
     * played. With nothing to resume, or a resume point that's gone, [tracks] as they are.
     */
    fun resumeTracks(tracks: List<Track>, entry: RecentContext?, shuffle: Boolean): List<Track> {
        if (entry == null || tracks.isEmpty()) return tracks
        if (shuffle) {
            val played = entry.played.toSet()
            val left = tracks.filter { trackKey(it) !in played }
            return left.ifEmpty { tracks }
        }
        val at = tracks.indexOfFirst { trackKey(it) == entry.resumeKey }
        return if (at > 0) tracks.subList(at, tracks.size) else tracks
    }
}
