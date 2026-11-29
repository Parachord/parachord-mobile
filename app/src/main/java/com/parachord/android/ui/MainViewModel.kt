package com.parachord.android.ui

import com.parachord.shared.playback.APPLE_MUSIC_SIGN_IN_MESSAGE
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.FriendEntity
import com.parachord.android.data.db.entity.PlaylistEntity
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.network.NetworkMonitor
import com.parachord.android.data.repository.FriendsRepository
import com.parachord.android.data.repository.ConcertsRepository
import com.parachord.android.data.repository.LibraryRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.playlist.PlaylistImportManager
import com.parachord.android.playback.PlaybackContext
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.handlers.MusicKitWebBridge
import com.parachord.android.playback.handlers.SpotifyPlaybackHandler
import com.parachord.android.playback.PlaybackState
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.playback.effectiveTrack
import com.parachord.shared.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
class MainViewModel constructor(
    private val context: Context,
    private val playbackStateHolder: PlaybackStateHolder,
    private val playbackController: PlaybackController,
    private val libraryRepository: LibraryRepository,
    private val friendsRepository: FriendsRepository,
    private val musicKitBridge: MusicKitWebBridge,
    private val spotifyPlaybackHandler: SpotifyPlaybackHandler,
    private val settingsStore: SettingsStore,
    private val playlistImportManager: PlaylistImportManager,
    private val concertsRepository: ConcertsRepository,
    private val networkMonitor: NetworkMonitor,
    private val pluginManager: com.parachord.android.plugin.PluginManager,
    private val pluginSyncService: com.parachord.android.plugin.PluginSyncService,
    private val listenAlongManager: com.parachord.android.playback.ListenAlongManager,
    trackResolverCache: com.parachord.android.resolver.TrackResolverCache,
    private val lastFmStatus: com.parachord.shared.api.LastFmStatus,
    private val scrobblerSignInNotices: com.parachord.shared.playback.scrobbler.ScrobblerSignInNotices,
) : ViewModel() {

    companion object {
        private const val TAG = "MainViewModel"
        /** Desktop polls every 2 minutes for normal friend activity. */
        private const val FRIEND_POLL_INTERVAL_MS = 2 * 60 * 1_000L
    }

    val playbackState: StateFlow<PlaybackState> = playbackStateHolder.state

    /** Art from each track's resolved sources, for the mini player's cover. */
    val trackArtwork: StateFlow<Map<String, String>> = trackResolverCache.trackArtwork

    /** Playback messages with an action, shown as a snackbar. */
    val playbackNotices = playbackController.notices

    /** Sign in from a playback notice's action (desktop #1624's toast). */
    fun signInFromNotice(resolverId: String) = playbackController.signInFromNotice(resolverId)

    /** Whether the device has an active internet connection. */
    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline

    /** Whether the queued track is in the user's collection: the track the
     *  heart saves (see [toggleCurrentTrackFavorite]). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val isCurrentTrackFavorited: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.currentTrack }
        .flatMapLatest { track ->
            if (track != null) {
                libraryRepository.isTrackInCollection(track.title, track.artist)
            } else {
                flowOf(false)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val themeMode: StateFlow<String> = settingsStore.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "system")

    val resolverOrder: StateFlow<List<String>> = settingsStore.getResolverOrderFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Spotify device picker request — observed by the UI to show the picker dialog. */
    val spotifyDevicePickerRequest: StateFlow<SpotifyPlaybackHandler.DevicePickerRequest?> =
        spotifyPlaybackHandler.devicePickerRequest

    /** Whether the currently playing artist is on tour (for mini player dot). */
    private val _isOnTour = MutableStateFlow(false)
    val isOnTour: StateFlow<Boolean> = _isOnTour.asStateFlow()
    private var lastCheckedArtist: String? = null

    /** Pinned friends for the sidebar drawer (on-air auto-pins + manual pins). */
    val friends: StateFlow<List<FriendEntity>> = friendsRepository.getPinnedFriends()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        playbackController.connect()

        // Last.fm unavailable or a sign-in turned down (#718): one notice per state per
        // session, kept until dismissed, with an action that opens the plug-in's settings.
        viewModelScope.launch {
            kotlinx.coroutines.flow.merge(lastFmStatus.keyRefused, lastFmStatus.sessionInvalid).collect {
                lastFmStatus.takeNotice()?.let { message ->
                    playbackController.showNotice(
                        com.parachord.android.playback.PlaybackNotice(
                            message = message,
                            actionLabel = "Open Last.fm",
                            settingsPluginId = "lastfm",
                            persistent = true,
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            scrobblerSignInNotices.rejected.collect {
                scrobblerSignInNotices.takeNotice("listenbrainz")?.let { message ->
                    playbackController.showNotice(
                        com.parachord.android.playback.PlaybackNotice(
                            message = message,
                            actionLabel = "Open ListenBrainz",
                            settingsPluginId = "listenbrainz",
                            persistent = true,
                        ),
                    )
                }
            }
        }

        // Initialize .axe plugin system and sync updates from marketplace
        viewModelScope.launch {
            try {
                pluginManager.ensureInitialized()
                Log.d(TAG, "Plugin system ready: ${pluginManager.plugins.value.size} plugins loaded")
                // Check for plugin updates (debounced to once per 24h)
                pluginSyncService.syncIfNeeded()
            } catch (e: Exception) {
                Log.w(TAG, "Plugin init/sync failed (non-fatal): ${e.message}")
            }
        }
        // Periodic friend activity polling (mirrors desktop's 2-minute interval)
        viewModelScope.launch {
            // Initial refresh
            try {
                friendsRepository.refreshAllActivity()
            } catch (e: Exception) {
                Log.w(TAG, "Initial friend activity refresh failed", e)
            }
            // Periodic polling
            while (isActive) {
                delay(FRIEND_POLL_INTERVAL_MS)
                try {
                    friendsRepository.refreshAllActivity()
                } catch (e: Exception) {
                    Log.w(TAG, "Friend activity poll failed", e)
                }
            }
        }
        // Check if current artist is on tour near the user's selected area
        // (for mini player dot). Only shows if a concert location is configured.
        viewModelScope.launch {
            playbackState
                .map { it.currentTrack?.artist }
                .distinctUntilChanged()
                .collect { artist ->
                    if (artist.isNullOrBlank() || artist == lastCheckedArtist) return@collect
                    lastCheckedArtist = artist
                    _isOnTour.value = false
                    try {
                        val loc = settingsStore.getConcertLocation()
                        _isOnTour.value = concertsRepository.checkOnTour(
                            artistName = artist,
                            lat = loc.latitude,
                            lon = loc.longitude,
                            radiusMiles = loc.radiusMiles,
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "On-tour check failed for '$artist'", e)
                    }
                }
        }
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun skipNext() {
        playbackController.skipNext()
    }

    fun onSpotifyDevicePicked(device: com.parachord.shared.api.SpDevice?) {
        spotifyPlaybackHandler.onDevicePicked(device)
    }

    /** Toggle the current track's collection status (heart/favorite).
     *  Saves the queued track as it is, as desktop's `addTrackToCollection`
     *  does, never [effectiveTrack]: that overlays the service's reported
     *  title and artist onto the queued track's ids, and when the two disagree
     *  (a stale report from the previous song) it saved one song's ids under
     *  another's names (#721). */
    fun toggleCurrentTrackFavorite() {
        val track = playbackState.value.currentTrack ?: return
        viewModelScope.launch {
            if (isCurrentTrackFavorited.value) {
                // The heart lights up on a title+artist match (isTrackInCollection),
                // but the playing track may be an ephemeral row (weekly playlist,
                // recommendation, DJ chat) whose id isn't the library row's. Deleting
                // it by id matched nothing; removeFromCollection resolves the library
                // row the same way the heart does, then removes it sync-aware (#414).
                libraryRepository.removeFromCollection(track)
            } else {
                libraryRepository.addToCollection(track)
            }
        }
    }

    /** Create a new empty playlist. */
    fun createPlaylist(name: String) {
        viewModelScope.launch {
            val playlist = PlaylistEntity(
                id = "local-${UUID.randomUUID()}",
                name = name,
            )
            libraryRepository.addPlaylist(playlist)
        }
    }

    // ── Playlist Import ───────────────────────────────────────────

    private val _importLoading = MutableStateFlow(false)
    val importLoading: StateFlow<Boolean> = _importLoading

    private val _importError = MutableStateFlow<String?>(null)
    val importError: StateFlow<String?> = _importError

    /** A playlist link waiting on the import question (#689): keep it updated, or a snapshot. */
    data class PendingImportAsk(
        val url: String,
        val question: com.parachord.shared.playlist.PlaylistImportQuestion,
        val fromImportField: Boolean,
        val onSuccess: (String) -> Unit,
    )

    private val _pendingImportAsk = MutableStateFlow<PendingImportAsk?>(null)
    val pendingImportAsk: StateFlow<PendingImportAsk?> = _pendingImportAsk

    /** The import field's Import: asks how a new link updates, then imports it. */
    fun importPlaylistFromUrl(url: String, onSuccess: (String) -> Unit) =
        importPlaylistLink(url, confirmsExternalLink = false, fromImportField = true, onSuccess = onSuccess)

    /**
     * Import a playlist link, asking first when the shared rule says to
     * ([com.parachord.shared.playlist.playlistImportQuestion]): a new link is
     * asked whether to keep it updated; a `parachord://import` link
     * ([confirmsExternalLink]) is always confirmed; a link already imported
     * otherwise imports (refreshes) at once.
     */
    fun importPlaylistLink(
        url: String,
        confirmsExternalLink: Boolean,
        fromImportField: Boolean = false,
        onSuccess: (String) -> Unit,
    ) {
        viewModelScope.launch {
            _importError.value = null
            val question = try {
                playlistImportManager.importQuestion(url, confirmsExternalLink)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (question == null) {
                runImport(url, autoUpdate = null, fromImportField, onSuccess)
            } else {
                _pendingImportAsk.value = PendingImportAsk(url, question, fromImportField, onSuccess)
            }
        }
    }

    /** The question's Import: [mode] is the picked choice, null for a plain confirmation. */
    fun answerImportAsk(mode: com.parachord.shared.playlist.PlaylistUpdateMode?) {
        val ask = _pendingImportAsk.value ?: return
        _pendingImportAsk.value = null
        viewModelScope.launch {
            runImport(ask.url, mode?.let { it == com.parachord.shared.playlist.PlaylistUpdateMode.AUTO }, ask.fromImportField, ask.onSuccess)
        }
    }

    /** The question's Cancel: nothing is imported. */
    fun cancelImportAsk() {
        _pendingImportAsk.value = null
    }

    private suspend fun runImport(url: String, autoUpdate: Boolean?, fromImportField: Boolean, onSuccess: (String) -> Unit) {
        _importLoading.value = true
        try {
            val result = playlistImportManager.importFromUrl(url, autoUpdate = autoUpdate)
            _importLoading.value = false
            onSuccess(result.playlistId)
            _toastEvents.emit("Imported '${result.playlistName}' (${result.trackCount} tracks)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            _importLoading.value = false
            throw e
        } catch (e: Exception) {
            _importLoading.value = false
            val message = com.parachord.shared.playlist.PlaylistUpdateCopy.importFailed(e)
            // The import field shows it in its dialog; a link has nowhere but a toast.
            if (fromImportField) _importError.value = message else _toastEvents.emit(message)
        }
    }

    fun importPlaylistFromFile(content: String, filename: String?, onSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _importLoading.value = true
            _importError.value = null
            try {
                val result = playlistImportManager.importFromXspfContent(content, filename)
                _importLoading.value = false
                onSuccess(result.playlistId)
                _toastEvents.emit("Imported '${result.playlistName}' (${result.trackCount} tracks)")
            } catch (e: Exception) {
                _importLoading.value = false
                _importError.value = e.message ?: "Import failed"
            }
        }
    }

    fun clearImportError() {
        _importError.value = null
    }

    // ── Listen Along (ListenAlongManager, #611) ──

    // The session lives in [ListenAlongManager], as long as the process (#611):
    // Back closing this screen no longer ends it. This only observes it.
    val listenAlongFriend: StateFlow<FriendEntity?> = listenAlongManager.friend

    /** Toast events for the Activity to observe and show. */
    private val _toastEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>()
    val toastEvents = _toastEvents

    /** Navigation events for the Activity (e.g., open Settings for Apple Music sign-in). */
    private val _navigateToSettings = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
    val navigateToSettings = _navigateToSettings

    init {
        // Observe Apple Music sign-in required events
        viewModelScope.launch {
            musicKitBridge.signInRequired.collect {
                _toastEvents.emit(APPLE_MUSIC_SIGN_IN_MESSAGE)
                _navigateToSettings.emit(Unit)
            }
        }
        // The app's own Apple Music key expired — NOT a user sign-in problem.
        // Deliberately does not send the user to Settings: there is nothing
        // for them to do there, and routing them to a Connect button that
        // cannot succeed is exactly the loop this split fixes (Sept 2026).
        viewModelScope.launch {
            musicKitBridge.developerTokenExpired.collect {
                _toastEvents.emit("Apple Music key expired — update Parachord to restore it")
            }
        }
    }

    /** Shown dimmed as "YOUR QUEUE" in the queue sheet while listening along. */
    val listenAlongSuspendedQueue: StateFlow<List<TrackEntity>> = listenAlongManager.suspendedQueue

    /** While listening along: true when the friend is on a song we haven't
     *  played, so Now Playing's Next is enabled (catch up); false in sync. */
    val listenAlongFriendIsAhead: StateFlow<Boolean> = listenAlongManager.friendIsAhead

    init {
        // The session's messages show as toasts while this screen is up.
        viewModelScope.launch { listenAlongManager.messages.collect { _toastEvents.emit(it) } }
    }

    /** Catch up to the friend's song (Now Playing's Next while listening along). */
    fun advanceToFriend() = listenAlongManager.catchUp()

    /** Start listening along with [friend] (replaces any running session). */
    fun startListenAlong(friend: FriendEntity) = listenAlongManager.start(friend)

    /** The Listen Along toggle / stop button: the user's queue comes back. */
    fun stopListenAlong() = listenAlongManager.stop()

    /** A `parachord://` link takes over (see [ListenAlongManager.takeOver]). */
    fun listenAlongTakenOver(silently: Boolean) = listenAlongManager.takeOver(silently)

    // ── Unpin Friend ──────────────────────────────────────────────

    fun unpinFriend(friendId: String) {
        viewModelScope.launch {
            friendsRepository.pinFriend(friendId, false)
        }
    }

    // No onCleared teardown: playback and Listen Along belong to the playback
    // service (PlaybackService.onCreate connects the controller), not to this
    // screen. Releasing the controller here when Back closed the app stopped
    // the external engine's polling and its foreground, so the queue stopped
    // advancing and Android cut the app's network (#611).
}
