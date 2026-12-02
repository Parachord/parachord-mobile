package com.parachord.shared.car

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CarVoiceTest {
    private val artistType = "vnd.android.cursor.item/artist"
    private val albumType = "vnd.android.cursor.item/album"
    private val audioType = "vnd.android.cursor.item/audio"

    private fun track(title: String, artist: String) = Track(id = "$artist-$title", title = title, artist = artist)
    private fun queue(vararg titles: String) =
        CatalogQueue(titles.map { track(it, "A") }, PlaybackContext(type = "artist", name = "A"))

    private fun voice(
        results: List<TrackSearchResult> = emptyList(),
        top: CatalogQueue? = null,
        album: CatalogQueue? = null,
        songs: List<Track> = emptyList(),
    ) = CarVoice(
        search = { _, _ -> results },
        artistTopSongs = { top },
        album = { _, _ -> album },
        songs = { songs },
    )

    @Test
    fun `blank query resumes`() {
        assertEquals(CarVoiceRequest.Resume, carVoiceRequest("", null, null, null, null))
        assertEquals(CarVoiceRequest.Resume, carVoiceRequest(null, null, null, null, null))
    }

    @Test
    fun `focus artist plays top songs`() = runTest {
        val request = carVoiceRequest("radiohead", artistType, "Radiohead", null, null)
        assertEquals(CarVoiceRequest.Artist("Radiohead"), request)
        val play = voice(top = queue("One", "Two")).play(request)
        assertEquals(listOf("One", "Two"), play?.tracks?.map { it.title })
        assertEquals(0, play?.startIndex)
    }

    @Test
    fun `focus album and focus song pick their requests`() {
        assertEquals(CarVoiceRequest.Album("OK Computer", "Radiohead"),
            carVoiceRequest("ok computer", albumType, "Radiohead", "OK Computer", null))
        assertEquals(CarVoiceRequest.Track("Creep", "Radiohead"),
            carVoiceRequest("creep", audioType, "Radiohead", null, "Creep"))
    }

    @Test
    fun `X by Y is a track`() {
        assertEquals(CarVoiceRequest.Track("Creep", "Radiohead", "Creep by Radiohead"), carVoiceRequest("Creep by Radiohead", null, null, null, null))
    }

    @Test
    fun `words equal to an artist play the artist`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "Creep", artist = "Radiohead", album = "Pablo Honey"),
        )
        val play = voice(results, top = queue("Top")).play(CarVoiceRequest.Words("radiohead"))
        assertEquals(listOf("Top"), play?.tracks?.map { it.title })
    }

    @Test
    fun `words equal to an album play the album`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "Airbag", artist = "Radiohead", album = "OK Computer"),
        )
        val play = voice(results, album = queue("Airbag", "Lucky")).play(CarVoiceRequest.Words("OK Computer"))
        assertEquals(listOf("Airbag", "Lucky"), play?.tracks?.map { it.title })
    }

    @Test
    fun `other words play the best track`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "Some Song", artist = "Someone", album = "Elsewhere"),
            TrackSearchResult(title = "Other", artist = "Else"),
        )
        val play = voice(results).play(CarVoiceRequest.Words("some song"))
        assertEquals(listOf("Some Song"), play?.tracks?.map { it.title })
    }

    @Test
    fun `nothing found plays nothing`() = runTest {
        assertNull(voice().play(CarVoiceRequest.Words("zzz")))
        assertNull(voice().play(CarVoiceRequest.Artist("Nobody")))
        assertNull(voice().play(CarVoiceRequest.Resume))
    }

    @Test
    fun `an artist with no top songs plays their library tracks`() = runTest {
        val songs = listOf(track("Mine", "Radiohead"), track("Other", "Someone"))
        val play = voice(songs = songs).play(CarVoiceRequest.Artist("radiohead"))
        assertNotNull(play)
        assertEquals(listOf("Mine"), play.tracks.map { it.title })
    }

    @Test
    fun `Stand by Me plays the song through its words`() = runTest {
        val request = carVoiceRequest("Stand by Me", null, null, null, null)
        val results = listOf(TrackSearchResult(title = "Stand by Me", artist = "Ben E. King"))
        val play = voice(results).play(request)
        assertEquals(listOf("Stand by Me"), play?.tracks?.map { it.title })
    }

    @Test
    fun `an unmatched X by Y does not take the first result`() = runTest {
        val results = listOf(TrackSearchResult(title = "Unrelated", artist = "Nobody"))
        assertNull(voice(results).play(CarVoiceRequest.Track("Foo", "Bar")))
    }

    @Test
    fun `voice tracks have stable ids`() = runTest {
        val results = listOf(TrackSearchResult(title = "Creep", artist = "Radiohead"))
        val a = voice(results).play(CarVoiceRequest.Words("creep"))!!.tracks.single().id
        val b = voice(results).play(CarVoiceRequest.Words("creep"))!!.tracks.single().id
        assertEquals(a, b)
    }

    @Test
    fun `the plan resumes only when something is queued`() {
        assertEquals(CarVoicePlan.RESUME_CURRENT, carVoicePlan(CarVoiceRequest.Resume, hasCurrentTrack = true))
        assertEquals(CarVoicePlan.COLLECTION_RADIO, carVoicePlan(CarVoiceRequest.Resume, hasCurrentTrack = false))
        assertEquals(CarVoicePlan.SEARCH, carVoicePlan(CarVoiceRequest.Words("x"), hasCurrentTrack = true))
        assertEquals(CarVoicePlan.SEARCH, carVoicePlan(CarVoiceRequest.Artist("x"), hasCurrentTrack = false))
    }
}
