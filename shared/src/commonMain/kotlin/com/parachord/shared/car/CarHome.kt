package com.parachord.shared.car

import com.parachord.shared.home.HOME_RECENT_LOVES
import com.parachord.shared.home.HistoryMix
import com.parachord.shared.home.HomeFeed
import com.parachord.shared.home.HomeQueue
import com.parachord.shared.home.HomeQueues
import com.parachord.shared.home.ActiveContexts
import com.parachord.shared.home.JumpTile
import com.parachord.shared.home.JumpTileArt
import com.parachord.shared.home.JumpTileArtLookup
import com.parachord.shared.home.RecentContext
import com.parachord.shared.home.jumpBackInTiles
import com.parachord.shared.model.Friend
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.repository.CriticsPickAlbum
import com.parachord.shared.repository.FreshDrop
import com.parachord.shared.repository.HistoryMixesState
import com.parachord.shared.repository.recentLoves
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Home's top rows as the car's For You shows them: Jump back in (Home's own
 * [jumpBackInTiles]: the playlist, album or mix you started and didn't finish,
 * else a playlist, Recent Loves, the album behind the latest love, a mix, never
 * the one already playing) and Made from your listening (Recent
 * Loves, then the history mixes). The pools are whole: the car's categories
 * sample what they show and their See all tile lists the rest ([CarSection]).
 */
data class CarHomeRows(
    val jump: List<JumpTile>,
    val loves: List<Track>,
    val mixes: List<HistoryMix>,
    /** Home's Fresh Drops and Critical Darlings halves, as album cards. */
    val freshDrops: List<CarAlbumCard> = emptyList(),
    val criticalDarlings: List<CarAlbumCard> = emptyList(),
)

/** An album card the car plays through the shared album lookup (Home's half cards). */
data class CarAlbumCard(val title: String, val artist: String, val artworkUrl: String?, val subtitle: String?)

/** What the car's For You reads and plays from Home. Both apps wire [RepositoryCarHome]. */
interface CarHomeSource {
    /** The rows as they stand now: never a network wait. */
    suspend fun rows(): CarHomeRows

    /** What a Jump back in tile plays (shared [HomeQueues], the phone's Home taps). */
    suspend fun playTile(tile: JumpTile): HomeQueue

    suspend fun playMix(mix: HistoryMix): HomeQueue

    suspend fun playLoves(): HomeQueue

    /** An album card: the album's tracks through the catalog (Home's half-card tap). */
    suspend fun playAlbum(title: String, artist: String): HomeQueue

    /** A Your playlists card: the playlist, as the phone's Home card's Play plays it. */
    suspend fun playPlaylist(id: String, name: String): HomeQueue

    /** Art found asynchronously for Jump back in tiles that had none (album or unsaved playlist). */
    fun tileArtFound(): Map<String, JumpTileArt> = emptyMap()

    /** A Jump back in tile came on screen showing [art]; look up missing art for an album or unsaved playlist. */
    fun tileShown(tile: JumpTile, art: JumpTileArt) = Unit

    /** Emits whenever an async Jump back in tile art lookup finds art. */
    val tileArtUpdates: Flow<Unit>
        get() = emptyFlow()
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
    /** Home's feeds as they stand now (the shared `HomeSources`); a cold car asks for a plain load. */
    private val freshDrops: suspend () -> com.parachord.shared.home.HomeFeed<com.parachord.shared.repository.FreshDrop> = { com.parachord.shared.home.HomeFeed() },
    private val criticalDarlings: suspend () -> com.parachord.shared.home.HomeFeed<com.parachord.shared.repository.CriticsPickAlbum> = { com.parachord.shared.home.HomeFeed() },
    private val loadFeeds: suspend () -> Unit = {},
    /** The started, unfinished contexts as they stand now ([com.parachord.shared.home.RecentContextsStore.entries]). */
    private val recentContexts: () -> List<com.parachord.shared.home.RecentContext> = { emptyList() },
    /** Asks, in the background, for albums in progress from listening history ([com.parachord.shared.home.ListenedAlbumsRefresher], #1034). */
    private val refreshListened: () -> Unit = {},
    /** Looks up art for an unsaved Jump back in playlist tile (shared [com.parachord.shared.home.unsavedPlaylistArt]). */
    unsavedPlaylistArt: (suspend (PlaybackContext) -> JumpTileArt)? = null,
    /** Looks up a cover for a Jump back in album tile with none in Recent Loves. */
    lookupAlbumArt: (suspend (album: String, artist: String) -> String?)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Shared Jump back in art lookup (both phone and car Home share one instance per app). When null, falls back to [unsavedPlaylistArt]/[lookupAlbumArt]. */
    tileArtLookup: JumpTileArtLookup? = null,
    private val nowMs: () -> Long = { com.parachord.shared.platform.currentTimeMillis() },
) : CarHomeSource {

    private var lastAskMs: Long? = null
    private var lastFeedsAskMs: Long? = null
    private val tileArtLookup: JumpTileArtLookup? = tileArtLookup ?:
        if (unsavedPlaylistArt != null || lookupAlbumArt != null) {
            JumpTileArtLookup(
                scope = scope,
                unsavedArt = unsavedPlaylistArt ?: { JumpTileArt() },
                lookup = lookupAlbumArt ?: { _, _ -> null },
            )
        } else {
            null
        }

    override suspend fun rows(): CarHomeRows {
        refreshListened()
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
        val fresh = freshDrops()
        val critical = criticalDarlings()
        val lastFeeds = lastFeedsAskMs
        // Not gated on `loading`: a feed reads as loading before its first load
        // (HomeFeedLoader), so a cold car never asked. The loader itself skips a
        // load already running.
        if ((fresh.items.isEmpty() || critical.items.isEmpty()) &&
            (lastFeeds == null || nowMs() - lastFeeds >= RepositoryCarRecommendations.RETRY_WINDOW_MS)
        ) {
            lastFeedsAskMs = nowMs()
            scope.launch {
                try {
                    loadFeeds()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The rows show without the feeds.
                }
            }
        }
        val loves = recentLoves(collectionTracks(), HOME_RECENT_LOVES)
        val jump = jumpBackInTiles(playlists(), loves, mixes.flat, ActiveContexts(playing = playing()), nowMs(), recentContexts())
        return CarHomeRows(
            jump, loves, mixes.flat,
            // The whole feed: the car's category samples CAR_SECTION_TILES of it and
            // its See all tile lists the rest. Truncating here left nothing to expand.
            freshDrops = fresh.items.map {
                CarAlbumCard(it.title, it.artist, it.albumArt, it.artist)
            },
            criticalDarlings = critical.items.map {
                CarAlbumCard(it.title, it.artist, it.albumArt, it.artist)
            },
        )
    }

    override suspend fun playTile(tile: JumpTile) = queues.tile(tile)
    override suspend fun playMix(mix: HistoryMix) = queues.mix(mix)
    override suspend fun playLoves() = queues.loves()
    override suspend fun playAlbum(title: String, artist: String) = queues.album(title, artist)
    override suspend fun playPlaylist(id: String, name: String) = queues.playlist(id, name)

    override fun tileArtFound(): Map<String, JumpTileArt> = tileArtLookup?.found?.value.orEmpty()

    override fun tileShown(tile: JumpTile, art: JumpTileArt) {
        tileArtLookup?.shown(tile, art)
    }

    override val tileArtUpdates: Flow<Unit>
        get() = tileArtLookup?.found?.map { found ->
            found.entries.map { (key, art) ->
                "$key|${art.imageUrl.orEmpty()}|${art.mosaic.firstOrNull().orEmpty()}"
            }
        }?.distinctUntilChanged()?.dropInitialEmpty() ?: emptyFlow()
}

/**
 * Car browse parents that display Home sections: the Home root tab and all of
 * its See all category folders.
 */
val carHomeParents: List<String>
    get() = listOf(CarIds.HOME) + listOf(
        CarSectionKeys.HOME_JUMP,
        CarSectionKeys.HOME_MIXES,
        CarSectionKeys.HOME_PLAYLISTS,
        CarSectionKeys.HOME_FRESH_DROPS,
        CarSectionKeys.HOME_CRITICAL_DARLINGS,
        CarSectionKeys.HOME_ON_AIR,
    ).map(CarIds::seeAll)

/**
 * Emits whenever the car's Home tab (or its See all folders) should be re-read:
 * on mix/mosaic changes, feed item/cover changes, on-air friend track changes,
 * Jump back in tile art lookups, recent-context updates, or playlist changes.
 */
fun carHomeRefreshSignals(
    mixes: Flow<HistoryMixesState>,
    freshDrops: Flow<HomeFeed<FreshDrop>>,
    criticalDarlings: Flow<HomeFeed<CriticsPickAlbum>>,
    friends: Flow<List<Friend>>,
    tileArtUpdates: Flow<Unit> = emptyFlow(),
    recentContexts: Flow<List<RecentContext>> = emptyFlow(),
    playlists: Flow<List<Playlist>> = emptyFlow(),
    debounceMs: Long = CAR_REFRESH_DEBOUNCE_MS,
): Flow<Unit> = merge(
    mixes.map { state ->
        state.flat.map { m -> "${m.id}|${m.title}|${m.imageUrl.orEmpty()}|${m.mosaic.firstOrNull().orEmpty()}" }
    }.distinctUntilChanged().dropInitialEmpty(),
    freshDrops.map { feed ->
        feed.items.map { a -> "${a.title}|${a.artist}|${a.albumArt.orEmpty()}" }
    }.distinctUntilChanged().dropInitialEmpty(),
    criticalDarlings.map { feed ->
        feed.items.map { a -> "${a.title}|${a.artist}|${a.albumArt.orEmpty()}" }
    }.distinctUntilChanged().dropInitialEmpty(),
    friends.map { list ->
        carOnAirFriends(list).map { f ->
            "${f.id}|${f.displayName}|${f.cachedTrackName.orEmpty()}|${f.cachedTrackArtist.orEmpty()}|${f.avatarUrl.orEmpty()}"
        }
    }.distinctUntilChanged().dropInitialEmpty(),
    tileArtUpdates,
    recentContexts.map { list ->
        list.map { e -> "${e.key}|${e.lastPlayedAt}|${e.played.size}|${e.total}|${e.resumeKey.orEmpty()}" }
    }.distinctUntilChanged().dropInitialEmpty(),
    playlists.map { list ->
        list.map { p -> "${p.id}|${p.name}|${p.ownerName.orEmpty()}|${p.artworkUrl.orEmpty()}|${p.tracksChangedAt ?: 0L}" }
    }.distinctUntilChanged().dropInitialEmpty(),
).debounceCarSignals(debounceMs)
