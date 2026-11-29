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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ScrobblerStatusNoticesTest {
    private val lastFmNotice = ScrobblerStatusNotice(LastFmCopy.KEY_REFUSED, "Open Last.fm", "lastfm")
    private val lbNotice =
        ScrobblerStatusNotice(ScrobblerSignInCopy.signedOut("ListenBrainz"), "Open ListenBrainz", "listenbrainz")

    @Test
    fun bothNoticesQueue() = kotlinx.coroutines.test.runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val lastFm = LastFmStatus()
        val signIn = ScrobblerSignInNotices()
        val holder = ScrobblerStatusNotices(lastFm, signIn, backgroundScope)
        lastFm.record(LastFmReplyClass.KEY_REFUSED, signed = false)
        signIn.markRejected("listenbrainz")
        assertEquals(listOf(lastFmNotice, lbNotice), holder.notices.value)
    }

    @Test
    fun dismissRemovesOnlyThatNotice() = kotlinx.coroutines.test.runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val lastFm = LastFmStatus()
        val signIn = ScrobblerSignInNotices()
        val holder = ScrobblerStatusNotices(lastFm, signIn, backgroundScope)
        lastFm.record(LastFmReplyClass.KEY_REFUSED, signed = false)
        signIn.markRejected("listenbrainz")
        holder.dismiss(lastFmNotice)
        assertEquals(listOf(lbNotice), holder.notices.value)
        lastFm.record(LastFmReplyClass.OK, signed = false)
        lastFm.record(LastFmReplyClass.KEY_REFUSED, signed = false)
        assertEquals(listOf(lbNotice), holder.notices.value)
    }

    @Test
    fun aNoticeRaisedBeforeAnyoneCollectsIsKept() = kotlinx.coroutines.test.runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val lastFm = LastFmStatus()
        val signIn = ScrobblerSignInNotices()
        lastFm.record(LastFmReplyClass.KEY_REFUSED, signed = false)
        val holder = ScrobblerStatusNotices(lastFm, signIn, backgroundScope)
        assertEquals(listOf(lastFmNotice), holder.notices.value)
    }

    @Test
    fun signInAgainOnlyWhileTheSessionAloneIsTheProblem() {
        assertTrue(ScrobblerStatus.offersLastFmSignIn(keyRefused = false, sessionInvalid = true))
        assertTrue(!ScrobblerStatus.offersLastFmSignIn(keyRefused = true, sessionInvalid = true))
        assertTrue(!ScrobblerStatus.offersLastFmSignIn(keyRefused = false, sessionInvalid = false))
    }
}
