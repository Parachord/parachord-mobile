package com.parachord.shared.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What a Last.fm reply means, whatever the method. */
enum class LastFmReplyClass { OK, RATE_LIMITED, KEY_REFUSED, SESSION_INVALID, FAILED }

/**
 * Classifies a Last.fm reply (#718). 29 and HTTP 429 are rate limits; 10 and 26 mean the API key
 * is refused; 9 means the session key is invalid; 6 and 17 are answers (not found, login
 * required) the callers handle themselves; any other `error`, or a non-2xx, is a failure.
 * A 2xx body that doesn't parse is OK: the decoder fails on it as before.
 */
fun classifyLastFmReply(status: Int, body: String?): LastFmReplyClass {
    val error = if (body.isNullOrBlank()) null else try {
        Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content?.toIntOrNull()
    } catch (_: Exception) {
        null
    }
    return when (error) {
        29 -> LastFmReplyClass.RATE_LIMITED
        10, 26 -> LastFmReplyClass.KEY_REFUSED
        9 -> LastFmReplyClass.SESSION_INVALID
        6, 17 -> LastFmReplyClass.OK
        null -> when {
            status == 429 -> LastFmReplyClass.RATE_LIMITED
            status in 200..299 -> LastFmReplyClass.OK
            else -> LastFmReplyClass.FAILED
        }
        else -> LastFmReplyClass.FAILED
    }
}

/** Last.fm refused Parachord's API key, so the call wasn't answered. */
class LastFmUnavailableException : Exception(LastFmCopy.KEY_REFUSED)

/** Last.fm rejected the user's session key. */
class LastFmSessionInvalidException : Exception(LastFmCopy.SESSION_INVALID)

/** Last.fm failed the request (a non-2xx or an unexpected `error`). */
class LastFmRequestFailedException(val status: Int, val code: Int?) :
    Exception("Last.fm request failed ($status${if (code != null) ", error $code" else ""})")

object LastFmCopy {
    const val KEY_REFUSED =
        "Last.fm turned down Parachord’s API key, so Last.fm is unavailable for now. " +
            "Your scrobbles are saved and will be sent once it works again."
    const val SESSION_INVALID =
        "Last.fm signed you out. Sign in again to keep scrobbling. Your scrobbles are saved."
    /** The settings button that runs Last.fm's sign-in again while its session is invalid. */
    const val SIGN_IN_AGAIN = "Sign in again"
}
