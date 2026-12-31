package com.parachord.shared.car

import com.parachord.shared.ai.ActiveAiProvider
import com.parachord.shared.ai.AiPromptRules
import com.parachord.shared.ai.AiProviderErrors
import com.parachord.shared.ai.AiProviderHttpException
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.ResolvedAiProvider
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Timeout for Shuffleupagus voice intent interpretation on Android. */
const val CAR_VOICE_AI_WAIT_MS = 8_000L

/**
 * How long voice intent skips the same AI provider/config after a quota, billing,
 * or auth error (matches Recommendations' 30-minute Shuffleupagus retry spacing).
 */
const val CAR_VOICE_AI_BACKOFF_MS = 30L * 60 * 1000L

/** Outcome of asking [CarVoiceIntentInterpreter] to interpret a voice request. */
sealed interface CarVoiceIntentOutcome {
    /** AI wasn't asked (setting off or no AI provider configured). */
    data object Skipped : CarVoiceIntentOutcome

    /** AI answered cleanly with a structured target. */
    data class Interpreted(val result: CarVoiceIntentResult) : CarVoiceIntentOutcome

    /** AI answered cleanly without matching a real musical target (e.g. `kind = "unknown"`). */
    data object NoMatch : CarVoiceIntentOutcome

    /** AI couldn't answer (provider failure, timeout, or cooling down after a quota/key error). */
    data object Unavailable : CarVoiceIntentOutcome
}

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
    private val backoffMs: Long = CAR_VOICE_AI_BACKOFF_MS,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    constructor(
        activeAiProvider: ActiveAiProvider,
        isEnabled: suspend () -> Boolean,
        timeoutMs: Long = CAR_VOICE_AI_WAIT_MS,
        backoffMs: Long = CAR_VOICE_AI_BACKOFF_MS,
        nowMs: () -> Long = ::currentTimeMillis,
    ) : this(
        resolveProvider = activeAiProvider::resolve,
        isEnabled = isEnabled,
        timeoutMs = timeoutMs,
        backoffMs = backoffMs,
        nowMs = nowMs,
    )

    private data class ProviderFingerprint(
        val providerId: String,
        val apiKey: String,
        val model: String,
        val endpoint: String,
        val configFingerprint: String,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val backoffMutex = Mutex()
    private var backedOffFingerprint: ProviderFingerprint? = null
    private var backedOffUntilMs: Long = 0L

    suspend fun interpret(input: CarVoiceIntentInput): CarVoiceIntentOutcome {
        if (!isEnabled()) return CarVoiceIntentOutcome.Skipped
        var activeFingerprint: ProviderFingerprint? = null
        var activeProviderId: String? = null
        return try {
            var completed = false
            val outcome = withTimeoutOrNull(timeoutMs) {
                val active = resolveProvider()
                if (active == null) {
                    completed = true
                    return@withTimeoutOrNull CarVoiceIntentOutcome.Skipped
                }
                val fingerprint = ProviderFingerprint(
                    providerId = active.provider.id,
                    apiKey = active.config.apiKey,
                    model = active.config.model,
                    endpoint = active.config.endpoint,
                    configFingerprint = active.configFingerprint,
                )
                activeFingerprint = fingerprint
                activeProviderId = active.provider.id

                val now = nowMs()
                val coolingDown = backoffMutex.withLock {
                    backedOffFingerprint == fingerprint && now < backedOffUntilMs
                }
                if (coolingDown) {
                    Log.d(TAG, "Voice intent skipped: ${active.provider.id} cooling down")
                    completed = true
                    return@withTimeoutOrNull CarVoiceIntentOutcome.Unavailable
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
                backoffMutex.withLock {
                    if (backedOffFingerprint == fingerprint) {
                        backedOffFingerprint = null
                        backedOffUntilMs = 0L
                    }
                }
                val raw = if (active.provider.id == "claude" && !response.content.trimStart().startsWith("{")) {
                    "{" + response.content
                } else {
                    response.content
                }
                val parsed = parseVoiceIntentResult(raw, json)
                completed = true
                if (parsed != null) CarVoiceIntentOutcome.Interpreted(parsed) else CarVoiceIntentOutcome.NoMatch
            }
            if (!completed) {
                Log.w(TAG, "Voice intent interpretation timed out after ${timeoutMs}ms")
                CarVoiceIntentOutcome.Unavailable
            } else {
                outcome ?: CarVoiceIntentOutcome.Unavailable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val redacted = AiProviderErrors.redactSecrets(e.message.orEmpty())
            val fingerprint = activeFingerprint
            if (fingerprint != null && shouldBackOffAiVoiceError(e)) {
                val until = nowMs() + backoffMs
                backoffMutex.withLock {
                    backedOffFingerprint = fingerprint
                    backedOffUntilMs = until
                }
                Log.w(
                    TAG,
                    "Voice intent backing off ${activeProviderId ?: fingerprint.providerId} for ${backoffMs / 60_000}m: $redacted",
                )
            } else {
                Log.w(TAG, "Voice intent interpretation failed: $redacted")
            }
            CarVoiceIntentOutcome.Unavailable
        }
    }

    companion object {
        private const val TAG = "CarVoiceAiIntent"
        internal const val MAX_PLAYLISTS_IN_PROMPT = 30

        internal val SYSTEM_PROMPT = buildString {
            appendLine("You interpret voice music playback requests for Parachord.")
            appendLine(
                "Respond with JSON only, no markdown, no commentary, and no tool calls " +
                    "(return tracks in the JSON \"tracks\" array instead of calling queue_add).",
            )
            appendLine(
                "Schema: {\"kind\":\"album\"|\"song\"|\"artist\"|\"playlist\"|\"tracks\"|\"unknown\"," +
                    "\"title\":\"optional canonical title\",\"artist\":\"optional canonical artist\"," +
                    "\"playlist\":\"optional playlist name\"," +
                    "\"tracks\":[{\"title\":\"...\",\"artist\":\"...\"}]}.",
            )
            appendLine("Fix speech-to-text typos when confident.")
            appendLine(
                "For genres, moods, eras, \"more like this\", or open-ended requests, set kind to \"tracks\" " +
                    "and return real, existing tracks by real artists (never genre names as titles, never invent track titles, never repeat the currently playing track).",
            )
            appendLine(AiPromptRules.HOW_MANY_TRACKS)
            appendLine(AiPromptRules.MUSIC_LIKE_X)
            appendLine("If the request clearly matches a listed playlist, set kind to \"playlist\".")
            append("If you cannot determine a real musical target, set kind to \"unknown\".")
        }
    }
}

private val BACKOFF_STATUS_CODE = Regex("""\b(?:401|402|403|404|429)\b""")

private val BACKOFF_ERROR_MARKERS = listOf(
    "quota",
    "exceeded",
    "rate limit",
    "too many requests",
    "resource_exhausted",
    "resource exhausted",
    "unauthorized",
    "forbidden",
    "permission_denied",
    "permission denied",
    "invalid api key",
    "api key not valid",
    "api key not configured",
    "incorrect api key",
    "authentication_error",
    "authentication failed",
    "billing",
    "credit balance",
    "insufficient credits",
    "payment required",
    "model not found",
)

/**
 * True for errors that won't heal on the next voice request (quota/billing, rate limit,
 * invalid/revoked key, missing model). Transient network failures, timeouts, and 5xx
 * overload errors return false so the next request can still try Shuffleupagus.
 */
internal fun shouldBackOffAiVoiceError(error: Throwable): Boolean {
    if (error is AiProviderHttpException && error.status in setOf(401, 402, 403, 404, 429)) {
        return true
    }
    val combined = buildString {
        append(error.message.orEmpty())
        if (error is AiProviderHttpException) {
            append(' ')
            append(error.providerMessage)
        }
    }
    val redacted = AiProviderErrors.redactSecrets(combined)
    if (AiProviderErrors.isConnectionFailure(redacted)) return false
    if (BACKOFF_STATUS_CODE.containsMatchIn(redacted)) return true
    val lower = redacted.lowercase()
    return BACKOFF_ERROR_MARKERS.any { it in lower }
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
