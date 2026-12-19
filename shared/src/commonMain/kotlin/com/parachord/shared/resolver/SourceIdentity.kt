package com.parachord.shared.resolver

/**
 * What names a found source: the id the app knows it by (a plug-in's track id,
 * a service id, a URL). Empty for null or a no-match sentinel. A source none of
 * those name falls back to the fields that name the track. `ResolvedSource` has
 * no album field, so the album part is always empty. Port of desktop's
 * `sourceIdentity` (#980).
 */
fun sourceIdentity(source: ResolvedSource?): String {
    if (source == null || source.noMatch) return ""
    val id = sequenceOf(
        source.pluginTrackId,
        parsePluginTrackUrl(source.url)?.second,
        source.spotifyUri,
        source.spotifyId,
        source.appleMusicId,
        source.soundcloudId,
        source.bandcampTrackId,
        source.url,
    ).firstOrNull { !it.isNullOrBlank() }
    if (id != null) return id
    val title = source.matchedTitle
    if (title.isNullOrBlank()) return ""
    return "$title|${source.matchedArtist.orEmpty()}|"
}

/**
 * Whether [update] replaces a track's [saved] source for one plug-in: nothing
 * saved (a no-match answer included), or the update names a different source.
 * A no-match answer never replaces a real source.
 */
fun replacesSavedSource(saved: ResolvedSource?, update: ResolvedSource?): Boolean {
    if (update == null) return false
    if (saved == null) return true
    val identity = sourceIdentity(update)
    return identity.isNotEmpty() && sourceIdentity(saved) != identity
}

/** The answer to play after a dead source, only when it is a source that streams (#727) other than [failed]. */
fun recoveredStreamSource(failed: ResolvedSource?, answered: ResolvedSource?): ResolvedSource? {
    if (answered == null || answered.noMatch || answered.purchaseOnly) return null
    val identity = sourceIdentity(answered)
    if (identity.isEmpty() || identity == sourceIdentity(failed)) return null
    return answered
}

/**
 * Replaces the entry whose resolver is [fresh]'s when [replacesSavedSource],
 * adds [fresh] when there's no such entry, else returns [sources] unchanged.
 * Doesn't re-rank; the caller does.
 */
fun withReplacedSource(sources: List<ResolvedSource>, fresh: ResolvedSource): List<ResolvedSource> {
    val index = sources.indexOfFirst { it.resolver == fresh.resolver }
    if (index < 0) return sources + fresh
    if (!replacesSavedSource(sources[index], fresh)) return sources
    return sources.toMutableList().also { it[index] = fresh }
}

/** A plug-in's own track id on [source]: `pluginTrackId`, else the placeholder URL's id when it names [pluginId]. */
fun pluginTrackIdOf(source: ResolvedSource?, pluginId: String): String? {
    if (source == null) return null
    source.pluginTrackId?.takeIf { it.isNotBlank() }?.let { return it }
    val parsed = parsePluginTrackUrl(source.url) ?: return null
    return parsed.second.takeIf { parsed.first == pluginId }
}
