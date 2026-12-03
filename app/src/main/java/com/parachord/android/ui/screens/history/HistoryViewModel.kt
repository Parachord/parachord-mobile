package com.parachord.android.ui.screens.history

import com.parachord.android.data.repository.saveAlbumOrSayAlreadySaved
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.AlbumEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.metadata.MetadataService
import com.parachord.shared.model.HistoryAlbum
import com.parachord.shared.model.HistoryArtist
import com.parachord.android.data.repository.HistoryRepository
import com.parachord.shared.model.HistoryTrack
import com.parachord.shared.model.RecentTrack
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.shared.model.Resource
import com.parachord.android.playback.PlaybackContext
import com.parachord.android.playback.PlaybackController
import com.parachord.android.resolver.ResolvedSource
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.deeplink.HistoryLinkTab
import com.parachord.shared.deeplink.parseHistoryLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
/**
 * ViewModel for the History screen.
 * Manages top tracks, albums, artists, and recent listening history.
 * Supports track resolution and playback via the resolver pipeline.
 */
class HistoryViewModel constructor(
    savedStateHandle: SavedStateHandle,
    private val historyRepository: HistoryRepository,
    private val resolverManager: ResolverManager,
    private val resolverScoring: ResolverScoring,
    private val playbackController: PlaybackController,
    private val trackResolverCache: TrackResolverCache,
    private val catalogQueues: com.parachord.shared.playback.CatalogQueues,
    private val metadataService: MetadataService,
    private val libraryRepository: LibraryRepository,
    private val topLists: com.parachord.shared.repository.TopListsCache,
) : ViewModel() {

    companion object {
        private const val TAG = "HistoryViewModel"
    }

    /** A deep link's tab and period (#470); null fields leave the defaults. */
    private val link = parseHistoryLink(savedStateHandle["tab"], savedStateHandle["period"])

    /** Pager page to open on: Top Songs, Top Albums, Top Artists, Recently Played. */
    val initialPage: Int = when (link.tab) {
        HistoryLinkTab.TOP_ALBUMS -> 1
        HistoryLinkTab.TOP_ARTISTS -> 2
        HistoryLinkTab.RECENT -> 3
        HistoryLinkTab.TOP_TRACKS, null -> 0
    }

    // Period filter for top charts
    val selectedPeriod = MutableStateFlow(link.period ?: com.parachord.shared.format.DEFAULT_HISTORY_PERIOD)

    // Top charts data
    private val _topTracks = MutableStateFlow<Resource<List<HistoryTrack>>>(Resource.Loading)
    val topTracks: StateFlow<Resource<List<HistoryTrack>>> = _topTracks

    private val _topAlbums = MutableStateFlow<Resource<List<HistoryAlbum>>>(Resource.Loading)
    val topAlbums: StateFlow<Resource<List<HistoryAlbum>>> = _topAlbums

    private val _topArtists = MutableStateFlow<Resource<List<HistoryArtist>>>(Resource.Loading)
    val topArtists: StateFlow<Resource<List<HistoryArtist>>> = _topArtists

    // Recent tracks
    private val _recentTracks = MutableStateFlow<Resource<List<RecentTrack>>>(Resource.Loading)

    // Recent tracks sort and search
    val recentSort = MutableStateFlow("recent")
    val recentSearch = MutableStateFlow("")

    // Resolving state
    private val _isResolving = MutableStateFlow(false)
    val isResolving: StateFlow<Boolean> = _isResolving

    /** Cached resolved sources for tracks, keyed by "title|artist" */
    private val _trackSources = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    /** Resolver badge names for UI display from shared cache */
    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers
    val trackResolverConfidences: StateFlow<Map<String, Map<String, Float>>> = trackResolverCache.trackResolverConfidences
    /** Resolved-source art per track key, for rows whose payload had none (#188 / #190). */
    val trackArtwork: StateFlow<Map<String, String>> = trackResolverCache.trackArtwork

    /** Filtered and sorted recent tracks. */
    val filteredRecentTracks: StateFlow<Resource<List<RecentTrack>>> = combine(
        _recentTracks,
        recentSort,
        recentSearch,
    ) { resource, sort, search ->
        when (resource) {
            is Resource.Success -> {
                var tracks = resource.data

                // Filter by search query
                if (search.isNotBlank()) {
                    val query = search.lowercase()
                    tracks = tracks.filter {
                        it.title.lowercase().contains(query) ||
                            it.artist.lowercase().contains(query) ||
                            (it.album?.lowercase()?.contains(query) == true)
                    }
                }

                // Sort
                tracks = when (sort) {
                    "artist" -> tracks.sortedBy { it.artist.lowercase() }
                    "title" -> tracks.sortedBy { it.title.lowercase() }
                    else -> tracks // "recent" — already sorted by timestamp
                }

                Resource.Success(tracks)
            }
            else -> resource
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Resource.Loading)

    init {
        loadTopCharts()
        loadRecentTracks()
    }

    fun setPeriod(period: String) {
        selectedPeriod.value = period
        loadTopCharts()
    }

    fun setRecentSort(sort: String) {
        recentSort.value = sort
    }

    fun setRecentSearch(query: String) {
        recentSearch.value = query
    }

    fun refreshRecentTracks() {
        loadRecentTracks()
    }

    /**
     * Resolve and play a top track at the given index.
     * Queues remaining tracks in the list after the clicked one.
     */
    fun playTopTrack(index: Int) {
        val resource = _topTracks.value
        if (resource !is Resource.Success) return
        val tracks = resource.data
        if (index !in tracks.indices) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                val track = tracks[index]
                val query = "${track.artist} - ${track.title}"
                Log.d(TAG, "Playing top track: '$query'")

                val entity = resolveTrack(track.title, track.artist, track.artworkUrl, track.album)
                if (entity == null) {
                    Log.w(TAG, "No playable source for '$query'")
                    return@launch
                }

                playbackController.playTrack(entity)
                _isResolving.value = false

                // Queue remaining tracks in background
                val remaining = tracks.subList(index + 1, tracks.size)
                if (remaining.isNotEmpty()) {
                    val entities = remaining.mapNotNull { t ->
                        resolveTrack(t.title, t.artist, t.artworkUrl, t.album)
                    }
                    if (entities.isNotEmpty()) {
                        val context = PlaybackContext(type = "history", name = "Top Songs")
                        playbackController.addToQueue(entities)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Playback failed", e)
            } finally {
                _isResolving.value = false
            }
        }
    }

    /**
     * Resolve and play a recent track at the given index.
     * Queues remaining tracks in the filtered list after the clicked one.
     */
    fun playRecentTrack(index: Int) {
        val resource = filteredRecentTracks.value
        if (resource !is Resource.Success) return
        val tracks = resource.data
        if (index !in tracks.indices) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                val track = tracks[index]
                val query = "${track.artist} - ${track.title}"
                Log.d(TAG, "Playing recent track: '$query'")

                val entity = resolveTrack(track.title, track.artist, track.artworkUrl, track.album)
                if (entity == null) {
                    Log.w(TAG, "No playable source for '$query'")
                    return@launch
                }

                playbackController.playTrack(entity)
                _isResolving.value = false

                // Queue remaining tracks in background
                val remaining = tracks.subList(index + 1, tracks.size)
                if (remaining.isNotEmpty()) {
                    val entities = remaining.mapNotNull { t ->
                        resolveTrack(t.title, t.artist, t.artworkUrl, t.album)
                    }
                    if (entities.isNotEmpty()) {
                        val context = PlaybackContext(type = "history", name = "Recently Played")
                        playbackController.addToQueue(entities)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Playback failed", e)
            } finally {
                _isResolving.value = false
            }
        }
    }

    /**
     * Resolve a track through the resolver pipeline and return a playable TrackEntity.
     */
    private suspend fun resolveTrack(
        title: String,
        artist: String,
        artworkUrl: String?,
        album: String? = null,
    ): TrackEntity? {
        val key = trackKey(title, artist)
        val sources = _trackSources.value[key]
            ?: resolverManager.resolveWithHints(
                query = "$artist - $title", targetTitle = title, targetArtist = artist, album = album,
            )
        val best = resolverScoring.selectBest(sources) ?: return null

        return TrackEntity(
            id = "history-${title.hashCode()}-${artist.hashCode()}",
            title = title,
            artist = artist,
            album = album,
            artworkUrl = artworkUrl,
            sourceType = best.sourceType,
            sourceUrl = best.url,
            resolver = best.resolver,
            spotifyUri = best.spotifyUri,
            soundcloudId = best.soundcloudId,
            appleMusicId = best.appleMusicId,
        )
    }

    /**
     * Resolves one row (a top track or a recent track) while it's on screen
     * (#181); see ResolveWhileVisible. The shared cache answers from memory when
     * it can, retries resolvers that couldn't answer, or resolves afresh (#566).
     */
    fun resolveVisible(title: String, artist: String, album: String? = null): Job = viewModelScope.launch {
        val key = trackKey(title, artist)
        if (_trackSources.value.containsKey(key)) return@launch
        try {
            val sources = trackResolverCache.resolveTrackForRow(title, artist, album = album)
            if (sources.isNotEmpty()) {
                _trackSources.value = _trackSources.value + (key to sources)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { /* skip */ }
    }

    private fun loadTopCharts() {
        val period = selectedPeriod.value

        viewModelScope.launch {
            topLists.tracks(com.parachord.shared.repository.TopListsCache.ownKey(period)) { historyRepository.getTopTracks(period) }.collect {
                _topTracks.value = it
            }
        }
        viewModelScope.launch {
            topLists.albums(com.parachord.shared.repository.TopListsCache.ownKey(period)) { historyRepository.getTopAlbums(period) }.collect { _topAlbums.value = it }
        }
        viewModelScope.launch {
            topLists.artists(com.parachord.shared.repository.TopListsCache.ownKey(period)) { historyRepository.getTopArtists(period) }.collect { _topArtists.value = it }
        }
    }

    private fun loadRecentTracks() {
        viewModelScope.launch {
            historyRepository.getRecentTracks().collect {
                _recentTracks.value = it
            }
        }
    }

    // ── Artist actions ─────────────────────────────────────────────

    /** Album and top-songs queues, shared with iOS (#588). */

    fun playArtistTopSongs(artistName: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.artistPlay(artistName) ?: run {
                    // Nothing by them anywhere: say so, instead of a tap that does nothing.
                    playbackController.showNotice(
                        com.parachord.android.playback.PlaybackNotice(
                            com.parachord.shared.recommendations.RecommendationCopy.artistNoTracks(artistName),
                        ),
                    )
                    return@launch
                }
                playbackController.playQueue(queue.tracks, startIndex = 0, context = queue.context)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("HistoryVM", "Failed to play top songs for '$artistName'", e)
            }
        }
    }

    fun queueArtistTopSongs(artistName: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.artistPlay(artistName) ?: run {
                    // Nothing by them anywhere: say so, instead of a tap that does nothing.
                    playbackController.showNotice(
                        com.parachord.android.playback.PlaybackNotice(
                            com.parachord.shared.recommendations.RecommendationCopy.artistNoTracks(artistName),
                        ),
                    )
                    return@launch
                }
                playbackController.addToQueue(queue.tracks)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("HistoryVM", "Failed to queue top songs for '$artistName'", e)
            }
        }
    }

    fun toggleArtistCollection(artistName: String, imageUrl: String?, isInCollection: Boolean) {
        viewModelScope.launch {
            if (isInCollection) {
                libraryRepository.deleteArtistByName(artistName)
            } else {
                libraryRepository.addArtistToCollection(
                    com.parachord.android.data.db.entity.ArtistEntity(
                        id = "manual-${java.util.UUID.randomUUID()}",
                        name = artistName,
                        imageUrl = imageUrl,
                    )
                )
            }
        }
    }

    // ── Album actions ────────────────────────────────────────────────

    fun addAlbumToCollection(title: String, artist: String, artworkUrl: String?) {
        viewModelScope.launch {
            libraryRepository.saveAlbumOrSayAlreadySaved(AlbumEntity(
                id = "album-${title.hashCode()}-${artist.hashCode()}",
                title = title,
                artist = artist,
                artworkUrl = artworkUrl,
            ), playbackController)
        }
    }

    /** Play an album that isn't in the library (#588 follow-up): its tracks from the catalog, as a new queue. */
    fun playAlbumByName(albumTitle: String, albumArtist: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.album(albumTitle, albumArtist) ?: return@launch
                playbackController.playQueue(queue.tracks, startIndex = 0, context = queue.context)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("HistoryVM", "Failed to play album '$albumTitle'", e)
            }
        }
    }

    fun queueAlbumByName(albumTitle: String, albumArtist: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.album(albumTitle, albumArtist) ?: return@launch
                playbackController.addToQueue(queue.tracks)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("HistoryVM", "Failed to queue album '$albumTitle'", e)
            }
        }
    }

}
