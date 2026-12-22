package com.parachord.shared.home

import com.parachord.shared.api.LbListen
import com.parachord.shared.api.LfmUserNowPlayingAttr
import com.parachord.shared.api.LfmUserRecentTrack
import com.parachord.shared.api.LfmUserRecentTrackAlbum
import com.parachord.shared.api.LfmUserRecentTrackArtist
import com.parachord.shared.api.LfmUserTrackDate
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.store.KvStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ListenedAlbumsRefresherTest {
    private val start = 1_800_000_000_000L
    private val tracks = (1..6).map { TrackSearchResult(title = "Song $it", artist = "A", album = "Road") }
    private fun l(n: Int, ago: Int, album: String = "Road") =
        HistoryListen("A", "Song $n", album, start - ago * 60_000L)
    private val roadHistory = ListenHistory(listOf(l(3, 1), l(2, 2)), playingNow = null)

    private class Rig(
        var history: suspend () -> ListenHistory? ,
        var trackList: suspend (String, String) -> List<TrackSearchResult>?,
        scope: kotlinx.coroutines.CoroutineScope,
        start: Long,
    ) {
        var clock = start
        var historyCalls = 0
        var lookups = 0
        val store = RecentContextsStore(KvStore(MapSettings()), now = { clock })
        val refresher = ListenedAlbumsRefresher(
            history = { historyCalls++; history() },
            trackList = { t, a -> lookups++; trackList(t, a) },
            store = store,
            scope = scope,
            now = { clock },
        )
    }

    @Test fun `refresh writes an album in progress to the store`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig({ roadHistory }, { _, _ -> tracks }, backgroundScope, start)
        rig.refresher.refresh()
        val entry = rig.store.entries.value.single()
        assertEquals(2, entry.played.size)
        assertEquals("Road", entry.context.name)
    }

    @Test fun `a second refresh within five minutes fetches nothing`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig({ roadHistory }, { _, _ -> tracks }, backgroundScope, start)
        rig.refresher.refresh()
        rig.clock += ListenedAlbumsRefresher.REFRESH_INTERVAL_MS - 1
        rig.refresher.refresh()
        assertEquals(1, rig.historyCalls)
    }

    @Test fun `refresh after five minutes fetches again`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig({ roadHistory }, { _, _ -> tracks }, backgroundScope, start)
        rig.refresher.refresh()
        rig.clock += ListenedAlbumsRefresher.REFRESH_INTERVAL_MS
        rig.refresher.refresh()
        assertEquals(2, rig.historyCalls)
    }

    @Test fun `a failed fetch changes nothing`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig({ null }, { _, _ -> tracks }, backgroundScope, start)
        rig.refresher.refresh()
        assertTrue(rig.store.entries.value.isEmpty())
        rig.history = { throw IllegalStateException("offline") }
        rig.clock += ListenedAlbumsRefresher.REFRESH_INTERVAL_MS
        rig.refresher.refresh()
        assertTrue(rig.store.entries.value.isEmpty())
    }

    @Test fun `track list failure skips that album only`() = runTest(UnconfinedTestDispatcher()) {
        val history = ListenHistory(listOf(l(3, 1, "Other"), l(2, 2, "Other"), l(3, 3), l(2, 4)), null)
        val rig = Rig({ history }, { t, _ -> if (t == "Other") throw IllegalStateException("x") else tracks }, backgroundScope, start)
        rig.refresher.refresh()
        assertEquals(listOf("Road"), rig.store.entries.value.map { it.context.name })
    }

    @Test fun `looks up at most three albums`() = runTest(UnconfinedTestDispatcher()) {
        val listens = (0 until 5).flatMap { i -> listOf(l(3, i * 10 + 1, "Album $i"), l(2, i * 10 + 2, "Album $i")) }
        val rig = Rig({ ListenHistory(listens, null) }, { _, _ -> null }, backgroundScope, start)
        rig.refresher.refresh()
        assertEquals(3, rig.lookups)
    }

    @Test fun `listenbrainz seconds become milliseconds`() {
        val h = LbListen(artistName = "A", trackName = "Song 1", releaseName = "Road", listenedAt = 1_800_000_000L).toHistoryListen()
        assertEquals(HistoryListen("A", "Song 1", "Road", 1_800_000_000_000L), h)
    }

    @Test fun `lastfm now playing is not a listen`() {
        val playing = LfmUserRecentTrack(
            name = "Song 4", artist = LfmUserRecentTrackArtist("A"), album = LfmUserRecentTrackAlbum("Road"),
            attr = LfmUserNowPlayingAttr(nowplaying = "true"),
        )
        val played = LfmUserRecentTrack(
            name = "Song 3", artist = LfmUserRecentTrackArtist("A"), album = LfmUserRecentTrackAlbum("Road"),
            date = LfmUserTrackDate(uts = "1800000000"),
        )
        val history = lastFmHistory(listOf(playing, played))
        assertEquals(listOf(HistoryListen("A", "Song 3", "Road", 1_800_000_000_000L)), history.listens)
        assertEquals("Song 4", history.playingNow?.title)
        assertNull(history.playingNow?.album?.takeIf { it.isEmpty() })
    }

    @Test fun `an album that can't be found isn't looked up again for an hour`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig({ roadHistory }, { _, _ -> null }, backgroundScope, start)
        rig.refresher.refresh()
        rig.clock += ListenedAlbumsRefresher.REFRESH_INTERVAL_MS
        rig.refresher.refresh()
        assertEquals(1, rig.lookups)
        rig.clock += ListenedAlbumsRefresher.MISS_RETRY_MS
        rig.refresher.refresh()
        assertEquals(2, rig.lookups)
    }
}
