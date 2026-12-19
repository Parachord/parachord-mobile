package com.parachord.shared.resolver

import com.parachord.shared.model.Track

/**
 * Which source a track plays from when nothing has been resolved for it yet,
 * and which sources the Now Playing source switcher offers (#587). One rule
 * for both apps.
 *
 * **Nothing resolved yet** (a cold start from the car, a widget, a restored
 * queue): the track plays at once from the streaming IDs it already carries
 * ([storedIdSources]), in the user's resolver order, while a full resolve runs
 * in the background, but only when no resolver the user ranks above that ID's
 * could play ([storedIdPlaysAtOnce]). Otherwise the play waits for the resolve,
 * so a track from an Apple Music playlist plays from Amazon when Amazon ranks
 * higher; the stored ID is only the fallback when the resolve finds nothing better. Its stored `resolver` is only whichever service first
 * played or synced it: a Daily Brew track pulled from Spotify keeps
 * `resolver = "spotify"` with an Apple Music ID stored and Apple Music first
 * in the order, and an Android Auto cold start went to Spotify, which couldn't
 * start from the background (#452). [shouldRerouteToStoredId] keeps a track on
 * a resolver the stored IDs don't cover (a local file, SoundCloud, Bandcamp)
 * unless a stored ID ranks above it. Desktop always waits for a full resolve;
 * it has no car case.
 *
 * **The source switcher** offers only sources that can play
 * ([ResolverBadges.isPlayable]), one per resolver, in the user's order.
 */
object SourceReselection {

    /**
     * The sources [track]'s stored streaming IDs stand for, among connected
     * services: Spotify (URI or ID) and Apple Music (a catalog ID only, #265).
     * Trusted at confidence 1.0, as a resolve with hints trusts them: a stored
     * ID was validated when it was written.
     */
    fun storedIdSources(
        track: Track,
        spotifyConnected: Boolean,
        appleMusicConnected: Boolean,
    ): List<ResolvedSource> = buildList {
        val spotifyUri = track.spotifyUri ?: track.spotifyId?.let { "spotify:track:$it" }
        if (spotifyUri != null && spotifyConnected) {
            add(ResolvedSource(
                url = spotifyUri, sourceType = "spotify", resolver = "spotify",
                spotifyUri = spotifyUri, spotifyId = track.spotifyId ?: spotifyUri.substringAfterLast(':'),
                confidence = 1.0,
            ))
        }
        if (appleMusicConnected && isAppleMusicCatalogId(track.appleMusicId)) {
            add(ResolvedSource(
                url = "applemusic:song:${track.appleMusicId}", sourceType = "applemusic", resolver = "applemusic",
                appleMusicId = track.appleMusicId, confidence = 1.0,
            ))
        }
    }

    /**
     * Whether a track with nothing resolved may play at once from its stored-ID
     * source on [best]: true only when no resolver ranked above [best] in
     * [order] could play (on, per [active], where an empty list means all, and
     * not in [notPlaying]). A resolver missing from [order] ranks last, as in
     * [ResolverScoring.selectRanked]. When false, the play waits for a full
     * resolve and the stored ID is the fallback.
     */
    fun storedIdPlaysAtOnce(
        best: String,
        order: List<String>,
        active: List<String>,
        notPlaying: Collection<String>,
    ): Boolean {
        val rank = order.indexOf(best).let { if (it < 0) order.size else it }
        return order.take(rank).none { (active.isEmpty() || it in active) && it !in notPlaying }
    }

    /**
     * Whether to move a track from its stored [current] resolver to [best], the
     * top stored-ID source. A streaming resolver (or none) always moves; one
     * the stored IDs don't cover keeps the track unless [best] ranks above it
     * in [order].
     */
    fun shouldRerouteToStoredId(current: String?, best: String, order: List<String>): Boolean {
        if (best == current) return false
        if (current == null || current == "spotify" || current == "applemusic") return true
        fun rank(id: String) = order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }
        return rank(best) < rank(current)
    }

    /**
     * The sources the source switcher offers: those that can play, the best
     * one per resolver, in [order] (resolvers not in it last), then by
     * confidence. With an empty [order], by confidence alone. A plug-in that
     * doesn't play ([notPlaying], the shared `notPlayingIds`, #707) isn't offered.
     */
    fun switchableSources(sources: List<ResolvedSource>, order: List<String>): List<ResolvedSource> =
        switchableSources(sources, order, emptyList())

    fun switchableSources(sources: List<ResolvedSource>, order: List<String>, notPlaying: List<String>): List<ResolvedSource> {
        fun rank(id: String) = order.indexOf(id).let { if (it < 0) order.size else it }
        return sources
            .filter(ResolverBadges::isPlayable)
            .filter { it.resolver !in notPlaying }
            .sortedWith(compareBy<ResolvedSource> { rank(it.resolver) }.thenByDescending { it.confidence ?: 0.0 })
            .distinctBy { it.resolver }
    }

    /**
     * [track] without the route to a resolver whose only source in [sources] is
     * buy-only (#727), for when none of them can play: its stored `resolver` and
     * URL would otherwise still send it to a track the service won't stream.
     * Unchanged when its own resolver has a source that can play, or none.
     */
    fun withoutPurchaseOnlyRoute(track: Track, sources: List<ResolvedSource>): Track {
        val own = sources.filter { it.resolver == track.resolver && !it.noMatch }
        if (own.isEmpty() || own.any { !it.purchaseOnly }) return track
        return track.copy(resolver = null, sourceType = null, sourceUrl = null)
    }

    /** The source a manual switch to [resolver] plays: its best one that can play, or null. */
    fun sourceForSwitch(sources: List<ResolvedSource>, resolver: String): ResolvedSource? =
        sources.filter { it.resolver == resolver && ResolverBadges.isPlayable(it) }
            .maxByOrNull { it.confidence ?: 0.0 }

    /**
     * [track] set to play from [source] only: every resolver-specific field
     * cleared, then the chosen one's set. Used by the Now Playing switcher and
     * by a track row's source icon (#760). Without the clearing, a leftover
     * Spotify URI from another resolver sent the router to Spotify even when
     * the user picked a local file.
     */
    fun trackPlayingFrom(track: Track, source: ResolvedSource): Track = track.copy(
        resolver = source.resolver,
        sourceType = source.sourceType,
        sourceUrl = source.url,
        spotifyUri = source.spotifyUri,
        spotifyId = source.spotifyId,
        soundcloudId = source.soundcloudId,
        appleMusicId = source.appleMusicId,
    )

    /**
     * What the source switcher shows as the track's source (its icon and the
     * checked row): the source the user just picked ([pendingPick]) while its
     * play is still starting, for that track only, else [playingResolver], the
     * one really playing. The pick is a display state of its own and never
     * written onto the track, so a switch that can't play goes back to the
     * real source once the platform clears it (iOS #287). The platform clears
     * it when the play from it starts (the track's resolver is then the pick),
     * fails, or is replaced by another play; a different current track hides
     * it at once. Desktop changes the icon only once the play starts; the
     * phones show the pick at once, with the play button's spinner meanwhile.
     */
    fun pickerShownResolver(
        playingResolver: String?,
        pendingPick: PendingSourcePick?,
        currentTrackId: String?,
    ): String? {
        if (pendingPick != null && currentTrackId != null && pendingPick.trackId == currentTrackId) {
            return pendingPick.resolver
        }
        return playingResolver
    }
}

/**
 * A source picked in the Now Playing switcher whose play hasn't started yet:
 * [resolver] for the track with id [trackId]. See [SourceReselection.pickerShownResolver].
 */
data class PendingSourcePick(val trackId: String, val resolver: String)
