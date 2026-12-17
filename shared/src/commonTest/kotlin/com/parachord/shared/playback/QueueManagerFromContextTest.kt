package com.parachord.shared.playback

import com.parachord.shared.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Queue entries record whether they came from the play (#977). */
class QueueManagerFromContextTest {
    private fun t(id: String) = Track(id = id, title = id, artist = "artist")
    private val a = t("a")
    private val b = t("b")
    private val c = t("c")
    private val d = t("d")
    private val x = t("x")
    private val y = t("y")

    @Test
    fun `setQueue marks its tracks from the context`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b, c), 0)
        assertTrue(q.currentFromContext)
        assertEquals(listOf(true, true), q.upNextFromContext)
        assertEquals(listOf(b, c), q.upcomingFromContext())
    }

    @Test
    fun `play next and add to queue are not from the context`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b, c), 0)
        q.insertNext(listOf(x))
        q.addToQueue(listOf(y))
        assertEquals(listOf(false, true, true, false), q.upNextFromContext)
        assertEquals(listOf(b, c), q.upcomingFromContext())
    }

    @Test
    fun `next and previous carry the flag`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b), 0)
        q.insertNext(listOf(x))
        assertEquals(x, q.skipNext(a))
        assertFalse(q.currentFromContext)
        assertEquals(a, q.skipPrevious(x))
        assertTrue(q.currentFromContext)
        // x went back to the front of Up Next with its flag
        assertEquals(listOf(false, true), q.upNextFromContext)
    }

    @Test
    fun `the track a new queue replaces goes to history not from the new context`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b), 0, outgoing = x)
        assertEquals(false, q.historyFromContext.last())
        assertTrue(q.currentFromContext)
    }

    @Test
    fun `repeat all keeps each track's flag`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b), 0)
        q.addToQueue(listOf(x))
        assertEquals(b, q.skipNext(a))
        assertEquals(x, q.skipNext(b))
        assertFalse(q.currentFromContext)
        val first = q.wrapToStart(x)
        assertEquals(a, first)
        assertTrue(q.currentFromContext)
        assertEquals(listOf(b, x), q.snapshot.value.upNext)
        assertEquals(listOf(true, false), q.upNextFromContext)
    }

    @Test
    fun `shuffle and reorder keep each track's flag`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b, c, d), 0)
        q.addToQueue(listOf(x))
        fun flags() = q.snapshot.value.upNext.zip(q.upNextFromContext).toMap()
        q.toggleShuffle()
        assertEquals(mapOf(b to true, c to true, d to true, x to false), flags())
        q.moveInQueue(0, 3)
        assertEquals(mapOf(b to true, c to true, d to true, x to false), flags())
        q.toggleShuffle()
        assertEquals(mapOf(b to true, c to true, d to true, x to false), flags())
        val idx = q.snapshot.value.upNext.indexOf(x)
        q.removeFromQueue(idx)
        assertTrue(q.upNextFromContext.all { it })
    }

    @Test
    fun `a queue saved before the flag restores as from the context`() {
        val q = QueueManager()
        q.restoreState(
            restoredUpNext = listOf(b, c),
            restoredHistory = listOf(a),
            restoredOriginalOrder = null,
            context = null,
            shuffle = false,
        )
        assertTrue(q.currentFromContext)
        assertEquals(listOf(true, true), q.upNextFromContext)
        assertEquals(listOf(true), q.historyFromContext)
    }

    @Test
    fun `the flags survive a save and restore`() {
        val q = QueueManager()
        q.setQueue(listOf(a, b), 0)
        q.insertNext(listOf(x))
        q.skipNext(a)
        val state = PersistedQueueState(
            currentTrack = x,
            upNext = q.snapshot.value.upNext,
            playHistory = q.history,
            playbackContext = null,
            shuffleEnabled = false,
            playHistoryFromContext = q.historyFromContext,
            upNextFromContext = q.upNextFromContext,
            currentFromContext = q.currentFromContext,
        )
        val decoded = assertNotNull(QueuePersistenceCodec.decode(QueuePersistenceCodec.encode(state)))
        val r = QueueManager()
        r.restoreState(
            restoredUpNext = decoded.upNext,
            restoredHistory = decoded.playHistory,
            restoredOriginalOrder = null,
            context = null,
            shuffle = false,
            restoredHistoryFromContext = decoded.playHistoryFromContext,
            restoredUpNextFromContext = decoded.upNextFromContext,
            restoredCurrentFromContext = decoded.currentFromContext,
        )
        assertFalse(r.currentFromContext)
        assertEquals(listOf(true), r.historyFromContext)
        assertEquals(listOf(true), r.upNextFromContext)
    }
}
