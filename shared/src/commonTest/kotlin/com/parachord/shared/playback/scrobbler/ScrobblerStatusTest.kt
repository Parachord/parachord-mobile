package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmCopy
import com.parachord.shared.api.LastFmReplyClass
import com.parachord.shared.api.LastFmStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScrobblerStatusTest {
    @Test
    fun theKeyRefusalWinsOverTheSessionLine() {
        assertNull(ScrobblerStatus.lastFmLine(keyRefused = false, sessionInvalid = false))
        assertEquals(LastFmCopy.SESSION_INVALID, ScrobblerStatus.lastFmLine(keyRefused = false, sessionInvalid = true))
        assertEquals(LastFmCopy.KEY_REFUSED, ScrobblerStatus.lastFmLine(keyRefused = true, sessionInvalid = true))
    }

    @Test
    fun listenBrainzLineOnlyWhileRejected() {
        assertNull(ScrobblerStatus.listenBrainzLine(setOf("librefm")))
        assertEquals(
            "ListenBrainz signed you out. Sign in again to keep scrobbling. Your scrobbles are saved.",
            ScrobblerStatus.listenBrainzLine(setOf("listenbrainz")),
        )
    }

    @Test
    fun noticesCarryTheirActionAndComeOnce() {
        val lastFm = LastFmStatus()
        val signIn = ScrobblerSignInNotices()
        assertTrue(ScrobblerStatus.takeNotices(lastFm, signIn).isEmpty())
        lastFm.record(LastFmReplyClass.KEY_REFUSED, signed = false)
        signIn.markRejected("listenbrainz")
        assertEquals(
            listOf(
                ScrobblerStatusNotice(LastFmCopy.KEY_REFUSED, "Open Last.fm", "lastfm"),
                ScrobblerStatusNotice(ScrobblerSignInCopy.signedOut("ListenBrainz"), "Open ListenBrainz", "listenbrainz"),
            ),
            ScrobblerStatus.takeNotices(lastFm, signIn),
        )
        assertTrue(ScrobblerStatus.takeNotices(lastFm, signIn).isEmpty())
    }
}
