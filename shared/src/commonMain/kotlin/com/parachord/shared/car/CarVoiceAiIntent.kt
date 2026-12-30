package com.parachord.shared.car

import com.parachord.shared.ai.ActiveAiProvider
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.ResolvedAiProvider
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Timeout for Shuffleupagus voice intent interpretation on Android. */
const val CAR_VOICE_AI_WAIT_MS = 8_000L

/** Input passed to [CarVoiceIntentInterpreter] when interpreting a voice request. */
data class CarVoiceIntentInput(
    val utterance: String,
    val hints: CarVoiceHints = CarVoiceHints(),
    val playlistNames: List<String> = emptyList(),
    val currentTrackTitle: String? = null,
    val currentTrackArtist: String? = null,
    val currentTrackAlbum: String? = null,
)

/** Structured interpretation returned by Shuffleupagus for a voice request. */
@Serializable
data class CarVoiceIntentResult(
    val kind: String = "unknown",
    val title: String? = null,
    val artist: String? = null,
    val playlist: String? = null,
    val tracks: List<CarVoiceTrackSeed> = emptyList(),
)

/** Smart-trigger rules deciding when to call Shuffleupagus before deterministic search. */
object CarVoiceAiIntent {
    private val STRUCTURAL_CUES = Regex(
        """\b(?:title\s+track|the\s+whole|full\s+album|best\s+of)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val SOMETHING_PHRASE = Regex("""\bsomething\s+(\S+)""", RegexOption.IGNORE_CASE)

    private val NATURAL_LANGUAGE_CUES = Regex(
        """\b(?:(?:chill|sad|happy|party|mood|focus|study|calm|ambient|mellow|workout|relaxing|upbeat|energetic|vibes?)\s+(?:music|songs?|tracks?|vibes?|beats?|mix|playlist|tunes)|(?:music|songs?|tracks?)\s+(?:for|to|like)|similar\s+to|more\s+like|like\s+this|(?:best|top)\s+of|title\s+track|the\s+whole|full\s+album|(?:19)?[5-9]0s|(?:20)?[0-2]0s)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * True when [request] is better answered by Shuffleupagus up front rather than
     * waiting for deterministic search to miss. Deterministic requests (resume,
     * matched playlists, clean artist/album/song names, "latest album by X") return false.
     */
    fun shouldAskUpFront(request: CarVoiceRequest): Boolean = when (request) {
        CarVoiceRequest.Resume -> false
        is CarVoiceRequest.Genre -> true
        is CarVoiceRequest.Playlist -> false
        is CarVoiceRequest.Artist -> hasCurationHints(request.hints) || hasStructuralCue(request.hints.rawUtterance)
        is CarVoiceRequest.Album -> {
            // Deterministic "latest/oldest/year album by X" tries catalog years first.
            if (request.title.isBlank() && !request.artist.isNullOrBlank() &&
                (request.hints.sortOrder == VoiceSortOrder.NEWEST ||
                    request.hints.sortOrder == VoiceSortOrder.OLDEST ||
                    request.hints.releaseYearStart != null)
            ) {
                false
            } else {
                hasCurationHints(request.hints) ||
                    (request.title.isBlank() && request.artist.isNullOrBlank() && request.hints.releaseYearStart != null) ||
                    hasStructuralCue(request.hints.rawUtterance)
            }
        }
        is CarVoiceRequest.Track -> hasCurationHints(request.hints) || hasStructuralCue(request.hints.rawUtterance)
        is CarVoiceRequest.Words -> {
            if (request.query.isNotBlank() && carVoicePlaylistName(request.query) != null) {
                false
            } else {
                val hints = request.hints
                hasCurationHints(hints) ||
                    hints.reference == VoiceReference.CURRENTLY_PLAYING ||
                    hints.releaseYearStart != null ||
                    hasNaturalCue(hints.rawUtterance) ||
                    hasNaturalCue(request.query)
            }
        }
    }

    private fun hasCurationHints(hints: CarVoiceHints): Boolean =
        hints.sortOrder == VoiceSortOrder.RECOMMENDED ||
            hints.sortOrder == VoiceSortOrder.TRENDING ||
            !hints.mood.isNullOrBlank()

    private fun hasStructuralCue(text: String?): Boolean =
        !text.isNullOrBlank() && STRUCTURAL_CUES.containsMatchIn(text)

    private fun hasNaturalCue(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        if (NATURAL_LANGUAGE_CUES.containsMatchIn(text)) return true
        return SOMETHING_PHRASE.findAll(text).any { !it.groupValues[1].equals("by", ignoreCase = true) }
    }
}

/**
 * Calls the active configured AI provider (native or `.axe`) with a compact
 * JSON-only prompt carrying the full [CarVoiceHints] and current track context.
 */
class CarVoiceIntentInterpreter(
    private val resolveProvider: suspend () -> ResolvedAiProvider?,
    private val isEnabled: suspend () -> Boolean,
    private val timeoutMs: Long = CAR_VOICE_AI_WAIT_MS,
) {
    constructor(
        activeAiProvider: ActiveAiProvider,
        isEnabled: suspend () -> Boolean,
        timeoutMs: Long = CAR_VOICE_AI_WAIT_MS,
    ) : this(
        resolveProvider = activeAiProvider::resolve,
        isEnabled = isEnabled,
        timeoutMs = timeoutMs,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun interpret(input: CarVoiceIntentInput): CarVoiceIntentResult? {
        if (!isEnabled()) return null
        return try {
            var completed = false
            val result = withTimeoutOrNull(timeoutMs) {
                val active = resolveProvider()
                if (active == null) {
                    completed = true
                    return@withTimeoutOrNull null
                }
                val prompt = buildVoiceIntentPrompt(input)
                val messages = buildList {
                    add(ChatMessage(role = ChatRole.SYSTEM, content = SYSTEM_PROMPT))
                    add(ChatMessage(role = ChatRole.USER, content = prompt))
                    if (active.provider.id == "claude") {
                        add(ChatMessage(role = ChatRole.ASSISTANT, content = "{"))
                    }
                }
                val response = active.provider.chat(messages, tools = emptyList(), config = active.config)
                val raw = if (active.provider.id == "claude" && !response.content.trimStart().startsWith("{")) {
                    "{" + response.content
                } else {
                    response.content
                }
                val parsed = parseVoiceIntentResult(raw, json)
                completed = true
                parsed
            }
            if (!completed) {
                Log.w(TAG, "Voice intent interpretation timed out after ${timeoutMs}ms")
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Voice intent interpretation failed: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "CarVoiceAiIntent"
        internal const val MAX_PLAYLISTS_IN_PROMPT = 30

        internal const val SYSTEM_PROMPT =
            "You interpret voice music playback requests for Parachord. " +
                "Respond with JSON only, no markdown and no commentary. " +
                "Schema: {\"kind\":\"album\"|\"song\"|\"artist\"|\"playlist\"|\"tracks\"|\"unknown\"," +
                "\"title\":\"optional canonical title\",\"artist\":\"optional canonical artist\"," +
                "\"playlist\":\"optional playlist name\"," +
                "\"tracks\":[{\"title\":\"...\",\"artist\":\"...\"}]}. " +
                "Fix speech-to-text typos when confident. " +
                "For genres, moods, eras, \"more like this\", or open-ended requests, set kind to \"tracks\" " +
                "and return 10 real, existing tracks by real artists (never genre names as titles, never invent track titles). " +
                "For \"more like this\", \"similar to X\", or \"songs like X\", pick tracks by different artists " +
                "(at most one track by the seed artist, never repeat the currently playing track, and only one version per song). " +
                "If the request clearly matches a listed playlist, set kind to \"playlist\". " +
                "If you cannot determine a real musical target, set kind to \"unknown\"."
    }
}

internal fun buildVoiceIntentPrompt(input: CarVoiceIntentInput): String = buildString {
    appendLine("Request: ${input.utterance.trim()}")
    val h = input.hints
    h.rawUtterance?.takeIf { it.isNotBlank() && it.trim() != input.utterance.trim() }?.let {
        appendLine("Raw utterance: $it")
    }
    if (h.sortOrder != VoiceSortOrder.NONE) appendLine("Sort order: ${h.sortOrder.name.lowercase()}")
    if (h.reference != VoiceReference.NONE) appendLine("Reference: ${h.reference.name.lowercase()}")
    if (h.releaseYearStart != null) {
        val end = h.releaseYearEnd
        val era = if (end != null && end != h.releaseYearStart) "${h.releaseYearStart}-$end" else "${h.releaseYearStart}"
        appendLine("Era/year: $era")
    }
    h.genre?.takeIf { it.isNotBlank() }?.let { appendLine("Genre: $it") }
    h.mood?.takeIf { it.isNotBlank() }?.let { appendLine("Mood: $it") }
    if (!input.currentTrackTitle.isNullOrBlank()) {
        val albumPart = input.currentTrackAlbum?.takeIf { it.isNotBlank() }?.let { " (album: $it)" }.orEmpty()
        appendLine("Currently playing: ${input.currentTrackTitle} by ${input.currentTrackArtist.orEmpty()}$albumPart")
    }
    val playlists = input.playlistNames.map { it.trim() }.filter { it.isNotEmpty() }
        .take(CarVoiceIntentInterpreter.MAX_PLAYLISTS_IN_PROMPT)
    if (playlists.isNotEmpty()) {
        appendLine("User playlists: ${playlists.joinToString(", ")}")
    }
}.trimEnd()

internal fun parseVoiceIntentResult(
    raw: String,
    json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
): CarVoiceIntentResult? {
    val jsonStr = extractVoiceJsonObject(raw) ?: return null
    val parsed = try {
        json.decodeFromString(CarVoiceIntentResult.serializer(), jsonStr)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val kind = parsed.kind.trim().lowercase()
    return when (kind) {
        "album", "song", "artist", "playlist" -> parsed.copy(kind = kind)
        "tracks" -> parsed.copy(
            kind = kind,
            tracks = parsed.tracks.filter { it.title.isNotBlank() && it.artist.isNotBlank() },
        ).takeIf { it.tracks.isNotEmpty() }
        else -> null
    }
}

private fun extractVoiceJsonObject(content: String): String? {
    val start = content.indexOf('{')
    if (start == -1) return null
    var depth = 0
    var inString = false
    var escape = false
    for (i in start until content.length) {
        val c = content[i]
        if (escape) { escape = false; continue }
        if (c == '\\' && inString) { escape = true; continue }
        if (c == '"') { inString = !inString; continue }
        if (inString) continue
        if (c == '{') depth++
        if (c == '}') {
            depth--
            if (depth == 0) return content.substring(start, i + 1)
        }
    }
    return null
}
