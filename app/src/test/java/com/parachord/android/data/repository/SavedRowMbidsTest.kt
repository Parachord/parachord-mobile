package com.parachord.android.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.store.KvStore
import com.parachord.shared.sync.SyncEngine
import com.russhwolf.settings.MapSettings
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A saved album keeps its release-group id and a saved artist its MBID (#1043, desktop parachord#1824). */
class SavedRowMbidsTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
    private val db = ParachordDb(driver)
    private val albumDao = AlbumDao(db)
    private val artistDao = ArtistDao(db)
    private val repo = LibraryRepository(
        trackDao = TrackDao(db, driver), albumDao = albumDao, artistDao = artistDao,
        playlistDao = PlaylistDao(db), playlistTrackDao = PlaylistTrackDao(db),
        syncEngine = mockk<SyncEngine>(relaxed = true),
        syncPlaylistLinkDao = SyncPlaylistLinkDao(db), syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
        mbidEnrichTrack = { _, _, _ -> }, mbidEnrichBatch = {},
        tombstones = mockk(relaxed = true), kv = KvStore(MapSettings()),
    )
    private val group = "5d2b2a2c-0f3e-4a6b-9a55-2b9c1d6e7f80"
    private val artistMbid = "b10bbbfc-cf9e-42e0-be17-e2c3e1d2600d"

    @Test
    fun `a saved album keeps its release group id`() = runBlocking {
        repo.addAlbumToCollection(Album(id = "album-1", title = "T", artist = "A", releaseGroupMbid = group))
        assertEquals(group, albumDao.getById("album-1")?.releaseGroupMbid)
    }

    @Test
    fun `a saved album with a bad id keeps none`() = runBlocking {
        repo.addAlbumToCollection(Album(id = "album-2", title = "T2", artist = "A", releaseGroupMbid = "album-2"))
        assertNull(albumDao.getById("album-2")?.releaseGroupMbid)
    }

    @Test
    fun `a saved artist keeps its MBID`() = runBlocking {
        repo.addArtistToCollection(Artist(id = "manual-1", name = "Phoebe Bridgers", mbid = artistMbid))
        assertEquals(artistMbid, artistDao.getByName("Phoebe Bridgers").first()?.mbid)
    }

    @Test
    fun `a saved artist with no MBID keeps none`() = runBlocking {
        repo.addArtistToCollection(Artist(id = "manual-2", name = "Big Thief"))
        assertNull(artistDao.getByName("Big Thief").first()?.mbid)
    }
}
