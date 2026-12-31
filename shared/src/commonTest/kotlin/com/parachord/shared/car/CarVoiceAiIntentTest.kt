package com.parachord.shared.car

import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiPromptRules
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.AiProviderHttpException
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
            search = { query, _ ->
                if (query.contains("When You Sleep", ignoreCase = true)) {
                    listOf(
                        TrackSearchResult(
                            title = "When You Sleep",
                            artist = "My Bloody Valentine",
                            album = "Loveless",
                            spotifyId = "sp-wys",
                        ),
                    )
                } else {
                    emptyList()
                }
            },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                calls++
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        title = "Shoegaze Mix",
                        tracks = listOf(CarVoiceTrackSeed("When You Sleep", "My Bloody Valentine")),
                    ),
                )
            },
        )
        val play = v.play(CarVoiceRequest.Words("obscure typo phrase"))
        assertEquals(1, calls)
        assertEquals(listOf("When You Sleep"), play?.tracks?.map { it.title })
        assertEquals("sp-wys", play?.tracks?.single()?.spotifyId)
    }

    @Test
    fun `AI returning NoMatch on genre falls back to matching playlist without second AI call`() = runTest {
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
                CarVoiceIntentOutcome.NoMatch
            },
        )
        val play = v.play(CarVoiceRequest.Genre("shoegaze"))
        assertEquals(1, calls)
        assertEquals(listOf("Track in p1"), play?.tracks?.map { it.title })
    }

    @Test
    fun `AI more like this receives currentTrack and falls back to current artist when AI returns NoMatch`() = runTest {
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
                CarVoiceIntentOutcome.NoMatch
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
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(kind = "album", title = "Sunbather", artist = "Deafheaven"),
                )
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
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        tracks = listOf(CarVoiceTrackSeed("Song", "Artist")),
                    ),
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
    fun `interpreter returns Skipped without resolving provider when disabled or unconfigured`() = runTest {
        var resolved = 0
        val disabled = CarVoiceIntentInterpreter(
            resolveProvider = {
                resolved++
                ResolvedAiProvider(fakeProvider { AiChatResponse("""{"kind":"artist","artist":"Radiohead"}""") }, AiProviderConfig())
            },
            isEnabled = { false },
        )
        assertEquals(CarVoiceIntentOutcome.Skipped, disabled.interpret(CarVoiceIntentInput("play radiohead")))
        assertEquals(0, resolved)

        val unconfigured = CarVoiceIntentInterpreter(
            resolveProvider = { null },
            isEnabled = { true },
        )
        assertEquals(CarVoiceIntentOutcome.Skipped, unconfigured.interpret(CarVoiceIntentInput("play radiohead")))
    }

    @Test
    fun `interpreter returns Unavailable when provider times out without backing off`() = runTest {
        var calls = 0
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    fakeProvider {
                        calls++
                        if (calls == 1) {
                            delay(5_000)
                        }
                        AiChatResponse("""{"kind":"artist","artist":"Slowdive"}""")
                    },
                    AiProviderConfig(apiKey = "k"),
                )
            },
            isEnabled = { true },
            timeoutMs = 500,
        )
        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("something chill")))
        val next = interpreter.interpret(CarVoiceIntentInput("something chill"))
        assertTrue(next is CarVoiceIntentOutcome.Interpreted)
        assertEquals(2, calls)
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
        val outcome = interpreter.interpret(CarVoiceIntentInput("that pink album"))
        assertTrue(outcome is CarVoiceIntentOutcome.Interpreted)
        assertEquals(ChatRole.ASSISTANT, captured.last().role)
        assertEquals("{", captured.last().content)
        assertEquals("album", outcome.result.kind)
        assertEquals("Loveless", outcome.result.title)
        assertEquals("My Bloody Valentine", outcome.result.artist)
    }

    @Test
    fun `interpreter returns Unavailable on provider exception and rethrows CancellationException`() = runTest {
        val failing = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(fakeProvider { error("boom") }, AiProviderConfig())
            },
            isEnabled = { true },
        )
        assertEquals(CarVoiceIntentOutcome.Unavailable, failing.interpret(CarVoiceIntentInput("play something")))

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
    fun `interpreter backs off for 30 minutes after quota or auth error and resumes after window`() = runTest {
        var clock = 1_000L
        var calls = 0
        var shouldFail = true
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    fakeProvider(id = "chatgpt") {
                        calls++
                        if (shouldFail) {
                            throw AiProviderHttpException("chatgpt", 429, "You exceeded your current quota", "ChatGPT API error (429)")
                        }
                        AiChatResponse("""{"kind":"artist","artist":"Slowdive"}""")
                    },
                    AiProviderConfig(apiKey = "key-1", model = "gpt-4o-mini"),
                )
            },
            isEnabled = { true },
            backoffMs = CAR_VOICE_AI_BACKOFF_MS,
            nowMs = { clock },
        )

        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("90s shoegaze")))
        assertEquals(1, calls)

        // Still inside 30-minute window: skips provider immediately and reports Unavailable.
        clock += CAR_VOICE_AI_BACKOFF_MS - 1
        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("late night driving")))
        assertEquals(1, calls)

        // Once 30 minutes elapse, retries and clears backoff on success.
        shouldFail = false
        clock += 1
        val recovered = interpreter.interpret(CarVoiceIntentInput("90s shoegaze"))
        assertTrue(recovered is CarVoiceIntentOutcome.Interpreted)
        assertEquals(2, calls)
    }

    @Test
    fun `interpreter bypasses backoff immediately when user updates api key or switches provider`() = runTest {
        var clock = 10_000L
        var calls = 0
        var apiKey = "revoked-key"
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    fakeProvider(id = "claude") {
                        calls++
                        if (apiKey == "revoked-key") {
                            throw AiProviderHttpException("claude", 401, "authentication_error", "Invalid API key")
                        }
                        AiChatResponse("""{"kind":"artist","artist":"Slowdive"}""")
                    },
                    AiProviderConfig(apiKey = apiKey, model = "claude-sonnet"),
                )
            },
            isEnabled = { true },
            nowMs = { clock },
        )

        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("chill music")))
        assertEquals(1, calls)
        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("sad music")))
        assertEquals(1, calls)

        // User fixes the key in Settings -> retries right away without waiting 30 minutes.
        apiKey = "fresh-key"
        val outcome = interpreter.interpret(CarVoiceIntentInput("chill music"))
        assertTrue(outcome is CarVoiceIntentOutcome.Interpreted)
        assertEquals(2, calls)
    }

    @Test
    fun `shouldBackOffAiVoiceError classifies quota auth and billing errors vs transient failures`() {
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("chatgpt", 429, "quota", "429")))
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("claude", 401, "auth", "Invalid API key")))
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("gemini", 403, "PERMISSION_DENIED", "403")))
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("chatgpt", 404, "model not found", "404")))
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("gemini", 400, "API key not valid. Please pass a valid API key.", "API key not valid")))
        assertTrue(shouldBackOffAiVoiceError(AiProviderHttpException("claude", 400, "Your credit balance is too low", "credit balance")))
        assertTrue(shouldBackOffAiVoiceError(IllegalStateException("OpenRouter HTTP 402: Insufficient credits")))
        assertTrue(shouldBackOffAiVoiceError(Exception("Google AI API key not configured")))

        assertFalse(shouldBackOffAiVoiceError(AiProviderHttpException("gemini", 503, "high demand", "503")))
        assertFalse(shouldBackOffAiVoiceError(AiProviderHttpException("claude", 529, "overloaded", "529")))
        assertFalse(shouldBackOffAiVoiceError(Exception("Unable to resolve host api.openai.com")))
        assertFalse(shouldBackOffAiVoiceError(Exception("Gemini blocked the request: SAFETY")))
    }

    @Test
    fun `AI failure or cooldown returns AiUnavailable with shared CarMessages copy when search misses`() = runTest {
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = { CarVoiceIntentOutcome.Unavailable },
        )

        val moodReq = CarVoiceRequest.Genre("90s shoegaze")
        assertEquals(CarVoiceAnswer.AiUnavailable, v.answer(moodReq))
        assertEquals(CarMessages.VOICE_AI_UNAVAILABLE, v.answer(moodReq).failureMessage())
        assertEquals(CarVoiceMatchAnswer.AiUnavailable, v.match(moodReq))
        assertEquals(CarMessages.VOICE_AI_UNAVAILABLE, v.match(moodReq).failureMessage())

        // Miss-fallback path also reports AiUnavailable when AI failed.
        val missReq = CarVoiceRequest.Words("cosmic horror technical death metal")
        assertEquals(CarVoiceAnswer.AiUnavailable, v.answer(missReq))
        assertEquals(CarVoiceMatchAnswer.AiUnavailable, v.match(missReq))
    }

    @Test
    fun `AI failure still plays when normal search finds a match`() = runTest {
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { listOf(Playlist(id = "p1", name = "Shoegaze")) },
            playlistPlay = {
                CarPlayRequest(listOf(Track(id = "t1", title = "Alison", artist = "Slowdive")), 0, null)
            },
            interpretIntent = { CarVoiceIntentOutcome.Unavailable },
        )
        val answer = v.answer(CarVoiceRequest.Genre("shoegaze"))
        assertTrue(answer is CarVoiceAnswer.Play)
        assertEquals(listOf("Alison"), answer.request.tracks.map { it.title })
    }

    @Test
    fun `Skipped or NoMatch AI returns plain NotFound instead of AiUnavailable`() = runTest {
        val skipped = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = { CarVoiceIntentOutcome.Skipped },
        )
        assertEquals(CarVoiceAnswer.NotFound, skipped.answer(CarVoiceRequest.Genre("90s shoegaze")))

        val noMatch = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = { CarVoiceIntentOutcome.NoMatch },
        )
        assertEquals(CarVoiceAnswer.NotFound, noMatch.answer(CarVoiceRequest.Words("zzzxxyyqqq")))
    }

    @Test
    fun `TRACKS seeds are verified via findRequestedTrack keeping order dropping unfound and repeats`() = runTest {
        val catalog = mapOf(
            "slowdive alison" to listOf(
                TrackSearchResult("Alison", "Slowdive", album = "Souvlaki", duration = 231_000, spotifyId = "sp-1"),
            ),
            "my bloody valentine when you sleep" to listOf(
                TrackSearchResult("When You Sleep - Remastered", "My Bloody Valentine", album = "Loveless", spotifyId = "sp-2"),
            ),
            "cocteau twins heaven or las vegas" to listOf(
                TrackSearchResult("Heaven or Las Vegas", "Cocteau Twins", album = "Heaven or Las Vegas", spotifyId = "sp-3"),
            ),
        )
        val v = CarVoice(
            search = { query, _ ->
                catalog.entries.firstOrNull { query.equals(it.key, ignoreCase = true) }?.value ?: emptyList()
            },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        title = "90s Shoegaze",
                        tracks = listOf(
                            CarVoiceTrackSeed("Hallucinated Opening Track", "Blood Incantation"),
                            CarVoiceTrackSeed("When You Sleep", "My Bloody Valentine"),
                            CarVoiceTrackSeed("Alison", "Slowdive"),
                            CarVoiceTrackSeed("When You Sleep (Remastered)", "My Bloody Valentine"),
                            CarVoiceTrackSeed("Another Fake Song", "Unknown Band"),
                            CarVoiceTrackSeed("Heaven or Las Vegas", "Cocteau Twins"),
                            CarVoiceTrackSeed("Alison", "Slowdive"),
                        ),
                    ),
                )
            },
        )

        val answer = v.answer(CarVoiceRequest.Genre("90s shoegaze"))
        assertTrue(answer is CarVoiceAnswer.Play)
        assertEquals(
            listOf("When You Sleep - Remastered", "Alison", "Heaven or Las Vegas"),
            answer.request.tracks.map { it.title },
        )
        assertEquals(listOf("sp-2", "sp-1", "sp-3"), answer.request.tracks.map { it.spotifyId })
    }

    @Test
    fun `TRACKS seeds find local files when streaming search returns empty`() = runTest {
        val localTrack = Track(
            id = "local-1",
            title = "Basement Demo",
            artist = "Zzqart",
            album = "Demos",
            duration = 180_000,
            resolver = "localfiles",
        )
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { listOf(localTrack) },
            playlists = { emptyList() },
            playlistPlay = { null },
            localFiles = { listOf(localTrack) },
        )
        val play = v.play(
            CarVoiceMatch(
                kind = CarVoiceKind.TRACKS,
                title = "Local Mix",
                tracks = listOf(
                    CarVoiceTrackSeed("Basement Demo", "Zzqart"),
                    CarVoiceTrackSeed("Missing Track", "Nobody"),
                ),
            ),
        )
        assertEquals(listOf("Basement Demo"), play?.tracks?.map { it.title })
    }

    @Test
    fun `TRACKS with no verified seeds is treated as a miss and falls back to deterministic match`() = runTest {
        val vNoFallback = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { emptyList() },
            playlistPlay = { null },
            interpretIntent = {
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        title = "Made Up Mix",
                        tracks = listOf(
                            CarVoiceTrackSeed("Fake Song One", "Fake Artist"),
                            CarVoiceTrackSeed("Fake Song Two", "Another Fake"),
                        ),
                    ),
                )
            },
        )
        assertEquals(CarVoiceAnswer.NotFound, vNoFallback.answer(CarVoiceRequest.Genre("shoegaze")))
        assertNull(
            vNoFallback.play(
                CarVoiceMatch(
                    kind = CarVoiceKind.TRACKS,
                    title = "Made Up Mix",
                    tracks = listOf(CarVoiceTrackSeed("Fake Song One", "Fake Artist")),
                ),
            ),
        )

        val vWithPlaylist = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { null },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { listOf(Playlist(id = "p1", name = "Shoegaze")) },
            playlistPlay = {
                CarPlayRequest(listOf(Track(id = "t1", title = "Alison", artist = "Slowdive")), 0, null)
            },
            interpretIntent = {
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        title = "Made Up Mix",
                        tracks = listOf(CarVoiceTrackSeed("Fake Song One", "Fake Artist")),
                    ),
                )
            },
        )
        val fallback = vWithPlaylist.answer(CarVoiceRequest.Genre("shoegaze"))
        assertTrue(fallback is CarVoiceAnswer.Play)
        assertEquals(listOf("Alison"), fallback.request.tracks.map { it.title })
    }

    @Test
    fun `interpreter bypasses backoff immediately when generic plugin configFingerprint changes`() = runTest {
        var clock = 10_000L
        var calls = 0
        var pluginConfigJson = """{"baseUrl":"https://bad.example/v1","apiKey":"old"}"""
        val interpreter = CarVoiceIntentInterpreter(
            resolveProvider = {
                ResolvedAiProvider(
                    provider = fakeProvider(id = "customllm") {
                        calls++
                        if ("old" in pluginConfigJson) {
                            throw IllegalStateException("HTTP 401: Unauthorized")
                        }
                        AiChatResponse("""{"kind":"artist","artist":"Slowdive"}""")
                    },
                    // Generic-settings .axe plugins keep AiProviderConfig fields empty/default.
                    config = AiProviderConfig(),
                    configFingerprint = pluginConfigJson,
                )
            },
            isEnabled = { true },
            nowMs = { clock },
        )

        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("chill music")))
        assertEquals(1, calls)
        assertEquals(CarVoiceIntentOutcome.Unavailable, interpreter.interpret(CarVoiceIntentInput("sad music")))
        assertEquals(1, calls)

        // User edits the generic plugin's settings -> configFingerprint changes -> retries immediately.
        pluginConfigJson = """{"baseUrl":"https://good.example/v1","apiKey":"fresh"}"""
        val outcome = interpreter.interpret(CarVoiceIntentInput("chill music"))
        assertTrue(outcome is CarVoiceIntentOutcome.Interpreted)
        assertEquals(2, calls)
    }

    @Test
    fun `Siri two phase match then play falls back when AI TRACKS seeds all miss`() = runTest {
        val current = Track(id = "c", title = "Alison", artist = "Slowdive", album = "Souvlaki")
        val v = CarVoice(
            search = { _, _ -> emptyList() },
            artistTopSongs = { name ->
                CatalogQueue(
                    listOf(Track(id = "s", title = "Souvlaki Space Station", artist = name)),
                    PlaybackContext("artist", name),
                )
            },
            album = { _, _ -> null },
            songs = { emptyList() },
            playlists = { listOf(Playlist(id = "p1", name = "Shoegaze")) },
            playlistPlay = { id ->
                CarPlayRequest(
                    listOf(Track(id = "t1", title = "Playlist Track $id", artist = "Slowdive")),
                    0,
                    null,
                    PlaybackContext("playlist", "Shoegaze", id),
                )
            },
            interpretIntent = {
                CarVoiceIntentOutcome.Interpreted(
                    CarVoiceIntentResult(
                        kind = "tracks",
                        title = "Made Up Mix",
                        tracks = listOf(CarVoiceTrackSeed("Hallucinated Song", "Nobody")),
                    ),
                )
            },
        )

        // Phase 1 -> serialize -> Phase 2 for Genre falls back to matching playlist.
        val genreFound = v.match(CarVoiceRequest.Genre("shoegaze")) as CarVoiceMatchAnswer.Found
        val genreRoundTripped = carVoiceMatchOrNull(carVoiceMatchId(genreFound.match))!!
        val genrePlayed = v.play(genreRoundTripped)
        assertEquals(listOf("Playlist Track p1"), genrePlayed?.tracks?.map { it.title })

        // Phase 1 -> serialize -> Phase 2 for "more like this" falls back to currentTrack's artist.
        val moreReq = CarVoiceRequest.Words("more like this", CarVoiceHints(reference = VoiceReference.CURRENTLY_PLAYING))
        val moreFound = v.match(moreReq, currentTrack = current) as CarVoiceMatchAnswer.Found
        val moreRoundTripped = carVoiceMatchOrNull(carVoiceMatchId(moreFound.match))!!
        val morePlayed = v.play(moreRoundTripped)
        assertEquals(listOf("Souvlaki Space Station"), morePlayed?.tracks?.map { it.title })
    }

    @Test
    fun `system prompt embeds shared AiPromptRules matching ChatContextProvider`() {
        val prompt = CarVoiceIntentInterpreter.SYSTEM_PROMPT
        assertTrue(AiPromptRules.HOW_MANY_TRACKS in prompt)
        assertTrue(AiPromptRules.MUSIC_LIKE_X in prompt)
        assertTrue(prompt.contains("never repeat the currently playing track", ignoreCase = true))
        assertTrue(prompt.contains("never invent track titles", ignoreCase = true))
    }
}
