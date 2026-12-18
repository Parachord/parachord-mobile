package com.parachord.android.ui.screens.playlists

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.PlaylistEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.model.Resource
import com.parachord.shared.recommendations.RecommendationCopy
import com.parachord.shared.playlist.ServicePlaylistSave
import com.parachord.shared.playlist.ServicePlaylistSaver
import com.parachord.shared.recommendations.servicePlaylistContext
import com.parachord.shared.recommendations.servicePlaylistTracks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the view asks its screen to do once Save finishes. */
sealed class ServicePlaylistEvent {
    data class Saved(val playlistId: String, val name: String) : ServicePlaylistEvent()
    data class Message(val text: String) : ServicePlaylistEvent()
}

/**
 * A recommended service playlist opened in a playlist view (desktop's `openServicePlaylist`):
 * the tracks come from the registry's link lookup ([ProviderPlaylistResolver]), nothing is
 * saved until the user taps Save, which imports the link like any other playlist link.
 */
class ServicePlaylistViewModel(
    savedStateHandle: SavedStateHandle,
    private val providerPlaylistResolver: ProviderPlaylistResolver,
    private val servicePlaylistSaver: ServicePlaylistSaver,
    private val libraryRepository: LibraryRepository,
    private val playbackController: PlaybackController,
    private val playbackStateHolder: PlaybackStateHolder,
    private val trackResolverCache: TrackResolverCache,
    historyMixes: com.parachord.shared.repository.HistoryMixesRepository,
    private val imageEnrichment: com.parachord.shared.metadata.ImageEnrichmentService,
    private val metadataService: com.parachord.shared.metadata.MetadataService,
) : ViewModel() {

    private val url: String = savedStateHandle["url"] ?: ""
    val title: String = savedStateHandle["name"] ?: ""
    private val sourceName: String = savedStateHandle["source"] ?: ""
    private val image: String? = savedStateHandle.get<String>("image")?.takeIf { it.isNotBlank() }

    val description: String = RecommendationCopy.recommendedBy(sourceName)

    private val _coverUrl = MutableStateFlow(image)
    /** The cover the card showed, else the lookup's cover. */
    val coverUrl: StateFlow<String?> = _coverUrl

    private val _mosaic = MutableStateFlow(
        com.parachord.shared.recommendations.mixMosaicFor(historyMixes.mixes.value.flat, url),
    )
    /**
     * The header's 2x2 when the card had no cover: Home's tile mosaic at first,
     * then Home's rule over the loaded tracks (shared `servicePlaylistMosaic`).
     */
    val mosaic: StateFlow<List<String>> = _mosaic

    private val _tracks = MutableStateFlow<Resource<List<TrackEntity>>>(Resource.Loading)
    val tracks: StateFlow<Resource<List<TrackEntity>>> = _tracks

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving

    private val _events = MutableSharedFlow<ServicePlaylistEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<ServicePlaylistEvent> = _events.asSharedFlow()

    val nowPlayingTitle: StateFlow<String?> = playbackStateHolder.state
        .map { it.currentTrack?.title }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers

    val allPlaylists: StateFlow<List<PlaylistEntity>> = libraryRepository.getAllPlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var loadJob: Job? = null

    init {
        load()
    }

    fun retry() = load()

    private fun load() {
        loadJob?.cancel()
        _tracks.value = Resource.Loading
        loadJob = viewModelScope.launch {
            val play = try {
                providerPlaylistResolver.resolve(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val list = play?.let { servicePlaylistTracks(it) }.orEmpty()
            if (play == null || list.isEmpty()) {
                _tracks.value = Resource.Error(RecommendationCopy.couldntLoad(title))
                return@launch
            }
            if (_coverUrl.value == null) {
                _coverUrl.value = play.albumArt?.takeIf { it.isNotBlank() }
            }
            _tracks.value = Resource.Success(list)
            if (_coverUrl.value == null) {
                _mosaic.value = com.parachord.shared.recommendations.servicePlaylistMosaic(
                    list, _mosaic.value,
                    albumArt = { album, artist -> imageEnrichment.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadataService.getArtistImage(artist) },
                )
            }
        }
    }

    /** Row resolution is visibility-scoped: the row's `ResolveWhileVisible` cancels this job. */
    fun resolveVisible(track: TrackEntity): Job =
        trackResolverCache.resolveInBackground(listOf(track), backfillDb = false)

    fun playFrom(index: Int) {
        val list = (tracks.value as? Resource.Success)?.data ?: return
        if (list.isEmpty()) return
        val start = if (index == com.parachord.shared.playback.PLAY_ALL_START) index else index.coerceIn(0, list.lastIndex)
        playbackController.playQueue(list, start, context = servicePlaylistContext(title, url))
    }

    fun playNext(track: TrackEntity) = playbackController.insertNext(listOf(track))

    fun addToQueue(track: TrackEntity) = playbackController.addToQueue(listOf(track))

    fun addToPlaylist(target: PlaylistEntity, track: TrackEntity) {
        viewModelScope.launch { libraryRepository.addTracksToPlaylist(target.id, listOf(track)) }
    }

    fun toggleCollection(track: TrackEntity, isInCollection: Boolean) {
        viewModelScope.launch {
            if (isInCollection) libraryRepository.removeFromCollection(track) else libraryRepository.addToCollection(track)
        }
    }

    private var savedPlaylistId: String? = null

    /**
     * Saves the playlist through the shared [ServicePlaylistSaver] (#865), the same save the
     * Recommendations card's "Save to Playlists" runs: kept updated from its link, with the
     * card's cover. Then asks the screen to open the saved one; a playlist already saved from
     * this link is opened instead. A save that went through stays "saving" and remembers the
     * playlist, so another tap before the screen navigates opens it at once.
     */
    fun save() {
        savedPlaylistId?.let { _events.tryEmit(ServicePlaylistEvent.Saved(it, title)); return }
        if (_saving.value) return
        _saving.value = true
        viewModelScope.launch {
            val result = try {
                servicePlaylistSaver.save(url, title, image)
            } catch (e: CancellationException) {
                _saving.value = false
                throw e
            }
            val id = result.playlistId
            if (id != null && (result.outcome == ServicePlaylistSave.Outcome.SAVED || result.outcome == ServicePlaylistSave.Outcome.ALREADY)) {
                savedPlaylistId = id
                _events.tryEmit(ServicePlaylistEvent.Saved(id, title))
            } else {
                _saving.value = false
                result.message?.let { _events.tryEmit(ServicePlaylistEvent.Message(it)) }
            }
        }
    }
}
