package com.parachord.shared.car

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** What a voice request means, before and after Siri holds on to it (#932). */
class CarVoiceMatchTest {
    private val creep = TrackSearchResult(
        title = "Creep", artist = "Radiohead", album = "Pablo Honey", duration = 238_000L,
        artworkUrl = "https://x/a.jpg", spotifyId = "sp1", mbid = "mb1",
    )
    private val unrelated = listOf(TrackSearchResult(title = "Unrelated", artist = "Nobody", album = "Elsewhere"))
    private val offline: suspend (String, Int) -> List<TrackSearchResult> = { _, _ -> error("offline") }

    private fun queue(vararg titles: String) = CatalogQueue(
        titles.map { Track(id = it, title = it, artist = "A") }, PlaybackContext(type = "album", name = "A"),
    )

    private fun voice(
        results: List<TrackSearchResult> = emptyList(),
        search: suspend (String, Int) -> List<TrackSearchResult> = { _, _ -> results },
        top: CatalogQueue? = null,
        album: CatalogQueue? = null,
        playlists: suspend () -> List<Playlist> = { emptyList() },
    ) = CarVoice(
        search = search,
        artistTopSongs = { top },
        album = { _, _ -> album },
        songs = { emptyList() },
        playlists = playlists,
        playlistPlay = { id -> CarPlayRequest(listOf(Track(id = "in-$id", title = "In $id", artist = "A")), 0, null) },
    )

    private fun lists(vararg names: String): suspend () -> List<Playlist> =
        { names.map { Playlist(id = "id-$it", name = it) } }

    private suspend fun CarVoice.found(request: CarVoiceRequest): CarVoiceMatch =
        assertIs<CarVoiceMatchAnswer.Found>(match(request)).match

    private fun said(words: String) = carVoiceRequest(words, null, null, null, null)

    @Test
    fun `words naming a playlist give its name`() {
        assertEquals("Road Trip", carVoicePlaylistName("my Road Trip playlist"))
        assertEquals("1989", carVoicePlaylistName("the 1989 Playlist"))
        assertEquals("Road Trip", carVoicePlaylistName("playlist Road Trip"))
        assertEquals("Road Trip", carVoicePlaylistName("my playlist Road Trip"))
        assertNull(carVoicePlaylistName("Road Trip"))
        assertNull(carVoicePlaylistName("my playlist"))
        assertNull(carVoicePlaylistName("playlist"))
    }

    @Test
    fun `a named playlist plays without searching`() = runTest {
        val voice = voice(search = offline, playlists = lists("Other", "Road Trip!"))
        val match = voice.found(said("my road trip playlist"))
        assertEquals(CarVoiceKind.PLAYLIST to "id-Road Trip!", match.kind to match.playlistId)
        assertEquals(listOf("In id-Road Trip!"), voice.play(match)?.tracks?.map { it.title })
        // "Songs by Dad playlist" is read as "X by Y" first; the words still name a playlist.
        assertEquals(
            CarVoiceKind.PLAYLIST,
            voice(search = offline, playlists = lists("Songs by Dad")).found(said("my Songs by Dad playlist")).kind,
        )
    }

    @Test
    fun `a playlist asked for as one is found or is a miss`() = runTest {
        val voice = voice(unrelated, playlists = lists("Daily Brew", "🔥"))
        assertEquals("id-Daily Brew", voice.found(CarVoiceRequest.Playlist("daily brew")).playlistId)
        assertEquals(CarVoiceMatchAnswer.NotFound, voice.match(CarVoiceRequest.Playlist("gym")))
        // Names with no letters or digits all normalize to nothing, so they never match.
        assertEquals(CarVoiceMatchAnswer.NotFound, voice.match(CarVoiceRequest.Playlist("!!")))
    }

    @Test
    fun `my and the and playlist in a playlist's own name don't hide it`() = runTest {
        suspend fun find(words: String, vararg names: String) = voice(unrelated, playlists = lists(*names)).match(said(words))
            .let { (it as? CarVoiceMatchAnswer.Found)?.match?.playlistId }
        assertEquals("id-Workout Playlist", find("my workout playlist", "Workout Playlist"))
        assertEquals("id-My Jams", find("my jams playlist", "My Jams"))
        assertEquals("id-The Commute", find("my commute playlist", "The Commute"))
        // Siri drops the same words itself.
        val siri = voice(playlists = lists("My Jams Playlist")).found(CarVoiceRequest.Playlist("jams"))
        assertEquals("id-My Jams Playlist", siri.playlistId)
        // The exact name wins, and a name that is only those words keeps them.
        assertEquals("id-Jams", find("jams playlist", "My Jams", "Jams"))
        assertEquals("id-My Playlist", find("my my playlist playlist", "The Playlist", "My Playlist"))
    }

    @Test
    fun `a search that hangs still leaves time for a playlist`() = runTest {
        val voice = CarVoice(
            search = { _, _ -> awaitCancellation() }, artistTopSongs = { null }, album = { _, _ -> null },
            songs = { emptyList() }, playlists = lists("Road Trip"), playlistPlay = { null },
            searchWaitMs = SIRI_SEARCH_WAIT_MS, answerWaitMs = SIRI_FIND_WAIT_MS,
        )
        assertEquals("id-Road Trip", voice.found(said("road trip")).playlistId)
        assertEquals(CarVoiceMatchAnswer.NotReady, voice.match(said("radiohead")))
    }

    @Test
    fun `Android's playlist focus asks for a playlist`() {
        fun heard(query: String?, playlist: String?) =
            carVoiceRequest(query, CAR_VOICE_FOCUS_PLAYLIST, null, null, null, playlist = playlist)
        assertEquals(CarVoiceRequest.Playlist("Gym"), heard("gym", "Gym"))
        assertEquals(CarVoiceRequest.Playlist("daily brew"), heard("daily brew", null))
        assertEquals(CarVoiceRequest.Resume, heard(" ", null))
    }

    @Test
    fun `an album beats a playlist of the same name`() = runTest {
        val results = listOf(TrackSearchResult(title = "Style", artist = "Taylor Swift", album = "1989"))
        val match = voice(results, album = queue("Style"), playlists = lists("1989")).found(said("1989"))
        assertEquals(CarVoiceKind.ALBUM to "Taylor Swift", match.kind to match.artist)
    }

    @Test
    fun `a playlist is used when nothing matches exactly`() = runTest {
        assertEquals(CarVoiceKind.PLAYLIST, voice(unrelated, playlists = lists("Road Trip")).found(said("road trip")).kind)
        assertEquals(CarVoiceKind.PLAYLIST, voice(playlists = lists("Road Trip")).found(said("road trip")).kind)
    }

    @Test
    fun `offline a playlist still plays by its bare name`() = runTest {
        val voice = voice(search = offline, playlists = lists("Road Trip"))
        assertEquals(CarVoiceKind.PLAYLIST, voice.found(said("road trip")).kind)
        assertEquals(CarVoiceMatchAnswer.NotReady, voice.match(said("radiohead")))
    }

    @Test
    fun `a playlist that is not there is not found`() = runTest {
        assertEquals(CarVoiceMatchAnswer.NotFound, voice(unrelated).match(said("my gym playlist")))
    }

    @Test
    fun `a failed playlist read counts as none`() = runTest {
        val voice = voice(unrelated, playlists = { error("db") })
        assertEquals("Unrelated", voice.found(said("unrelated")).title)
        assertEquals(CarVoiceMatchAnswer.NotFound, voice.match(said("something else")))
    }

    @Test
    fun `an artist with nothing plays the song instead`() = runTest {
        val voice = voice(listOf(creep))
        val match = voice.found(said("radiohead"))
        assertEquals(CarVoiceKind.ARTIST, match.kind)
        assertEquals(listOf("Creep"), voice.play(match)?.tracks?.map { it.title })
    }

    @Test
    fun `an album by its artist plays the album when no song has that name`() = runTest {
        val results = listOf(TrackSearchResult(title = "Airbag", artist = "Radiohead", album = "OK Computer"))
        val voice = voice(results, album = queue("Airbag", "Lucky"))
        val match = voice.found(CarVoiceRequest.Track("ok computer", "Radiohead"))
        assertEquals(CarVoiceKind.ALBUM, match.kind)
        assertEquals(2, voice.play(match)?.tracks?.size)
        assertEquals(CarVoiceMatchAnswer.NotFound, voice.match(CarVoiceRequest.Track("ok computer", "Someone Else")))
    }

    @Test
    fun `a song plays from its id without searching`() = runTest {
        val id = carVoiceMatchId(voice(listOf(creep)).found(said("creep")))
        val play = voice(search = offline).play(carVoiceMatchOrNull(id)!!)
        assertEquals(listOf(carVoiceTrack(creep)), play?.tracks)
    }

    @Test
    fun `a match survives its id`() {
        val song = CarVoiceMatch(
            CarVoiceKind.SONG, "He said \"hi\" | 👋", artist = "千と千尋", album = "A", durationMs = 1L,
            artworkUrl = "u", spotifyId = "s", recordingMbid = "m",
        )
        val matches = CarVoiceKind.entries.map { CarVoiceMatch(it, "千と千尋") } + song +
            CarVoiceMatch(CarVoiceKind.PLAYLIST, "Mix", playlistId = "p") +
            CarVoiceMatch(CarVoiceKind.ARTIST, "X", fallback = CarVoiceMatch(CarVoiceKind.ALBUM, "X", fallback = song))
        matches.forEach { assertEquals(it, carVoiceMatchOrNull(carVoiceMatchId(it))) }
    }

    @Test
    fun `an unreadable id is null`() {
        listOf("", "{", "artist:x").forEach { assertNull(carVoiceMatchOrNull(it)) }
    }

    private fun siri(
        name: String? = null, artist: String? = null, album: String? = null, kind: SiriMediaKind = SiriMediaKind.UNKNOWN,
    ) = siriVoiceRequest(name, artist, album, kind, appName = "Parachord")

    @Test
    fun `siri's fields become a request`() {
        assertEquals(CarVoiceRequest.Words("Radiohead"), siri("Radiohead"))
        assertEquals(CarVoiceRequest.Track("Karma police", "Radiohead"), siri("Karma police", "Radiohead"))
        assertEquals(CarVoiceRequest.Album("OK Computer", "Radiohead"), siri("OK Computer", "Radiohead", kind = SiriMediaKind.ALBUM))
        assertEquals(CarVoiceRequest.Album("OK Computer", "Radiohead"), siri(artist = "Radiohead", album = "OK Computer"))
        assertEquals(CarVoiceRequest.Artist("Radiohead"), siri(artist = "Radiohead"))
        assertEquals(CarVoiceRequest.Artist("Parachord"), siri("Parachord", kind = SiriMediaKind.ARTIST))
        assertEquals(CarVoiceRequest.Playlist("daily brew"), siri("daily brew", kind = SiriMediaKind.PLAYLIST))
        assertEquals(CarVoiceRequest.Track("Parachord", "X"), siri("Parachord", "X"))
        // A song with no artist may still only be words.
        assertEquals(CarVoiceRequest.Track("Creep", null, "Creep"), siri("Creep", kind = SiriMediaKind.SONG))
    }

    @Test
    fun `siri naming the app or nothing just plays`() {
        assertEquals(CarVoiceRequest.Resume, siri("parachord"))
        assertEquals(CarVoiceRequest.Resume, siri())
        assertEquals(CarVoiceRequest.Resume, siri("  "))
    }

    @Test
    fun `siri extra fields build Genre Album and Hints`() {
        assertEquals(
            CarVoiceRequest.Genre(
                name = "Shoegaze",
                hints = CarVoiceHints(genre = "Shoegaze", mood = "Dreamy"),
            ),
            siriVoiceRequest(null, null, null, SiriMediaKind.GENRE, "Parachord", genre = "Shoegaze", mood = "Dreamy"),
        )
        assertEquals(
            CarVoiceRequest.Album(
                title = "",
                artist = "Deafheaven",
                hints = CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST),
            ),
            siriVoiceRequest(null, "Deafheaven", null, SiriMediaKind.ALBUM, "Parachord", sortOrder = VoiceSortOrder.NEWEST),
        )
        assertEquals(
            CarVoiceRequest.Words(
                query = "",
                hints = CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING),
            ),
            siriVoiceRequest(null, null, null, SiriMediaKind.UNKNOWN, "Parachord", reference = VoiceReference.CURRENTLY_PLAYING),
        )
    }

    @Test
    fun `genre falls back to matching user playlist when AI is off`() = runTest {
        val v = voice(playlists = lists("Shoegaze"))
        val match = v.found(CarVoiceRequest.Genre("shoegaze"))
        assertEquals(CarVoiceKind.PLAYLIST to "id-Shoegaze", match.kind to match.playlistId)
    }

    @Test
    fun `multi-track voice match survives serialization and builds queue`() = runTest {
        val match = CarVoiceMatch(
            kind = CarVoiceKind.TRACKS,
            title = "90s jazz",
            tracks = listOf(
                CarVoiceTrackSeed("Song One", "Artist One", "Album One"),
                CarVoiceTrackSeed("Song Two", "Artist Two"),
            ),
        )
        val roundTripped = carVoiceMatchOrNull(carVoiceMatchId(match))!!
        assertEquals(match, roundTripped)
        val catalog = listOf(
            TrackSearchResult("Song One", "Artist One", album = "Album One"),
            TrackSearchResult("Song Two", "Artist Two"),
        )
        val play = voice(search = { query, _ ->
            catalog.filter { query.contains(it.title, ignoreCase = true) }
        }).play(roundTripped)!!
        assertEquals(listOf("Song One", "Song Two"), play.tracks.map { it.title })
        assertEquals("voice", play.context?.type)
        assertEquals("90s jazz", play.context?.name)
    }

    @Test
    fun `preferLibrary survives match serialization round trip`() {
        val artistMatch = CarVoiceMatch(CarVoiceKind.ARTIST, "Radiohead", preferLibrary = true)
        val albumMatch = CarVoiceMatch(CarVoiceKind.ALBUM, "Kid A", artist = "Radiohead", preferLibrary = true)
        assertEquals(artistMatch, carVoiceMatchOrNull(carVoiceMatchId(artistMatch)))
        assertEquals(albumMatch, carVoiceMatchOrNull(carVoiceMatchId(albumMatch)))
        assertEquals(true, carVoiceMatchOrNull(carVoiceMatchId(albumMatch))?.preferLibrary)
    }

    @Test
    fun `siri parses explicit album and sort phrases even when artist is set`() {
        assertEquals(
            CarVoiceRequest.Album("Master of Puppets", "Metallica"),
            siri("the album Master of Puppets", artist = "Metallica", kind = SiriMediaKind.SONG),
        )
        assertEquals(
            CarVoiceRequest.Album("", "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST)),
            siri("the latest album", artist = "Deafheaven", kind = SiriMediaKind.UNKNOWN),
        )
    }
}
