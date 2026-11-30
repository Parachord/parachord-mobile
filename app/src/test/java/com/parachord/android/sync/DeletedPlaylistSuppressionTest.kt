package com.parachord.android.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SyncPlaylistBaselineDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistNwayDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.db.dao.SyncSourceDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.db.dao.TrackProviderIdCacheDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.sync.PlaylistSuppression
import com.parachord.shared.sync.PlaylistSyncMode
import com.parachord.shared.sync.ProviderPlaylistSelection
import com.parachord.shared.sync.SpotifySyncProvider
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.SyncSettingsProvider
import com.parachord.shared.sync.TrackTombstoneService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #894 (desktop parachord#1721): deleting a synced playlist keeps every remote
 * it had from importing again, and a same-named playlist pushed later makes its
 * own copy instead of taking the deleted one's. Runs the real engine and
 * [SpotifySyncProvider] against a mocked Web API.
 */
class DeletedPlaylistSuppressionTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val auth = object : AuthTokenProvider {
        override suspend fun tokenFor(realm: AuthRealm): AuthCredential? =
            if (realm == AuthRealm.Spotify) AuthCredential.BearerToken("test") else null
        override suspend fun invalidate(realm: AuthRealm) {}
    }

    private val creates = mutableListOf<String>()

    private fun spotify(): SpotifySyncProvider {
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            val body = when {
                req.method == HttpMethod.Post && path == "/v1/users/me/playlists" -> {
                    creates += path
                    """{"id":"new1","name":"Mine","owner":{"id":"me"},"snapshot_id":"n1","tracks":{"total":0}}"""
                }
                req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[""" +
                        """{"id":"sp1","name":"Mine","owner":{"id":"me"},"collaborative":false,"snapshot_id":"a","tracks":{"total":1}},""" +
                        """{"id":"sp2","name":"Other","owner":{"id":"me"},"collaborative":false,"snapshot_id":"b","tracks":{"total":1}}""" +
                        """],"total":2,"offset":0,"limit":50}"""
                path.matches(Regex("/v1/playlists/sp[12]/tracks")) ->
                    """{"items":[{"added_at":"2026-01-01T00:00:00Z","track":{"id":"t1","name":"Song",""" +
                        """"artists":[{"id":"a1","name":"Artist"}],"album":{"id":"al1","name":"Al","images":[]},""" +
                        """"duration_ms":1000,"uri":"spotify:track:t1"}}],"total":1,"offset":0,"limit":100}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
    }

    private class World(val settings: Settings) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
    }

    private fun engine(w: World) = SyncEngine(
        db = w.db,
        driver = w.driver,
        trackDao = TrackDao(w.db, w.driver),
        albumDao = AlbumDao(w.db),
        artistDao = ArtistDao(w.db),
        playlistDao = w.playlistDao,
        playlistTrackDao = w.playlistTrackDao,
        syncSourceDao = SyncSourceDao(w.db),
        syncPlaylistLinkDao = w.linkDao,
        syncPlaylistSourceDao = SyncPlaylistSourceDao(w.db),
        syncPlaylistBaselineDao = SyncPlaylistBaselineDao(w.db),
        syncPlaylistNwayDao = SyncPlaylistNwayDao(w.db),
        trackProviderIdCacheDao = TrackProviderIdCacheDao(w.db),
        settingsStore = w.settings,
        providers = listOf(spotify()),
        tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
    )

    private suspend fun delete(w: World, engine: SyncEngine, id: String) {
        val playlist = w.playlistDao.getById(id)!!
        engine.onPlaylistRemoved(playlist, deleteFromProviders = emptySet())
        w.playlistDao.delete(playlist)
    }

    @Test
    fun `a deleted Spotify playlist kept on Spotify isn't imported again`() = runBlocking {
        val w = World(Settings())
        val engine = engine(w)
        engine.syncAll()
        assertNotNull(w.playlistDao.getById("spotify-sp1"))

        delete(w, engine, "spotify-sp1")
        assertEquals(setOf("sp1"), w.settings.suppressed["spotify"])

        engine.syncAll()
        engine.syncAll()
        assertNull(w.playlistDao.getById("spotify-sp1"))
        assertNotNull(w.playlistDao.getById("spotify-sp2"))
    }

    @Test
    fun `lifting the suppression brings it back on the next sync`() = runBlocking {
        val w = World(Settings())
        val engine = engine(w)
        engine.syncAll()
        delete(w, engine, "spotify-sp1")
        engine.syncAll()
        assertNull(w.playlistDao.getById("spotify-sp1"))

        w.settings.suppressed = PlaylistSuppression.lift(w.settings.suppressed, "spotify", listOf("sp1"))
        engine.syncAll()
        assertNotNull(w.playlistDao.getById("spotify-sp1"))
    }

    @Test
    fun `the allowlist loses the deleted id but is never emptied`() = runBlocking {
        val two = World(Settings(allow = mutableSetOf("sp1", "sp2")))
        val e2 = engine(two)
        e2.syncAll()
        delete(two, e2, "spotify-sp1")
        assertEquals(setOf("sp2"), two.settings.allow)

        val one = World(Settings(allow = mutableSetOf("sp1")))
        val e1 = engine(one)
        e1.syncAll()
        delete(one, e1, "spotify-sp1")
        // Empty would mean "import all"; the suppression keeps sp1 out instead.
        assertEquals(setOf("sp1"), one.settings.allow)
        e1.syncAll()
        assertNull(one.playlistDao.getById("spotify-sp1"))
        assertNull(one.playlistDao.getById("spotify-sp2"))
    }

    @Test
    fun `a same-named playlist makes its own copy rather than taking a suppressed one`() = runBlocking {
        val w = World(Settings(pull = false, suppressed = mapOf("spotify" to setOf("sp1"))))
        w.playlistDao.insert(Playlist(id = "local-1", name = "Mine", trackCount = 1, createdAt = 1, updatedAt = 1))
        w.playlistTrackDao.insertAll(listOf(PlaylistTrack(
            playlistId = "local-1", position = 0, trackTitle = "Song", trackArtist = "Artist",
            trackSpotifyUri = "spotify:track:t1", trackSpotifyId = "t1",
        )))
        engine(w).syncAll()

        val link = w.linkDao.selectForLocal("local-1").firstOrNull { it.providerId == "spotify" }
        assertEquals("new1", link?.externalId)
        assertTrue(creates.isNotEmpty())
    }

    private class Settings(
        var allow: MutableSet<String> = mutableSetOf(),
        var suppressed: Map<String, Set<String>> = emptyMap(),
        private val pull: Boolean = true,
    ) : SyncSettingsProvider {
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true,
            syncTracks = false,
            syncAlbums = false,
            syncArtists = false,
            syncPlaylists = true,
            pushLocalPlaylists = !pull,
        )
        override suspend fun getEnabledSyncProviders() = setOf(SpotifySyncProvider.PROVIDER_ID)
        override suspend fun getSyncCollectionsForProvider(providerId: String) =
            if (providerId == SpotifySyncProvider.PROVIDER_ID) setOf("playlists") else emptySet()
        override suspend fun getSyncDataVersion() = 5
        override suspend fun setSyncDataVersion(version: Int) {}
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) =
            ProviderPlaylistSelection(PlaylistSyncMode.ALL)
        override suspend fun setPlaylistSelection(providerId: String, selection: ProviderPlaylistSelection) {}
        override suspend fun getPullPlaylists(providerId: String): Set<String> = allow.toSet()
        override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {
            allow = externalIds.toMutableSet()
        }
        override suspend fun getSuppressedPlaylists(): Map<String, Set<String>> = suppressed
        override suspend fun setSuppressedPlaylists(suppressed: Map<String, Set<String>>) {
            this.suppressed = suppressed
        }
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = null
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {}
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }
}
