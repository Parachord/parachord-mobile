package com.parachord.shared.platform

import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #957: Android drops the stack trace of anything caused by an unknown host. */
class LogCauseTest {

    @Test
    fun `an unknown host anywhere in the cause chain is named on the message`() {
        val e = IllegalStateException("wrapped", UnknownHostException("Unable to resolve host \"api.spotify.com\""))
        val msg = Log.withCause("Sync failed", e)
        assertTrue(msg.startsWith("Sync failed: java.lang.IllegalStateException: wrapped"), msg)
    }

    @Test
    fun `the named exception has its credentials redacted`() {
        val e = UnknownHostException("https://ws.audioscrobbler.com/2.0/?api_key=abc123secret&method=x")
        val msg = Log.withCause("failed", e)
        assertFalse("abc123secret" in msg, msg)
        assertTrue("api_key=REDACTED" in msg, msg)
    }

    @Test
    fun `other exceptions keep the message as it was`() {
        assertEquals("failed", Log.withCause("failed", IllegalStateException("boom")))
        assertEquals("failed", Log.withCause("failed", null))
    }
}
