package com.parachord.shared.ai

import com.parachord.shared.api.SecretRedaction

/**
 * What Shuffleupagus says when the AI provider's request fails. A port of
 * desktop's `src/renderer/lib/ai-provider-errors.js` (`describeProviderError`),
 * in its order and with its words: the plug-in's own wording first, then a
 * connection failure, then quota ("quota" / "exceeded") BEFORE a plain 429,
 * then a bad key, a missing model, a content-policy block, and last the
 * provider's own message cut to 100 characters.
 *
 * The order matters for OpenAI: a key with no credit answers 429
 * `insufficient_quota` ("You exceeded your current quota…"), which is a
 * billing problem, not a wait. The old mapping read every "429" as "Rate limit
 * exceeded. Please wait a moment and try again.", so a key that could never
 * work looked like a busy service.
 *
 * Change desktop's file first; `AiProviderErrorsTest` holds its vectors.
 */
object AiProviderErrors {

    const val CONNECTION = "Can't connect to the AI service. Check your internet connection."
    const val QUOTA = "API quota exceeded. Check your plan limits or try again later."
    const val RATE_LIMIT = "Rate limit reached. Please wait a moment and try again."
    const val INVALID_KEY = "Invalid API key. Please check your settings."
    const val MODEL_NOT_FOUND = "AI model not found. Check your settings or try a different model."
    const val CONTENT_POLICY = "Request was blocked by content policy. Try rephrasing."

    /** The chosen provider isn't one this app can send through (a plug-in that was turned off or never loaded). */
    const val UNAVAILABLE = "That AI provider isn't available."

    /** How much of a plug-in's own failure text the chat shows. */
    private const val MAX_PLUGIN_ERROR_CHARS = 300

    /**
     * A dead network, for any provider: the one branch a plug-in's own words
     * don't describe better than ours (a local server that isn't running and a
     * cloud API that can't be reached read the same). Kept apart so
     * [describePluginFailure] can use it.
     */
    fun isConnectionFailure(message: String?): Boolean =
        CONNECTION_MARKERS.any { it in redactSecrets(message ?: "").lowercase() }

    /**
     * A plug-in's own failure, shown as it said it: an `.axe` AI plug-in knows
     * its endpoint ("Set a Base URL first", "HTTP 404 — include the /v1 path")
     * where the keyword table would answer "AI model not found". A connection
     * failure still reads as [CONNECTION] (desktop's `describeProviderError`
     * with a plug-in's `describeError`).
     */
    fun describePluginFailure(message: String?): String {
        val text = redactSecrets(message ?: "")
        if (isConnectionFailure(text)) return CONNECTION
        val short = if (text.length > MAX_PLUGIN_ERROR_CHARS) text.take(MAX_PLUGIN_ERROR_CHARS) + "…" else text
        return short.ifBlank { "Unknown error" }
    }

    /**
     * Desktop matches the browser's "Failed to fetch"; on the phones a
     * connection failure is a JVM or Darwin exception with its own words, so
     * those join desktop's markers for the same branch.
     */
    private val CONNECTION_MARKERS = listOf(
        // desktop
        "failed to fetch", "econnrefused", "network",
        // JVM / OkHttp
        "unable to resolve host", "failed to connect", "connect timed out", "no address associated",
        // Darwin
        "internet connection appears to be offline", "could not connect to the server",
        // Ktor's HttpTimeout ("Request timeout has expired [url=…]")
        "timeout has expired",
    )

    /**
     * The message for a failed request whose error reads [message].
     * [pluginDescription] is the plug-in's own wording (desktop's
     * `describeError`), used as is when present.
     */
    fun describe(message: String?, pluginDescription: String? = null): String {
        if (!pluginDescription.isNullOrEmpty()) return pluginDescription
        val text = redactSecrets(message ?: "")
        val lower = text.lowercase()

        if (CONNECTION_MARKERS.any { it in lower }) return CONNECTION
        if ("quota" in lower || "exceeded" in lower) return QUOTA
        if ("429" in text || "rate limit" in lower) return RATE_LIMIT
        if ("401" in text || "unauthorized" in lower || "invalid api key" in lower) return INVALID_KEY
        if ("404" in text || "not found" in lower || "does not exist" in lower) return MODEL_NOT_FOUND
        if ("content policy" in lower || "safety" in lower) return CONTENT_POLICY

        val short = if (text.length > 100) text.substring(0, 100) + "…" else text
        return "Error: $short"
    }

    /**
     * [text] with credentials removed (shared [SecretRedaction.redactSecrets]):
     * a URL's `key=` (Gemini used to send its key in the query), `api_key=`,
     * `token=`, a Bearer token, and key literals. A timeout's message carries
     * the request URL, so this runs before anything is shown, saved or logged.
     */
    fun redactSecrets(text: String): String = SecretRedaction.redactSecrets(text)
}

/**
 * A provider's HTTP error, with what it said kept apart from the message the
 * chat reads, so the failure can be logged as provider, status and the
 * provider's own words. [message] keeps each provider's existing text.
 */
class AiProviderHttpException(
    val providerId: String,
    val status: Int,
    val providerMessage: String,
    message: String,
) : Exception(message)
