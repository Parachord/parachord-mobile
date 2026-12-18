package com.parachord.shared.playback

import com.parachord.shared.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Android saves the queue from a background thread while the queue changes on
 * another one (a DJ `queue_add` crashed the app with a
 * ConcurrentModificationException in `QueuePersistenceStore.snapshot`). The
 * saved state must come from one consistent copy, never the live lists.
 */
class QueuePersistenceConcurrencyTest {

    private class NoStorage : QueueStorage {
        override suspend fun enabled() = false
        override suspend fun readQueue(): String? = null
        override suspend fun writeQueue(json: String) {}
        override suspend fun readPosition(): String? = null
        override suspend fun writePosition(json: String) {}
    }

    private fun t(id: String) = Track(id = id, title = "Title $id", artist = "Artist $id")

    @Volatile private var done = false

    @Test
    fun aSnapshotTakenWhileTheQueueChangesOnAnotherThreadIsWholeAndConsistent() = runTest {
        val qm = QueueManager()
        val store = QueuePersistenceStore(NoStorage(), qm, this)
        val tracks = (0 until 20).map { t("t$it") }
        qm.setQueue(tracks, 0)
        done = false

        withContext(Dispatchers.Default) {
            val mutator = async {
                try {
                    repeat(3_000) { i ->
                        qm.addToQueue(listOf(t("add$i"), t("add$i-b")))
                        qm.skipNext(t("cur$i"))
                        if (i % 3 == 0) qm.skipPrevious(t("cur$i"))
                        if (i % 50 == 0) qm.setQueue(tracks, 0, outgoing = t("cur$i"))
                    }
                } finally {
                    done = true
                }
            }
            val reader = async {
                var reads = 0
                while (!done || reads == 0) {
                    val s = store.snapshot(null)
                    // Each flag list pairs with its track list: torn reads break this.
                    assertEquals(s.playHistory.size, s.playHistoryInQueue?.size)
                    assertEquals(s.playHistory.size, s.playHistoryFromContext?.size)
                    assertEquals(s.upNext.size, s.upNextInLap?.size)
                    assertEquals(s.upNext.size, s.upNextFromContext?.size)
                    reads++
                }
                reads
            }
            mutator.await()
            reader.await()
        }
    }
}
