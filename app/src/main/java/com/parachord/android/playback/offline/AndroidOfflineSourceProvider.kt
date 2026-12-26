package com.parachord.android.playback.offline

import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.library.PluginLibraries
import com.parachord.shared.library.withLibrarySources
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.offline.OfflineRules
import com.parachord.shared.offline.OfflineSourceProvider
import com.parachord.shared.resolver.ResolvedSource

/**
 * Android implementation of [OfflineSourceProvider].
 *
 * Supplies known sources from the playlist row, [TrackResolverCache], and
 * [PluginLibraries], then queries ONLY the missing [eligibleResolvers] via
 * [ResolverManager.resolveReport] so non-offline resolvers (Spotify, Apple
 * Music, etc.) are never hit during offline playlist downloads.
 */
class AndroidOfflineSourceProvider(
    private val trackResolverCache: TrackResolverCache,
    private val resolverManager: ResolverManager,
    private val pluginLibraries: PluginLibraries,
) : OfflineSourceProvider {

    override suspend fun resolveForOffline(
        track: PlaylistTrack,
        eligibleResolvers: Set<String>,
    ): List<ResolvedSource> {
        trackResolverCache.awaitLoaded()
        val key = trackKey(track.trackTitle, track.trackArtist)
        val rowSource = OfflineRules.rowSourceForTrack(track)
        val cached = trackResolverCache.trackSources.value[key].orEmpty()
        val library = pluginLibraries.sourcesFor(track.trackTitle, track.trackArtist)
        val initial = OfflineRules.mergeSourcesForOffline(
            rowSource = rowSource,
            resolved = withLibrarySources(cached, library).orEmpty(),
        )

        val missingEligible = OfflineRules.missingEligibleResolvers(eligibleResolvers, initial)
        if (missingEligible.isEmpty()) return initial

        val live = resolverManager.resolveReport(
            query = "${track.trackArtist} ${track.trackTitle}",
            targetTitle = track.trackTitle,
            targetArtist = track.trackArtist,
            onlyResolvers = missingEligible,
            targetIsrc = track.trackIsrc,
            targetMbid = track.trackRecordingMbid,
            album = track.trackAlbum,
        ).sources
        return OfflineRules.combineSourcesForOffline(live, initial)
    }
}
