package com.parachord.android.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.FriendDao
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.model.Friend
import com.parachord.shared.repository.FriendsRepository
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A refused Last.fm key (#718) stops the refresh cycle's remaining Last.fm
 * calls, as a rate limit does, and leaves each friend's cached track alone.
 */
class FriendsLastFmUnavailableTest {

    private object NoSecrets : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    private var lastFmCalls = 0
    private var listenBrainzCalls = 0

    private val json = headersOf("Content-Type", "application/json")

    private val dao = FriendDao(ParachordDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }))

    private val repo = run {
        val client = HttpClient(MockEngine { request ->
            if (request.url.host.contains("audioscrobbler")) {
                lastFmCalls++
                respond("""{"error":10,"message":"Invalid API key"}""", HttpStatusCode.OK, json)
            } else {
                listenBrainzCalls++
                respond("""{"payload":{"listens":[]}}""", HttpStatusCode.OK, json)
            }
        })
        FriendsRepository(
            friendDao = dao,
            lastFmClient = LastFmClient(client),
            listenBrainzClient = ListenBrainzClient(client),
            metadataService = MetadataService(emptyList(), getDisabledProviders = { emptySet() }),
            settingsStore = SettingsStore(NoSecrets, KvStore(MapSettings())),
            lastFmApiKey = "key",
        )
    }

    private fun lastFmFriend(n: Int) = Friend(
        id = "lastfm-$n", username = "user$n", service = "lastfm", displayName = "User $n", addedAt = n.toLong(),
        cachedTrackName = "Roads", cachedTrackArtist = "Portishead",
    )

    @Test
    fun `a refused key stops the cycle's other Last fm calls`() = runBlocking {
        (1..3).forEach { dao.upsert(lastFmFriend(it)) }
        dao.upsert(Friend(id = "lb-1", username = "lb", service = "listenbrainz", displayName = "LB", addedAt = 9))

        repo.refreshAllActivity()

        assertEquals(1, lastFmCalls)
        assertEquals("ListenBrainz friends still refresh", 1, listenBrainzCalls)
        (1..3).forEach { assertEquals("Roads", dao.getFriendById("lastfm-$it")?.cachedTrackName) }
    }

    @Test
    fun `refreshing one friend with a refused key doesn't throw`() = runBlocking {
        val friend = lastFmFriend(1)
        dao.upsert(friend)
        repo.refreshFriendActivity(friend)
        assertEquals("Roads", dao.getFriendById("lastfm-1")?.cachedTrackName)
    }
}
