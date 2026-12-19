package com.parachord.shared.resolver

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.ChartSong
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track

/**
 * The matches a track arrives with: the service IDs its playlist, chart or
 * library row stores, and the source it was saved from ([resolver]). A track
 * row shows these at once, while the other services are still being asked.
 */
data class KnownIds(
    val spotifyId: String? = null,
    val appleMusicId: String? = null,
    val soundcloudId: String? = null,
    val resolver: String? = null,
) {
    /**
     * The badges these IDs give, in the user's [order], for the services they
     * can play from ([playback], `HomeSources.playbackResolvers`: signed in, on
     * and playing). An Apple Music library id (`i.…`) isn't a match: nothing
     * in the catalog plays it (#265), and the search finds the song instead.
     */
    fun badges(order: List<String>, playback: List<String>): List<ResolverBadge> {
        val known = buildList {
            if (!spotifyId.isNullOrBlank()) add("spotify")
            if (isAppleMusicCatalogId(appleMusicId)) add("applemusic")
            if (!soundcloudId.isNullOrBlank()) add("soundcloud")
            if (!resolver.isNullOrBlank()) add(resolver)
        }
        return known.distinct()
            .filter { it in playback }
            .sortedBy { id -> order.indexOf(id).let { if (it < 0) order.size else it } }
            .map { ResolverBadge(it, 1.0) }
    }

    /**
     * What a row shows: the badges its resolve found ([resolved]), else the ones
     * these IDs give. The resolve has the last word, so a stored ID it turned
     * down doesn't come back beside what it found.
     */
    fun orResolved(resolved: List<ResolverBadge>, order: List<String>, playback: List<String>): List<ResolverBadge> =
        resolved.ifEmpty { badges(order, playback) }
}

private fun spotifyTrackId(id: String?, uri: String?): String? =
    id?.ifBlank { null } ?: uri?.substringAfterLast(':')

/** The matches a track row stores. */
val Track.knownIds: KnownIds
    get() = KnownIds(spotifyTrackId(spotifyId, spotifyUri), appleMusicId, soundcloudId, resolver)

val PlaylistTrack.knownIds: KnownIds
    get() = KnownIds(spotifyTrackId(trackSpotifyId, trackSpotifyUri), trackAppleMusicId, trackSoundcloudId, trackResolver)

val TrackSearchResult.knownIds: KnownIds get() = KnownIds(spotifyId, appleMusicId)

val ChartSong.knownIds: KnownIds get() = KnownIds(spotifyId, appleMusicId)
