package com.parachord.android.playback

import com.parachord.shared.playback.LISTEN_ALONG_CONTEXT
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.parachord.shared.platform.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player.Commands
import androidx.media3.common.Timeline
import com.parachord.android.data.db.entity.TrackEntity
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.parachord.android.R
import com.parachord.android.playback.handlers.SpotifyPlaybackHandler
import com.parachord.shared.car.CarBrowse
import com.parachord.shared.car.CarIds
import com.parachord.shared.car.CarItem
import com.parachord.shared.car.CarItemKind
import com.parachord.shared.car.CarNowPlayingButton
import com.parachord.shared.car.carNowPlayingButtons
import com.parachord.shared.playback.QueueManager
import org.koin.android.ext.android.inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

/**
 * Foreground service that manages audio playback via ExoPlayer and exposes a
 * MediaLibrarySession for lock-screen controls, Bluetooth, and Android Auto.
 *
 * Extends [MediaLibraryService] (rather than plain MediaSessionService) so the
 * app registers as a browsable media app with Android Auto. The browse tree
 * (Playlists, Loved Songs, Collection Radio) comes from the shared `CarBrowse`,
 * which CarPlay draws too; the user's actual audio routes through their
 * preferred channel (Bluetooth, Auto audio). See [LibraryCallback].
 *
 * Uses a unified notification style for both ExoPlayer (local/SoundCloud) and
 * external (Spotify/Apple Music) playback so the notification tray always looks
 * the same regardless of playback source.
 *
 * During external playback, ExoPlayer isn't actively playing so
 * MediaSessionService won't automatically keep the foreground notification.
 * We handle this by explicitly calling [startForeground] with a persistent
 * notification, preventing Android from killing the process.
 */
/**
 * Tracks whether ExoPlayer is still in initial pre-play buffering for the current
 * media item so `FastFailPrePlayLoadErrorHandlingPolicy` fast-fails pre-play loads
 * without weakening mid-track retry resilience once playback reaches `STATE_READY`
 * or `isPlaying = true`.
 */
internal class PrePlayTracker : Player.Listener {
    private val prePlay = java.util.concurrent.atomic.AtomicBoolean(true)

    val isPrePlay: Boolean get() = prePlay.get()

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        prePlay.set(true)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_IDLE -> prePlay.set(true)
            Player.STATE_READY -> prePlay.set(false)
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) prePlay.set(false)
    }
}

class PlaybackService : MediaLibraryService() {

    private val spotifyHandler: SpotifyPlaybackHandler by inject()
    private val playbackController: PlaybackController by inject()
    private val stateHolder: PlaybackStateHolder by inject()
    private val queueManager: QueueManager by inject()
    private val carBrowse: CarBrowse by inject()
    private val carVoice: com.parachord.shared.car.CarVoice by inject()
    private val SWALLOW_PLAY_WINDOW_MS = 1_500L
    private val pluginManager: com.parachord.shared.plugin.PluginManager by inject()
    private val pluginSyncService: com.parachord.shared.plugin.PluginSyncService by inject()
    private val libraryRepository: com.parachord.shared.repository.LibraryRepository by inject()
    private val friendsRepository: com.parachord.shared.repository.FriendsRepository by inject()
    private val metadataService: com.parachord.shared.metadata.MetadataService by inject()
    private val trackResolverCache: com.parachord.android.resolver.TrackResolverCache by inject()
    private val settingsStore: com.parachord.shared.settings.SettingsStore by inject()
    private val pluginStatusStore: com.parachord.shared.plugin.PluginStatusStore by inject()
    private val listenAlongManager: ListenAlongManager by inject()
    private val pluginDrmSessions: com.parachord.android.playback.drm.PluginDrmSessions by inject()
    private val pluginDrmJs: com.parachord.android.playback.drm.PluginDrmJs by inject()
    private val exoPlayerStreamCache: com.parachord.android.playback.cache.ExoPlayerStreamCache by inject()

    private var mediaSession: MediaLibrarySession? = null
    private var player: ExoPlayer? = null
    private var forwardingPlayer: ExternalPlaybackForwardingPlayer? = null
    /**
     * The service holds the foreground itself and Media3's notification
     * updates aren't passed on: during external playback
     * ([promoteToForeground]), and from a local track's end to the next
     * track ([keepForegroundAcrossLocalTrackEnd]).
     */
    private var isExternalForeground = false

    /** Lets go of a foreground the service holds with nothing using it ([startForegroundHoldWatchdog]). */
    private var foregroundHoldWatchdog: Job? = null

    /**
     * Last external-playback duration we pushed a metadata refresh for. External
     * handlers report duration via polling ~1s after a track starts; when it
     * changes we re-fire onMediaMetadataChanged so Auto re-reads getDuration()
     * (see [ExternalPlaybackForwardingPlayer.publishMetadataRefresh]).
     */
    private var lastPublishedDurationMs = 0L

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateObserverJob: Job? = null
    private var queueSnapshotJob: Job? = null
    /** True once HomeSources reports no library music, no folder, and no connected account-backed service. */
    private val carNeedsSetupState = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Incremented for every browse tap or voice request so a stale failed tap never clears a newer play. */
    private val browseTapGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Browse-tile metadata cache (mediaId → title/subtitle), populated whenever
     * we serve a playable tile to Android Auto. When Auto later dispatches a
     * play command via onSetMediaItems it hands back only the bare mediaId — not
     * the tile's metadata — so [silencePlaceholderFor] looks the real
     * title/subtitle up here to build a VALID synchronous placeholder. Without
     * it, the placeholder has empty metadata and Auto's GH.MediaPlaybackMonitor
     * rejects the session ("Invalid metadata, no title and subtitle"), reverting
     * the head unit to browse before PlaybackController's async real metadata
     * lands — a race we lose specifically when the phone is locked and the
     * foreground-service promotion is contended. ConcurrentHashMap because
     * tile builders run on Media3 binder threads.
     */
    private val browseTileMetadata =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String, String?>>()

    /**
     * Pause playback when an audio output device disconnects (Bluetooth,
     * wired headset). Standard music player behavior — prevents audio from
     * blasting through the phone speaker unexpectedly.
     *
     * ExoPlayer handles this automatically when playing directly (via
     * handleAudioFocus), but during external playback ExoPlayer plays
     * silence with handleAudioFocus=false, so we need an explicit receiver.
     */
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                // Use pause() — never togglePlayPause() — because the noisy
                // broadcast fires on every output-route change (BT off, wired
                // unplug), even when the user already paused. A toggle here
                // would resume playback through the phone speaker as soon as
                // the Bluetooth speaker disconnected. pause() no-ops when
                // already paused, which is the correct behavior.
                Log.d(TAG, "Audio becoming noisy (device disconnected) — pausing playback")
                playbackController.pause()
            }
        }
    }
    private var noisyReceiverRegistered = false

    /** Cached artwork bitmap for the current notification. */
    private var currentArtworkUrl: String? = null
    private var currentArtworkBitmap: Bitmap? = null

    /**
     * The playing track's artwork as compact 256px JPEG bytes (url → bytes),
     * published into the session's [androidx.media3.common.MediaMetadata] for
     * Bluetooth AVRCP and legacy controllers that read `METADATA_KEY_ALBUM_ART`,
     * while pre-warming [MediaArtworkProvider]'s disk cache for AAOS's
     * `content://` `ALBUM_ART_URI` path. Written by the artwork observer below
     * ([queueSnapshotJob]'s combine re-emits when it changes).
     */
    private val sessionArtworkData = kotlinx.coroutines.flow.MutableStateFlow<Pair<String?, ByteArray?>>(null to null)

    companion object {
        /**
         * The service's session as a compat token — set when the session is
         * built and cleared in [onDestroy].
         */
        @Volatile
        var sessionCompatToken: android.support.v4.media.session.MediaSessionCompat.Token? = null
            private set

        private const val TAG = "PlaybackService"
        private const val NOTIFICATION_ID = 1337
        private const val CHANNEL_ID = "parachord_playback"
        private const val ARTWORK_SIZE = 256
        private const val SETUP_SETTINGS_REQUEST_CODE = 1001
        private const val LIBRARY_ROOT_ID = CarIds.ROOT

        // Browse-tree ids (root, folders, playlists, loved songs, Collection
        // Radio) are defined once in the shared CarIds and served by CarBrowse.

        /**
         * MediaId prefix for tracks returned by Auto search. The integer
         * suffix is an index into the in-memory [searchResultsCache] kept on
         * the LibraryCallback. On tap, the LibraryCallback looks up the
         * cached [TrackSearchResult] and dispatches playback through the
         * resolver pipeline (PlaybackController handles on-the-fly resolve).
         */
        private const val SEARCH_TRACK_PREFIX = "search-track:"

        /** Intent actions sent by PlaybackController to manage foreground state. */
        const val ACTION_EXTERNAL_PLAYBACK_START = "com.parachord.android.EXTERNAL_PLAYBACK_START"
        const val ACTION_EXTERNAL_PLAYBACK_STOP = "com.parachord.android.EXTERNAL_PLAYBACK_STOP"
        const val ACTION_EXTERNAL_MODE_ON = "com.parachord.android.EXTERNAL_MODE_ON"
        const val ACTION_EXTERNAL_MODE_OFF = "com.parachord.android.EXTERNAL_MODE_OFF"
        /** Pause/resume the underlying ExoPlayer directly (bypasses ForwardingPlayer). */
        const val ACTION_SILENCE_PAUSE = "com.parachord.android.SILENCE_PAUSE"
        const val ACTION_SILENCE_RESUME = "com.parachord.android.SILENCE_RESUME"
        const val EXTRA_TRACK_TITLE = "track_title"
        const val EXTRA_TRACK_ARTIST = "track_artist"
        const val EXTRA_TRACK_ARTWORK_URL = "track_artwork_url"

        /** Notification action intents for playback controls. */
        const val ACTION_PLAY_PAUSE = "com.parachord.android.ACTION_PLAY_PAUSE"

        /** A MEDIA_PLAY_FROM_SEARCH intent the app's activity received: the voice request's query and extras ride along. */
        const val ACTION_VOICE_SEARCH = "com.parachord.android.ACTION_VOICE_SEARCH"
        const val EXTRA_VOICE_QUERY = "voice_query"
        const val EXTRA_VOICE_EXTRAS = "voice_extras"
        const val ACTION_SKIP_NEXT = "com.parachord.android.ACTION_SKIP_NEXT"
        const val ACTION_SKIP_PREVIOUS = "com.parachord.android.ACTION_SKIP_PREVIOUS"

        /** Session command behind the heart on Android Auto's now-playing screen. */
        const val COMMAND_TOGGLE_LOVE = "com.parachord.android.TOGGLE_LOVE"

        /** Session command behind the Spinoff button beside the heart. */
        const val COMMAND_TOGGLE_SPINOFF = "com.parachord.android.TOGGLE_SPINOFF"

        /** Session command behind the Source button: play from the next source. */
        const val COMMAND_NEXT_SOURCE = "com.parachord.android.NEXT_SOURCE"

        /** Session command behind the car's Shuffle button (Parachord's shuffle). */
        const val COMMAND_TOGGLE_SHUFFLE = "com.parachord.android.TOGGLE_SHUFFLE"
    }

    private val toggleLoveCommand = SessionCommand(COMMAND_TOGGLE_LOVE, Bundle.EMPTY)
    private val toggleSpinoffCommand = SessionCommand(COMMAND_TOGGLE_SPINOFF, Bundle.EMPTY)
    private val nextSourceCommand = SessionCommand(COMMAND_NEXT_SOURCE, Bundle.EMPTY)
    private val toggleShuffleCommand = SessionCommand(COMMAND_TOGGLE_SHUFFLE, Bundle.EMPTY)

    /**
     * What the custom buttons show: whether the playing track is in the
     * collection (null when nothing is playing, and then no buttons; same
     * title+artist match as the app's heart), and the spinoff state.
     */
    private data class MediaButtonsState(
        val loved: Boolean?,
        val spinoffMode: Boolean,
        val spinoffAvailable: Boolean?,
        val spinoffLoading: Boolean,
        /** The playing source's resolver, and every resolver that can play the track, in the user's order. */
        val source: String? = null,
        val switchable: List<String> = emptyList(),
        /** Shuffle's state, null while it can't change (a spinoff, Listen Along). */
        val shuffle: Boolean? = null,
    )

    @Volatile private var mediaButtonsState = MediaButtonsState(null, false, null, false)

    /**
     * The buttons for Android Auto and the system media controls ([carNowPlayingButtons]):
     * the heart, filled when the playing track is in the collection, and
     * Spinoff, which starts a spinoff from the playing track or ends the
     * running one, like the Spinoff button on the phone's Now Playing screen.
     * Auto and the platform controls read the custom icon resource; Media3
     * controllers use the icon constant.
     */
    private fun customLayoutFor(state: MediaButtonsState): List<CommandButton> =
        // No Source button here: Android Auto has three slots and Shuffle needs
        // one; the playing source is a line under the artist instead.
        carNowPlayingButtons(
            state.loved, state.spinoffMode, state.spinoffAvailable, state.spinoffLoading, switchableSources = 0,
            shuffle = state.shuffle,
        ).map { button ->
            when (button) {
                CarNowPlayingButton.LOVE, CarNowPlayingButton.UNLOVE -> {
                    val loved = button == CarNowPlayingButton.UNLOVE
                    CommandButton.Builder(
                        if (loved) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
                    )
                        .setCustomIconResId(if (loved) R.drawable.ic_auto_heart_filled else R.drawable.ic_auto_heart_outline)
                        .setDisplayName(if (loved) "Remove from Collection" else "Add to Collection")
                        .setSessionCommand(toggleLoveCommand)
                        .build()
                }
                CarNowPlayingButton.SPINOFF, CarNowPlayingButton.END_SPINOFF -> {
                    val active = button == CarNowPlayingButton.END_SPINOFF
                    CommandButton.Builder(CommandButton.ICON_RADIO)
                        .setCustomIconResId(if (active) R.drawable.ic_auto_spinoff_active else R.drawable.ic_auto_spinoff)
                        .setDisplayName(if (active) "End Spinoff" else "Spinoff")
                        .setSessionCommand(toggleSpinoffCommand)
                        .build()
                }
                CarNowPlayingButton.SHUFFLE_OFF, CarNowPlayingButton.SHUFFLE_ON -> {
                    val on = button == CarNowPlayingButton.SHUFFLE_ON
                    CommandButton.Builder(if (on) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                        .setCustomIconResId(if (on) R.drawable.ic_auto_shuffle_on else R.drawable.ic_auto_shuffle_off)
                        .setDisplayName(if (on) "Shuffle off" else "Shuffle")
                        .setSessionCommand(toggleShuffleCommand)
                        .build()
                }
                CarNowPlayingButton.SOURCE -> {
                    val name = state.source?.let { com.parachord.shared.playback.resolverDisplayName(it) }
                    CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                        // The playing service's logo (desktop's), else the arrows.
                        .setCustomIconResId(sourceIconRes(state.source))
                        .setDisplayName(if (name != null) "Playing from $name" else "Next source")
                        .setSessionCommand(nextSourceCommand)
                        .build()
                }
            }
        }

    @android.annotation.SuppressLint("DiscouragedApi")
    private fun sourceIconRes(resolver: String?): Int {
        val id = resolver?.takeIf { r -> r.all { it.isLetterOrDigit() } }
            ?.let { resources.getIdentifier("ic_auto_source_$it", "drawable", packageName) } ?: 0
        return if (id != 0) id else R.drawable.ic_auto_source
    }

    /**
     * Play the track from its next source (shared [com.parachord.shared.car.carNextSource]),
     * through the phone's own switch: a pick that can't start leaves the playback
     * as it was and says so.
     */
    private fun nextSourceFromMediaButton() {
        val state = mediaButtonsState
        val next = com.parachord.shared.car.carNextSource(state.switchable, state.source) ?: return
        playbackController.switchSource(next)
    }

    /**
     * Start a spinoff from the playing track, or end the running one. A tap
     * while the pool is still being built is ignored, so it can't restart it.
     */
    private fun toggleSpinoffFromMediaButton() {
        if (stateHolder.state.value.spinoffLoading) return
        playbackController.toggleSpinoff()
    }

    /**
     * Add the playing track to the collection, or remove it, as the mini
     * player's heart does ([com.parachord.android.ui.MainViewModel.toggleCurrentTrackFavorite]):
     * the queued track as it is (never the service's reported metadata over its
     * ids, #721), and a sync-aware removal of the library row.
     */
    private fun toggleCurrentTrackLove() {
        val track = stateHolder.state.value.currentTrack ?: return
        serviceScope.launch {
            try {
                val loved = libraryRepository.isTrackInCollection(track).first()
                if (loved) libraryRepository.removeFromCollection(track)
                else libraryRepository.addToCollection(track)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Heart from media controls failed: ${e.message}")
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val prePlayTracker = PrePlayTracker()
        val exoPlayer = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // Plugin-supplied Widevine streams (capabilities.widevine): a
            // parachord-drm:// item plays the plugin's DASH manifest with its
            // licences, and its audio follows Playback Quality. Every other
            // item takes ExoPlayer's default path and choice, unchanged.
            .setMediaSourceFactory(
                com.parachord.android.playback.drm.PluginDrmMediaSourceFactory.create(
                    this, pluginDrmSessions, pluginDrmJs,
                    com.parachord.android.net.parachordUserAgent(com.parachord.android.BuildConfig.VERSION_NAME),
                    streamCache = exoPlayerStreamCache,
                    isPrePlay = { prePlayTracker.isPrePlay },
                ),
            )
            .setTrackSelector(com.parachord.android.playback.drm.PluginDrmTrackSelector(this, pluginDrmSessions))
            .build()
        player = exoPlayer
        // Track pre-play phase on ExoPlayer so FastFailPrePlayLoadErrorHandlingPolicy
        // only fast-fails initial buffering and delegates mid-track retries to default.
        exoPlayer.addListener(prePlayTracker)
        // Which plugin DRM session the player is on, the plugin's player events,
        // and the active audio format for Now Playing quality chip and car attribution.
        // Registered as BOTH Player.Listener and AnalyticsListener because ExoPlayer
        // reports decoder input format changes (onAudioInputFormatChanged) only to
        // AnalyticsListener.
        val drmTelemetry = com.parachord.android.playback.drm.PluginDrmTelemetry(
            player = exoPlayer,
            sessions = pluginDrmSessions,
            scope = serviceScope,
            onAudioFormat = { format, mediaId ->
                stateHolder.update {
                    copy(playingAudioFormat = format, playingAudioFormatMediaId = mediaId)
                }
            },
        )
        exoPlayer.addListener(drmTelemetry)
        exoPlayer.addAnalyticsListener(drmTelemetry)
        // Registered before the session, so it runs ahead of the session's
        // own listener and PlaybackController's: at a local track's end the
        // service is still in the foreground here.
        exoPlayer.addListener(foregroundKeeper)

        // Wrap ExoPlayer in a ForwardingPlayer that reports external playback
        // state (position, duration, artwork) to the MediaSession. During
        // external playback, the system media controls (notification shade,
        // lock screen) show correct progress and artwork instead of the
        // internal silence loop state.
        val wrapper = ExternalPlaybackForwardingPlayer(
            delegate = exoPlayer,
            playbackController = playbackController,
            stateHolder = stateHolder,
            artworkUriMapper = { url -> MediaArtworkProvider.uriFor(packageName, url) },
            callerIsExternalController = { callerIsExternal(mediaSession?.controllerForCurrentRequest?.packageName, packageName) },
            packageName = packageName,
            hasFormatDrawable = { name -> carFormatDrawableExists(resources, packageName, name) },
        )
        forwardingPlayer = wrapper

        mediaSession = MediaLibrarySession.Builder(this, wrapper, LibraryCallback())
            .setLibraryErrorReplicationMode(MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_FATAL)
            .build()
        sessionCompatToken = mediaSession?.sessionCompatToken

        // Unified notification provider — same look for ExoPlayer and external playback.
        setMediaNotificationProvider(UnifiedMediaNotificationProvider())

        // Pause on audio device disconnect (Bluetooth, wired headset)
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        registerReceiver(becomingNoisyReceiver, noisyFilter)
        noisyReceiverRegistered = true

        startStateObserver()

        // The controller, the queue restore and the playback observers
        // (queue saving, scrobbling, widget) start with the session, not only
        // when a phone screen opens: Android Auto can start the app with the
        // phone locked. See PlaybackController.connect.
        playbackController.connect()
        // Listen Along's hooks go in with the playback session, so a session
        // runs (and follows) with no phone screen (#611).
        listenAlongManager

        // Feed QueueManager snapshots + current-track changes into the
        // wrapper's synthetic timeline. Combines two flows so a change in
        // either side triggers a re-emit. Runs on Dispatchers.Main per
        // Media3 main-thread invariant — wrapper.updateQueueSnapshot fires
        // listeners synchronously.
        // The failed track's kept notification goes once that track isn't shown (#619).
        serviceScope.launch {
            stateHolder.state.map { it.currentTrack?.id to it.playbackError }.distinctUntilChanged().collect { (id, error) ->
                dropKeptNotificationIfStale(id, error)
            }
        }

        // A track that couldn't start (#446) or unconfigured setup state → the car screen's error.
        // Driven from a single combine so playerErrorOverride and setupErrorOverride never flicker
        // or stay stuck with ERROR_CODE_AUTHENTICATION_EXPIRED after setup completes.
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                carNeedsSetupState,
                stateHolder.state.map { (it.currentTrack != null) to it.playbackError }.distinctUntilChanged(),
            ) { needed, (hasTrack, message) ->
                Triple(needed, hasTrack, message)
            }.collect { (needed, hasTrack, message) ->
                val useSetup = com.parachord.shared.car.carErrorUsesSetupResolution(
                    needsSetup = needed,
                    hasCurrentTrack = hasTrack,
                    message = message,
                )
                val playerError = message?.let {
                    PlaybackException(
                        it,
                        /* cause = */ null,
                        if (useSetup) PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED
                        else PlaybackException.ERROR_CODE_REMOTE_ERROR,
                        if (useSetup) setupErrorExtras() else Bundle.EMPTY,
                    )
                }
                val setupError = if (
                    com.parachord.shared.car.carShouldShowSetupError(
                        needsSetup = needed,
                        hasCurrentTrack = hasTrack,
                        hasPlaybackError = message != null,
                    )
                ) setupPlaybackException() else null
                wrapper.syncErrorOverrides(playerError = playerError, setupError = setupError)
                if (!com.parachord.shared.car.carShouldReturnSetupBrowseError(
                        needsSetup = needed,
                        hasCurrentTrack = hasTrack,
                        isRecent = false,
                    )
                ) {
                    mediaSession?.clearReplicatedLibraryError()
                }
            }
        }

        // Parachord's repeat → the session's (lock screen, Android Auto). The
        // wrapper reports it from PlaybackState; this tells listeners it changed.
        serviceScope.launch {
            stateHolder.state.map { it.repeatMode }.distinctUntilChanged().collect {
                wrapper.publishRepeatMode()
            }
        }

        // An external engine starting, playing, stalling or pausing → the
        // session's state, so the car shows its spinner while a play loads
        // and Pause only once it plays (#677).
        serviceScope.launch {
            stateHolder.state.map { Triple(it.isPlaying, it.isBuffering, it.isStartingPlay) }.distinctUntilChanged().collect {
                wrapper.publishExternalPlaybackState()
            }
        }

        // Parachord's shuffle → the session's, the same way.
        serviceScope.launch {
            stateHolder.state.map { it.shuffleEnabled }.distinctUntilChanged().collect {
                wrapper.publishShuffleMode()
            }
        }

        // Settings → Auto changed what a tile does: the car reads Home, Recommendations
        // and their See all folders again.
        serviceScope.launch {
            settingsStore.carHomeTileTap.distinctUntilChanged().drop(1).collect {
                com.parachord.shared.car.carTileTapParents.forEach { parent ->
                    mediaSession?.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
                }
            }
        }

        // A friend's recent or top list that landed after their page was built.
        serviceScope.launch {
            org.koin.java.KoinJavaComponent.get<com.parachord.shared.car.CarChildrenChanges>(
                com.parachord.shared.car.CarChildrenChanges::class.java,
            ).changes.collect { mediaSession?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
        }

        // Home and Recommendations are read once when the car opens them, and on a cold start its
        // sources (the recommendations page, the history mixes, Home's feeds,
        // friends' now playing) arrive after that, so the car kept a short tab.
        // Tell it to read Home and Recommendations again whenever one of them
        // changes, at most every 2 s.
        serviceScope.launch {
            val recs: com.parachord.shared.repository.RecommendationsRepository = org.koin.java.KoinJavaComponent.get(
                com.parachord.shared.repository.RecommendationsRepository::class.java,
            )
            val mixes: com.parachord.shared.repository.HistoryMixesRepository = org.koin.java.KoinJavaComponent.get(
                com.parachord.shared.repository.HistoryMixesRepository::class.java,
            )
            val home: com.parachord.shared.home.HomeSources = org.koin.java.KoinJavaComponent.get(
                com.parachord.shared.home.HomeSources::class.java,
            )
            val friends: com.parachord.shared.db.dao.FriendDao = org.koin.java.KoinJavaComponent.get(
                com.parachord.shared.db.dao.FriendDao::class.java,
            )
            val collection: com.parachord.shared.library.CollectionRepository = org.koin.java.KoinJavaComponent.get(
                com.parachord.shared.library.CollectionRepository::class.java,
            )
            launch {
                com.parachord.shared.car.carRecommendationRefreshSignals(
                    page = recs.page,
                    weeklyCoverUpdates = carBrowse.recommendationCoverUpdates,
                ).collect {
                    com.parachord.shared.car.carRecommendationParents.forEach { parent ->
                        mediaSession?.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
                    }
                }
            }
            launch {
                com.parachord.shared.car.carHomeRefreshSignals(
                    mixes = mixes.mixes,
                    freshDrops = home.freshDrops,
                    criticalDarlings = home.criticalDarlings,
                    friends = friends.getAllFriends(),
                ).collect {
                    com.parachord.shared.car.carHomeParents.forEach { parent ->
                        mediaSession?.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
                    }
                }
            }
            launch {
                recs.configEpoch.drop(1).collect {
                    try {
                        home.refresh()
                        mixes.load(force = false)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "History mixes reload after config change failed: ${e.message}")
                    }
                }
            }
            launch {
                com.parachord.shared.car.carNeedsSetupFlow(home).collect { needed ->
                    val changed = carNeedsSetupState.value != needed
                    if (changed && !needed) {
                        val active = stateHolder.state.value.playbackError
                        if (active != null && wrapper.isShowingSetupResolvedError(active)) {
                            stateHolder.update { copy(playbackError = null) }
                        }
                    }
                    carNeedsSetupState.value = needed
                    if (changed) {
                        Log.i(TAG, "Car setup state changed: needsSetup=$needed")
                        com.parachord.shared.car.carSetupParents.forEach { parent ->
                            mediaSession?.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
                        }
                    }
                }
            }
            launch {
                com.parachord.shared.car.carRadioAvailableFlow(collection.songs, home.collectionTracks)
                    .drop(1)
                    .collect {
                        com.parachord.shared.car.carRadioAvailabilityParents.forEach { parent ->
                            mediaSession?.notifyChildrenChanged(parent, Int.MAX_VALUE, null)
                        }
                    }
            }
        }
        // Plugins, Recommendations, mixes, feeds, and friend activity warm only
        // when a car/headless session starts (AAOS in onCreate, Android Auto on
        // connect/root, or an external browse) — never on phone-only launches.
        if (com.parachord.shared.repository.shouldWarmCarOnServiceCreate(
                packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUTOMOTIVE),
            )
        ) {
            ensureCarWarmStarted()
        }

        // Keep the heart and Spinoff in step with the playing track, the
        // collection and the spinoff state, whichever changes (a heart or
        // Spinoff tapped in the app updates the car too).
        serviceScope.launch {
            val lovedFlow = stateHolder.state
                .map { it.currentTrack }
                .distinctUntilChangedBy { it?.let(com.parachord.shared.library.SavedSongs::heartKey) }
                .flatMapLatest { track ->
                    if (track == null) flowOf(null)
                    else libraryRepository.isTrackInCollection(track)
                }
            val spinoffFlow = stateHolder.state
                .map { Triple(it.spinoffMode, it.spinoffAvailable, it.spinoffLoading) }
                .distinctUntilChanged()
            // The sources that can play the track, as the phone's switcher offers them.
            val sourceFlow = combine(
                stateHolder.state.map { it.currentTrack }.distinctUntilChanged(),
                trackResolverCache.trackSources,
                settingsStore.getResolverOrderFlow(),
                pluginStatusStore.notPlaying,
            ) { track, sources, order, notPlaying ->
                if (track == null) null to emptyList()
                else {
                    val all = sources[com.parachord.android.resolver.trackKey(track.title, track.artist)].orEmpty()
                    track.resolver to com.parachord.shared.resolver.SourceReselection
                        .switchableSources(all, order, notPlaying).map { it.resolver }
                }
            }.distinctUntilChanged()
            val shuffleFlow = stateHolder.state
                .map { st ->
                    st.shuffleEnabled.takeIf {
                        com.parachord.shared.playback.shuffleAllowed(st.spinoffMode, st.playbackContext?.type)
                    }
                }
                .distinctUntilChanged()
            combine(lovedFlow, spinoffFlow, sourceFlow, shuffleFlow) { loved, (mode, available, loading), (source, switchable), shuffle ->
                MediaButtonsState(loved, mode, available, loading, source, switchable, shuffle)
            }
                .distinctUntilChanged()
                .collect { state ->
                    mediaButtonsState = state
                    mediaSession?.setCustomLayout(customLayoutFor(state))
                }
        }

        // Pre-warm MediaArtworkProvider's disk cache for the playing track's
        // cover and publish the JPEG bytes onto the session's MediaMetadata.
        // AAOS's car-media-common (Templates Host + CarLauncher) reads the
        // content:// artworkUri through MediaArtworkProvider.openFile (sharing
        // this cache and its per-key in-flight lock so only one fetch runs),
        // while Bluetooth AVRCP and legacy clients read the embedded bitmap.
        serviceScope.launch {
            combine(stateHolder.state, trackResolverCache.trackArtwork) { state, art ->
                state.effectiveArtwork(art)
            }
                .distinctUntilChanged()
                .collectLatest { url ->
                    if (url == null) {
                        sessionArtworkData.value = null to null
                        return@collectLatest
                    }
                    val bytes = withContext(Dispatchers.IO) {
                        try {
                            MediaArtworkProvider.getOrFetchEmbeddedBytes(this@PlaybackService, url)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    sessionArtworkData.value = url to bytes
                }
        }

        // The car shows the covers the phone does (#551): the current track's
        // by effectiveArtwork (the streaming service's cover, the track's own,
        // then its resolved sources'), the queue's by carArtworkFor. A spinoff
        // track comes from Last.fm with no cover of its own, so the car's card
        // showed the previous cover, then a blank one, until the artwork lookup
        // after the track started found one.
        queueSnapshotJob = serviceScope.launch {
            combine(
                queueManager.snapshot,
                stateHolder.state,
                trackResolverCache.trackArtwork,
                sessionArtworkData,
            ) { qs, state, trackArtwork, artworkData ->
                // The phone's Now Playing: the service's reported title, artist
                // and cover over the queued track (#721), so the car never shows
                // one song's names with another's cover.
                // A play starting shows the track asked for, from the tap on.
                val starting = state.startingTrack?.takeIf { state.isStartingPlay && it.id != state.currentTrack?.id }
                val current = starting?.let { it.copy(artworkUrl = carArtworkFor(it, trackArtwork)) }
                    ?: state.effectiveTrack?.let { it.copy(artworkUrl = state.effectiveArtwork(trackArtwork)) }
                // Gate on the active track, play/source transitions, external playback, and
                // ExoPlayer's loaded mediaId so a previous track's format never leaks across
                // async IPC windows or onto external players.
                val audioFormat = com.parachord.shared.car.effectiveCarAudioFormat(
                    playingFormat = state.playingAudioFormat,
                    currentTrackId = current?.id,
                    playerMediaId = exoPlayer.currentMediaItem?.mediaId,
                    isStartingPlay = state.isStartingPlay,
                    hasPendingSourcePick = state.pendingSourcePick != null,
                    isExternalPlayback = playbackController.isExternalPlaybackActive,
                )
                listOf(
                    current,
                    qs.upNext.map { it.copy(artworkUrl = carArtworkFor(it, trackArtwork)) },
                    // Car Now Playing format attribution (Spatial Audio / immersive formats).
                    audioFormat,
                    // Compact embedded artwork bytes (url → 256px JPEG) for
                    // Bluetooth AVRCP / legacy bitmap readers (AAOS reads the
                    // local content:// artworkUri from MediaArtworkProvider).
                    artworkData,
                )
            }
                .distinctUntilChanged()
                .collect { parts ->
                    @Suppress("UNCHECKED_CAST")
                    val artworkData = parts[3] as Pair<String?, ByteArray?>?
                    wrapper.updateQueueSnapshot(
                        currentTrack = parts[0] as com.parachord.shared.model.Track?,
                        upNext = parts[1] as List<com.parachord.shared.model.Track>,
                        currentAudioFormat = parts[2] as com.parachord.shared.car.CarAudioFormat,
                        currentArtworkData = artworkData,
                    )
                }
        }
    }

    private val carWarmStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun setupErrorExtras(): Bundle = Bundle().apply {
        putString(
            MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT,
            com.parachord.shared.car.CarMessages.OPEN_SETTINGS,
        )
        val settingsIntent = Intent(this@PlaybackService, com.parachord.android.ui.ParachordActivity::class.java)
            .setAction(Intent.ACTION_APPLICATION_PREFERENCES)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putParcelable(
            MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT,
            PendingIntent.getActivity(
                this@PlaybackService,
                SETUP_SETTINGS_REQUEST_CODE,
                settingsIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
    }

    private fun setupErrorLibraryParams(): LibraryParams =
        LibraryParams.Builder().setExtras(setupErrorExtras()).build()

    private fun setupPlaybackException(): PlaybackException =
        PlaybackException(
            com.parachord.shared.car.CarMessages.SETUP_REQUIRED,
            /* cause = */ null,
            PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED,
            setupErrorExtras(),
        )

    private fun setupRequiredResult(): LibraryResult<ImmutableList<MediaItem>> =
        LibraryResult.ofError(
            SessionError(
                SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED,
                com.parachord.shared.car.CarMessages.SETUP_REQUIRED,
            ),
            setupErrorLibraryParams(),
        )

    private fun ensureCarWarmStarted() {
        if (!carWarmStarted.compareAndSet(false, true)) return
        val recs: com.parachord.shared.repository.RecommendationsRepository = org.koin.java.KoinJavaComponent.get(
            com.parachord.shared.repository.RecommendationsRepository::class.java,
        )
        val mixes: com.parachord.shared.repository.HistoryMixesRepository = org.koin.java.KoinJavaComponent.get(
            com.parachord.shared.repository.HistoryMixesRepository::class.java,
        )
        val home: com.parachord.shared.home.HomeSources = org.koin.java.KoinJavaComponent.get(
            com.parachord.shared.home.HomeSources::class.java,
        )
        serviceScope.launch {
            // Headless cold start (AAOS SETTINGS_ONLY, automotiveRelease, Android Auto):
            // warm plugins, recommendations, history mixes, Home feeds, and friend activity
            // without waiting for Home or Recommendations UI to mount.
            com.parachord.shared.repository.warmRecommendationsAndHome(
                background = serviceScope,
                ensurePlugins = {
                    pluginManager.ensureInitialized()
                    serviceScope.launch {
                        try {
                            pluginSyncService.syncIfNeeded()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Plugin sync failed (non-fatal): ${e.message}")
                        }
                    }
                },
                loadMixes = { mixes.load(it) },
                loadRecommendations = { recs.load(it) },
                loadHomeFeeds = { home.loadFeeds(force = false) },
                refreshFriends = { friendsRepository.refreshAllActivity() },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXTERNAL_PLAYBACK_START -> {
                val title = intent.getStringExtra(EXTRA_TRACK_TITLE) ?: "Playing"
                val artist = intent.getStringExtra(EXTRA_TRACK_ARTIST) ?: ""
                val artworkUrl = intent.getStringExtra(EXTRA_TRACK_ARTWORK_URL)
                promoteToForeground(title, artist, artworkUrl)
            }
            ACTION_EXTERNAL_PLAYBACK_STOP -> {
                // A play that failed and stopped on its track (#619): keep
                // Parachord's notification for it, so the lock screen and the
                // shade show the track that failed, not the app it last played
                // through (Spotify keeps its own paused player there).
                val state = stateHolder.state.value
                val failed = state.currentTrack?.takeIf { state.playbackError != null && !state.isPlaying }
                demoteFromForeground(keepNotificationFor = failed)
            }
            ACTION_EXTERNAL_MODE_ON -> {
                forwardingPlayer?.externalMode = true
            }
            ACTION_EXTERNAL_MODE_OFF -> {
                forwardingPlayer?.externalMode = false
            }
            ACTION_SILENCE_PAUSE -> {
                player?.pause()
            }
            ACTION_SILENCE_RESUME -> {
                player?.play()
            }
            ACTION_VOICE_SEARCH -> {
                // Only the mark, as a parachord:// link (#604): the search runs
                // first, and a track waiting to be loaded on play stays unless it
                // finds something (notePlayRequested on a Play outcome).
                playbackController.noteLinkPlayRequested()
                val extras = intent.getBundleExtra(EXTRA_VOICE_EXTRAS)
                serviceScope.launch { dispatchVoiceRequest(intent.getStringExtra(EXTRA_VOICE_QUERY) ?: "", extras) }
            }
            ACTION_PLAY_PAUSE -> {
                playbackController.togglePlayPause()
            }
            ACTION_SKIP_NEXT -> {
                playbackController.skipNext()
            }
            ACTION_SKIP_PREVIOUS -> {
                playbackController.skipPrevious()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * Gate which apps can connect as media controllers.
     * Allow system UI (notifications, lockscreen, Bluetooth, Android Auto) and
     * our own app. Block unknown third-party apps from issuing playback commands.
     * security: M11
     */
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        val pkg = controllerInfo.packageName
        // Allow system packages (notifications, lockscreen, BT, Android Auto)
        if (controllerInfo.isTrusted) return mediaSession
        // Allow our own app
        if (pkg == packageName) return mediaSession
        // Allow known system packages that may not have isTrusted set
        val systemPrefixes = listOf(
            "com.android.",
            "com.google.android.",
            "android",
        )
        if (systemPrefixes.any { pkg.startsWith(it) }) return mediaSession
        Log.w(TAG, "Rejected MediaSession connection from untrusted package: $pkg")
        return null
    }

    /** What a browse tap or a voice request asked to play: the shared [CarPlayRequest]. */
    internal fun playCarRequest(request: com.parachord.shared.car.CarPlayRequest) {
        playbackController.playQueue(
            request.tracks,
            startIndex = request.startIndex,
            shuffle = request.shuffle ?: queueManager.shuffleEnabled,
            context = request.context,
        )
    }

    /** What a voice request comes to, decided before anything is handed to the media session. */
    private sealed interface VoiceOutcome {
        /** Carry on with what's queued: the session's own play does it. */
        data object Resume : VoiceOutcome
        data class Play(val request: com.parachord.shared.car.CarPlayRequest) : VoiceOutcome
        data object NotFound : VoiceOutcome
        data object NotReady : VoiceOutcome
    }

    private suspend fun voiceOutcome(query: String?, extras: android.os.Bundle?): VoiceOutcome {
        val request = com.parachord.shared.car.carVoiceRequest(
            query = query,
            focus = extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_FOCUS),
            artist = extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_ARTIST),
            album = extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_ALBUM),
            title = extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_TITLE),
            // MediaStore.EXTRA_MEDIA_PLAYLIST, deprecated with its table but still the contract's name.
            playlist = extras?.getString("android.intent.extra.playlist"),
        )
        // Start-up (the controller, the plug-in host) has its own cap, outside the
        // search's clock: a cold car is "not ready", never "not found".
        val plan = kotlinx.coroutines.withTimeoutOrNull(com.parachord.shared.car.CAR_VOICE_START_WAIT_MS) {
            playbackController.awaitConnected()
            com.parachord.shared.car.carVoicePlan(request, stateHolder.state.value.currentTrack != null).also {
                if (it == com.parachord.shared.car.CarVoicePlan.SEARCH) pluginManager.ensureInitialized()
            }
        } ?: run {
            Log.w(TAG, "Voice: app not ready for $request")
            return VoiceOutcome.NotReady
        }
        return try {
            when (plan) {
                com.parachord.shared.car.CarVoicePlan.RESUME_CURRENT -> VoiceOutcome.Resume
                com.parachord.shared.car.CarVoicePlan.COLLECTION_RADIO ->
                    carBrowse.playRequest(com.parachord.shared.car.CarIds.COLLECTION_RADIO)
                        ?.let { VoiceOutcome.Play(it) } ?: VoiceOutcome.NotFound
                com.parachord.shared.car.CarVoicePlan.SEARCH -> when (val answer = carVoice.answer(request)) {
                    is com.parachord.shared.car.CarVoiceAnswer.Play -> VoiceOutcome.Play(answer.request)
                    com.parachord.shared.car.CarVoiceAnswer.NotFound -> VoiceOutcome.NotFound
                    com.parachord.shared.car.CarVoiceAnswer.NotReady -> VoiceOutcome.NotReady
                }
            }.also { Log.d(TAG, "Voice: $request -> $it") }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Voice: lookup failed for $request", e)
            VoiceOutcome.NotReady
        }
    }

    /** A miss or a not-ready changes nothing that plays; it only tells the car. */
    private fun announceVoiceFailure(outcome: VoiceOutcome) {
        val message = if (outcome == VoiceOutcome.NotReady) {
            com.parachord.shared.car.CarMessages.VOICE_NOT_READY
        } else {
            com.parachord.shared.car.CarMessages.NOTHING_FOUND_FOR_VOICE
        }
        stateHolder.update { copy(playbackError = message) }
    }

    /**
     * Media3 runs a sequence after answering a play-from-search
     * (MediaSessionLegacyStub: once the set-items future succeeds it sets the
     * answered items on the session's player, prepares, seeks, then plays), even
     * when we answered with nothing new. [voiceEchoArming] says which of it is an
     * echo: the items, prepare and seek are ignored for anything but a hit (so
     * ExoPlayer never receives the forwarding player's queue snapshot), and the
     * play is swallowed after a miss, a not-ready, or a resume while something
     * already plays. Must run before the future completes.
     */
    private fun armVoiceEcho(arming: VoiceEchoArming) {
        val until = android.os.SystemClock.elapsedRealtime() + SWALLOW_PLAY_WINDOW_MS
        val fp = forwardingPlayer ?: return
        if (arming.ignoreItems) fp.ignoreItemsUntilMs = until
        if (arming.swallowPlay) fp.swallowPlayUntilMs = until
    }

    /** ExoPlayer's own items, index and position, for an answer that must change nothing. */
    private fun voiceUnchangedAnswer(exo: androidx.media3.common.Player?): MediaSession.MediaItemsWithStartPosition {
        val count = exo?.mediaItemCount ?: 0
        return MediaSession.MediaItemsWithStartPosition(
            List(count) { exo!!.getMediaItemAt(it) },
            if (count > 0) exo!!.currentMediaItemIndex else androidx.media3.common.C.INDEX_UNSET,
            if (count > 0) exo!!.currentPosition else androidx.media3.common.C.TIME_UNSET,
        )
    }

    /** The assistant intent path (no media session callback to answer): carry the outcome out. */
    private suspend fun dispatchVoiceRequest(query: String?, extras: android.os.Bundle?) {
        try {
            when (val outcome = voiceOutcome(query, extras)) {
                VoiceOutcome.Resume ->
                    if (!stateHolder.state.value.isPlaying) playbackController.togglePlayPause()
                VoiceOutcome.NotFound, VoiceOutcome.NotReady -> announceVoiceFailure(outcome)
                is VoiceOutcome.Play -> {
                    browseTapGeneration.incrementAndGet()
                    playbackController.notePlayRequested()
                    playCarRequest(outcome.request)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "dispatchVoiceRequest failed", e)
        }
    }

    /**
     * Answers Media3's setMediaItems / addMediaItems for a voice request once the
     * request is decided (the future is what Media3 waits on): a hit hands over the
     * silence placeholder and starts the play; a resume or a miss leaves the items
     * as they are, so what plays isn't replaced. [complete] gets what to answer.
     */
    private fun answerVoiceRequest(
        first: MediaItem,
        unchanged: () -> List<MediaItem>,
        complete: (List<MediaItem>) -> Unit,
        cancel: () -> Unit,
        placeholder: () -> MediaItem,
        /** Media3 sends a play after this answer (play-from-search's set path), not after an add. */
        mediaFollowsWithPlay: Boolean,
    ) {
        serviceScope.launch {
            var done = false
            try {
                when (val outcome = voiceOutcome(first.requestMetadata.searchQuery, first.requestMetadata.extras)) {
                    VoiceOutcome.Resume -> armVoiceEcho(
                        voiceEchoArming(VoiceAnswerKind.RESUME, mediaFollowsWithPlay, stateHolder.state.value.isPlaying),
                    )
                    VoiceOutcome.NotFound, VoiceOutcome.NotReady -> {
                        armVoiceEcho(voiceEchoArming(VoiceAnswerKind.MISS, mediaFollowsWithPlay, stateHolder.state.value.isPlaying))
                        announceVoiceFailure(outcome)
                    }
                    is VoiceOutcome.Play -> {
                        // Once per real play, before Media3's own play() follows.
                        playbackController.notePlayRequested()
                        complete(listOf(placeholder()))
                        done = true
                        playCarRequest(outcome.request)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!done) cancel()
                done = true
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "voice request failed", e)
            } finally {
                if (!done) complete(unchanged())
            }
        }
    }

    /**
     * [MediaLibrarySession.Callback] that serves the shared `CarBrowse` tree
     * (`CarItem` → `MediaItem`) to Android Auto and other browsers, starts what
     * a tap's `CarPlayRequest` names, and forwards transport controls
     * (play/pause/skip/seek) to our [ExternalPlaybackForwardingPlayer], which
     * routes them to the correct handler (Spotify Web API, MusicKit JS, ExoPlayer).
     *
     * Audio routing is independent: whether via Bluetooth A2DP or Auto's own
     * audio channel, the car speakers receive audio from whichever app owns
     * the audio stream (Spotify app, MusicKit WebView, ExoPlayer).
     */
    private inner class LibraryCallback : MediaLibrarySession.Callback {
        /**
         * Offer the heart's and Spinoff's commands and the current layout to
         * every controller (Auto, system UI), and ExoPlayer's own repeat
         * ([EngineRepeatCommand]) to Parachord's controller only.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // Every connection is logged, so a car that can't open the app (#938)
            // leaves a trace in the app's own bug report.
            Log.i(TAG, "Session: ${controller.packageName} connecting (trusted=${controller.isTrusted}, version=${controller.controllerVersion})")
            // Android Auto connecting: the controller's car rules
            // (CarUnplayableRun) apply while it stays connected.
            playbackController.carConnections.connected(controller.packageName, controller)
            if (com.parachord.shared.repository.shouldWarmCarOnControllerConnect(
                    controller.packageName,
                    CarConnections.ANDROID_AUTO_PACKAGE,
                )
            ) {
                ensureCarWarmStarted()
            }
            val commands = EngineRepeatCommand.sessionCommandsFor(
                controllerPackage = controller.packageName,
                ownPackage = packageName,
                extra = listOf(toggleLoveCommand, toggleSpinoffCommand, nextSourceCommand, toggleShuffleCommand),
            )
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setCustomLayout(customLayoutFor(mediaButtonsState))
                .build()
        }

        override fun onDisconnected(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ) {
            Log.i(TAG, "Session: ${controller.packageName} disconnected")
            playbackController.carConnections.disconnected(controller)
        }

        /**
         * A play that arrives with nothing loaded: the app was just started
         * for it (Android Auto's autoplay when the car starts, a headset's
         * play), and the saved queue's restore may not have finished. Media3
         * then prepares and plays the player as it is; before the restore,
         * ExoPlayer is empty, ends at once, and the queue skipped to the next
         * track (#938). Wait for the restore (at most
         * [PlaybackController.CONNECT_WAIT_MS]) and answer with what ExoPlayer
         * holds: the play that follows starts the restored track through the
         * controller, where it was ([PlaybackController.togglePlayPause]).
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val answer = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                try {
                    val ready = playbackController.awaitRestored()
                    Log.i(
                        TAG,
                        "Resumption for ${controller.packageName}: " +
                            (if (ready) "queue restored" else "restore still running after the wait") +
                            ", current '${stateHolder.state.value.currentTrack?.title}'",
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    answer.set(voiceUnchangedAnswer(player))
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Resumption for ${controller.packageName} failed", e)
                }
                answer.set(voiceUnchangedAnswer(player))
            }
            return answer
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == COMMAND_TOGGLE_LOVE) {
                toggleCurrentTrackLove()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == COMMAND_TOGGLE_SHUFFLE) {
                playbackController.toggleShuffle()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == COMMAND_NEXT_SOURCE) {
                nextSourceFromMediaButton()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == COMMAND_TOGGLE_SPINOFF) {
                toggleSpinoffFromMediaButton()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == EngineRepeatCommand.ACTION) {
                // ExoPlayer itself, not the session's player: the session's
                // repeat is Parachord's (ExternalPlaybackForwardingPlayer).
                val engine = player
                val applied = engine != null && EngineRepeatCommand.apply(engine, args)
                Log.d(TAG, "Engine repeat ${args.getInt(EngineRepeatCommand.EXTRA_MODE, -1)}: ${if (applied) "set" else "ignored"}")
                return Futures.immediateFuture(
                    SessionResult(if (applied) SessionResult.RESULT_SUCCESS else SessionResult.RESULT_ERROR_BAD_VALUE),
                )
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            Log.i(
                TAG,
                "Browse: root for ${browser.packageName}" +
                    (params?.let { " (recent=${it.isRecent}, offline=${it.isOffline}, suggested=${it.isSuggested})" } ?: ""),
            )
            if (com.parachord.shared.repository.shouldWarmCarOnLibraryRoot(
                    browser.packageName,
                    CarConnections.ANDROID_AUTO_PACKAGE,
                    params?.isRecent == true,
                )
            ) {
                ensureCarWarmStarted()
            }
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem(), params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (com.parachord.shared.repository.shouldWarmCarOnGetChildren(
                    browser.packageName,
                    CarConnections.ANDROID_AUTO_PACKAGE,
                    params?.isRecent == true,
                )
            ) {
                ensureCarWarmStarted()
            }
            if (com.parachord.shared.car.carShouldReturnSetupBrowseError(
                    needsSetup = carNeedsSetupState.value,
                    hasCurrentTrack = stateHolder.state.value.currentTrack != null,
                    isRecent = params?.isRecent == true,
                )
            ) {
                return Futures.immediateFuture(setupRequiredResult())
            }
            return loadChildrenAsync(parentId, page, pageSize, params, browser.packageName)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = when {
            mediaId == LIBRARY_ROOT_ID ->
                Futures.immediateFuture(LibraryResult.ofItem(rootItem(), null))
            else -> {
                val future = SettableFuture.create<LibraryResult<MediaItem>>()
                serviceScope.launch {
                    val item = try { carBrowse.item(mediaId) } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        null
                    }
                    if (item == null) future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                    else future.set(LibraryResult.ofItem(carItemToMediaItem(item), null))
                }
                future
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            val isInternal = controller.packageName == packageName
            if (isInternal) return Futures.immediateFuture(mediaItems)

            val first = mediaItems.firstOrNull()
            val firstId = first?.mediaId
            if (first != null && isVoiceRequest(first)) {
                Log.d(TAG, "onAddMediaItems: voice request from ${controller.packageName}")
                browseTapGeneration.incrementAndGet()
                val future = SettableFuture.create<List<MediaItem>>()
                answerVoiceRequest(
                    first,
                    unchanged = { emptyList() },
                    complete = { future.set(it) },
                    cancel = { future.cancel(false) },
                    placeholder = { silencePlaceholderFor(first) },
                    mediaFollowsWithPlay = false,
                )
                return future
            }
            if (firstId != null && isBrowseTreeMediaId(firstId)) {
                Log.d(TAG, "onAddMediaItems: dispatching browse-tree action mediaId=$firstId from ${controller.packageName}")
                // Now, not in the launched dispatch: Media3 calls prepare()
                // and play() right after this returns, and a track still
                // waiting to be loaded on play (a restored queue) would
                // otherwise start too and race the tap.
                playbackController.notePlayRequested()
                forwardingPlayer?.endVoiceEchoWindow()
                val tapGen = browseTapGeneration.incrementAndGet()
                serviceScope.launch { dispatchBrowseTreeAction(firstId, tapGen) }
                // Return a silence-loop placeholder so Media3 can complete
                // its setMediaItems → play() sequence without erroring out.
                // PlaybackController.playQueue (kicked off above) will replace
                // these items via its own setMediaItems call once playback
                // routes through to an external handler.
                return Futures.immediateFuture(listOf(silencePlaceholderFor(first)))
            }
            Log.d(TAG, "onAddMediaItems: ${mediaItems.size} items from ${controller.packageName} — ignoring (v1)")
            return Futures.immediateFuture(emptyList())
        }

        /**
         * Auto's "tap to play" from the browse tree fires
         * [MediaController.setMediaItem] which routes here. Without this
         * override, Media3 only sees [onAddMediaItems] (no start index /
         * position) and Auto displays "Parachord doesn't seem to be working
         * right now" while the future never resolves to a playable form.
         *
         * The dispatch is the same as [onAddMediaItems]: detect browse-tree
         * mediaIds, kick off the real playback via [dispatchBrowseTreeAction],
         * return a silence placeholder so Media3's add-then-play sequence
         * completes.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val isInternal = controller.packageName == packageName
            if (isInternal) {
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                )
            }
            val first = mediaItems.firstOrNull()
            val firstId = first?.mediaId
            if (first != null && isVoiceRequest(first)) {
                Log.d(TAG, "onSetMediaItems: voice request from ${controller.packageName}")
                browseTapGeneration.incrementAndGet()
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                answerVoiceRequest(
                    first,
                    unchanged = { emptyList() },
                    complete = { items ->
                        future.set(
                            if (items.isNotEmpty()) {
                                MediaSession.MediaItemsWithStartPosition(items, 0, 0L)
                            } else {
                                // A resume or a miss: Media3 sets whatever we answer, and
                                // the forwarding player ignores that set (armVoiceEcho ran
                                // first). Answer ExoPlayer's own items, never the forwarding
                                // player's queue snapshot, so even an unarmed set can't
                                // hand ExoPlayer the car's queue.
                                voiceUnchangedAnswer(forwardingPlayer?.wrappedPlayer ?: player)
                            }
                        )
                    },
                    cancel = { future.cancel(false) },
                    placeholder = { silencePlaceholderFor(first) },
                    mediaFollowsWithPlay = true,
                )
                return future
            }
            if (firstId != null && isBrowseTreeMediaId(firstId)) {
                Log.d(TAG, "onSetMediaItems: dispatching browse-tree action mediaId=$firstId from ${controller.packageName}")
                // Now, not in the launched dispatch: Media3 calls prepare()
                // and play() right after this returns, and a track still
                // waiting to be loaded on play (a restored queue) would
                // otherwise start too and race the tap.
                playbackController.notePlayRequested()
                forwardingPlayer?.endVoiceEchoWindow()
                val tapGen = browseTapGeneration.incrementAndGet()
                serviceScope.launch { dispatchBrowseTreeAction(firstId, tapGen) }
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(
                        listOf(silencePlaceholderFor(first)),
                        /* startIndex = */ 0,
                        /* startPositionMs = */ 0L,
                    )
                )
            }
            Log.d(TAG, "onSetMediaItems: ${mediaItems.size} items from ${controller.packageName} — ignoring (v1)")
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
            )
        }

        /**
         * Build a silence-URI placeholder MediaItem keyed to the original
         * browse-tree item's mediaId. ExoPlayer can load + play this without
         * error; we then rely on [PlaybackController.playQueue]'s own
         * `setMediaItems` (fired async via [dispatchBrowseTreeAction]) to
         * replace it with the routed track's silence loop + external mode.
         */
        private fun silencePlaceholderFor(source: MediaItem): MediaItem {
            val silenceUri = Uri.parse(
                "android.resource://${packageName}/${com.parachord.android.R.raw.silence}"
            )
            // Auto hands back a bare mediaId here — source.mediaMetadata is empty.
            // Resolve a VALID title+subtitle synchronously (source → cached tile →
            // generic fallback) so Auto's GH.MediaPlaybackMonitor never sees an
            // empty-metadata window. See [browseTileMetadata].
            val cached = browseTileMetadata[source.mediaId]
            val (title, subtitle) = resolvePlaceholderTitleSubtitle(
                sourceTitle = source.mediaMetadata.title,
                sourceSubtitle = source.mediaMetadata.subtitle,
                cachedTitle = cached?.first,
                cachedSubtitle = cached?.second,
            )
            val metadata = source.mediaMetadata.buildUpon()
                .setTitle(title)
                .setSubtitle(subtitle)
                .build()
            return MediaItem.Builder()
                .setMediaId(source.mediaId)
                .setUri(silenceUri)
                .setMediaMetadata(metadata)
                .build()
        }

        // ── Browse-tree helpers ─────────────────────────────────────────

        /**
         * Async loader for a browse folder's children. Only a playlist's
         * tracklist is paged (when Auto asks for pages); the root, the
         * playlists list and Loved Songs are returned whole.
         */
        private fun loadChildrenAsync(
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
            browserPackage: String,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                try {
                    val children = carBrowse.children(parentId)
                    val tiles = children.map { carItemToMediaItem(it) }
                    val shown = if (CarIds.isPaged(parentId)) pageOf(tiles, page, pageSize) else tiles
                    grantArtworkUriPermissions(shown, browserPackage)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(shown), params))
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e(TAG, "Browse: failed to load children of $parentId", e)
                    future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                }
            }
            return future
        }

        /**
         * Grant the browsing controller (e.g. Android Auto's gearhead, a
         * SEPARATE process) read access to each tile's `content://` mosaic
         * artwork. Media3 does NOT auto-grant URI permissions for browse-tree
         * library items, so without this gearhead hits "Permission Denial:
         * opening provider FileProvider" and the tile renders blank. http(s)
         * artwork needs no grant — skip non-content URIs. Idempotent; safe to
         * re-grant on every browse.
         */
        private fun grantArtworkUriPermissions(items: List<MediaItem>, browserPackage: String) {
            var granted = 0
            val fileProviderAuthority = "$packageName.fileprovider"
            items.forEach { item ->
                val uri = item.mediaMetadata.artworkUri ?: return@forEach
                // Only FileProvider URIs need per-package grants; MediaArtworkProvider
                // is exported read-only so any car host / launcher can read it directly.
                if (uri.scheme != "content" || uri.authority != fileProviderAuthority) return@forEach
                try {
                    grantUriPermission(
                        browserPackage, uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    granted++
                } catch (e: Exception) {
                    Log.w(TAG, "grantUriPermission($browserPackage, $uri) failed", e)
                }
            }
            Log.d(TAG, "Browse art: granted $granted content:// URI(s) to $browserPackage (of ${items.size} tiles)")
        }

        /** Tap-target dispatch for browse-tree entries (called off the binder thread). */
        private suspend fun dispatchBrowseTreeAction(mediaId: String, tapGen: Long) {
            try {
                // On a cold start the controller is still connecting: local
                // files and the silent keepalive need it. Noted first so the
                // saved queue isn't restored over this tap meanwhile.
                playbackController.notePlayRequested()
                playbackController.awaitConnected()
                when {
                    mediaId.startsWith(SEARCH_TRACK_PREFIX) -> {
                        val idx = mediaId.removePrefix(SEARCH_TRACK_PREFIX).toIntOrNull()
                        val cached = searchMutex.withLock { searchResultsCache.toList() }
                        if (idx == null || idx < 0 || idx >= cached.size) {
                            Log.w(TAG, "Search: stale or out-of-range mediaId=$mediaId (cache size=${cached.size})")
                            return
                        }
                        // Queue all cached search results from the tapped index. Tracks
                        // before the index become history; from idx onward becomes the
                        // play order. Matches the Spotify-Auto / YT-Music-Auto tap
                        // semantics where the rest of the search results form upNext.
                        val tracks = cached.map { searchResultToTrackEntity(it) }
                        Log.d(TAG, "Search: starting tap at index $idx of ${tracks.size} cached results")
                        playbackController.playQueue(tracks, startIndex = idx)
                    }
                    carBrowse.listenAlongFriend(mediaId) != null -> {
                        // An on-air friend: listen along, as the phone's friend row does.
                        val friend = carBrowse.listenAlongFriend(mediaId) ?: return
                        Log.d(TAG, "Browse: listening along with ${friend.displayName}")
                        listenAlongManager.start(friend)
                    }
                    else -> {
                        // A tap answers with a queue or with the reason there is none:
                        // answering "nothing" by saying nothing is what made a
                        // recommended artist's tile die in silence.
                        when (val tap = carBrowse.tap(mediaId)) {
                            is com.parachord.shared.car.CarTap.Play -> {
                                val request = tap.request
                                Log.d(TAG, "Browse: $mediaId (${request.tracks.size} tracks) from index ${request.startIndex}, shuffle=${request.shuffle}")
                                playCarRequest(request)
                            }
                            is com.parachord.shared.car.CarTap.Say -> {
                                val isCurrent = tapGen == browseTapGeneration.get()
                                if (!isCurrent) {
                                    Log.d(TAG, "Browse: dropping stale CarTap.Say for $mediaId")
                                    return
                                }
                                Log.d(TAG, "Browse: $mediaId has nothing to play (${tap.text})")
                                val now = stateHolder.state.value
                                if (com.parachord.shared.car.carFailedTapShouldClearPlaceholder(
                                        hasCurrentTrack = now.currentTrack != null,
                                        isStartingPlay = now.isStartingPlay,
                                        isCurrentGeneration = isCurrent,
                                    )
                                ) {
                                    // Clear the synchronous silence placeholder handed to Media3
                                    // in onSetMediaItems/onAddMediaItems so AAOS never sits on it.
                                    player?.stop()
                                    player?.clearMediaItems()
                                }
                                // The car draws the message from the session's error, as it
                                // does every other car message — but only while nothing is
                                // playing. Media3 reports a player error as an error *state*,
                                // and a recommended-artist tile is often tapped over a song
                                // that is playing fine: the car would show an error over it
                                // until the next press or track. Stopped, the error state is
                                // the truth and it says what to do.
                                if (now.currentTrack == null || !now.isPlaying) {
                                    stateHolder.update { copy(playbackError = tap.text) }
                                }
                                Toast.makeText(applicationContext, tap.text, Toast.LENGTH_LONG).show()
                            }
                            null -> {
                                val isCurrent = tapGen == browseTapGeneration.get()
                                val now = stateHolder.state.value
                                if (com.parachord.shared.car.carFailedTapShouldClearPlaceholder(
                                        hasCurrentTrack = now.currentTrack != null,
                                        isStartingPlay = now.isStartingPlay,
                                        isCurrentGeneration = isCurrent,
                                    )
                                ) {
                                    player?.stop()
                                    player?.clearMediaItems()
                                }
                                Log.w(TAG, "dispatchBrowseTreeAction: $mediaId is not a play id")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "dispatchBrowseTreeAction failed for $mediaId", e)
            }
        }

        /** A voice request: no media id, and a search query (blank for a bare "play Parachord"). */
        private fun isVoiceRequest(item: MediaItem): Boolean =
            item.mediaId.isBlank() && item.requestMetadata.searchQuery != null

        private fun isBrowseTreeMediaId(mediaId: String): Boolean =
            carBrowse.isBrowseTreeId(mediaId) || mediaId.startsWith(SEARCH_TRACK_PREFIX)

        // ── Auto search ─────────────────────────────────────────────────

        /**
         * In-memory cache of the most recent Auto search results. Auto's
         * search flow is split across two callbacks ([onSearch] +
         * [onGetSearchResult]) and the playback dispatch (via
         * [onSetMediaItems]) is a third, so we need to remember the result
         * list between calls. The list is indexed by position; mediaIds
         * encode the index ("search-track:&lt;n&gt;").
         */
        @Volatile
        private var searchResultsCache: List<com.parachord.shared.metadata.TrackSearchResult> = emptyList()

        /** The search's albums and artists, after its tracks (shared [com.parachord.shared.car.carSearchExtras]). */
        @Volatile
        private var searchExtrasCache: List<CarItem> = emptyList()

        /** Guards writes to [searchResultsCache] across the search callbacks. */
        private val searchMutex = kotlinx.coroutines.sync.Mutex()

        /**
         * The first leg of Auto search. Auto calls this once with the user's
         * query; we run the resolver-cascade search through [MetadataService]
         * asynchronously, cache the results, and tell Auto how many we have
         * via `notifySearchResultChanged`. Auto then calls
         * [onGetSearchResult] to fetch a page of items.
         *
         * Returning `LibraryResult.ofVoid` immediately is the required
         * acknowledgement — Auto doesn't block on it; the real signal is
         * `notifySearchResultChanged`.
         */
        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            Log.d(TAG, "Auto search requested: query='$query' from ${browser.packageName}")
            serviceScope.launch {
                val count = try {
                    // Fetch wider than we'll surface (40) so ranking has room
                    // to pull the strongest matches forward; we serve the top
                    // 20 after scoring.
                    val (raw, extras) = kotlinx.coroutines.coroutineScope {
                        val tracks = async { metadataService.searchTracks(query, limit = 40) }
                        val albums = async {
                            runCatching { metadataService.searchAlbums(query, limit = 10) }.getOrDefault(emptyList())
                        }
                        val artists = async {
                            runCatching { metadataService.searchArtists(query, limit = 10) }.getOrDefault(emptyList())
                        }
                        tracks.await() to com.parachord.shared.car.carSearchExtras(
                            com.parachord.shared.metadata.SearchRanking.rankAlbums(query, albums.await()),
                            com.parachord.shared.metadata.SearchRanking.rankArtists(query, artists.await()),
                        )
                    }
                    val ranked = rankSearchResults(query, raw).take(10)
                    searchMutex.withLock {
                        searchResultsCache = ranked
                        searchExtrasCache = extras
                    }
                    ranked.size + extras.size
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e(TAG, "Auto search failed for query='$query'", e)
                    searchMutex.withLock {
                        searchResultsCache = emptyList()
                        searchExtrasCache = emptyList()
                    }
                    0
                }
                try {
                    session.notifySearchResultChanged(browser, query, count, params)
                } catch (e: Exception) {
                    Log.w(TAG, "notifySearchResultChanged threw: ${e.message}")
                }
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        /** Re-rank raw [MetadataService] hits the way Search does ([SearchRanking]). */
        private fun rankSearchResults(
            query: String,
            results: List<com.parachord.shared.metadata.TrackSearchResult>,
        ): List<com.parachord.shared.metadata.TrackSearchResult> =
            com.parachord.shared.metadata.SearchRanking.rankTracks(query, results)

        /**
         * Returns the cached results from the most-recent [onSearch] call,
         * paginated. Auto calls this after we fire `notifySearchResultChanged`.
         */
        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                try {
                    val (tracks, extras) = searchMutex.withLock { searchResultsCache.toList() to searchExtrasCache.toList() }
                    // Artists first, then tracks, then albums.
                    val all: List<MediaItem> =
                        extras.filter { it.group == com.parachord.shared.car.CarGroups.ARTISTS }.map { carItemToMediaItem(it) } +
                            tracks.mapIndexed { i, r -> searchResultToMediaItem(i, r) } +
                            extras.filter { it.group != com.parachord.shared.car.CarGroups.ARTISTS }.map { carItemToMediaItem(it) }
                    val start = page * pageSize
                    if (start >= all.size) {
                        future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                        return@launch
                    }
                    val end = minOf(start + pageSize, all.size)
                    val items = ImmutableList.copyOf(all.subList(start, end))
                    future.set(LibraryResult.ofItemList(items, params))
                } catch (e: Exception) {
                    Log.e(TAG, "onGetSearchResult failed", e)
                    future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                }
            }
            return future
        }

        /**
         * Build a playable [MediaItem] for an Auto search hit. The mediaId
         * is `search-track:<index>` — on tap, [dispatchBrowseTreeAction]
         * looks up the cached [TrackSearchResult] by index and dispatches
         * the queue (rest of the results from that index onward) through
         * [PlaybackController.playQueue].
         */
        private fun searchResultToMediaItem(
            index: Int,
            r: com.parachord.shared.metadata.TrackSearchResult,
        ): MediaItem {
            val md = MediaMetadata.Builder()
                .setTitle(r.title)
                .setSubtitle(r.artist)
                .setArtist(r.artist)
                .apply { r.album?.let { setAlbumTitle(it) } }
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .apply {
                    (autoArtworkUri(r.artworkUrl)
                        ?: MediaArtworkProvider.uriFor(packageName, MediaArtworkProvider.placeholderUrl("ic_car_art_music")))
                        ?.let { setArtworkUri(it) }
                }
                .setExtras(com.parachord.android.playback.carLayoutExtras(com.parachord.shared.car.CarItemLayout.LIST, com.parachord.shared.car.CarGroups.TRACKS))
                .build()
            val mediaId = "$SEARCH_TRACK_PREFIX$index"
            browseTileMetadata[mediaId] = r.title to r.artist
            return MediaItem.Builder()
                .setMediaId(mediaId)
                .setMediaMetadata(md)
                .build()
        }

        /**
         * Convert a metadata search hit into a metadata-only [TrackEntity].
         * `resolver` and `sourceUrl` are deliberately null — PlaybackController
         * runs on-the-fly resolution via the resolver cascade (see docs/agents/resolvers-and-metadata.md
         * "On-the-fly Track Resolution"). Hints (spotifyId, mbid) are passed
         * through so the cascade can fast-path the lookup.
         */
        private fun searchResultToTrackEntity(
            r: com.parachord.shared.metadata.TrackSearchResult,
        ): TrackEntity =
            com.parachord.shared.model.Track(
                id = com.parachord.shared.platform.randomUUID(),
                title = r.title,
                artist = r.artist,
                album = r.album,
                duration = r.duration,
                artworkUrl = r.artworkUrl,
                spotifyId = r.spotifyId,
                recordingMbid = r.mbid,
            )

        // ── MediaItem builders ──────────────────────────────────────────

        private fun rootItem(): MediaItem {
            val md = MediaMetadata.Builder()
                .setTitle("Parachord")
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .build()
            return MediaItem.Builder().setMediaId(LIBRARY_ROOT_ID).setMediaMetadata(md).build()
        }

        /**
         * Resolve a stored artworkUrl into a local `content://` URI car hosts
         * and launchers can render. Local playlist mosaics (`file:/…/playlist_mosaics/…`)
         * bridge through our FileProvider with an mtime cache-buster; all other
         * URLs (HTTPS covers, local MediaStore art) route through
         * [MediaArtworkProvider]. Returns null when a local mosaic file is
         * missing/unreadable.
         */
        private fun autoArtworkUri(stored: String?): Uri? {
            if (stored.isNullOrBlank()) return null
            val mosaicName = mosaicFileNameFromStored(stored)
                ?: return MediaArtworkProvider.uriFor(packageName, stored)
            return try {
                val file = java.io.File(java.io.File(filesDir, "playlist_mosaics"), mosaicName)
                if (!file.exists()) null
                else androidx.core.content.FileProvider.getUriForFile(
                    this@PlaybackService, "$packageName.fileprovider", file,
                ).buildUpon()
                    // Cache-bust by mtime: makes the URI change when the mosaic
                    // is regenerated, and — critically — distinct from any URI
                    // Android Auto previously cached as a failed load. FileProvider
                    // ignores the query and serves by path; gearhead keys its
                    // artwork cache on the full URI, so a new ?v forces a reload.
                    .appendQueryParameter("v", file.lastModified().toString())
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "autoArtworkUri: FileProvider bridge failed for $stored", e)
                null
            }
        }

        /**
         * A shared [CarItem] as a Media3 item ([carItemMediaItem]), artwork through
         * [autoArtworkUri] so AAOS / Android Auto receive local `content://` URIs.
         * Records [browseTileMetadata] for playable and playlist tiles so the
         * now-playing card shows the real title/artist on dispatch (Auto sends
         * back a bare mediaId).
         */
        private fun carItemToMediaItem(item: CarItem): MediaItem {
            if (item.kind != CarItemKind.FOLDER && item.kind != CarItemKind.ALBUM && item.kind != CarItemKind.ARTIST) {
                browseTileMetadata[item.id] = item.title to item.subtitle
            }
            return carItemMediaItem(item, packageName) { autoArtworkUri(it) }
        }
    }

    /**
     * Override Media3's auto-foreground management. Without this, MediaSessionService
     * calls stopForeground() when ExoPlayer reports "not playing" — which it always
     * does during external playback (Spotify/Apple Music) since ExoPlayer just holds
     * metadata. This caused Android to kill the process with the screen off.
     *
     * When [isExternalForeground] is true, we manage foreground ourselves via
     * [promoteToForeground]/[demoteFromForeground] and skip Media3's auto-management.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (isExternalForeground) return
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onUpdateNotification(session: MediaSession) {
        if (isExternalForeground) return
        super.onUpdateNotification(session)
    }

    /**
     * Prevent Media3 from calling stopSelf() when ExoPlayer is idle.
     * MediaSessionService calls this when it thinks nothing is playing and
     * the service should shut down. During external playback, music IS playing
     * (via Spotify/Apple Music) — ExoPlayer just doesn't know about it.
     */
    override fun pauseAllPlayersAndStopSelf() {
        if (isExternalForeground) {
            Log.d(TAG, "Blocked pauseAllPlayersAndStopSelf — external playback is active")
            return
        }
        super.pauseAllPlayersAndStopSelf()
    }

    /**
     * Don't stop when the user swipes away the app — keep playing.
     * This is critical for external playback (Spotify/Apple Music) where
     * the user expects music to continue in the background.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        if (isExternalForeground || (p != null && p.playWhenReady)) {
            // External playback active or ExoPlayer playing — keep alive
            return
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (noisyReceiverRegistered) {
            unregisterReceiver(becomingNoisyReceiver)
            noisyReceiverRegistered = false
        }
        stateObserverJob?.cancel()
        queueSnapshotJob?.cancel()
        serviceScope.cancel()
        // The session goes with the service, and Media3 may not report each
        // controller's disconnect: nothing is connected to the car any more.
        playbackController.carConnections.clear()
        spotifyHandler.disconnect()
        isExternalForeground = false
        sessionCompatToken = null
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }

    /**
     * Observe playback state changes to keep the external notification
     * in sync with the current track and play/pause state.
     */
    private fun startStateObserver() {
        stateObserverJob = serviceScope.launch {
            stateHolder.state.collectLatest { state ->
                if (!isExternalForeground) return@collectLatest

                val track = state.effectiveTrack ?: return@collectLatest
                val title = track.title
                val artist = track.artist ?: ""
                val artworkKey = MediaArtworkProvider.uriFor(packageName, track.artworkUrl)?.toString()

                // Load artwork if URL changed
                if (artworkKey != currentArtworkUrl) {
                    currentArtworkUrl = artworkKey
                    currentArtworkBitmap = if (artworkKey != null) {
                        fetchArtworkBitmap(artworkKey)
                    } else null
                }

                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(
                    NOTIFICATION_ID,
                    buildNotification(title, artist, state.isPlaying, currentArtworkBitmap),
                )

                // When the external handler's polling first reports a real
                // duration (it starts at 0/UNSET), no Player event fires on its
                // own — so Auto keeps showing 0:00 until the app is foregrounded
                // or the next track transitions. Re-fire a metadata refresh so
                // Auto re-reads getDuration() the moment the duration changes.
                if (state.duration != lastPublishedDurationMs) {
                    lastPublishedDurationMs = state.duration
                    forwardingPlayer?.publishMetadataRefresh()
                }

                // Sync ExoPlayer's position with the real external playback
                // position. ExoPlayer plays a 10-minute silence file, so we
                // seek it to match the actual track position. This makes the
                // system media controls (notification shade, lock screen) show
                // correct progress without needing to override position on
                // the ForwardingPlayer (which MediaSession only reads once).
                // Only while ExoPlayer plays the silent loop: while a foreground
                // is held across a local track's end, ExoPlayer holds the local
                // track, and this would seek the next one to where the last
                // one ended.
                val externalPos = state.position
                val p = player
                if (p != null && externalPos > 0 && externalPos < 600_000 &&
                    isSilenceKeepAliveUri(p.currentMediaItem?.localConfiguration?.uri?.toString())
                ) {
                    val currentPos = p.currentPosition
                    // Only seek if the positions diverge significantly (avoid
                    // seek spam that could cause progress bar flicker)
                    if (kotlin.math.abs(currentPos - externalPos) > 2000) {
                        p.seekTo(externalPos)
                    }
                }
            }
        }
    }

    /**
     * Keeps the foreground across a local track's end (#614) and hands it
     * back to Media3 once ExoPlayer plays a track again.
     */
    private val foregroundKeeper = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) keepForegroundAcrossLocalTrackEnd()
            if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY) {
                playbackController.onLocalPlayerTookItem()
            }
            // Its length is known now; the track's metadata went out before
            // that, and the car kept 0:00.
            if (playbackState == Player.STATE_READY) forwardingPlayer?.publishMetadataRefresh()
        }

        override fun onPlayerError(error: PlaybackException) = playbackController.onLocalPlayerTookItem()

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) handForegroundBackIfExoPlayerPlaysTrack()
        }
    }

    /**
     * ExoPlayer has ended a local track by itself. Media3 takes the service
     * out of the foreground next (its player isn't playing), and Android 12+
     * doesn't let an app that isn't on screen start one again: the next
     * track couldn't take it back (#614). When something follows and no
     * Parachord screen shows ([PlaybackController.keepForegroundAtLocalTrackEnd]),
     * the service keeps Media3's foreground as its own instead: no new start,
     * Media3's updates aren't passed on, and the next track's route takes it
     * over (an external route keeps it, a local track hands it back to Media3
     * once it plays, [handForegroundBackIfExoPlayerPlaysTrack]).
     */
    private fun keepForegroundAcrossLocalTrackEnd() {
        if (isExternalForeground) return
        val p = player ?: return
        // The silent loop repeats and never ends; checked anyway.
        if (isSilenceKeepAliveUri(p.currentMediaItem?.localConfiguration?.uri?.toString())) return
        // Only a foreground the service is in can be kept. Below API 29 it
        // can't be read, and nothing needs it: Android 8–11 has no limit on
        // starting a foreground service from the background, so a hold there
        // is only a no-op that the next track's start replaces.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
        ) return
        if (!playbackController.keepForegroundAtLocalTrackEnd()) return
        Log.d(TAG, "Local track ended; keeping the foreground for the next track")
        isExternalForeground = true
        startForegroundHoldWatchdog()
    }

    /**
     * ExoPlayer plays a track itself (not the silent loop of external
     * playback) while the service holds the foreground: a local track after
     * a local or external one, started with no screen showing
     * ([localPlayKeepsHeldForeground]). Media3's updates are passed on again;
     * the service stays in the foreground throughout, so Media3 only updates
     * it (allowed from the background) and lets it go at the next pause or end.
     */
    private fun handForegroundBackIfExoPlayerPlaysTrack() {
        if (!isExternalForeground) return
        val p = player ?: return
        if (isSilenceKeepAliveUri(p.currentMediaItem?.localConfiguration?.uri?.toString())) return
        Log.d(TAG, "ExoPlayer is playing a track; handing the foreground back to Media3")
        isExternalForeground = false
        foregroundHoldWatchdog?.cancel()
        foregroundHoldWatchdog = null
    }

    /**
     * While the service holds the foreground, let it go once nothing has
     * used it for [FOREGROUND_HOLD_IDLE_LIMIT_MS] (no external playback, no
     * play, advance or skip under way), or [FOREGROUND_HOLD_LISTENER_LIMIT_MS]
     * while Listen Along waits for its next track ([foregroundHoldExpired]): a
     * stalled advance, or a local track that never starts, can't leave a
     * foreground service running with nothing playing.
     *
     * "External" is either flag: the controller's own state, so an external
     * mode on the session's player that arrived late (or a refused MODE_ON)
     * can't demote mid-song; or the session player's external mode, which
     * stays on after the idle timeout stops a paused external track (the
     * notification and the lock screen's Play stay, as before). It counts as
     * idle only when both say nothing external plays.
     */
    private fun startForegroundHoldWatchdog() {
        foregroundHoldWatchdog?.cancel()
        foregroundHoldWatchdog = serviceScope.launch {
            var idleMs = 0L
            while (isExternalForeground) {
                delay(FOREGROUND_HOLD_CHECK_MS)
                if (!isExternalForeground) break
                idleMs = nextForegroundHoldIdleMs(
                    idleMs,
                    FOREGROUND_HOLD_CHECK_MS,
                    external = forwardingPlayer?.externalMode == true || playbackController.isExternalPlaybackActive,
                    transitionInProgress = playbackController.foregroundTransitionInProgress,
                )
                if (foregroundHoldExpired(idleMs, playbackController.foregroundHeldForListener)) {
                    Log.d(TAG, "Nothing played for ${idleMs / 1000} s; letting the held foreground go")
                    playbackController.foregroundHoldExpired()
                    demoteFromForeground()
                    break
                }
            }
        }
    }

    /**
     * Explicitly start this service in the foreground during external playback.
     * MediaSessionService only auto-promotes when ExoPlayer is actively playing,
     * which doesn't happen for Spotify/Apple Music external handlers.
     */
    private fun promoteToForeground(title: String, artist: String, artworkUrl: String?) {
        if (isExternalForeground) {
            // Just update the notification — state observer will handle ongoing updates
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(
                NOTIFICATION_ID,
                buildNotification(title, artist, true, currentArtworkBitmap),
            )
            // Kick off artwork load if needed (compare mapped content:// keys)
            val artworkKey = MediaArtworkProvider.uriFor(packageName, artworkUrl)?.toString()
            if (artworkKey != currentArtworkUrl) {
                loadArtworkAndUpdateNotification(title, artist, artworkUrl)
            }
            return
        }

        Log.d(TAG, "Promoting to foreground for external playback: $title - $artist")
        val notification = buildNotification(title, artist, true, null)
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                else 0,
            )
            isExternalForeground = true
            startForegroundHoldWatchdog()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground", e)
        }

        // Load artwork async and update notification once ready
        if (artworkUrl != null) {
            loadArtworkAndUpdateNotification(title, artist, artworkUrl)
        }
    }

    private fun loadArtworkAndUpdateNotification(title: String, artist: String, artworkUrl: String?) {
        val artworkKey = MediaArtworkProvider.uriFor(packageName, artworkUrl)?.toString()
        currentArtworkUrl = artworkKey
        if (artworkKey == null) {
            currentArtworkBitmap = null
            return
        }
        serviceScope.launch {
            val bitmap = fetchArtworkBitmap(artworkKey)
            if (currentArtworkUrl == artworkKey) {
                currentArtworkBitmap = bitmap
                if (isExternalForeground) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        NOTIFICATION_ID,
                        buildNotification(title, artist, stateHolder.state.value.isPlaying, bitmap),
                    )
                }
            }
        }
    }

    /**
     * Leave the foreground. Its notification goes too, unless
     * [keepNotificationFor] is a track that failed to play: then it stays,
     * not playing, naming that track (#619). The next play's notification
     * replaces it (same id).
     */
    private fun demoteFromForeground(keepNotificationFor: TrackEntity? = null) {
        if (!isExternalForeground) return
        Log.d(TAG, "Demoting from external playback foreground")
        isExternalForeground = false
        foregroundHoldWatchdog?.cancel()
        foregroundHoldWatchdog = null
        if (keepNotificationFor == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            return
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        currentArtworkUrl = null
        currentArtworkBitmap = null
        getSystemService(NotificationManager::class.java)?.notify(
            NOTIFICATION_ID,
            buildNotification(keepNotificationFor.title, keepNotificationFor.artist, isPlaying = false),
        )
        keptFailedTrackId = keepNotificationFor.id
        Log.d(TAG, "Kept the notification for '${keepNotificationFor.title}', which failed to play")
    }

    /**
     * The track a kept notification names ([demoteFromForeground]); null when
     * none is kept. The notification goes as soon as the current track changes
     * or its error clears: a later play that can't post its own notification
     * (a link with the phone locked can't start the foreground) would otherwise
     * leave it naming the failed track while another one plays.
     */
    @Volatile private var keptFailedTrackId: String? = null

    private fun dropKeptNotificationIfStale(currentTrackId: String?, error: String?) {
        val kept = keptFailedTrackId ?: return
        if (currentTrackId == kept && error != null) return
        keptFailedTrackId = null
        // A foreground notification (the next play's) has already replaced it.
        if (isExternalForeground) return
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        Log.d(TAG, "Removed the failed track's notification (the track changed)")
    }

    /**
     * Build a media notification with consistent styling used for both
     * ExoPlayer and external (Spotify/Apple Music) playback.
     */
    internal fun buildNotification(
        title: String,
        artist: String,
        isPlaying: Boolean = true,
        artwork: Bitmap? = null,
    ): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentPendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                this, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else null

        val skipPrevIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PlaybackService::class.java).apply { action = ACTION_SKIP_PREVIOUS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val playPauseIntent = PendingIntent.getService(
            this, 2,
            Intent(this, PlaybackService::class.java).apply { action = ACTION_PLAY_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val skipNextIntent = PendingIntent.getService(
            this, 3,
            Intent(this, PlaybackService::class.java).apply { action = ACTION_SKIP_NEXT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val playPauseIcon = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        val playPauseLabel = if (isPlaying) "Pause" else "Play"

        // NOTE: do NOT call `setSilent(true)` here. The SILENT flag it adds
        // causes Pixel's lockscreen notification filter (Android 14+) to
        // hide the notification entirely — the media card never renders
        // on the lock screen, even though `VISIBILITY_PUBLIC` and the
        // MediaStyle + MediaSession token are set correctly. The channel
        // is already `IMPORTANCE_LOW`, which handles the sound /
        // vibration / heads-up suppression. Setting silent on top of that
        // is redundant and actively harmful.
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(isPlaying)
            .setContentIntent(contentPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_widget_skip_previous, "Previous", skipPrevIntent)
            .addAction(playPauseIcon, playPauseLabel, playPauseIntent)
            .addAction(R.drawable.ic_widget_skip_next, "Next", skipNextIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 2)
                    .setMediaSession(mediaSession?.sessionCompatToken)
            )

        if (artwork != null) {
            builder.setLargeIcon(artwork)
        }

        return builder.build()
    }

    private suspend fun fetchArtworkBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val file = MediaArtworkProvider.getOrFetchFile(this@PlaybackService, url) ?: return@withContext null
            val original = BitmapFactory.decodeFile(file.path)
            if (original != null && (original.width > ARTWORK_SIZE || original.height > ARTWORK_SIZE)) {
                Bitmap.createScaledBitmap(original, ARTWORK_SIZE, ARTWORK_SIZE, true).also {
                    if (it !== original) original.recycle()
                }
            } else {
                original
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch notification artwork: ${com.parachord.shared.api.SecretRedaction.redactSecrets(url)}", e)
            null
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Now Playing",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows the current track and playback controls"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(channel)
    }

    /**
     * Custom [MediaNotification.Provider] that builds notifications using our
     * unified [buildNotification] style. This ensures ExoPlayer playback
     * (local files, SoundCloud) and external playback (Spotify, Apple Music)
     * show identical notifications in the tray.
     *
     * Media3's [DefaultMediaNotificationProvider] is replaced by this so
     * there's no visual difference between playback sources.
     */
    private inner class UnifiedMediaNotificationProvider : MediaNotification.Provider {

        override fun createNotification(
            mediaSession: MediaSession,
            customLayout: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback,
        ): MediaNotification {
            val player = mediaSession.player
            val metadata = player.mediaMetadata
            val title = metadata.title?.toString() ?: ""
            val artist = metadata.artist?.toString() ?: ""
            val isPlaying = player.isPlaying

            // Load artwork from the MediaMetadata artworkUri if we don't have it cached
            val artworkUri = metadata.artworkUri
            val artworkUrl = artworkUri?.toString()
            if (artworkUrl != null && artworkUrl != currentArtworkUrl) {
                currentArtworkUrl = artworkUrl
                currentArtworkBitmap = null
                // Fetch async and re-post via callback
                serviceScope.launch {
                    val bitmap = fetchArtworkBitmap(artworkUrl)
                    if (currentArtworkUrl == artworkUrl) {
                        currentArtworkBitmap = bitmap
                        val updated = buildNotification(title, artist, isPlaying, bitmap)
                        repostMediaNotification(isExternalForeground) {
                            onNotificationChangedCallback.onNotificationChanged(
                                MediaNotification(NOTIFICATION_ID, updated)
                            )
                        }
                    }
                }
            }

            val notification = buildNotification(title, artist, isPlaying, currentArtworkBitmap)
            return MediaNotification(NOTIFICATION_ID, notification)
        }

        override fun handleCustomCommand(
            session: MediaSession,
            action: String,
            extras: Bundle,
        ): Boolean = false
    }

    /**
     * Wraps ExoPlayer to report external playback state to MediaSession.
     *
     * During external playback (Apple Music / Spotify), ExoPlayer plays silence
     * to keep the service alive. Without this wrapper, the system media controls
     * (notification shade, lock screen) would show the silence loop's position/
     * duration instead of the actual track's. The wrapper:
     * - Reports position/duration from [PlaybackStateHolder] (the real values)
     * - Makes next/prev commands available and routes them to [PlaybackController]
     * - Delegates everything else to the real ExoPlayer
     */
    /**
     * Wraps ExoPlayer to support next/prev commands during external playback.
     *
     * During external playback, ExoPlayer plays silence with a single item.
     * Without this wrapper, the system media controls wouldn't show next/prev
     * buttons. The wrapper advertises these commands and routes them to
     * [PlaybackController].
     *
     * Position/duration are handled differently: the state observer periodically
     * seeks ExoPlayer to match the real external position, so MediaSession
     * naturally reports correct progress without any overrides here.
     */
    class ExternalPlaybackForwardingPlayer(
        private val delegate: ExoPlayer,
        private val playbackController: PlaybackController,
        private val stateHolder: PlaybackStateHolder,
        private val artworkUriMapper: (String) -> Uri? = { Uri.parse(it) },
        /** Whether the command being handled came from a known external controller (the car or an assistant); false for our own or an unidentified one. */
        private val callerIsExternalController: () -> Boolean = { false },
        private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
        private val packageName: String = DEFAULT_CAR_PACKAGE_NAME,
        private val hasFormatDrawable: (String) -> Boolean = { carAudioFormatDrawableRes(it) != null },
    ) : ForwardingPlayer(delegate) {

        /** When true, next/prev commands are available and routed to PlaybackController. */
        var externalMode = false

        /** Until this elapsed-realtime, the next play() is Media3's echo after a voice miss (see armPlaySwallow). */
        @Volatile var swallowPlayUntilMs = 0L

        /**
         * Until this elapsed-realtime, the set-items, prepare and default-position
         * seek Media3 runs after answering a voice request are its echo (see
         * armVoiceEcho): ignored, so ExoPlayer keeps what it holds. The play that
         * ends the sequence closes it.
         */
        @Volatile var ignoreItemsUntilMs = 0L

        /** Any other command ends the voice-miss window: the play that follows isn't Media3's echo. */
        private fun endVoiceMissWindow() { swallowPlayUntilMs = 0L; ignoreItemsUntilMs = 0L }

        /** A browse tap or anything else that isn't the echo: nothing more is ignored. */
        fun endVoiceEchoWindow() = endVoiceMissWindow()

        /** Whether this call is part of Media3's echo after a voice answer that changes nothing. */
        private fun inVoiceItemsEcho(): Boolean {
            val until = ignoreItemsUntilMs
            return until != 0L && voiceMissSwallowsPlay(nowMs(), until, callerIsExternalController())
        }

        private fun ignoredVoiceEcho(what: String): Boolean {
            if (!inVoiceItemsEcho()) return false
            Log.d(TAG, "Voice: ignoring Media3's $what after an answer that changes nothing")
            return true
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>) {
            if (ignoredVoiceEcho("setMediaItems")) return
            super.setMediaItems(mediaItems)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
            if (ignoredVoiceEcho("setMediaItems")) return
            super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) {
            if (ignoredVoiceEcho("setMediaItems")) return
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        override fun setMediaItem(mediaItem: MediaItem) {
            if (ignoredVoiceEcho("setMediaItem")) return
            super.setMediaItem(mediaItem)
        }

        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            if (ignoredVoiceEcho("setMediaItem")) return
            super.setMediaItem(mediaItem, startPositionMs)
        }

        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
            if (ignoredVoiceEcho("setMediaItem")) return
            super.setMediaItem(mediaItem, resetPosition)
        }

        override fun seekToDefaultPosition() {
            if (ignoredVoiceEcho("seekToDefaultPosition")) return
            super.seekToDefaultPosition()
        }

        /**
         * The session's play or pause goes to the controller's
         * togglePlayPause only while both this player and the controller
         * are external ([sessionPlayPauseGoesToController]): [externalMode]
         * arrives by an intent and can lag the controller.
         */
        private fun playPauseGoesToController(): Boolean =
            sessionPlayPauseGoesToController(externalMode, playbackController.isExternalPlaybackActive)

        /** Set while a session play or pause is with [PlaybackController.togglePlayPause]. */
        private var inControllerPlayPause = false

        private fun toggleOnController() {
            inControllerPlayPause = true
            try {
                playbackController.togglePlayPause()
            } finally {
                inControllerPlayPause = false
            }
        }

        @Volatile
        private var queueSnapshot: QueueSnapshotState = QueueSnapshotState.EMPTY

        /** Re-entrancy guard for [updateQueueSnapshot]. See KDoc on that method. */
        private var dispatching = false

        /**
         * Set of external listeners (MediaSession, etc.) that subscribed via
         * [addListener]. We re-emit a curated subset of delegate events to
         * these listeners via [delegateForwarder] — **never** by registering
         * them directly on the delegate. Filtering at this layer is the only
         * way to prevent the underlying ExoPlayer's silence-loop / single-
         * item timeline events from clobbering the synthetic queue we build
         * in [updateQueueSnapshot].
         */
        private val externalListeners =
            java.util.concurrent.CopyOnWriteArraySet<Player.Listener>()

        /**
         * Single internal listener installed on the [delegate] (lazily, on
         * first [addListener]) that re-emits a curated subset of player
         * events to [externalListeners].
         *
         * **What is forwarded** — non-timeline state events that MediaSession
         * and Android Auto need to drive Now Playing UI and trigger
         * `PlaybackController`'s `STATE_ENDED → skipNextInternal` flow during
         * ExoPlayer-native playback: `onIsPlayingChanged`,
         * `onPlaybackStateChanged`, `onPlayWhenReadyChanged`,
         * `onPositionDiscontinuity`, `onPlayerError`, `onIsLoadingChanged`,
         * `onAvailableCommandsChanged`.
         *
         * **What is DELIBERATELY NOT forwarded** — events that would corrupt
         * Auto's queue display by leaking the underlying ExoPlayer's
         * single-item silence-loop / setMediaItems timeline:
         * `onTimelineChanged`, `onMediaItemTransition`, `onTracksChanged`,
         * `onMediaMetadataChanged`. The wrapper synthesizes its own versions
         * of these events in [updateQueueSnapshot] from the real
         * `QueueManager` state, and Auto must only see those. Also
         * `onRepeatModeChanged`: the delegate's repeat is the silence loop's
         * (`REPEAT_MODE_ONE` during external playback); the session hears
         * Parachord's repeat from [publishRepeatMode] instead. Likewise
         * `onShuffleModeEnabledChanged`: Parachord shuffles its own queue and
         * never sets the delegate's shuffle; the session hears Parachord's
         * from [publishShuffleMode].
         *
         * If a regression brings back the silence-loop-shows-in-Auto bug,
         * look here first — adding a forwarded override that touches the
         * timeline surface is almost certainly the cause.
         */
        private val delegateForwarder = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                externalListeners.forEach { it.onIsPlayingChanged(isPlaying) }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                externalListeners.forEach { it.onPlaybackStateChanged(playbackState) }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                externalListeners.forEach { it.onPlayWhenReadyChanged(playWhenReady, reason) }
            }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                externalListeners.forEach {
                    it.onPositionDiscontinuity(oldPosition, newPosition, reason)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                externalListeners.forEach { it.onPlayerError(error) }
            }
            override fun onIsLoadingChanged(isLoading: Boolean) {
                externalListeners.forEach { it.onIsLoadingChanged(isLoading) }
            }
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                externalListeners.forEach { it.onAvailableCommandsChanged(availableCommands) }
            }
            // Intentionally NOT overriding: onTimelineChanged,
            // onMediaItemTransition, onTracksChanged, onMediaMetadataChanged,
            // onRepeatModeChanged. See KDoc above.
        }

        /** True once [delegateForwarder] has been installed on [delegate]. */
        private var delegateForwarderInstalled = false

        /** Internal data holder so reads of timeline + index are atomic. */
        data class QueueSnapshotState(
            val items: List<MediaItem>,
            val durationsUs: LongArray,
            val timeline: Timeline,
            val currentMediaId: String?,
            /** Car Now Playing format attribution carried on the current item's extras. */
            val currentCarFormat: com.parachord.shared.car.CarNowPlayingFormat =
                com.parachord.shared.car.CarNowPlayingFormat.NONE,
        ) {
            companion object {
                val EMPTY = QueueSnapshotState(
                    items = emptyList(),
                    durationsUs = LongArray(0),
                    timeline = QueueTimeline(emptyList(), LongArray(0)),
                    currentMediaId = null,
                )
            }
        }

        override fun isCommandAvailable(command: Int): Boolean {
            if (command == COMMAND_GET_TIMELINE ||
                command == COMMAND_GET_CURRENT_MEDIA_ITEM ||
                command == COMMAND_SEEK_TO_MEDIA_ITEM ||
                command == COMMAND_SET_REPEAT_MODE ||
                command == COMMAND_SET_SHUFFLE_MODE
            ) return true
            if (externalMode && command in EXTERNAL_COMMANDS) return true
            if (command in SKIP_COMMANDS) return true
            return super.isCommandAvailable(command)
        }

        override fun getAvailableCommands(): Commands {
            val builder = super.getAvailableCommands().buildUpon()
                .addAll(
                    COMMAND_GET_TIMELINE,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_MEDIA_ITEM,
                    COMMAND_SET_REPEAT_MODE,
                    // Shuffle is Parachord's (setShuffleModeEnabled →
                    // PlaybackController.setShuffle), so it's offered whatever
                    // the wrapped ExoPlayer reports.
                    COMMAND_SET_SHUFFLE_MODE,
                )
            // Next and Previous are the controller's, for every source (#608).
            builder.addAll(
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
            return builder.build()
        }

        /**
         * Report the real track duration (from [PlaybackStateHolder]) during
         * external playback instead of the silence-loop file's duration.
         *
         * The silence WAV (`res/raw/silence.wav`) is exactly 10 minutes
         * long. If we fall through to `super.getDuration()` while
         * `stateHolder.duration` hasn't been populated yet (track loading,
         * external state poll lagging behind), Auto receives 600_000 and
         * displays a 10:00 progress bar — sometimes briefly mid-track when
         * the external poll drops, sometimes for the whole track if the
         * race lands wrong. It also causes the bar to stall at 10:00 on
         * any track longer than 10 minutes, since Auto clamps position to
         * the reported duration.
         *
         * Return `C.TIME_UNSET` (indeterminate) instead of leaking the
         * silence WAV's duration. Auto handles the unknown-duration case
         * gracefully (no progress bar / spinner) — much better than wrong
         * data.
         */
        override fun getDuration(): Long {
            if (externalMode) {
                val real = stateHolder.state.value.duration
                return if (real > 0L) real else C.TIME_UNSET
            }
            return super.getDuration()
        }

        override fun getContentDuration(): Long {
            if (externalMode) {
                val real = stateHolder.state.value.duration
                return if (real > 0L) real else C.TIME_UNSET
            }
            return super.getContentDuration()
        }

        // ── External-mode playback-state overrides ──────────────────────
        // During external playback (Spotify Connect, Apple Music) the
        // underlying ExoPlayer plays a silent loop or stays IDLE. Without
        // these overrides, the system MediaSession (and Android Auto)
        // would see "STOPPED" and hide the Now Playing UI even when the
        // external app is actually producing audio. We surface the real
        // playback state from [PlaybackStateHolder], which is kept in sync
        // by the platform-specific handlers (SpotifyPlaybackHandler,
        // MusicKitWebBridge polling).

        override fun isPlaying(): Boolean {
            if (playerErrorOverride != null || setupErrorOverride != null) return false
            val starting = stateHolder.state.value
            if (starting.isStartingPlay && starting.startingTrack != null && starting.startingTrack.id != starting.currentTrack?.id) {
                return false
            }
            if (externalMode) {
                // Player.isPlaying is "playing now": not while the engine is
                // still starting (or stalled), which getPlaybackState reports
                // as buffering.
                val state = stateHolder.state.value
                return state.isPlaying && !state.isBuffering
            }
            return super.isPlaying()
        }

        override fun getPlayWhenReady(): Boolean {
            if (externalMode) return stateHolder.state.value.isPlaying
            return super.getPlayWhenReady()
        }

        override fun getPlaybackState(): Int {
            // Another track is starting: the car shows it loading, whatever played before.
            run {
                val state = stateHolder.state.value
                if (state.isStartingPlay && state.startingTrack != null &&
                    state.startingTrack.id != state.currentTrack?.id && playerErrorOverride == null
                ) return Player.STATE_BUFFERING
            }
            // A published error (playback or setup) always reports IDLE so car hosts
            // show the error state instead of READY/ENDED over a silence placeholder.
            if (playerErrorOverride != null || setupErrorOverride != null) return Player.STATE_IDLE
            if (externalMode) {
                // Map external state → Player state: IDLE with no track or a
                // track that failed to start; BUFFERING while a play is still
                // starting (the controller marks a track playing as its load
                // begins, and Spotify waking or MusicKit loading can take
                // seconds) or the engine has stalled; READY otherwise. As
                // READY, a play still loading showed Android Auto a Pause
                // button over silence, and a tap on it did nothing (#677);
                // as BUFFERING it shows the car's loading spinner.
                val state = stateHolder.state.value
                return when {
                    state.currentTrack == null -> Player.STATE_IDLE
                    state.isPlaying && state.isBuffering -> Player.STATE_BUFFERING
                    else -> Player.STATE_READY
                }
            }
            val local = super.getPlaybackState()
            // Only what this getter's readers see (the platform session: Android
            // Auto, the lock screen, headsets). Media3 controllers, Parachord's
            // own among them, get the player's ENDED and IDLE as events, and
            // the queue advances on them.
            if (local != Player.STATE_ENDED && local != Player.STATE_IDLE) return local
            if (super.getPlayerError() != null) return local
            return sessionStateBetweenTracks(local, playbackController.isBetweenTracks(ended = local == Player.STATE_ENDED))
        }

        override fun getCurrentPosition(): Long {
            if (externalMode) {
                val real = stateHolder.state.value.position
                if (real >= 0L) return real
            }
            return super.getCurrentPosition()
        }

        override fun getContentPosition(): Long {
            if (externalMode) {
                val real = stateHolder.state.value.position
                if (real >= 0L) return real
            }
            return super.getContentPosition()
        }

        override fun play() {
            // Suppress spurious external-playback resumes that arrive shortly
            // after a user pause. Specifically catches the
            // MusicKit-auto-resume-after-BT-disconnect cascade: when a
            // Bluetooth speaker (e.g. Spark Mini) powers off while Apple Music
            // is paused, the WebView's MusicKit briefly state-flickers
            // paused→playing→loading on audio session interruption recovery,
            // Media3 sees the playing state event and re-issues PLAY through
            // the MediaSession, which lands here. Without the guard, our
            // togglePlayPause's resume branch would re-start playback.
            // A play that comes back while this one is with the controller
            // goes to ExoPlayer: a backstop only, the routing below never
            // sends the controller's own play back to it.
            if (inControllerPlayPause) { super.play(); return }
            // The play ends Media3's echo sequence: later sets and prepares are real.
            ignoreItemsUntilMs = 0L
            // The play Media3 sends after a voice miss (or a resume while
            // something plays, which the external toggle would pause): nothing starts.
            val swallowUntil = swallowPlayUntilMs
            if (swallowUntil != 0L) {
                swallowPlayUntilMs = 0L // one-shot
                if (voiceMissSwallowsPlay(nowMs(), swallowUntil, callerIsExternalController())) {
                    Log.d(TAG, "Voice: swallowing the play that follows a miss")
                    return
                }
            }
            val external = playPauseGoesToController()
            if (external && playbackController.wasRecentlyUserPaused()) {
                Log.w(TAG, "Suppressing wrapper.play() — recent user pause (sincePauseMs=${playbackController.msSinceLastUserPause()})")
                return
            }
            // External-mode togglePlayPause is symmetric, so a Play while the
            // engine plays would pause it: Android Auto's autoplay arriving
            // after playback already resumed did exactly that.
            if (external && !com.parachord.shared.playback.playPauseCommandToggles(play = true, isPlaying = stateHolder.state.value.isPlaying)) {
                Log.w(TAG, "Suppressing wrapper.play() — already playing (toggle would pause)")
                return
            }
            if (external) { toggleOnController(); return }
            // A track on screen that ExoPlayer doesn't hold: a queue restored
            // at launch (playing skipped to the empty next item and stopped,
            // #567), or a track nothing could play (ExoPlayer is idle or in its
            // error state, where play does nothing). The controller starts it
            // through the full pipeline, where it was.
            if (playbackController.needsLoadOnPlay) { toggleOnController(); return }
            // A user's resume (lock screen, headphones, the car) that skips
            // togglePlayPause: the listener may play something else instead.
            if (playbackController.onSessionPlayPause(play = true)) return
            super.play()
        }

        override fun prepare() {
            // Media3 answers a session play on an idle player with prepare(),
            // then play() (Util.handlePlayButtonAction). With a track waiting
            // for the controller to load it, ExoPlayer holds nothing for that
            // track (or its failed item): an empty player ends at once, and
            // STATE_ENDED makes the controller advance the queue, so a
            // restored track with tracks queued after it skipped to the next.
            // play() hands the load to the controller; the controller's own
            // prepare() comes after it has cleared the load.
            if (playbackController.needsLoadOnPlay) {
                Log.d(TAG, "Not preparing ExoPlayer: the controller loads the current track on play")
                return
            }
            if (ignoredVoiceEcho("prepare")) return
            super.prepare()
        }

        override fun pause() {
            endVoiceMissWindow() // any other command ends the voice-miss window
            // External-mode togglePlayPause is SYMMETRIC: pause-when-playing,
            // resume-when-paused. So a wrapper.pause() that arrives while
            // we're already paused (e.g. spurious MediaSession command during
            // a BT route change) would flip us to PLAYING. Suppress it.
            if (inControllerPlayPause) { super.pause(); return }
            val external = playPauseGoesToController()
            if (external && !com.parachord.shared.playback.playPauseCommandToggles(play = false, isPlaying = stateHolder.state.value.isPlaying)) {
                Log.w(TAG, "Suppressing wrapper.pause() — already paused (toggle would resume)")
                return
            }
            if (external) { toggleOnController(); return }
            // A user's pause that skips togglePlayPause, told to the listener.
            playbackController.onSessionPlayPause(play = false)
            super.pause()
        }

        // Next and Previous always go to the controller's queue, whatever plays
        // (#608): the queue lives in QueueManager, and ExoPlayer holds at most
        // the one track it plays (or the silent loop, or nothing for a track
        // waiting for Play). A local track's Next went to ExoPlayer, which had
        // no next item, so the lock screen, a headset and the car did nothing;
        // its Previous restarted the track by ExoPlayer's rule, not the shared
        // one, and Listen Along never heard about either.
        override fun seekToNext() { endVoiceMissWindow(); playbackController.skipNext() }

        override fun seekToPrevious() { endVoiceMissWindow(); playbackController.skipPrevious() }

        override fun seekToNextMediaItem() { endVoiceMissWindow(); playbackController.skipNext() }

        override fun seekToPreviousMediaItem() { endVoiceMissWindow(); playbackController.skipPrevious() }

        // ── Repeat ──────────────────────────────────────────────────────
        // Parachord's repeat (PlaybackState.repeatMode), applied by the
        // controller when a track ends or Next is pressed. Never the
        // delegate's: during external playback ExoPlayer loops its silent
        // keep-alive with REPEAT_MODE_ONE, and for local files it's OFF so the
        // controller advances the queue itself. The controller sets the
        // delegate's repeat with EngineRepeatCommand, which bypasses this.

        override fun getRepeatMode(): Int = stateHolder.state.value.repeatMode.toPlayerRepeatMode()

        override fun setRepeatMode(repeatMode: Int) {
            endVoiceMissWindow()
            // Refused (Listen Along): re-publish the real value, as for shuffle.
            if (!playbackController.setRepeatMode(repeatModeFromPlayer(repeatMode))) publishRepeatMode()
        }

        // Parachord's shuffle (its own queue order), never ExoPlayer's. A
        // media-session shuffle command goes through the controller, which
        // refuses it during a spinoff or Listen Along (shared shuffleAllowed).
        override fun getShuffleModeEnabled(): Boolean = stateHolder.state.value.shuffleEnabled

        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
            endVoiceMissWindow()
            // Refused (spinoff / Listen Along): Parachord's shuffle didn't
            // change, so no state event follows. A MediaController has already
            // shown the requested value locally; re-publish the real one so the
            // car or headset doesn't keep showing it.
            if (!playbackController.setShuffle(shuffleModeEnabled)) publishShuffleMode()
        }

        // ── Synthetic timeline overrides ────────────────────────────────

        override fun getCurrentTimeline(): Timeline = queueSnapshot.timeline

        override fun getCurrentMediaItemIndex(): Int =
            if (queueSnapshot.currentMediaId != null) 0 else C.INDEX_UNSET

        /**
         * 1 when upNext is non-empty (current is at slot 0). On the last track
         * under Parachord's repeat all, Next wraps to the start of the queue,
         * so the next item is slot 0, as Media3 reports for REPEAT_MODE_ALL.
         */
        override fun getNextMediaItemIndex(): Int = when {
            queueSnapshot.items.size > 1 -> 1
            nextWrapsToStart() -> 0
            else -> C.INDEX_UNSET
        }

        /**
         * The last track of a non-empty queue under Parachord's repeat all:
         * Next starts the queue again ([com.parachord.shared.playback.advanceAction]).
         * Never during Listen Along: the session owns the end of its song, and
         * repeat can't be changed while it runs.
         */
        private fun nextWrapsToStart(): Boolean {
            val state = stateHolder.state.value
            return queueSnapshot.items.isNotEmpty() &&
                state.repeatMode == RepeatMode.ALL &&
                state.playbackContext?.type != LISTEN_ALONG_CONTEXT
        }

        override fun getPreviousMediaItemIndex(): Int = C.INDEX_UNSET

        override fun getMediaItemCount(): Int = queueSnapshot.items.size

        override fun getCurrentMediaItem(): MediaItem? = queueSnapshot.items.firstOrNull()

        /**
         * Android Auto's now-playing card derives its title/subtitle/artwork
         * from the session MediaMetadata, which Media3 reads from
         * [getMediaMetadata] — NOT [getCurrentMediaItem]. We must override it to
         * return the snapshot's current-track metadata; otherwise it delegates
         * to the wrapped ExoPlayer, which during external playback holds the
         * silence loop / cold-start placeholder (the playlist name). That left
         * the head unit showing the placeholder until the next track or an app
         * foreground refreshed the delegate. Falls back to the delegate's
         * metadata only when the snapshot has no current track (e.g. the brief
         * pre-resolve window where the valid placeholder is the right thing to
         * show).
         */
        override fun getMediaMetadata(): MediaMetadata =
            queueSnapshot.items.firstOrNull()?.mediaMetadata ?: super.getMediaMetadata()

        override fun getMediaItemAt(index: Int): MediaItem = queueSnapshot.items[index]

        override fun hasNextMediaItem(): Boolean = queueSnapshot.items.size > 1 || nextWrapsToStart()

        // hasPreviousMediaItem stays false for v1 (no history surface).
        override fun hasPreviousMediaItem(): Boolean = false

        /**
         * The lock screen / notification scrubber, and Android Auto's. Without
         * this it sought inside the silence loop, so no external engine (Spotify,
         * Apple Music, SoundCloud, Bandcamp) ever heard about it.
         *
         * Routed by the controller's own state ([PlaybackController.ownsSessionSeek]),
         * not by [externalMode]: after a failed track or the idle timeout the
         * controller leaves external playback while this player stays in
         * external mode (so the session's Play still reaches the controller),
         * and the controller's local seek, sent through the session, came back
         * here and was forwarded to it again, forever (#607). A track waiting
         * for Play to load it gets the seek too, in either mode: it moves
         * where Play starts.
         */
        override fun seekTo(positionMs: Long) {
            endVoiceMissWindow()
            if (playbackController.ownsSessionSeek) {
                playbackController.seekTo(positionMs)
                return
            }
            super.seekTo(positionMs)
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            endVoiceMissWindow()
            if (mediaItemIndex == 0) {
                // No-op for tapping the current track. Don't forward to the
                // delegate because that would seek inside the silence loop.
                return
            }
            val queueIndex = mediaItemIndex - 1
            if (queueIndex >= 0) {
                playbackController.playFromQueue(queueIndex)
            }
        }

        override fun seekToDefaultPosition(mediaItemIndex: Int) = seekTo(mediaItemIndex, 0L)

        // ── Auto reorder / remove ───────────────────────────────────────

        override fun moveMediaItem(currentIndex: Int, newIndex: Int) {
            endVoiceMissWindow()
            // Both indices include the current track at slot 0; queue
            // mutations operate on upNext, so subtract 1.
            val from = currentIndex - 1
            val to = newIndex - 1
            if (from >= 0 && to >= 0) {
                playbackController.moveInQueue(from, to)
            }
        }

        override fun removeMediaItem(index: Int) {
            endVoiceMissWindow()
            val queueIndex = index - 1
            if (queueIndex >= 0) {
                playbackController.removeFromQueue(queueIndex)
            }
        }

        override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
            endVoiceMissWindow()
            // Voice search is answered in the library callback's onAddMediaItems /
            // onSetMediaItems (CarVoice), before the session adds anything; items
            // added straight to the player are not ours to take.
            Log.w(TAG, "addMediaItems ignored (got ${mediaItems.size} items at index $index)")
        }

        // ── Listener registry ───────────────────────────────────────────

        /**
         * Register a listener for player events.
         *
         * **Filtered-forwarder strategy.** External listeners are kept in
         * [externalListeners] and never registered on the underlying
         * [delegate]. On first registration we install our single
         * [delegateForwarder] on the delegate; it re-emits a curated set of
         * non-timeline events to [externalListeners]. The wrapper itself
         * synthesizes `onTimelineChanged` / `onMediaItemTransition` from the
         * real `QueueManager` state via [updateQueueSnapshot].
         *
         * **Why not `super.addListener`?** `ForwardingPlayer.addListener`
         * registers the listener on the delegate, which then fires every
         * event the delegate emits — including the single-item silence-loop
         * `onTimelineChanged` that arrives after every `setMediaItems` call
         * (track transitions, external→external switches, prepare). When
         * those events leak through, Android Auto sees a size-1 timeline
         * after a track change and the Up Next list goes empty until the
         * next QueueManager mutation. That regression is exactly what this
         * class structure exists to prevent.
         */
        override fun addListener(listener: Player.Listener) {
            val wasFirst = externalListeners.isEmpty()
            externalListeners.add(listener)
            if (wasFirst && !delegateForwarderInstalled) {
                delegate.addListener(delegateForwarder)
                delegateForwarderInstalled = true
            }
            // DO NOT call super.addListener(listener). Doing so leaks the
            // delegate's silence-loop timeline events to Auto. See KDoc.
        }

        override fun removeListener(listener: Player.Listener) {
            externalListeners.remove(listener)
            if (externalListeners.isEmpty() && delegateForwarderInstalled) {
                delegate.removeListener(delegateForwarder)
                delegateForwarderInstalled = false
            }
            // No super.removeListener — we never called super.addListener.
        }

        /**
         * Public entry point invoked by [PlaybackService] when a new queue
         * snapshot arrives or [PlaybackStateHolder.state.currentTrack]
         * changes. Rebuilds the [QueueTimeline], swaps the volatile snapshot,
         * and dispatches synthesized [Player.Listener] events.
         *
         * **Main-thread invariant.** Caller must invoke on Looper.getMainLooper().
         *
         * **Re-entrancy.** Listener callbacks must NOT synchronously call back
         * into this method. Re-entrant calls are detected and dropped (with a
         * warning log) to avoid clobbering the snapshot mid-dispatch. Auto's
         * typical usage doesn't trigger this; the guard is defensive.
         */
        fun updateQueueSnapshot(
            currentTrack: TrackEntity?,
            upNext: List<TrackEntity>,
            currentAudioFormat: com.parachord.shared.car.CarAudioFormat =
                com.parachord.shared.car.CarAudioFormat.NONE,
            currentArtworkData: Pair<String?, ByteArray?>? = null,
        ) {
            if (dispatching) {
                Log.w(TAG, "updateQueueSnapshot called re-entrantly from a listener callback; ignoring inner call to avoid clobbering snapshot state")
                return
            }
            dispatching = true
            try {
                // INVARIANT: items.isEmpty() iff currentTrack == null. We
                // MUST NOT emit a snapshot with upNext populated but no
                // current track. Reason: our [getCurrentMediaItemIndex]
                // returns C.INDEX_UNSET (-1) when [queueSnapshot.currentMediaId]
                // is null. Media3 IPCs the timeline + currentMediaItemIndex
                // together to the controller (Android Auto), and the
                // controller's PlayerInfo.getCurrentMediaItem calls
                // timeline.getWindow(currentMediaItemIndex, ...) — i.e.
                // timeline.getWindow(-1, ...) when current is null.
                // [QueueTimeline.getWindow] doesn't bounds-check (Media3
                // contractually shouldn't call with -1 if the timeline is
                // non-empty), so an inconsistent snapshot crashes the
                // controller process with IndexOutOfBoundsException.
                //
                // Race window that hits this: user taps Collection Radio →
                // [PlaybackController.playQueue] → [QueueManager.setQueue]
                // emits a new snapshot with upNext = N immediately, but
                // [PlaybackStateHolder.currentTrack] doesn't update until
                // the routed handler starts playback ~30-100ms later. The
                // combine in [queueSnapshotJob] fires on the upNext
                // emission first, with currentTrack still null.
                //
                // Fix: when currentTrack is null, emit an empty timeline.
                // The queue becomes visible to Auto once the current
                // track lands.
                val combined: List<TrackEntity> = if (currentTrack != null) {
                    buildList {
                        add(currentTrack)
                        addAll(upNext)
                    }
                } else {
                    emptyList()
                }
                val audioFormat = if (currentTrack != null) {
                    currentAudioFormat
                } else {
                    com.parachord.shared.car.CarAudioFormat.NONE
                }
                val carFormat = if (currentTrack != null) {
                    com.parachord.shared.car.carNowPlayingFormatFor(
                        resolver = currentTrack.resolver,
                        audioFormat = audioFormat,
                        hasDrawable = hasFormatDrawable,
                    )
                } else {
                    com.parachord.shared.car.CarNowPlayingFormat.NONE
                }
                val items = combined.mapIndexed { i, t ->
                    // The current track's artwork rides as embedded bytes when the
                    // fetched artwork is for this track's URL, alongside the local
                    // content:// artworkUri from MediaArtworkProvider.
                    val data = currentArtworkData?.takeIf { it.first == t.artworkUrl && i == 0 }?.second
                    t.toAutoMediaItem(
                        carFormat = if (i == 0) carFormat else com.parachord.shared.car.CarNowPlayingFormat.NONE,
                        packageName = packageName,
                        hasFormatDrawable = hasFormatDrawable,
                        artistLink = if (i == 0) com.parachord.shared.car.carArtistLink(t.artist) else null,
                        subtitle = if (i == 0) {
                            com.parachord.shared.car.carNowPlayingSubtitle(
                                artist = t.artist,
                                resolver = t.resolver,
                                sourceIconShown = carFormat.showsSourceIcon,
                            )
                        } else {
                            null
                        },
                        artworkData = data,
                        artworkUriMapper = artworkUriMapper,
                    )
                }
                val durationsUs = LongArray(combined.size) { i ->
                    val durMs = combined[i].duration ?: 0L
                    if (durMs > 0L) durMs * 1000L else C.TIME_UNSET
                }
                val newTimeline = QueueTimeline(items, durationsUs)
                val previousMediaId = queueSnapshot.currentMediaId
                val previousMetadata = queueSnapshot.items.firstOrNull()?.mediaMetadata
                val previousCarFormat = queueSnapshot.currentCarFormat
                val newCurrentId = currentTrack?.id

                // Media3 1.5.1's MediaMetadata.equals() compares only whether `extras`
                // is null or non-null — never Bundle contents — and
                // MediaSessionLegacyStub.ControllerLegacyCbForBroadcast.updateMetadataIfChanged()
                // returns early when Objects.equals(lastMediaMetadata, newMediaMetadata)
                // is true. Because `artistLink` or a source-only icon already puts a
                // non-null Bundle in `extras` on the initial publish (while audioFormat
                // is still NONE), changing or clearing KEY_IMMERSIVE_AUDIO /
                // content-format icon URIs leaves MediaMetadata.equals() true and the
                // legacy platform session (AAOS / Android Auto) silently drops the update.
                //
                // Emit one synchronous notification with `extras = null` (keeping title,
                // artist, album, and artwork identical) so MediaSessionLegacyStub resets
                // its cached `lastMediaMetadata` before the real snapshot below publishes
                // the updated extras. Modern Media3 controllers coalesce via
                // PlayerInfoChangedHandler and only receive the final metadata.
                val extrasOnlyAttributionChange =
                    newCurrentId == previousMediaId &&
                        items.isNotEmpty() &&
                        !carFormat.hasSameAttributionAs(previousCarFormat) &&
                        items[0].mediaMetadata == previousMetadata &&
                        items[0].mediaMetadata.extras != null
                if (extrasOnlyAttributionChange) {
                    val flushedMetadata = items[0].mediaMetadata.buildUpon().setExtras(null).build()
                    val flushedItems = items.toMutableList().apply {
                        this[0] = this[0].buildUpon().setMediaMetadata(flushedMetadata).build()
                    }
                    queueSnapshot = QueueSnapshotState(
                        items = flushedItems,
                        durationsUs = durationsUs,
                        timeline = QueueTimeline(flushedItems, durationsUs),
                        currentMediaId = newCurrentId,
                        currentCarFormat = previousCarFormat,
                    )
                    for (listener in externalListeners) {
                        listener.onMediaMetadataChanged(flushedMetadata)
                    }
                }

                queueSnapshot = QueueSnapshotState(
                    items = items,
                    durationsUs = durationsUs,
                    timeline = newTimeline,
                    currentMediaId = newCurrentId,
                    currentCarFormat = carFormat,
                )

                // Re-emit timeline change to all external listeners.
                for (listener in externalListeners) {
                    listener.onTimelineChanged(
                        newTimeline,
                        Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED,
                    )
                }
                // Fire onMediaItemTransition only when the current track actually
                // changed (an upNext-only mutation is a timeline change, not a
                // transition).
                if (newCurrentId != previousMediaId) {
                    val newItem = items.firstOrNull()
                    val newMetadata = newItem?.mediaMetadata ?: MediaMetadata.EMPTY
                    for (listener in externalListeners) {
                        listener.onMediaItemTransition(
                            newItem,
                            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                        )
                        // Media3's session updates its now-playing MediaMetadata
                        // field on EVENT_MEDIA_METADATA_CHANGED specifically —
                        // onMediaItemTransition alone won't refresh the card.
                        // Without this, Auto keeps the stale delegate metadata
                        // (the cold-start placeholder) on the first track.
                        listener.onMediaMetadataChanged(newMetadata)
                    }
                } else if (items.isNotEmpty() &&
                    // Media3's MediaMetadata.equals leaves extras out, so a
                    // format-attribution change is checked on its own.
                    (items[0].mediaMetadata != previousMetadata || !carFormat.hasSameAttributionAs(previousCarFormat))
                ) {
                    // Same track, new metadata: usually its artwork, which
                    // PlaybackController.enrichArtworkIfMissing fills in after
                    // the track starts. Auto's card only refreshes on this
                    // event, so without it the cover stayed blank unless a
                    // later refresh (the duration one) happened to fire (#448).
                    val newMetadata = items[0].mediaMetadata
                    for (listener in externalListeners) {
                        listener.onMediaMetadataChanged(newMetadata)
                    }
                }
            } finally {
                dispatching = false
            }
        }

        /**
         * Force Android Auto to re-read [getMediaMetadata] + [getDuration] for
         * the current track WITHOUT a track change. External handlers (Spotify
         * Web API, MusicKit) report the real track duration via polling ~1s
         * AFTER playback starts — by then the track-transition event has already
         * fired with duration still 0/UNSET, and nothing re-fires when the
         * duration lands. Media3 rebuilds the platform MediaMetadataCompat
         * (which carries METADATA_KEY_DURATION, sourced from getDuration()) on
         * EVENT_MEDIA_METADATA_CHANGED, so re-emitting that event makes Auto
         * pick up the now-known duration. Without this, the head unit shows 0:00
         * until the app is foregrounded or the next track transitions.
         */
        /**
         * Tell the session (lock screen, Android Auto) that Parachord's repeat
         * changed. [PlaybackService] calls it, on the main thread, whenever
         * [PlaybackState.repeatMode] changes, whether the app's button or the
         * session's own command changed it.
         */
        fun publishRepeatMode() {
            val mode = repeatMode
            for (listener in externalListeners) {
                listener.onRepeatModeChanged(mode)
            }
        }

        /**
         * Tell the session that Parachord's shuffle is [getShuffleModeEnabled].
         * [PlaybackService] calls it, on the main thread, whenever
         * [PlaybackState.shuffleEnabled] changes; [setShuffleModeEnabled] calls
         * it when the controller refused the change.
         */
        fun publishShuffleMode() {
            val enabled = shuffleModeEnabled
            for (listener in externalListeners) {
                listener.onShuffleModeEnabledChanged(enabled)
            }
        }

        /**
         * Tell the session the external engine's state changed (started,
         * stalled, paused): [getPlaybackState] and [isPlaying] read
         * [stateHolder], which no player event follows on its own.
         */
        /** Whether the last announcement was a starting track's loading state. */
        private var announcedStarting = false

        fun publishExternalPlaybackState() {
            if (dispatching) return
            val s0 = stateHolder.state.value
            val starting = s0.isStartingPlay && s0.startingTrack != null && s0.startingTrack.id != s0.currentTrack?.id
            // A local player reports its own state; only a starting track (and its
            // end) needs announcing when no external engine plays.
            if (!externalMode && !starting && !announcedStarting) return
            announcedStarting = starting
            val state = playbackState
            val playing = isPlaying
            for (listener in externalListeners) {
                listener.onPlaybackStateChanged(state)
                listener.onIsPlayingChanged(playing)
            }
        }

        fun publishMetadataRefresh() {
            if (dispatching) return
            val metadata = getMediaMetadata()
            for (listener in externalListeners) {
                listener.onMediaMetadataChanged(metadata)
            }
        }

        /**
         * A track that couldn't start, reported as the player's error so
         * Android Auto shows [message] on the car screen instead of an
         * endless spinner (#446: Spotify not running, and it can't be opened
         * from the background). Null clears it.
         *
         * Both [playerErrorOverride] and [setupErrorOverride] force
         * `isPlaying() == false` and `STATE_IDLE` for local playback too
         * (not only `externalMode`), so errors must only be set when nothing
         * is actively playing.
         */
        @Volatile
        private var playerErrorOverride: PlaybackException? = null

        @Volatile
        private var setupErrorOverride: PlaybackException? = null

        override fun getPlayerError(): PlaybackException? =
            playerErrorOverride ?: setupErrorOverride ?: super.getPlayerError()

        fun isShowingSetupResolvedError(message: String): Boolean {
            val current = playerErrorOverride ?: return false
            return current.errorCode == PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED &&
                current.message == message
        }

        fun syncErrorOverrides(playerError: PlaybackException?, setupError: PlaybackException?) {
            val previous = playerErrorOverride ?: setupErrorOverride
            playerErrorOverride = playerError
            setupErrorOverride = setupError
            val effective = playerError ?: setupError
            if (previous?.errorCode == effective?.errorCode &&
                previous?.message == effective?.message &&
                (previous == null) == (effective == null)
            ) return
            emitErrorToListeners(effective)
        }

        private fun emitErrorToListeners(error: PlaybackException?) {
            val state = playbackState
            for (listener in externalListeners) {
                listener.onPlayerErrorChanged(error)
                if (error != null) listener.onPlayerError(error)
                listener.onPlaybackStateChanged(state)
                listener.onIsPlayingChanged(isPlaying)
            }
        }

        companion object {
            fun RepeatMode.toPlayerRepeatMode(): Int = when (this) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            }

            fun repeatModeFromPlayer(mode: Int): RepeatMode = when (mode) {
                Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                else -> RepeatMode.OFF
            }

            private val SKIP_COMMANDS = setOf(
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
            private val EXTERNAL_COMMANDS = setOf(
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                COMMAND_GET_TIMELINE, COMMAND_GET_CURRENT_MEDIA_ITEM,
                COMMAND_SEEK_TO_MEDIA_ITEM,
            )
        }
    }
}

/**
 * Resolve a guaranteed-non-blank title/subtitle pair for the synchronous
 * play-dispatch placeholder, in priority order:
 *   1. Whatever Android Auto sent on the source MediaItem (usually empty — Auto
 *      hands back a bare mediaId).
 *   2. The cached browse-tile metadata for that mediaId (the real playlist /
 *      track name we served moments ago).
 *   3. A generic non-blank fallback.
 *
 * Both fields MUST be non-blank: Auto's GH.MediaPlaybackMonitor rejects a
 * session whose current item lacks either, reverting the head unit to browse.
 * Blank/whitespace strings are treated as missing. Pure function — unit-tested
 * in PlaybackServicePlaceholderTest.
 */
/**
 * Re-posts the media notification once its artwork has loaded, without letting
 * a refused foreground start kill the app. Returns whether it was posted.
 *
 * [post] hands the notification to Media3's provider callback, which may start
 * the service in the foreground. With the app in the background (the phone
 * locked, playback started from a link), Android refuses that with
 * `ForegroundServiceStartNotAllowedException`. Media3 1.5.1 catches it when it
 * updates the notification itself, but not on this callback path, so it reached
 * the service scope uncaught and the process died. That exception is an
 * [IllegalStateException]; anything else still propagates.
 *
 * During external playback the service posts
 * its own notification and stays foreground by itself (`promoteToForeground`),
 * so nothing is re-posted through Media3 then: the `onUpdateNotification`
 * overrides skip Media3 for the same reason.
 */
internal fun repostMediaNotification(externalForeground: Boolean, post: () -> Unit): Boolean {
    if (externalForeground) return false
    return try {
        post()
        true
    } catch (e: IllegalStateException) {
        android.util.Log.w("PlaybackService", "Notification update refused: ${e.message}")
        false
    }
}

/** The [page] of [items] Auto asked for; everything when it didn't page. */
internal fun <T> pageOf(items: List<T>, page: Int, pageSize: Int): List<T> {
    if (pageSize <= 0 || pageSize == Int.MAX_VALUE) return items
    val start = page.toLong() * pageSize
    if (start >= items.size) return emptyList()
    return items.subList(start.toInt(), minOf(start.toInt() + pageSize, items.size))
}

/**
 * If [stored] is a local playlist-mosaic artwork URL — a file URI into our
 * private `filesDir/playlist_mosaics/` (handles both `file:/…` and `file:///…`
 * forms) — return the bare mosaic file name with any cache-bust query stripped.
 * Otherwise null (other URLs are bridged through [MediaArtworkProvider] in
 * `PlaybackService.autoArtworkUri`). Pure + unit-tested.
 */
internal fun mosaicFileNameFromStored(stored: String?): String? =
    com.parachord.shared.metadata.PlaylistMosaicPaths.fileName(stored)

internal fun resolvePlaceholderTitleSubtitle(
    sourceTitle: CharSequence?,
    sourceSubtitle: CharSequence?,
    cachedTitle: String?,
    cachedSubtitle: String?,
): Pair<String, String> {
    val title = sourceTitle?.toString()?.takeIf { it.isNotBlank() }
        ?: cachedTitle?.takeIf { it.isNotBlank() }
        ?: "Loading…"
    val subtitle = sourceSubtitle?.toString()?.takeIf { it.isNotBlank() }
        ?: cachedSubtitle?.takeIf { it.isNotBlank() }
        ?: "Parachord"
    return title to subtitle
}
