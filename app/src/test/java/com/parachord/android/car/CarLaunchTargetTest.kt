package com.parachord.android.car

import com.parachord.android.playback.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where the launcher icon goes. A car asked for the car UI: Media Center drawing
 * this app's browse tree, not Parachord's own parked screens.
 */
class CarLaunchTargetTest {

    @Test
    fun `a car with media center opens the car ui and names this app's browser service`() {
        val target = carLaunchTarget(automotive = true, packageName = "com.parachord.android", hasMediaCenter = true)
        assertTrue(target is CarLaunchTarget.MediaCenter)
        val media = target as CarLaunchTarget.MediaCenter
        assertEquals(
            "com.parachord.android/${PlaybackService::class.java.name}",
            media.mediaComponent,
        )
        assertEquals(
            "com.android.car.media/com.android.car.media.MediaDispatcherActivity",
            CarLaunchTarget.MEDIA_CENTER_COMPONENT,
        )
    }

    @Test
    fun `a car without media center falls back to the app`() {
        assertEquals(
            CarLaunchTarget.App,
            carLaunchTarget(automotive = true, packageName = "com.parachord.android", hasMediaCenter = false),
        )
    }

    @Test
    fun `a phone always opens the app`() {
        for (mediaCenter in listOf(true, false)) {
            assertEquals(
                CarLaunchTarget.App,
                carLaunchTarget(automotive = false, packageName = "com.parachord.android", hasMediaCenter = mediaCenter),
            )
        }
    }
}
