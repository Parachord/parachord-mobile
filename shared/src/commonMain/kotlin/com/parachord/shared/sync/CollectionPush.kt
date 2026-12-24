package com.parachord.shared.sync

import com.parachord.shared.model.SyncSource
import com.parachord.shared.model.Track

/**
 * What the Collection's own saves send to a service (#1036), desktop's
 * `collection-push.js` (parachord#1814). Songs only for now: albums and
 * artists need service ids on their rows first (#1046).
 *
 * A song hearted here carries a [MANUAL] sync record from its first write. It
 * goes to every service whose sync is on (a paused one is never called) that
 * syncs songs with the switch on and has an id for it, at once and again at
 * each sync until a call succeeds; a success records that service, so it
 * isn't sent again.
 */
object CollectionPush {
    /** The sync record of a row saved here (desktop's `syncSources.manual`). */
    const val MANUAL = "manual"

    fun manualSource(track: Track): SyncSource =
        SyncSource(itemId = track.id, itemType = "track", providerId = MANUAL, addedAt = track.addedAt)

    /**
     * Whether [kind] (`tracks`, `albums`, `artists`) goes to a service: the
     * global switch in [settings] and the service's own ([providerKinds]).
     */
    fun kindOn(kind: String, settings: SyncSettings, providerKinds: Set<String>): Boolean {
        val global = when (kind) {
            "tracks" -> settings.syncTracks
            "albums" -> settings.syncAlbums
            "artists" -> settings.syncArtists
            else -> false
        }
        return global && kind in providerKinds
    }

    /**
     * The loved songs to send to [providerId], each with its id there: saved
     * here, not yet recorded for that service, and with an id it knows.
     */
    fun trackPushPlan(
        rows: List<Track>,
        sourcesByItem: Map<String, List<SyncSource>>,
        providerId: String,
        nativeId: (Track) -> String?,
    ): List<Pair<Track, String>> = rows.mapNotNull { track ->
        if (!track.inCollection) return@mapNotNull null
        val sources = sourcesByItem[track.id].orEmpty()
        if (sources.none { it.providerId == MANUAL } || sources.any { it.providerId == providerId }) return@mapNotNull null
        nativeId(track)?.let { track to it }
    }

    /**
     * The loved songs that get the [MANUAL] record once, on the first sync
     * after it shipped: every one with no sync record at all, as desktop's
     * load-time migration treats an item with no `syncSources`.
     */
    fun earlierSaves(rows: List<Track>, itemsWithSources: Set<String>): List<Track> =
        rows.filter { it.inCollection && it.id !in itemsWithSources }
}
