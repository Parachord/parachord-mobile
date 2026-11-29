package com.parachord.android.ui.screens.library

import kotlinx.coroutines.Job
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.ArtistEntity
import com.parachord.android.data.db.entity.PlaylistEntity
import com.parachord.android.data.db.entity.TrackEntity
import android.util.Log
import com.parachord.android.data.metadata.ImageEnrichmentService
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.playback.PlaybackController
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import com.parachord.shared.library.CollectionAlbum
import com.parachord.shared.library.CollectionArtist
import com.parachord.shared.library.CollectionRepository
import com.parachord.shared.platform.randomUUID
import kotlinx.coroutines.launch
/**
 * The songs' sort a Collection link asks for (its `sort` argument, a
 * `TrackSort` name: Home's Recent Loves asks for RECENT), applied once per
 * back-stack entry. The handle remembers it was applied, so coming Back to the
 * entry, restoring the tab or recreating the process never applies it again
 * over a sort the user picked since. Null when there is nothing to apply.
 */
internal fun takeLinkTrackSort(handle: SavedStateHandle): TrackSort? {
    if (handle.get<Boolean>(LINK_SORT_APPLIED_KEY) == true) return null
    val name = handle.get<String>(LINK_SORT_ARG) ?: return null
    handle[LINK_SORT_APPLIED_KEY] = true
    return TrackSort.entries.firstOrNull { it.name == name }
}

/** The Collection route's sort argument (`Routes.COLLECTION`). */
internal const val LINK_SORT_ARG = "sort"
private const val LINK_SORT_APPLIED_KEY = "collection_link_sort_applied"

class LibraryViewModel constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: LibraryRepository,
    private val playbackController: PlaybackController,
    private val imageEnrichmentService: ImageEnrichmentService,
    private val metadataService: MetadataService,
    private val resolverManager: ResolverManager,
    private val resolverScoring: ResolverScoring,
    private val settingsStore: SettingsStore,
    private val trackResolverCache: TrackResolverCache,
    private val collection: CollectionRepository,
) : ViewModel() {

    companion object {
        private const val TAG = "LibraryViewModel"

        /** [lookedUpArt]'s keys. */
        fun albumArtKey(title: String, artist: String): String = "album|${title.trim().lowercase()}|${artist.trim().lowercase()}"
        fun artistArtKey(name: String): String = "artist|${name.trim().lowercase()}"
    }

    // Track which items have been enriched this session to avoid re-triggering
    private val enrichedArtists = mutableSetOf<String>()
    private val enrichedAlbums = mutableSetOf<String>()

    /** Resolver badge names for UI display — shared across all screens via TrackResolverCache. */
    val trackResolvers: StateFlow<Map<String, List<String>>> = trackResolverCache.trackResolvers
    val trackResolverConfidences: StateFlow<Map<String, Map<String, Float>>> = trackResolverCache.trackResolverConfidences

    /** Track keys with a resolution in flight — drives the row art skeleton (e.g. after a metadata edit). */
    val resolvingKeys: StateFlow<Set<String>> = trackResolverCache.inFlightKeys

    /**
     * The Collection's three lists (#713): saved music and local files merged
     * by the shared [CollectionRepository], one row per song, one card per
     * album, local-only artists unfollowed. Never stored; heart, save and
     * remove act on the records each row stands for.
     */
    val tracks: StateFlow<List<TrackEntity>> = collection.songs

    val artists: StateFlow<List<CollectionArtist>> = collection.artists

    val albums: StateFlow<List<CollectionAlbum>> = collection.albums

    /**
     * Covers and photos looked up for cards with no stored row to write them to
     * (a local-only album or artist), kept in memory for the screen. Keyed by
     * [albumArtKey] / [artistArtKey].
     */
    private val _lookedUpArt = MutableStateFlow<Map<String, String>>(emptyMap())
    val lookedUpArt: StateFlow<Map<String, String>> = _lookedUpArt

    val playlists: StateFlow<List<PlaylistEntity>> = repository.getAllPlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** User-configured resolver priority order, used to sort resolver icons on track rows. */
    val resolverOrder: StateFlow<List<String>> = settingsStore.getResolverOrderFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Whether ListenBrainz is authorized (token present). Gates the LB row in
     * the sync-provider picker — LB auth lives in Settings → Scrobblers, not
     * the sync wizard, so offering it before a token is set would dead-end.
     */
    val listenBrainzConnected: StateFlow<Boolean> = settingsStore.getListenBrainzTokenFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // --- Sort state per tab ---

    private val _artistSort = MutableStateFlow(ArtistSort.DEFAULT)
    val artistSort: StateFlow<ArtistSort> = _artistSort

    private val _albumSort = MutableStateFlow(AlbumSort.DEFAULT)
    val albumSort: StateFlow<AlbumSort> = _albumSort

    private val _trackSort = MutableStateFlow(TrackSort.DEFAULT)
    val trackSort: StateFlow<TrackSort> = _trackSort

    /** A sort set before the saved one loaded (a link's, Home's Recent Loves) wins over it. */
    private var trackSortChosen = false

    private val _friendSort = MutableStateFlow(FriendSort.DEFAULT)
    val friendSort: StateFlow<FriendSort> = _friendSort

    // --- Search query (shared across tabs) ---

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery

    init {
        // A link's sort first, so the saved one loading below can't replace it.
        takeLinkTrackSort(savedStateHandle)?.let(::setTrackSort)
        viewModelScope.launch {
            settingsStore.getSortArtists()?.let { name ->
                runCatching { ArtistSort.valueOf(name) }.getOrNull()?.let { _artistSort.value = it }
            }
            settingsStore.getSortAlbums()?.let { name ->
                runCatching { AlbumSort.valueOf(name) }.getOrNull()?.let { _albumSort.value = it }
            }
            settingsStore.getSortTracks()?.let { name ->
                runCatching { TrackSort.valueOf(name) }.getOrNull()?.let { if (!trackSortChosen) _trackSort.value = it }
            }
            settingsStore.getSortFriends()?.let { name ->
                runCatching { FriendSort.valueOf(name) }.getOrNull()?.let { _friendSort.value = it }
            }
        }
    }

    /** Resolves one row while it's on screen (#181); see ResolveWhileVisible. */
    fun resolveVisible(track: TrackEntity): Job =
        trackResolverCache.resolveInBackground(listOf(track))

    fun setArtistSort(sort: ArtistSort) {
        _artistSort.value = sort
        viewModelScope.launch { settingsStore.setSortArtists(sort.name) }
    }
    fun setAlbumSort(sort: AlbumSort) {
        _albumSort.value = sort
        viewModelScope.launch { settingsStore.setSortAlbums(sort.name) }
    }
    fun setTrackSort(sort: TrackSort) {
        trackSortChosen = true
        _trackSort.value = sort
        viewModelScope.launch { settingsStore.setSortTracks(sort.name) }
    }
    fun setFriendSort(sort: FriendSort) {
        _friendSort.value = sort
        viewModelScope.launch { settingsStore.setSortFriends(sort.name) }
    }
    fun setSearchQuery(query: String) { _searchQuery.value = query }

    // --- Sorted + filtered followed artists (ArtistEntity only) ---

    val sortedArtists: StateFlow<List<CollectionArtist>> = combine(
        artists, _artistSort, _searchQuery,
    ) { list, sort, query ->
        com.parachord.shared.library.CollectionSort.artistCards(list, sort, query)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // --- Sorted + filtered albums ---

    val sortedAlbums: StateFlow<List<CollectionAlbum>> = combine(
        albums, _albumSort, _searchQuery,
    ) { list, sort, query ->
        com.parachord.shared.library.CollectionSort.albumCards(list, sort, query)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // --- Sorted + filtered tracks ---

    val sortedTracks: StateFlow<List<TrackEntity>> = combine(
        tracks, _trackSort, _searchQuery,
    ) { list, sort, query ->
        com.parachord.shared.library.CollectionSort.tracks(list, sort, query)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Lazily fetch an artist image if not already enriched this session. */
    fun enrichArtistImageIfNeeded(artistName: String) {
        if (artistName in enrichedArtists) return
        enrichedArtists.add(artistName)
        viewModelScope.launch {
            // Saved rows get the photo written; a local-only artist has no row,
            // so it's kept here for the card.
            imageEnrichmentService.enrichArtistImage(artistName)?.let { url ->
                _lookedUpArt.update { it + (artistArtKey(artistName) to url) }
            }
        }
    }

    /** Lazily fetch album artwork if not already enriched this session. */
    fun enrichAlbumArtIfNeeded(albumTitle: String, artistName: String) {
        val key = "$albumTitle|$artistName"
        if (key in enrichedAlbums) return
        enrichedAlbums.add(key)
        viewModelScope.launch {
            imageEnrichmentService.enrichAlbumArt(albumTitle, artistName)?.let { url ->
                _lookedUpArt.update { it + (albumArtKey(albumTitle, artistName) to url) }
            }
        }
    }

    fun playTrack(track: TrackEntity) {
        val allTracks = tracks.value
        val index = allTracks.indexOf(track).coerceAtLeast(0)
        playbackController.playQueue(allTracks, startIndex = index)
    }

    // ── Context menu actions ─────────────────────────────────────────

    fun playNext(track: TrackEntity) {
        playbackController.insertNext(listOf(track))
    }

    fun addToQueue(track: TrackEntity) {
        playbackController.addToQueue(listOf(track))
    }

    fun addToPlaylist(playlist: PlaylistEntity, track: TrackEntity) {
        viewModelScope.launch {
            repository.addTracksToPlaylist(playlist.id, listOf(track))
        }
    }

    /** Heart a track the list shows unloved: a scanned local file (#705). */
    fun addTrackToCollection(track: TrackEntity) {
        viewModelScope.launch {
            repository.addToCollection(track)
        }
    }

    fun removeTrackFromCollection(track: TrackEntity) {
        viewModelScope.launch {
            repository.removeFromCollection(track)
        }
    }

    /**
     * "Remove from Collection" on an album card (#713, desktop's
     * `collection-album` menu): every saved copy the card stands for is
     * removed, and its local files' album is hidden. A local-only card is only
     * hidden: nothing is written, deleted or sent to a service.
     */
    fun removeAlbumFromCollection(album: CollectionAlbum) {
        viewModelScope.launch {
            collection.removeAlbum(album)
        }
    }

    /**
     * The artist card's heart. A saved artist is removed as before; one known
     * only from files is followed (the user's own choice), as from the
     * artist page. Artists can't be hidden.
     */
    fun toggleArtistCollection(artist: CollectionArtist) {
        viewModelScope.launch {
            if (artist.isLocal) {
                repository.addArtistToCollection(
                    ArtistEntity(
                        id = "manual-${randomUUID()}",
                        name = artist.artist.name,
                        imageUrl = artist.artist.imageUrl ?: _lookedUpArt.value[artistArtKey(artist.artist.name)],
                    ),
                )
            } else {
                repository.deleteArtistWithSync(artist.artist)
            }
        }
    }

    /**
     * An album card's tracks: the card's own when it merges copies or files
     * (its saved songs and files, one row per song, in disc and track order,
     * desktop's `album.tracks`), else the saved album's stored tracks.
     */
    private suspend fun albumCardTracks(album: CollectionAlbum): List<TrackEntity> =
        album.tracks ?: repository.getAlbumTracks(album.album.id).first()

    /** Play all tracks from an album in the collection. */
    fun playAlbum(album: CollectionAlbum) {
        val albumTitle = album.album.title
        val albumArtist = album.album.artist
        viewModelScope.launch {
            try {
                val albumTracks = albumCardTracks(album)
                if (albumTracks.isEmpty()) return@launch
                playbackController.playQueue(
                    albumTracks,
                    startIndex = 0,
                    context = com.parachord.shared.playback.CatalogQueues.albumContext(albumTitle, albumArtist),
                )
            } catch (e: Exception) {
                Log.e("LibraryVM", "Failed to play album '$albumTitle'", e)
            }
        }
    }

    /** Add all tracks from an album to the queue without interrupting playback. */
    fun queueAlbum(album: CollectionAlbum) {
        viewModelScope.launch {
            try {
                val albumTracks = albumCardTracks(album)
                if (albumTracks.isEmpty()) return@launch
                playbackController.addToQueue(albumTracks)
            } catch (e: Exception) {
                Log.e("LibraryVM", "Failed to queue album", e)
            }
        }
    }

    /** Fetch an artist's top tracks from metadata providers, resolve, and play. */
    /** Album and top-songs queues, shared with iOS (#588). */
    private val catalogQueues = com.parachord.shared.playback.CatalogQueues(metadataService)

    fun playArtistTopSongs(artistName: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.artistTopSongs(artistName) ?: return@launch
                playbackController.playQueue(queue.tracks, startIndex = 0, context = queue.context)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("LibraryVM", "Failed to play top songs for '$artistName'", e)
            }
        }
    }

    /** Fetch an artist's top tracks, resolve, and add to queue without interrupting playback. */
    fun queueArtistTopSongs(artistName: String) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.artistTopSongs(artistName) ?: return@launch
                playbackController.addToQueue(queue.tracks)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("LibraryVM", "Failed to queue top songs for '$artistName'", e)
            }
        }
    }
}
