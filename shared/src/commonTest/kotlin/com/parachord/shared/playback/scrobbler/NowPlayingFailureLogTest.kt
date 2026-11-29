package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmSessionInvalidException
import com.parachord.shared.api.LastFmUnavailableException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A refused key or sign-in fails every now-playing ping: a warning, not an error with a trace (#718). */
class NowPlayingFailureLogTest {
    @Test
    fun aRefusedKeyOrSignInIsExpected() {
        assertTrue(isExpectedScrobblerFailure(LastFmUnavailableException()))
        assertTrue(isExpectedScrobblerFailure(LastFmSessionInvalidException()))
        assertTrue(isExpectedScrobblerFailure(ScrobbleSubmitException(true, "held")))
    }

    @Test
    fun anyOtherFailureIsNot() {
        assertFalse(isExpectedScrobblerFailure(ScrobbleSubmitException(false, "failed")))
        assertFalse(isExpectedScrobblerFailure(IllegalStateException("boom")))
    }
}
