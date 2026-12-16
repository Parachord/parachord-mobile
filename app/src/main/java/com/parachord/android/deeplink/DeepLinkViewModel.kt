package com.parachord.android.deeplink

import android.net.Uri
import com.parachord.shared.platform.Log
import com.parachord.shared.deeplink.startsPlayback
import com.parachord.shared.deeplink.DeepLinkAction
import com.parachord.shared.deeplink.ChatPrompt
import com.parachord.shared.deeplink.controlLinkShouldToggle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.ai.AiChatService
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.repository.FriendsRepository
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.playback.QueueManager
import com.parachord.android.playlist.PlaylistImportManager
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

private const val TAG = "DeepLinkViewModel"

/**
 * Navigation events emitted by deep link processing.
 * MainActivity observes these and calls navController.navigate().
 */
sealed class DeepLinkNavEvent {
    data class Artist(val name: String) : DeepLinkNavEvent()
    data class Album(val title: String, val artist: String) : DeepLinkNavEvent()
    data class Playlist(val id: String) : DeepLinkNavEvent()
    /** A playlist link whose id isn't a saved playlist: a ListenBrainz weekly playlist (#977). */
    data class WeeklyPlaylist(val id: String) : DeepLinkNavEvent()
    /**
     * Import a playlist from a link, asking first how it updates (#689). The
     * activity hands it to `MainViewModel.importPlaylistLink`, which asks and
     * imports. [confirmsExternalLink] for `parachord://import`, which is
     * always confirmed, even for a link already imported.
     */
    data class ImportPlaylistLink(val url: String, val confirmsExternalLink: Boolean) : DeepLinkNavEvent()
    data object Home : DeepLinkNavEvent()
    data class Library(val tab: Int) : DeepLinkNavEvent()
    /** [tab] is a [com.parachord.shared.deeplink.HistoryLinkTab] segment; both are validated. */
    data class History(val tab: String? = null, val period: String? = null) : DeepLinkNavEvent()
    /** [id] is the saved friend's id; [tab] and [period] as for [History]. */
    data class Friend(val id: String, val tab: String? = null, val period: String? = null) : DeepLinkNavEvent()
    data object Recommendations : DeepLinkNavEvent()
    data object Charts : DeepLinkNavEvent()
    data object CriticalDarlings : DeepLinkNavEvent()
    data object Playlists : DeepLinkNavEvent()
    data object Settings : DeepLinkNavEvent()
    data class Search(val query: String?) : DeepLinkNavEvent()
    data class Chat(val prompt: String?) : DeepLinkNavEvent()

    /**
     * Acknowledgment toasts for slow operations (radio fetch, listen-along
     * lookup) opt into [longDuration]=true so they read as ~3.5s rather
     * than ~2s. Desktop uses a 30s clearing-on-event toast — Android Toast
     * doesn't support arbitrary durations or programmatic dismiss-on-event,
     * so we approximate via LENGTH_LONG. Future polish: convert to a
     * Compose Snackbar with explicit duration + clear-on-track-change.
     */
    data class Toast(
        val message: String,
        val longDuration: Boolean = false,
    ) : DeepLinkNavEvent()

    /**
     * `parachord://listen-along` resolved to a Friend (saved or
     * transient). MainActivity collects this and calls
     * `MainViewModel.startListenAlong(friend)`.
     *
     * Event-based dispatch is preferred over a direct callback: it
     * matches every other deeplink-driven nav transition, keeps the
     * ViewModel free of an Activity-scoped reference, and survives
     * recompositions cleanly.
     */
    data class StartListenAlong(val friend: com.parachord.shared.model.Friend) : DeepLinkNavEvent()
}

/**
 * A pending confirmation for a deep link action that needs user approval.
 * Matches the desktop's "An external link wants to..." dialog pattern.
 */
data class DeepLinkConfirmation(
    val title: String,
    val message: String,
    val action: DeepLinkAction,
)

class DeepLinkViewModel constructor(
    private val deepLinkHandler: DeepLinkHandler,
    private val externalLinkResolver: ExternalLinkResolver,
    private val playbackController: PlaybackController,
    private val playbackStateHolder: PlaybackStateHolder,
    private val queueManager: QueueManager,
    private val resolverManager: ResolverManager,
    private val resolverScoring: ResolverScoring,
    private val playlistImportManager: PlaylistImportManager,
    private val chatService: AiChatService,
    private val protocolPlayHandler: ProtocolPlayHandler,
    private val protocolPlayTeardown: com.parachord.shared.deeplink.ProtocolPlayTeardown,
    private val playRadioDispatcher: PlayRadioDispatcher,
    private val listenAlongDispatcher: ListenAlongDispatcher,
    private val friendsRepository: FriendsRepository,
    private val pluginManager: com.parachord.android.plugin.PluginManager,
    private val trackResolverCache: com.parachord.android.resolver.TrackResolverCache,
    private val lockedLinkNotifier: LockedLinkNotifier,
    private val playlistDao: com.parachord.android.data.db.dao.PlaylistDao,
) : ViewModel() {

    // Buffered Channel so cold-start navigation events (e.g. ACTION_APPLICATION_PREFERENCES
    // or a launch deep link) emitted before ParachordAppContent's collector subscribes
    // are queued rather than dropped.
    private val _navEvents = Channel<DeepLinkNavEvent>(Channel.BUFFERED)
    val navEvents: Flow<DeepLinkNavEvent> = _navEvents.receiveAsFlow()

    private val _pendingConfirmation = MutableStateFlow<DeepLinkConfirmation?>(null)
    val pendingConfirmation: StateFlow<DeepLinkConfirmation?> = _pendingConfirmation.asStateFlow()

    fun handleUri(uri: Uri) {
        val action = deepLinkHandler.parse(uri)
        // With the phone locked, Android won't let a link start playback (no
        // foreground, no network, no audio focus): ask to unlock instead, and
        // the notification opens this link again (#619 follow-up).
        if (action.startsPlayback() && lockedLinkNotifier.isLocked()) {
            lockedLinkNotifier.notifyUnlockToPlay(uri, action)
            return
        }
        // A play link searches before it plays; marked now, so the saved-queue
        // restore on a cold start doesn't land on top of it (#604).
        if (action.startsPlayback()) playbackController.noteLinkPlayRequested()
        // Actions that need user approval before executing
        val confirmation = buildConfirmation(action)
        if (confirmation != null) {
            _pendingConfirmation.value = confirmation
        } else {
            executeAction(action)
        }
    }

    /**
     * Home's Ask Shuffleupagus: the user typed (or picked) [prompt] in the app,
     * so it's queued as an in-app prompt and chat opens without the
     * "An external link wants to send this message to chat" confirmation.
     * Only this direct call sets the in-app origin; a `parachord://chat` link
     * always goes through [handleUri] and confirms (desktop's
     * `askShuffleupagus` / `origin: 'home'`).
     */
    fun handleInAppChatPrompt(prompt: String) {
        val text = ChatPrompt.cap(prompt)
        if (text.isBlank()) return
        chatService.setPendingChatPrompt(text, fromApp = true)
        viewModelScope.launch { _navEvents.send(DeepLinkNavEvent.Chat(text)) }
    }

    /** User confirmed the pending action. */
    fun confirmPendingAction() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        executeAction(pending.action)
    }

    /** User dismissed the confirmation dialog. */
    fun dismissPendingAction() {
        _pendingConfirmation.value = null
    }

    /**
     * Build a confirmation prompt for actions that need user approval.
     * Returns null for actions that can execute immediately (navigation, control, etc.).
     * Matches the desktop's "An external link wants to..." pattern.
     */
    private fun buildConfirmation(action: DeepLinkAction): DeepLinkConfirmation? {
        return when (action) {
            is DeepLinkAction.NavigateChat -> {
                val prompt = action.prompt
                if (prompt != null) {
                    DeepLinkConfirmation(
                        title = "Send to Chat",
                        message = "An external link wants to send this message to chat:\n\n\"${prompt.take(500)}\"",
                        action = action,
                    )
                } else null // No prompt → just navigate, no confirmation needed
            }
            is DeepLinkAction.QueueAdd -> DeepLinkConfirmation(
                title = "Add to Queue",
                message = "An external link wants to add a track to your queue:\n\n${action.artist} – ${action.title}",
                action = action,
            )
            is DeepLinkAction.QueueClear -> DeepLinkConfirmation(
                title = "Clear Queue",
                message = "An external link wants to clear your queue.",
                action = action,
            )
            is DeepLinkAction.ImportPlaylist -> DeepLinkConfirmation(
                title = "Import Playlist",
                message = "An external link wants to import a playlist from:\n\n${action.url}",
                action = action,
            )
            // No confirmation prompt for any `play/*` family action — they're
            // read-equivalent to clicking a Spotify/Apple Music share link
            // (local playback only, no library writes, easily reversed by
            // skip/pause). Dropped from the previously-prompted single-track
            // `Play` for consistency with `PlayAlbum`/`PlayPlaylist`/`PlayRadio`.
            // (Issue #120 item E.)
            else -> null
        }
    }

    private fun executeAction(action: DeepLinkAction) {
        viewModelScope.launch {
            when (action) {
                is DeepLinkAction.OAuthCallback -> { /* handled by OAuthManager in MainActivity */ }

                // ── Playback ──────────────────────────────────────────────

                is DeepLinkAction.Play -> {
                    // Resolve FIRST so we can decline the teardown if there's
                    // nothing to play — avoids tearing down the user's current
                    // context only to discover we have nothing to replace it
                    // with. (Mirrors desktop commit `71f9a4f`'s behavior.)
                    val sources = resolverManager.resolve(
                        "${action.artist} ${action.title}",
                        targetTitle = action.title,
                        targetArtist = action.artist,
                    )
                    val source = resolverScoring.selectBest(sources)
                    if (source == null) {
                        _navEvents.send(DeepLinkNavEvent.Toast("Could not find: ${action.artist} - ${action.title}"))
                    } else {
                        // Apply the same teardown sequence as play/album +
                        // play/playlist — exit spinoff, stop listen-along,
                        // clear queue. Without this, single-track `play`
                        // would inherit (and then immediately undo) the
                        // prior context. Per issue #120 item D and desktop
                        // parity rules.
                        protocolPlayTeardown.prepareForNewPlayback(endListenAlongSilently = false)
                        val trackEntity = TrackEntity(
                            id = source.url,
                            title = action.title,
                            artist = action.artist,
                            resolver = source.resolver,
                            sourceType = source.sourceType,
                            sourceUrl = source.url,
                            spotifyId = source.spotifyId,
                            spotifyUri = source.spotifyUri,
                            soundcloudId = source.soundcloudId,
                            appleMusicId = source.appleMusicId,
                        )
                        playbackController.playTrack(trackEntity)
                    }
                }

                is DeepLinkAction.Control -> {
                    when (action.action) {
                        "pause", "resume", "play" ->
                            if (controlLinkShouldToggle(action.action, playbackStateHolder.state.value.isPlaying)) {
                                playbackController.togglePlayPause()
                            }
                        "skip", "next" -> playbackController.skipNext()
                        "previous" -> playbackController.skipPrevious()
                    }
                }

                is DeepLinkAction.QueueAdd -> {
                    val sources = resolverManager.resolve(
                        "${action.artist} ${action.title}",
                        targetTitle = action.title,
                        targetArtist = action.artist,
                        // The link's album breaks a tie between recordings that
                        // share artist and title (#719). `play/track` links carry
                        // no album (desktop parachord#1258 leaves them so).
                        album = action.album,
                    )
                    val source = resolverScoring.selectBest(sources)
                    if (source != null) {
                        val trackEntity = TrackEntity(
                            id = source.url,
                            title = action.title,
                            artist = action.artist,
                            album = action.album,
                            resolver = source.resolver,
                            sourceType = source.sourceType,
                            sourceUrl = source.url,
                            spotifyId = source.spotifyId,
                            spotifyUri = source.spotifyUri,
                            soundcloudId = source.soundcloudId,
                            appleMusicId = source.appleMusicId,
                        )
                        queueManager.addToQueue(listOf(trackEntity))
                        _navEvents.send(DeepLinkNavEvent.Toast("Added to queue: ${action.title}"))
                    } else {
                        _navEvents.send(DeepLinkNavEvent.Toast("Could not find: ${action.artist} - ${action.title}"))
                    }
                }

                is DeepLinkAction.QueueClear -> {
                    queueManager.clearQueue()
                    _navEvents.send(DeepLinkNavEvent.Toast("Queue cleared"))
                }

                is DeepLinkAction.Shuffle -> {
                    // Through the controller, so a spinoff or Listen Along
                    // refuses it (shared shuffleAllowed) like the button does.
                    if (playbackController.setShuffle(action.enabled)) {
                        _navEvents.send(DeepLinkNavEvent.Toast("Shuffle ${if (action.enabled) "on" else "off"}"))
                    } else {
                        _navEvents.send(DeepLinkNavEvent.Toast(com.parachord.shared.playback.PlaybackMessages.SHUFFLE_UNAVAILABLE))
                    }
                }

                is DeepLinkAction.Volume -> {
                    // Volume control not available on Android (media volume is system-level)
                    Log.d(TAG, "Volume deep link ignored on Android (level=${action.level})")
                }

                // ── Navigation ────────────────────────────────────────────

                is DeepLinkAction.NavigateHome -> _navEvents.send(DeepLinkNavEvent.Home)

                is DeepLinkAction.NavigateArtist -> _navEvents.send(DeepLinkNavEvent.Artist(action.name))

                is DeepLinkAction.NavigateAlbum -> _navEvents.send(DeepLinkNavEvent.Album(action.title, action.artist))

                is DeepLinkAction.NavigateLibrary -> {
                    val tab = when (action.tab) {
                        "albums" -> 1
                        "artists" -> 2
                        else -> 0
                    }
                    _navEvents.send(DeepLinkNavEvent.Library(tab))
                }

                is DeepLinkAction.NavigateHistory ->
                    _navEvents.send(DeepLinkNavEvent.History(action.tab?.segment, action.period))

                // A desktop link names the friend by username (#470).
                is DeepLinkAction.NavigateFriend -> {
                    val friend = friendsRepository.findFriendForLink(action.id)
                    _navEvents.send(
                        if (friend == null) DeepLinkNavEvent.Toast("Friend not found: ${action.id}")
                        else DeepLinkNavEvent.Friend(friend.id, action.tab?.segment, action.period)
                    )
                }

                is DeepLinkAction.NavigateRecommendations -> _navEvents.send(DeepLinkNavEvent.Recommendations)

                is DeepLinkAction.NavigateCharts -> _navEvents.send(DeepLinkNavEvent.Charts)

                is DeepLinkAction.NavigateCriticalDarlings -> _navEvents.send(DeepLinkNavEvent.CriticalDarlings)

                is DeepLinkAction.NavigatePlaylists -> _navEvents.send(DeepLinkNavEvent.Playlists)

                // A saved playlist opens its page; any other id is a weekly playlist (as iOS's
                // navPlaylist, #977).
                is DeepLinkAction.NavigatePlaylist -> _navEvents.send(
                    if (playlistDao.getById(action.id) != null) DeepLinkNavEvent.Playlist(action.id)
                    else DeepLinkNavEvent.WeeklyPlaylist(action.id),
                )

                is DeepLinkAction.NavigateSettings -> _navEvents.send(DeepLinkNavEvent.Settings)

                is DeepLinkAction.NavigateSearch -> _navEvents.send(DeepLinkNavEvent.Search(action.query))

                is DeepLinkAction.NavigateChat -> {
                    if (action.prompt != null) {
                        chatService.setPendingChatPrompt(action.prompt)
                    }
                    _navEvents.send(DeepLinkNavEvent.Chat(action.prompt))
                }

                // ── Import ────────────────────────────────────────────────

                is DeepLinkAction.ImportPlaylist ->
                    _navEvents.send(DeepLinkNavEvent.ImportPlaylistLink(action.url, confirmsExternalLink = true))

                // ── External URL lookups ──────────────────────────────────

                is DeepLinkAction.SpotifyTrack -> resolveAndPlaySpotifyTrack(action.trackId)
                is DeepLinkAction.SpotifyAlbum -> resolveAndNavigateSpotifyAlbum(action.albumId)
                is DeepLinkAction.SpotifyPlaylist -> resolveAndNavigateSpotifyPlaylist(action.playlistId)
                is DeepLinkAction.SpotifyArtist -> resolveAndNavigateSpotifyArtist(action.artistId)
                is DeepLinkAction.AppleMusicSong -> resolveAndPlayAppleMusicSong(action.songId)
                is DeepLinkAction.AppleMusicAlbum -> resolveAndNavigateAppleMusicAlbum(action.albumId)
                is DeepLinkAction.AppleMusicPlaylist -> _navEvents.send(
                    DeepLinkNavEvent.ImportPlaylistLink(
                        "https://music.apple.com/us/playlist/imported/${action.playlistId}",
                        confirmsExternalLink = false,
                    ),
                )

                is DeepLinkAction.Unknown -> playPluginLink(action.uri)

                // ── Protocol play surface (#120 Phase 2) ──
                is DeepLinkAction.PlayAlbum -> dispatchProtocolPlay(action)
                is DeepLinkAction.PlayPlaylist -> dispatchProtocolPlay(action)

                // ── Phase 3 (#121) ──
                is DeepLinkAction.PlayRadio -> dispatchPlayRadio(action)
                is DeepLinkAction.ListenAlong -> dispatchListenAlong(action)
            }
        }
    }

    // ── Protocol play dispatch (#120) ────────────────────────────────

    /**
     * Dispatch a `parachord://play/album` action through the
     * [ProtocolPlayHandler] and surface the result as a toast.
     *
     * Overloaded for [DeepLinkAction.PlayPlaylist] below — same shape,
     * different handler entry point. Kept as separate methods so the
     * sealed-class match in [executeAction] doesn't have to upcast.
     */
    private suspend fun dispatchProtocolPlay(action: DeepLinkAction.PlayAlbum) {
        when (val r = protocolPlayHandler.handle(action)) {
            is ProtocolPlayResult.Started -> _navEvents.send(
                DeepLinkNavEvent.Toast("Playing ${r.displayName} (${r.trackCount} tracks)")
            )
            is ProtocolPlayResult.Failed -> _navEvents.send(DeepLinkNavEvent.Toast(r.reason))
        }
    }

    private suspend fun dispatchProtocolPlay(action: DeepLinkAction.PlayPlaylist) {
        when (val r = protocolPlayHandler.handle(action)) {
            is ProtocolPlayResult.Started -> _navEvents.send(
                DeepLinkNavEvent.Toast("Playing ${r.displayName} (${r.trackCount} tracks)")
            )
            is ProtocolPlayResult.Failed -> _navEvents.send(DeepLinkNavEvent.Toast(r.reason))
        }
    }

    /**
     * Dispatch a `parachord://play/radio` action through
     * [PlayRadioDispatcher] and surface the result as a toast.
     *
     * The acknowledgment toast ("Building radio…") fires BEFORE the
     * dispatcher runs since Mode C URL fetch can take seconds and the
     * user needs feedback within ~500ms. Mode B doesn't need a follow-up
     * toast (the banner shows the radio name); Mode C reports the track
     * count once the pool is built.
     */
    private suspend fun dispatchPlayRadio(action: DeepLinkAction.PlayRadio) {
        _navEvents.send(DeepLinkNavEvent.Toast("Building radio…", longDuration = true))
        when (val r = playRadioDispatcher.dispatch(action)) {
            is PlayRadioResult.StartedModeB -> {
                // Mode B doesn't need a follow-up toast — the banner shows
                // the radio name. (The acknowledgment above is enough.)
            }
            is PlayRadioResult.StartedModeC -> _navEvents.send(
                // No track count — radio stations are seeded with a small
                // initial pool and refill on the fly, so "(5 tracks)" would
                // misrepresent the station as a fixed-length playlist.
                DeepLinkNavEvent.Toast("Playing ${r.displayName}")
            )
            // No seed for an artist-only link (#397): desktop's exact wording, and
            // the dispatcher returned before clearing the queue.
            is PlayRadioResult.NoSeed -> _navEvents.send(
                DeepLinkNavEvent.Toast(com.parachord.shared.playback.noSpinoffSeedMessage(r.artist))
            )
            is PlayRadioResult.Failed -> _navEvents.send(
                DeepLinkNavEvent.Toast("Radio failed: ${r.reason}")
            )
        }
    }

    /**
     * Dispatch a `parachord://listen-along` action through
     * [ListenAlongDispatcher]. Acknowledgment toast fires immediately
     * (per issue #121's "UX polish" addendum — feedback within ~500ms
     * of the deeplink) so the user sees something even if the local
     * lookup misses and we have to round-trip the now-playing API.
     */
    private suspend fun dispatchListenAlong(action: DeepLinkAction.ListenAlong) {
        _navEvents.send(DeepLinkNavEvent.Toast("Catching up to ${action.user}…", longDuration = true))
        when (val r = listenAlongDispatcher.dispatch(action)) {
            is ListenAlongResult.Started -> {
                // MainActivity collects this and calls
                // mainViewModel.startListenAlong(friend), which
                // replaces any active session before starting the new
                // loop — the swap is atomic.
                _navEvents.send(DeepLinkNavEvent.StartListenAlong(r.friend))
            }
            is ListenAlongResult.NotPlaying -> {
                val serviceLabel = when (r.service) {
                    "lastfm" -> "Last.fm"
                    "listenbrainz" -> "ListenBrainz"
                    else -> r.service
                }
                _navEvents.send(
                    DeepLinkNavEvent.Toast("${r.username} is not currently listening on $serviceLabel")
                )
            }
            is ListenAlongResult.Failed -> _navEvents.send(
                DeepLinkNavEvent.Toast("Listen along failed: ${r.reason}")
            )
        }
    }

    // ── External URL resolution ──────────────────────────────────────

    /**
     * A web link no built-in parser knows: the plugin whose `urlPatterns`
     * claim it looks it up (#502, desktop parachord#1219), so a new service
     * needs only its `.axe`. The link's own source is kept (for SoundCloud,
     * the only one it gets without a sign-in), the other resolvers resolve the
     * track as usual, and the user's source order picks what plays.
     */
    private suspend fun playPluginLink(uri: String) {
        val linked = if (uri.startsWith("https://") || uri.startsWith("http://")) {
            com.parachord.shared.deeplink.PluginTrackLink.lookup(pluginManager, uri)
        } else {
            null
        }
        if (linked == null) {
            Log.w(TAG, "Unknown deep link: $uri")
            return
        }
        val track = linked.track
        val report = try {
            resolverManager.resolveReport(
                "${track.title} ${track.artist}",
                targetTitle = track.title,
                targetArtist = track.artist,
                // The linked track's own album breaks a tie between recordings
                // that share artist and title (#719).
                album = track.album,
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Resolving the linked track '${track.title}' failed: ${e.message}")
            null
        }
        val others = report?.sources.orEmpty()
        val sources = others.filter { it.resolver != linked.source?.resolver } + listOfNotNull(linked.source)
        // Resolvers that couldn't answer are asked again later (#566).
        if (sources.isNotEmpty()) {
            trackResolverCache.putSources(
                track.title, track.artist, sources, report?.failed,
                album = track.album, isrc = track.isrc, mbid = track.recordingMbid,
            )
        }
        Log.d(TAG, "Linked track '${track.title}' by ${track.artist} from ${linked.source?.resolver}; sources ${sources.map { it.resolver }}")
        playbackController.playTrack(track)
    }

    private suspend fun resolveAndPlaySpotifyTrack(trackId: String) {
        val result = externalLinkResolver.resolveSpotifyTrack(trackId)
        if (result != null) {
            playbackController.playTrack(result.track)
        } else {
            _navEvents.send(DeepLinkNavEvent.Toast("Could not load Spotify track"))
        }
    }

    private suspend fun resolveAndNavigateSpotifyAlbum(albumId: String) {
        val result = externalLinkResolver.resolveSpotifyAlbum(albumId)
        if (result != null) {
            _navEvents.send(DeepLinkNavEvent.Album(result.title, result.artist))
        } else {
            _navEvents.send(DeepLinkNavEvent.Toast("Could not load Spotify album"))
        }
    }

    /** A Spotify playlist link opened in Parachord imports it, asking first how it updates (#689). */
    private suspend fun resolveAndNavigateSpotifyPlaylist(playlistId: String) {
        _navEvents.send(DeepLinkNavEvent.ImportPlaylistLink("https://open.spotify.com/playlist/$playlistId", confirmsExternalLink = false))
    }

    private suspend fun resolveAndNavigateSpotifyArtist(artistId: String) {
        Log.d(TAG, "Resolving Spotify artist: $artistId")
        val result = externalLinkResolver.resolveSpotifyArtist(artistId)
        if (result != null) {
            Log.d(TAG, "Resolved Spotify artist '$artistId' → '${result.name}'")
            _navEvents.send(DeepLinkNavEvent.Artist(result.name))
        } else {
            Log.w(TAG, "Failed to resolve Spotify artist '$artistId'")
            _navEvents.send(DeepLinkNavEvent.Toast("Could not load Spotify artist. Make sure Spotify is connected in Settings."))
        }
    }

    private suspend fun resolveAndPlayAppleMusicSong(songId: String) {
        val result = externalLinkResolver.resolveAppleMusicSong(songId)
        if (result != null) {
            playbackController.playTrack(result.track)
        } else {
            _navEvents.send(DeepLinkNavEvent.Toast("Could not load Apple Music song"))
        }
    }

    private suspend fun resolveAndNavigateAppleMusicAlbum(albumId: String) {
        val result = externalLinkResolver.resolveAppleMusicAlbum(albumId)
        if (result != null) {
            _navEvents.send(DeepLinkNavEvent.Album(result.title, result.artist))
        } else {
            _navEvents.send(DeepLinkNavEvent.Toast("Could not load Apple Music album"))
        }
    }
}
