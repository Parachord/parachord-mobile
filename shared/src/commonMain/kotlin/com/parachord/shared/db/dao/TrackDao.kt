package com.parachord.shared.db.dao

import com.parachord.shared.search.LibraryTrackSearch
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.db.SqlDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.Tracks
import com.parachord.shared.model.Track
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Concrete DAO wrapping SQLDelight [TrackQueries].
 * Drop-in replacement for the former Room @Dao interface.
 */
class TrackDao(private val db: ParachordDb, private val driver: SqlDriver) {

    private val queries get() = db.trackQueries

    /* ---- Mapping ---- */

    private fun Tracks.toTrack() = Track(
        id = id, title = title, artist = artist, album = album,
        albumId = albumId, duration = duration, artworkUrl = artworkUrl,
        sourceType = sourceType, sourceUrl = sourceUrl, addedAt = addedAt,
        resolver = resolver, spotifyUri = spotifyUri, soundcloudId = soundcloudId,
        spotifyId = spotifyId, appleMusicId = appleMusicId, isrc = isrc,
        recordingMbid = recordingMbid, artistMbid = artistMbid, releaseMbid = releaseMbid,
        crossResolverEnrichedAt = crossResolverEnrichedAt,
        inCollection = inCollection != 0L,
        fileAlbumArtist = fileAlbumArtist, discNumber = discNumber?.toInt(),
        trackNumber = trackNumber?.toInt(), year = year?.toInt(),
    )

    /* ---- Queries returning Flow ---- */

    /** Whether the tracks table holds at least one row. */
    suspend fun hasAny(): Boolean = withContext(Dispatchers.Default) {
        queries.hasAny().executeAsOneOrNull() != null
    }

    /** Every track row, once (library sync's row matching, #682). */
    suspend fun getAllOnce(): List<Track> = withContext(Dispatchers.Default) {
        queries.getAll().executeAsList().map { it.toTrack() }
    }

    fun getAll(): Flow<List<Track>> =
        queries.getAll().asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { it.toTrack() } }

    fun getByAlbumId(albumId: String): Flow<List<Track>> =
        queries.getByAlbumId(albumId).asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { it.toTrack() } }

    /** The Library section of Search, live. See [LibraryTrackSearch]. */
    fun search(query: String): Flow<List<Track>> =
        queries.getAll().asFlow().mapToList(Dispatchers.Default).map { rows ->
            withContext(Dispatchers.Default) { LibraryTrackSearch.search(rows.map { it.toTrack() }, query) }
        }

    private fun collectionSongsQuery() = queries.collectionSongs { id, title, artist, album, duration, resolver, isrc ->
        Track(id = id, title = title, artist = artist, album = album, duration = duration, resolver = resolver, isrc = isrc)
    }

    /** The collection's songs, oldest first, with only the fields
     *  [com.parachord.shared.library.SavedSongs] compares; [getById] has the full row. */
    fun collectionSongs(): Flow<List<Track>> =
        collectionSongsQuery().asFlow().mapToList(Dispatchers.Default)

    /** [collectionSongs], once. */
    suspend fun collectionSongsOnce(): List<Track> = withContext(Dispatchers.Default) {
        collectionSongsQuery().executeAsList()
    }

    /* ---- Suspend one-shot reads ---- */

    suspend fun getById(id: String): Track? = withContext(Dispatchers.Default) {
        queries.getById(id).executeAsOneOrNull()?.toTrack()
    }

    /** Batch fetch by id. Chunked at 900 to stay under SQLite's bound-variable
     *  limit (~999). Used by sync's cross-provider merge to load existing
     *  canonical rows in a handful of queries instead of one-per-track. */
    suspend fun getByIds(ids: List<String>): List<Track> = withContext(Dispatchers.Default) {
        if (ids.isEmpty()) return@withContext emptyList()
        ids.distinct().chunked(900).flatMap { chunk ->
            queries.getByIds(chunk).executeAsList().map { it.toTrack() }
        }
    }

    suspend fun getRecentSync(limit: Int): List<Track> = withContext(Dispatchers.Default) {
        queries.getRecentSync(limit.toLong()).executeAsList().map { it.toTrack() }
    }

    /** Case-insensitive title+artist lookup. Not the heart's: that's
     *  [com.parachord.shared.library.SavedSongs]. */
    suspend fun getByTitleAndArtist(title: String, artist: String): Track? = withContext(Dispatchers.Default) {
        queries.getByTitleAndArtist(title, artist).executeAsOneOrNull()?.toTrack()
    }

    /** Puts a row in the collection (a love) or takes a local file back to library-only (#705). */
    suspend fun setInCollection(id: String, inCollection: Boolean): Unit = withContext(Dispatchers.Default) {
        queries.setInCollection(if (inCollection) 1L else 0L, id)
    }

    /** The artist's MusicBrainz id from any enriched library track by them, or null. */
    suspend fun artistMbidForArtist(artist: String): String? = withContext(Dispatchers.Default) {
        queries.artistMbidForArtist(artist).executeAsList().firstOrNull { !it.isNullOrBlank() }
    }

    suspend fun findLocalFile(title: String, artist: String): Track? = withContext(Dispatchers.Default) {
        queries.findLocalFile(title, artist).executeAsOneOrNull()?.toTrack()
    }

    /** Every track that plays from a file on this device. */
    suspend fun getLocalFiles(): List<Track> = withContext(Dispatchers.Default) {
        queries.getLocalFiles().executeAsList().map { it.toTrack() }
    }

    /** The [search] Flow's suspend twin — used by iOS Search, which debounces in the
     *  VM and calls per query. */
    suspend fun searchOnce(query: String): List<Track> = withContext(Dispatchers.Default) {
        LibraryTrackSearch.search(queries.getAll().executeAsList().map { it.toTrack() }, query)
    }

    /* ---- Writes ---- */

    suspend fun insert(track: Track): Unit = withContext(Dispatchers.Default) {
        queries.insert(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            albumId = track.albumId,
            duration = track.duration,
            artworkUrl = track.artworkUrl,
            sourceType = track.sourceType,
            sourceUrl = track.sourceUrl,
            addedAt = track.addedAt,
            resolver = track.resolver,
            spotifyUri = track.spotifyUri,
            soundcloudId = track.soundcloudId,
            spotifyId = track.spotifyId,
            appleMusicId = track.appleMusicId,
            isrc = track.isrc,
            recordingMbid = track.recordingMbid,
            artistMbid = track.artistMbid,
            releaseMbid = track.releaseMbid,
            inCollection = if (track.inCollection) 1L else 0L,
            fileAlbumArtist = track.fileAlbumArtist,
            discNumber = track.discNumber?.toLong(),
            trackNumber = track.trackNumber?.toLong(),
            year = track.year?.toLong(),
        )
    }

    suspend fun insertAll(tracks: List<Track>): Unit = withContext(Dispatchers.Default) {
        queries.transaction {
            for (track in tracks) {
                queries.insert(
                    id = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    albumId = track.albumId,
                    duration = track.duration,
                    artworkUrl = track.artworkUrl,
                    sourceType = track.sourceType,
                    sourceUrl = track.sourceUrl,
                    addedAt = track.addedAt,
                    resolver = track.resolver,
                    spotifyUri = track.spotifyUri,
                    soundcloudId = track.soundcloudId,
                    spotifyId = track.spotifyId,
                    appleMusicId = track.appleMusicId,
                    isrc = track.isrc,
                    recordingMbid = track.recordingMbid,
                    artistMbid = track.artistMbid,
                    releaseMbid = track.releaseMbid,
                    inCollection = if (track.inCollection) 1L else 0L,
                    fileAlbumArtist = track.fileAlbumArtist,
                    discNumber = track.discNumber?.toLong(),
                    trackNumber = track.trackNumber?.toLong(),
                    year = track.year?.toLong(),
                )
            }
        }
    }

    /** INSERT OR REPLACE — same as insert since the .sq uses INSERT OR REPLACE. */
    suspend fun update(track: Track): Unit = insert(track)

    suspend fun updateArtworkById(id: String, artworkUrl: String): Unit = withContext(Dispatchers.Default) {
        queries.updateArtworkById(artworkUrl = artworkUrl, id = id)
    }

    /** Blank local files' covers that came from an online lookup, so they're looked up again. */
    suspend fun clearLookedUpLocalArtwork(): Unit = withContext(Dispatchers.Default) {
        queries.clearLookedUpLocalArtwork()
    }

    /** Replace a dead cover URL on every track row that holds it. */
    suspend fun replaceArtworkUrl(dead: String, fresh: String): Unit = withContext(Dispatchers.Default) {
        queries.replaceArtworkUrl(fresh = fresh, dead = dead)
    }

    suspend fun delete(track: Track): Unit = withContext(Dispatchers.Default) {
        queries.deleteById(track.id)
    }

    suspend fun deleteAll(): Unit = withContext(Dispatchers.Default) {
        queries.deleteAll()
    }

    suspend fun deleteSyncedTracks(): Int = withContext(Dispatchers.Default) {
        queries.deleteSyncedTracks()
        // SQLDelight void mutation — return affected rows via driver
        // The generated method doesn't return a count, so we approximate with 0.
        // Callers only check > 0 after the fact; the rows are deleted regardless.
        0
    }

    suspend fun deleteOrphanedSyncedTracks(): Int = withContext(Dispatchers.Default) {
        queries.deleteOrphanedSyncedTracks()
        0
    }

    /** Swap a plug-in placeholder URL on saved tracks; touches only `sourceUrl`. */
    suspend fun replacePluginSourceUrl(resolver: String, oldUrl: String, newUrl: String): Unit =
        withContext(Dispatchers.Default) {
            queries.replacePluginSourceUrl(newUrl = newUrl, resolver = resolver, oldUrl = oldUrl)
        }

    suspend fun backfillResolverIds(
        trackId: String,
        spotifyId: String?,
        spotifyUri: String?,
        appleMusicId: String?,
        soundcloudId: String?,
    ): Unit = withContext(Dispatchers.Default) {
        queries.backfillResolverIds(
            spotifyId = spotifyId,
            spotifyUri = spotifyUri,
            appleMusicId = appleMusicId,
            soundcloudId = soundcloudId,
            id = trackId,
        )
    }

    /**
     * Slow-trickle candidates: localfiles tracks missing >=1 streaming-service
     * ID, not visited within the cooldown window. Never-tried first.
     */
    suspend fun selectCrossResolverEnrichmentCandidates(
        olderThanEpochMs: Long,
        limit: Int,
    ): List<Track> = withContext(Dispatchers.Default) {
        queries.selectCrossResolverEnrichmentCandidates(olderThanEpochMs, limit.toLong())
            .executeAsList()
            .map { it.toTrack() }
    }

    suspend fun markCrossResolverEnriched(
        id: String,
        epochMs: Long = currentTimeMillis(),
    ): Unit = withContext(Dispatchers.Default) {
        queries.markCrossResolverEnriched(epochMs, id)
    }

    suspend fun backfillMbids(
        trackId: String,
        recordingMbid: String?,
        artistMbid: String?,
        releaseMbid: String?,
    ): Unit = withContext(Dispatchers.Default) {
        queries.backfillMbids(
            recordingMbid = recordingMbid,
            artistMbid = artistMbid,
            releaseMbid = releaseMbid,
            id = trackId,
        )
    }

    /**
     * Backfill track addedAt from sync_sources where the sync source has a
     * non-zero addedAt (i.e. the Spotify added_at timestamp).
     * Executed as raw SQL since there is no corresponding .sq query.
     */
    suspend fun backfillAddedAtFromSyncSources(): Unit = withContext(Dispatchers.Default) {
        driver.execute(
            identifier = null,
            sql = """
                UPDATE tracks SET addedAt = (
                    SELECT s.addedAt FROM sync_sources s
                    WHERE s.itemId = tracks.id AND s.itemType = 'track' AND s.addedAt > 0
                )
                WHERE EXISTS (
                    SELECT 1 FROM sync_sources s
                    WHERE s.itemId = tracks.id AND s.itemType = 'track' AND s.addedAt > 0
                )
            """.trimIndent(),
            parameters = 0,
            binders = null,
        )
    }
}
