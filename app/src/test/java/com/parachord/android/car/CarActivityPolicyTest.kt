package com.parachord.android.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards AAOS Parked Experiences (PE-1) rules for [com.parachord.android.ui.ParachordActivity]:
 * cars get Settings-only mode (no full-app nav/playback UI, no non-auth deep links,
 * and voice-search launches finish cleanly after forwarding); phones keep the full app.
 */
class CarActivityPolicyTest {

    @Test
    fun `automotive device uses settings-only mode`() {
        assertEquals(CarActivityMode.SETTINGS_ONLY, carActivityMode(automotive = true))
    }

    @Test
    fun `non-automotive device uses full app mode`() {
        assertEquals(CarActivityMode.FULL_APP, carActivityMode(automotive = false))
    }

    @Test
    fun `non-auth deep links are forwarded only in full app mode`() {
        assertTrue(shouldForwardNonAuthDeepLink(CarActivityMode.FULL_APP))
        assertFalse(shouldForwardNonAuthDeepLink(CarActivityMode.SETTINGS_ONLY))
    }

    @Test
    fun `voice search finishes the activity only in settings-only mode`() {
        assertTrue(shouldFinishAfterVoiceSearch(CarActivityMode.SETTINGS_ONLY))
        assertFalse(shouldFinishAfterVoiceSearch(CarActivityMode.FULL_APP))
    }
}
