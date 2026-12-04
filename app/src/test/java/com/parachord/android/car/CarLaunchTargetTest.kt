package com.parachord.android.car

import android.content.Intent
import org.robolectric.RuntimeEnvironment
import com.parachord.android.playback.PlaybackService
import com.parachord.android.ui.ParachordActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where the launcher icon goes. A car asked for the car UI: Media Center drawing
 * this app's browse tree, not Parachord's own parked screens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class CarLaunchTargetTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a car with media center opens the car ui and names this app's browser service`() {
        val target = carLaunchTarget(automotive = true, packageName = "com.parachord.android", hasMediaCenter = true)
        assertTrue(target is CarLaunchTarget.MediaCenter)
        val media = target as CarLaunchTarget.MediaCenter
        assertEquals(
            "com.parachord.android/${PlaybackService::class.java.name}",
            media.browserServiceComponent,
        )
        assertEquals(
            "com.android.car.media/com.android.car.media.MediaDispatcherActivity",
            CarLaunchTarget.MEDIA_CENTER_COMPONENT,
        )
    }

    @Test
    fun `the car intent is the documented media-template handshake`() {
        val intent = carLaunchTarget(automotive = true, packageName = "com.parachord.android", hasMediaCenter = true)
            .toIntent(context)
        assertEquals("android.car.intent.action.MEDIA_TEMPLATE", intent.action)
        assertEquals(
            "com.android.car.media/com.android.car.media.MediaDispatcherActivity",
            CarLaunchTarget.MEDIA_CENTER_COMPONENT,
        )
        assertEquals(
            "com.parachord.android/${PlaybackService::class.java.name}",
            intent.getStringExtra("android.car.intent.extra.MEDIA_COMPONENT"),
        )
        // Its own task: the trampoline has an empty affinity, so without this the
        // car's Media Center would run inside the launcher's Parachord task.
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun `the phone intent is the app, in the app's own task`() {
        val intent = CarLaunchTarget.App.toIntent(context)
        assertEquals(ParachordActivity::class.java.name, intent.component?.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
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
