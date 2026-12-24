package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist

/**
 * The MusicBrainz ids a saved album or artist keeps (#1043), desktop's
 * `savedRowFields` in `collection-push.js` (parachord#1824). An album keeps
 * its release-group id, an artist its MBID, and only a value shaped like a
 * MusicBrainz id: a row id or a service's id is dropped. An album's id comes
 * from a release-group field only, never a release's ([albumGroupOf]). Kept
 * lower-cased; rows saved before this keep none (no backfill, as desktop).
 */
object SavedRowFields {
    private val MB_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /** [id] trimmed and lower-cased when it's shaped like a MusicBrainz id, else null. */
    fun musicBrainzId(id: String?): String? =
        id?.trim()?.lowercase()?.takeIf { MB_ID.matches(it) }

    fun album(album: Album): Album = album.copy(releaseGroupMbid = musicBrainzId(album.releaseGroupMbid))

    fun artist(artist: Artist): Artist = artist.copy(mbid = musicBrainzId(artist.mbid))

    /**
     * The release-group id of a search or discography row: its
     * `releaseGroupMbid`, never its `mbid`, which a search row fills with a
     * release (the MusicBrainz discography fills both with the group).
     */
    fun albumGroupOf(row: AlbumSearchResult): String? = musicBrainzId(row.releaseGroupMbid)
}
