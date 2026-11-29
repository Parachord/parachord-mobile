package com.parachord.shared.model

import kotlinx.serialization.Serializable

/**
 * Core track model — shared across Android and iOS.
 *
 * On Android, Room entities in the :app module map to/from this model.
 * On iOS, SQLDelight (future) will map to/from this model.
 *
 * `@Serializable` so the iOS queue-persistence layer (#220) can encode/decode
 * tracks directly (no separate DTO). All fields are primitives/nullable strings.
 */
@Serializable
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val albumId: String? = null,
    /**
     * Track length in **milliseconds** — the engines' unit (Media3, MusicKit,
     * Spotify `duration_ms`). Convert at the source when a provider reports
     * seconds (Last.fm). Playback reads it before the engine reports a length
     * (Apple Music's stall-vs-end guard, Spotify's near-end check), so a value in
     * seconds isn't just a display bug (#349). Null/0 = unknown.
     */
    val duration: Long? = null,
    val artworkUrl: String? = null,
    val sourceType: String? = null,
    val sourceUrl: String? = null,
    val addedAt: Long = 0L,
    /** Resolver that produced this source (e.g. "spotify", "soundcloud", "localfiles"). */
    val resolver: String? = null,
    /** Spotify URI for playback (e.g. "spotify:track:6rqhFgbbKwnb9MLmUQDhG6"). */
    val spotifyUri: String? = null,
    /** SoundCloud track ID for streaming via their API. */
    val soundcloudId: String? = null,
    /** Spotify track ID (e.g. "6rqhFgbbKwnb9MLmUQDhG6"). */
    val spotifyId: String? = null,
    /** Apple Music catalog song ID (e.g. "1440935467"). */
    val appleMusicId: String? = null,
    /**
     * ISRC of the resolved recording, carried from [com.parachord.shared.resolver.ResolvedSource.isrc]
     * when the source is attached to the playing track. Used as the
     * service-agnostic fallback to resolve [recordingMbid] via MusicBrainz
     * `/isrc/` when the ListenBrainz mapper is unavailable.
     */
    val isrc: String? = null,
    /** MusicBrainz recording MBID. */
    val recordingMbid: String? = null,
    /** MusicBrainz artist MBID. */
    val artistMbid: String? = null,
    /** MusicBrainz release MBID. */
    val releaseMbid: String? = null,
    /**
     * Epoch-ms timestamp of the last slow-trickle cross-resolver enrichment
     * attempt. Null = never tried. Set by [CrossResolverEnrichmentService]
     * regardless of outcome so un-findable tracks aren't thrashed every run.
     */
    val crossResolverEnrichedAt: Long? = null,
    /**
     * False for a local file that is only in the library, not the collection
     * (#705): it lists and plays like any library track but isn't a love, so its
     * heart is off and love push never sends it. True for every other row, and
     * for a local file the user hearted.
     */
    val inCollection: Boolean = true,
    /**
     * The album's artist, only on a track whose own artist isn't the album's (a
     * compilation's): what its album is looked up by
     * ([com.parachord.shared.metadata.albumArtistForTrack]). It describes [album],
     * so code that changes [album] sets it too, even to null. Kept in the queue
     * and the saved queue; not a database column, so a saved track loses it.
     */
    val albumArtist: String? = null,
    /**
     * A local file's own album-artist tag (#713), the artist its album groups
     * under in the Collection ("Various Artists" for a compilation). Not
     * [albumArtist], which is a catalog album's credit on a track with its own
     * artist (#839). Null for anything but a scanned file.
     */
    val fileAlbumArtist: String? = null,
    /** A local file's disc number tag (#713); null when unknown. */
    val discNumber: Int? = null,
    /** A local file's track number tag (#713); null when unknown. */
    val trackNumber: Int? = null,
    /** A local file's year tag (#713); null when unknown. */
    val year: Int? = null,
) {
    /**
     * Derive all available resolvers from stored IDs.
     * Returns resolver names for which this track has a usable ID,
     * sorted by the provided resolver order (user-configured priority).
     */
    fun availableResolvers(resolverOrder: List<String> = emptyList()): List<String> {
        val available = buildList {
            if (!spotifyId.isNullOrBlank() || !spotifyUri.isNullOrBlank()) add("spotify")
            if (!appleMusicId.isNullOrBlank()) add("applemusic")
            if (!soundcloudId.isNullOrBlank()) add("soundcloud")
            if (resolver != null && !contains(resolver)) add(resolver)
        }
        if (resolverOrder.isEmpty()) return available
        return available.sortedBy { r ->
            val idx = resolverOrder.indexOf(r)
            if (idx == -1) resolverOrder.size else idx
        }
    }
}
