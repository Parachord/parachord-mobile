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
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A ListenBrainz or Apple Music playlist that a Spotify playlist of the same
 * name gets linked to is a mirror: Spotify's pull never replaces its tracks.
 *
 * The first sync's name match kept the local playlist, but the second sync
 * took the "snapshot changed" branch (the playlist's legacy snapshot is never
 * Spotify's) and replaced its tracks with the Spotify copy's. On a Pixel that
 * emptied a 79-track ListenBrainz playlist (Nov 2026). Runs the real
 * [SpotifySyncProvider] against a mocked Web API whose same-named playlist
 * holds one other track, and syncs three times.
 */
class SpotifyPullMirrorGuardTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val auth = object : AuthTokenProvider {
        override suspend fun tokenFor(realm: AuthRealm): AuthCredential? =
            if (realm == AuthRealm.Spotify) AuthCredential.BearerToken("test") else null
        override suspend fun invalidate(realm: AuthRealm) {}
    }

    @Test
    fun `a ListenBrainz playlist matched by name keeps its tracks across syncs`() = runBlocking {
        var snapshot = "snap-1"
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            val body = when {
                req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[{"id":"sp2012","name":"2012","owner":{"id":"me"},"collaborative":false,""" +
                        """"snapshot_id":"$snapshot","tracks":{"total":1}}],"total":1,"offset":0,"limit":50}"""
                path.startsWith("/v1/playlists/sp2012/tracks") ->
                    """{"items":[{"added_at":"2026-01-01T00:00:00Z","track":{"id":"t1","name":"Other Song",""" +
                        """"artists":[{"id":"a1","name":"Other"}],"album":{"id":"al1","name":"Al","images":[]},""" +
                        """"duration_ms":1000,"uri":"spotify:track:t1"}}],"total":1,"offset":0,"limit":100}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val http = HttpClient(mock) { install(ContentNegotiation) { json(json) } }
        val spotify = SpotifySyncProvider(SpotifyClient(http, auth))

        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val id = "listenbrainz-abc"
        playlistDao.insert(Playlist(id = id, name = "2012", trackCount = 3, createdAt = 1, updatedAt = 1))
        playlistTrackDao.insertAll((0 until 3).map { PlaylistTrack(playlistId = id, position = it, trackTitle = "Song $it", trackArtist = "Artist") })
        sourceDao.upsert(localPlaylistId = id, providerId = "listenbrainz", externalId = "abc", snapshotId = null, ownerId = null)

        val engine = SyncEngine(
            db = db,
            driver = driver,
            trackDao = TrackDao(db, driver),
            albumDao = AlbumDao(db),
            artistDao = ArtistDao(db),
            playlistDao = playlistDao,
            playlistTrackDao = playlistTrackDao,
            syncSourceDao = SyncSourceDao(db),
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db),
            syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db),
            syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = Settings(),
            providers = listOf(spotify),
            tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )
        engine.syncAll()
        snapshot = "snap-2"
        engine.syncAll()
        engine.syncAll()

        assertEquals(3, playlistTrackDao.getByPlaylistIdSync(id).size)
        assertEquals("listenbrainz", sourceDao.selectForLocal(id)?.providerId)
    }

    /** The push loop leaves out a playlist that has a Spotify id, so the pull pass sends the edit. */
    @Test
    fun `an edit to a ListenBrainz playlist reaches its Spotify copy — once Spotify takes it`() = runBlocking {
        val writes = mutableListOf<String>()
        var refuses = true
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            if (req.method != HttpMethod.Get) {
                if (refuses) return@MockEngine respond("""{"error":{"status":403}}""", HttpStatusCode.Forbidden,
                    headersOf(HttpHeaders.ContentType, "application/json"))
                writes += "${req.method.value} $path"
            }
            val body = when {
                req.method != HttpMethod.Get -> """{"snapshot_id":"snap-2"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[{"id":"copy","name":"Mix","owner":{"id":"me"},"collaborative":false,""" +
                        """"snapshot_id":"snap-1","tracks":{"total":1}}],"total":1,"offset":0,"limit":50}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val spotify = SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val syncSourceDao = SyncSourceDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val id = "listenbrainz-abc"
        playlistDao.insert(Playlist(id = id, name = "Mix", trackCount = 1, createdAt = 1, updatedAt = 1,
            spotifyId = "copy", lastModified = 9_000, locallyModified = true))
        playlistTrackDao.insertAll(listOf(PlaylistTrack(playlistId = id, position = 0, trackTitle = "Song",
            trackArtist = "Artist", trackSpotifyUri = "spotify:track:t1", trackSpotifyId = "t1")))
        sourceDao.upsert(localPlaylistId = id, providerId = "listenbrainz", externalId = "abc", snapshotId = null, ownerId = null)
        linkDao.upsertWithSnapshot(id, "spotify", "copy", "snap-1", syncedAt = 5_000)
        syncSourceDao.insert(com.parachord.shared.model.SyncSource(itemId = id, itemType = "playlist",
            providerId = "spotify", externalId = "copy", syncedAt = 5_000))
        val engine = SyncEngine(
            db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = playlistDao, playlistTrackDao = playlistTrackDao, syncSourceDao = syncSourceDao,
            syncPlaylistLinkDao = linkDao, syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db), settingsStore = Settings(push = true),
            providers = listOf(spotify), tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )

        assertTrue(engine.syncAll().success)
        assertTrue("a refused write isn't taken for sent", playlistDao.getById(id)!!.locallyModified)
        refuses = false
        repeat(2) { assertTrue(engine.syncAll().success) }

        assertEquals("sent once: $writes", 1, writes.count { it.startsWith("PUT") && "/playlists/copy" in it })
        assertEquals(false, playlistDao.getById(id)!!.locallyModified)
    }

    /** Spotify's own pass (it doesn't share the other providers' helper): #693 and #1009. */
    @Test
    fun `a playlist deleted on Spotify is kept — and an outage's 404s change nothing`() = runBlocking {
        for (outage in listOf(false, true)) {
            val mock = MockEngine { req ->
                val path = req.url.encodedPath
                val headers = headersOf(HttpHeaders.ContentType, "application/json")
                if (path == "/v1/playlists/gone" || (outage && path == "/v1/playlists/live")) {
                    return@MockEngine respond("""{"error":{"status":404}}""", HttpStatusCode.NotFound, headers)
                }
                val body = when {
                    path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                    path == "/v1/me/playlists" ->
                        """{"items":[{"id":"live","name":"Live","owner":{"id":"me"},"collaborative":false,""" +
                            """"snapshot_id":"s1","tracks":{"total":0}}],"total":1,"offset":0,"limit":50}"""
                    else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
                }
                respond(body, HttpStatusCode.OK, headers)
            }
            val spotify = SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
            val db = ParachordDb(driver)
            val playlistDao = PlaylistDao(db)
            val playlistTrackDao = PlaylistTrackDao(db)
            val syncSourceDao = SyncSourceDao(db)
            playlistDao.insert(Playlist(id = "spotify-gone", name = "Gone", trackCount = 1, createdAt = 1, updatedAt = 1, spotifyId = "gone"))
            playlistTrackDao.insertAll(listOf(PlaylistTrack(playlistId = "spotify-gone", position = 0, trackTitle = "Song", trackArtist = "Artist")))
            syncSourceDao.insert(com.parachord.shared.model.SyncSource(itemId = "spotify-gone", itemType = "playlist",
                providerId = "spotify", externalId = "gone", syncedAt = 1))
            val engine = SyncEngine(
                db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
                playlistDao = playlistDao, playlistTrackDao = playlistTrackDao, syncSourceDao = syncSourceDao,
                syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
                syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
                trackProviderIdCacheDao = TrackProviderIdCacheDao(db), settingsStore = Settings(),
                providers = listOf(spotify), tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
            )
            assertTrue(engine.syncAll().success)

            assertTrue("kept (outage=$outage)", playlistDao.getById("spotify-gone") != null)
            assertEquals(1, playlistTrackDao.getByPlaylistIdSync("spotify-gone").size)
            assertEquals("still synced only if it may exist (outage=$outage)", outage,
                syncSourceDao.get("spotify-gone", "playlist", "spotify") != null)
        }
    }

    /** #852: the source's own cover comes back over a mosaic, and stock art gives the mosaic back. */
    @Test
    fun `a Spotify playlist's own cover replaces the mosaic made from it`() = runBlocking {
        var image = "https://i.scdn.co/image/own"
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            val body = when {
                req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[{"id":"sp1","name":"Mine","owner":{"id":"me"},"collaborative":false,""" +
                        """"images":[{"url":"$image","width":640,"height":640}],""" +
                        """"snapshot_id":"snap-1","tracks":{"total":1}}],"total":1,"offset":0,"limit":50}"""
                path.startsWith("/v1/playlists/sp1/tracks") ->
                    """{"items":[{"added_at":"2026-01-01T00:00:00Z","track":{"id":"t1","name":"Song",""" +
                        """"artists":[{"id":"a1","name":"Artist"}],"album":{"id":"al1","name":"Al","images":[]},""" +
                        """"duration_ms":1000,"uri":"spotify:track:t1"}}],"total":1,"offset":0,"limit":100}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val spotify = SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val engine = SyncEngine(
            db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = playlistDao, playlistTrackDao = PlaylistTrackDao(db), syncSourceDao = SyncSourceDao(db),
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db), settingsStore = Settings(),
            providers = listOf(spotify), tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )
        engine.syncAll()
        val row = playlistDao.getAllSync().single { it.name == "Mine" }
        // The mosaic that used to be built over the cover; the snapshot is unchanged.
        playlistDao.replaceArtworkById(row.id, expected = image, artworkUrl = "file:/data/playlist_mosaics/${row.id}.jpg?v=1")
        engine.syncAll()
        assertEquals(image, playlistDao.getById(row.id)?.artworkUrl)

        // The cover removed on Spotify: its generated stock art, and the mosaic comes back.
        image = "https://mosaic.scdn.co/640/stock"
        engine.syncAll()
        assertEquals(null, playlistDao.getById(row.id)?.artworkUrl)
    }

    /** A playlist whose channels leave Spotify out isn't linked to a Spotify playlist matched by name. */
    @Test
    fun `a matched playlist whose channels leave Spotify out isn't linked`() = runBlocking {
        val mock = MockEngine { req ->
            val path = req.url.encodedPath
            val body = when {
                req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                path == "/v1/me/playlists" ->
                    """{"items":[{"id":"sp2012","name":"2012","owner":{"id":"me"},"collaborative":false,""" +
                        """"snapshot_id":"snap-1","tracks":{"total":1}}],"total":1,"offset":0,"limit":50}"""
                else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val spotify = SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val id = "listenbrainz-abc"
        playlistDao.insert(Playlist(id = id, name = "2012", trackCount = 0, createdAt = 1, updatedAt = 1))
        sourceDao.upsert(localPlaylistId = id, providerId = "listenbrainz", externalId = "abc", snapshotId = null, ownerId = null)
        val engine = SyncEngine(
            db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = playlistDao, playlistTrackDao = PlaylistTrackDao(db), syncSourceDao = SyncSourceDao(db),
            syncPlaylistLinkDao = linkDao, syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db), settingsStore = Settings(mapOf(id to setOf("listenbrainz"))),
            providers = listOf(spotify), tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )
        engine.syncAll()

        assertEquals(null, linkDao.selectForLink(id, SpotifySyncProvider.PROVIDER_ID))
        assertEquals("listenbrainz", sourceDao.selectForLocal(id)?.providerId)
    }

    /** #884 step 3: an Apple Music source gives way to the owned, unmarked Spotify copy it's linked to (#1705). */
    @Test
    fun `an Apple Music source moves to its owned Spotify copy — a followed one stays`() = runBlocking {
        for (owner in listOf("me", "someone-else")) {
            val mock = MockEngine { req ->
                val path = req.url.encodedPath
                val body = when {
                    req.method != HttpMethod.Get -> """{"snapshot_id":"s"}"""
                    path == "/v1/me" -> """{"id":"me","display_name":"Me"}"""
                    path == "/v1/me/playlists" ->
                        """{"items":[{"id":"sp1","name":"Rolling Stone","owner":{"id":"$owner"},"collaborative":false,""" +
                            """"description":"","snapshot_id":"snap-1","tracks":{"total":1}}],"total":1,"offset":0,"limit":50}"""
                    else -> """{"items":[],"total":0,"offset":0,"limit":100}"""
                }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val spotify = SpotifySyncProvider(SpotifyClient(HttpClient(mock) { install(ContentNegotiation) { json(json) } }, auth))
            val appleMusic = object : com.parachord.shared.sync.SyncProvider {
                override val id = "applemusic"
                override val displayName = "Apple Music"
                override val features = com.parachord.shared.sync.ProviderFeatures(
                    snapshots = com.parachord.shared.sync.SnapshotKind.DateString, sourceRank = 2, descriptionFixedAtCreate = true)
                override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?) = emptyList<com.parachord.shared.sync.SyncedPlaylist>()
                override suspend fun fetchPlaylistTracks(externalPlaylistId: String) = emptyList<PlaylistTrack>()
                override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
                override suspend fun createPlaylist(name: String, description: String?) = com.parachord.shared.sync.RemoteCreated("x", null)
                override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? = null
                override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
                override suspend fun deletePlaylist(externalPlaylistId: String) = com.parachord.shared.sync.DeleteResult.Success
            }
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
            val db = ParachordDb(driver)
            val playlistDao = PlaylistDao(db)
            val playlistTrackDao = PlaylistTrackDao(db)
            val linkDao = SyncPlaylistLinkDao(db)
            val sourceDao = SyncPlaylistSourceDao(db)
            val syncSourceDao = SyncSourceDao(db)
            val id = "applemusic-p.1"
            playlistDao.insert(Playlist(id = id, name = "Rolling Stone", trackCount = 2, createdAt = 1, updatedAt = 1, spotifyId = "sp1"))
            playlistTrackDao.insertAll((0 until 2).map { PlaylistTrack(playlistId = id, position = it, trackTitle = "Song $it", trackArtist = "Artist") })
            sourceDao.upsert(localPlaylistId = id, providerId = "applemusic", externalId = "p.1", snapshotId = null, ownerId = null)
            linkDao.upsertWithSnapshot(localPlaylistId = id, providerId = "spotify", externalId = "sp1", snapshotId = "snap-1")
            syncSourceDao.insert(com.parachord.shared.model.SyncSource(itemId = id, itemType = "playlist", providerId = "spotify", externalId = "sp1", syncedAt = 1))
            val engine = SyncEngine(
                db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
                playlistDao = playlistDao, playlistTrackDao = playlistTrackDao, syncSourceDao = syncSourceDao,
                syncPlaylistLinkDao = linkDao, syncPlaylistSourceDao = sourceDao,
                syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
                trackProviderIdCacheDao = TrackProviderIdCacheDao(db), settingsStore = Settings(),
                providers = listOf(spotify, appleMusic), tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
            )
            engine.syncAll()

            if (owner == "me") {
                assertEquals(null, playlistDao.getById(id))
                assertEquals("spotify", sourceDao.selectForLocal("spotify-sp1")?.providerId)
                assertEquals("p.1", linkDao.selectForLink("spotify-sp1", "applemusic")?.externalId)
                assertEquals(2, playlistTrackDao.getByPlaylistIdSync("spotify-sp1").size)
            } else {
                assertEquals("a followed Spotify playlist is never made the source", "applemusic", sourceDao.selectForLocal(id)?.providerId)
            }
        }
    }

    private class Settings(
        private val channels: Map<String, Set<String>> = emptyMap(),
        private val push: Boolean = false,
    ) : SyncSettingsProvider {
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true,
            syncTracks = false,
            syncAlbums = false,
            syncArtists = false,
            syncPlaylists = true,
            pushLocalPlaylists = push,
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
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = channels[localPlaylistId]
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {}
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }
}
