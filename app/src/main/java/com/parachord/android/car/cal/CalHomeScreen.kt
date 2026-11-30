package com.parachord.android.car.cal

import android.content.Intent
import android.content.pm.PackageManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridSection
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.RowSection
import androidx.car.app.model.Section
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.SectionedItemTemplate
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.parachord.android.R
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.ui.ParachordActivity
import com.parachord.shared.car.CarBrowse
import com.parachord.shared.car.CarForYouShape
import com.parachord.shared.car.CarIds
import com.parachord.shared.car.CarItem
import com.parachord.shared.car.carForYouSections
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.HistoryMixesRepository
import com.parachord.shared.repository.RecommendationsError
import com.parachord.shared.repository.RecommendationsRepository
import com.parachord.shared.repository.loadRecommendationsPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * The car home as a `TabTemplate` (API 6+):
 * - **Library**: draws the shared [CarBrowse] root (`Playlists`, `Loved Songs`,
 *   `Collection Radio`) plus the parked-only "Open Parachord" row on AAOS
 *   (`SectionedItemTemplate` on API 8+, `ListTemplate` on API 6–7).
 * - **For You**: albums, artists, and playlists from the shared recommendations
 *   page (single-track rows omitted via shared [carForYouSections]), rendered as
 *   `GridSection`s on API 8+ or a `GridTemplate` (with `MessageTemplate` when
 *   empty) on API 6–7.
 * - **Now Playing**: pushes [CalNowPlayingScreen] (`MediaPlaybackTemplate` on
 *   API 8+, `PaneTemplate` on API 6–7).
 * - **Search**: pushes `SearchTemplate`.
 */
class CalHomeScreen(carContext: CarContext) : Screen(carContext) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val carBrowse: CarBrowse by lazy { GlobalContext.get().get() }
    private val recommendationsRepository: RecommendationsRepository by lazy { GlobalContext.get().get() }
    private val historyMixesRepository: HistoryMixesRepository by lazy { GlobalContext.get().get() }
    private val playback: CalPlaybackBridge by lazy { GlobalContext.get().get() }
    private val art: CalArt by lazy { GlobalContext.get().get() }
    private val stateHolder: PlaybackStateHolder by lazy { GlobalContext.get().get() }

    private val isAutomotive: Boolean by lazy {
        carContext.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
    }

    private var activeTabId = TAB_LIBRARY
    private var rootItems: List<CarItem> = emptyList()
    private var libraryLoaded = false
    private var libraryJob: Job? = null
    private var recommendationsJob: Job? = null
    private var activeTabArtworkUrls: Set<String> = emptySet()
    private val enrichedRecKeys = HashSet<String>()

    init {
        scope.launch {
            recommendationsRepository.page.drop(1).collect {
                if (activeTabId == TAB_FOR_YOU) invalidate()
            }
        }
        scope.launch {
            art.loadedUrls.collect { url ->
                if (url in activeTabArtworkUrls) invalidate()
            }
        }
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        // Initial load and refresh when returning from the full
                        // app (new playlists or newly connected services).
                        loadLibrary()
                        loadRecommendations()
                    }
                    Lifecycle.Event.ON_DESTROY -> scope.cancel()
                    else -> Unit
                }
            },
        )
    }

    override fun onGetTemplate(): Template {
        val callback = object : TabTemplate.TabCallback {
            override fun onTabSelected(contentId: String) {
                when (contentId) {
                    TAB_SEARCH -> {
                        screenManager.push(CalSearchScreen(carContext))
                    }
                    TAB_NOW_PLAYING -> {
                        // Only once something has played: the host renders the
                        // playback view from the session, and with nothing
                        // playing it is an empty dark surface.
                        if (stateHolder.state.value.currentTrack != null) {
                            screenManager.push(CalNowPlayingScreen(carContext))
                        } else {
                            CarToast.makeText(carContext, "Nothing playing yet", CarToast.LENGTH_SHORT).show()
                            invalidate()
                        }
                    }
                    else -> {
                        activeTabId = contentId
                        if (contentId == TAB_FOR_YOU) {
                            loadRecommendations()
                        }
                        invalidate()
                    }
                }
            }
        }
        return TabTemplate.Builder(callback)
            .setHeaderAction(Action.APP_ICON)
            .addTab(
                Tab.Builder().setTitle("Library").setContentId(TAB_LIBRARY)
                    .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_car_library)).build())
                    .build(),
            )
            .addTab(
                Tab.Builder().setTitle("For You").setContentId(TAB_FOR_YOU)
                    .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_auto_heart_outline)).build())
                    .build(),
            )
            .addTab(
                Tab.Builder().setTitle("Now Playing").setContentId(TAB_NOW_PLAYING)
                    .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_car_play)).build())
                    .build(),
            )
            .addTab(
                Tab.Builder().setTitle("Search").setContentId(TAB_SEARCH)
                    .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_car_search)).build())
                    .build(),
            )
            .setTabContents(
                TabContents.Builder(
                    when (activeTabId) {
                        TAB_FOR_YOU -> forYouTemplate()
                        else -> libraryTemplate()
                    },
                ).build(),
            )
            .setActiveTabContentId(activeTabId)
            .build()
    }

    // ── Library tab (shared CarBrowse root) ──────────────────────────

    private fun libraryTemplate(): Template {
        val reserved = if (isAutomotive) 1 else 0
        val limit = (carListLimit(carContext) - reserved).coerceAtLeast(1)
        val shownUrls = HashSet<String>()
        val emptyMsg = if (!libraryLoaded) "Loading…" else "Nothing here yet"
        val rows = rootItems.take(limit).map { item ->
            carBrowseItemRow(
                carContext = carContext,
                item = item,
                art = art,
                shownUrls = shownUrls,
                onBrowse = { child ->
                    screenManager.push(
                        CalBrowseScreen(
                            carContext = carContext,
                            parentId = child.id,
                            title = child.title.ifBlank { "Library" },
                        ),
                    )
                },
                onPlay = { child -> playback.playCarItem(child.id) },
            )
        }
        activeTabArtworkUrls = shownUrls
        if (!carContext.supportsCal18MediaTemplates()) {
            if (!libraryLoaded && rows.isEmpty()) {
                return ListTemplate.Builder().setLoading(true).build()
            }
            if (rows.isEmpty() && !isAutomotive) {
                return ListTemplate.Builder()
                    .setSingleList(ItemList.Builder().setNoItemsMessage(emptyMsg).build())
                    .build()
            }
            return ListTemplate.Builder()
                .apply {
                    if (rows.isNotEmpty()) {
                        val libraryList = ItemList.Builder()
                            .apply { rows.forEach { addItem(it) } }
                            .build()
                        addSectionedList(SectionedItemList.create(libraryList, "Library"))
                    }
                    if (isAutomotive) {
                        addSectionedList(
                            SectionedItemList.create(
                                ItemList.Builder().addItem(settingsRow()).build(),
                                "Full app",
                            ),
                        )
                    }
                }
                .build()
        }
        val library = RowSection.Builder()
            .setTitle("Library")
            .apply { rows.forEach { addItem(it) } }
            .setNoItemsMessage(emptyMsg)
            .build()
        val sections = buildList<Section<*>> {
            add(library)
            if (isAutomotive) add(settingsSection())
        }
        return SectionedItemTemplate.Builder()
            .setHeader(Header.Builder().setTitle("Parachord").build())
            .setSections(sections)
            .build()
    }

    /** The parked-only way into the full app on AAOS (settings, accounts, setup). */
    private fun settingsRow(): Row =
        Row.Builder()
            .setTitle("Open Parachord")
            .addText("Settings and setup — parked")
            .setImage(
                CarIcon.Builder(
                    IconCompat.createWithResource(carContext, R.drawable.ic_car_settings),
                ).build(),
            )
            .setOnClickListener {
                // From the application context, not the CarContext: the
                // CarContext targets the host's virtual display (the
                // SecurityException "with launchDisplayId=13"), while the
                // app context starts ParachordActivity on the car's own display.
                carContext.applicationContext.startActivity(
                    Intent(carContext, ParachordActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            .build()

    private fun settingsSection(): Section<*> =
        RowSection.Builder()
            .setTitle("Full app")
            .addItem(settingsRow())
            .build()

    // ── For You tab (GridSections on API 8+, GridTemplate on API 6–7) ──

    private fun forYouTemplate(): Template {
        val state = recommendationsRepository.page.value
        val shownUrls = HashSet<String>()
        val reserved = if (isAutomotive && carContext.supportsCal18MediaTemplates()) 1 else 0
        val totalGridBudget = (carGridLimit(carContext) - reserved).coerceAtLeast(1)
        val groups = carForYouSections(state, totalLimit = totalGridBudget)
        var enrichBudget = MAX_ENRICH_PER_PASS

        fun buildGridItem(
            group: com.parachord.shared.car.CarForYouSection,
            item: com.parachord.shared.recommendations.RecommendationItem,
        ): GridItem {
            val img = item.imageUrl?.takeIf { it.isNotBlank() }
            val loadedIcon = if (img != null) {
                shownUrls.add(img)
                art.load(carContext, img)
                art.icon(img)
            } else {
                if (enrichBudget > 0) {
                    val recKey = "${item.type}:${item.name}:${item.artist.orEmpty()}"
                    if (enrichedRecKeys.add(recKey)) {
                        recommendationsRepository.cardShown(item)
                        enrichBudget--
                    }
                }
                null
            }
            val (cardIcon, imageType) = if (loadedIcon != null) {
                loadedIcon to GridItem.IMAGE_TYPE_LARGE
            } else {
                fallbackRecIcon(item.type) to GridItem.IMAGE_TYPE_ICON
            }
            return GridItem.Builder()
                .setTitle(item.name.ifBlank { "Untitled" })
                .apply {
                    item.artist?.takeIf { it.isNotBlank() }?.let { setText(it) }
                }
                .setImage(cardIcon, imageType)
                .setOnClickListener {
                    playback.playRecommendation(group.row, item, group.items)
                }
                .build()
        }

        val emptyMessage = when {
            state.loading -> "Loading recommendations…"
            state.error is RecommendationsError.NotConfigured ->
                "Connect a music service in Settings to get recommendations"
            else -> "Nothing here yet — try again in a moment"
        }

        if (!carContext.supportsCal18MediaTemplates()) {
            val allCards = groups.flatMap { group -> group.items.map { item -> buildGridItem(group, item) } }
            activeTabArtworkUrls = shownUrls
            if (allCards.isEmpty()) {
                return if (state.loading) {
                    GridTemplate.Builder().setLoading(true).build()
                } else {
                    MessageTemplate.Builder(emptyMessage).build()
                }
            }
            val list = ItemList.Builder()
                .apply { allCards.forEach { addItem(it) } }
                .setNoItemsMessage(emptyMessage)
                .build()
            return GridTemplate.Builder()
                .setSingleList(list)
                .build()
        }

        val sections = mutableListOf<Section<*>>()
        for (group in groups) {
            if (group.items.isEmpty()) continue
            val shape = if (group.shape == CarForYouShape.CIRCLE) {
                GridSection.ITEM_IMAGE_SHAPE_CIRCLE
            } else {
                GridSection.ITEM_IMAGE_SHAPE_UNSET
            }
            val grid = GridSection.Builder()
                .setTitle(group.title)
                .setItemSize(GridSection.ITEM_SIZE_LARGE)
                .setItemImageShape(shape)
                .apply { group.items.forEach { addItem(buildGridItem(group, it)) } }
                .setNoItemsMessage("Nothing here yet")
                .build()
            sections.add(grid)
        }
        activeTabArtworkUrls = shownUrls
        if (sections.isEmpty()) {
            sections.add(
                RowSection.Builder()
                    .setTitle("For You")
                    .setNoItemsMessage(emptyMessage)
                    .build(),
            )
        }
        if (isAutomotive) sections.add(settingsSection())
        return SectionedItemTemplate.Builder()
            .setHeader(Header.Builder().setTitle("Parachord").build())
            .setSections(sections)
            .build()
    }

    private fun fallbackRecIcon(type: RecommendationType): CarIcon {
        val resId = when (type) {
            RecommendationType.ARTIST -> R.drawable.ic_car_artist
            RecommendationType.PLAYLIST -> R.drawable.ic_car_playlist
            else -> R.drawable.ic_car_album
        }
        return CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()
    }

    private fun loadLibrary() {
        if (libraryJob?.isActive == true) return
        libraryJob = scope.launch {
            rootItems = try {
                carBrowse.children(CarIds.ROOT)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            libraryLoaded = true
            if (activeTabId == TAB_LIBRARY) invalidate()
        }
    }

    private fun loadRecommendations() {
        if (recommendationsJob?.isActive == true) return
        recommendationsJob = scope.launch {
            try {
                loadRecommendationsPage(
                    force = false,
                    background = scope,
                    mixes = { historyMixesRepository.load(it) },
                    page = { recommendationsRepository.load(it) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Repository surfaces its own error state on page.
            }
        }
    }

    private companion object {
        const val TAB_LIBRARY = "library"
        const val TAB_FOR_YOU = "for_you"
        const val TAB_NOW_PLAYING = "now_playing"
        const val TAB_SEARCH = "search"
        const val MAX_ENRICH_PER_PASS = 12
    }
}
