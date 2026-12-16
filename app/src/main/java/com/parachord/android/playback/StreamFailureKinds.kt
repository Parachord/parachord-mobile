package com.parachord.android.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.parachord.shared.playback.StreamFailureKind

/**
 * ExoPlayer's [error] for an `html5Stream` play as the shared
 * [StreamFailureKind] (#980), which the shared `recoversStaleSource` rule reads:
 * a body the parser can't read is a server that answered without audio, a
 * 404 / 410 is a song id the server no longer has.
 */
fun streamFailureKind(error: PlaybackException): StreamFailureKind = when (error.errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    -> StreamFailureKind.NOT_AUDIO
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> when (httpStatus(error)) {
        404, 410 -> StreamFailureKind.GONE
        401, 403 -> StreamFailureKind.AUTH
        else -> StreamFailureKind.OTHER
    }
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_TIMEOUT,
    -> StreamFailureKind.NETWORK
    else -> StreamFailureKind.OTHER
}

/** The HTTP status the server answered with, from the error's cause chain; null when there is none. */
private fun httpStatus(error: PlaybackException): Int? =
    generateSequence<Throwable>(error) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.responseCode
