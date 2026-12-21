package com.parachord.shared.car

import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.repository.RecommendationPageState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [CarRecommendationSource] over the phone's Recommendations repository, shared
 * by both apps so a car's For You tab behaves the same either way.
 *
 * A car often has no phone screen behind it: nobody visited the Recommendations
 * page, so the repository holds no page and For You would show nothing but the
 * shuffle tile forever. So the first browse of a cold page asks for a *plain*
 * load (`force = false`, which serves the disk cache and refreshes behind it) and
 * answers with what is in hand — the browse never waits on the network. Media
 * Center re-reads a folder's children when a tab is re-entered, so the tiles are
 * there the next time the driver looks.
 *
 * At most one ask per [RETRY_WINDOW_MS]: a car's first browse usually lands
 * before the plug-ins have loaded, so a single ask that failed would leave the
 * tab empty for the life of the process. The window is long enough that flicking
 * between tabs doesn't re-ask, and short enough that parking and coming back
 * fills the tab in.
 */
class RepositoryCarRecommendations(
    private val pageSnapshot: () -> RecommendationPageState,
    private val load: suspend () -> Unit,
    private val playQueue: suspend (RecommendationRow, RecommendationItem, List<RecommendationItem>) ->
        com.parachord.shared.recommendations.RecommendationPlay,
    private val onCardShown: suspend (RecommendationItem) -> Unit = {},
    private val onImageFor: suspend (RecommendationItem) -> String? = { it.imageUrl },
    /**
     * A weekly playlist's mosaic (the phone's [com.parachord.shared.recommendations.WeeklyCovers]):
     * its first cover stands in for a weekly card that came with none. The first
     * browse starts the load; the next one shows it.
     */
    private val weeklyCovers: com.parachord.shared.recommendations.WeeklyCovers? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowMs: () -> Long = { com.parachord.shared.platform.currentTimeMillis() },
    /** Config revision counter; changing it invalidates [lastAskMs] so a configured account triggers an immediate retry. */
    private val configEpoch: () -> Long = { 0L },
) : CarRecommendationSource {

    private val gateMutex = Mutex()
    private var lastAskMs: Long? = null
    private var lastConfigEpoch: Long = configEpoch()

    override val weeklyCoverUpdates: Flow<String>
        get() = weeklyCovers?.updates ?: emptyFlow()

    override suspend fun page(): RecommendationPageState {
        val current = pageSnapshot()
        val shouldLoad = gateMutex.withLock {
            val epoch = configEpoch()
            if (epoch != lastConfigEpoch) {
                lastConfigEpoch = epoch
                lastAskMs = null
            }
            val last = lastAskMs
            if (current.sections.isEmpty() && !current.loading &&
                (last == null || nowMs() - last >= RETRY_WINDOW_MS)
            ) {
                lastAskMs = nowMs()
                true
            } else {
                false
            }
        }
        if (shouldLoad) {
            scope.launch {
                try {
                    load()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Offline on a car is normal; the tab keeps its shuffle tile.
                }
            }
        }
        return current
    }

    override suspend fun playItem(
        row: RecommendationRow,
        item: RecommendationItem,
        rowItems: List<RecommendationItem>,
    ): com.parachord.shared.recommendations.RecommendationPlay = playQueue(row, item, rowItems)

    override suspend fun imageFor(item: RecommendationItem): String? =
        onImageFor(item)?.takeIf { it.isNotBlank() }
            ?: item.weekly?.let { weeklyCovers?.covers(it.id)?.value?.firstOrNull() }

    override fun cardShown(item: RecommendationItem) {
        scope.launch {
            try {
                onCardShown(item)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // A cover that can't be found just leaves the tile as it is.
            }
        }
    }

    companion object {
        /** How long a car waits before asking the providers again after an empty page. */
        const val RETRY_WINDOW_MS = 60_000L
    }
}

/**
 * Car browse parents that display recommendation items: the Recommendations root
 * tab and its three See all category folders. Both Android's `PlaybackService`
 * and iOS's `IosContainer` notify these together when recommendations change.
 */
val carRecommendationParents: List<String>
    get() = listOf(CarIds.RECOMMENDATIONS) + listOf(
        CarSectionKeys.REC_ALBUM,
        CarSectionKeys.REC_ARTIST,
        CarSectionKeys.REC_PLAYLIST,
    ).map(CarIds::seeAll)

/**
 * Stable signature of the recommendation items a car browse tree actually serves
 * (albums, artists, and playlists — never tracks or listeners). Differs whenever
 * any item is added, reordered, renamed, or receives artwork, even if section
 * count stays unchanged.
 */
fun carRecommendationsSignature(page: RecommendationPageState): List<String> =
    carForYouTiles(page, cap = CAR_SEE_ALL_CAP, budgeted = false)
        .asSequence()
        .filter { it.item.type != RecommendationType.SONG }
        .map { (_, item) ->
            "${item.type.name}|${item.id}|${item.displayName}|${item.imageUrl.orEmpty()}"
        }
        .toList()

/**
 * Emits whenever the car's Recommendations tab (or its See all folders) should be
 * re-read: on any structural, title, order, or artwork change in [page] (after an
 * initial empty snapshot, while still emitting if [page] is already populated or
 * empties later), or when [weeklyCoverUpdates] lands a mosaic cover.
 */
fun carRecommendationRefreshSignals(
    page: Flow<RecommendationPageState>,
    weeklyCoverUpdates: Flow<String> = emptyFlow(),
    debounceMs: Long = CAR_REFRESH_DEBOUNCE_MS,
): Flow<Unit> = merge(
    page.map(::carRecommendationsSignature).distinctUntilChanged().dropInitialEmpty(),
    weeklyCoverUpdates.map { Unit },
).debounceCarSignals(debounceMs)
