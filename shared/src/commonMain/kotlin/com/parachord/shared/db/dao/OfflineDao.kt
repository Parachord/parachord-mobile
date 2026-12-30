package com.parachord.shared.db.dao

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.parachord.shared.db.Offline_playlists
import com.parachord.shared.db.Offline_tracks
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.offline.OfflineTrackEntry
import com.parachord.shared.offline.OfflineTrackStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Persistence for playlists marked "Available offline" (`offline_playlists`)
 * and downloaded/local offline track states (`offline_tracks`).
 *
 * Kept in dedicated tables rather than columns on `playlists` so `INSERT OR
 * REPLACE` sync pulls on `playlists` can never accidentally clear a playlist's
 * offline flag.
 */
class OfflineDao(private val db: ParachordDb) {
    private val playlistQueries get() = db.offlinePlaylistQueries
    private val trackQueries get() = db.offlineTrackQueries

    private fun Offline_tracks.toEntry(): OfflineTrackEntry = OfflineTrackEntry(
        trackKey = trackKey,
        title = title,
        artist = artist,
        resolver = resolver,
        pluginTrackId = pluginTrackId,
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        status = OfflineTrackStatus.fromStorage(status),
        errorMessage = errorMessage,
        updatedAt = updatedAt,
    )

    /* ---- Offline playlists ---- */

    fun observeOfflinePlaylistIds(): Flow<Set<String>> =
        playlistQueries.selectAll().asFlow().mapToList(Dispatchers.Default)
            .map { rows -> rows.mapTo(LinkedHashSet()) { it.playlistId } }

    suspend fun getOfflinePlaylistIds(): Set<String> = withContext(Dispatchers.Default) {
        playlistQueries.selectAll().executeAsList().mapTo(LinkedHashSet()) { it.playlistId }
    }

    suspend fun isPlaylistOffline(playlistId: String): Boolean = withContext(Dispatchers.Default) {
        playlistQueries.selectById(playlistId).executeAsOneOrNull() != null
    }

    suspend fun setPlaylistOffline(playlistId: String, enabledAt: Long) = withContext(Dispatchers.Default) {
        playlistQueries.upsert(playlistId, enabledAt)
    }

    suspend fun removeOfflinePlaylist(playlistId: String) = withContext(Dispatchers.Default) {
        playlistQueries.deleteById(playlistId)
    }

    suspend fun clearAllOfflinePlaylists() = withContext(Dispatchers.Default) {
        playlistQueries.deleteAll()
    }

    /**
     * Distinct `(trackTitle, trackArtist)` pairs across all playlists currently
     * marked "Available offline", fetched in a single SQL JOIN.
     */
    suspend fun getReferencedTrackPairs(): List<Pair<String, String>> = withContext(Dispatchers.Default) {
        playlistQueries.selectReferencedTrackPairs().executeAsList().map { it.trackTitle to it.trackArtist }
    }

    /* ---- Offline tracks ---- */

    fun observeAllTracks(): Flow<Map<String, OfflineTrackEntry>> =
        trackQueries.selectAll().asFlow().mapToList(Dispatchers.Default)
            .map { rows -> rows.associate { it.trackKey to it.toEntry() } }

    suspend fun getAllTracks(): List<OfflineTrackEntry> = withContext(Dispatchers.Default) {
        trackQueries.selectAll().executeAsList().map { it.toEntry() }
    }

    suspend fun getTrack(trackKey: String): OfflineTrackEntry? = withContext(Dispatchers.Default) {
        trackQueries.selectByKey(trackKey).executeAsOneOrNull()?.toEntry()
    }

    suspend fun upsertTrack(entry: OfflineTrackEntry) = withContext(Dispatchers.Default) {
        trackQueries.upsert(
            trackKey = entry.trackKey,
            title = entry.title,
            artist = entry.artist,
            resolver = entry.resolver,
            pluginTrackId = entry.pluginTrackId,
            fileName = entry.fileName,
            mimeType = entry.mimeType,
            sizeBytes = entry.sizeBytes,
            status = entry.status.storageKey,
            errorMessage = entry.errorMessage,
            updatedAt = entry.updatedAt,
        )
    }

    suspend fun deleteTrack(trackKey: String) = withContext(Dispatchers.Default) {
        trackQueries.deleteByKey(trackKey)
    }

    suspend fun clearAllTracks() = withContext(Dispatchers.Default) {
        trackQueries.deleteAll()
    }
}
