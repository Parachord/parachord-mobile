package com.parachord.android.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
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
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.sync.DeleteResult
import com.parachord.shared.sync.PlaylistSyncMode
import com.parachord.shared.sync.ProviderFeatures
import com.parachord.shared.sync.ProviderPlaylistSelection
import com.parachord.shared.sync.RemoteCreated
import com.parachord.shared.sync.SnapshotKind
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.SyncProvider
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.SyncSettingsProvider
import com.parachord.shared.sync.SyncedAlbum
import com.parachord.shared.sync.SyncedArtist
import com.parachord.shared.sync.SyncedPlaylist
import com.parachord.shared.sync.TombstoneKind
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A removed album or artist stays removed through the real [SyncEngine.syncAll]
 * (#1037, desktop parachord#1815 / #1819), whether or not the service removed it:
 * Apple Music can't unsave an album, and a failed Spotify call leaves it saved.
 */
class CollectionTombstonesSyncTest {

    private class Harness(val pid: String) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val albumDao = AlbumDao(db)
        val artistDao = ArtistDao(db)
        val provider = FakeProvider(pid)
        val albumStore = InMemoryTombstoneStore()
        val artistStore = InMemoryTombstoneStore()
        val tombstones = TrackTombstoneService(
            InMemoryTombstoneStore(),
            mapOf(TombstoneKind.ALBUMS to albumStore, TombstoneKind.ARTISTS to artistStore),
        )
        val engine = SyncEngine(
            db = db, driver = driver, trackDao = TrackDao(db, driver),
            albumDao = albumDao, artistDao = artistDao,
            playlistDao = PlaylistDao(db), playlistTrackDao = PlaylistTrackDao(db),
            syncSourceDao = SyncSourceDao(db),
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = Settings(pid), providers = listOf(provider),
            tombstones = tombstones,
        )
        val repo = LibraryRepository(
            trackDao = TrackDao(db, driver), albumDao = albumDao, artistDao = artistDao,
            playlistDao = PlaylistDao(db), playlistTrackDao = PlaylistTrackDao(db),
            syncEngine = engine,
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
            mbidEnrichTrack = { _, _, _ -> }, mbidEnrichBatch = {},
            tombstones = tombstones,
        )
        fun albumIds() = runBlocking { albumDao.getAll().first().map { it.id } }
        fun artistIds() = runBlocking { artistDao.getAll().first().map { it.id } }
    }

    private class FakeProvider(override val id: String) : SyncProvider {
        override val displayName = "Fake"
        override val features = ProviderFeatures(snapshots = SnapshotKind.None)
        var albums: List<SyncedAlbum> = emptyList()
        var artists: List<SyncedArtist> = emptyList()
        /** Like Apple Music: a removal the service doesn't carry out. */
        var removeFails = false
        val removedAlbums = mutableListOf<String>()
        val unfollowed = mutableListOf<String>()
        override suspend fun fetchAlbums(localCount: Int, latestExternalId: String?, onProgress: ((current: Int, total: Int) -> Unit)?) = albums
        override suspend fun fetchArtists(localCount: Int, onProgress: ((current: Int, total: Int) -> Unit)?) = artists
        override suspend fun removeAlbums(externalIds: List<String>) {
            if (removeFails) throw IllegalStateException("not supported")
            removedAlbums += externalIds
        }
        override suspend fun unfollowArtists(externalIds: List<String>) {
            if (removeFails) throw IllegalStateException("offline")
            unfollowed += externalIds
        }
        override suspend fun fetchTracks(localCount: Int, latestExternalId: String?, onProgress: ((current: Int, total: Int) -> Unit)?) = null
        override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?) = emptyList<SyncedPlaylist>()
        override suspend fun fetchPlaylistTracks(externalPlaylistId: String) = emptyList<PlaylistTrack>()
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
        override suspend fun createPlaylist(name: String, description: String?) = RemoteCreated(externalId = "x", snapshotId = null)
        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? = null
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }

    private class Settings(private val pid: String) : SyncSettingsProvider {
        private var dataVersion = 5
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true, syncTracks = false, syncAlbums = true, syncArtists = true,
            syncPlaylists = false, pushLocalPlaylists = false,
        )
        override suspend fun getEnabledSyncProviders() = setOf(pid)
        override suspend fun getSyncCollectionsForProvider(providerId: String) =
            if (providerId == pid) setOf("albums", "artists") else emptySet()
        override suspend fun getSyncDataVersion() = dataVersion
        override suspend fun setSyncDataVersion(version: Int) { dataVersion = version }
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) = ProviderPlaylistSelection(PlaylistSyncMode.ALL)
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

    private fun amAlbum(ext: String) = SyncedAlbum(
        Album(id = "applemusic-$ext", title = "Kid A", artist = "Radiohead", addedAt = 1_000), spotifyId = ext, addedAt = 1_000,
    )
    private fun amArtist(ext: String) = SyncedArtist(Artist(id = "applemusic-$ext", name = "Radiohead", addedAt = 1_000), spotifyId = ext)

    @Test
    fun `an album the service keeps stays removed after the next sync`() = runBlocking {
        val h = Harness("applemusic")
        h.provider.albums = listOf(amAlbum("l.kida"))
        h.provider.removeFails = true
        h.engine.syncAll()
        assertEquals(listOf("applemusic-l.kida"), h.albumIds())

        h.repo.deleteAlbumWithSync(h.albumDao.getById("applemusic-l.kida")!!)
        h.engine.syncAll()

        assertEquals("the service still has it, but it isn't brought back", emptyList<String>(), h.albumIds())
        assertEquals(setOf("l.kida"), h.albumStore.read()["applemusic"]?.keys)
    }

    @Test
    fun `an artist whose unfollow failed stays removed after the next sync`() = runBlocking {
        val h = Harness("applemusic")
        h.provider.artists = listOf(amArtist("r.1"))
        h.provider.removeFails = true
        h.engine.syncAll()
        assertEquals(listOf("applemusic-r.1"), h.artistIds())

        h.repo.deleteArtistWithSync(h.artistDao.getById("applemusic-r.1")!!)
        h.engine.syncAll()

        assertEquals(emptyList<String>(), h.artistIds())
        assertEquals(setOf("r.1"), h.artistStore.read()["applemusic"]?.keys)
    }

    @Test
    fun `the marker is written before the service is asked`() = runBlocking {
        val h = Harness("applemusic")
        h.provider.albums = listOf(amAlbum("l.kida"))
        h.engine.syncAll()
        h.repo.deleteAlbumWithSync(h.albumDao.getById("applemusic-l.kida")!!)
        assertEquals(listOf("l.kida"), h.provider.removedAlbums)
        assertEquals(setOf("l.kida"), h.albumStore.read()["applemusic"]?.keys)
    }

    @Test
    fun `saving the album again lets the sync bring it back`() = runBlocking {
        val h = Harness("applemusic")
        h.provider.albums = listOf(amAlbum("l.kida"))
        h.provider.removeFails = true
        h.engine.syncAll()
        val album = h.albumDao.getById("applemusic-l.kida")!!
        h.repo.deleteAlbumWithSync(album)
        h.engine.syncAll()

        h.repo.addAlbumToCollection(album)
        assertEquals(null, h.albumStore.read()["applemusic"])
        h.engine.syncAll()
        assertEquals(listOf("applemusic-l.kida"), h.albumIds())
    }

    @Test
    fun `following the artist again clears its marker`() = runBlocking {
        val h = Harness("applemusic")
        h.provider.artists = listOf(amArtist("r.1"))
        h.provider.removeFails = true
        h.engine.syncAll()
        val artist = h.artistDao.getById("applemusic-r.1")!!
        h.repo.deleteArtistWithSync(artist)

        h.repo.addArtistToCollection(artist)
        assertEquals(null, h.artistStore.read()["applemusic"])
    }
}
