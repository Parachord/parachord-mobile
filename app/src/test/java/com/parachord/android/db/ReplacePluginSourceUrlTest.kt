package com.parachord.android.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.playback.SavedPluginSources
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** A dead plug-in placeholder on saved rows is swapped for the new id, and nothing else changes. */
class ReplacePluginSourceUrlTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
    private val db = ParachordDb(driver)
    private val trackDao = TrackDao(db, driver)
    private val playlistTrackDao = PlaylistTrackDao(db)
    private val playlists = PlaylistDao(db)
    private val saved = SavedPluginSources(trackDao, playlistTrackDao)

    private fun track(id: String, resolver: String, url: String) = Track(
        id = id, title = "T$id", artist = "A", album = "Al", duration = 1234L,
        sourceUrl = url, resolver = resolver, isrc = "ISRC$id", addedAt = 99L,
    )

    private fun row(pl: String, pos: Int, resolver: String, url: String) = PlaylistTrack(
        playlistId = pl, position = pos, trackTitle = "T$pos", trackArtist = "A",
        trackAlbum = "Al", trackDuration = 4321L, trackSourceUrl = url, trackResolver = resolver,
        trackIsrc = "I$pos", addedAt = 7L,
    )

    @Test
    fun `swaps the placeholder on tracks and playlist rows and nothing else`() = runBlocking {
        playlists.insert(Playlist(id = "p1", name = "P1"))
        playlists.insert(Playlist(id = "p2", name = "P2"))
        trackDao.insert(track("t1", "subsonic", "subsonic:track:old"))
        trackDao.insert(track("t2", "plex", "plex:track:old"))
        playlistTrackDao.insertAll(listOf(row("p1", 0, "subsonic", "subsonic:track:old"), row("p1", 1, "subsonic", "subsonic:track:other")))
        playlistTrackDao.insertAll(listOf(row("p2", 0, "subsonic", "subsonic:track:old")))

        val t1 = trackDao.getById("t1")!!
        val t2 = trackDao.getById("t2")!!
        val p1 = playlistTrackDao.getByPlaylistIdSync("p1")
        val p2 = playlistTrackDao.getByPlaylistIdSync("p2")

        saved.replace("subsonic", "old", "new")

        assertEquals(t1.copy(sourceUrl = "subsonic:track:new"), trackDao.getById("t1"))
        assertEquals(t2, trackDao.getById("t2"))
        assertEquals(
            listOf(p1[0].copy(trackSourceUrl = "subsonic:track:new"), p1[1]),
            playlistTrackDao.getByPlaylistIdSync("p1"),
        )
        assertEquals(
            listOf(p2[0].copy(trackSourceUrl = "subsonic:track:new")),
            playlistTrackDao.getByPlaylistIdSync("p2"),
        )
    }

    @Test
    fun `does nothing when the ids match or either is blank`() = runBlocking {
        trackDao.insert(track("t1", "subsonic", "subsonic:track:old"))
        saved.replace("subsonic", "old", "old")
        saved.replace("subsonic", "", "new")
        saved.replace("subsonic", "old", " ")
        assertEquals("subsonic:track:old", trackDao.getById("t1")!!.sourceUrl)
    }
}
