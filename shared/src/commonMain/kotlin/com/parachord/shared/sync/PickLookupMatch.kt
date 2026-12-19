package com.parachord.shared.sync

import com.parachord.shared.resolver.ResolverScoring
import com.parachord.shared.resolver.scoreConfidence
import com.parachord.shared.resolver.selectBestMatch

/**
 * Which catalog search result, if any, a sync push writes for a track with no
 * id on that service. Port of desktop's `sync-providers/pick-lookup-match.js`
 * (parachord#1796, #1003).
 *
 * A studio cut and a live album's copy can share an artist and a title exactly,
 * so scoring only the first result let the service's order decide what was
 * written, and dropped a track listed second. The pick is the shared matcher
 * ([selectBestMatch]: ISRC, then names with the album breaking a tie), the same
 * one playback uses.
 *
 * Null when nothing is the track. Never fall back to the first result: desktop
 * writes to the same remote playlists, and a wrong id sticks. The floor is
 * checked on the pick and stays the rule for what may be written. The ISRCs go
 * to [scoreConfidence] too, or a pick made on ISRC whose names differ would
 * score 0.50 and be dropped.
 */
internal fun <T> pickLookupMatch(
    results: List<T>,
    title: String,
    artist: String,
    album: String?,
    isrc: String?,
    titleOf: (T) -> String?,
    artistOf: (T) -> String?,
    albumOf: (T) -> String?,
    isrcOf: (T) -> String? = { null },
): T? {
    val picked = selectBestMatch(
        results,
        targetTitle = title,
        targetArtist = artist,
        titleOf = titleOf,
        artistOf = artistOf,
        targetIsrc = isrc,
        isrcOf = isrcOf,
        targetAlbum = album,
        albumOf = albumOf,
    ) ?: return null
    val confidence = scoreConfidence(
        targetTitle = title,
        targetArtist = artist,
        matchedTitle = titleOf(picked),
        matchedArtist = artistOf(picked),
        targetIsrc = isrc,
        matchedIsrc = isrcOf(picked),
    )
    return picked.takeIf { confidence >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD }
}
