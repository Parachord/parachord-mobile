package com.parachord.android.ui.screens.album

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.AlbumEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.metadata.AlbumDetail
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.metadata.TrackSearchResult
import com.parachord.android.playback.PlaybackController
import com.parachord.android.resolver.ResolvedSource
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.metadata.trackAlbumArtist
import com.parachord.shared.playback.CatalogQueues
import com.parachord.android.data.repository.saveAlbumOrSayAlreadySaved
import com.parachord.shared.library.CollectionRepository
import com.parachord.shared.library.withLocalAlbumFallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
class AlbumViewModel constructor(
    savedStateHandle: SavedStateHandle,
    private val metadataService: MetadataService,
    private val resolverManager: ResolverManager,
    private val resolverScoring: ResolverScoring,
    private val playbackController: PlaybackController,
    private val libraryRepository: com.parachord.android.data.repository.LibraryRepository,
    private val playbackStateHolder: com.parachord.android.playback.PlaybackStateHolder,
    private val trackResolverCache: TrackResolverCache,
    private val imageEnrichmentService: com.parachord.android.data.metadata.ImageEnrichmentService,
    private val collectionRepository: CollectionRepository,
) : ViewModel() {

    companion object {
        private const val TAG = "AlbumViewModel"
    }

    /** Title of the currently playing track (for highlight). */
    val nowPlayingTitle: StateFlow<String?> = playbackStateHolder.state
        .map { it.currentTrack?.title }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Navigation already decodes URI path segments — do not double-decode
    private val albumTitle: String = savedStateHandle.get<String>("albumTitle") ?: ""
    private val artistName: String = savedStateHandle.get<String>("artistName") ?: ""

    private val _albumDetail = MutableStateFlow<AlbumDetail?>(null)
    val albumDetail: StateFlow<AlbumDetail?> = _albumDetail.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isResolving = MutableStateFlow(false)
    val isResolving: StateFlow<Boolean> = _isResolving.asStateFlow()

    /** Cached resolved sources for tracks, keyed by "title|artist" */
    private val _trackSources = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    /**
     * Resolver badge names for UI display — sorted by user priority.
     * Uses shared cache (already sorted) merged with local album-specific results.
     */
    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers
    val trackResolverConfidences: StateFlow<Map<String, Map<String, Float>>> = trackResolverCache.trackResolverConfidences

    /** Whether this album is saved in the user's collection. */
    val isAlbumInCollection: StateFlow<Boolean> = libraryRepository.isAlbumInCollection(albumTitle, artistName)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    init {
        if (albumTitle.isNotBlank()) {
            loadAlbum()
        }
    }

    private fun loadAlbum() {
        // The cover the user just tapped, already in Coil's cache, shows the
        // header at once. Set before any provider can answer, so it stays.
        com.parachord.android.ui.components.ShownAlbumCovers.get(artistName, albumTitle)?.let {
            _albumDetail.value = AlbumDetail(title = albumTitle, artist = artistName, artworkUrl = it)
        }
        // Check local DB for cached artwork (available instantly from collection)
        viewModelScope.launch {
            val cachedArtwork = libraryRepository.getAlbumByTitleAndArtist(albumTitle, artistName)
                ?.artworkUrl
            if (cachedArtwork != null && _albumDetail.value == null) {
                // Pre-populate artwork so the header shows immediately
                _albumDetail.value = AlbumDetail(
                    title = albumTitle,
                    artist = artistName,
                    artworkUrl = cachedArtwork,
                )
            }
        }

        // Progressive load: each provider emits as it completes. When the
        // providers can't supply a track list (MusicBrainz down or slow), a
        // plugin catalog's list fills in, labelled with its source (#424).
        viewModelScope.launch {
            _isLoading.value = true
            try {
                // With the album's files on the phone, the page opens from them
                // and only a provider answer for this same album replaces them
                // (#713); with none, the providers' answers as before. The files
                // are looked up beside the providers, never ahead of them.
                val answers = metadataService.getAlbumTracksWithCatalogFallback(albumTitle, artistName)
                withLocalAlbumFallback(answers, albumTitle) {
                    collectionRepository.albumPageFiles(albumTitle, artistName)
                }.collect { detail ->
                    // Keep the cover already on screen: a provider's cover only
                    // fills an empty one. Swapping it for another URL of the same
                    // album (the library's art, then MusicBrainz's, then whichever
                    // provider answer has more tracks) blanked and faded the
                    // header back in mid-load (desktop parachord#1146). A cover
                    // that fails to load is replaced by AlbumArtCard's own retry.
                    val current = _albumDetail.value
                    val enriched = if (current?.artworkUrl != null) {
                        detail.copy(artworkUrl = current.artworkUrl)
                    } else {
                        detail
                    }
                    _albumDetail.value = enriched
                }
                // Every provider has answered. The cover search below can take
                // a while and mustn't keep the page in its loading state.
                _isLoading.value = false

                // Final fallback: if every metadata provider missed art
                // for this album (e.g. obscure singles like one-off
                // bandcamp drops that aren't in MB / Last.fm / Spotify's
                // album catalogs), fall through to the track-level
                // search inside `lookupAlbumArt`. That catches it via
                // Spotify's permissive `track.search` endpoint, which
                // returns the parent album's `images[]` even when
                // `album.search` came up empty — the same path Now
                // Playing's `enrichTrackArt` uses to pull art for these
                // tracks during playback.
                val current = _albumDetail.value
                if (current != null && current.artworkUrl == null) {
                    val fallback = imageEnrichmentService.lookupAlbumArt(albumTitle, artistName)
                    if (fallback != null) {
                        _albumDetail.value = current.copy(artworkUrl = fallback)
                    }
                }
            } catch (_: Exception) {
                // partial results still shown
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Resolves one row while it's on screen (#181); see ResolveWhileVisible. A row
     * keeps its key when the catalog's list is replaced by MusicBrainz's matching
     * one (#486), so it isn't searched again, and the shared cache dedups the rest.
     */
    fun resolveVisible(track: TrackSearchResult): Job = viewModelScope.launch {
        val key = trackKey(track.title, track.artist)
        if (_trackSources.value.containsKey(key)) return@launch
        try {
            // The shared cache: its sources, a retry of resolvers that
            // couldn't answer, or a fresh resolve (#566).
            val sources = trackResolverCache.resolveTrackForRow(
                track.title, track.artist, spotifyId = track.spotifyId, album = track.album,
            )
            if (sources.isNotEmpty()) {
                _trackSources.value = _trackSources.value + (key to sources)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { /* skip */ }
    }

    fun playTrack(index: Int) {
        val detail = _albumDetail.value ?: return
        val tracks = detail.tracks
        if (index !in tracks.indices) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                // 1. Resolve and play the clicked track immediately
                val track = tracks[index]
                val query = "${track.artist} - ${track.title}"
                Log.d(TAG, "Playing track: '$query' (spotifyId=${track.spotifyId})")

                val key = "${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"
                val sources = _trackSources.value[key]
                    ?: resolverManager.resolveWithHints(
                        query = query,
                        spotifyId = track.spotifyId,
                        targetTitle = track.title,
                        targetArtist = track.artist,
                        album = track.album,
                    )
                Log.d(TAG, "Resolved ${sources.size} sources: ${sources.map { "${it.resolver}(${it.confidence})" }}")

                val best = resolverScoring.selectBest(sources)
                if (best == null) {
                    Log.w(TAG, "No playable source found for '$query'")
                    return@launch
                }
                Log.d(TAG, "Selected: ${best.resolver} uri=${best.spotifyUri}")

                val entity = track.toTrackEntity(detail, best)
                playbackController.playTrack(entity)
                _isResolving.value = false

                // 2. Resolve remaining tracks in background and add to queue
                val remaining = tracks.subList(index + 1, tracks.size)
                if (remaining.isNotEmpty()) {
                    val entities = remaining.mapNotNull { t ->
                        val q = "${t.artist} - ${t.title}"
                        val k = "${t.title.lowercase().trim()}|${t.artist.lowercase().trim()}"
                        val s = _trackSources.value[k]
                            ?: resolverManager.resolveWithHints(
                                query = q, spotifyId = t.spotifyId,
                                targetTitle = t.title, targetArtist = t.artist, album = t.album,
                            )
                        val b = resolverScoring.selectBest(s) ?: return@mapNotNull null
                        t.toTrackEntity(detail, b)
                    }
                    if (entities.isNotEmpty()) {
                        playbackController.addToQueue(entities)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Playback failed", e)
                _isResolving.value = false
            }
        }
    }

    /** Get all playlists for the playlist picker. */
    val playlists: StateFlow<List<com.parachord.android.data.db.entity.PlaylistEntity>> =
        libraryRepository.getAllPlaylists()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Build a resolved TrackEntity from a track at [index] for context menu actions.
     * Uses cached sources if available.
     */
    /**
     * Build a TrackEntity from a track at [index] for context menu actions.
     * Uses cached sources if available. Not suspend — uses synchronous source cache only.
     */
    fun resolvedTrackEntity(index: Int): TrackEntity? {
        val detail = _albumDetail.value ?: return null
        val track = detail.tracks.getOrNull(index) ?: return null
        val key = "${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"
        val sources = _trackSources.value[key]
        // Build entity without waiting for resolution — best effort from cache
        val best = sources?.firstOrNull()
        return TrackEntity(
            id = "album-${track.title.hashCode()}-${track.artist.hashCode()}",
            title = track.title,
            artist = track.artist,
            album = detail.title,
            albumArtist = trackAlbumArtist(track.artist, detail.artist),
            duration = track.duration,
            artworkUrl = track.artworkUrl ?: detail.artworkUrl,
            sourceType = best?.sourceType,
            sourceUrl = best?.url,
            resolver = best?.resolver,
            spotifyUri = best?.spotifyUri,
            spotifyId = best?.spotifyId,
            soundcloudId = best?.soundcloudId,
            appleMusicId = best?.appleMusicId,
        )
    }

    fun playNext(track: TrackEntity) {
        playbackController.insertNext(listOf(track))
    }

    fun addToQueue(track: TrackEntity) {
        playbackController.addToQueue(listOf(track))
    }

    fun addToPlaylist(playlist: com.parachord.android.data.db.entity.PlaylistEntity, track: TrackEntity) {
        viewModelScope.launch {
            libraryRepository.addTracksToPlaylist(playlist.id, listOf(track))
        }
    }

    fun addToCollection(track: TrackEntity) {
        viewModelScope.launch {
            libraryRepository.addToCollection(track)
        }
    }

    fun addAlbumToCollection() {
        val detail = _albumDetail.value ?: return
        viewModelScope.launch {
            val album = AlbumEntity(
                id = "album-${detail.title.hashCode()}-${detail.artist.hashCode()}",
                title = detail.title,
                artist = detail.artist,
                artworkUrl = detail.artworkUrl,
                year = detail.year,
                trackCount = detail.tracks.size,
                releaseGroupMbid = detail.releaseGroupMbid,
            )
            libraryRepository.saveAlbumOrSayAlreadySaved(album, playbackController)
        }
    }

    fun removeAlbumFromCollection() {
        val detail = _albumDetail.value ?: return
        viewModelScope.launch {
            // Every saved copy goes ("X - EP" with "X"), sync-aware (#261), and
            // its files' album is hidden, so it doesn't come straight back as a
            // local card (#713, as the Collection's own Remove).
            collectionRepository.removeAlbumNamed(detail.title, detail.artist)
        }
    }

    fun playAll() {
        val detail = _albumDetail.value ?: return
        val tracks = detail.tracks
        if (tracks.isEmpty()) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                val entities = resolveAllTracks(detail)
                if (entities.isNotEmpty()) {
                    val context = CatalogQueues.albumContext(detail.title, detail.artist)
                    playbackController.playQueue(entities, startIndex = com.parachord.shared.playback.PLAY_ALL_START, context = context)
                }
            } catch (_: Exception) {
                // resolution failed
            } finally {
                _isResolving.value = false
            }
        }
    }

    /** Add all album tracks to the queue without interrupting playback. */
    fun queueAll() {
        val detail = _albumDetail.value ?: return
        val tracks = detail.tracks
        if (tracks.isEmpty()) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                val entities = resolveAllTracks(detail)
                if (entities.isNotEmpty()) {
                    playbackController.addToQueue(entities)
                }
            } catch (_: Exception) {
                // resolution failed
            } finally {
                _isResolving.value = false
            }
        }
    }

    private suspend fun resolveAllTracks(detail: AlbumDetail): List<TrackEntity> =
        detail.tracks.mapNotNull { track ->
            val query = "${track.artist} - ${track.title}"
            val key = "${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"
            val sources = _trackSources.value[key]
                ?: resolverManager.resolveWithHints(
                    query = query,
                    spotifyId = track.spotifyId,
                    targetTitle = track.title,
                    targetArtist = track.artist,
                    album = track.album,
                )
            val best = resolverScoring.selectBest(sources) ?: return@mapNotNull null
            track.toTrackEntity(detail, best)
        }
}

private fun TrackSearchResult.toTrackEntity(
    album: AlbumDetail,
    source: ResolvedSource,
) = TrackEntity(
    id = "resolved-${title.hashCode()}-${artist.hashCode()}-${album.title.hashCode()}",
    title = title,
    artist = artist,
    album = album.title,
    albumArtist = trackAlbumArtist(artist, album.artist),
    duration = duration,
    artworkUrl = artworkUrl ?: album.artworkUrl,
    sourceType = source.sourceType,
    sourceUrl = source.url,
    resolver = source.resolver,
    spotifyUri = source.spotifyUri,
    soundcloudId = source.soundcloudId,
    appleMusicId = source.appleMusicId,
)
