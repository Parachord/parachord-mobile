package com.parachord.shared.home

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LbListen
import com.parachord.shared.api.LfmUserRecentTrack
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Brings albums in progress on other devices and apps into Jump back in's record (#1034): reads
 * recent listens ([history]), works out the albums ([ListenedAlbums]) against the track list
 * Play loads ([trackList]) and merges them into [store]. At most once every
 * [REFRESH_INTERVAL_MS], one run at a time, never blocking the caller; a failed fetch changes nothing.
 */
class ListenedAlbumsRefresher(
    private val history: suspend () -> ListenHistory?,
    private val trackList: suspend (title: String, artist: String) -> List<TrackSearchResult>?,
    private val store: RecentContextsStore,
    private val scope: CoroutineScope,
    private val now: () -> Long = ::currentTimeMillis,
) {
    companion object {
        const val REFRESH_INTERVAL_MS = 300_000L
        const val MISS_RETRY_MS = 3_600_000L
        private const val TAG = "ListenedAlbums"
    }

    private val running = Mutex()
    private var lastAttempt: Long? = null
    /** Albums whose track list came back empty, by `title|artist`, and when: skipped for [MISS_RETRY_MS]. */
    private val misses = mutableMapOf<String, Long>()

    fun refreshInBackground() {
        scope.launch { refresh() }
    }

    suspend fun refresh() {
        if (!running.tryLock()) return
        try {
            val at = now()
            lastAttempt?.let { if (at - it < REFRESH_INTERVAL_MS) return }
            lastAttempt = at
            val h = guarded("history") { history() } ?: return
            misses.entries.removeAll { at - it.value >= MISS_RETRY_MS }
            val entries = ListenedAlbums.candidates(h.listens, at).mapNotNull { run ->
                val missKey = "${run.title}|${run.artist}"
                if (missKey in misses) return@mapNotNull null
                // A lookup that threw is asked again next time; one that found nothing waits an hour,
                // so an album no service knows doesn't go back on MusicBrainz's queue every 5 minutes.
                val tracks = guarded("track list") {
                    trackList(run.title, run.artist).also { if (it.isNullOrEmpty()) misses[missKey] = at }
                } ?: return@mapNotNull null
                ListenedAlbums.entryFor(run, tracks, h.playingNow)
            }
            if (entries.isEmpty()) return
            store.update { list -> entries.fold(list) { acc, e -> ListenedAlbums.merge(acc, e, at) } }
        } finally {
            running.unlock()
        }
    }

    private suspend fun <T> guarded(what: String, block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed: ${e.message}")
        null
    }
}

/**
 * The user's recent listens and what's playing now: ListenBrainz when a ListenBrainz username is
 * set, else Last.fm when a Last.fm username and [lastFmApiKey] are; null with neither, or when
 * the request fails.
 */
suspend fun listenHistory(
    settings: SettingsStore,
    listenBrainz: ListenBrainzClient,
    lastFm: LastFmClient,
    lastFmApiKey: String,
): ListenHistory? {
    try {
        settings.getListenBrainzUsername()?.takeIf { it.isNotBlank() }?.let { user ->
            val listens = listenBrainz.getRecentListensOrThrow(user, count = 50).map { it.toHistoryListen() }
            return ListenHistory(listens, listenBrainz.getPlayingNow(user)?.toHistoryListen())
        }
        val user = settings.getLastFmUsername()?.takeIf { it.isNotBlank() } ?: return null
        if (lastFmApiKey.isBlank()) return null
        val tracks = lastFm.getUserRecentTracks(user, lastFmApiKey, limit = 50).recenttracks?.track.orEmpty()
        return lastFmHistory(tracks)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("ListenedAlbums", "listen history failed: ${e.message}")
        return null
    }
}

/** ListenBrainz gives seconds. */
fun LbListen.toHistoryListen() = HistoryListen(artistName, trackName, releaseName, listenedAt * 1000)

/** Last.fm's recent tracks, newest first; the now-playing entry is [ListenHistory.playingNow], not a listen. */
fun lastFmHistory(tracks: List<LfmUserRecentTrack>): ListenHistory {
    fun LfmUserRecentTrack.listen(at: Long) =
        HistoryListen(artist?.name.orEmpty(), name, album?.name?.ifBlank { null }, at)
    val playing = tracks.firstOrNull { it.attr?.nowplaying == "true" }
    val listens = tracks.filter { it.attr?.nowplaying != "true" }
        .mapNotNull { t -> t.date?.uts?.toLongOrNull()?.let { t.listen(it * 1000) } }
    return ListenHistory(listens, playing?.listen(0L))
}
