package com.parachord.shared.sync

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Mutex-guarded suspend facade over [TrackTombstones] + [TombstoneStore].
 * All integration points (SyncEngine, LibraryRepository, app-start prune)
 * go through this so concurrent sync / UI mutations can't interleave a
 * read-modify-write on the shared blob (#172).
 */
class TrackTombstoneService(
    private val store: TombstoneStore,
    /**
     * The album and artist stores (#1037), one per [TombstoneKind]; this
     * service's own [store] is the songs'. A kind left out is held in memory
     * only, so a test that never removes an album needn't wire one; both apps
     * wire every kind.
     */
    kindStores: Map<TombstoneKind, TombstoneStore> = emptyMap(),
) {
    private val mutex = Mutex()

    // Lazy: each kind's service is itself a TrackTombstoneService, so building
    // them eagerly would recurse.
    private val kinds: Map<TombstoneKind, TrackTombstoneService> by lazy {
        (TombstoneKind.entries - TombstoneKind.TRACKS).associateWith { kind ->
            TrackTombstoneService(kindStores[kind] ?: MemoryTombstoneStore())
        }
    }

    /**
     * The service for one kind's markers (desktop `forKind`): this one for
     * songs, its own for albums and for artists. Each has its own lock, since
     * each has its own store.
     */
    fun forKind(kind: TombstoneKind): TrackTombstoneService =
        if (kind == TombstoneKind.TRACKS) this else kinds.getValue(kind)

    /** [prune] for every kind (desktop `pruneAllExpired`). Call once per app launch. */
    suspend fun pruneAll(ttlMs: Long = TrackTombstones.TTL_MS): Int =
        prune(ttlMs) + kinds.values.sumOf { it.prune(ttlMs) }

    /** Write a tombstone for every (providerId, externalId) in [entries]. Returns count written. */
    suspend fun addAll(entries: List<TombstoneEntry>): Int = mutex.withLock {
        TrackTombstones.addTombstones(store, entries, currentTimeMillis())
    }

    /** Clear tombstones for every (providerId, externalId) in [entries]. Returns count cleared. */
    suspend fun clearAll(entries: List<TombstoneEntry>): Int = mutex.withLock {
        TrackTombstones.clearTombstones(store, entries)
    }

    /**
     * Drop tombstoned items from [items] for [providerId], re-arming TTL on
     * every hit. [externalIdOf] extracts the remote ID from each item.
     */
    suspend fun <T> filterRemote(
        items: List<T>,
        providerId: String,
        externalIdOf: (T) -> String?,
    ): TombstoneFilterResult<T> = mutex.withLock {
        TrackTombstones.filterRemoteByTombstones(store, items, providerId, currentTimeMillis(), externalIdOf)
    }

    /** Every tombstone as it stands (the loved-tracks import reads it, #861). Throws when the store can't be read. */
    suspend fun snapshot(): Map<String, Map<String, Tombstone>> = mutex.withLock {
        store.read().mapValues { (_, bucket) -> bucket.toMap() }
    }

    /** Sweep entries older than TTL. Call once per app launch. Returns count pruned. */
    suspend fun prune(ttlMs: Long = TrackTombstones.TTL_MS): Int = mutex.withLock {
        TrackTombstones.pruneExpired(store, ttlMs, currentTimeMillis())
    }

    companion object {
        /**
         * Provider tombstone keys derivable from a track's known external IDs.
         * Mirrors desktop `deriveTombstoneEntries` — spotify/applemusic/
         * listenbrainz only (the providers that sync the collection). Dedups
         * by "providerId:externalId".
         */
        fun deriveTombstoneEntries(track: Track): List<TombstoneEntry> {
            val out = mutableListOf<TombstoneEntry>()
            val seen = mutableSetOf<String>()
            fun push(providerId: String, externalId: String?) {
                if (externalId.isNullOrEmpty()) return
                if (seen.add("$providerId:$externalId")) out.add(TombstoneEntry(providerId, externalId))
            }
            push("spotify", track.spotifyId)
            push("applemusic", track.appleMusicId)
            // Forward-looking / dead today: LB syncs playlists only (no
            // track-collection sync), so no LB track tombstone is ever
            // written — this entry is a harmless no-op until LB track sync
            // exists. Kept for parity with desktop's deriveTombstoneEntries.
            push("listenbrainz", track.recordingMbid)
            return out
        }

        /**
         * The markers an album's own ids give, to clear when it is saved again
         * (#1037): its Spotify id, and the service id a synced album's row id
         * carries (`spotify-<id>`, `applemusic-<id>`: the sync source's
         * external id, which is what a removal marks). An album saved from a
         * page with none of these clears nothing (desktop's same limit).
         */
        fun deriveAlbumEntries(album: Album): List<TombstoneEntry> = entriesOf(album.id, album.spotifyId)

        /** As [deriveAlbumEntries], for an artist followed again. */
        fun deriveArtistEntries(artist: Artist): List<TombstoneEntry> = entriesOf(artist.id, artist.spotifyId)

        private val SYNCED_ID_PREFIXES = listOf("spotify", "applemusic")

        private fun entriesOf(rowId: String, spotifyId: String?): List<TombstoneEntry> {
            val out = LinkedHashSet<TombstoneEntry>()
            if (!spotifyId.isNullOrEmpty()) out.add(TombstoneEntry("spotify", spotifyId))
            for (provider in SYNCED_ID_PREFIXES) {
                val ext = rowId.removePrefix("$provider-")
                if (ext != rowId && ext.isNotEmpty()) out.add(TombstoneEntry(provider, ext))
            }
            return out.toList()
        }
    }
}
