package com.parachord.shared.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.FriendDao
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.model.Friend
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
import kotlin.test.Test
import kotlin.test.assertEquals

class FriendsActivityCooldownTest {

    private object NoSecrets : SecureTokenStore {
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) {}
        override fun remove(key: String) {}
        override fun contains(key: String): Boolean = false
        override fun keys(): Set<String> = emptySet()
        override fun observe(key: String): Flow<String?> = flowOf(null)
    }

    @Test
    fun refreshAllActivitySkipsWithinCooldownAndRunsAfterCooldownOrForce() = runBlocking {
        var now = 1_000_000L
        var calls = 0
        val dao = FriendDao(
            ParachordDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }),
        )
        dao.upsert(Friend(id = "lb-1", username = "lb", service = "listenbrainz", displayName = "LB", addedAt = 1L))
        val client = HttpClient(MockEngine {
            calls++
            respond("""{"payload":{"listens":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        })
        val repo = FriendsRepository(
            friendDao = dao,
            lastFmClient = LastFmClient(client),
            listenBrainzClient = ListenBrainzClient(client),
            metadataService = MetadataService(emptyList(), getDisabledProviders = { emptySet() }),
            settingsStore = SettingsStore(NoSecrets, KvStore(MapSettings())),
            lastFmApiKey = "key",
            nowMs = { now },
        )

        repo.refreshAllActivity()
        assertEquals(1, calls)

        // Immediate repeat within 30 s (e.g., phone launch followed by car connect) is skipped.
        now += FriendsRepository.ACTIVITY_REFRESH_COOLDOWN_MS - 1
        repo.refreshAllActivity()
        assertEquals(1, calls)

        // Explicit force bypasses the cooldown.
        repo.refreshAllActivity(force = true)
        assertEquals(2, calls)

        // Still inside the refreshed window.
        now += FriendsRepository.ACTIVITY_REFRESH_COOLDOWN_MS - 1
        repo.refreshAllActivity()
        assertEquals(2, calls)

        // Once cooldown elapses, the next refresh runs.
        now += 1
        repo.refreshAllActivity()
        assertEquals(3, calls)
    }
}
