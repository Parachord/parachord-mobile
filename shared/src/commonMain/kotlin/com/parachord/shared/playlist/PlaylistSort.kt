package com.parachord.shared.playlist

import com.parachord.shared.model.Playlist
import com.parachord.shared.sync.ProviderChannelPlaylist

/**
 * How the Playlists list and the sync picker ("Configure what syncs") are
 * ordered, one copy for both apps (#591). A sort's `name` is what's saved
 * ("Remember sort"), so don't rename one. Sorting is stable.
 */
enum class PlaylistSort(val label: String) {
    RECENT("Recently Added"),
    CREATED("Date Created"),
    MODIFIED("Recently Modified"),
    ALPHA_ASC("A-Z"),
    ALPHA_DESC("Z-A");

    companion object {
        val DEFAULT = RECENT
        fun fromName(name: String?): PlaylistSort = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

object PlaylistSorting {
    /** The Playlists list: filtered by name, then sorted. */
    fun playlists(list: List<Playlist>, sort: PlaylistSort, query: String): List<Playlist> {
        val q = query.trim()
        val f = if (q.isEmpty()) list else list.filter { it.name.contains(q, ignoreCase = true) }
        return sorted(f, sort, { it.name }, { it.createdAt }) { modifiedTime(it.tracksChangedAt, it.createdAt) }
    }

    /** The sync picker's rows. */
    fun channelRows(list: List<ProviderChannelPlaylist>, sort: PlaylistSort): List<ProviderChannelPlaylist> =
        sorted(list, sort, { it.name }, { it.createdAt }) { modifiedTime(it.tracksChangedAt, it.createdAt) }

    /**
     * "Recently Modified" orders by when the tracks last changed
     * (`tracksChangedAt`: tracks added, removed or reordered, by an edit, a
     * sync pull or a hosted link; `PlaylistTrackDao` stamps it only when the
     * track keys change), else when the playlist was created. Never
     * `lastModified` or `updatedAt`: a sync pull stamps both on every playlist
     * it touches, tracks changed or not, so a playlist whose tracks haven't
     * changed since stamping began (#790) jumped to the top after any sync.
     * No stamp means a user's own edit either: an edit that changes tracks
     * goes through the DAO and sets `tracksChangedAt`. A rename alone doesn't
     * move a playlist up. Desktop's `playlistChangedAt` (`playlists-sort.js`,
     * parachord#1626), and Home's freshest-first (`playlistFreshness`).
     */
    fun modifiedTime(tracksChangedAt: Long?, createdAt: Long): Long =
        tracksChangedAt?.takeIf { it > 0L } ?: createdAt.coerceAtLeast(0L)

    private fun <T> sorted(
        list: List<T>,
        sort: PlaylistSort,
        name: (T) -> String,
        createdAt: (T) -> Long,
        modifiedAt: (T) -> Long,
    ): List<T> = when (sort) {
        PlaylistSort.RECENT -> list.sortedByDescending(createdAt)
        PlaylistSort.CREATED -> list.sortedBy(createdAt)
        PlaylistSort.MODIFIED -> list.sortedByDescending(modifiedAt)
        PlaylistSort.ALPHA_ASC -> list.sortedBy { name(it).lowercase() }
        PlaylistSort.ALPHA_DESC -> list.sortedByDescending { name(it).lowercase() }
    }
}
