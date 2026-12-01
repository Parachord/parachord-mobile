package com.parachord.android.playback

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.model.Track
import com.parachord.shared.playback.scrobbler.ListenBrainzScrobbler
import com.parachord.shared.playback.scrobbler.ScrobbleSubmitException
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** ListenBrainz tells the queue why a scrobble failed (#718): a 401 holds, anything else doesn't. */
class ListenBrainzScrobblerFailureTest {

    private class FakeSecureStore : SecureTokenStore {
        private val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private val track = Track(id = "t", title = "Song", artist = "Artist")

    private fun scrobbler(engine: MockEngine, token: String?): ListenBrainzScrobbler = runBlocking {
        val settings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        if (token != null) settings.setListenBrainzToken(token)
        val http = HttpClient(engine) { install(ContentNegotiation) { json() } }
        val lb = ListenBrainzClient(http)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val mbid = MbidEnrichmentService(lb, TrackDao(ParachordDb(driver), driver), { null }, { })
        ListenBrainzScrobbler(settings, lb, mbid)
    }

    private fun failure(engine: MockEngine): ScrobbleSubmitException = runBlocking {
        try {
            scrobbler(engine, "tok").submitScrobble(track, 1L, 1000)
            fail("expected a ScrobbleSubmitException")
            error("unreachable")
        } catch (e: ScrobbleSubmitException) {
            e
        }
    }

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun a401Holds() {
        assertTrue(failure(MockEngine { respond("{}", HttpStatusCode.Unauthorized, json) }).holds)
    }

    @Test
    fun a500DoesNotHold() {
        assertFalse(failure(MockEngine { respond("{}", HttpStatusCode.InternalServerError, json) }).holds)
    }

    @Test
    fun aNetworkFailureDoesNotHold() {
        assertFalse(failure(MockEngine { throw RuntimeException("offline") }).holds)
    }

    @Test
    fun noTokenReturnsSilently() = runBlocking {
        scrobbler(MockEngine { respond("{}", HttpStatusCode.Unauthorized, json) }, null).submitScrobble(track, 1L, 1000)
    }
}
