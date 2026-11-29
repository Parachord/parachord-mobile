package com.parachord.shared.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LastFmClientRefusalTest {

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun client(status: LastFmStatus, replies: MutableList<String>, requests: MutableList<String> = mutableListOf()) =
        LastFmClient(
            HttpClient(MockEngine { request ->
                requests += request.url.toString()
                respond(content = if (replies.size > 1) replies.removeAt(0) else replies.first(), headers = json)
            }),
            status,
        )

    @Test
    fun refusedKeyThrowsAndTheNextGoodReplyClears() = runTest {
        val status = LastFmStatus()
        val c = client(status, mutableListOf("""{"error":10,"message":"Invalid API key"}""", """{"similartracks":{"track":[]}}"""))
        assertFailsWith<LastFmUnavailableException> { c.getSimilarTracks("a", "t", "K", 5) }
        assertTrue(status.keyRefused.value)
        c.getSimilarTracks("a", "t", "K", 5)
        assertFalse(status.keyRefused.value)
    }

    @Test
    fun notFoundIsStillAnAnswer() = runTest {
        val c = client(LastFmStatus(), mutableListOf("""{"error":6,"message":"Artist not found"}"""))
        val r = c.getSimilarArtists("nobody", "K", 5)
        assertEquals(6, r.error)
    }

    @Test
    fun errorTwentyNineOnA200ThrowsAndArmsTheGate() = runTest {
        val requests = mutableListOf<String>()
        val c = client(LastFmStatus(), mutableListOf("""{"error":29,"message":"Rate limit exceeded"}"""), requests)
        assertFailsWith<LastFmRateLimitedException> { c.getSimilarTracks("a", "t", "K", 5) }
        assertFailsWith<LastFmRateLimitedException> { c.getSimilarTracks("a", "t", "K", 5) }
        assertEquals(1, requests.size)
    }

    @Test
    fun libreFmRepliesNeverChangeStatus() = runTest {
        val status = LastFmStatus()
        val c = client(status, mutableListOf("""{"error":10}"""))
        assertFailsWith<LastFmUnavailableException> {
            c.scrobble("a", "t", 1L, "k", "sk", "s", apiUrl = "https://libre.fm/2.0/")
        }
        assertFalse(status.keyRefused.value)
    }

    @Test
    fun threeInvalidSessionsInARowSetTheState() = runTest {
        val status = LastFmStatus()
        val c = client(status, mutableListOf("""{"error":9,"message":"Invalid session key"}"""))
        repeat(3) {
            assertFailsWith<LastFmSessionInvalidException> { c.scrobble("a", "t", 1L, "k", "sk", "s") }
        }
        assertTrue(status.sessionInvalid.value)
    }

    @Test
    fun aRefusedKeyOnSignInIsNullAndRecorded() = runTest {
        val status = LastFmStatus()
        val c = client(status, mutableListOf("""{"error":10,"message":"Invalid API key"}"""))
        assertEquals(null, c.getSession("tok", "K", "S"))
        assertTrue(status.keyRefused.value)
    }

    @Test
    fun aLibreFmSignInRefusalIsNullAndLeavesStatus() = runTest {
        val status = LastFmStatus()
        val c = client(status, mutableListOf("""{"error":10}"""))
        assertEquals(null, c.getMobileSession("u", "p", "K", "S", apiUrl = "https://libre.fm/2.0/"))
        assertFalse(status.keyRefused.value)
    }

    @Test
    fun errorTwentyNineOnSignInArmsTheGate() = runTest {
        val requests = mutableListOf<String>()
        val c = client(LastFmStatus(), mutableListOf("""{"error":29,"message":"Rate limit exceeded"}"""), requests)
        assertFailsWith<LastFmRateLimitedException> { c.getSession("tok", "K", "S") }
        assertFailsWith<LastFmRateLimitedException> { c.getSession("tok", "K", "S") }
        assertEquals(1, requests.size)
    }
}
