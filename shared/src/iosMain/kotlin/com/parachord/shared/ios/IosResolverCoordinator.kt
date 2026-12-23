package com.parachord.shared.ios

import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolveReport
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.ResolverCoordinator

/**
 * iOS's resolver entry point for Swift. Post-#210 this is a thin delegate over
 * the shared [ResolverCoordinator] (fan-out + native Spotify branch + native
 * Apple Music + `.axe` execution + re-score + rank) — the platform-specific
 * async lives in `IosResolverRuntime`.
 *
 * The public API ([resolveSources] / [resolveSingle]) is unchanged — Swift
 * callers depend on it. Both delegate straight to the shared coordinator
 * ([ResolverCoordinator.resolveRanked] / [ResolverCoordinator.resolveSingle]);
 * the only iOS-layer responsibility left here is `pluginManager.ensureInitialized()`
 * (platform plugin lifecycle) before each call.
 */
class IosResolverCoordinator(
    private val coordinator: ResolverCoordinator,
    private val pluginManager: PluginManager,
) {
    /**
     * Resolve a track across stream-capable active resolvers and return the
     * ranked, floor-filtered sources (best first). Empty when nothing matched
     * above the confidence floor. Delegates to the shared coordinator's ranked
     * path — behavior identical to the pre-#210 inline fan-out.
     */
    @Throws(Throwable::class)
    suspend fun resolveSources(
        artist: String,
        title: String,
        album: String?,
        // Already-known streaming IDs from the metadata layer (#211). When present,
        // the coordinator emits them directly and skips searching that resolver —
        // so a Spotify-connected Album / Artist-Top-Tracks list doesn't fire a
        // redundant Spotify search per row. nil for ID-less content.
        spotifyId: String? = null,
        appleMusicId: String? = null,
        // The target's recording identity (#402): a source with the same ISRC or
        // recording MBID scores 1.0 whatever its title/artist strings say.
        targetIsrc: String? = null,
        targetMbid: String? = null,
        excludeResolvers: Set<String> = emptySet(),
    ): List<ResolvedSource> = resolveSourcesReport(
        artist, title, album, spotifyId, appleMusicId, targetIsrc, targetMbid, excludeResolvers,
    ).sources.filterNot { it.purchaseOnly }

    /**
     * [resolveSources], also saying which resolvers were asked and which
     * couldn't answer (#566), for `IosTrackResolverCache`. Its sources include
     * buy-only ones, last (#727), so the cache keeps them as found.
     */
    @Throws(Throwable::class)
    suspend fun resolveSourcesReport(
        artist: String,
        title: String,
        album: String?,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        targetIsrc: String? = null,
        targetMbid: String? = null,
        excludeResolvers: Set<String> = emptySet(),
    ): ResolveReport {
        pluginManager.ensureInitialized()
        return coordinator.resolveRankedWithHintsReport(
            query = "$artist $title",
            targetTitle = title,
            targetArtist = artist,
            album = album,
            spotifyId = spotifyId,
            appleMusicId = appleMusicId,
            targetIsrc = targetIsrc,
            targetMbid = targetMbid,
            excludeResolvers = excludeResolvers,
        )
    }

    /**
     * Resolve ONE specific resolver for a track (additive re-resolution, #1).
     * When the user enables a resolver AFTER a track was already cached, we
     * resolve just the newly-enabled resolver and merge it into the existing
     * (still-good) sources — rather than re-resolving everything. Re-scored +
     * 0.60-floor-filtered like [resolveSources]; null on miss / below floor;
     * throws when the resolver couldn't answer (#566).
     */
    @Throws(Throwable::class)
    suspend fun resolveSingle(resolverId: String, artist: String, title: String, album: String?): ResolvedSource? {
        pluginManager.ensureInitialized()
        return coordinator.resolveSingle(
            resolverId = resolverId,
            query = "$artist $title",
            targetTitle = title,
            targetArtist = artist,
            album = album,
        )
    }
}
