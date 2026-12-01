package com.parachord.shared.car

import com.parachord.shared.home.HOME_RECENT_LOVES
import com.parachord.shared.home.HOME_ROW_CARDS
import com.parachord.shared.home.HistoryMix
import com.parachord.shared.home.HomeQueue
import com.parachord.shared.home.HomeQueues
import com.parachord.shared.home.ActiveContexts
import com.parachord.shared.home.JumpTile
import com.parachord.shared.home.jumpBackInTiles
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.repository.HistoryMixesState
import com.parachord.shared.repository.recentLoves
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Home's top rows as the car's For You shows them: Jump back in (Home's own
 * [jumpBackInTiles]: a playlist, Recent Loves, the album behind the latest love,
 * a mix, never the one already playing) and Made from your listening (Recent
 * Loves, then the history mixes, up to [HOME_ROW_CARDS]).
 */
data class CarHomeRows(
    val jump: List<JumpTile>,
    val loves: List<Track>,
    val mixes: List<HistoryMix>,
)

/** What the car's For You reads and plays from Home. Both apps wire [RepositoryCarHome]. */
interface CarHomeSource {
    /** The rows as they stand now: never a network wait. */
    suspend fun rows(): CarHomeRows

    /** What a Jump back in tile plays (shared [HomeQueues], the phone's Home taps). */
    suspend fun playTile(tile: JumpTile): HomeQueue

    suspend fun playMix(mix: HistoryMix): HomeQueue

    suspend fun playLoves(): HomeQueue
}

/**
 * [CarHomeSource] over the repositories Home reads, for both apps.
 *
 * As with For You's recommendations ([RepositoryCarRecommendations]), a car
 * often has no phone screen behind it, so nobody loaded the history mixes: the
 * first browse with none asks for a plain load (served from the disk cache,
 * refreshed behind it) at most once per [RepositoryCarRecommendations.RETRY_WINDOW_MS],
 * and answers with what's in hand.
 */
class RepositoryCarHome(
    private val playlists: suspend () -> List<Playlist>,
    /** The Collection's rows; Recent Loves are taken from them ([recentLoves]). */
    private val collectionTracks: suspend () -> List<Track>,
    private val mixesSnapshot: () -> HistoryMixesState,
    private val loadMixes: suspend () -> Unit,
    /** What's playing now, so Jump back in leaves it out. */
    private val playing: () -> PlaybackContext?,
    private val queues: HomeQueues,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowMs: () -> Long = { com.parachord.shared.platform.currentTimeMillis() },
) : CarHomeSource {

    private var lastAskMs: Long? = null

    override suspend fun rows(): CarHomeRows {
        val mixes = mixesSnapshot()
        val last = lastAskMs
        if (mixes.flat.isEmpty() && !mixes.loading &&
            (last == null || nowMs() - last >= RepositoryCarRecommendations.RETRY_WINDOW_MS)
        ) {
            lastAskMs = nowMs()
            scope.launch {
                try {
                    loadMixes()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Offline on a car is normal; the rows show without mixes.
                }
            }
        }
        val loves = recentLoves(collectionTracks(), HOME_RECENT_LOVES)
        val jump = jumpBackInTiles(playlists(), loves, mixes.flat, ActiveContexts(playing = playing()), nowMs())
        return CarHomeRows(jump, loves, mixes.flat)
    }

    override suspend fun playTile(tile: JumpTile) = queues.tile(tile)
    override suspend fun playMix(mix: HistoryMix) = queues.mix(mix)
    override suspend fun playLoves() = queues.loves()
}

/** How many mix cards Made from your listening shows beside Recent Loves. */
internal fun carMixCards(rows: CarHomeRows): List<HistoryMix> =
    rows.mixes.take(HOME_ROW_CARDS - (if (rows.loves.isNotEmpty()) 1 else 0))
