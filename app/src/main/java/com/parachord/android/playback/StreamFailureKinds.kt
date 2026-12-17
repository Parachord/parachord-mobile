package com.parachord.android.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.parachord.shared.playback.StreamFailureKind
import com.parachord.shared.playback.streamFailureKindForStatus

/**
 * ExoPlayer's [error] for an `html5Stream` play as the shared
 * [StreamFailureKind] (#980), which the shared `recoversStaleSource` rule reads:
 * a body the parser can't read is a server that answered without audio, and
 * an HTTP status reads as the shared [streamFailureKindForStatus] says (404 /
 * 410 gone, 401 / 403 the plug-in's credentials).
 */
fun streamFailureKind(error: PlaybackException): StreamFailureKind = when (error.errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    -> StreamFailureKind.NOT_AUDIO
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
        httpStatus(error)?.let(::streamFailureKindForStatus) ?: StreamFailureKind.OTHER
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_TIMEOUT,
    -> StreamFailureKind.NETWORK
    else -> StreamFailureKind.OTHER
}

/** The HTTP status the server answered with, from the error's cause chain; null when there is none. */
internal fun httpStatus(error: PlaybackException): Int? =
    generateSequence<Throwable>(error) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.responseCode
