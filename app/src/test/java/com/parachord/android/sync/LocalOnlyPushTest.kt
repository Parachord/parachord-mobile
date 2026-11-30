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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #898 (desktop's push loops): a playlist kept local only is never sent. It
 * gets no new copy on a service, and a copy it already has isn't updated.
 * Runs the real engine and [SpotifySyncProvider] against a mocked Web API.
 */
class LocalOnlyPushTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val auth = object : AuthTokenProvider {
        override suspend fun tokenFor(realm: AuthRealm): AuthCredential? =
            if (realm == AuthRealm.Spotify) AuthCredential.BearerToken("test") else null
        override suspend fun invalidate(realm: AuthRealm) {}
    }

    /** Every write the engine sent to Spotify: "POST /v1/…", "PUT /v1/…". */
    private val writes = mutableListOf<String>()

    private fun spotify(): SpotifySyncProvider {
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            if (req.method != HttpMethod.Get) writes += "${req.method.value} $path"
            val body = when {
                req.method == HttpMethod.Post && path == "/v1/users/me/playlists" ->
                    """{"id":"new1","name":"Mine","owner":{"id":"me"},"snapshot_id":"n1","tracks":{"total":0}}"""
                req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[{"id":"sp9","name":"Linked","owner":{"id":"me"},"collaborative":false,"snapshot_id":"a","tracks":{"total":0}}],"total":1,"offset":0,"limit":50}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
    }

    private class World {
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
        settingsStore = Settings(),
        providers = listOf(spotify()),
        tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
    )

    private suspend fun addPlaylist(w: World, id: String, name: String, localOnly: Boolean, modified: Boolean = false) {
        w.playlistDao.insert(Playlist(id = id, name = name, trackCount = 1, createdAt = 1, updatedAt = 1, localOnly = localOnly, locallyModified = modified))
        w.playlistTrackDao.insertAll(listOf(PlaylistTrack(
            playlistId = id, position = 0, trackTitle = "Song", trackArtist = "Artist",
            trackSpotifyUri = "spotify:track:t1", trackSpotifyId = "t1",
        )))
    }

    @Test
    fun `a playlist kept local only gets no copy on a service`() = runBlocking {
        val w = World()
        addPlaylist(w, "local-1", "Mine", localOnly = true)
        engine(w).syncAll()
        assertTrue("nothing written: $writes", writes.isEmpty())
        assertTrue(w.linkDao.selectForLocal("local-1").isEmpty())
    }

    @Test
    fun `resuming sends it on the next sync`() = runBlocking {
        val w = World()
        addPlaylist(w, "local-1", "Mine", localOnly = true)
        val e = engine(w)
        e.syncAll()
        w.playlistDao.setLocalOnly("local-1", false)
        e.syncAll()
        assertEquals("new1", w.linkDao.selectForLocal("local-1").firstOrNull { it.providerId == "spotify" }?.externalId)
    }

    @Test
    fun `an edited playlist kept local only doesn't update its copy`() = runBlocking {
        val w = World()
        addPlaylist(w, "local-2", "Linked", localOnly = true, modified = true)
        w.linkDao.upsert("local-2", "spotify", "sp9")
        engine(w).syncAll()
        assertTrue("nothing written: $writes", writes.isEmpty())
    }

    private class Settings : SyncSettingsProvider {
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true,
            syncTracks = false,
            syncAlbums = false,
            syncArtists = false,
            syncPlaylists = true,
            pushLocalPlaylists = true,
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
        override suspend fun getPullPlaylists(providerId: String): Set<String> = emptySet()
        override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {}
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = null
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {}
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }
}
