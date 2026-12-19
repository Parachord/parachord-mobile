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
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.sync.SyncEngine
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1013: the heart, saving and unloving go by the recording, not the name, against a real database. */
class SameSongHeartTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
    private val db = ParachordDb(driver)
    private val trackDao = TrackDao(db, driver)
    private val pushed = mutableListOf<String>()
    private val unloved = mutableListOf<String>()
    private val unsynced = mutableListOf<String>()
    private val syncEngine = mockk<SyncEngine>(relaxed = true).also {
        coEvery { it.onTrackRemoved(any()) } answers { unsynced += firstArg<Track>().id }
    }

    private val repo = LibraryRepository(
        trackDao = trackDao,
        albumDao = AlbumDao(db),
        artistDao = ArtistDao(db),
        playlistDao = PlaylistDao(db),
        playlistTrackDao = PlaylistTrackDao(db),
        syncEngine = syncEngine,
        syncPlaylistLinkDao = SyncPlaylistLinkDao(db),
        syncPlaylistSourceDao = SyncPlaylistSourceDao(db),
        mbidEnrichTrack = { _, _, _ -> },
        mbidEnrichBatch = {},
        tombstones = mockk(relaxed = true),
        pushLovedTrack = { pushed += it.id },
        lovedTrackRemoved = { unloved += it.id },
    )

    private val album = Track(id = "spotify-1", title = "Drone", artist = "FIDLAR", album = "Too", duration = 407_000, spotifyId = "1", addedAt = 5)
    private val ep = Track(id = "q-ep", title = "Drone", artist = "FIDLAR", album = "Early EP", duration = 215_000)
    private val single = Track(id = "q-single", title = "Drone (Single Version)", artist = "FIDLAR", album = "Drone", duration = 406_000)

    private fun loved(t: Track) = runBlocking { repo.isTrackInCollection(t).first() }
    private fun ids() = runBlocking { trackDao.getAll().first().map { it.id }.toSet() }

    @Test
    fun `the heart is off for a version that is not saved and on for the same recording`() = runBlocking {
        trackDao.insert(album)
        assertFalse(loved(ep))
        assertTrue(loved(single))
    }

    @Test
    fun `saving another version adds it`() = runBlocking {
        trackDao.insert(album)
        repo.addToCollection(ep)
        assertEquals(setOf("spotify-1", "q-ep"), ids())
        assertEquals(listOf("q-ep"), pushed)
    }

    @Test
    fun `saving the same recording again writes and sends nothing`() = runBlocking {
        trackDao.insert(album)
        repo.addToCollection(single)
        assertEquals(setOf("spotify-1"), ids())
        assertEquals(5L, trackDao.getById("spotify-1")!!.addedAt)
        assertTrue(pushed.isEmpty())
    }

    @Test
    fun `unloving clears every copy with its sync and love marks and leaves other versions`() = runBlocking {
        trackDao.insert(album)
        trackDao.insert(single.copy(id = "applemusic-2"))
        trackDao.insert(ep)
        assertTrue(repo.removeFromCollection(single))

        assertEquals(setOf("q-ep"), ids())
        assertFalse(loved(single))
        assertTrue(loved(ep))
        assertEquals(setOf("spotify-1", "applemusic-2"), unloved.toSet())
        assertEquals(setOf("spotify-1", "applemusic-2"), unsynced.toSet())
    }

    @Test
    fun `removing a Collection row leaves the other copy`() = runBlocking {
        trackDao.insert(album)
        trackDao.insert(single.copy(id = "applemusic-2"))
        assertTrue(repo.removeCollectionRow(album))

        assertEquals(setOf("applemusic-2"), ids())
        assertEquals(listOf("spotify-1"), unsynced)
        assertFalse(repo.removeCollectionRow(album))
    }
}
