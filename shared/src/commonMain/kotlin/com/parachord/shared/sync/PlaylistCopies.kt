package com.parachord.shared.sync

/**
 * The source rule ([PlaylistSourceRule]) applied to sync's records (#884 step 2,
 * a port of desktop's `sync-engine/playlist-copies.js`, parachord#1707 / #1709):
 * the description a copy is created with, and which local playlist a pulled
 * remote is a copy of.
 *
 * Services come from the sync registry ([copyService] over each
 * [SyncProvider]): their `displayName`, their public playlist links when they
 * have them, their [ProviderFeatures.sourceRank] and
 * [ProviderFeatures.descriptionMaxLength]. Never a branch on a provider's id.
 */
object PlaylistCopies {

    /** What the rule needs from one sync provider. */
    data class Service(
        val id: String,
        val displayName: String,
        val sourceRank: Int? = null,
        val descriptionMaxLength: Int? = null,
        /** The service takes a description only when a playlist is created (Apple Music). */
        val descriptionFixedAtCreate: Boolean = false,
        val playlistUrl: (String) -> String? = { null },
        val playlistIdFromUrl: (String) -> String? = { null },
    )

    /** Where a local playlist came from: its pull source on a sync provider. */
    data class Source(
        val providerId: String,
        val externalId: String,
        /** False when someone else owns it (a followed or link-imported playlist); null unknown. */
        val owned: Boolean? = null,
    )

    /** A local playlist as [findCopyOwner] sees it. */
    data class Local(
        val id: String,
        val name: String,
        val source: Source?,
        /** The providers it already has a mirror link to. */
        val linkedProviders: Set<String> = emptySet(),
    )

    /**
     * The description a copy of a playlist gets on [targetProviderId]: its own
     * text, then the marker naming its [source], when the source is a playlist on
     * another sync provider; else the plug-in a link import came from
     * ([pluginSource], from [pluginCopySource]), since a sync-provider source
     * always wins over it. A playlist made here (neither), or a push back to
     * the source itself, keeps its text as is. An old marker on the text is
     * replaced, never stacked; the text is shortened to fit the target's limit.
     */
    fun copyDescription(
        own: String?,
        source: Source?,
        targetProviderId: String,
        services: List<Service>,
        pluginSource: PlaylistSourceRule.Marker? = null,
    ): String? {
        val target = services.firstOrNull { it.id == targetProviderId }
        val from = source?.takeIf { it.externalId.isNotEmpty() }
            ?.let { s -> services.firstOrNull { it.id == s.providerId } }
        val marker = when {
            from != null -> {
                if (from.id == targetProviderId) return own
                PlaylistSourceRule.markerLine(from.displayName.ifBlank { from.id }, from.playlistUrl(source!!.externalId))
            }
            pluginSource != null && pluginSource.serviceName.isNotBlank() -> PlaylistSourceRule.markerLine(
                pluginSource.serviceName.trim().take(PLUGIN_NAME_MAX),
                pluginSource.link?.trim()?.takeIf { WEB_LINK.matches(it) },
            )
            else -> return own
        }
        return PlaylistSourceRule.withMarker(own, marker, target?.descriptionMaxLength)
    }

    private const val PLUGIN_NAME_MAX = 100
    private val WEB_LINK = Regex("""^https?://\S+$""", RegexOption.IGNORE_CASE)

    /**
     * What a copy of a playlist imported from a plug-in's link names as its
     * source (desktop's `copySourceFor`, `src/renderer/lib/copy-source.js`,
     * parachord#1710 / #1712): the plug-in its id names (`<plug-in>-import-…`,
     * [linkImportOrigin]), by [pluginName] (the plug-in's manifest name, else its
     * id capitalised), and its link when that's a web link (Subsonic's
     * `subsonic:playlist:<id>` isn't, so its copies are named only). Null for a
     * playlist that isn't a link import or has no link. [copyDescription] uses it
     * only when the playlist has no sync-provider source.
     */
    fun pluginCopySource(playlistId: String, sourceUrl: String?, pluginName: (String) -> String?): PlaylistSourceRule.Marker? {
        val url = sourceUrl?.trim()
        if (url.isNullOrEmpty()) return null
        val pluginId = linkImportOrigin(playlistId) ?: return null
        val name = pluginName(pluginId)?.trim()?.takeIf { it.isNotEmpty() }
            ?: pluginId.replaceFirstChar { it.uppercaseChar() }
        return PlaylistSourceRule.Marker(name, url.takeIf { WEB_LINK.matches(it) })
    }

    /**
     * The playlist a parsed marker names: by its link, through the service that
     * knows it; else by the service's name (no link: an Apple Music library
     * playlist). Null for a service no sync provider is.
     */
    fun resolveMarker(marker: PlaylistSourceRule.Marker?, services: List<Service>): PlaylistSourceRule.MarkedFrom? {
        if (marker == null) return null
        marker.link?.let { link ->
            for (s in services) {
                val id = s.playlistIdFromUrl(link)
                if (id != null) return PlaylistSourceRule.MarkedFrom(s.id, id)
            }
        }
        val name = marker.serviceName.lowercase()
        val named = services.firstOrNull { it.displayName.lowercase() == name } ?: return null
        return PlaylistSourceRule.MarkedFrom(named.id, null)
    }

    /**
     * The source of a playlist that has no pull source of its own: a link
     * import whose link is a sync provider's playlist (a Spotify or
     * ListenBrainz link). Someone else's playlist as far as the rule goes,
     * as desktop's `<provider>-import`. Null for any other link.
     */
    fun linkSource(sourceUrl: String?, services: List<Service>): Source? {
        if (sourceUrl.isNullOrBlank()) return null
        for (s in services) {
            val id = s.playlistIdFromUrl(sourceUrl) ?: continue
            return Source(s.id, id, owned = false)
        }
        return null
    }

    /**
     * The id of the local playlist a pulled remote, linked to nothing, is a copy
     * of, or null. The local's source and the remote go to the source rule; the
     * remote is a copy only when the rule says so (it carries a marker naming the
     * local's source, or the local's source isn't yours, or it ranks higher).
     *
     * A local is a candidate when its source is a playlist on another sync
     * provider, it has no link to this provider yet, and it shares the remote's
     * name (or, with a marker that has a link, is exactly the playlist it names,
     * whatever its name). More than one name match decides nothing.
     */
    fun findCopyOwner(
        remoteExternalId: String,
        remoteName: String,
        remoteDescription: String?,
        remoteIsOwned: Boolean?,
        providerId: String,
        locals: List<Local>,
        services: List<Service>,
    ): String? {
        if (remoteExternalId.isEmpty() || remoteIsOwned == false) return null
        val markedFrom = resolveMarker(PlaylistSourceRule.parseMarker(remoteDescription), services)
        fun linkable(p: Local): Boolean {
            val s = p.source ?: return false
            return s.externalId.isNotEmpty() &&
                s.providerId != providerId &&
                services.any { it.id == s.providerId } &&
                providerId !in p.linkedProviders
        }

        val candidates = if (markedFrom?.externalId != null) {
            locals.filter {
                linkable(it) && it.source!!.providerId == markedFrom.providerId &&
                    it.source.externalId == markedFrom.externalId
            }
        } else {
            val key = PlaylistSourceRule.playlistNameKey(remoteName)
            if (key.isEmpty()) return null
            locals.filter {
                linkable(it) && PlaylistSourceRule.playlistNameKey(it.name) == key &&
                    (markedFrom == null || it.source!!.providerId == markedFrom.providerId)
            }
        }
        val local = candidates.singleOrNull() ?: return null
        val source = local.source!!
        fun rankOf(id: String) = services.firstOrNull { it.id == id }?.sourceRank

        val pick = PlaylistSourceRule.pickPlaylistSource(listOf(
            PlaylistSourceRule.Candidate(source.providerId, source.externalId, source.owned, rankOf(source.providerId)),
            PlaylistSourceRule.Candidate(providerId, remoteExternalId, remoteIsOwned, rankOf(providerId), markedFrom),
        )) ?: return null
        val isCopy = pick.source.providerId == source.providerId &&
            pick.copies.any { it.providerId == providerId }
        return if (isCopy) local.id else null
    }

    /** One of the pulled provider's playlists, as the service shows it. */
    data class Remote(
        val providerId: String,
        val externalId: String,
        val isOwned: Boolean?,
        val description: String?,
    )

    private fun rankOf(services: List<Service>, id: String) = services.firstOrNull { it.id == id }?.sourceRank

    /**
     * Step 3 of #884: the service the rule says a local playlist's source really
     * is, when it isn't the one mobile holds, else null. Mobile's sources were
     * picked by pull order (the cross-provider name match), so a client can hold
     * a copy as the source; desktop's links are its history and its markers say so.
     *
     * Asked during one provider's pull, with that provider's [remote]:
     * - [remote] is one of the playlist's mirrors ([linked]): the rule is asked
     *   over the source (owned unless read-only there) and the remote (its
     *   marker and owner as the service shows them). The remote wins when the
     *   rule makes it the source: it's someone else's against your copy, or the
     *   source isn't what its marker names, or it ranks higher and the source is
     *   on a service that can't carry a marker (Apple Music). Rank alone never
     *   moves a source off a service that can: a playlist you made there and
     *   mobile copied would flip, and the client that made the copy marks it.
     * - [remote] is the playlist's source and carries a marker naming one of its
     *   mirrors: that mirror is the source (rule 1).
     *
     * Only what this pull can see takes part: a mirror on another service whose
     * marker and owner aren't known here is never made the source by rank alone.
     */
    fun takeover(
        source: Source,
        linked: List<Source>,
        remote: Remote,
        services: List<Service>,
    ): Source? {
        if (services.none { it.id == source.providerId } || services.none { it.id == remote.providerId }) return null
        val markedFrom = resolveMarker(PlaylistSourceRule.parseMarker(remote.description), services)
        if (remote.providerId != source.providerId) {
            if (linked.none { it.providerId == remote.providerId && it.externalId == remote.externalId }) return null
            val pick = PlaylistSourceRule.pickPlaylistSource(listOf(
                PlaylistSourceRule.Candidate(source.providerId, source.externalId, source.owned, rankOf(services, source.providerId)),
                PlaylistSourceRule.Candidate(remote.providerId, remote.externalId, remote.isOwned, rankOf(services, remote.providerId), markedFrom),
            )) ?: return null
            if (pick.source.providerId != remote.providerId) return null
            // The service order alone moves a source only off a service that
            // can't carry a marker (Apple Music). A source anywhere else can, so a
            // client whose history it is (desktop) marks the copy, and rank alone
            // would flip a playlist you made there and mobile copied (#884).
            if (pick.reason == PlaylistSourceRule.Reason.ORDER &&
                services.first { it.id == source.providerId }.descriptionFixedAtCreate.not()
            ) return null
            return Source(remote.providerId, remote.externalId, remote.isOwned)
        }
        if (remote.externalId != source.externalId) return null
        if (markedFrom == null || markedFrom.providerId == source.providerId) return null
        val mirror = linked.filter {
            it.providerId == markedFrom.providerId &&
                (markedFrom.externalId == null || it.externalId == markedFrom.externalId)
        }.singleOrNull() ?: return null
        val pick = PlaylistSourceRule.pickPlaylistSource(listOf(
            PlaylistSourceRule.Candidate(source.providerId, source.externalId, remote.isOwned, rankOf(services, source.providerId), markedFrom),
            PlaylistSourceRule.Candidate(mirror.providerId, mirror.externalId, null, rankOf(services, mirror.providerId)),
        )) ?: return null
        return if (pick.source.providerId == mirror.providerId) mirror.copy(owned = null) else null
    }

    /**
     * The description to write into an existing copy so it carries the marker
     * (#884 step 3, after desktop's `copiesToMark`, parachord#1711), or null to
     * leave it. Mobile marks less than desktop, because its links aren't all its
     * history (a pull's name match made some): a copy is marked only when it
     * carries no marker at all (another client's marker is never written over),
     * it's yours, nothing is pending on it, its channel is on, the service can
     * still change a description (never Apple Music), and the rule, reading the
     * two unmarked, agrees the local's source is the source. A copy of a plug-in
     * playlist ([pluginSource]) has no rule to ask and is marked as it is.
     */
    fun markFor(
        ownDescription: String?,
        source: Source?,
        pluginSource: PlaylistSourceRule.Marker?,
        remote: Remote,
        pendingAction: Boolean,
        channelOn: Boolean,
        services: List<Service>,
    ): String? {
        val target = services.firstOrNull { it.id == remote.providerId } ?: return null
        if (target.descriptionFixedAtCreate || remote.isOwned == false || pendingAction || !channelOn) return null
        if (PlaylistSourceRule.parseMarker(remote.description) != null) return null
        if (source != null && services.any { it.id == source.providerId }) {
            if (source.providerId == remote.providerId) return null
            val pick = PlaylistSourceRule.pickPlaylistSource(listOf(
                PlaylistSourceRule.Candidate(source.providerId, source.externalId, source.owned, rankOf(services, source.providerId)),
                PlaylistSourceRule.Candidate(remote.providerId, remote.externalId, remote.isOwned, rankOf(services, remote.providerId)),
            )) ?: return null
            if (pick.source.providerId != source.providerId) return null
        } else if (pluginSource == null) {
            return null
        }
        val wanted = copyDescription(ownDescription, source, remote.providerId, services, pluginSource)
        return wanted?.takeIf { PlaylistSourceRule.parseMarker(it) != null }
    }
}

/** [PlaylistCopies.Service] for this provider, from the registry. */
fun SyncProvider.copyService(): PlaylistCopies.Service = PlaylistCopies.Service(
    id = id,
    displayName = displayName,
    sourceRank = features.sourceRank,
    descriptionMaxLength = features.descriptionMaxLength,
    descriptionFixedAtCreate = features.descriptionFixedAtCreate,
    playlistUrl = { playlistUrl(it) },
    playlistIdFromUrl = { playlistIdFromUrl(it) },
)
