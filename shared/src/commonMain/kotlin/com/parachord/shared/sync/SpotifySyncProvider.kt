package com.parachord.shared.sync

import com.parachord.shared.api.SpCreatePlaylistRequest
import com.parachord.shared.api.SpIdsRequest
import com.parachord.shared.api.SpSnapshotResponse
import com.parachord.shared.api.SpTracksUriRefRequest
import com.parachord.shared.api.SpUpdatePlaylistRequest
import com.parachord.shared.api.SpUriRef
import com.parachord.shared.api.SpUrisRequest
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.bestImageUrl
import com.parachord.shared.api.auth.ReauthRequiredException
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import io.ktor.client.call.body
import io.ktor.http.isSuccess
import kotlinx.datetime.Instant

/**
 * Spotify sync provider — extracted from `app/sync/SpotifySyncProvider.kt` to
 * `shared/commonMain` in the sync extraction phase. The Android-side file
 * remains as a typealias shim for source compatibility with consumers that
 * still reference `com.parachord.android.sync.SpotifySyncProvider` and the
 * file-scoped `SyncedX` typealiases.
 *
 * Construction simplification: the prior Android version carried
 * `SettingsStore` and `OAuthManager` parameters that are no longer needed
 * after Phase 9E.1.8 (per-API auth via `AuthTokenProvider` + global
 * `OAuthRefreshPlugin`). Both are dropped.
 */
class SpotifySyncProvider(
    private val spotifyClient: SpotifyClient,
) : SyncProvider {
    companion object {
        private const val TAG = "SpotifySyncProvider"
        const val PROVIDER_ID = "spotify"
        /** This service's place in the playlist source rule's order ([PlaylistSourceRule], desktop's `playlistRules.sourceRank`). */
        const val SOURCE_RANK = 1
        /** Spotify refuses a playlist description over 300 characters. */
        const val DESCRIPTION_MAX_LENGTH = 300
        private val PLAYLIST_LINK = Regex("""^https?://open\.spotify\.com/(?:[a-z-]+/)?playlist/([A-Za-z0-9]+)""")

        /** A playlist's public link (desktop's `playlistUrl`, parachord#1707). */
        fun playlistUrlFor(externalId: String): String? =
            if (externalId.isBlank()) null else "https://open.spotify.com/playlist/$externalId"

        /** The playlist id in an open.spotify.com playlist link, or null. */
        fun playlistIdIn(url: String): String? = PLAYLIST_LINK.find(url)?.groupValues?.get(1)
        private const val BATCH_SIZE = 50
        private const val PLAYLIST_TRACK_BATCH_SIZE = 100
        private const val MAX_RETRIES = 5
    }

    override val id: String = PROVIDER_ID
    override val displayName: String = "Spotify"

    override fun nativeTrackId(track: Track): String? = track.spotifyId
    override fun playlistUrl(externalId: String): String? = playlistUrlFor(externalId)
    override fun playlistIdFromUrl(url: String): String? = playlistIdIn(url)
    override val features = ProviderFeatures(
        snapshots = SnapshotKind.Opaque,
        sourceRank = SOURCE_RANK,
        descriptionMaxLength = DESCRIPTION_MAX_LENGTH,
        supportsFollow = true,
        supportsPlaylistDelete = true,
        supportsPlaylistRename = true,
        supportsTrackReplace = true,
        trackRemoveMode = TrackRemoveMode.ByNativeId,
        canReorder = true,
    )

    private var cachedMarket: String? = null

    /** Fetch the user's country code from their Spotify profile for market-aware API calls. */
    suspend fun getMarket(): String {
        cachedMarket?.let { return it }
        val user = withRetry { spotifyClient.getCurrentUser() }
        val market = user.country ?: "US"
        cachedMarket = market
        return market
    }

    /**
     * Execute a Spotify API call with reauth-friendly error mapping.
     *
     * Phase 9E.1.8: 401-driven token refresh + retry happens transparently via
     * the global [com.parachord.shared.api.transport.OAuthRefreshPlugin] on
     * `api.spotify.com`. After two strikes the plugin throws
     * [ReauthRequiredException] which we map to a user-facing "reconnect
     * Spotify" error.
     *
     * **Regression note** (carried from the cutover): 429 (rate-limit) and 5xx
     * (exponential backoff) handling was lost when the consumer migrated to
     * the typed Ktor client surface. Next sync cycle picks up failed batches.
     * If Spotify rate-limits in practice we'll add a typed `SpHttpException`
     * mid-tier in the shared client.
     */
    private suspend fun <T> withRetry(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: ReauthRequiredException) {
            throw IllegalStateException("Spotify session expired. Reconnect Spotify in Settings.")
        }
    }

    /** Lenient ISO-8601 parse to epoch millis using kotlinx-datetime. */
    private fun parseIsoTimestamp(iso: String?): Long {
        if (iso == null) return currentTimeMillis()
        return try {
            Instant.parse(iso).toEpochMilliseconds()
        } catch (_: Exception) {
            currentTimeMillis()
        }
    }

    // ── Fetch operations ─────────────────────────────────────────

    override suspend fun fetchTracks(
        localCount: Int,
        latestExternalId: String?,
        onProgress: ((current: Int, total: Int) -> Unit)?,
    ): List<SyncedTrack>? {
        val market = getMarket()
        Log.d(TAG, "fetchTracks: market=$market, localCount=$localCount, latestExternalId=$latestExternalId")
        val probe = withRetry { spotifyClient.getLikedTracks(limit = 1, market = market) }
        val probeTrackId = probe.items.firstOrNull()?.track?.id
        Log.d(TAG, "fetchTracks probe: total=${probe.total}, firstTrackId=$probeTrackId, firstTrackName=${probe.items.firstOrNull()?.track?.name}")
        if (probe.total == localCount && probeTrackId == latestExternalId) {
            Log.d(TAG, "Tracks unchanged (count=$localCount), skipping full fetch")
            return null
        }
        Log.d(TAG, "fetchTracks: changes detected (remote=${probe.total} vs local=$localCount, latestId match=${probeTrackId == latestExternalId}), doing full fetch")

        val all = mutableListOf<SyncedTrack>()
        var offset = 0
        val total = probe.total
        var skippedNullTracks = 0
        onProgress?.invoke(0, total)

        while (offset < total) {
            val page = withRetry { spotifyClient.getLikedTracks(limit = BATCH_SIZE, offset = offset, market = market) }
            if (page.items.isEmpty()) break
            page.items.forEach { saved ->
                val track = saved.track
                if (track == null) {
                    skippedNullTracks++
                    return@forEach
                }
                val spotifyAddedAt = parseIsoTimestamp(saved.addedAt)
                // Spotify local files have null id — generate a stable synthetic ID
                val isLocalFile = track.id == null
                val trackId = track.id ?: run {
                    val key = "local:${track.name.orEmpty()}:${track.artistName}"
                    key.hashCode().toUInt().toString(16)
                }
                // Cross-provider dedup: key the collection row by ISRC when present so
                // the same recording saved on Apple Music collapses onto this row.
                val isrc = com.parachord.shared.resolver.validateIsrc(track.externalIds?.isrc)
                all.add(SyncedTrack(
                    entity = Track(
                        id = TrackIdentity.canonicalTrackId(isrc, "spotify-$trackId"),
                        title = track.name ?: "Unknown",
                        artist = track.artistName,
                        album = track.album?.name,
                        albumId = track.album?.id?.let { "spotify-$it" },
                        duration = track.durationMs,
                        artworkUrl = track.album?.images?.bestImageUrl(),
                        spotifyUri = if (!isLocalFile) "spotify:track:$trackId" else null,
                        spotifyId = track.id,
                        isrc = isrc,
                        resolver = if (!isLocalFile) "spotify" else "localfiles",
                        sourceType = "synced",
                        addedAt = spotifyAddedAt,
                    ),
                    spotifyId = trackId,
                    addedAt = spotifyAddedAt,
                ))
            }
            offset += BATCH_SIZE
            onProgress?.invoke(all.size, total)
        }

        Log.d(TAG, "fetchTracks complete: fetched=${all.size}/$total, skippedNull=$skippedNullTracks")
        // Final progress with actual count (some tracks are null/unavailable in market)
        onProgress?.invoke(all.size, all.size)
        return all
    }

    override suspend fun fetchAlbums(
        localCount: Int,
        latestExternalId: String?,
        onProgress: ((current: Int, total: Int) -> Unit)?,
    ): List<SyncedAlbum>? {
        val market = getMarket()
        val probe = withRetry { spotifyClient.getSavedAlbums(limit = 1, market = market) }
        if (probe.total == localCount && probe.items.firstOrNull()?.album?.id == latestExternalId) {
            return null
        }

        val all = mutableListOf<SyncedAlbum>()
        var offset = 0
        val total = probe.total

        while (offset < total) {
            val page = withRetry { spotifyClient.getSavedAlbums(limit = BATCH_SIZE, offset = offset, market = market) }
            if (page.items.isEmpty()) break
            page.items.forEach { saved ->
                val album = saved.album ?: return@forEach
                val albumId = album.id ?: return@forEach
                val spotifyAddedAt = parseIsoTimestamp(saved.addedAt)
                all.add(SyncedAlbum(
                    entity = Album(
                        id = "spotify-$albumId",
                        title = album.name ?: "Unknown Album",
                        artist = album.artistName,
                        artworkUrl = album.images.bestImageUrl(),
                        year = album.year,
                        trackCount = album.totalTracks,
                        spotifyId = albumId,
                        addedAt = spotifyAddedAt,
                    ),
                    spotifyId = albumId,
                    addedAt = spotifyAddedAt,
                ))
            }
            offset += BATCH_SIZE
            onProgress?.invoke(all.size, total)
        }

        if (all.size < total) {
            Log.w(TAG, "Album pagination incomplete: fetched ${all.size}/$total albums")
        }

        return all
    }

    override suspend fun fetchArtists(
        localCount: Int,
        onProgress: ((current: Int, total: Int) -> Unit)?,
    ): List<SyncedArtist>? {
        val all = mutableListOf<SyncedArtist>()
        var after: String? = null
        var total = 0

        do {
            val response = withRetry { spotifyClient.getFollowedArtists(after = after) }
            total = response.artists.total
            response.artists.items.forEach { artist ->
                val artistId = artist.id ?: return@forEach
                all.add(SyncedArtist(
                    entity = Artist(
                        id = "spotify-$artistId",
                        name = artist.name ?: "Unknown Artist",
                        imageUrl = artist.images.bestImageUrl(),
                        spotifyId = artistId,
                        genres = artist.genres.joinToString(","),
                        // Spotify gives no follow date: the sync time, as desktop
                        // (sync-providers/spotify.js). 0 dated the artist 1970.
                        addedAt = currentTimeMillis(),
                    ),
                    spotifyId = artistId,
                ))
            }
            after = response.artists.cursors?.after
            onProgress?.invoke(all.size, total)
        } while (after != null)

        if (all.size == localCount) return null
        return all
    }

    override suspend fun fetchPlaylists(
        onProgress: ((current: Int, total: Int) -> Unit)?,
    ): List<SyncedPlaylist> {
        val currentUser = withRetry { spotifyClient.getCurrentUser() }
        val all = mutableListOf<SyncedPlaylist>()
        val seen = mutableSetOf<String>()
        var offset = 0

        val probe = withRetry { spotifyClient.getUserPlaylists(limit = 1) }
        val total = probe.total

        while (offset < total) {
            val page = withRetry { spotifyClient.getUserPlaylists(limit = BATCH_SIZE, offset = offset) }
            if (page.items.isEmpty()) break
            page.items.forEach { playlist ->
                val playlistId = playlist.id ?: return@forEach
                if (seen.add(playlistId)) {
                    val owned = playlist.owner?.id == currentUser.id
                    // Writable = you can edit the tracklist: owned OR collaborative.
                    // A read-only followed playlist is writable=false → never a
                    // push/mirror candidate (#269).
                    val writable = owned || playlist.collaborative
                    all.add(SyncedPlaylist(
                        entity = Playlist(
                            id = "spotify-$playlistId",
                            name = playlist.name ?: "Untitled Playlist",
                            description = playlist.description,
                            artworkUrl = playlist.images.bestImageUrl(),
                            trackCount = playlist.tracks?.total ?: 0,
                            spotifyId = playlistId,
                            snapshotId = playlist.snapshotId,
                            ownerName = playlist.owner?.displayName,
                            writable = writable,
                        ),
                        spotifyId = playlistId,
                        snapshotId = playlist.snapshotId,
                        trackCount = playlist.tracks?.total ?: 0,
                        isOwned = owned,
                        writable = writable,
                    ))
                }
            }
            offset += BATCH_SIZE
            onProgress?.invoke(all.size, total)
        }

        return all
    }

    override suspend fun fetchPlaylistTracks(
        externalPlaylistId: String,
    ): List<PlaylistTrack> {
        val all = mutableListOf<PlaylistTrack>()
        var offset = 0
        val localPlaylistId = "spotify-$externalPlaylistId"

        val market = getMarket()
        val probe = withRetry { spotifyClient.getPlaylistTracks(externalPlaylistId, limit = 1, market = market) }
        val total = probe.total

        while (offset < total) {
            val page = withRetry {
                spotifyClient.getPlaylistTracks(externalPlaylistId, limit = PLAYLIST_TRACK_BATCH_SIZE, offset = offset, market = market)
            }
            if (page.items.isEmpty()) break
            page.items.forEach { item ->
                val track = item.track ?: return@forEach
                all.add(PlaylistTrack(
                    playlistId = localPlaylistId,
                    position = all.size,
                    trackTitle = track.name ?: "Unknown",
                    trackArtist = track.artistName,
                    trackAlbum = track.album?.name,
                    trackDuration = track.durationMs,
                    trackArtworkUrl = track.album?.images?.bestImageUrl(),
                    trackResolver = "spotify",
                    trackSpotifyUri = track.id?.let { "spotify:track:$it" },
                    trackSpotifyId = track.id,
                    // Capture ISRC (free — it's already in the full track object)
                    // so cross-provider hydration can resolve a recording MBID via
                    // MusicBrainz /isrc/ when the LB mapper is down. Transient.
                    trackIsrc = com.parachord.shared.resolver.validateIsrc(track.externalIds?.isrc),
                    addedAt = parseIsoTimestamp(item.addedAt),
                ))
            }
            offset += PLAYLIST_TRACK_BATCH_SIZE
        }

        return all
    }

    override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? {
        return try {
            val playlist = withRetry {
                spotifyClient.getPlaylist(externalPlaylistId, fields = "snapshot_id")
            }
            playlist.snapshotId
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get snapshot for $externalPlaylistId", e)
            null
        }
    }

    /**
     * Targeted existence probe for the dead-mirror reconcile. Spotify otherwise
     * inherits [SyncProvider.remotePlaylistExists]'s `= true` default, so a
     * deleted Spotify mirror is never detected gone. [SpotifyClient.playlistExists]
     * carries the conservative contract: ONLY a definitive 404 returns `false`;
     * a 429 / auth / transport error (or an active rate-limit cooldown) returns
     * `true`, so a wrongly-cleared link can't recreate a still-live remote.
     */
    override suspend fun remotePlaylistExists(externalPlaylistId: String): Boolean =
        spotifyClient.playlistExists(externalPlaylistId)

    // ── Write operations ─────────────────────────────────────────

    override suspend fun saveTracks(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.saveTracks(SpIdsRequest(batch)) }
        }
    }

    override suspend fun removeTracks(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.removeTracks(SpIdsRequest(batch)) }
        }
    }

    override suspend fun saveAlbums(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.saveAlbums(SpIdsRequest(batch)) }
        }
    }

    override suspend fun removeAlbums(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.removeAlbums(SpIdsRequest(batch)) }
        }
    }

    override suspend fun followArtists(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.followArtists(body = SpIdsRequest(batch)) }
        }
    }

    override suspend fun unfollowArtists(externalIds: List<String>) {
        externalIds.chunked(BATCH_SIZE).forEach { batch ->
            withRetry { spotifyClient.unfollowArtists(body = SpIdsRequest(batch)) }
        }
    }

    override suspend fun createPlaylist(name: String, description: String?): RemoteCreated {
        val user = withRetry { spotifyClient.getCurrentUser() }
        val created = withRetry {
            spotifyClient.createPlaylist(user.id, SpCreatePlaylistRequest(name, description))
        }
        val externalId = created.id
            ?: throw IllegalStateException("Spotify create returned null id")
        return RemoteCreated(
            externalId = externalId,
            snapshotId = created.snapshotId,
        )
    }

    override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? {
        if (externalTrackIds.isEmpty()) {
            withRetry { spotifyClient.replacePlaylistTracks(externalPlaylistId, SpUrisRequest(emptyList())) }
            return null
        }

        val chunks = externalTrackIds.chunked(PLAYLIST_TRACK_BATCH_SIZE)
        var snapshotId: String? = null

        chunks.forEachIndexed { index, chunk ->
            val response = if (index == 0) {
                withRetry { spotifyClient.replacePlaylistTracks(externalPlaylistId, SpUrisRequest(chunk)) }
            } else {
                withRetry { spotifyClient.addPlaylistTracks(externalPlaylistId, SpUrisRequest(chunk)) }
            }
            if (response.status.isSuccess()) {
                snapshotId = response.body<SpSnapshotResponse>().snapshotId
            }
        }

        return snapshotId
    }

    /**
     * Append non-destructively: POST EVERY chunk (never the PUT replace, which
     * would wipe). Mirrors the chunking shape of [replacePlaylistTracks] but
     * uses `addPlaylistTracks` (POST) for chunk 0 too. Returns the last
     * successful chunk's snapshot id. Empty list → no API call, return null.
     */
    /** Spotify keys its remote tracklist on the track URI (`spotify:track:<id>`). */
    override fun nativeIdOf(track: PlaylistTrack): String? = track.trackSpotifyUri

    override suspend fun addPlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? {
        if (externalTrackIds.isEmpty()) return null

        var snapshotId: String? = null
        externalTrackIds.chunked(PLAYLIST_TRACK_BATCH_SIZE).forEach { chunk ->
            val response = withRetry { spotifyClient.addPlaylistTracks(externalPlaylistId, SpUrisRequest(chunk)) }
            if (response.status.isSuccess()) {
                snapshotId = response.body<SpSnapshotResponse>().snapshotId
            }
        }
        return snapshotId
    }

    /**
     * Targeted removal by track URI (Spotify caps DELETE at 100 URIs/req, so we
     * chunk by [PLAYLIST_TRACK_BATCH_SIZE] like the add path). Only called for
     * [TrackRemoveMode.ByNativeId]. Returns the last successful chunk's snapshot.
     */
    override suspend fun removePlaylistTracksByNativeId(
        externalPlaylistId: String,
        externalTrackIds: List<String>,
    ): String? {
        if (externalTrackIds.isEmpty()) return null

        var snapshotId: String? = null
        externalTrackIds.chunked(PLAYLIST_TRACK_BATCH_SIZE).forEach { chunk ->
            val response = withRetry {
                spotifyClient.removePlaylistTracks(
                    externalPlaylistId,
                    SpTracksUriRefRequest(chunk.map { SpUriRef(it) }),
                )
            }
            if (response.status.isSuccess()) {
                snapshotId = response.body<SpSnapshotResponse>().snapshotId
            }
        }
        return snapshotId
    }

    override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {
        withRetry {
            spotifyClient.updatePlaylistDetails(externalPlaylistId, SpUpdatePlaylistRequest(name, description))
        }
    }

    override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult {
        return try {
            withRetry { spotifyClient.unfollowPlaylist(externalPlaylistId) }
            DeleteResult.Success
        } catch (e: Exception) {
            DeleteResult.Failed(e)
        }
    }

    /**
     * Catalog-search-based ID hydration (un-defers Decision D1).
     *
     * Builds a field-qualified Spotify search query (`track:"…" artist:"…"
     * album:"…"`) — the field qualifiers dramatically improve match
     * precision over a plain term search. Filters to playable tracks
     * (`isPlayable != false`) so users don't end up with greyed-out
     * Spotify rows. Confidence-gated against
     * [com.parachord.shared.resolver.MIN_CONFIDENCE_THRESHOLD] using
     * [com.parachord.shared.resolver.scoreConfidence] — under the floor
     * we return null and the caller skips the track rather than pushing a
     * wrong-song mirror.
     */
    override suspend fun searchForTrackId(title: String, artist: String, album: String?, isrc: String?): String? {
        val q = buildString {
            append("track:\""); append(title); append('"')
            append(" artist:\""); append(artist); append('"')
            if (!album.isNullOrBlank()) {
                append(" album:\""); append(album); append('"')
            }
        }
        return try {
            val response = withRetry {
                spotifyClient.search(query = q, type = "track", limit = 5, throwOnServerError = true)
            }
            val items = response.tracks?.items.orEmpty()
            val candidate = items.firstOrNull { it.isPlayable != false } ?: return null
            val candidateId = candidate.id ?: return null
            val confidence = com.parachord.shared.resolver.scoreConfidence(
                targetTitle = title,
                targetArtist = artist,
                matchedTitle = candidate.name,
                matchedArtist = candidate.artistName,
            )
            if (confidence < com.parachord.shared.resolver.ResolverScoring.MIN_CONFIDENCE_THRESHOLD) {
                Log.d(TAG, "searchForTrackId: low-confidence match for '$title' by " +
                    "'$artist' (got '${candidate.name}' by '${candidate.artistName}', " +
                    "conf=$confidence) — skipping")
                return null
            }
            "spotify:track:$candidateId"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Spotify didn't answer (rate-limit cooldown, 5xx, network, expired
            // session). That is not "this track isn't on Spotify": report it as
            // unreachable so the hydration cache doesn't park the track in the
            // 7→30-day miss cooldown.
            Log.w(TAG, "searchForTrackId: Spotify unreachable for '$title' by '$artist': ${e.message}")
            throw TrackIdLookupUnreachableException("Spotify search failed: ${e.message}")
        }
    }
}
