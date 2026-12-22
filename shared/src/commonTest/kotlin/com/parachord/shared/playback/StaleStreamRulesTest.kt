package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StaleStreamRulesTest {
    private val fresh = ResolvedSource(url = "subsonic:track:b", sourceType = "stream", resolver = "subsonic", pluginTrackId = "b")

    @Test fun `attempt key is per track and plugin`() =
        assertEquals("t1|subsonic", staleSourceAttemptKey("t1", "A", "T", "subsonic"))

    @Test fun `attempt key is null when any part is blank`() {
        assertNull(staleSourceAttemptKey(null, "A", "T", "subsonic"))
        assertNull(staleSourceAttemptKey("t1", "", "T", "subsonic"))
        assertNull(staleSourceAttemptKey("t1", "A", " ", "subsonic"))
        assertNull(staleSourceAttemptKey("t1", "A", "T", null))
    }

    @Test fun `offline is never a recovery`() {
        for (k in listOf(StreamFailureKind.NOT_AUDIO, StreamFailureKind.GONE)) {
            assertTrue(recoversStaleSource(k, true))
            assertFalse(recoversStaleSource(k, false))
        }
    }

    @Test fun `auth network and other do not recover`() {
        for (k in listOf(StreamFailureKind.AUTH, StreamFailureKind.NETWORK, StreamFailureKind.OTHER)) {
            assertFalse(recoversStaleSource(k, true))
        }
    }

    @Test fun `staleFailureFor maps each answer`() {
        assertEquals(StaleFailure.NextSource, staleFailureFor(null))
        assertEquals(StaleFailure.Replay(fresh), staleFailureFor(ReaskResult.Recovered(fresh)))
        assertEquals(StaleFailure.NextSource, staleFailureFor(ReaskResult.NothingNew))
        assertEquals(StaleFailure.StartFailed, staleFailureFor(ReaskResult.CouldNotAsk))
    }

    @Test fun `message names the service`() = assertEquals(
        "The Subsonic server answered without audio. The track may have been removed from the server, or the server may have rescanned its library since this track was saved. If it keeps failing, check the server's details in Settings › Plug-Ins.",
        staleStreamSourceMessage("Subsonic"),
    )

    @Test fun `an HTTP status names the failure kind — gone — auth — network — or none`() {
        assertEquals(StreamFailureKind.GONE, streamFailureKindForStatus(404))
        assertEquals(StreamFailureKind.GONE, streamFailureKindForStatus(410))
        assertEquals(StreamFailureKind.AUTH, streamFailureKindForStatus(401))
        assertEquals(StreamFailureKind.AUTH, streamFailureKindForStatus(403))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKindForStatus(502))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKindForStatus(503))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKindForStatus(504))
        assertEquals(null, streamFailureKindForStatus(500))
        assertEquals(null, streamFailureKindForStatus(200))
        assertEquals(null, streamFailureKindForStatus(0))
    }
}
