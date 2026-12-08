package com.parachord.android.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicKitBufferingTest {
    @Test
    fun `playing shows playing and not buffering`() {
        assertEquals(MusicKitShownState(true, false), musicKitShownState("playing", wasPlaying = false))
    }

    @Test
    fun `a stall or a load shows playing and buffering`() {
        assertEquals(MusicKitShownState(true, true), musicKitShownState("stalled", wasPlaying = true))
        assertEquals(MusicKitShownState(true, true), musicKitShownState("loading", wasPlaying = false))
    }

    @Test
    fun `waiting or seeking while it was playing shows buffering`() {
        assertEquals(MusicKitShownState(true, true), musicKitShownState("waiting", wasPlaying = true))
        assertEquals(MusicKitShownState(true, true), musicKitShownState("seeking", wasPlaying = true))
    }

    @Test
    fun `a seek while paused stays paused`() {
        assertEquals(MusicKitShownState(false, false), musicKitShownState("seeking", wasPlaying = false))
        assertEquals(MusicKitShownState(false, false), musicKitShownState("waiting", wasPlaying = false))
    }

    @Test
    fun `paused stopped and ended show paused`() {
        for (s in listOf("paused", "stopped", "ended", "none", "unknown")) {
            assertEquals(s, MusicKitShownState(false, false), musicKitShownState(s, wasPlaying = true))
        }
    }

    @Test
    fun `only the states it passes through are transient`() {
        assertTrue(isMusicKitTransientState("waiting"))
        assertTrue(isMusicKitTransientState("seeking"))
        assertFalse(isMusicKitTransientState("paused"))
        assertFalse(isMusicKitTransientState("playing"))
    }
}
