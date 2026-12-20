package com.parachord.android.car

import android.content.Intent
import android.net.Uri
import com.parachord.android.ui.ParachordActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies [ParachordActivity.resolveLaunchUri] mapping for AAOS Media Center's
 * `ACTION_APPLICATION_PREFERENCES`, OAuth redirects, share intents, and deep links.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ParachordActivityLaunchUriTest {

    @Test
    fun `application preferences maps to parachord settings`() {
        val intent = Intent(Intent.ACTION_APPLICATION_PREFERENCES)
        assertEquals("parachord://settings", ParachordActivity.resolveLaunchUri(intent)?.toString())
    }

    @Test
    fun `oauth redirect uri is preserved`() {
        val uri = Uri.parse("parachord://auth/spotify?code=abc&state=xyz")
        val intent = Intent(Intent.ACTION_VIEW, uri)
        assertEquals(uri, ParachordActivity.resolveLaunchUri(intent))
    }

    @Test
    fun `plain text share extracts first url`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Listen on Spotify https://open.spotify.com/track/123")
        }
        assertEquals(
            "https://open.spotify.com/track/123",
            ParachordActivity.resolveLaunchUri(intent)?.toString(),
        )
    }

    @Test
    fun `null intent returns null`() {
        assertNull(ParachordActivity.resolveLaunchUri(null))
    }
}
