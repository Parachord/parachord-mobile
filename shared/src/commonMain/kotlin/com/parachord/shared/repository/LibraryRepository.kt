package com.parachord.shared.repository

import com.parachord.shared.metadata.hasArtistPage
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.platform.randomUUID
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.TombstoneKind
import com.parachord.shared.sync.TrackTombstoneService
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.library.HiddenLocalAlbums
import com.parachord.shared.library.SavedSongs
import com.parachord.shared.store.KvStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Library repository — Room/SQLDelight CRUD for tracks, albums, artists,
 * playlists + sync-aware deletion + MBID enrichment hooks on insert.
 *
 * KMP migration notes:
 *  - `MbidEnrichmentService` is Android-only (its disk cache uses `Context+File`),
 *    so it's forwarded via two non-suspend fire-and-forget lambdas
 *    (`mbidEnrichTrack`, `mbidEnrichBatch`) wired in `AndroidModule`.
 *  - `java.util.UUID.randomUUID().toString()` → shared `randomUUID()`.
 *  - `System.currentTimeMillis()` → shared `currentTimeMillis()`.
 *  - All DAOs and entity types are already in `shared/`; the app-side
 *    Library Repository becomes a thin typealias shim.
 */
class LibraryRepository(
    private val trackDao: TrackDao,
    private val albumDao: AlbumDao,
    private val artistDao: ArtistDao,
    private val playlistDao: PlaylistDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val syncEngine: SyncEngine,
    private val syncPlaylistLinkDao: SyncPlaylistLinkDao,
    private val syncPlaylistSourceDao: SyncPlaylistSourceDao,
    /** Fire-and-forget MBID enrichment for a single track. */
    private val mbidEnrichTrack: (trackId: String, artist: String, title: String) -> Unit,
    /** Fire-and-forget MBID enrichment for a batch of tracks. */
    private val mbidEnrichBatch: (tracks: List<Track>) -> Unit,
    /**
     * Fire-and-forget love-push trigger (issue #125). Called from
     * [addToCollection] — i.e. only when the user explicitly toggles a
     * track into their collection — NOT from the raw [addTrack] path
     * (sync, MediaScanner local-file scan, etc. shouldn't auto-love).
     *
     * Wired to `LovesService.pushLoved` on both apps. Default no-op so tests
     * don't need to provide one.
     */
    private val pushLovedTrack: (Track) -> Unit = {},
    /**
     * A love the person removed (#861): `LovesService.onLoveRemoved` tombstones it
     * for the loved-tracks import and drops its push mark. Called for every row
     * [removeFromCollection] unloves.
     */
    private val lovedTrackRemoved: suspend (Track) -> Unit = {},
    /** A love the person added: `LovesService.onLoveAdded` lifts the import's tombstones. */
    private val lovedTrackAdded: suspend (Track) -> Unit = {},
    /**
     * Track tombstone facade (#172). User-intent add paths ([addTrack] /
     * [addTracks]) clear a track's tombstones so a deliberately re-added
     * track may be re-imported by sync. NEVER cleared from the sync-import
     * path — that goes through `trackDao.insertAll` in `SyncEngine`, not
     * here, and the tombstone filter already blocks re-import there.
     */
    private val tombstones: TrackTombstoneService,
    /**
     * Where the Collection keeps the local albums the user removed (#713,
     * [HiddenLocalAlbums]); saving an album takes its key off. Null in tests
     * that don't touch albums.
     */
    private val kv: KvStore? = null,
) {

    /**
     * True iff the playlist has any sync intent — either a `syncedFrom`
     * pull source OR at least one `syncedTo` push mirror. Local-only
     * playlists return false, so editing one doesn't pointlessly flag
     * `locallyModified` (which would force the next sync cycle to scan
     * a never-syncable playlist).
     *
     * Fix 2 of the multi-provider mirror-propagation rules from desktop
     * CLAUDE.md.
     */
    private suspend fun hasSyncIntent(playlistId: String): Boolean {
        val source = syncPlaylistSourceDao.selectForLocal(playlistId)
        if (source != null) return true
        return syncPlaylistLinkDao.selectForLocal(playlistId).isNotEmpty()
    }

    fun getAllTracks(): Flow<List<Track>> = trackDao.getAll()
    fun getAllAlbums(): Flow<List<Album>> = albumDao.getAll()
    fun getAllArtists(): Flow<List<Artist>> = artistDao.getAll()
    fun getAllPlaylists(): Flow<List<Playlist>> = playlistDao.getAll()

    /**
     * Fill in [createdAt] / [updatedAt] / [lastModified] when the caller left
     * them at the default `0L` (Playlists sort by these, so rows with 0 sink
     * to the bottom of "Recently Added" forever). Callers can still pass
     * explicit values to override; only the zero case is patched.
     */
    private fun Playlist.withInsertTimestamps(): Playlist {
        val now = currentTimeMillis()
        return copy(
            createdAt = if (createdAt == 0L) now else createdAt,
            updatedAt = if (updatedAt == 0L) now else updatedAt,
            lastModified = if (lastModified == 0L) now else lastModified,
        )
    }

    fun searchTracks(query: String): Flow<List<Track>> = trackDao.search(query)
    suspend fun getLocalFiles(): List<Track> = trackDao.getLocalFiles()
    fun searchAlbums(query: String): Flow<List<Album>> = albumDao.search(query)

    /** See [TrackDao.clearLookedUpLocalArtwork]. */
    suspend fun clearLookedUpLocalArtwork() = trackDao.clearLookedUpLocalArtwork()

    fun getAlbumTracks(albumId: String): Flow<List<Track>> = trackDao.getByAlbumId(albumId)

    suspend fun getAlbumByTitleAndArtist(title: String, artist: String): Album? =
        albumDao.getByTitleAndArtist(title, artist)

    suspend fun addTrack(track: Track) {
        val existing = trackDao.getById(track.id)
        // Preserve the synced addedAt timestamp if one exists
        trackDao.insert(if (existing != null) track.copy(addedAt = existing.addedAt) else track)
        // User re-adding a track clears its tombstones so sync may re-import it (#172).
        tombstones.clearAll(TrackTombstoneService.deriveTombstoneEntries(track))
        // Background MBID enrichment
        mbidEnrichTrack(track.id, track.artist, track.title)
    }

    /**
     * User-intent collection add: writes the track AND fires the love-push
     * (when enabled in Settings) — issue #125.
     *
     * **Use this from any user-driven "add to collection" / "love" action**
     * (heart toggle, ViewModel `addToCollection`, etc). DON'T use it from
     * sync paths, MediaScanner local-file scans, or any automated import —
     * those should call [addTrack] directly so they don't generate phantom
     * loves on tracks the user never touched.
     *
     * A song that's already saved, from whatever release ([SavedSongs]), stops
     * here, before any service is told (#1013, desktop parachord#1240): liking
     * the single too would bring it back as a second row at the next sync.
     */
    suspend fun addToCollection(track: Track) {
        val saved = SavedSongs.find(trackDao.collectionSongsOnce(), track)
        if (saved != null) {
            // The Collection can list an unloved file beside a saved copy from
            // another album. Its heart is its own, and the love was already sent.
            val own = trackDao.getById(track.id)
            if (own != null && !own.inCollection) trackDao.setInCollection(own.id, true)
            return
        }
        val row = collectionTrack(track, currentTimeMillis())
        // Written directly, not through addTrack: addTrack keeps an existing
        // row's addedAt, which for a scanned local file is its scan date (#705).
        trackDao.insert(row)
        tombstones.clearAll(TrackTombstoneService.deriveTombstoneEntries(row))
        // Saved here: marked, and sent to the services that sync songs (#1036).
        syncEngine.onTrackSaved(row)
        lovedTrackAdded(row)
        mbidEnrichTrack(row.id, row.artist, row.title)
        // Fire-and-forget; LovesService handles its own coroutine + idempotency.
        pushLovedTrack(track)
    }

    /**
     * Save scanned or imported local files (#705). They join the local
     * library, not the collection: a new file is saved with
     * `inCollection = false`, and a file the user already hearted stays in the
     * collection when it's scanned again. Desktop keeps local files in their
     * own library for the same reason: a file on the device isn't a love.
     */
    suspend fun addScannedLocalTracks(tracks: List<Track>) {
        val rows = tracks.map { track ->
            val existing = trackDao.getById(track.id)
            // A rescan owns only what the file says: title, artist, album, length,
            // cover, ISRC and the four tags (#713; a tag the scan couldn't read keeps
            // what the row had). Everything else on an existing row is kept: the love
            // and its date, the scan date, MBIDs, streaming ids and enrichment stamps.
            if (existing == null) track.copy(inCollection = false)
            else track.copy(
                inCollection = existing.inCollection,
                addedAt = existing.addedAt,
                spotifyUri = existing.spotifyUri,
                soundcloudId = existing.soundcloudId,
                spotifyId = existing.spotifyId,
                appleMusicId = existing.appleMusicId,
                recordingMbid = existing.recordingMbid,
                artistMbid = existing.artistMbid,
                releaseMbid = existing.releaseMbid,
                crossResolverEnrichedAt = existing.crossResolverEnrichedAt,
                fileAlbumArtist = track.fileAlbumArtist ?: existing.fileAlbumArtist,
                discNumber = track.discNumber ?: existing.discNumber,
                trackNumber = track.trackNumber ?: existing.trackNumber,
                year = track.year ?: existing.year,
            )
        }
        trackDao.insertAll(rows)
        // The insert query has no crossResolverEnrichedAt column, so a replace drops
        // it; put each kept stamp back.
        for (row in rows) row.crossResolverEnrichedAt?.let { trackDao.markCrossResolverEnriched(row.id, it) }
        mbidEnrichBatch(rows)
    }

    /**
     * Loves the loved-tracks import read from a service (#861): saved as loves, with
     * no love push (the import marks them for their service) and no tombstone clear
     * (the import already honoured the removals). A row whose id exists is skipped.
     * Returns the ids added; throws when the save fails.
     */
    suspend fun addImportedLoves(rows: List<Track>): List<String> {
        val fresh = rows.filter { trackDao.getById(it.id) == null }.map { it.copy(inCollection = true) }
        if (fresh.isEmpty()) return emptyList()
        trackDao.insertAll(fresh)
        mbidEnrichBatch(fresh)
        return fresh.map { it.id }
    }

    suspend fun addTracks(tracks: List<Track>) {
        trackDao.insertAll(tracks)
        // User re-adding tracks clears their tombstones so sync may re-import them (#172).
        // No-op for local-scan tracks: they carry no streaming IDs, so
        // deriveTombstoneEntries returns empty and clearAll does nothing. The
        // clear is therefore gated to user-intent semantics by the fact that
        // only deliberate user adds carry streaming IDs today — do NOT route
        // automated streaming-ID imports through addTracks without revisiting
        // this (they'd silently resurrect tracks the user purposely removed).
        val entries = tracks.flatMap { TrackTombstoneService.deriveTombstoneEntries(it) }
        if (entries.isNotEmpty()) tombstones.clearAll(entries)
        // Background MBID enrichment for batch imports
        mbidEnrichBatch(tracks)
    }
    /**
     * In-app metadata edit for a track row (local-files tag editor — Android +
     * iOS parity). Overwrites ONLY title/artist/album; every other field
     * (sourceUrl, streaming IDs, MBIDs, artwork) is preserved via copy. This is
     * the metadata Parachord displays / resolves / scrobbles — it does NOT
     * rewrite the on-disk file's tags. Re-fires MBID enrichment for the corrected
     * title/artist. No-op if the id isn't found.
     */
    suspend fun updateTrackMetadata(id: String, title: String, artist: String, album: String?) {
        val existing = trackDao.getById(id) ?: return
        val t = title.trim().ifBlank { existing.title }
        val a = artist.trim().ifBlank { "Unknown Artist" }
        val al = album?.trim()?.ifBlank { null }
        trackDao.update(existing.copy(title = t, artist = a, album = al))
        mbidEnrichTrack(id, a, t)
    }

    suspend fun addAlbum(album: Album) = albumDao.insert(album)
    suspend fun addAlbums(albums: List<Album>) = albumDao.insertAll(albums)
    suspend fun addArtist(artist: Artist) = artistDao.insert(artist)

    /**
     * User-intent album add (an album card's menu, the album page). Like
     * desktop's `addAlbumToCollection`: a local album the user hid comes back
     * with it (#713), and an album already in the collection is left as it is:
     * the same id, the same title+artist, or another saved copy of the same
     * album ("X" while "X - EP" is saved, and the reverse:
     * [CollectionLibrary.findSavedAlbumCopy]). Another edition still saves. A
     * new one is dated now ([Album.addedAt] defaults to 0, which dated these
     * adds 1970, #508). Returns false when a copy was already saved, so the
     * caller can say so. Sync uses [addAlbum]/[addAlbums].
     */
    suspend fun addAlbumToCollection(album: Album): Boolean {
        // Saving it again lifts its removal markers, so the sync may bring the
        // service's copy back (#1037). Before the already-saved check: a
        // marker must go even when a copy is already here.
        tombstones.forKind(TombstoneKind.ALBUMS).clearAll(TrackTombstoneService.deriveAlbumEntries(album))
        CollectionLibrary.albumIdentity(album.artist, album.title)?.let { key ->
            kv?.let { HiddenLocalAlbums.unhide(it, key) }
        }
        if (albumDao.getById(album.id) != null ||
            albumDao.getByTitleAndArtist(album.title, album.artist) != null ||
            CollectionLibrary.findSavedAlbumCopy(album, albumDao.getAll().first()) != null
        ) return false
        albumDao.insert(com.parachord.shared.library.SavedRowFields.album(album).copy(addedAt = currentTimeMillis()))
        return true
    }

    /** User-intent artist add, as [addAlbumToCollection] (desktop's `addArtistToCollection`). */
    suspend fun addArtistToCollection(artist: Artist) {
        // "Various Artists" isn't an artist (#840); one added before stays, so it can be removed.
        if (!hasArtistPage(artist.name)) return
        tombstones.forKind(TombstoneKind.ARTISTS).clearAll(TrackTombstoneService.deriveArtistEntries(artist))
        if (artistDao.getById(artist.id) != null || artistDao.getByName(artist.name).first() != null) return
        artistDao.insert(com.parachord.shared.library.SavedRowFields.artist(artist).copy(addedAt = currentTimeMillis()))
    }
    suspend fun addArtists(artists: List<Artist>) = artistDao.insertAll(artists)
    suspend fun addPlaylist(playlist: Playlist) =
        playlistDao.insert(playlist.withInsertTimestamps())

    /** Backfill lastModified from updatedAt for playlists synced before tracking. */
    suspend fun backfillPlaylistLastModified() = playlistDao.backfillLastModified()

    /** Whether the heart is on for [track], live: it's saved, from whatever release ([SavedSongs], #1013). */
    fun isTrackInCollection(track: Track): Flow<Boolean> =
        trackDao.collectionSongs()
            .map { saved -> withContext(Dispatchers.Default) { SavedSongs.find(saved, track) != null } }
            .distinctUntilChanged()

    /** Reactive check whether an artist exists in collection by name. */
    fun isArtistInCollection(name: String): Flow<Boolean> =
        artistDao.existsByName(name)

    suspend fun deleteArtistByName(name: String) = artistDao.deleteByName(name)

    /** Reactive check whether an album exists in collection by title+artist. */
    fun isAlbumInCollection(title: String, artist: String): Flow<Boolean> =
        albumDao.existsByTitleAndArtist(title, artist)

    suspend fun deleteTrack(track: Track) = trackDao.delete(track)
    suspend fun deleteAlbum(album: Album) = albumDao.delete(album)
    suspend fun deletePlaylist(playlist: Playlist) = playlistDao.delete(playlist)

    /**
     * Phase 6.5 — delete a playlist locally AND attempt to delete each
     * remote mirror. Returns the per-provider attempt results so the
     * caller (a ViewModel) can surface a toast if any provider returned
     * `Unsupported` (per Decision D8 — Apple Music returns 401 on
     * `DELETE /me/library/playlists/{id}`, so the AM mirror persists
     * and the user has to remove it manually in the Music app).
     *
     * Order matters: remote-cleanup runs FIRST so the per-provider link
     * rows are consulted before the local row's foreign-key cascade
     * blows them away. The local delete is still last so a partial
     * failure doesn't leave the local row referencing dead remotes.
     *
     * [deleteFromProviders] is the set of services the user ticked in the
     * delete dialog; an empty set deletes only the local copy (#684).
     */
    suspend fun deletePlaylistWithSync(
        playlist: Playlist,
        deleteFromProviders: Set<String>,
    ): List<SyncEngine.PlaylistDeletionAttempt> {
        val attempts = syncEngine.onPlaylistRemoved(playlist, deleteFromProviders)
        playlistDao.delete(playlist)
        return attempts
    }

    /** All remote mirrors of a playlist (providerId -> externalId) — drives the
     *  per-mirror delete dialog. */
    suspend fun getPlaylistMirrors(localPlaylistId: String): Map<String, String> =
        syncEngine.getPlaylistMirrors(localPlaylistId)

    /** providerId -> when each push mirror was last synced (epoch ms), for the sync line (#898). */
    suspend fun getPlaylistMirrorSyncTimes(localPlaylistId: String): Map<String, Long> =
        syncPlaylistLinkDao.selectForLocal(localPlaylistId)
            .filter { it.syncedAt > 0 } // 0: a copy still waiting for its tracks
            .associate { it.providerId to it.syncedAt }

    /** The provider a playlist is pulled from, for its page's source line (shared `PlaylistOrigin`). */
    suspend fun getPlaylistPullProvider(localPlaylistId: String): String? =
        com.parachord.shared.playlist.PlaylistOrigin.pullProvider(
            localPlaylistId, syncPlaylistSourceDao.selectForLocal(localPlaylistId)?.providerId,
        )

    /** localPlaylistId -> push-mirror providers, for the playlist-list chips. */
    suspend fun getAllPlaylistLinkProviders(): Map<String, List<String>> =
        syncEngine.getAllPlaylistLinkProviders()

    /** localPlaylistId -> providers it EFFECTIVELY syncs with (override-aware) —
     *  the live source for playlist-list chips. */
    suspend fun getAllEffectivePlaylistChannels(): Map<String, List<String>> =
        syncEngine.getAllEffectivePlaylistChannels()

    // ── Sync-aware deletions (push removal back to source) ───────────

    suspend fun deleteTrackWithSync(track: Track) {
        syncEngine.onTrackRemoved(track)
        trackDao.delete(track)
    }

    /**
     * Unlove [track], sync-aware: every saved copy of the song goes, so the
     * heart is off after ([SavedSongs.copies], #1013). [track] may be an
     * ephemeral row (weekly playlist, now-playing, search result) whose id is
     * not the library row's, so resolve the library rows first, by the match
     * [isTrackInCollection] uses. Deleting the ephemeral row would match
     * nothing, and [SyncEngine.onTrackRemoved] keys its sync sources +
     * tombstones on the library row's id.
     * Returns false when no library row matched.
     */
    suspend fun removeFromCollection(track: Track): Boolean {
        val copies = SavedSongs.copies(trackDao.collectionSongsOnce(), track)
        copies.forEach { removeCollectionRow(it) }
        return copies.isNotEmpty()
    }

    /**
     * Remove one row from the Collection list: only that row, never the song's
     * other saved copies (desktop's `oneRow`). Returns false when it isn't a
     * saved row (or went with a copy already removed).
     */
    suspend fun removeCollectionRow(track: Track): Boolean {
        val existing = trackDao.getById(track.id)?.takeIf { it.inCollection } ?: return false
        lovedTrackRemoved(existing)
        if (isScannedLocalFile(existing)) {
            // The file stays in the local library; only the love goes (#705).
            syncEngine.onTrackRemoved(existing)
            trackDao.setInCollection(existing.id, false)
        } else {
            deleteTrackWithSync(existing)
            // The Collection shows a saved song and its hearted file as one row
            // (#713). With only the saved copy gone, the file would keep the row
            // hearted, so its love goes too; the file stays in the library.
            val heartedFiles = trackDao.getLocalFiles().filter { it.inCollection && isScannedLocalFile(it) }
            CollectionLibrary.sameSongFile(existing, heartedFiles)?.let { file ->
                lovedTrackRemoved(file)
                syncEngine.onTrackRemoved(file)
                trackDao.setInCollection(file.id, false)
            }
        }
        return true
    }

    suspend fun deleteAlbumWithSync(album: Album) {
        syncEngine.onAlbumRemoved(album)
        albumDao.delete(album)
    }

    suspend fun deleteArtistWithSync(artist: Artist) {
        syncEngine.onArtistRemoved(artist)
        artistDao.delete(artist)
    }

    // ── Playlist tracks ─────────────────────────────────────────────

    fun getPlaylistTracks(playlistId: String): Flow<List<PlaylistTrack>> =
        playlistTrackDao.getByPlaylistId(playlistId)

    /**
     * Create a playlist with its tracks in one operation.
     * Tracks are stored in the playlist_tracks junction table, NOT in the
     * Collection tracks table.
     */
    suspend fun createPlaylistWithTracks(
        playlist: Playlist,
        tracks: List<Track>,
    ) {
        playlistDao.insert(playlist.withInsertTimestamps())
        val playlistTracks = tracks.mapIndexed { index, track ->
            PlaylistTrack(
                playlistId = playlist.id,
                position = index,
                trackTitle = track.title,
                trackArtist = track.artist,
                trackAlbum = track.album,
                trackDuration = track.duration,
                trackArtworkUrl = track.artworkUrl,
                trackSourceUrl = track.sourceUrl,
                trackResolver = track.resolver,
                trackSpotifyUri = track.spotifyUri,
                trackSoundcloudId = track.soundcloudId,
                trackSpotifyId = track.spotifyId,
                trackAppleMusicId = track.appleMusicId,
            )
        }
        playlistTrackDao.insertAll(playlistTracks)
    }

    /**
     * A link import's tracks replaced by the link's current tracklist (a
     * re-import of a link whose tracklist changed), with the link's signature
     * stored in `sourceContentHash` for the next re-import. Flagged for sync
     * like any edit, so its mirrors follow.
     */
    suspend fun replaceLinkImportTracks(playlistId: String, tracks: List<Track>, signature: String) {
        val playlistTracks = tracks.mapIndexed { index, track ->
            PlaylistTrack(
                playlistId = playlistId,
                position = index,
                trackTitle = track.title,
                trackArtist = track.artist,
                trackAlbum = track.album,
                trackDuration = track.duration,
                trackArtworkUrl = track.artworkUrl,
                trackSourceUrl = track.sourceUrl,
                trackResolver = track.resolver,
                trackSpotifyUri = track.spotifyUri,
                trackSoundcloudId = track.soundcloudId,
                trackSpotifyId = track.spotifyId,
                trackAppleMusicId = track.appleMusicId,
            )
        }
        playlistTrackDao.replaceAll(playlistId, playlistTracks)
        val playlist = playlistDao.getById(playlistId) ?: return
        val now = currentTimeMillis()
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            trackCount = tracks.size,
            sourceContentHash = signature,
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
    }

    /**
     * Append tracks to an existing playlist.
     * Positions are assigned after the current max position.
     */
    suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>) {
        val startPosition = playlistTrackDao.getMaxPosition(playlistId) + 1
        val playlistTracks = tracks.mapIndexed { index, track ->
            PlaylistTrack(
                playlistId = playlistId,
                position = startPosition + index,
                trackTitle = track.title,
                trackArtist = track.artist,
                trackAlbum = track.album,
                trackDuration = track.duration,
                trackArtworkUrl = track.artworkUrl,
                trackSourceUrl = track.sourceUrl,
                trackResolver = track.resolver,
                trackSpotifyUri = track.spotifyUri,
                trackSoundcloudId = track.soundcloudId,
                trackSpotifyId = track.spotifyId,
                trackAppleMusicId = track.appleMusicId,
            )
        }
        playlistTrackDao.insertAll(playlistTracks)
        // Update track count and modification timestamps
        val playlist = playlistDao.getById(playlistId) ?: return
        val now = currentTimeMillis()
        // Fix 2: only flag locallyModified when the playlist has sync
        // intent (syncedFrom OR any syncedTo). Editing a local-only
        // playlist shouldn't pointlessly flag a never-syncable row.
        // Preserve an existing locallyModified=true (don't downgrade
        // a flag set by an earlier mutator that the push loop hasn't
        // cleared yet).
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            trackCount = playlist.trackCount + tracks.size,
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
    }

    /** Rename a playlist. */
    suspend fun renamePlaylist(playlistId: String, newName: String) {
        val playlist = playlistDao.getById(playlistId) ?: return
        val now = currentTimeMillis()
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            name = newName,
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
    }

    /** Reorder playlist tracks by replacing all positions. */
    suspend fun reorderPlaylistTracks(playlistId: String, tracks: List<PlaylistTrack>) {
        val reindexed = tracks.mapIndexed { index, track ->
            track.copy(position = index)
        }
        playlistTrackDao.replaceAll(playlistId, reindexed)
        val playlist = playlistDao.getById(playlistId) ?: return
        val now = currentTimeMillis()
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
    }

    /**
     * Drop the playlist's later copies of each song, keeping the first copy in
     * place ([com.parachord.shared.playlist.PlaylistDuplicates]). Saved as an
     * ordinary edit, so a synced playlist's mirrors get the cleaned list on the
     * next sync. Returns how many tracks it removed.
     */
    suspend fun removePlaylistDuplicates(playlistId: String): Int {
        val tracks = playlistTrackDao.getByPlaylistIdSync(playlistId)
        val kept = com.parachord.shared.playlist.PlaylistDuplicates.withoutDuplicates(tracks)
        val removed = tracks.size - kept.size
        if (removed == 0) return 0
        playlistTrackDao.replaceAll(playlistId, kept)
        val playlist = playlistDao.getById(playlistId) ?: return removed
        val now = currentTimeMillis()
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            trackCount = kept.size,
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
        return removed
    }

    /** Remove a single track from a playlist by position and update the count. */
    suspend fun removeTrackFromPlaylist(playlistId: String, position: Int) {
        playlistTrackDao.deleteTrack(playlistId, position)
        val playlist = playlistDao.getById(playlistId) ?: return
        val now = currentTimeMillis()
        val flag = playlist.locallyModified || hasSyncIntent(playlistId)
        playlistDao.update(playlist.copy(
            trackCount = (playlist.trackCount - 1).coerceAtLeast(0),
            updatedAt = now,
            lastModified = now,
            locallyModified = flag,
        ))
    }

    /**
     * Backfill resolver IDs on a stored track from resolution results.
     * Only fills in IDs that are currently null/blank — never overwrites.
     *
     * Also persists [artworkUrl] when supplied. The underlying
     * `tracks.updateArtworkById` query is COALESCE-style (only writes when
     * the row's `artworkUrl` is NULL/empty), so callers can pass artwork
     * defensively without risking overwriting user-imported album art.
     * Used by `TrackResolverCache.backfillResolverIds` to capture artwork
     * surfaced by `ResolvedSource.artworkUrl` during the resolver pipeline,
     * which is faster + cheaper than re-asking the metadata cascade later.
     */
    suspend fun backfillTrackResolverIds(
        trackId: String,
        spotifyId: String?,
        spotifyUri: String?,
        appleMusicId: String?,
        soundcloudId: String?,
        artworkUrl: String? = null,
    ) {
        trackDao.backfillResolverIds(trackId, spotifyId, spotifyUri, appleMusicId, soundcloudId)
        if (artworkUrl != null) {
            trackDao.updateArtworkById(trackId, artworkUrl)
        }
    }

    /** Convert a PlaylistTrack to a Track for playback. */
    fun playlistTrackToTrackEntity(pt: PlaylistTrack): Track =
        Track(
            id = randomUUID(),
            title = pt.trackTitle,
            artist = pt.trackArtist,
            album = pt.trackAlbum,
            duration = pt.trackDuration,
            artworkUrl = pt.trackArtworkUrl,
            sourceUrl = pt.trackSourceUrl,
            resolver = pt.trackResolver,
            spotifyUri = pt.trackSpotifyUri,
            spotifyId = pt.trackSpotifyId,
            soundcloudId = pt.trackSoundcloudId,
            appleMusicId = pt.trackAppleMusicId,
        )
}

/**
 * The row [LibraryRepository.addToCollection] writes, dated [nowMs], as
 * desktop's `addTrackToCollection` does
 * (`addedAt: Date.now()`). A playing or queued track carries `addedAt = 0`, so
 * keeping its own value dated new loves 1970 and sank them to the bottom of
 * the collection and Recent Loves, which sort newest first.
 */
internal fun collectionTrack(track: Track, nowMs: Long): Track =
    track.copy(addedAt = nowMs, inCollection = true)

/** The collection's loves (#705): every track row but local files the user never hearted. */
fun lovedTracks(tracks: List<Track>): List<Track> = tracks.filter { it.inCollection }

/**
 * Home's Recent Loves: the [limit] most recently loved tracks, newest first. A
 * love with no date (`addedAt <= 0`) goes last, in input order (desktop's `recentLoves`).
 */
fun recentLoves(tracks: List<Track>, limit: Int): List<Track> {
    val (dated, undated) = lovedTracks(tracks).partition { it.addedAt > 0 }
    return (dated.sortedByDescending { it.addedAt } + undated).take(limit)
}

/**
 * A row a local-file scan or file import made (#705): Android's `local-<mediaId>`,
 * iOS's `local-<persistentID>` and `fileimport-<uuid>`. Removing its love keeps
 * the row, since the file is still on the device.
 */
fun isScannedLocalFile(track: Track): Boolean =
    track.resolver == "localfiles" &&
        (track.id.startsWith("local-") || track.id.startsWith("fileimport-"))
