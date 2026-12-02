package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmStatus
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.config.AppConfig
import com.parachord.shared.model.Track
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScrobblerFailureTest {

    private class FakeSecureStore : SecureTokenStore {
        private val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val track = Track(id = "t", title = "Song", artist = "Artist")

    private fun store() = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))

    private fun lastFm(reply: String, status: HttpStatusCode = HttpStatusCode.OK) =
        LastFmClient(HttpClient(MockEngine { respond(reply, status, json) }), LastFmStatus())

    private fun lastFmThrowing() =
        LastFmClient(HttpClient(MockEngine { throw RuntimeException("offline") }), LastFmStatus())

    private suspend fun lastFmScrobbler(client: LastFmClient, signedIn: Boolean = true): LastFmScrobbler {
        val s = store()
        if (signedIn) s.setLastFmSession("sk")
        return LastFmScrobbler(s, client, AppConfig(lastFmApiKey = "K", lastFmSharedSecret = "S"))
    }

    private suspend fun libreFmScrobbler(client: LastFmClient, signedIn: Boolean = true): LibreFmScrobbler {
        val s = store()
        if (signedIn) s.setLibreFmSession("sk")
        return LibreFmScrobbler(s, client)
    }

    @Test
    fun lastFmRefusedKeyHolds() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            lastFmScrobbler(lastFm("""{"error":10,"message":"Invalid API key"}""")).submitScrobble(track, 1L, 1000)
        }
        assertTrue(e.holds)
    }

    @Test
    fun lastFmInvalidSessionHolds() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            lastFmScrobbler(lastFm("""{"error":9,"message":"Invalid session key"}""")).submitScrobble(track, 1L, 1000)
        }
        assertTrue(e.holds)
    }

    @Test
    fun lastFmRateLimitDoesNotHold() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            lastFmScrobbler(lastFm("""{"error":29,"message":"Rate limit"}""")).submitScrobble(track, 1L, 1000)
        }
        assertFalse(e.holds)
    }

    @Test
    fun lastFmServerErrorDoesNotHold() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            lastFmScrobbler(lastFm("{}", HttpStatusCode.InternalServerError)).submitScrobble(track, 1L, 1000)
        }
        assertFalse(e.holds)
    }

    @Test
    fun lastFmNetworkFailureDoesNotHold() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            lastFmScrobbler(lastFmThrowing()).submitScrobble(track, 1L, 1000)
        }
        assertFalse(e.holds)
    }

    @Test
    fun lastFmWithoutASessionReturnsSilently() = runTest {
        lastFmScrobbler(lastFm("""{"error":10}"""), signedIn = false).submitScrobble(track, 1L, 1000)
    }

    @Test
    fun libreFmSessionRejectionHolds() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            libreFmScrobbler(lastFm("""{"error":9}""")).submitScrobble(track, 1L, 1000)
        }
        assertTrue(e.holds)
    }

    @Test
    fun libreFmNetworkFailureDoesNotHold() = runTest {
        val e = assertFailsWith<ScrobbleSubmitException> {
            libreFmScrobbler(lastFmThrowing()).submitScrobble(track, 1L, 1000)
        }
        assertFalse(e.holds)
    }

    @Test
    fun libreFmWithoutASessionReturnsSilently() = runTest {
        libreFmScrobbler(lastFm("""{"error":9}"""), signedIn = false).submitScrobble(track, 1L, 1000)
    }

    @Test
    fun listenBrainzClientReportsTheStatus() = runTest {
        fun lb(code: HttpStatusCode) = ListenBrainzClient(
            HttpClient(MockEngine { respond("{}", code, json) }) { install(ContentNegotiation) { json() } },
        )
        assertEquals(401, lb(HttpStatusCode.Unauthorized).submitListensStatus("t", "a", "b", listenedAt = 1L))
        assertEquals(200, lb(HttpStatusCode.OK).submitListensStatus("t", "a", "b", listenedAt = 1L))
        assertFalse(lb(HttpStatusCode.Unauthorized).submitListens("t", "a", "b", listenedAt = 1L))
    }
}
