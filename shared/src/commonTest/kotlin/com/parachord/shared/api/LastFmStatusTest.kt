package com.parachord.shared.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LastFmStatusTest {
    private val refused = LastFmReplyClass.KEY_REFUSED
    private val invalid = LastFmReplyClass.SESSION_INVALID
    private val ok = LastFmReplyClass.OK

    @Test fun refusedSetsAndOkClears() {
        val s = LastFmStatus()
        s.record(refused, signed = false)
        assertTrue(s.keyRefused.value)
        s.record(ok, signed = false)
        assertFalse(s.keyRefused.value)
    }

    @Test fun twoInvalidThenOkStaysValid() {
        val s = LastFmStatus()
        s.record(invalid, true); s.record(invalid, true)
        s.record(ok, true)
        s.record(invalid, true); s.record(invalid, true)
        assertFalse(s.sessionInvalid.value)
    }

    @Test fun threeInvalidInARowSetsIt() {
        val s = LastFmStatus()
        repeat(3) { s.record(invalid, true) }
        assertTrue(s.sessionInvalid.value)
    }

    @Test fun unsignedInvalidNeverCounts() {
        val s = LastFmStatus()
        repeat(5) { s.record(invalid, false) }
        assertFalse(s.sessionInvalid.value)
    }

    @Test fun signedInClears() {
        val s = LastFmStatus()
        repeat(3) { s.record(invalid, true) }
        s.signedIn()
        assertFalse(s.sessionInvalid.value)
        s.record(invalid, true); s.record(invalid, true)
        assertFalse(s.sessionInvalid.value)
    }

    @Test fun noticeOncePerStatePerSession() {
        val s = LastFmStatus()
        assertNull(s.takeNotice())
        s.record(refused, false)
        assertEquals(LastFmCopy.KEY_REFUSED, s.takeNotice())
        assertNull(s.takeNotice())
        s.record(ok, false)
        s.record(refused, false)
        assertNull(s.takeNotice())
    }

    @Test fun sessionNoticeOnce() {
        val s = LastFmStatus()
        repeat(3) { s.record(invalid, true) }
        assertEquals(LastFmCopy.SESSION_INVALID, s.takeNotice())
        assertNull(s.takeNotice())
    }

    @Test fun copyIsExact() {
        assertEquals("Last.fm turned down Parachord’s API key, so Last.fm is unavailable for now. Your scrobbles are saved and will be sent once it works again.", LastFmCopy.KEY_REFUSED)
        assertEquals("Last.fm signed you out. Sign in again to keep scrobbling. Your scrobbles are saved.", LastFmCopy.SESSION_INVALID)
    }
}
