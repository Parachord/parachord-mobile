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
import com.parachord.shared.sync.DeleteResult
import com.parachord.shared.sync.ListenBrainzSyncProvider
import com.parachord.shared.sync.PlaylistSyncMode
import com.parachord.shared.sync.ProviderFeatures
import com.parachord.shared.sync.ProviderPlaylistSelection
import com.parachord.shared.sync.RemoteCreated
import com.parachord.shared.sync.SnapshotKind
import com.parachord.shared.sync.SpotifySyncProvider
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.SyncProvider
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.SyncSettingsProvider
import com.parachord.shared.sync.SyncedPlaylist
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #884 step 2 (desktop parachord#1707 / #1709): a copy mobile creates carries the
 * marker naming its source, and a pulled remote whose marker names a local
 * playlist links to it instead of coming in as a second playlist.
 */
class PlaylistCopyMarkerTest {

    private val mbid = "1b2c3d4e-0000-4000-8000-000000000001"

    /** A registered service with links, not syncing in these tests. */
    private class LinkService(override val id: String, override val displayName: String, rank: Int,
                              private val url: (String) -> String?, private val idIn: (String) -> String?) : SyncProvider {
        override val features = ProviderFeatures(snapshots = SnapshotKind.Opaque, sourceRank = rank)
        override fun playlistUrl(externalId: String) = url(externalId)
        override fun playlistIdFromUrl(url: String) = idIn(url)
        override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?) = emptyList<SyncedPlaylist>()
        override suspend fun fetchPlaylistTracks(externalPlaylistId: String) = emptyList<PlaylistTrack>()
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
        override suspend fun createPlaylist(name: String, description: String?) = RemoteCreated("x", null)
        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? = null
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }

    /** Apple Music as these tests see it: records what it's asked to create. */
    private class AppleMusic(private val remotes: List<SyncedPlaylist>) : SyncProvider {
        override val id = "applemusic"
        override val displayName = "Apple Music"
        override val features = ProviderFeatures(snapshots = SnapshotKind.DateString, sourceRank = 2)
        val created = mutableListOf<Pair<String, String?>>()
        override suspend fun searchForTrackId(title: String, artist: String, album: String?, isrc: String?): String? = null
        override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?) = remotes
        override suspend fun fetchPlaylistTracks(externalPlaylistId: String) = emptyList<PlaylistTrack>()
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
        override suspend fun createPlaylist(name: String, description: String?): RemoteCreated {
            created += name to description
            return RemoteCreated("p.new", null)
        }
        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? = null
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }

    private class Harness(am: AppleMusic, push: Boolean = true, channels: Map<String, Set<String>> = emptyMap()) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val engine = SyncEngine(
            db = db, driver = driver,
            trackDao = TrackDao(db, driver), albumDao = AlbumDao(db), artistDao = ArtistDao(db),
            playlistDao = playlistDao, playlistTrackDao = playlistTrackDao,
            syncSourceDao = SyncSourceDao(db), syncPlaylistLinkDao = linkDao,
            syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db),
            syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = Settings(push, channels),
            providers = listOf(
                LinkService("spotify", "Spotify", 1, { SpotifySyncProvider.playlistUrlFor(it) }, { SpotifySyncProvider.playlistIdIn(it) }),
                am,
                LinkService("listenbrainz", "ListenBrainz", 3, { ListenBrainzSyncProvider.playlistUrlFor(it) }, { ListenBrainzSyncProvider.playlistIdIn(it) }),
            ),
            tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )

        suspend fun seedSourced(id: String, name: String, providerId: String, externalId: String, description: String?) {
            playlistDao.insert(Playlist(id = id, name = name, description = description, trackCount = 1,
                createdAt = 1_000L, updatedAt = 1_000L, lastModified = 1_000L))
            playlistTrackDao.insertAll(listOf(
                PlaylistTrack(playlistId = id, position = 0, trackTitle = "Song", trackArtist = "A", trackAppleMusicId = "111"),
            ))
            sourceDao.upsert(id, providerId, externalId, null, null, 1_000L)
        }
    }

    private class Settings(private val push: Boolean, private val channels: Map<String, Set<String>>) : SyncSettingsProvider {
        private var dataVersion = 5
        override suspend fun getSyncSettings() = SyncSettings(enabled = false, syncTracks = false, syncAlbums = false,
            syncArtists = false, syncPlaylists = true, pushLocalPlaylists = push)
        override suspend fun getEnabledSyncProviders() = setOf("applemusic")
        override suspend fun getSyncCollectionsForProvider(providerId: String) =
            if (providerId == "applemusic") setOf("playlists") else emptySet()
        override suspend fun getSyncDataVersion() = dataVersion
        override suspend fun setSyncDataVersion(version: Int) { dataVersion = version }
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) = ProviderPlaylistSelection(PlaylistSyncMode.ALL)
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

    private fun remote(name: String, description: String?) = SyncedPlaylist(
        entity = Playlist(id = "applemusic-p.copy", name = name, description = description),
        spotifyId = "p.copy", snapshotId = "s1", trackCount = 1, isOwned = true,
    )

    @Test
    fun `an Apple Music copy of a Spotify playlist is created with the marker`() = runBlocking {
        val am = AppleMusic(emptyList())
        val h = Harness(am)
        h.seedSourced("spotify-abc", "Road Trip", "spotify", "abc", "Songs for the drive.")

        assertTrue(h.engine.syncAll().success)
        assertEquals(
            listOf("Road Trip" to "Songs for the drive. Synced by Parachord from Spotify · https://open.spotify.com/playlist/abc"),
            am.created,
        )
    }

    @Test
    fun `an Apple Music copy of a Subsonic link import names the plug-in`() = runBlocking {
        val am = AppleMusic(emptyList())
        val h = Harness(am, channels = mapOf("subsonic-import-1" to setOf("applemusic")))
        h.engine.pluginNameOf = { id -> if (id == "subsonic") "Subsonic" else null }
        h.playlistDao.insert(Playlist(id = "subsonic-import-1", name = "Server Mix", sourceUrl = "subsonic:playlist:42",
            trackCount = 1, createdAt = 1_000L, updatedAt = 1_000L, lastModified = 1_000L))
        h.playlistTrackDao.insertAll(listOf(
            PlaylistTrack(playlistId = "subsonic-import-1", position = 0, trackTitle = "Song", trackArtist = "A", trackAppleMusicId = "111"),
        ))

        assertTrue(h.engine.syncAll().success)
        assertEquals(listOf("Server Mix" to "Synced by Parachord from Subsonic"), am.created)
    }

    @Test
    fun `a pulled copy whose marker links a local playlist is linked to it under another name`() = runBlocking {
        val am = AppleMusic(listOf(remote("Road Trip", "Synced by Parachord from ListenBrainz · https://listenbrainz.org/playlist/$mbid")))
        val h = Harness(am)
        h.seedSourced("listenbrainz-$mbid", "Renamed here", "listenbrainz", mbid, null)

        assertTrue(h.engine.syncAll().success)
        assertEquals("p.copy", h.linkDao.selectForLink("listenbrainz-$mbid", "applemusic")?.externalId)
        assertNull("not imported as a second playlist", h.playlistDao.getById("applemusic-p.copy"))
        assertEquals("ListenBrainz stays its source", "listenbrainz", h.sourceDao.selectForLocal("listenbrainz-$mbid")?.providerId)
    }

    @Test
    fun `a pulled copy whose marker names another service is not absorbed by name`() = runBlocking {
        // The pull alone: the push's own name dedup (desktop's too) still links by name.
        val am = AppleMusic(listOf(remote("Road Trip", "Synced by Parachord from ListenBrainz")))
        val h = Harness(am, push = false)
        h.seedSourced("spotify-abc", "Road Trip", "spotify", "abc", null)

        assertTrue(h.engine.syncAll().success)
        assertTrue("the remote is imported as its own playlist", h.playlistDao.getById("applemusic-p.copy") != null)
        assertEquals("spotify", h.sourceDao.selectForLocal("spotify-abc")?.providerId)
    }
}
