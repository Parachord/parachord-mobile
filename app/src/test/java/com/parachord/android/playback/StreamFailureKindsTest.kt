package com.parachord.android.playback

import android.app.Application
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.parachord.shared.playback.StreamFailureKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ExoPlayer's error for an `html5Stream` play, as the shared failure kind (#980). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StreamFailureKindsTest {

    private fun error(code: Int, cause: Throwable? = null) = PlaybackException("failed", cause, code)

    private fun http(status: Int) = error(
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        HttpDataSource.InvalidResponseCodeException(
            status, null, null, emptyMap(), DataSpec(Uri.parse("https://nav.example/rest/stream.view")), ByteArray(0),
        ),
    )

    @Test
    fun `a container the parser can't read is not audio`() {
        assertEquals(StreamFailureKind.NOT_AUDIO, streamFailureKind(error(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)))
        assertEquals(StreamFailureKind.NOT_AUDIO, streamFailureKind(error(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)))
    }

    @Test
    fun `404 and 410 are gone`() {
        assertEquals(StreamFailureKind.GONE, streamFailureKind(http(404)))
        assertEquals(StreamFailureKind.GONE, streamFailureKind(http(410)))
    }

    @Test
    fun `401 and 403 are auth`() {
        assertEquals(StreamFailureKind.AUTH, streamFailureKind(http(401)))
        assertEquals(StreamFailureKind.AUTH, streamFailureKind(http(403)))
    }

    @Test
    fun `502 503 and 504 are network`() {
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(http(502)))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(http(503)))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(http(504)))
    }

    @Test
    fun `another HTTP status is other`() {
        assertEquals(StreamFailureKind.OTHER, streamFailureKind(http(500)))
        assertEquals(StreamFailureKind.OTHER, streamFailureKind(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)))
    }

    @Test
    fun `the network codes are network`() {
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)))
        assertEquals(StreamFailureKind.NETWORK, streamFailureKind(error(PlaybackException.ERROR_CODE_TIMEOUT)))
    }

    @Test
    fun `anything else is other`() {
        assertEquals(StreamFailureKind.OTHER, streamFailureKind(error(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertEquals(StreamFailureKind.OTHER, streamFailureKind(error(PlaybackException.ERROR_CODE_UNSPECIFIED)))
    }
}
