package com.parachord.shared.sync

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** One remote playlist: a provider and that provider's id for it. */
data class RemotePlaylistRef(val providerId: String, val externalId: String)

/**
 * The remote playlists a deleted playlist leaves behind, kept from coming back
 * (#894, desktop Parachord/parachord#1721).
 *
 * Deleting a synced playlist keeps its copies on the services unless the person
 * picks a service to delete from. Without a record, the next pull imported each
 * kept remote again as a new playlist: its source, and every mirror on a service
 * that imports everything (ListenBrainz always; Spotify and Apple Music with an
 * empty allowlist). So the delete suppresses every remote the playlist had, and
 * every pull skips a suppressed id before the channel override and the
 * allowlist. The push loop's name match skips them too: a suppressed remote
 * belongs to the deleted playlist, so a same-named playlist makes its own copy.
 *
 * Ticking the remote again brings it back: switching it on in the "Configure
 * what syncs" picker or the playlist's Sync menu ([PlaylistSyncChannelManager.setChannel]),
 * or ticking it in Android's first-run Spotify selection, lifts its suppression.
 *
 * Stored per device under desktop's key, [STORE_KEY], shaped as desktop's
 * `{ [providerId]: string[] }`.
 */
object PlaylistSuppression {
    const val STORE_KEY = "suppressed_sync_playlists"

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

    /**
     * Every remote a deleted playlist had, each once (key: provider + id), in
     * desktop's `stopSyncingTargets` order: its pull [source], then the remote
     * its id names ([implied], mobile only: the id-prefix heal can restore a
     * source from it), then its push [links], then its [syncSources] rows.
     * Blank ids are skipped.
     */
    fun stopSyncingTargets(
        source: RemotePlaylistRef?,
        implied: RemotePlaylistRef?,
        links: List<RemotePlaylistRef>,
        syncSources: List<RemotePlaylistRef> = emptyList(),
    ): List<RemotePlaylistRef> {
        val out = mutableListOf<RemotePlaylistRef>()
        val seen = mutableSetOf<RemotePlaylistRef>()
        fun add(ref: RemotePlaylistRef?) {
            if (ref == null || ref.providerId.isBlank() || ref.externalId.isBlank()) return
            if (seen.add(ref)) out += ref
        }
        add(source)
        add(implied)
        links.forEach(::add)
        syncSources.forEach(::add)
        return out
    }

    /** [current] with every [targets] id added under its provider, each once. */
    fun suppress(
        current: Map<String, Set<String>>,
        targets: List<RemotePlaylistRef>,
    ): Map<String, Set<String>> {
        if (targets.isEmpty()) return current
        val out = current.mapValues { it.value.toMutableSet() }.toMutableMap()
        for (t in targets) out.getOrPut(t.providerId) { mutableSetOf() } += t.externalId
        return out
    }

    /** [current] without [externalIds] under [providerId]; an emptied provider goes. */
    fun lift(
        current: Map<String, Set<String>>,
        providerId: String,
        externalIds: Collection<String>,
    ): Map<String, Set<String>> {
        val ids = current[providerId] ?: return current
        val left = ids - externalIds.toSet()
        if (left.size == ids.size) return current
        return if (left.isEmpty()) current - providerId else current + (providerId to left)
    }

    fun isSuppressed(current: Map<String, Set<String>>, providerId: String, externalId: String): Boolean =
        current[providerId]?.contains(externalId) == true

    /**
     * A provider's pull allowlist with the deleted playlist's [externalIds]
     * unticked, as desktop's `unselectTargets` does: a save lifts the
     * suppression of every ticked id, so one left ticked would come back.
     * An id is removed only while another stays. On mobile an empty allowlist
     * means "import everything", so removing the last one would switch the
     * provider to importing every playlist; the suppression keeps that last id
     * out instead, and every picker shows a suppressed id unticked.
     */
    fun allowlistAfterDelete(allow: Set<String>, externalIds: Collection<String>): Set<String> {
        var out = allow
        for (id in externalIds) {
            if (id in out && out.size > 1) out = out - id
        }
        return out
    }

    /** [ticked] without the ids suppressed under [providerId]: a picker shows them unticked. */
    fun untickSuppressed(
        ticked: Set<String>,
        current: Map<String, Set<String>>,
        providerId: String,
    ): Set<String> {
        val suppressed = current[providerId] ?: return ticked
        return ticked - suppressed
    }

    fun encode(map: Map<String, Set<String>>): String =
        json.encodeToString(serializer, map.mapValues { it.value.toList() })

    /** Desktop's shape; anything unreadable is an empty set, never a throw. */
    fun decode(raw: String?): Map<String, Set<String>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            json.decodeFromString(serializer, raw)
                .mapValues { e -> e.value.filter { it.isNotBlank() }.toSet() }
                .filterValues { it.isNotEmpty() }
        } catch (e: Exception) {
            emptyMap()
        }
    }
}
