package com.parachord.shared.playback

import io.ktor.client.HttpClient
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a stream URL will send (#980). A self-hosted server (Subsonic, Navidrome)
 * answers a song id it no longer has with HTTP 200 and an XML error document, which
 * the player reports only after it fails. Asking first lets the caller re-resolve
 * before anything plays. Mirrors desktop's `stream-url-probe.js`.
 *
 * - [AUDIO]: the URL will send a stream.
 * - [GONE]: the server clearly said it is not a stream (a document body, 404 or 410).
 * - [UNKNOWN]: no verdict (the request failed, timed out, was refused or was empty).
 *   The caller plays the URL as before and lets the player decide.
 */
enum class StreamVerdict { AUDIO, GONE, UNKNOWN }

/** A body that is a document, not audio: Subsonic's error XML, a JSON error, a proxy's HTML page. */
private val DOCUMENT_TYPE = Regex(
    """^(?:text/|application/(?:xml|xhtml\+xml|json|problem\+json|html\+xml|html))""",
    RegexOption.IGNORE_CASE,
)

private val OPAQUE_TYPE = Regex("""^(?:application|binary)/octet-stream$""", RegexOption.IGNORE_CASE)

/** The verdict a response carries: status first (a 404 never has a type worth reading), then type. */
fun streamVerdictForResponse(status: Int, contentType: String?): StreamVerdict {
    if (status == 404 || status == 410) return StreamVerdict.GONE
    if (status < 200 || status >= 300) return StreamVerdict.UNKNOWN
    // No body at all: nothing to play and nothing the caller can act on.
    if (status == 204 || status == 205) return StreamVerdict.UNKNOWN
    val type = (contentType ?: "").substringBefore(';').trim().lowercase()
    if (type.isEmpty() || type == "*/*") return StreamVerdict.AUDIO
    if (OPAQUE_TYPE.matches(type)) return StreamVerdict.AUDIO
    if (DOCUMENT_TYPE.containsMatchIn(type)) return StreamVerdict.GONE
    // audio/*, video/* (an MP4 stream) and anything else the server calls a stream.
    return StreamVerdict.AUDIO
}

/** Asks a stream URL what it is with one HEAD, without downloading it. */
class StreamUrlProbe(private val httpClient: HttpClient) {

    /**
     * Never throws except for cancellation: a request that cannot complete in
     * [timeoutMs] is [StreamVerdict.UNKNOWN], never [StreamVerdict.GONE]. The URL
     * carries a fresh token and salt on every play, so it is not cached and is never logged here.
     */
    suspend fun verdict(url: String, timeoutMs: Long = 2_000): StreamVerdict {
        if (url.isBlank()) return StreamVerdict.UNKNOWN
        return try {
            // Default, not the caller's context: the timeout counts real time (a test's
            // virtual clock would fire it the moment the engine suspends).
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(timeoutMs) {
                    val response = httpClient.head(url) { header(HttpHeaders.CacheControl, "no-store") }
                    streamVerdictForResponse(response.status.value, response.headers[HttpHeaders.ContentType])
                }
            } ?: StreamVerdict.UNKNOWN
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            StreamVerdict.UNKNOWN
        }
    }
}
