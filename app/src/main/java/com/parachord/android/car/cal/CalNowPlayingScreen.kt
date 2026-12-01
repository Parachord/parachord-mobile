package com.parachord.android.car.cal

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.media.model.MediaPlaybackTemplate
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.parachord.android.R
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.playback.effectiveArtwork
import com.parachord.android.playback.effectiveTrack
import com.parachord.android.playback.showsLoading
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.car.CarNowPlayingButton
import com.parachord.shared.car.carNowPlayingButtons
import com.parachord.shared.car.carNowPlayingStatus
import com.parachord.shared.car.carNowPlayingTitle
import com.parachord.shared.playback.PlaybackMessages
import com.parachord.shared.playback.resolverDisplayName
import com.parachord.shared.playback.shuffleAllowed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * The car's Now Playing screen:
 * - On hosts negotiating Car App API 8+ (`supportsCal18MediaTemplates()`): renders
 *   `MediaPlaybackTemplate` (the host draws playback controls + Media3 Heart from
 *   the registered session; the header carries Spinoff, Shuffle, and Queue).
 * - On hosts negotiating API 6–7 (production AAOS hosts with `hostMaxApiLevel=6`):
 *   renders a `PaneTemplate` with album art, track/artist/status rows, primary
 *   Play/Pause + Next buttons, and Heart + Queue in the header action strip.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalNowPlayingScreen(carContext: CarContext) : Screen(carContext) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val playback: CalPlaybackBridge by lazy { GlobalContext.get().get() }
    private val stateHolder: PlaybackStateHolder by lazy { GlobalContext.get().get() }
    private val libraryRepository: LibraryRepository by lazy { GlobalContext.get().get() }
    private val trackResolverCache: TrackResolverCache by lazy { GlobalContext.get().get() }
    private val art: CalArt by lazy { GlobalContext.get().get() }

    private var currentTrackLoved: Boolean = false
    private var shownArtworkUrl: String? = null
    private var lastRenderedKey: List<Any?>? = null

    init {
        val lovedFlow = stateHolder.state
            .map { it.currentTrack?.let { t -> t.title to t.artist } }
            .distinctUntilChanged()
            .flatMapLatest { pair ->
                if (pair == null) flowOf(false)
                else libraryRepository.isTrackInCollection(pair.first, pair.second)
            }
        scope.launch {
            combine(
                stateHolder.state,
                lovedFlow,
                trackResolverCache.trackArtwork,
            ) { state, loved, trackArt ->
                currentTrackLoved = loved
                renderKey(state, loved, trackArt)
            }
                .distinctUntilChanged()
                .collect { key ->
                    if (stateHolder.state.value.currentTrack == null) {
                        // Playback stopped and cleared — remove this screen
                        // specifically (even if CalQueueScreen is above it) so
                        // the user is never stranded on an empty dark surface.
                        screenManager.remove(this@CalNowPlayingScreen)
                    } else if (lastRenderedKey != null && key != lastRenderedKey) {
                        invalidate()
                    }
                }
        }
        scope.launch {
            art.loadedUrls.collect { url ->
                if (url == shownArtworkUrl) invalidate()
            }
        }
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) {
                    scope.cancel()
                }
            },
        )
    }

    private fun renderKey(
        state: com.parachord.android.playback.PlaybackState,
        loved: Boolean,
        trackArt: Map<String, String>,
    ): List<Any?> = if (carContext.supportsCal18MediaTemplates()) {
        listOf(
            state.currentTrack != null,
            state.playingQualityLabel,
            state.shuffleEnabled,
            state.spinoffMode,
            state.spinoffAvailable,
            state.spinoffLoading,
            state.playbackContext?.type,
        )
    } else {
        val effective = state.effectiveTrack
        listOf(
            state.currentTrack?.id,
            state.currentTrack?.resolver,
            state.playingQualityLabel,
            effective?.title,
            effective?.artist,
            effective?.album,
            state.effectiveArtwork(trackArt),
            state.isPlaying,
            state.isBuffering,
            state.showsLoading,
            loved,
            state.shuffleEnabled,
            state.spinoffMode,
            state.playbackContext?.type,
            state.playbackContext?.name,
        )
    }

    override fun onGetTemplate(): Template {
        val state = stateHolder.state.value
        lastRenderedKey = renderKey(state, currentTrackLoved, trackResolverCache.trackArtwork.value)
        if (!carContext.supportsCal18MediaTemplates()) {
            return legacyPaneTemplate()
        }
        val header = Header.Builder()
            .setTitle(carNowPlayingTitle(state.playingQualityLabel))
            .setStartHeaderAction(Action.BACK)
        // Heart/Love is already rendered on the playback bar from our Media3
        // session's custom action, so only Spinoff is read from the shared rule
        // for the header (passing loved = false ignores the heart slot).
        val spinoffButton = carNowPlayingButtons(
            loved = false,
            spinoffMode = state.spinoffMode,
            spinoffAvailable = state.spinoffAvailable,
            spinoffLoading = state.spinoffLoading,
        ).firstOrNull { it == CarNowPlayingButton.SPINOFF || it == CarNowPlayingButton.END_SPINOFF }
        if (spinoffButton != null) {
            val active = spinoffButton == CarNowPlayingButton.END_SPINOFF
            header.addEndHeaderAction(
                Action.Builder()
                    .setIcon(
                        CarIcon.Builder(
                            IconCompat.createWithResource(
                                carContext,
                                if (active) R.drawable.ic_auto_spinoff_active else R.drawable.ic_auto_spinoff,
                            ),
                        ).build(),
                    )
                    .setTitle(if (active) "End Spinoff" else "Spinoff")
                    .setOnClickListener { playback.toggleSpinoff() }
                    .build(),
            )
        }
        // Shuffle: disabled (never hidden) during a spinoff or Listen Along, the
        // shared rule — the phone's button is disabled there too.
        val shuffleAllowed = shuffleAllowed(state.spinoffMode, state.playbackContext?.type)
        header.addEndHeaderAction(
            Action.Builder()
                .setIcon(
                    CarIcon.Builder(
                        IconCompat.createWithResource(
                            carContext,
                            if (state.shuffleEnabled) R.drawable.ic_auto_shuffle_active else R.drawable.ic_auto_shuffle,
                        ),
                    ).build(),
                )
                .setTitle("Shuffle")
                .setEnabled(shuffleAllowed)
                .setOnClickListener { playback.toggleShuffle() }
                .build(),
        )
        header.addEndHeaderAction(
            Action.Builder()
                .setTitle("Queue")
                .setOnClickListener {
                    screenManager.push(CalQueueScreen(carContext))
                }
                .build(),
        )
        return MediaPlaybackTemplate.Builder()
            .setHeader(header.build())
            .build()
    }

    /** API 6–7 fallback: `PaneTemplate` with cover art, Play/Pause + Next, and Heart + Queue. */
    private fun legacyPaneTemplate(): Template {
        val state = stateHolder.state.value
        val track = state.effectiveTrack
        val trackArt = trackResolverCache.trackArtwork.value
        val artUrl = state.effectiveArtwork(trackArt)?.takeIf { it.isNotBlank() }
        shownArtworkUrl = artUrl
        val artIcon = if (artUrl != null) {
            art.load(carContext, artUrl)
            art.icon(artUrl)
        } else {
            null
        }
        val subtitle = listOfNotNull(
            track?.artist?.takeIf { it.isNotBlank() },
            track?.album?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        val statusLine = carNowPlayingStatus(
            isPlaying = state.isPlaying,
            showsLoading = state.showsLoading,
            resolverName = state.currentTrack?.resolver?.takeIf { it.isNotBlank() }?.let(::resolverDisplayName),
            qualityLabel = state.playingQualityLabel,
            spinoffMode = state.spinoffMode,
            shuffleEnabled = state.shuffleEnabled,
        )
        val contextLine = state.playbackContext?.let {
            PlaybackMessages.contextLabel(it.type, it.name)
        }
        val pane = Pane.Builder()
            .apply {
                if (artIcon != null) setImage(artIcon)
                addRow(
                    Row.Builder()
                        .setTitle(track?.title?.ifBlank { "Untitled" } ?: "Nothing playing")
                        .apply { if (subtitle.isNotBlank()) addText(subtitle) }
                        .build(),
                )
                addRow(
                    Row.Builder()
                        .setTitle(statusLine)
                        .apply { if (!contextLine.isNullOrBlank()) addText(contextLine) }
                        .build(),
                )
            }
            .addAction(
                Action.Builder()
                    .setTitle(if (state.isPlaying) "Pause" else "Play")
                    .setFlags(Action.FLAG_PRIMARY)
                    .setOnClickListener { playback.togglePlayPause() }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle("Next")
                    .setOnClickListener { playback.skipNext() }
                    .build(),
            )
            .build()
        // ActionStrip on PaneTemplate allows up to 2 actions (max 1 custom title):
        // Heart (icon-only) + Queue (titled). Spinoff and Shuffle live on Queue.
        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setIcon(
                        CarIcon.Builder(
                            IconCompat.createWithResource(
                                carContext,
                                if (currentTrackLoved) R.drawable.ic_auto_heart_filled else R.drawable.ic_auto_heart_outline,
                            ),
                        ).build(),
                    )
                    .setOnClickListener { playback.toggleLove() }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle("Queue")
                    .setOnClickListener {
                        screenManager.push(CalQueueScreen(carContext))
                    }
                    .build(),
            )
            .build()
        @Suppress("DEPRECATION")
        return PaneTemplate.Builder(pane)
            .setTitle("Now Playing")
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStrip)
            .build()
    }
}
