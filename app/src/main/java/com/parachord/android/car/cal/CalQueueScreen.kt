package com.parachord.android.car.cal

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.RowSection
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.SectionedItemTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.parachord.android.R
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.playback.carArtworkFor
import com.parachord.android.playback.effectiveArtwork
import com.parachord.android.playback.effectiveTrack
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.car.CarNowPlayingButton
import com.parachord.shared.car.carNowPlayingButtons
import com.parachord.shared.playback.PlaybackMessages
import com.parachord.shared.playback.shuffleAllowed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * The car's queue: `SectionedItemTemplate` on API 8+ or `ListTemplate` (with a
 * Spinoff + Shuffle Controls section) on API 6–7. Lists the current track, then
 * Up Next (capped to the host's list limit); a row tap is `playFromQueue` and
 * that is all the queue does — no reordering, no removal, no clear.
 */
class CalQueueScreen(carContext: CarContext) : Screen(carContext) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val playback: CalPlaybackBridge by lazy { GlobalContext.get().get() }
    private val stateHolder: PlaybackStateHolder by lazy { GlobalContext.get().get() }
    private val trackResolverCache: TrackResolverCache by lazy { GlobalContext.get().get() }
    private val art: CalArt by lazy { GlobalContext.get().get() }

    private var shownArtworkUrls: Set<String> = emptySet()

    init {
        scope.launch {
            // The state flow ticks with the position; the queue's rows only
            // change when the current track, Up Next, context, or resolved art does.
            combine(stateHolder.state, trackResolverCache.trackArtwork) { state, trackArt ->
                val cap = carListLimit(carContext)
                val currentArt = state.effectiveArtwork(trackArt)
                val upNextKeys = state.upNext.take(cap).map { t ->
                    "${t.id}:${carArtworkFor(t, trackArt).orEmpty()}"
                }
                listOf(
                    state.currentTrack?.id,
                    currentArt,
                    state.playbackContext?.type,
                    state.playbackContext?.name,
                    state.shuffleEnabled,
                    state.spinoffMode,
                    state.spinoffAvailable,
                    state.spinoffLoading,
                    upNextKeys,
                )
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { invalidate() }
        }
        scope.launch {
            art.loadedUrls.collect { url ->
                if (url in shownArtworkUrls) invalidate()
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

    override fun onGetTemplate(): Template {
        val state = stateHolder.state.value
        val trackArt = trackResolverCache.trackArtwork.value
        val current = state.effectiveTrack
        val upNext = state.upNext
        val limit = carListLimit(carContext)
        val shownUrls = HashSet<String>()
        val contextLine = state.playbackContext?.let {
            PlaybackMessages.contextLabel(it.type, it.name)
        }
        val titleText = contextLine?.let { "$it — Queue" } ?: "Queue"
        val controlRows = if (!carContext.supportsCal18MediaTemplates() && state.currentTrack != null) {
            buildList {
                val spinoffButton = carNowPlayingButtons(
                    loved = false,
                    spinoffMode = state.spinoffMode,
                    spinoffAvailable = state.spinoffAvailable,
                    spinoffLoading = state.spinoffLoading,
                ).firstOrNull { it == CarNowPlayingButton.SPINOFF || it == CarNowPlayingButton.END_SPINOFF }
                if (spinoffButton != null) {
                    val active = spinoffButton == CarNowPlayingButton.END_SPINOFF
                    add(
                        Row.Builder()
                            .setTitle(if (active) "End Spinoff" else "Start Spinoff")
                            .setImage(
                                CarIcon.Builder(
                                    IconCompat.createWithResource(
                                        carContext,
                                        if (active) R.drawable.ic_auto_spinoff_active else R.drawable.ic_auto_spinoff,
                                    ),
                                ).build(),
                            )
                            .setOnClickListener { playback.toggleSpinoff() }
                            .build(),
                    )
                }
                val canShuffle = shuffleAllowed(state.spinoffMode, state.playbackContext?.type)
                add(
                    Row.Builder()
                        .setTitle(if (state.shuffleEnabled) "Shuffle: On" else "Shuffle: Off")
                        .setImage(
                            CarIcon.Builder(
                                IconCompat.createWithResource(
                                    carContext,
                                    if (state.shuffleEnabled) R.drawable.ic_auto_shuffle_active else R.drawable.ic_auto_shuffle,
                                ),
                            ).build(),
                        )
                        .setEnabled(canShuffle)
                        .setOnClickListener { playback.toggleShuffle() }
                        .build(),
                )
            }
        } else {
            emptyList()
        }
        val rows = buildList {
            var remaining = (limit - controlRows.size).coerceAtLeast(0)
            if (current != null && remaining > 0) {
                val artUrl = state.effectiveArtwork(trackArt)
                if (!artUrl.isNullOrBlank()) {
                    shownUrls.add(artUrl)
                    art.load(carContext, artUrl)
                }
                add(
                    Row.Builder()
                        .setTitle("Now Playing: ${current.title.ifBlank { "Untitled" }}")
                        .apply { if (current.artist.isNotBlank()) addText(current.artist) }
                        .setImageWhenReady(art.icon(artUrl))
                        .build(),
                )
                remaining--
            }
            upNext.take(remaining.coerceAtLeast(0)).forEachIndexed { index, track ->
                val artUrl = carArtworkFor(track, trackArt)
                if (!artUrl.isNullOrBlank()) {
                    shownUrls.add(artUrl)
                    art.load(carContext, artUrl)
                }
                add(
                    Row.Builder()
                        .setTitle(track.title.ifBlank { "Untitled" })
                        .apply { if (track.artist.isNotBlank()) addText(track.artist) }
                        .setImageWhenReady(art.icon(artUrl))
                        .setOnClickListener {
                            playback.playFromQueue(index)
                        }
                        .build(),
                )
            }
        }
        shownArtworkUrls = shownUrls
        if (!carContext.supportsCal18MediaTemplates()) {
            @Suppress("DEPRECATION")
            val builder = ListTemplate.Builder()
                .setTitle(titleText)
                .setHeaderAction(Action.BACK)
            if (rows.isEmpty() && controlRows.isEmpty()) {
                return builder
                    .setSingleList(ItemList.Builder().setNoItemsMessage("Queue is empty").build())
                    .build()
            }
            if (controlRows.isNotEmpty()) {
                val controls = ItemList.Builder().apply { controlRows.forEach { addItem(it) } }.build()
                builder.addSectionedList(SectionedItemList.create(controls, "Controls"))
            }
            if (rows.isNotEmpty()) {
                val queueList = ItemList.Builder().apply { rows.forEach { addItem(it) } }.build()
                builder.addSectionedList(SectionedItemList.create(queueList, "Queue"))
            }
            return builder.build()
        }
        val queue = RowSection.Builder()
            .setTitle("Queue")
            .apply { rows.forEach { addItem(it) } }
            .setNoItemsMessage("Queue is empty")
            .build()
        return SectionedItemTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(titleText)
                    .setStartHeaderAction(Action.BACK)
                    .build(),
            )
            .setSections(listOf(queue))
            .build()
    }
}
