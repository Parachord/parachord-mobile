package com.parachord.shared.playback.scrobbler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScrobblerSignInNoticesTest {
    @Test
    fun markingAndClearingChangesTheSet() {
        val n = ScrobblerSignInNotices()
        n.markRejected("listenbrainz")
        assertEquals(setOf("listenbrainz"), n.rejected.value)
        n.clear("listenbrainz")
        assertEquals(emptySet(), n.rejected.value)
    }

    @Test
    fun theNoticeIsExactAndComesOnce() {
        val n = ScrobblerSignInNotices()
        assertNull(n.takeNotice("listenbrainz"))
        n.markRejected("listenbrainz")
        assertEquals(
            "ListenBrainz signed you out. Sign in again to keep scrobbling. Your scrobbles are saved.",
            n.takeNotice("listenbrainz"),
        )
        assertNull(n.takeNotice("listenbrainz"))
    }

    @Test
    fun aSecondRejectionAfterAClearGivesNoNotice() {
        val n = ScrobblerSignInNotices()
        n.markRejected("listenbrainz")
        n.takeNotice("listenbrainz")
        n.clear("listenbrainz")
        n.markRejected("listenbrainz")
        assertNull(n.takeNotice("listenbrainz"))
    }
}
