package com.parachord.shared.car

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import kotlinx.coroutines.delay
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
        playlists = { emptyList() },
        playlistPlay = { null },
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
    fun `words equal to a later result's title play that song not the head`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "Creep Show", artist = "Someone"),
            TrackSearchResult(title = "Creep", artist = "Radiohead"),
        )
        val play = voice(results).play(CarVoiceRequest.Words("creep"))
        assertEquals(listOf("Creep" to "Radiohead"), play?.tracks?.map { it.title to it.artist })
    }

    @Test
    fun `words matching no title play the head`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "First", artist = "One"),
            TrackSearchResult(title = "Second", artist = "Two"),
        )
        val play = voice(results).play(CarVoiceRequest.Words("something else"))
        assertEquals(listOf("First"), play?.tracks?.map { it.title })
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

    @Test
    fun `a search that does not answer in time is not ready and not a miss`() = runTest {
        val slow = CarVoice(
            search = { _, _ -> delay(CAR_VOICE_SEARCH_WAIT_MS * 10); emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        assertEquals(CarVoiceAnswer.NotReady, slow.answer(CarVoiceRequest.Words("radiohead")))
    }

    @Test
    fun `a search that finds nothing is a miss`() = runTest {
        assertEquals(CarVoiceAnswer.NotFound, voice().answer(CarVoiceRequest.Words("zzz")))
    }

    @Test
    fun `a search that throws is not ready`() = runTest {
        val broken = CarVoice(
            search = { _, _ -> error("offline") },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        assertEquals(CarVoiceAnswer.NotReady, broken.answer(CarVoiceRequest.Words("x")))
    }

    @Test
    fun `slow top songs fall back to the library tracks`() = runTest {
        val songs = listOf(track("Mine", "Radiohead"))
        val slowTop = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { delay(CAR_TOP_TRACKS_WAIT_MS * 10); queue("Late") },
            album = { _, _ -> null },
            songs = { songs },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        val play = slowTop.play(CarVoiceRequest.Artist("Radiohead"))
        assertEquals(listOf("Mine"), play?.tracks?.map { it.title })
    }

    @Test
    fun `a hit answers with the play`() = runTest {
        val answer = voice(top = queue("One")).answer(CarVoiceRequest.Artist("A"))
        assertEquals(listOf("One"), (answer as CarVoiceAnswer.Play).request.tracks.map { it.title })
    }

    @Test
    fun `the waits are bounded`() {
        assertEquals(8_000L, CAR_VOICE_SEARCH_WAIT_MS)
        assertEquals(20_000L, CAR_VOICE_START_WAIT_MS)
    }

    @Test
    fun `top songs that throw fall back to the library tracks`() = runTest {
        val songs = listOf(track("Mine", "Radiohead"))
        val broken = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { error("musicbrainz down") },
            album = { _, _ -> null },
            songs = { songs },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        assertEquals(listOf("Mine"), broken.play(CarVoiceRequest.Artist("Radiohead"))?.tracks?.map { it.title })
    }

    @Test
    fun `the whole request is bounded and past it is not ready`() = runTest {
        val slow = CarVoice(
            search = { _, _ -> delay(800); emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchWaitMs = 1_000,
            answerWaitMs = 1_500,
        )
        // A guessed "X by Y" finds nothing, then searches its words: two 800 ms searches.
        assertEquals(CarVoiceAnswer.NotReady, slow.answer(carVoiceRequest("Foo by Bar", null, null, null, null)))
    }

    @Test
    fun `the answer bound covers two searches and the top songs`() {
        assertEquals(CAR_VOICE_SEARCH_WAIT_MS * 2 + CAR_TOP_TRACKS_WAIT_MS, CAR_VOICE_ANSWER_WAIT_MS)
    }
}
