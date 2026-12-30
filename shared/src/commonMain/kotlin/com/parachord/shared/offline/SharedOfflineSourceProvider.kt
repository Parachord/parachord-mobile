package com.parachord.shared.offline

import com.parachord.shared.library.PluginLibraries
import com.parachord.shared.library.withLibrarySources
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.resolver.ResolvedSource

/**
 * Shared KMP implementation of [OfflineSourceProvider] used by both Android and iOS.
 *
 * Gathers known sources in one consistent order:
 * 1. The playlist row's persisted resolver + URL ([OfflineRules.rowSourceForTrack])
 * 2. The platform's resolver cache ([cachedSources])
 * 3. Active plugin libraries ([PluginLibraries.sourcesFor])
 *
 * Then queries ONLY the missing [eligibleResolvers] via [resolveMissing], so
 * non-offline resolvers (Spotify, Apple Music, etc.) are never hit during
 * offline playlist downloads and already-cached tracks are never re-resolved.
 */
class SharedOfflineSourceProvider(
    private val librarySources: (title: String, artist: String) -> List<ResolvedSource>,
    private val cachedSources: suspend (PlaylistTrack) -> List<ResolvedSource>,
    private val resolveMissing: suspend (PlaylistTrack, Set<String>) -> List<ResolvedSource>,
) : OfflineSourceProvider {

    constructor(
        pluginLibraries: PluginLibraries,
        cachedSources: suspend (PlaylistTrack) -> List<ResolvedSource>,
        resolveMissing: suspend (PlaylistTrack, Set<String>) -> List<ResolvedSource>,
    ) : this(
        librarySources = { title, artist -> pluginLibraries.sourcesFor(title, artist) },
        cachedSources = cachedSources,
        resolveMissing = resolveMissing,
    )

    override suspend fun resolveForOffline(
        track: PlaylistTrack,
        eligibleResolvers: Set<String>,
    ): List<ResolvedSource> {
        val rowSource = OfflineRules.rowSourceForTrack(track)
        val cached = cachedSources(track)
        val library = librarySources(track.trackTitle, track.trackArtist)
        val initial = OfflineRules.mergeSourcesForOffline(
            rowSource = rowSource,
            resolved = withLibrarySources(cached, library).orEmpty(),
        )

        val missingEligible = OfflineRules.missingEligibleResolvers(eligibleResolvers, initial)
        if (missingEligible.isEmpty()) return initial

        val live = resolveMissing(track, missingEligible)
        return OfflineRules.combineSourcesForOffline(live, initial)
    }
}
