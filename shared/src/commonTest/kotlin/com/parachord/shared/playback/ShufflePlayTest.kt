package com.parachord.shared.playback

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShufflePlayTest {
    @Test
    fun `an empty or one-track list starts at 0`() {
        assertEquals(0, shufflePlayStartIndex(0))
        assertEquals(0, shufflePlayStartIndex(1))
    }

    @Test
    fun `a shuffle play starts anywhere in the list`() {
        val random = Random(7)
        val starts = (1..500).map { shufflePlayStartIndex(5, random) }.toSet()
        assertEquals(setOf(0, 1, 2, 3, 4), starts)
    }

    @Test
    fun `the start is always inside the list`() {
        val random = Random(11)
        repeat(200) { assertTrue(shufflePlayStartIndex(3, random) in 0..2) }
    }
}

class PlayAllStartTest {
    private fun tracks(n: Int) = (0 until n).map {
        com.parachord.shared.model.Track(id = "t$it", title = "T$it", artist = "A")
    }

    @Test
    fun `play all with shuffle off starts on the first track`() {
        val q = QueueManager()
        assertEquals("t0", q.setQueue(tracks(5), PLAY_ALL_START, shuffle = false)?.id)
    }

    @Test
    fun `play all with shuffle on doesn't always start on the first track`() {
        val starts = (1..40).map { QueueManager().setQueue(tracks(20), PLAY_ALL_START, shuffle = true)?.id }.toSet()
        assertTrue(starts.size > 1, "starts: $starts")
    }

    @Test
    fun `play all with shuffle on queues every other track`() {
        val q = QueueManager()
        val first = q.setQueue(tracks(6), PLAY_ALL_START, shuffle = true)!!
        val rest = q.snapshot.value.upNext.map { it.id }
        assertEquals((tracks(6).map { it.id } - first.id).toSet(), rest.toSet())
        assertEquals(5, rest.size)
    }

    @Test
    fun `a tapped first track with shuffle on still plays first`() {
        assertEquals("t0", QueueManager().setQueue(tracks(5), 0, shuffle = true)?.id)
    }
}
