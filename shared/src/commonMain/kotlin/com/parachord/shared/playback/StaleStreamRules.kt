package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource

/**
 * The key a track's one stale-source recovery is remembered under: per track
 * and plug-in, while the app runs. Null when there is nothing to ask about.
 */
fun staleSourceAttemptKey(trackId: String?, artist: String?, title: String?, pluginId: String?): String? {
    if (trackId.isNullOrBlank() || artist.isNullOrBlank() || title.isNullOrBlank() || pluginId.isNullOrBlank()) return null
    return "$trackId|$pluginId"
}

/** Why a stream URL could not be played. */
enum class StreamFailureKind { NOT_AUDIO, GONE, AUTH, NETWORK, OTHER }

/**
 * What a stream server's HTTP [status] says about a failed play, on both apps:
 * 404 / 410 is a track id the server no longer has, 401 / 403 is the plug-in's
 * credentials, 502 / 503 / 504 is a gateway/server outage; anything else says
 * nothing (null).
 */
fun streamFailureKindForStatus(status: Int): StreamFailureKind? = when (status) {
    404, 410 -> StreamFailureKind.GONE
    401, 403 -> StreamFailureKind.AUTH
    502, 503, 504 -> StreamFailureKind.NETWORK
    else -> null
}

/** Only a server that answered without audio is a stale id; offline never is. */
fun recoversStaleSource(kind: StreamFailureKind, online: Boolean): Boolean =
    online && (kind == StreamFailureKind.NOT_AUDIO || kind == StreamFailureKind.GONE)

/** What re-asking the plug-in for a track produced. */
sealed interface ReaskResult {
    data class Recovered(val source: ResolvedSource) : ReaskResult
    data object NothingNew : ReaskResult
    data object CouldNotAsk : ReaskResult
}

/** What a stale-source failure does next. */
sealed interface StaleFailure {
    data class Replay(val source: ResolvedSource) : StaleFailure
    data object NextSource : StaleFailure
    data object StartFailed : StaleFailure
}

/** [reask] is null when this track's one attempt was already used. */
fun staleFailureFor(reask: ReaskResult?): StaleFailure = when (reask) {
    null -> StaleFailure.NextSource
    is ReaskResult.Recovered -> StaleFailure.Replay(reask.source)
    ReaskResult.NothingNew -> StaleFailure.NextSource
    ReaskResult.CouldNotAsk -> StaleFailure.StartFailed
}
