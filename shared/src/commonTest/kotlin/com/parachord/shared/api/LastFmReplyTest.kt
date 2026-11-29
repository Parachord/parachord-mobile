package com.parachord.shared.api

import kotlin.test.Test
import kotlin.test.assertEquals

class LastFmReplyTest {
    private fun err(code: Int) = """{"error":$code,"message":"x"}"""

    @Test fun error10IsKeyRefused() = assertEquals(LastFmReplyClass.KEY_REFUSED, classifyLastFmReply(200, err(10)))
    @Test fun error26IsKeyRefused() = assertEquals(LastFmReplyClass.KEY_REFUSED, classifyLastFmReply(403, err(26)))
    @Test fun error29IsRateLimited() = assertEquals(LastFmReplyClass.RATE_LIMITED, classifyLastFmReply(200, err(29)))
    @Test fun http429IsRateLimited() = assertEquals(LastFmReplyClass.RATE_LIMITED, classifyLastFmReply(429, null))
    @Test fun error9IsSessionInvalid() = assertEquals(LastFmReplyClass.SESSION_INVALID, classifyLastFmReply(403, err(9)))
    @Test fun error6IsAnAnswer() = assertEquals(LastFmReplyClass.OK, classifyLastFmReply(200, err(6)))
    @Test fun error17IsAnAnswer() = assertEquals(LastFmReplyClass.OK, classifyLastFmReply(403, err(17)))
    @Test fun plainBodyIsOk() = assertEquals(LastFmReplyClass.OK, classifyLastFmReply(200, """{"artist":{}}"""))
    @Test fun serverErrorIsFailed() = assertEquals(LastFmReplyClass.FAILED, classifyLastFmReply(500, "<html>"))
    @Test fun otherErrorIsFailed() = assertEquals(LastFmReplyClass.FAILED, classifyLastFmReply(200, err(8)))
    @Test fun unparseable2xxIsOk() = assertEquals(LastFmReplyClass.OK, classifyLastFmReply(200, "not json"))
    @Test fun nullBody2xxIsOk() = assertEquals(LastFmReplyClass.OK, classifyLastFmReply(204, null))
    @Test fun non2xxNoErrorIsFailed() = assertEquals(LastFmReplyClass.FAILED, classifyLastFmReply(404, "{}"))
}
