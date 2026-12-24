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
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.sync.CollectionPush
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
import com.parachord.shared.sync.SyncedPlaylist
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hearting a song here reaches the services that sync songs, and a removal
 * reaches only those (#1036, desktop parachord#1814), through the real
 * [LibraryRepository] and [SyncEngine].
 */
class SongSavesReachServicesTest {

    private class Harness(pid: String = "fakeprov") {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val trackDao = TrackDao(db, driver)
        val sources = SyncSourceDao(db)
        val provider = FakeProvider(pid)
        val settings = Settings(pid)
        val trackStore = InMemoryTombstoneStore()
        val tombstones = TrackTombstoneService(trackStore)
        val engine = SyncEngine(
            db = db, driver = driver, trackDao = trackDao,
            albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = PlaylistDao(db), playlistTrackDao = PlaylistTrackDao(db),
            syncSourceDao = sources,
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = settings, providers = listOf(provider),
            tombstones = tombstones,
        )
        val repo = LibraryRepository(
            trackDao = trackDao, albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = PlaylistDao(db), playlistTrackDao = PlaylistTrackDao(db),
            syncEngine = engine,
            syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
            mbidEnrichTrack = { _, _, _ -> }, mbidEnrichBatch = {},
            tombstones = tombstones,
        )

        /** The send after a save runs in the background: wait for it. */
        suspend fun awaitMark(trackId: String, providerId: String = provider.id) {
            repeat(200) {
                if (sources.get(trackId, "track", providerId) != null) return
                delay(10)
            }
        }
    }

    private class FakeProvider(override val id: String) : SyncProvider {
        override val displayName = "Fake"
        override val features = ProviderFeatures(snapshots = SnapshotKind.None)
        var saveFails = false
        val saved = mutableListOf<String>()
        val removed = mutableListOf<String>()
        override fun nativeTrackId(track: Track): String? = track.spotifyId
        override suspend fun saveTracks(externalIds: List<String>) {
            if (saveFails) throw IllegalStateException("offline")
            saved += externalIds
        }
        override suspend fun removeTracks(externalIds: List<String>) { removed += externalIds }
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
        var enabledProviders = setOf(pid)
        var kinds = setOf("tracks")
        var marked = false
        private var dataVersion = 5
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true, syncTracks = true, syncAlbums = false, syncArtists = false,
            syncPlaylists = false, pushLocalPlaylists = false,
        )
        override suspend fun getEnabledSyncProviders() = enabledProviders
        override suspend fun getSyncCollectionsForProvider(providerId: String) = if (providerId == pid) kinds else emptySet()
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
        override suspend fun getEarlierSavesMarked(): Boolean = marked
        override suspend fun setEarlierSavesMarked() { marked = true }
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }

    private fun song(id: String = "t1", spotifyId: String? = "sp1") =
        Track(id = id, title = "Idioteque", artist = "Radiohead", spotifyId = spotifyId)

    @Test
    fun `a heart is sent to the service and marked`() = runBlocking {
        val h = Harness()
        h.repo.addToCollection(song())
        h.awaitMark("t1")

        assertEquals(listOf("sp1"), h.provider.saved)
        assertEquals("sp1", h.sources.get("t1", "track", h.provider.id)?.externalId)
        assertNotNull("saved here", h.sources.get("t1", "track", CollectionPush.MANUAL))
    }

    @Test
    fun `a song already saved sends nothing`() = runBlocking {
        val h = Harness()
        h.repo.addToCollection(song())
        h.awaitMark("t1")
        h.repo.addToCollection(song(id = "t1-copy"))
        delay(100)
        assertEquals(listOf("sp1"), h.provider.saved)
    }

    @Test
    fun `a paused service gets the song at the next sync after it resumes`() = runBlocking {
        val h = Harness()
        h.settings.enabledProviders = emptySet()
        h.repo.addToCollection(song())
        delay(100)
        assertTrue("paused: nothing sent", h.provider.saved.isEmpty())

        h.settings.enabledProviders = setOf(h.provider.id)
        h.engine.syncAll()
        assertEquals(listOf("sp1"), h.provider.saved)
        assertNotNull(h.sources.get("t1", "track", h.provider.id))
    }

    @Test
    fun `a service with songs switched off gets nothing`() = runBlocking {
        val h = Harness()
        h.settings.kinds = setOf("albums")
        h.repo.addToCollection(song())
        h.engine.syncAll()
        assertTrue(h.provider.saved.isEmpty())
    }

    @Test
    fun `a failed save leaves no mark and the next sync sends it`() = runBlocking {
        val h = Harness()
        h.provider.saveFails = true
        h.repo.addToCollection(song())
        delay(100)
        assertNull(h.sources.get("t1", "track", h.provider.id))

        h.provider.saveFails = false
        h.engine.syncAll()
        assertEquals(listOf("sp1"), h.provider.saved)
        assertNotNull(h.sources.get("t1", "track", h.provider.id))
    }

    @Test
    fun `an earlier heart is marked once and sent at the next sync`() = runBlocking {
        val h = Harness()
        h.trackDao.insert(song().copy(inCollection = true, addedAt = 5))
        h.engine.syncAll()
        assertEquals(listOf("sp1"), h.provider.saved)
        assertTrue(h.settings.marked)

        // A later row with no record (an imported love) isn't marked by later syncs.
        h.trackDao.insert(song(id = "t2", spotifyId = "sp2").copy(inCollection = true, addedAt = 6))
        h.engine.syncAll()
        assertEquals(listOf("sp1"), h.provider.saved)
    }

    @Test
    fun `a removal while the service is paused isn't sent but stays removed`() = runBlocking {
        val h = Harness()
        h.repo.addToCollection(song())
        h.awaitMark("t1")
        h.settings.enabledProviders = emptySet()

        h.repo.removeFromCollection(h.trackDao.getById("t1")!!)

        assertTrue("paused: not removed there", h.provider.removed.isEmpty())
        assertEquals(setOf("sp1"), h.trackStore.read()[h.provider.id]?.keys)
    }

    @Test
    fun `a removal reaches a service that syncs songs`() = runBlocking {
        val h = Harness()
        h.repo.addToCollection(song())
        h.awaitMark("t1")
        h.repo.removeFromCollection(h.trackDao.getById("t1")!!)
        assertEquals(listOf("sp1"), h.provider.removed)
    }
}
