package com.parachord.shared.home

import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.QueueManager
import com.parachord.shared.playback.scrobbler.ScrobbleState
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RecentContextsTrackerTest {
    private val context = PlaybackContext(type = "playlist", name = "Road", id = "pl1")
    private fun track(t: String) = Track(id = t, title = t, artist = "A")
    private val tracks = listOf(track("one"), track("two"), track("three"))

    private class Rig(val kv: KvStore, scope: kotlinx.coroutines.CoroutineScope) {
        val queue = QueueManager()
        val state = MutableStateFlow(ScrobbleState(null, false, 0L, 0L))
        val listened = MutableSharedFlow<Track>(extraBufferCapacity = 16)
        val store = RecentContextsStore(kv, now = { 1_000L })
        val tracker = RecentContextsTracker(state, queue, listened, store, now = { 1_000L }, scope = scope)
            .also { it.start() }
        fun playing(t: Track?, playing: Boolean = true) {
            state.value = ScrobbleState(t, playing, 0L, 200_000L)
        }
    }

    @Test fun `a playing track from a playlist records a start with the tracks queued behind it`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(tracks, 0, context)!!
        rig.playing(first)
        val entry = rig.store.entries.value.single()
        assertEquals("playlist:pl1", entry.key)
        assertEquals(3, entry.total)
        assertEquals(RecentContexts.trackKey(tracks[0]), entry.resumeKey)
        assertEquals(RecentContexts.trackKey(tracks[1]), entry.nextKey)
    }

    @Test fun `a song repeated later in the queue doesn't count as upcoming`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(listOf(track("one"), track("two"), track("one")), 0, context)!!
        rig.playing(first)
        val entry = rig.store.entries.value.single()
        assertEquals(2, entry.total)
        assertEquals(RecentContexts.trackKey(tracks[1]), entry.nextKey)
    }

    @Test fun `a restored queue that is only shown records nothing`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(tracks, 0, context)!!
        rig.playing(first, playing = false)
        assertTrue(rig.store.entries.value.isEmpty())
    }

    @Test fun `a play next track records nothing and doesn't count`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(tracks, 0, context)!!
        rig.playing(first)
        val before = rig.store.entries.value
        rig.queue.insertNext(listOf(track("extra")))
        val extra = rig.queue.skipNext(first)!!
        assertEquals("extra", extra.id)
        rig.playing(extra)
        rig.listened.emit(extra)
        assertEquals(before, rig.store.entries.value)
    }

    @Test fun `a listen counts the track and moves the resume point`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(tracks, 0, context)!!
        rig.playing(first)
        rig.listened.emit(first)
        val entry = rig.store.entries.value.single()
        assertEquals(listOf(RecentContexts.trackKey(tracks[0])), entry.played)
        assertEquals(RecentContexts.trackKey(tracks[1]), entry.resumeKey)
    }

    @Test fun `the same track playing on records one start`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(KvStore(MapSettings()), backgroundScope)
        val first = rig.queue.setQueue(tracks, 0, context)!!
        rig.playing(first)
        rig.listened.emit(first)
        val afterListen = rig.store.entries.value
        rig.state.value = ScrobbleState(first, true, 5_000L, 200_000L)
        rig.playing(first, playing = false)
        rig.playing(first)
        // A second start would have reset the resume point to this track.
        assertEquals(afterListen, rig.store.entries.value)
    }

    @Test fun `the record survives a new store on the same kv`() = runTest(UnconfinedTestDispatcher()) {
        val kv = KvStore(MapSettings())
        val rig = Rig(kv, backgroundScope)
        rig.playing(rig.queue.setQueue(tracks, 0, context)!!)
        val again = RecentContextsStore(kv, now = { 1_000L })
        assertEquals(rig.store.entries.value, again.entries.value)
    }

    @Test fun `a corrupt saved record reads as empty`() = runTest {
        val kv = KvStore(MapSettings())
        kv.setString(SettingsStore.RECENT_PLAY_CONTEXTS, "{not json")
        assertEquals(emptyList(), RecentContextsStore(kv, now = { 1_000L }).entries.value)
    }

    @Test fun `a bad entry is dropped and the good one kept`() = runTest {
        val kv = KvStore(MapSettings())
        val good = """{"key":"playlist:p","context":{"type":"playlist","name":"n","id":"p"},"lastPlayedAt":1000,"total":2,"played":[]}"""
        kv.setString(SettingsStore.RECENT_PLAY_CONTEXTS, """[{"key":3},$good]""")
        val entries = RecentContextsStore(kv, now = { 1_000L }).entries.value
        assertEquals(listOf("playlist:p"), entries.map { it.key })
        assertNull(entries.single().resumeKey)
    }
}
