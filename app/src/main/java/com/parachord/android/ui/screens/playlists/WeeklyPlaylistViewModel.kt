package com.parachord.android.ui.screens.playlists

import kotlinx.coroutines.Job
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.dao.PlaylistDao
import com.parachord.shared.recommendations.weeklyPlayType
import com.parachord.android.data.db.entity.PlaylistEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.repository.WeeklyPlaylistsRepository
import com.parachord.android.playback.PlaybackContext
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.recommendations.WeeklyHeader
import com.parachord.shared.recommendations.weeklyKindLabel
import com.parachord.shared.recommendations.weeklyPlaylistHeader
import com.parachord.shared.recommendations.weeklySavedName
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import com.parachord.shared.repository.RecommendationsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
class WeeklyPlaylistViewModel constructor(
    savedStateHandle: SavedStateHandle,
    private val weeklyPlaylistsRepository: WeeklyPlaylistsRepository,
    private val recommendationsRepository: RecommendationsRepository,
    private val libraryRepository: LibraryRepository,
    private val playlistDao: PlaylistDao,
    private val playbackController: PlaybackController,
    private val playbackStateHolder: PlaybackStateHolder,
    private val trackResolverCache: TrackResolverCache,
) : ViewModel() {

    private val playlistId: String = savedStateHandle["playlistId"] ?: ""
    /** The route's type; a playlist link passes none (Routes.WEEKLY_LINK_TYPE). */
    private val routeType: String? = savedStateHandle["contextType"]

    /** What this page plays under (shared [weeklyPlayType]); null until a link's header arrives. */
    private val playType: String? get() = weeklyPlayType(routeType, header?.contextType)

    /** The kind shown in the header: the play type, else Weekly Jams until the header says. */
    val contextType: String get() = playType ?: "weekly-jam"

    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title

    private val _weekLabel = MutableStateFlow("")
    val weekLabel: StateFlow<String> = _weekLabel

    /** Clean playlist type ("Weekly Jams" / "Weekly Exploration"), for the detail
     *  header — iOS parity (#205), not the verbose LB title. */
    private val _kind = MutableStateFlow("")
    val kind: StateFlow<String> = _kind

    /** Playlist creation date formatted "Jun 15, 2026" — shown on the detail
     *  header instead of the relative week label (#205, matches desktop/iOS). */
    private val _dateLabel = MutableStateFlow("")
    val dateLabel: StateFlow<String> = _dateLabel

    private val _description = MutableStateFlow("")
    val description: StateFlow<String> = _description

    private val _tracks = MutableStateFlow<List<TrackEntity>>(emptyList())
    val tracks: StateFlow<List<TrackEntity>> = _tracks

    private val _coverUrls = MutableStateFlow<List<String>>(emptyList())
    val coverUrls: StateFlow<List<String>> = _coverUrls

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _saved = MutableStateFlow(false)
    val saved: StateFlow<Boolean> = _saved

    val nowPlayingTitle: StateFlow<String?> = playbackStateHolder.state
        .map { it.currentTrack?.title }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Resolver badge names for UI display. */
    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers

    /** All playlists for the playlist picker. */
    val allPlaylists: StateFlow<List<PlaylistEntity>> = libraryRepository.getAllPlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The header from the recommendation sections, once the page carries it. */
    private var header: WeeklyHeader? = null

    init {
        // The header comes from the recommendation sections (desktop's
        // weeklyHomeEntries). Until the page carries this playlist (opened
        // from "Playing from" before the page loaded) the kind label shows
        // alone; the header fills in once it arrives.
        applyHeader(null)
        watchHeader()
        loadPlaylist()
    }

    private fun applyHeader(found: WeeklyHeader?) {
        header = found
        val kindLabel = weeklyKindLabel(contextType)
        _title.value = found?.title ?: kindLabel
        _weekLabel.value = found?.weekLabel ?: ""
        _kind.value = kindLabel
        _dateLabel.value = found?.dateLabel ?: ""
        _description.value = found?.blurb ?: ""
    }

    /** Desktop waits for the weekly data: fill the header in when the page first carries it. */
    private fun watchHeader() {
        viewModelScope.launch {
            val found = recommendationsRepository.page
                .map { weeklyPlaylistHeader(it.weeklySections, playlistId) }
                .filterNotNull()
                .first()
            applyHeader(found)
        }
    }

    private val savedPlaylistId get() = "listenbrainz-$playlistId"

    private fun loadPlaylist() {
        viewModelScope.launch {
            _isLoading.value = true

            // Check if already saved to library
            _saved.value = playlistDao.getById(savedPlaylistId) != null

            // Load tracks
            val lbTracks = weeklyPlaylistsRepository.loadPlaylistTracks(playlistId)
            val trackEntities = lbTracks.map { lbTrack ->
                TrackEntity(
                    id = lbTrack.id,
                    title = lbTrack.title,
                    artist = lbTrack.artist,
                    album = lbTrack.album,
                    duration = lbTrack.durationMs, // Track.duration is ms (#349)
                    artworkUrl = lbTrack.albumArt,
                )
            }
            _tracks.value = trackEntities
            _coverUrls.value = lbTracks.mapNotNull { it.albumArt }.distinct().take(4)
            _isLoading.value = false

            // NOTE: resolution is visibility-scoped (#177) — the screen calls
            // resolveVisibleTrack() per row as it scrolls into view, instead of
            // bulk-submitting the whole list on open (which fanned out one
            // Spotify + one iTunes catalog search per track in a single burst,
            // tripping Spotify's account-wide abuse window on a fresh client).
            // Mirrors the desktop's ResolutionScheduler.updateVisibility.
        }
    }

    /**
     * Resolve a single track the moment its row becomes visible (driven by
     * the row's `ResolveWhileVisible`, which cancels the returned job when the
     * row scrolls away or the screen closes). Mirrors the desktop's
     * `ResolutionScheduler.updateVisibility` — resolve only the viewport +
     * overscan, not the whole list on open. Submitting per-row is safe
     * because [TrackResolverCache.resolveInBackground] dedups by track key
     * and skips in-flight requests, so scrolling back over an already
     * resolved row is free. `backfillDb = false` because weekly playlists
     * are ephemeral, metadata-only LB tracks with no DB row to backfill.
     */
    fun resolveVisibleTrack(track: TrackEntity): Job =
        trackResolverCache.resolveInBackground(listOf(track), backfillDb = false)

    fun playAll(startIndex: Int = com.parachord.shared.playback.PLAY_ALL_START) {
        val trackList = tracks.value
        if (trackList.isEmpty()) return
        // A link opened before the header arrived doesn't know its kind yet: it plays as a
        // plain playlist, as iOS does (#977).
        val type = playType
        val context = if (type == null) {
            PlaybackContext(type = "playlist", name = _title.value, id = playlistId)
        } else {
            com.parachord.shared.recommendations.weeklyContext(
                com.parachord.shared.recommendations.WeeklyInfo(
                    id = playlistId,
                    contextType = type,
                    label = com.parachord.shared.recommendations.weeklyQueueLabel(type),
                    weekLabel = _weekLabel.value,
                ),
            )
        }
        playbackController.playQueue(trackList, startIndex, context = context)
    }

    fun playTrack(index: Int) {
        playAll(startIndex = index)
    }

    fun playNext(track: TrackEntity) {
        playbackController.insertNext(listOf(track))
    }

    fun addToQueue(track: TrackEntity) {
        playbackController.addToQueue(listOf(track))
    }

    fun queueAll() {
        val trackList = tracks.value
        if (trackList.isEmpty()) return
        playbackController.addToQueue(trackList)
    }

    fun addToPlaylist(targetPlaylist: PlaylistEntity, track: TrackEntity) {
        viewModelScope.launch {
            libraryRepository.addTracksToPlaylist(targetPlaylist.id, listOf(track))
        }
    }

    fun addToCollection(track: TrackEntity) {
        viewModelScope.launch {
            libraryRepository.addToCollection(track)
        }
    }

    fun toggleCollection(track: TrackEntity, isInCollection: Boolean) {
        viewModelScope.launch {
            if (isInCollection) {
                // `track` is the ephemeral weekly-playlist row, not the library row —
                // removeFromCollection resolves the library row and removes it sync-aware.
                libraryRepository.removeFromCollection(track)
            } else {
                libraryRepository.addToCollection(track)
            }
        }
    }

    /** Save this ephemeral weekly playlist to the user's library. */
    fun saveToLibrary() {
        val trackList = tracks.value
        if (trackList.isEmpty()) return
        viewModelScope.launch {
            val playlist = PlaylistEntity(
                id = savedPlaylistId,
                // A per-week name: sync merges playlists by name (weeklySavedName).
                name = weeklySavedName(header, playType),
                description = _description.value,
                trackCount = trackList.size,
                artworkUrl = _coverUrls.value.firstOrNull(),
                ownerName = "ListenBrainz",
            )
            libraryRepository.createPlaylistWithTracks(playlist, trackList)
            _saved.value = true
        }
    }
}
