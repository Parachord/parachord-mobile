package com.parachord.shared.playback

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a stream URL will send, asked before the player is given it (#980). */
class StreamUrlProbeTest {
    private fun verdict(status: Int, type: String?) = streamVerdictForResponse(status, type)

    @Test fun `a document body is gone`() {
        assertEquals(StreamVerdict.GONE, verdict(200, "application/xml; charset=UTF-8"))
        assertEquals(StreamVerdict.GONE, verdict(200, "text/html"))
        assertEquals(StreamVerdict.GONE, verdict(200, "application/json"))
    }

    @Test fun `a stream or an undeclared type is audio`() {
        for (type in listOf("audio/mpeg", "audio/flac", "video/mp4", "application/octet-stream", null, "*/*")) {
            assertEquals(StreamVerdict.AUDIO, verdict(200, type), "$type")
        }
        assertEquals(StreamVerdict.AUDIO, verdict(206, "audio/mpeg"))
    }

    @Test fun `a missing song is gone`() {
        assertEquals(StreamVerdict.GONE, verdict(404, "text/html"))
        assertEquals(StreamVerdict.GONE, verdict(410, null))
    }

    @Test fun `a refusal or an empty answer is no verdict`() {
        for (status in listOf(401, 403, 405, 500, 501)) assertEquals(StreamVerdict.UNKNOWN, verdict(status, "text/html"), "$status")
        assertEquals(StreamVerdict.UNKNOWN, verdict(204, null))
        assertEquals(StreamVerdict.UNKNOWN, verdict(205, null))
    }

    @Test fun `the probe sends one HEAD with no-store`() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val client = HttpClient(MockEngine { request ->
            seen += request
            respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
        })
        assertEquals(StreamVerdict.AUDIO, StreamUrlProbe(client).verdict("https://h/rest/stream.view?id=9"))
        assertEquals(1, seen.size)
        assertEquals(HttpMethod.Head, seen.single().method)
        assertEquals("no-store", seen.single().headers[HttpHeaders.CacheControl])
    }

    @Test fun `the error document the issue shows is gone`() = runTest {
        val client = HttpClient(MockEngine {
            respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/xml; charset=UTF-8"))
        })
        assertEquals(StreamVerdict.GONE, StreamUrlProbe(client).verdict("https://h/rest/stream.view?id=9"))
    }

    @Test fun `a request that throws is no verdict`() = runTest {
        val client = HttpClient(MockEngine { error("offline") })
        assertEquals(StreamVerdict.UNKNOWN, StreamUrlProbe(client).verdict("https://h/x"))
    }

    @Test fun `a request that outlasts the timeout is no verdict`() = runTest {
        val client = HttpClient(MockEngine {
            delay(5_000)
            respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
        })
        assertEquals(StreamVerdict.UNKNOWN, StreamUrlProbe(client).verdict("https://h/x", timeoutMs = 100))
    }
}
