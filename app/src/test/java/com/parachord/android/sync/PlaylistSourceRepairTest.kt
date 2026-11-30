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
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.SyncSource
import com.parachord.shared.sync.DeleteResult
import com.parachord.shared.sync.ListenBrainzSyncProvider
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #884 step 3: a playlist whose source is really its own copy moves to the
 * source under the source's id, and an existing copy is marked with its source.
 */
class PlaylistSourceRepairTest {

    private val mbid = "1b2c3d4e-0000-4000-8000-000000000001"

    private class Service(
        override val id: String,
        override val displayName: String,
        rank: Int,
        fixed: Boolean = false,
        private val url: (String) -> String? = { null },
        private val idIn: (String) -> String? = { null },
    ) : SyncProvider {
        var remotes: List<SyncedPlaylist> = emptyList()
        val detailWrites = mutableListOf<Triple<String, String?, String?>>()
        override val features = ProviderFeatures(snapshots = SnapshotKind.DateString, sourceRank = rank, descriptionFixedAtCreate = fixed)
        override fun playlistUrl(externalId: String) = url(externalId)
        override fun playlistIdFromUrl(url: String) = idIn(url)
        override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?) = remotes
        override suspend fun fetchPlaylistTracks(externalPlaylistId: String) = emptyList<PlaylistTrack>()
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
        override suspend fun createPlaylist(name: String, description: String?) = RemoteCreated("new", null)
        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? = null
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {
            detailWrites += Triple(externalPlaylistId, name, description)
        }
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }

    private val am = Service("applemusic", "Apple Music", 2, fixed = true)
    private val lb = Service("listenbrainz", "ListenBrainz", 3,
        url = { ListenBrainzSyncProvider.playlistUrlFor(it) }, idIn = { ListenBrainzSyncProvider.playlistIdIn(it) })

    private inner class Harness(enabled: Set<String>) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val syncSourceDao = SyncSourceDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val settings = Settings(enabled)
        val engine = SyncEngine(
            db = db, driver = driver,
            trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = playlistDao, playlistTrackDao = playlistTrackDao,
            syncSourceDao = syncSourceDao, syncPlaylistLinkDao = linkDao,
            syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db),
            syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = settings,
            providers = listOf(am, lb),
            tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )

        /** A playlist pulled from [providerId] with a mirror on [mirrorProvider]. */
        suspend fun seed(id: String, providerId: String, externalId: String, mirrorProvider: String, mirrorId: String) {
            playlistDao.insert(Playlist(id = id, name = "Road Trip", description = "Road songs", trackCount = 1,
                createdAt = 1_000L, updatedAt = 1_000L, lastModified = 1_000L, snapshotId = null))
            playlistTrackDao.insertAll(listOf(PlaylistTrack(playlistId = id, position = 0, trackTitle = "Song", trackArtist = "A")))
            sourceDao.upsert(id, providerId, externalId, "s1", null, 1_000L)
            syncSourceDao.insert(SyncSource(itemId = id, itemType = "playlist", providerId = providerId, externalId = externalId, syncedAt = 1_000L))
            linkDao.upsertWithSnapshot(localPlaylistId = id, providerId = mirrorProvider, externalId = mirrorId, snapshotId = "m1")
            syncSourceDao.insert(SyncSource(itemId = id, itemType = "playlist", providerId = mirrorProvider, externalId = mirrorId, syncedAt = 1_000L))
        }
    }

    private class Settings(private val enabled: Set<String>) : SyncSettingsProvider {
        private var dataVersion = 5
        val channels = mutableMapOf<String, Set<String>>()
        override suspend fun getSyncSettings() = SyncSettings(enabled = false, syncTracks = false, syncAlbums = false,
            syncArtists = false, syncPlaylists = true, pushLocalPlaylists = false)
        override suspend fun getEnabledSyncProviders() = enabled
        override suspend fun getSyncCollectionsForProvider(providerId: String) =
            if (providerId in enabled) setOf("playlists") else emptySet()
        override suspend fun getSyncDataVersion() = dataVersion
        override suspend fun setSyncDataVersion(version: Int) { dataVersion = version }
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) = ProviderPlaylistSelection(PlaylistSyncMode.ALL)
        override suspend fun setPlaylistSelection(providerId: String, selection: ProviderPlaylistSelection) {}
        override suspend fun getPullPlaylists(providerId: String): Set<String> = emptySet()
        override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {}
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = channels[localPlaylistId]
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {
            if (channels == null) this.channels.remove(localPlaylistId) else this.channels[localPlaylistId] = channels
        }
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }

    private fun remote(provider: String, externalId: String, description: String?, owned: Boolean = true) = SyncedPlaylist(
        entity = Playlist(id = "$provider-$externalId", name = "Road Trip", description = description),
        spotifyId = externalId, snapshotId = "s1", trackCount = 1, isOwned = owned,
    )

    @Test
    fun `an Apple Music source whose marker names its ListenBrainz mirror moves to ListenBrainz — and stays`() = runBlocking {
        val h = Harness(setOf("applemusic"))
        h.seed("applemusic-p.1", "applemusic", "p.1", "listenbrainz", mbid)
        h.settings.channels["applemusic-p.1"] = setOf("applemusic", "listenbrainz")
        am.remotes = listOf(remote("applemusic", "p.1",
            "Road songs Synced by Parachord from ListenBrainz · https://listenbrainz.org/playlist/$mbid"))

        assertTrue(h.engine.syncAll().success)
        val newId = "listenbrainz-$mbid"
        assertNull("the old id is gone", h.playlistDao.getById("applemusic-p.1"))
        assertNotNull(h.playlistDao.getById(newId))
        assertEquals("its tracks moved", 1, h.playlistTrackDao.getByPlaylistIdSync(newId).size)
        assertEquals("listenbrainz", h.sourceDao.selectForLocal(newId)?.providerId)
        assertEquals("Apple Music is now its mirror", "p.1", h.linkDao.selectForLink(newId, "applemusic")?.externalId)
        assertNull(h.linkDao.selectForLink(newId, "listenbrainz"))
        assertEquals("its channels moved", setOf("applemusic", "listenbrainz"), h.settings.channels[newId])

        // The next sync's startup heal reads the id, which now names the source.
        assertTrue(h.engine.syncAll().success)
        assertEquals("listenbrainz", h.sourceDao.selectForLocal(newId)?.providerId)
        assertNull(h.playlistDao.getById("applemusic-p.1"))
    }

    @Test
    fun `an existing ListenBrainz copy is never marked or written`() = runBlocking {
        val h = Harness(setOf("listenbrainz"))
        h.seed("applemusic-p.1", "applemusic", "p.1", "listenbrainz", mbid)
        lb.remotes = listOf(remote("listenbrainz", mbid, null))

        assertTrue(h.engine.syncAll().success)
        assertEquals(emptyList<Any>(), lb.detailWrites)
        assertNotNull("nothing moved", h.playlistDao.getById("applemusic-p.1"))
    }


    @Test
    fun `a duplicate whose remote another playlist already holds as its copy isn't moved`() = runBlocking {
        val h = Harness(setOf("applemusic"))
        h.seed("applemusic-p.1", "applemusic", "p.1", "listenbrainz", mbid)
        // Another playlist, sourced elsewhere, already has p.1 as its copy.
        h.seed("listenbrainz-other", "listenbrainz", "other", "applemusic", "p.1")
        am.remotes = listOf(remote("applemusic", "p.1",
            "Road songs Synced by Parachord from ListenBrainz · https://listenbrainz.org/playlist/$mbid"))

        assertTrue(h.engine.syncAll().success)
        assertNotNull(h.playlistDao.getById("applemusic-p.1"))
        assertNull(h.playlistDao.getById("listenbrainz-$mbid"))
    }

}
