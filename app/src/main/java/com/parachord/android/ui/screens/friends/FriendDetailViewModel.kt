package com.parachord.android.ui.screens.friends

import com.parachord.android.data.repository.saveAlbumOrSayAlreadySaved
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.AlbumEntity
import com.parachord.android.data.db.entity.FriendEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.repository.FriendsRepository
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.shared.model.HistoryAlbum
import com.parachord.shared.model.HistoryArtist
import com.parachord.shared.model.HistoryTrack
import com.parachord.shared.model.RecentTrack
import com.parachord.shared.model.Resource
import com.parachord.android.playback.PlaybackContext
import com.parachord.android.playback.PlaybackController
import com.parachord.android.resolver.ResolvedSource
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.deeplink.HistoryLinkTab
import com.parachord.shared.deeplink.parseFriendLink
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
class FriendDetailViewModel constructor(
    savedStateHandle: SavedStateHandle,
    private val friendsRepository: FriendsRepository,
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
        private const val TAG = "FriendDetailVM"
    }

    private val friendId: String = savedStateHandle["friendId"] ?: ""

    /** A deep link's tab and period (#470); null fields leave the defaults. */
    private val link = parseFriendLink(savedStateHandle["tab"], savedStateHandle["period"])

    /** Pager page to open on: Recent, Top Songs, Top Albums, Top Artists. */
    val initialPage: Int = when (link.tab) {
        HistoryLinkTab.TOP_TRACKS -> 1
        HistoryLinkTab.TOP_ALBUMS -> 2
        HistoryLinkTab.TOP_ARTISTS -> 3
        HistoryLinkTab.RECENT, null -> 0
    }

    private val _friend = MutableStateFlow<FriendEntity?>(null)
    val friend: StateFlow<FriendEntity?> = _friend

    /** False for someone opened from Listeners who isn't followed yet. */
    val isFollowed: StateFlow<Boolean> = _friend
        .map { it != null && !it.transient }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One-shot messages (a failed Follow) for the screen's toast. */
    val messages: SharedFlow<String> = _messages

    val selectedPeriod = MutableStateFlow(link.period ?: com.parachord.shared.format.DEFAULT_HISTORY_PERIOD)

    private val _recentTracks = MutableStateFlow<Resource<List<RecentTrack>>>(Resource.Loading)
    val recentTracks: StateFlow<Resource<List<RecentTrack>>> = _recentTracks

    private val _topTracks = MutableStateFlow<Resource<List<HistoryTrack>>>(Resource.Loading)
    val topTracks: StateFlow<Resource<List<HistoryTrack>>> = _topTracks

    private val _topAlbums = MutableStateFlow<Resource<List<HistoryAlbum>>>(Resource.Loading)
    val topAlbums: StateFlow<Resource<List<HistoryAlbum>>> = _topAlbums

    private val _topArtists = MutableStateFlow<Resource<List<HistoryArtist>>>(Resource.Loading)
    val topArtists: StateFlow<Resource<List<HistoryArtist>>> = _topArtists

    private val _isResolving = MutableStateFlow(false)
    val isResolving: StateFlow<Boolean> = _isResolving

    /** Cached resolved sources for tracks, keyed by "title|artist" */
    private val _trackSources = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    /** Resolver badge names for UI display from shared cache */
    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers
    val trackResolverConfidences: StateFlow<Map<String, Map<String, Float>>> = trackResolverCache.trackResolverConfidences
    /** Resolved-source art per track key, for rows whose payload had none (#188 / #190). */
    val trackArtwork: StateFlow<Map<String, String>> = trackResolverCache.trackArtwork

    init {
        loadFriend()
    }

    private fun loadFriend() {
        viewModelScope.launch {
            val friend = friendsRepository.profileFriend(friendId) ?: return@launch
            _friend.value = friend
            loadRecentTracks(friend)
            loadTopCharts(friend)
        }
    }

    fun setPeriod(period: String) {
        selectedPeriod.value = period
        val friend = _friend.value ?: return
        loadTopCharts(friend)
    }

    /** Reload one tab: 0 Recent, 1 Top tracks, 2 Top albums, 3 Top artists. */
    fun retryTab(tab: Int) {
        val friend = _friend.value ?: return
        when (tab) {
            0 -> loadRecentTracks(friend)
            1 -> loadTopTracks(friend)
            2 -> loadTopAlbums(friend)
            3 -> loadTopArtists(friend)
        }
    }

    fun follow() {
        val current = _friend.value ?: return
        if (!current.transient) return
        viewModelScope.launch {
            when (val result = friendsRepository.follow(current.service, current.username)) {
                is Resource.Success -> _friend.value = result.data
                // The repository's error is shared copy (couldntReach / USER_NOT_FOUND), never raw text.
                is Resource.Error -> _messages.emit(result.message)
                else -> {}
            }
        }
    }

    fun togglePin() {
        val current = _friend.value ?: return
        if (current.transient) return
        viewModelScope.launch {
            val newPinned = !current.pinnedToSidebar
            friendsRepository.pinFriend(current.id, newPinned)
            _friend.value = current.copy(pinnedToSidebar = newPinned, autoPinned = false)
        }
    }

    /**
     * Resolve and play a top track at the given index.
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
                val entity = resolveTrack(track.title, track.artist, track.artworkUrl, track.album)
                if (entity == null) {
                    Log.w(TAG, "No playable source for '${track.artist} - ${track.title}'")
                    return@launch
                }

                playbackController.playTrack(entity)
                _isResolving.value = false

                // Queue remaining
                val remaining = tracks.subList(index + 1, tracks.size)
                if (remaining.isNotEmpty()) {
                    val friendName = _friend.value?.displayName ?: "Friend"
                    val entities = remaining.mapNotNull { t ->
                        resolveTrack(t.title, t.artist, t.artworkUrl, t.album)
                    }
                    if (entities.isNotEmpty()) {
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
     */
    fun playRecentTrack(index: Int) {
        val resource = _recentTracks.value
        if (resource !is Resource.Success) return
        val tracks = resource.data
        if (index !in tracks.indices) return

        viewModelScope.launch {
            _isResolving.value = true
            try {
                val track = tracks[index]
                val entity = resolveTrack(track.title, track.artist, track.artworkUrl, track.album)
                if (entity == null) {
                    Log.w(TAG, "No playable source for '${track.artist} - ${track.title}'")
                    return@launch
                }

                playbackController.playTrack(entity)
                _isResolving.value = false

                val remaining = tracks.subList(index + 1, tracks.size)
                if (remaining.isNotEmpty()) {
                    val entities = remaining.mapNotNull { t ->
                        resolveTrack(t.title, t.artist, t.artworkUrl, t.album)
                    }
                    if (entities.isNotEmpty()) {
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
            id = "friend-${title.hashCode()}-${artist.hashCode()}",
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
     * Resolves one row (a recent or top track) while it's on screen (#181); see
     * ResolveWhileVisible. The shared cache answers from memory when it can,
     * retries resolvers that couldn't answer, or resolves afresh (#566).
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

    private fun loadRecentTracks(friend: FriendEntity) {
        viewModelScope.launch {
            friendsRepository.getFriendRecentTracks(friend.username, friend.service) { hides ->
                // No saved row to record it on for someone not followed: keep it on the profile.
                if (friend.transient) _friend.update { f -> f?.takeIf { it.transient }?.copy(hidesListening = hides) ?: f }
            }
                .collect {
                    _recentTracks.value = it
                }
            // The fetch records whether the profile hides its recent listening
            // (desktop parachord#1140); re-read so the Recent tab can say so.
            if (!friend.transient) friendsRepository.getFriendById(friend.id)?.let { _friend.value = it }
        }
    }

    private fun loadTopCharts(friend: FriendEntity) {
        loadTopTracks(friend)
        loadTopAlbums(friend)
        loadTopArtists(friend)
    }

    private fun friendTopKey(friend: FriendEntity, period: String) = com.parachord.shared.repository.TopListsCache
        .friendKey(friend.username, friend.service, period)

    private fun loadTopTracks(friend: FriendEntity) {
        val period = selectedPeriod.value
        viewModelScope.launch {
            topLists.tracks(friendTopKey(friend, period)) {
                friendsRepository.getFriendTopTracks(friend.username, friend.service, period)
            }.collect { _topTracks.value = it }
        }
    }

    private fun loadTopAlbums(friend: FriendEntity) {
        val period = selectedPeriod.value
        viewModelScope.launch {
            topLists.albums(friendTopKey(friend, period)) {
                friendsRepository.getFriendTopAlbums(friend.username, friend.service, period)
            }.collect { _topAlbums.value = it }
        }
    }

    private fun loadTopArtists(friend: FriendEntity) {
        val period = selectedPeriod.value
        viewModelScope.launch {
            topLists.artists(friendTopKey(friend, period)) {
                friendsRepository.getFriendTopArtists(friend.username, friend.service, period)
            }.collect { _topArtists.value = it }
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
                Log.e("FriendDetailVM", "Failed to play top songs for '$artistName'", e)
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
                Log.e("FriendDetailVM", "Failed to queue top songs for '$artistName'", e)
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
                Log.e("FriendDetailVM", "Failed to play album '$albumTitle'", e)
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
                Log.e("FriendDetailVM", "Failed to queue album '$albumTitle'", e)
            }
        }
    }

}
