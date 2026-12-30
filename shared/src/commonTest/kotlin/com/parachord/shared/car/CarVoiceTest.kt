package com.parachord.shared.car

import com.parachord.shared.metadata.AlbumSearchResult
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
        assertEquals(CarVoiceRequest.Track("Creep", "Radiohead", query = "creep"),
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
    fun `words matching no title return null`() = runTest {
        val results = listOf(
            TrackSearchResult(title = "First", artist = "One"),
            TrackSearchResult(title = "Second", artist = "Two"),
        )
        assertNull(voice(results).play(CarVoiceRequest.Words("something else")))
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
    fun `the answer bound covers two searches and the album load`() {
        assertEquals(CAR_VOICE_SEARCH_WAIT_MS * 2 + CAR_VOICE_ALBUM_WAIT_MS, CAR_VOICE_ANSWER_WAIT_MS)
        assertEquals(7_000L, CAR_VOICE_ALBUM_WAIT_MS)
    }

    @Test
    fun `stripVoiceInvocation removes assistant prefixes and app tail`() {
        assertEquals("the album Master of Puppets by Metallica", stripVoiceInvocation("Hey Google, play the album Master of Puppets by Metallica on Parachord"))
        assertEquals("Radiohead", stripVoiceInvocation("OK Google shuffle Radiohead with Parachord"))
        assertEquals("Jazz", stripVoiceInvocation("listen to Jazz from Parachord"))
    }

    @Test
    fun `user_query overrides mislabeled focus audio`() {
        val req = carVoiceRequest(
            query = "Master of Puppets by Metallica",
            focus = CAR_VOICE_FOCUS_AUDIO,
            artist = "Metallica",
            album = null,
            title = "Master of Puppets",
            userQuery = "play the album Master of Puppets by Metallica on Parachord",
        )
        assertEquals(
            CarVoiceRequest.Album(
                title = "Master of Puppets",
                artist = "Metallica",
                hints = CarVoiceHints(rawUtterance = "the album Master of Puppets by Metallica"),
            ),
            req,
        )
    }

    @Test
    fun `genre focus and extra return Genre request`() {
        val req = carVoiceRequest(
            query = "shoegaze",
            focus = CAR_VOICE_FOCUS_GENRE,
            artist = null,
            album = null,
            title = null,
            genre = "Shoegaze",
        )
        assertEquals(
            CarVoiceRequest.Genre(
                name = "Shoegaze",
                query = "shoegaze",
                hints = CarVoiceHints(genre = "Shoegaze"),
            ),
            req,
        )
    }

    @Test
    fun `wildcard focus honors structured extras without dropping extra query words`() {
        assertEquals(
            CarVoiceRequest.Album("OK Computer", "Radiohead"),
            carVoiceRequest("ok computer", CAR_VOICE_FOCUS_WILDCARD, "Radiohead", "OK Computer", null),
        )
        assertEquals(
            CarVoiceRequest.Playlist("Gym"),
            carVoiceRequest("gym", null, null, null, null, playlist = "Gym"),
        )
        val latest = carVoiceRequest(
            query = "latest album by Deafheaven",
            focus = CAR_VOICE_FOCUS_WILDCARD,
            artist = "Deafheaven",
            album = null,
            title = null,
        )
        assertEquals(
            CarVoiceRequest.Album("", "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST)),
            latest,
        )
    }

    @Test
    fun `explicit media type phrases parse deterministically`() {
        assertEquals(
            CarVoiceRequest.Album("Master of Puppets", "Metallica"),
            carVoiceRequest("the album Master of Puppets by Metallica", null, null, null, null),
        )
        assertEquals(
            CarVoiceRequest.Track("Master of Puppets", "Metallica", explicitSong = true),
            carVoiceRequest("the song Master of Puppets by Metallica", null, null, null, null),
        )
        assertEquals(
            CarVoiceRequest.Artist("Metallica"),
            carVoiceRequest("songs by Metallica", null, null, null, null),
        )
        assertEquals(
            CarVoiceRequest.Album("", "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.OLDEST)),
            carVoiceRequest("Deafheaven's debut album", null, null, null, null),
        )
        assertEquals(
            CarVoiceRequest.Playlist("Road Trip"),
            carVoiceRequest("playlist Road Trip", null, null, null, null),
        )
    }

    @Test
    fun `lonely people with power by deafhaven resolves album despite typo and short track`() = runTest {
        val tracks = listOf(
            TrackSearchResult(title = "Lonely", artist = "Deafheaven", album = "Sunbather"),
            TrackSearchResult(title = "Dream House", artist = "Deafheaven", album = "Sunbather"),
        )
        val albums = listOf(
            com.parachord.shared.metadata.AlbumSearchResult(title = "Lonely People with Power", artist = "Deafheaven", year = 2025),
        )
        val v = CarVoice(
            search = { _, _ -> tracks },
            artistTopSongs = { null },
            album = { title, artist ->
                if (title == "Lonely People with Power" && artist == "Deafheaven") queue("Doberman", "Magnolia") else null
            },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchAlbums = { _, _ -> albums },
        )
        val req = carVoiceRequest("lonely people with power by deafhaven", null, null, null, null)
        val play = v.play(req)
        assertEquals(listOf("Doberman", "Magnolia"), play?.tracks?.map { it.title })
    }

    @Test
    fun `explicit song skips album promotion while bare track matches exact song`() = runTest {
        val tracks = listOf(TrackSearchResult(title = "Master of Puppets", artist = "Metallica", album = "Master of Puppets"))
        val albums = listOf(com.parachord.shared.metadata.AlbumSearchResult(title = "Master of Puppets", artist = "Metallica"))
        val v = CarVoice(
            search = { _, _ -> tracks },
            artistTopSongs = { null },
            album = { _, _ -> queue("Battery", "Master of Puppets") },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchAlbums = { _, _ -> albums },
        )
        val albumPlay = v.play(carVoiceRequest("the album Master of Puppets by Metallica", null, null, null, null))
        assertEquals(listOf("Battery", "Master of Puppets"), albumPlay?.tracks?.map { it.title })
        val songPlay = v.play(carVoiceRequest("the song Master of Puppets by Metallica", null, null, null, null))
        assertEquals(listOf("Master of Puppets"), songPlay?.tracks?.map { it.title })
        val barePlay = v.play(carVoiceRequest("Master of Puppets by Metallica", null, null, null, null))
        assertEquals(listOf("Master of Puppets"), barePlay?.tracks?.map { it.title })
    }

    @Test
    fun `pickAlbumByHints prefers newest and oldest studio album`() {
        val albums = listOf(
            com.parachord.shared.metadata.AlbumSearchResult("Live 2026", "Deafheaven", year = 2026, releaseType = "Album", secondaryTypes = listOf("Live")),
            com.parachord.shared.metadata.AlbumSearchResult("Lonely People with Power", "Deafheaven", year = 2025, releaseType = "Album"),
            com.parachord.shared.metadata.AlbumSearchResult("Roads to Judah", "Deafheaven", year = 2011, releaseType = "Album"),
        )
        assertEquals("Lonely People with Power", pickAlbumByHints(albums, "deafhaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST))?.title)
        assertEquals("Roads to Judah", pickAlbumByHints(albums, "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.OLDEST))?.title)
        assertEquals("Roads to Judah", pickAlbumByHints(albums, "Deafheaven", CarVoiceHints(releaseYearStart = 2010, releaseYearEnd = 2012))?.title)
    }

    @Test
    fun `voice matching handles edition suffixes credits and short words`() {
        assertEquals(true, voiceAlbumTitlesMatch("OK Computer", "OK Computer (Deluxe Edition)"))
        assertEquals(true, voiceArtistsMatch("Deafheaven", "Deafheaven, Jae Matthews"))
        assertEquals(true, voiceNamesMatch("deafhaven", "Deafheaven"))
        assertEquals(false, voiceNamesMatch("Muse", "Fuse"))
        assertEquals(false, isReasonableSubstringTrack("lonely people with power", "Lonely"))
    }

    @Test
    fun `collection album fallback plays offline sorted by disc and track`() = runTest {
        val localSongs = listOf(
            Track(id = "2", title = "Second", artist = "Radiohead", album = "Kid A", discNumber = 1, trackNumber = 2),
            Track(id = "1", title = "First", artist = "Radiohead", album = "Kid A", discNumber = 1, trackNumber = 1),
        )
        val offlineVoice = CarVoice(
            search = { _, _ -> error("offline") },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { localSongs },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        val req = CarVoiceRequest.Album("Kid A", "Radiohead", CarVoiceHints(reference = VoiceReference.MY_LIBRARY))
        val play = offlineVoice.play(req)
        assertEquals(listOf("First", "Second"), play?.tracks?.map { it.title })
    }

    @Test
    fun `partial parallel search failure keeps surviving album results`() = runTest {
        val v = CarVoice(
            search = { _, _ -> error("track search down") },
            artistTopSongs = { null },
            album = { title, _ -> queue(title) },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchAlbums = { _, _ -> listOf(com.parachord.shared.metadata.AlbumSearchResult("Sunbather", "Deafheaven")) },
        )
        val answer = v.answer(CarVoiceRequest.Words("Sunbather"))
        assertEquals(listOf("Sunbather"), (answer as CarVoiceAnswer.Play).request.tracks.map { it.title })
    }

    @Test
    fun `isCarVoiceMediaItem recognizes query-less voice extras`() {
        assertEquals(true, isCarVoiceMediaItem("", null, hasVoiceExtras = true))
        assertEquals(true, isCarVoiceMediaItem("", "", hasVoiceExtras = false))
        assertEquals(false, isCarVoiceMediaItem("album:1", null, hasVoiceExtras = true))
        assertEquals(false, isCarVoiceMediaItem("", null, hasVoiceExtras = false))
    }

    @Test
    fun `current track reference resolves this album and this artist`() = runTest {
        val current = Track(id = "c", title = "Airbag", artist = "Radiohead", album = "OK Computer")
        val v = voice(
            top = queue("Creep"),
            album = queue("Airbag", "Paranoid Android"),
        )
        val albumPlay = v.play(
            CarVoiceRequest.Album("", null, CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING)),
            currentTrack = current,
        )
        assertEquals(listOf("Airbag", "Paranoid Android"), albumPlay?.tracks?.map { it.title })
        val artistPlay = v.play(
            CarVoiceRequest.Artist("", CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING)),
            currentTrack = current,
        )
        assertEquals(listOf("Creep"), artistPlay?.tracks?.map { it.title })
    }

    @Test
    fun `bare my library words plan Collection Radio`() {
        assertEquals(
            CarVoicePlan.COLLECTION_RADIO,
            carVoicePlan(CarVoiceRequest.Words("", CarVoiceHints(reference = VoiceReference.MY_LIBRARY)), hasCurrentTrack = true),
        )
    }

    @Test
    fun `invocation naming only the app resumes`() {
        assertEquals("", stripVoiceInvocation("Hey Google, play Parachord"))
        assertEquals("", stripVoiceInvocation("play Parachord"))
        assertEquals(
            CarVoiceRequest.Resume,
            carVoiceRequest(
                query = "",
                focus = null,
                artist = null,
                album = null,
                title = null,
                userQuery = "Hey Google, play Parachord",
            ),
        )
        assertEquals(
            CarVoiceRequest.Resume,
            carVoiceRequest(
                query = "play Parachord",
                focus = null,
                artist = null,
                album = null,
                title = null,
            ),
        )
    }

    @Test
    fun `my library newest album uses collection years when present and falls back to catalog years`() = runTest {
        var catalogCalls = 0
        val datedLibrary = listOf(
            Track(id = "1", title = "A", artist = "Deafheaven", album = "Roads to Judah", year = 2011),
            Track(id = "2", title = "B", artist = "Deafheaven", album = "Sunbather", year = 2013),
        )
        val localVoice = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { datedLibrary },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchAlbums = { _, _ ->
                catalogCalls++
                listOf(com.parachord.shared.metadata.AlbumSearchResult("Lonely People with Power", "Deafheaven", year = 2025))
            },
        )
        val req = CarVoiceRequest.Album("", "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST, reference = VoiceReference.MY_LIBRARY))
        val localMatch = (localVoice.match(req) as CarVoiceMatchAnswer.Found).match
        assertEquals("Sunbather", localMatch.title)
        assertEquals(true, localMatch.preferLibrary)
        assertEquals(0, catalogCalls)

        val undatedLibrary = listOf(
            Track(id = "1", title = "A", artist = "Deafheaven", album = "Roads to Judah"),
            Track(id = "2", title = "B", artist = "Deafheaven", album = "Sunbather"),
        )
        val catalogAssistVoice = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { undatedLibrary },
            playlists = { emptyList() },
            playlistPlay = { null },
            searchAlbums = { _, _ ->
                catalogCalls++
                listOf(
                    com.parachord.shared.metadata.AlbumSearchResult("Lonely People with Power", "Deafheaven", year = 2025),
                    com.parachord.shared.metadata.AlbumSearchResult("Sunbather", "Deafheaven", year = 2013),
                    com.parachord.shared.metadata.AlbumSearchResult("Roads to Judah", "Deafheaven", year = 2011),
                )
            },
        )
        val assistedMatch = (catalogAssistVoice.match(req) as CarVoiceMatchAnswer.Found).match
        assertEquals("Sunbather", assistedMatch.title)
        assertEquals(true, assistedMatch.preferLibrary)
        assertEquals(1, catalogCalls)
    }

    @Test
    fun `my library prefers collection tracks over streaming catalog for artist and album`() = runTest {
        val localTracks = listOf(
            Track(id = "l1", title = "Local One", artist = "Radiohead", album = "Kid A", discNumber = 1, trackNumber = 1),
            Track(id = "l2", title = "Local Two", artist = "Radiohead", album = "Kid A", discNumber = 1, trackNumber = 2),
        )
        val v = CarVoice(
            search = { _, _ -> listOf(TrackSearchResult("Stream Song", "Radiohead", album = "Kid A")) },
            artistTopSongs = { queue("Stream Top") },
            album = { _, _ -> queue("Stream Track") },
            songs = { localTracks },
            playlists = { emptyList() },
            playlistPlay = { null },
        )
        val artistPlay = v.play(CarVoiceRequest.Artist("Radiohead", CarVoiceHints(reference = VoiceReference.MY_LIBRARY)))
        assertEquals(listOf("Local One", "Local Two"), artistPlay?.tracks?.map { it.title })

        val albumPlay = v.play(CarVoiceRequest.Album("Kid A", "Radiohead", CarVoiceHints(reference = VoiceReference.MY_LIBRARY)))
        assertEquals(listOf("Local One", "Local Two"), albumPlay?.tracks?.map { it.title })
    }

    @Test
    fun `two digit decades extract release year ranges without false positives`() {
        val jazz = carVoiceRequest("90s jazz", null, null, null, null) as CarVoiceRequest.Words
        assertEquals(1990, jazz.hints.releaseYearStart)
        assertEquals(1999, jazz.hints.releaseYearEnd)

        val rock = carVoiceRequest("80s rock", null, null, null, null) as CarVoiceRequest.Words
        assertEquals(1980, rock.hints.releaseYearStart)
        assertEquals(1989, rock.hints.releaseYearEnd)

        val pop = carVoiceRequest("00s pop", null, null, null, null) as CarVoiceRequest.Words
        assertEquals(2000, pop.hints.releaseYearStart)
        assertEquals(2009, pop.hints.releaseYearEnd)

        val fiveHundreds = carVoiceRequest("500s chant", null, null, null, null) as CarVoiceRequest.Words
        assertNull(fiveHundreds.hints.releaseYearStart)
        val oneHundreds = carVoiceRequest("100s hits", null, null, null, null) as CarVoiceRequest.Words
        assertNull(oneHundreds.hints.releaseYearStart)
    }

    @Test
    fun `voiceArtistsMatch rejects substring cover stems and pronoun collisions`() {
        assertEquals(false, voiceArtistsMatch("Me", "Me'Kayla De'Siree"))
        assertEquals(false, voiceArtistsMatch("Metallica", "Metallica (First to Eleven Stems)"))
        assertEquals(true, voiceArtistsMatch("Metallica", "Metallica & San Francisco Symphony"))
        assertEquals(true, voiceArtistsMatch("Daft Punk", "Daft Punk feat. Pharrell Williams"))
        assertEquals(true, voiceArtistsMatch("deafhaven", "Deafheaven"))
        assertEquals(true, voiceArtistsMatch("Beatles", "The Beatles"))
        assertEquals(true, voiceArtistsMatch("The Beatles", "Beatles"))
        assertEquals(true, voiceArtistsMatch("Who", "The Who"))
        assertEquals(true, voiceArtistsMatch("The The", "The The"))
        assertEquals(true, voiceArtistsMatch("Beatles", "The Beatles & Billy Preston"))
        assertEquals(true, voiceArtistsMatch("Weeknd", "Daft Punk feat. The Weeknd"))
        assertEquals(true, voiceArtistsMatch("Mamas and Papas", "The Mamas & The Papas"))
    }

    @Test
    fun `Stand by Me and Side by Side do not split into false artists`() {
        assertEquals(CarVoiceRequest.Words("Stand by Me"), carVoiceRequest("Stand by Me", null, null, null, null))
        assertEquals(CarVoiceRequest.Words("Stand by Me."), carVoiceRequest("Stand by Me.", null, null, null, null))
        assertEquals(CarVoiceRequest.Words("Side by Side"), carVoiceRequest("Side by Side", null, null, null, null))

        val explicitSong = carVoiceRequest("the song Stand by Me", null, null, null, null) as CarVoiceRequest.Track
        assertEquals("Stand by Me", explicitSong.title)
        assertNull(explicitSong.artist)
        assertEquals(true, explicitSong.explicitSong)

        val explicitAlbum = carVoiceRequest("the album Side by Side", null, null, null, null) as CarVoiceRequest.Album
        assertEquals("Side by Side", explicitAlbum.title)
        assertNull(explicitAlbum.artist)

        val suffixAlbum = carVoiceRequest("Stand by Me album", null, null, null, null) as CarVoiceRequest.Album
        assertEquals("Stand by Me", suffixAlbum.title)
        assertNull(suffixAlbum.artist)

        val selfTitledAlbum = carVoiceRequest("the album Metallica by Metallica", null, null, null, null) as CarVoiceRequest.Album
        assertEquals("Metallica", selfTitledAlbum.title)
        assertEquals("Metallica", selfTitledAlbum.artist)

        val selfTitledSong = carVoiceRequest("the song Black Sabbath by Black Sabbath", null, null, null, null) as CarVoiceRequest.Track
        assertEquals("Black Sabbath", selfTitledSong.title)
        assertEquals("Black Sabbath", selfTitledSong.artist)

        val selfTitledBare = carVoiceRequest("Bad Company by Bad Company", null, null, null, null) as CarVoiceRequest.Track
        assertEquals("Bad Company", selfTitledBare.title)
        assertEquals("Bad Company", selfTitledBare.artist)

        val realSplit = carVoiceRequest("Karma Police by Radiohead", null, null, null, null) as CarVoiceRequest.Track
        assertEquals("Karma Police", realSplit.title)
        assertEquals("Radiohead", realSplit.artist)

        val himSplit = carVoiceRequest("Join Me in Death by HIM", null, null, null, null) as CarVoiceRequest.Track
        assertEquals("Join Me in Death", himSplit.title)
        assertEquals("HIM", himSplit.artist)
    }

    @Test
    fun `pickAlbumByHints skips title tagged EPs singles and live releases when studio albums exist`() {
        val albums = listOf(
            AlbumSearchResult("Lonely People With Power", "Deafheaven", year = 2025, releaseType = "Album"),
            AlbumSearchResult("At Work In The Fields Of The Bomb - EP", "Deafheaven", year = 2026, releaseType = "Album"),
            AlbumSearchResult("At Work In The Fields Of The Bomb - EP (Explicit)", "Deafheaven", year = 2026, releaseType = "Album"),
            AlbumSearchResult("10 Years Gone (Live) [Deluxe Edition]", "Deafheaven", year = 2026, releaseType = "Album"),
            AlbumSearchResult("Show - Live at Red Rocks", "Deafheaven", year = 2026, releaseType = "Album"),
            AlbumSearchResult("Black Brick - Single", "Deafheaven", year = 2026, releaseType = "Album"),
            AlbumSearchResult("Sunbather", "Deafheaven", year = 2013, releaseType = "Album"),
        )
        val newest = pickAlbumByHints(albums, "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST))
        assertEquals("Lonely People With Power", newest?.title)
        val oldest = pickAlbumByHints(albums, "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.OLDEST))
        assertEquals("Sunbather", oldest?.title)
    }
}
