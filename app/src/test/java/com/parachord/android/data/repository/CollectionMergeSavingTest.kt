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
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.library.HiddenLocalAlbums
import com.parachord.shared.model.Album
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.store.KvStore
import com.parachord.shared.sync.SyncEngine
import com.russhwolf.settings.MapSettings
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The saving side of the Collection merge (#713): saving an album recognises a
 * saved copy and brings a hidden local album back; un-hearting a merged song
 * also clears the hearted file it stands for.
 */
class CollectionMergeSavingTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
    private val db = ParachordDb(driver)
    private val trackDao = TrackDao(db, driver)
    private val albumDao = AlbumDao(db)
    private val kv = KvStore(MapSettings())

    private val repo = LibraryRepository(
        trackDao = trackDao,
        albumDao = albumDao,
        artistDao = ArtistDao(db),
        playlistDao = PlaylistDao(db),
        playlistTrackDao = PlaylistTrackDao(db),
        syncEngine = mockk<SyncEngine>(relaxed = true),
        syncPlaylistLinkDao = SyncPlaylistLinkDao(db),
        syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
        mbidEnrichTrack = { _, _, _ -> },
        mbidEnrichBatch = {},
        tombstones = mockk(relaxed = true),
        kv = kv,
    )

    private fun album(title: String, artist: String) =
        Album(id = CollectionLibrary.collectionAlbumId(title, artist), title = title, artist = artist)

    @Test
    fun `saving X while X - EP is saved writes nothing`() = runBlocking {
        albumDao.insert(album("Anything - EP", "Phoebe Bridgers").copy(addedAt = 5))
        assertFalse(repo.addAlbumToCollection(album("Anything", "Phoebe Bridgers")))
        assertEquals(listOf("Anything - EP"), albumDao.getAll().first().map { it.title })
    }

    @Test
    fun `another edition still saves`() = runBlocking {
        albumDao.insert(album("Anything", "Phoebe Bridgers").copy(addedAt = 5))
        assertTrue(repo.addAlbumToCollection(album("Anything (Deluxe)", "Phoebe Bridgers")))
        assertEquals(2, albumDao.getAll().first().size)
    }

    @Test
    fun `saving an album clears its hide`() = runBlocking {
        HiddenLocalAlbums.hide(kv, "portishead:dummy")
        HiddenLocalAlbums.hide(kv, "air:moonsafari")
        assertTrue(repo.addAlbumToCollection(album("Dummy", "Portishead")))
        assertEquals(setOf("air:moonsafari"), HiddenLocalAlbums.read(kv))
    }

    @Test
    fun `un-hearting a merged song also clears the hearted file`() = runBlocking {
        val savedRow = Track(id = "spotify-r", title = "Roads", artist = "Portishead", album = "Dummy", resolver = "spotify", addedAt = 2)
        val heartedFile = Track(
            id = "local-1", title = "Roads", artist = "Portishead", album = "Dummy",
            resolver = "localfiles", sourceUrl = "content://x/1", inCollection = true, addedAt = 1,
        )
        val otherFile = Track(
            id = "local-2", title = "Roads", artist = "Portishead", album = "Third",
            resolver = "localfiles", sourceUrl = "content://x/2", inCollection = true, addedAt = 1,
        )
        trackDao.insert(savedRow)
        trackDao.insert(heartedFile)
        trackDao.insert(otherFile)

        // The merged row is the saved record (its id), file tags filled in.
        assertTrue(repo.removeFromCollection(savedRow.copy(trackNumber = 3)))

        assertNull(trackDao.getById("spotify-r"))
        assertFalse(trackDao.getById("local-1")!!.inCollection)
        // Another album's file isn't the same song.
        assertTrue(trackDao.getById("local-2")!!.inCollection)
    }
}
