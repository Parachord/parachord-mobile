package com.parachord.shared.metadata

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmReplyClass
import com.parachord.shared.api.LastFmUnavailableException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A refused Last.fm key (#718) is a provider that didn't answer, never an
 * empty answer: the artist-photo chain doesn't remember a miss for it, and a
 * discography built without it isn't "no discography".
 */
class LastFmProviderUnavailableTest {

    private var calls = 0
    private var body = REFUSED

    private val client = LastFmClient(HttpClient(MockEngine {
        calls++
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }))

    private fun provider() = LastFmProvider(client, "KEY")

    private fun service() = MetadataService(providers = listOf(provider()), getDisabledProviders = { emptySet() })

    @Test
    fun artistInfoThrowsWhenTheKeyIsRefused() = runTest {
        assertFailsWith<LastFmUnavailableException> { provider().getArtistInfo("Portishead") }
    }

    @Test
    fun artistAlbumsThrowWhenTheKeyIsRefused() = runTest {
        assertFailsWith<LastFmUnavailableException> { provider().getArtistAlbums("Portishead", 10) }
    }

    @Test
    fun notFoundIsStillAnAnswer() = runTest {
        body = NOT_FOUND
        assertNull(provider().getArtistInfo("Nobody"))
        assertTrue(provider().getArtistAlbums("Nobody", 10).isEmpty())
    }

    @Test
    fun aRefusedKeyIsNotRememberedAsAnArtistImageMiss() = realTime {
        val s = service()
        assertNull(s.getArtistImage("Portishead"))
        val asked = calls
        // While refused, Last.fm is left out; once the key works it is asked again,
        // so the refused answer wasn't remembered as a miss.
        client.status.record(LastFmReplyClass.OK, signed = false)
        assertNull(s.getArtistImage("Portishead"))
        assertTrue(calls > asked, "Last.fm is asked again")
    }

    @Test
    fun aNotFoundIsRememberedAsAnArtistImageMiss() = realTime {
        body = NOT_FOUND
        val s = service()
        assertNull(s.getArtistImage("Nobody"))
        val asked = calls
        assertNull(s.getArtistImage("Nobody"))
        assertEquals(asked, calls)
    }

    @Test
    fun aDiscographyWithARefusedKeyIsUnavailableNotEmpty() = runTest {
        assertFailsWith<DiscographyUnavailableException> {
            service().getArtistAlbumsProgressively("Portishead").toList()
        }
    }

    /**
     * The chain bounds each step with a timeout; under [runTest]'s virtual clock
     * MockEngine's own dispatcher lets that timeout fire at once, which reads as
     * "didn't answer". Real time keeps the answer an answer.
     */
    private fun realTime(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

    private companion object {
        const val REFUSED = """{"error":10,"message":"Invalid API key - You must be granted a valid key by last.fm"}"""
        const val NOT_FOUND = """{"error":6,"message":"The artist you supplied could not be found"}"""
    }
}
