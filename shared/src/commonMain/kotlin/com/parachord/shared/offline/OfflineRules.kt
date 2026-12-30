package com.parachord.shared.offline

import com.parachord.shared.library.libraryTrackKey
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.playlist.sha256Hex
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.hostCannotPlay
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.ResolverScoring
import com.parachord.shared.resolver.parsePluginTrackUrl
import com.parachord.shared.resolver.pluginTrackIdOf

/**
 * Pure shared rules for generic offline playback across Android and iOS:
 * - Which resolvers are eligible for offline playlists (capability-driven)
 * - How offline downloads pick a winning source using the user's playback
 *   resolver priority filtered to offline-capable resolvers
 * - Whether a track plays from its downloaded file vs normal online priority
 * - Safe deterministic file naming and playlist progress aggregation
 */
object OfflineRules {

    /**
     * Resolvers that are inherently local on-device (`capabilities.local == true`,
     * e.g. `localfiles`). They satisfy offline playback in their normal priority
     * slot without downloading a duplicate file.
     */
    fun isLocalOfflinePlugin(plugin: PluginManager.PluginInfo): Boolean =
        plugin.capabilities["local"] == true

    /**
     * Resolvers that can download audio files for offline playback: they declare
     * `capabilities.offline == true` and can supply a direct stream URL
     * (`capabilities.html5Stream == true` or `hasStreamUrl`).
     */
    fun isDownloadableOfflinePlugin(plugin: PluginManager.PluginInfo): Boolean =
        plugin.capabilities["offline"] == true &&
            (plugin.capabilities["html5Stream"] == true || plugin.hasStreamUrl)

    /**
     * Returns the set of resolver IDs eligible to satisfy an offline playlist:
     * 1. Active (`activeResolvers` empty means all enabled, matching [ResolverScoring])
     * 2. Allowed to play (`id !in notPlaying`, matching playback priority)
     * 3. Host can play it (`!hostCannotPlay`)
     * 4. Either:
     *    - `capabilities.local == true` (e.g. `localfiles`, always offline-capable), OR
     *    - `capabilities.offline == true` + stream URL capability, and NOT in [offlineOffResolvers]
     *
     * Note: If the platform has a built-in `localfiles` resolver that isn't loaded
     * as a `.axe` plugin in [plugins], pass `includeBuiltInLocalFiles = true` when
     * local files are enabled in [activeResolvers] / not in [notPlaying].
     */
    fun eligibleOfflineResolvers(
        plugins: List<PluginManager.PluginInfo>,
        activeResolvers: Collection<String>,
        notPlaying: Collection<String>,
        offlineOffResolvers: Set<String>,
        hostPaths: Set<String> = HostPlayback.ANDROID,
        includeBuiltInLocalFiles: Boolean = true,
    ): Set<String> {
        val result = LinkedHashSet<String>()
        fun isActiveAndPlaying(id: String): Boolean =
            (activeResolvers.isEmpty() || id in activeResolvers) && id !in notPlaying

        for (plugin in plugins) {
            if (!isActiveAndPlaying(plugin.id)) continue
            if (hostCannotPlay(plugin, hostPaths)) continue
            if (isLocalOfflinePlugin(plugin)) {
                result += plugin.id
            } else if (isDownloadableOfflinePlugin(plugin) && plugin.id !in offlineOffResolvers) {
                result += plugin.id
            }
        }
        // Built-in local files resolver participates in its normal playback
        // priority position even if no localfiles.axe is present in `plugins`.
        if (includeBuiltInLocalFiles &&
            "localfiles" !in result &&
            isActiveAndPlaying("localfiles")
        ) {
            // Only add if plugins didn't explicitly include a localfiles plugin with local=false
            val loadedLocal = plugins.firstOrNull { it.id == "localfiles" }
            if (loadedLocal == null || isLocalOfflinePlugin(loadedLocal)) {
                result += "localfiles"
            }
        }
        return result
    }

    /**
     * Picks the winning offline source for a track using the exact same
     * priority-first, confidence-second scoring as [ResolverScoring], filtered
     * strictly to [eligibleResolvers] (and playable, non-purchase-only sources
     * meeting [ResolverScoring.MIN_CONFIDENCE_THRESHOLD]).
     *
     * If `localfiles` outranks a downloadable resolver (e.g. `subsonic`) and
     * matched the track, `localfiles` wins so no duplicate copy is downloaded.
     */
    fun selectOfflineSource(
        sources: List<ResolvedSource>,
        resolverOrder: List<String>,
        eligibleResolvers: Set<String>,
    ): ResolvedSource? {
        if (sources.isEmpty() || eligibleResolvers.isEmpty()) return null
        return sources
            .asSequence()
            .filter { !it.noMatch && !it.purchaseOnly }
            .filter { it.resolver in eligibleResolvers }
            .filter { (it.confidence ?: 0.0) >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD }
            .sortedWith(
                compareBy<ResolvedSource> { source ->
                    resolverOrder.indexOf(source.resolver).let { idx ->
                        if (idx == -1) resolverOrder.size else idx
                    }
                }.thenByDescending { it.confidence ?: 0.0 },
            )
            .firstOrNull()
    }

    /**
     * Decides whether playback of a track should use a verified downloaded
     * offline file on disk instead of normal streaming routing.
     *
     * Rules:
     * - No verified downloaded file on disk -> [OfflinePlaybackDecision.UseNormal].
     * - Manual source switch ([isManualSwitch] == true):
     *   - If the user picked the SAME resolver as [downloaded.resolver] ->
     *     [OfflinePlaybackDecision.UseDownloaded] (plays directly from disk; never double-cached).
     *   - If the user picked a DIFFERENT resolver -> [OfflinePlaybackDecision.UseNormal].
     * - Offline (`!online`) -> ALWAYS [OfflinePlaybackDecision.UseDownloaded].
     * - Online + [preferDownloadedOverPriority] == true -> [OfflinePlaybackDecision.UseDownloaded].
     * - Online + [preferDownloadedOverPriority] == false:
     *   - If [topRankedResolver] is null or equals [downloaded.resolver] ->
     *     [OfflinePlaybackDecision.UseDownloaded] (avoid streaming + stream-caching what we already downloaded).
     *   - Otherwise -> [OfflinePlaybackDecision.UseNormal] (respects higher-priority online resolver).
     */
    fun pickPlaybackWithOffline(
        downloaded: OfflineDownloadedFile?,
        topRankedResolver: String?,
        online: Boolean,
        preferDownloadedOverPriority: Boolean,
        isManualSwitch: Boolean,
    ): OfflinePlaybackDecision {
        if (downloaded == null) return OfflinePlaybackDecision.UseNormal
        if (isManualSwitch) {
            return if (topRankedResolver == downloaded.resolver) {
                OfflinePlaybackDecision.UseDownloaded(downloaded)
            } else {
                OfflinePlaybackDecision.UseNormal
            }
        }
        if (!online) return OfflinePlaybackDecision.UseDownloaded(downloaded)
        if (preferDownloadedOverPriority) return OfflinePlaybackDecision.UseDownloaded(downloaded)
        return if (topRankedResolver == null || topRankedResolver == downloaded.resolver) {
            OfflinePlaybackDecision.UseDownloaded(downloaded)
        } else {
            OfflinePlaybackDecision.UseNormal
        }
    }

    /** Canonical offline track key matching [com.parachord.shared.library.libraryTrackKey]. */
    fun trackKey(title: String, artist: String): String = libraryTrackKey(title, artist)

    /**
     * Deterministic, filesystem-safe base name (without extension) for [trackKey].
     */
    fun fileNameBaseForTrackKey(trackKey: String): String = sha256Hex(trackKey)

    /**
     * Deterministic, filesystem-safe relative filename for [trackKey].
     * Uses SHA-256 hex (never user-supplied characters or paths) plus a clean
     * audio extension inferred from [mimeType] / [contentDisposition] so both
     * ExoPlayer and iOS AVPlayer identify the container format.
     */
    fun fileNameForTrackKey(
        trackKey: String,
        mimeType: String? = null,
        contentDisposition: String? = null,
    ): String {
        val ext = extensionForResponse(mimeType, contentDisposition)
        return "${fileNameBaseForTrackKey(trackKey)}.$ext"
    }

    /**
     * Extract a safe audio file extension from response headers (`Content-Type`,
     * then `Content-Disposition` filename fallback, finally `"mp3"`).
     */
    fun extensionForResponse(mimeType: String?, contentDisposition: String? = null): String {
        val fromMime = extensionForMimeTypeOrNull(mimeType)
        if (fromMime != null) return fromMime
        val fromDisposition = extensionFromContentDisposition(contentDisposition)
        if (fromDisposition != null) return fromDisposition
        return "mp3"
    }

    /**
     * Rejects document responses (e.g. Subsonic HTTP 200 XML/JSON error payloads)
     * before persisting a downloaded file as offline audio. Mirrors
     * [com.parachord.shared.playback.StaleStreamRules].
     */
    fun isAudioContentType(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return true
        val base = mimeType.substringBefore(';').trim().lowercase()
        if (base.startsWith("text/")) return false
        if (base == "application/xml" || base == "application/json" || base == "application/xhtml+xml") return false
        return true
    }

    /** Extract a safe audio file extension from a Content-Type header value, or null if unknown. */
    fun extensionForMimeTypeOrNull(mimeType: String?): String? {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return when (base) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac", "audio/x-aac" -> "m4a"
            "audio/ogg", "audio/vorbis", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/webm" -> "webm"
            "audio/aiff", "audio/x-aiff" -> "aiff"
            else -> null
        }
    }

    private val ALLOWED_AUDIO_EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "webm", "aiff")

    private fun extensionFromContentDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8'')?"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)
            .find(header) ?: return null
        val rawName = match.groupValues.getOrNull(1)?.trim() ?: return null
        val dot = rawName.lastIndexOf('.')
        if (dot < 0 || dot == rawName.lastIndex) return null
        val ext = rawName.substring(dot + 1).lowercase()
        return ext.takeIf { it in ALLOWED_AUDIO_EXTENSIONS }
    }

    /**
     * Whether a resolver ID corresponds to a local-files resolver that needs
     * no file download when it wins offline selection.
     */
    fun isLocalResolverId(resolverId: String, plugins: List<PluginManager.PluginInfo>): Boolean {
        val plugin = plugins.firstOrNull { it.id == resolverId }
        return if (plugin != null) isLocalOfflinePlugin(plugin) else resolverId == "localfiles"
    }

    /**
     * Synthesizes a [ResolvedSource] from the persisted resolver + source URL on
     * a [PlaylistTrack] row, if present. Used by offline source providers so
     * tracks already pointing at an eligible resolver don't lose their known handle.
     */
    fun rowSourceForTrack(track: PlaylistTrack): ResolvedSource? {
        val resolver = track.trackResolver ?: return null
        val url = track.trackSourceUrl ?: return null
        val pluginId = parsePluginTrackUrl(url)?.takeIf { it.first == resolver }?.second
        return ResolvedSource(
            url = url,
            sourceType = if (resolver == "localfiles") "local" else resolver,
            resolver = resolver,
            confidence = 0.95,
            matchedTitle = track.trackTitle,
            matchedArtist = track.trackArtist,
            pluginTrackId = pluginId,
        )
    }

    /**
     * Merges a playlist row's persisted [rowSource] with cached/live [resolved]
     * sources for offline selection. Prefers cached/live sources (which carry
     * full `pluginFields` and scored confidence) and keeps [rowSource] when its
     * resolver isn't already covered by a matched entry in [resolved].
     */
    fun mergeSourcesForOffline(
        rowSource: ResolvedSource?,
        resolved: List<ResolvedSource>,
    ): List<ResolvedSource> {
        if (rowSource == null) return resolved
        if (resolved.isEmpty()) return listOf(rowSource)
        val covered = resolved.asSequence().filterNot { it.noMatch }.map { it.resolver }.toSet()
        return if (rowSource.resolver in covered) resolved else resolved + rowSource
    }

    /**
     * Returns the subset of [eligibleResolvers] not already covered by a matched
     * source in [knownSources]. Offline downloads query ONLY this subset so
     * non-offline resolvers (e.g. Spotify, Apple Music) are never touched.
     */
    fun missingEligibleResolvers(
        eligibleResolvers: Set<String>,
        knownSources: List<ResolvedSource>,
    ): Set<String> {
        if (eligibleResolvers.isEmpty()) return emptySet()
        val known = knownSources.asSequence().filterNot { it.noMatch }.map { it.resolver }.toSet()
        return eligibleResolvers.filterTo(LinkedHashSet()) { it !in known }
    }

    /**
     * Combines freshly resolved [primary] sources with previously known [fallback]
     * sources, preferring matched entries from [primary] for each resolver.
     */
    fun combineSourcesForOffline(
        primary: List<ResolvedSource>,
        fallback: List<ResolvedSource>,
    ): List<ResolvedSource> {
        if (primary.isEmpty()) return fallback
        if (fallback.isEmpty()) return primary
        val covered = primary.asSequence().filterNot { it.noMatch }.map { it.resolver }.toSet()
        return primary + fallback.filter { it.resolver !in covered }
    }

    /**
     * Extracts the plugin track id needed for `getStreamUrl` from a winning
     * [ResolvedSource].
     */
    fun pluginTrackIdForSource(source: ResolvedSource): String? =
        pluginTrackIdOf(source, source.resolver)

    /**
     * Aggregates [OfflinePlaylistProgress] for a playlist given its ordered
     * track keys and the current `offline_tracks` table snapshot.
     *
     * Deduplicates track keys so duplicate rows in a playlist count once per
     * unique track in storage, while reporting progress across distinct tracks
     * (or total rows — using distinct keys keeps ready/total consistent with
     * `offline_tracks`).
     */
    fun computePlaylistProgress(
        playlistId: String,
        enabled: Boolean,
        trackKeys: List<String>,
        entries: Map<String, OfflineTrackEntry>,
        waitingForWifi: Boolean = false,
    ): OfflinePlaylistProgress {
        val uniqueKeys = trackKeys.distinct()
        var downloaded = 0
        var local = 0
        var downloading = 0
        var unavailable = 0
        var failed = 0
        var bytes = 0L

        for (key in uniqueKeys) {
            val entry = entries[key]
            when (entry?.status) {
                OfflineTrackStatus.DOWNLOADED -> {
                    downloaded++
                    bytes += entry.sizeBytes.coerceAtLeast(0L)
                }
                OfflineTrackStatus.LOCAL -> local++
                OfflineTrackStatus.PENDING, OfflineTrackStatus.DOWNLOADING -> downloading++
                OfflineTrackStatus.UNAVAILABLE -> unavailable++
                OfflineTrackStatus.FAILED -> failed++
                null -> if (enabled) downloading++
            }
        }
        return OfflinePlaylistProgress(
            playlistId = playlistId,
            enabled = enabled,
            totalTracks = uniqueKeys.size,
            readyTracks = downloaded + local,
            downloadedTracks = downloaded,
            localTracks = local,
            downloadingTracks = downloading,
            unavailableTracks = unavailable,
            failedTracks = failed,
            totalBytes = bytes,
            waitingForWifi = enabled && downloading > 0 && waitingForWifi,
        )
    }
}
