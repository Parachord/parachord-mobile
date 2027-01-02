package com.parachord.android.playback.drm

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginDrmMediaSourceFactoryTest {

    private var prePlay = true
    private val policy = FastFailPrePlayLoadErrorHandlingPolicy(isPrePlay = { prePlay })
    private val defaultPolicy = DefaultLoadErrorHandlingPolicy()
    private val mediaLoadData = MediaLoadData(C.DATA_TYPE_MEDIA)

    private fun loadErrorInfo(
        bytesLoaded: Long,
        exception: IOException,
        errorCount: Int = 1,
    ): LoadErrorHandlingPolicy.LoadErrorInfo {
        val eventInfo = LoadEventInfo(
            1L,
            DataSpec(Uri.parse("https://nav.example/rest/stream.view")),
            Uri.parse("https://nav.example/rest/stream.view"),
            emptyMap(),
            0L,
            100L,
            bytesLoaded,
        )
        return LoadErrorHandlingPolicy.LoadErrorInfo(eventInfo, mediaLoadData, exception, errorCount)
    }

    private fun httpError(code: Int) = HttpDataSource.InvalidResponseCodeException(
        code, null, null, emptyMap(), DataSpec(Uri.parse("https://nav.example/rest/stream.view")), ByteArray(0),
    )

    @Test
    fun `4xx and 5xx HTTP errors fail immediately even after bytes were loaded`() {
        for (code in listOf(401, 403, 404, 500, 502, 503, 504)) {
            assertEquals(
                "HTTP $code should fail fast",
                C.TIME_UNSET,
                policy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 1024L, exception = httpError(code))),
            )
        }
    }

    @Test
    fun `pre-play failure with zero bytes loaded fails immediately without retry`() {
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 0L, exception = IOException("connect timeout"))),
        )
    }

    @Test
    fun `mid-stream transient failure after bytes loaded still gets a retry`() {
        assertNotEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 4096L, exception = IOException("socket reset"))),
        )
        assertEquals(1, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }

    @Test
    fun `after pre-play ends both retry delay and retry count delegate to default policy`() {
        prePlay = false

        val zeroBytesError = loadErrorInfo(bytesLoaded = 0L, exception = IOException("mid-track segment drop"))
        assertEquals(
            defaultPolicy.getRetryDelayMsFor(zeroBytesError),
            policy.getRetryDelayMsFor(zeroBytesError),
        )
        assertNotEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(zeroBytesError))

        val http503Error = loadErrorInfo(bytesLoaded = 1024L, exception = httpError(503))
        assertEquals(
            defaultPolicy.getRetryDelayMsFor(http503Error),
            policy.getRetryDelayMsFor(http503Error),
        )

        assertEquals(
            defaultPolicy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA),
            policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA),
        )
        assertEquals(
            defaultPolicy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST),
            policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST),
        )
    }

    @Test
    fun `DRM pre-play policy allows one 500ms retry on transient zero-byte failures`() {
        val drmPolicy = FastFailPrePlayLoadErrorHandlingPolicy(isPrePlay = { prePlay }, allowOneZeroByteRetry = true)

        assertEquals(
            500L,
            drmPolicy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 0L, exception = IOException("connect timeout"), errorCount = 1)),
        )
        assertEquals(
            500L,
            drmPolicy.getRetryDelayMsFor(
                loadErrorInfo(
                    bytesLoaded = 0L,
                    exception = HttpDataSource.HttpDataSourceException(
                        "socket reset",
                        DataSpec(Uri.parse("https://nav.example/rest/stream.view")),
                        2001,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    ),
                    errorCount = 1,
                ),
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            drmPolicy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 0L, exception = IOException("connect timeout"), errorCount = 2)),
        )
        for (code in listOf(401, 403, 404, 500, 503)) {
            assertEquals(
                "HTTP $code should fail fast even with DRM retry enabled",
                C.TIME_UNSET,
                drmPolicy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 0L, exception = httpError(code), errorCount = 1)),
            )
        }
        assertEquals(
            C.TIME_UNSET,
            drmPolicy.getRetryDelayMsFor(
                loadErrorInfo(bytesLoaded = 0L, exception = ParserException.createForMalformedManifest("bad mpd", null), errorCount = 1),
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            drmPolicy.getRetryDelayMsFor(loadErrorInfo(bytesLoaded = 0L, exception = FileNotFoundException("missing"), errorCount = 1)),
        )
    }
}
