package com.parachord.shared.db.dao

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.Playlists
import com.parachord.shared.model.Playlist
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Concrete DAO wrapping SQLDelight [PlaylistQueries].
 * Drop-in replacement for the former Room @Dao interface.
 */
class PlaylistDao(private val db: ParachordDb) {

    private val queries get() = db.playlistQueries

    /* ---- Mapping ---- */

    private fun Playlists.toPlaylist() = Playlist(
        id = id,
        name = name,
        description = description,
        artworkUrl = artworkUrl,
        trackCount = trackCount.toInt(),
        createdAt = createdAt,
        updatedAt = updatedAt,
        spotifyId = spotifyId,
        snapshotId = snapshotId,
        lastModified = lastModified,
        locallyModified = locallyModified != 0L,
        ownerName = ownerName,
        sourceUrl = sourceUrl,
        sourceContentHash = sourceContentHash,
        localOnly = localOnly != 0L,
        writable = writable != 0L,
        tracksChangedAt = tracksChangedAt,
        lastChangeAdded = lastChangeAdded.toInt(),
        autoUpdate = autoUpdate?.let { it != 0L },
    )

    /* ---- Queries returning Flow ---- */

    fun getAll(): Flow<List<Playlist>> =
        queries.getAll().asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { it.toPlaylist() } }

    fun getByIdFlow(id: String): Flow<Playlist?> =
        queries.getById(id).asFlow().mapToOneOrNull(Dispatchers.Default).map { it?.toPlaylist() }

    /* ---- Suspend one-shot reads ---- */

    suspend fun getById(id: String): Playlist? = withContext(Dispatchers.Default) {
        queries.getById(id).executeAsOneOrNull()?.toPlaylist()
    }

    /**
     * Read-only view joining a playlist against its Spotify `sync_playlist_link` row.
     * Per Decision 5 of the multi-provider sync plan: we keep the legacy
     * `playlists.spotifyId` / `playlists.snapshotId` scalar columns for UI and share
     * code, but new sync paths should prefer this view — link-table values win when
     * present, falling back to the legacy scalars only when no link row exists.
     *
     * This keeps `sync_playlist_link` as the single source of truth for the Spotify
     * mirror state without forcing every reader to JOIN.
     */
    data class PlaylistWithLink(
        val entity: Playlist,
        private val linkSpotifyId: String?,
        private val linkSnapshotId: String?,
    ) {
        val spotifyId: String? get() = linkSpotifyId ?: entity.spotifyId
        val snapshotId: String? get() = linkSnapshotId ?: entity.snapshotId
    }

    suspend fun getByIdWithSpotifyLink(id: String): PlaylistWithLink? = withContext(Dispatchers.Default) {
        queries.getByIdWithSpotifyLink(
            id,
        ) { rowId, name, description, artworkUrl, trackCount, createdAt, updatedAt,
            spotifyId, snapshotId, lastModified, locallyModified, ownerName, sourceUrl,
            sourceContentHash, localOnly, writable, tracksChangedAt, lastChangeAdded,
            autoUpdate, linkSpotifyId, linkSnapshotId ->
            PlaylistWithLink(
                entity = Playlist(
                    id = rowId,
                    name = name,
                    description = description,
                    artworkUrl = artworkUrl,
                    trackCount = trackCount.toInt(),
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                    spotifyId = spotifyId,
                    snapshotId = snapshotId,
                    lastModified = lastModified,
                    locallyModified = locallyModified != 0L,
                    ownerName = ownerName,
                    sourceUrl = sourceUrl,
                    sourceContentHash = sourceContentHash,
                    localOnly = localOnly != 0L,
                    writable = writable != 0L,
                    tracksChangedAt = tracksChangedAt,
                    lastChangeAdded = lastChangeAdded.toInt(),
                    autoUpdate = autoUpdate?.let { it != 0L },
                ),
                linkSpotifyId = linkSpotifyId,
                linkSnapshotId = linkSnapshotId,
            )
        }.executeAsOneOrNull()
    }

    suspend fun getBySpotifyId(spotifyId: String): Playlist? = withContext(Dispatchers.Default) {
        queries.getBySpotifyId(spotifyId).executeAsOneOrNull()?.toPlaylist()
    }

    suspend fun getAllSync(): List<Playlist> = withContext(Dispatchers.Default) {
        queries.getAll().executeAsList().map { it.toPlaylist() }
    }

    /* ---- Writes ---- */

    /**
     * Save [playlist] (INSERT OR REPLACE). The freshness stamp is kept: the
     * newer of the stored one and the one [playlist] carries is written back,
     * so a save built from a copy read before a track write (a rename, a sync
     * stamp) can't undo that write's stamp. Desktop's `stampAgainst` "keep the
     * newer". Only [PlaylistTrackDao] moves the stamp forward to now.
     * A save whose [Playlist.autoUpdate] is null keeps the stored choice, so a
     * copy built without it can't forget how a link import updates.
     */
    suspend fun insert(playlist: Playlist): Unit = withContext(Dispatchers.Default) {
        queries.transaction {
            val stored = queries.getTrackStamp(playlist.id).executeAsOneOrNull()
            val storedAutoUpdate = queries.getAutoUpdate(playlist.id).executeAsOneOrNull()?.autoUpdate
            queries.insert(
                id = playlist.id,
                name = playlist.name,
                description = playlist.description,
                artworkUrl = playlist.artworkUrl,
                trackCount = playlist.trackCount.toLong(),
                createdAt = playlist.createdAt,
                updatedAt = playlist.updatedAt,
                spotifyId = playlist.spotifyId,
                snapshotId = playlist.snapshotId,
                lastModified = playlist.lastModified,
                locallyModified = if (playlist.locallyModified) 1L else 0L,
                ownerName = playlist.ownerName,
                sourceUrl = playlist.sourceUrl,
                sourceContentHash = playlist.sourceContentHash,
                localOnly = if (playlist.localOnly) 1L else 0L,
                writable = if (playlist.writable) 1L else 0L,
                autoUpdate = playlist.autoUpdate?.let { if (it) 1L else 0L } ?: storedAutoUpdate,
            )
            val storedAt = stored?.tracksChangedAt
            val incomingAt = playlist.tracksChangedAt
            when {
                incomingAt != null && (storedAt == null || incomingAt > storedAt) ->
                    queries.stampTrackChange(incomingAt, playlist.lastChangeAdded.toLong(), playlist.id)
                storedAt != null ->
                    queries.stampTrackChange(storedAt, stored.lastChangeAdded, playlist.id)
            }
        }
    }

    /** #269: refresh the writable flag in place (the pull skips unchanged rows). */
    suspend fun setWritable(id: String, writable: Boolean): Unit = withContext(Dispatchers.Default) {
        queries.setWritable(if (writable) 1L else 0L, id)
    }

    suspend fun getHosted(): List<Playlist> = withContext(Dispatchers.Default) {
        queries.getHosted().executeAsList().map { it.toPlaylist() }
    }

    /**
     * The playlist imported from [url]: by its stored link, or a service link
     * imported before links were stored, by the id it's keyed to
     * (`<source>-<idKey>`, [com.parachord.shared.playlist.linkImportKey]).
     */
    suspend fun getLinkImport(url: String, idKey: String): Playlist? = withContext(Dispatchers.Default) {
        queries.getLinkImport(url, "%-$idKey").executeAsOneOrNull()?.toPlaylist()
    }

    /** The playlist that carries [url] as its link. */
    suspend fun getBySourceUrl(url: String): Playlist? = withContext(Dispatchers.Default) {
        queries.getBySourceUrl(url).executeAsOneOrNull()?.toPlaylist()
    }

    /** Keep local only (#898): the links stay, nothing is sent to them. */
    suspend fun setLocalOnly(id: String, localOnly: Boolean): Unit = withContext(Dispatchers.Default) {
        queries.setLocalOnly(if (localOnly) 1L else 0L, id)
    }

    /** How a link import updates: true kept updated, false a snapshot. */
    suspend fun setAutoUpdate(id: String, autoUpdate: Boolean): Unit = withContext(Dispatchers.Default) {
        queries.setAutoUpdate(if (autoUpdate) 1L else 0L, id)
    }

    /** Store the link a playlist was imported from, when it has none yet. */
    suspend fun setSourceUrlIfMissing(id: String, url: String): Unit = withContext(Dispatchers.Default) {
        queries.setSourceUrlIfMissing(url, id)
    }

    /**
     * `getHosted` uses `SELECT * FROM playlists WHERE sourceUrl IS NOT NULL`, which
     * makes SQLDelight generate a bespoke `GetHosted` row type with `sourceUrl: String`
     * (non-null) instead of reusing `Playlists`. Map back through the same shape as
     * `Playlists.toPlaylist()` so every reader returns the same `Playlist`.
     */
    private fun com.parachord.shared.db.GetHosted.toPlaylist() = Playlist(
        id = id,
        name = name,
        description = description,
        artworkUrl = artworkUrl,
        trackCount = trackCount.toInt(),
        createdAt = createdAt,
        updatedAt = updatedAt,
        spotifyId = spotifyId,
        snapshotId = snapshotId,
        lastModified = lastModified,
        locallyModified = locallyModified != 0L,
        ownerName = ownerName,
        sourceUrl = sourceUrl,
        sourceContentHash = sourceContentHash,
        localOnly = localOnly != 0L,
        writable = writable != 0L,
        tracksChangedAt = tracksChangedAt,
        lastChangeAdded = lastChangeAdded.toInt(),
        autoUpdate = autoUpdate?.let { it != 0L },
    )

    suspend fun updateHostedSnapshot(
        playlistId: String,
        contentHash: String,
        trackCount: Int,
        lastModified: Long = currentTimeMillis(),
    ): Unit = withContext(Dispatchers.Default) {
        queries.updateHostedSnapshot(
            sourceContentHash = contentHash,
            trackCount = trackCount.toLong(),
            lastModified = lastModified,
            updatedAt = lastModified,
            id = playlistId,
        )
    }

    /** INSERT OR REPLACE — same as insert since the .sq uses INSERT OR REPLACE. */
    suspend fun update(playlist: Playlist): Unit = insert(playlist)

    suspend fun updateArtworkById(id: String, artworkUrl: String): Unit = withContext(Dispatchers.Default) {
        queries.updateArtworkById(artworkUrl = artworkUrl, id = id)
    }

    suspend fun clearArtworkById(id: String): Unit = withContext(Dispatchers.Default) {
        queries.clearArtworkById(id = id)
    }

    /** Set the artwork to [artworkUrl] (null clears it) only while it is still
     *  [expected]. */
    suspend fun replaceArtworkById(id: String, expected: String, artworkUrl: String?): Unit =
        withContext(Dispatchers.Default) {
            queries.replaceArtworkById(artworkUrl = artworkUrl, id = id, expected = expected)
        }

    suspend fun backfillLastModified(): Unit = withContext(Dispatchers.Default) {
        queries.backfillLastModified()
    }

    /** All playlists with `locallyModified = 1`. Used by Phase 3's post-push clear. */
    suspend fun getLocallyModified(): List<Playlist> = withContext(Dispatchers.Default) {
        queries.getLocallyModified().executeAsList().map { it.toPlaylist() }
    }

    /** Unset `locallyModified` for the given playlist without touching any other column. */
    suspend fun clearLocallyModified(id: String): Unit = withContext(Dispatchers.Default) {
        queries.clearLocallyModified(id)
    }

    /**
     * Delete a playlist and its tracks, together. The schema's `ON DELETE
     * CASCADE` never fires: neither app turns SQLite's foreign keys on, and
     * they can't be, since a playlist save is an `INSERT OR REPLACE` that
     * would then delete the playlist's tracks. Deleting only the row left its
     * tracks behind under an id nothing owns: a Pixel held 3,863 such rows for
     * 89 removed playlists, and they blocked a later playlist taking that id.
     */
    suspend fun delete(playlist: Playlist): Unit = withContext(Dispatchers.Default) {
        db.transaction {
            db.playlistTrackQueries.deleteByPlaylistId(playlist.id)
            db.offlinePlaylistQueries.deleteById(playlist.id)
            queries.deleteById(playlist.id)
        }
    }
}
