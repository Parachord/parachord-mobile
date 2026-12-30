package com.parachord.shared.car

import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.DjToolDefinition
import com.parachord.shared.ai.ResolvedAiProvider
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarVoiceAiIntentTest {

    @Test
    fun `shouldAskUpFront triggers for genres moods curation and natural cues`() {
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Genre("shoegaze")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("chill", CarVoiceHints(mood = "chill"))))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("music", CarVoiceHints(sortOrder = VoiceSortOrder.RECOMMENDED))))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("trending", CarVoiceHints(sortOrder = VoiceSortOrder.TRENDING))))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("more like this", CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING))))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("90s indie rock")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("something relaxing for work")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Album("", null, CarVoiceHints(releaseYearStart = 1997))))
    }

    @Test
    fun `shouldAskUpFront skips resume playlists and deterministic lookups`() {
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Resume))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Playlist("Road Trip")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Artist("Radiohead")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Album("OK Computer", "Radiohead")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Album("", "Deafheaven", CarVoiceHints(sortOrder = VoiceSortOrder.NEWEST))))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Track("Creep", "Radiohead")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("my Road Trip playlist")))
    }

    @Test
    fun `buildVoiceIntentPrompt includes structured hints current track and capped playlists`() {
        val playlists = (1..40).map { "Playlist $it" }
        val prompt = buildVoiceIntentPrompt(
            CarVoiceIntentInput(
                utterance = "more like this",
                hints = CarVoiceHints(
                    sortOrder = VoiceSortOrder.RECOMMENDED,
                    reference = VoiceReference.CURRENTLY_PLAYING,
                    releaseYearStart = 1990,
                    releaseYearEnd = 1999,
                    genre = "Shoegaze",
                    mood = "Dreamy",
                    rawUtterance = "play something dreamy like this from the 90s",
                ),
                playlistNames = playlists,
                currentTrackTitle = "Only Shallow",
                currentTrackArtist = "My Bloody Valentine",
                currentTrackAlbum = "Loveless",
            ),
        )
        assertTrue(prompt.contains("Raw utterance: play something dreamy like this from the 90s"))
        assertTrue(prompt.contains("Sort order: recommended"))
        assertTrue(prompt.contains("Reference: currently_playing"))
        assertTrue(prompt.contains("Era/year: 1990-1999"))
        assertTrue(prompt.contains("Genre: Shoegaze"))
        assertTrue(prompt.contains("Mood: Dreamy"))
        assertTrue(prompt.contains("Currently playing: Only Shallow by My Bloody Valentine (album: Loveless)"))
        assertTrue(prompt.contains("Playlist 30"))
        assertFalse(prompt.contains("Playlist 31"))
    }

    @Test
    fun `parseVoiceIntentResult handles fences preamble and rejects invalid payloads`() {
        val fenced = "Here you go:\n```json\n{\"kind\":\"album\",\"title\":\"Loveless\",\"artist\":\"My Bloody Valentine\"}\n```"
        val album = parseVoiceIntentResult(fenced)
        assertNotNull(album)
        assertEquals("album", album.kind)
        assertEquals("Loveless", album.title)
        assertEquals("My Bloody Valentine", album.artist)

        val tracks = parseVoiceIntentResult("{\"kind\":\"tracks\",\"tracks\":[{\"title\":\"Alison\",\"artist\":\"Slowdive\"},{\"title\":\"\",\"artist\":\"No Title\"}]}")
        assertEquals(1, tracks?.tracks?.size)
        assertEquals("Alison", tracks?.tracks?.single()?.title)

        assertNull(parseVoiceIntentResult("{\"kind\":\"tracks\",\"tracks\":[]}"))
        assertNull(parseVoiceIntentResult("{\"kind\":\"unknown\"}"))
        assertNull(parseVoiceIntentResult("not json at all"))
    }

    @Test
    fun `miss fallback calls AI at most once and plays returned tracks`() = runTest {
        var calls = 0
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                calls++
                CarVoiceIntentResult(
                    kind = "tracks",
                    title = "Shoegaze Mix",
                    tracks = listOf(CarVoiceTrackSeed("When You Sleep", "My Bloody Valentine")),
                )
            },
        )
        val play = v.play(CarVoiceRequest.Words("obscure typo phrase"))
        assertEquals(1, calls)
        assertEquals(listOf("When You Sleep"), play?.tracks?.map { it.title })
    }

    @Test
    fun `AI returning null on genre falls back to matching playlist without second AI call`() = runTest {
        var calls = 0
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { listOf(Playlist(id = "p1", name = "Shoegaze")) },
            playlistPlay = { id ->
                CarPlayRequest(listOf(Track(id = "t1", title = "Track in $id", artist = "A")), 0, null, PlaybackContext("playlist", "Shoegaze", id))
            },
            interpretIntent = {
                calls++
                null
            },
        )
        val play = v.play(CarVoiceRequest.Genre("shoegaze"))
        assertEquals(1, calls)
        assertEquals(listOf("Track in p1"), play?.tracks?.map { it.title })
    }

    @Test
    fun `AI more like this receives currentTrack and falls back to current artist when AI returns null`() = runTest {
        val current = Track(id = "c", title = "Alison", artist = "Slowdive", album = "Souvlaki")
        var seenArtist: String? = null
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { name -> CatalogQueue(listOf(Track(id = "s", title = "Souvlaki Space Station", artist = name)), PlaybackContext("artist", name)) },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = { input ->
                seenArtist = input.currentTrackArtist
                null
            },
        )
        val req = CarVoiceRequest.Words("more like this", CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING))
        val play = v.play(req, currentTrack = current)
        assertEquals("Slowdive", seenArtist)
        assertEquals(listOf("Souvlaki Space Station"), play?.tracks?.map { it.title })
    }

    @Test
    fun `AI returning album routes through deterministic resolver`() = runTest {
        val v = CarVoice(
            search = { _, _ -> listOf(TrackSearchResult("Dream House", "Deafheaven", album = "Sunbather")) },
            artistTopSongs = { null },
            album = { title, artist ->
                if (title == "Sunbather" && artist == "Deafheaven") {
                    CatalogQueue(listOf(Track(id = "1", title = "Dream House", artist = "Deafheaven")), PlaybackContext("album", "Sunbather", "Deafheaven"))
                } else null
            },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                CarVoiceIntentResult(kind = "album", title = "Sunbather", artist = "Deafheaven")
            },
        )
        val play = v.play(CarVoiceRequest.Words("that pink album by deafhaven"))
        assertEquals(listOf("Dream House"), play?.tracks?.map { it.title })
    }

    @Test
    fun `shouldAskUpFront does not intercept ordinary titles and single mood words`() {
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("Sad But True by Metallica")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(carVoiceRequest("Sad But True by Metallica", null, null, null, null)))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("Something by The Beatles")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(carVoiceRequest("Something by The Beatles", null, null, null, null)))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("Happy")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("Mood")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("Focus")))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Track("Happy", "Pharrell", hints = CarVoiceHints(rawUtterance = "happy"))))
        assertFalse(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Artist("Focus", hints = CarVoiceHints(rawUtterance = "focus"))))

        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("something chill for driving")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("90s rock")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("sad music")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("music for focus")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("more like this")))
        assertTrue(CarVoiceAiIntent.shouldAskUpFront(CarVoiceRequest.Words("the title track of Master of Puppets")))
        assertTrue(
            CarVoiceAiIntent.shouldAskUpFront(
                CarVoiceRequest.Album(
                    "Master of Puppets",
                    "Metallica",
                    hints = CarVoiceHints(rawUtterance = "the title track of Master of Puppets"),
                ),
            ),
        )
    }

    @Test
    fun `more like this with no current track returns NotFound without calling AI`() = runTest {
        var calls = 0
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                calls++
                CarVoiceIntentResult(
                    kind = "tracks",
                    tracks = listOf(CarVoiceTrackSeed("Song", "Artist")),
                )
            },
        )
        val req = CarVoiceRequest.Words("more like this", CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING))
        val answer = v.answer(req, currentTrack = null)
        assertEquals(CarVoiceAnswer.NotFound, answer)
        assertEquals(0, calls)
    }

    private fun fakeProvider(
        id: String = "openai",
        reply: suspend (List<ChatMessage>) -> AiChatResponse,
    ): AiChatProvider = object : AiChatProvider {
        override val id: String = id
        override val name: String = id
        override suspend fun chat(
            messages: List<ChatMessage>,
            tools: List<DjToolDefinition>,
            config: AiProviderConfig,
        ): AiChatResponse = reply(messages)
    }

    @Test
    fun `interpreter returns null without resolving provider when disabled`() = runTest {
        var resolved = 0
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                resolved++
                ResolvedAiProvider(fakeProvider { AiChatResponse("""{"kind":"artist","artist":"Radiohead"}""") }, AiProviderConfig())
            },
            isEnabled = { false },
        )
        assertNull(interpreter.interpret(CarVoiceIntentInput("play radiohead")))
        assertEquals(0, resolved)
    }

    @Test
    fun `interpreter returns null when provider times out`() = runTest {
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    fakeProvider {
                        delay(5_000)
                        AiChatResponse("""{"kind":"artist","artist":"Late"}""")
                    },
                    AiProviderConfig(),
                )
            },
            isEnabled = { true },
            timeoutMs = 500,
        )
        assertNull(interpreter.interpret(CarVoiceIntentInput("something chill")))
    }

    @Test
    fun `interpreter sends and restores Claude opening brace prefill`() = runTest {
        var captured: List<ChatMessage> = emptyList()
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    fakeProvider(id = "claude") { messages ->
                        captured = messages
                        AiChatResponse(""""kind":"album","title":"Loveless","artist":"My Bloody Valentine"}""")
                    },
                    AiProviderConfig(),
                )
            },
            isEnabled = { true },
        )
        val result = interpreter.interpret(CarVoiceIntentInput("that pink album"))
        assertEquals(ChatRole.ASSISTANT, captured.last().role)
        assertEquals("{", captured.last().content)
        assertEquals("album", result?.kind)
        assertEquals("Loveless", result?.title)
        assertEquals("My Bloody Valentine", result?.artist)
    }

    @Test
    fun `interpreter returns null on provider exception and rethrows CancellationException`() = runTest {
        val failing = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(fakeProvider { error("boom") }, AiProviderConfig())
            },
            isEnabled = { true },
        )
        assertNull(failing.interpret(CarVoiceIntentInput("play something")))

        val cancelling = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(fakeProvider { throw CancellationException("cancelled") }, AiProviderConfig())
            },
            isEnabled = { true },
        )
        assertFailsWith<CancellationException> {
            cancelling.interpret(CarVoiceIntentInput("play something"))
        }
    }

    @Test
    fun `system prompt instructs different artists and no invented titles for similar music`() {
        val prompt = CarVoiceIntentInterpreter.SYSTEM_PROMPT
        assertTrue(prompt.contains("different artists", ignoreCase = true))
        assertTrue(prompt.contains("at most one track by the seed artist", ignoreCase = true))
        assertTrue(prompt.contains("never repeat the currently playing track", ignoreCase = true))
        assertTrue(prompt.contains("never invent track titles", ignoreCase = true))
    }
}
