package com.parachord.android.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The four file tags (#713) survive a save and a read. */
class TrackTagColumnsTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
    private val dao = TrackDao(ParachordDb(driver), driver)

    @Test
    fun `the four tags round-trip`() = runBlocking {
        dao.insert(Track(id = "t1", title = "A", artist = "B", fileAlbumArtist = "Various Artists",
            discNumber = 2, trackNumber = 5, year = 1999))
        val back = dao.getAllOnce().single()
        assertEquals("Various Artists", back.fileAlbumArtist)
        assertEquals(2, back.discNumber)
        assertEquals(5, back.trackNumber)
        assertEquals(1999, back.year)
    }

    @Test
    fun `tags default to null`() = runBlocking {
        dao.insertAll(listOf(Track(id = "t2", title = "A", artist = "B")))
        val back = dao.getAllOnce().single()
        assertNull(back.fileAlbumArtist); assertNull(back.discNumber)
        assertNull(back.trackNumber); assertNull(back.year)
    }
}
