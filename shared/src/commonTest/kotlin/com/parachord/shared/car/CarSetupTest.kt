package com.parachord.shared.car

import com.parachord.shared.model.Track
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CarSetupTest {

    @Test
    fun `failed tap clears silence placeholder only when current and idle`() {
        assertTrue(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = false, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = true, isStartingPlay = false, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = true, isCurrentGeneration = true))
        assertFalse(carFailedTapShouldClearPlaceholder(hasCurrentTrack = false, isStartingPlay = false, isCurrentGeneration = false))
    }

    @Test
    fun `carRadioAvailableFlow reacts to either merged songs or db tracks`() = runTest {
        val merged = MutableStateFlow<List<Track>>(emptyList())
        val db = MutableStateFlow<List<Track>>(emptyList())
        val seen = mutableListOf<Boolean>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            carRadioAvailableFlow(merged, db).collect { seen += it }
        }
        val track = Track(id = "t1", title = "One", artist = "A")

        assertEquals(listOf(false), seen)
        merged.value = listOf(track)
        assertEquals(listOf(false, true), seen)
        db.value = listOf(track)
        assertEquals(listOf(false, true), seen)
        merged.value = emptyList()
        assertEquals(listOf(false, true), seen)
        db.value = emptyList()
        assertEquals(listOf(false, true, false), seen)

        job.cancel()
    }
}
