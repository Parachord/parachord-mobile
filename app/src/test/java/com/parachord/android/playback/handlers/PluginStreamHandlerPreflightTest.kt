package com.parachord.android.playback.handlers

import android.app.Application
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.playback.PlaybackCacheRules
import com.parachord.shared.playback.StaleFailure
import com.parachord.shared.playback.StaleSourceAttempts
import com.parachord.shared.playback.StaleStreamRecovery
import com.parachord.shared.playback.StreamFailureKind
import com.parachord.shared.playback.StreamUrlProbe
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolvedSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [PluginStreamHandler.createMediaItem] checks a plug-in stream before it
 * plays (#980): a dead id is re-asked once and the fresh one plays; with
 * nothing new it throws [StaleStreamSourceException]; an unclear answer plays
 * the URL as before. Real [StaleStreamRecovery] over a [MockEngine] probe.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginStreamHandlerPreflightTest {

    private val oldUrl = "https://nav.example/rest/stream.view?id=old&t=tok&s=salt"
    private val newUrl = "https://nav.example/rest/stream.view?id=new&t=tok&s=salt"

    private val plugin = PluginManager.PluginInfo(
        id = "subsonic", name = "Subsonic", version = "0.3.3",
        capabilities = mapOf("resolve" to true, "stream" to true, "html5Stream" to true),
        requiresAuth = true,
    )

    private lateinit var pluginManager: PluginManager
    private lateinit var cache: TrackResolverCache
    private val sources = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    /** The probe's answer per URL; HEAD requests counted. */
    private val verdicts = mutableMapOf<String, HttpStatusCode>()
    private var probes = 0
    private var answer: ResolvedSource? = null
    private var resolveThrows = false
    private val saved = mutableListOf<Pair<ResolvedSource?, ResolvedSource>>()
    private val askedJson = mutableListOf<String>()

    private val track = TrackEntity(
        id = "t1", title = "Pyramid Song", artist = "Radiohead", album = "Amnesiac",
        resolver = "subsonic", sourceUrl = "subsonic:track:old", duration = 185000,
    )

    private fun subsonic(id: String, fields: Map<String, String>? = null) = ResolvedSource(
        url = "subsonic:track:$id", sourceType = "subsonic", resolver = "subsonic",
        pluginTrackId = id, confidence = 0.95,
        pluginFields = fields,
    )

    private fun recovery(): StaleStreamRecovery {
        val engine = MockEngine { request ->
            probes++
            val status = verdicts[request.url.toString()] ?: HttpStatusCode.OK
            val type = if (status == HttpStatusCode.OK) "audio/mpeg" else "text/plain"
            respond("", status, headersOf(HttpHeaders.ContentType, type))
        }
        return StaleStreamRecovery(
            probe = StreamUrlProbe(HttpClient(engine)),
            attempts = StaleSourceAttempts(),
            resolveSingle = { _, _, _, _ ->
                if (resolveThrows) throw IllegalStateException("plug-in timed out")
                answer
            },
            saveRecovered = { _, failed, fresh -> saved += failed to fresh },
        )
    }

    private fun handler() = PluginStreamHandler(pluginManager, cache, recovery())

    @Before
    fun setup() {
        pluginManager = mockk(relaxed = true)
        cache = mockk(relaxed = true)
        every { pluginManager.plugins } returns MutableStateFlow(listOf(plugin))
        every { pluginManager.html5StreamPlugin("subsonic") } returns plugin
        every { cache.trackSources } returns sources
        coEvery { cache.awaitLoaded() } returns Unit
        coEvery { pluginManager.getStreamUrl("subsonic", any()) } answers {
            val json: String = secondArg()
            askedJson += json
            if (json.contains(""""subsonicId":"new"""")) newUrl else oldUrl
        }
    }

    @Test
    fun `a gone URL with a fresh source plays the fresh URL`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.NotFound
        answer = subsonic("new")
        val item = handler().createMediaItem(track)
        assertEquals(newUrl, item.localConfiguration!!.uri.toString())
        assertEquals("t1", item.mediaId)
        assertTrue(askedJson.last().contains(""""subsonicId":"new""""))
        assertEquals(1, saved.size)
    }

    @Test
    fun `after a recovery the cache key names the fresh id`() = runTest {
        // URLs with no `id` parameter, so the key carries the id it is given.
        val deadUrl = "https://nav.example/rest/stream.view?t=tok&s=salt&n=1"
        val freshUrl = "https://nav.example/rest/stream.view?t=tok&s=salt&n=2"
        coEvery { pluginManager.getStreamUrl("subsonic", any()) } answers {
            val json: String = secondArg()
            if (json.contains(""""subsonicId":"new"""")) freshUrl else deadUrl
        }
        verdicts[deadUrl] = HttpStatusCode.NotFound
        answer = subsonic("new")
        val item = handler().createMediaItem(track)
        val key = item.localConfiguration!!.customCacheKey
        assertEquals(PlaybackCacheRules.buildStreamCacheKey("subsonic", freshUrl, "new"), key)
        assertNotEquals(PlaybackCacheRules.buildStreamCacheKey("subsonic", freshUrl, "old"), key)
    }

    @Test
    fun `a fresh source with no stream URL is a settings failure`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.NotFound
        answer = subsonic("new")
        coEvery { pluginManager.getStreamUrl("subsonic", any()) } answers {
            val json: String = secondArg()
            if (json.contains(""""subsonicId":"new"""")) null else oldUrl
        }
        try {
            handler().createMediaItem(track)
            fail("expected PluginStreamStartException")
        } catch (e: PluginStreamStartException) {
            // the settings message, as a null URL gives
        }
    }

    @Test
    fun `a gone URL with nothing new throws StaleStreamSourceException`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.NotFound
        answer = subsonic("old")
        try {
            handler().createMediaItem(track)
            fail("expected StaleStreamSourceException")
        } catch (e: StaleStreamSourceException) {
            assertEquals("Subsonic", e.serviceName)
            assertEquals("subsonic", e.pluginId)
            assertEquals(false, e.couldNotAsk)
        }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a gone URL whose plug-in could not answer throws with couldNotAsk`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.NotFound
        resolveThrows = true
        try {
            handler().createMediaItem(track)
            fail("expected StaleStreamSourceException")
        } catch (e: StaleStreamSourceException) {
            assertEquals(true, e.couldNotAsk)
        }
    }

    @Test
    fun `an unclear answer plays the original URL`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.InternalServerError
        answer = subsonic("new")
        val item = handler().createMediaItem(track)
        assertEquals(oldUrl, item.localConfiguration!!.uri.toString())
        assertEquals(1, probes)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `with no cache entry the failed source is the row's placeholder`() = runTest {
        verdicts[oldUrl] = HttpStatusCode.NotFound
        answer = subsonic("new")
        handler().createMediaItem(track)
        val failed = saved.single().first
        assertEquals("subsonic", failed?.resolver)
        assertEquals("subsonic:track:old", failed?.url)
        assertEquals("old", com.parachord.shared.resolver.pluginTrackIdOf(failed, "subsonic"))
    }

    @Test
    fun `the cache entry's plug-in fields go with the row's id`() = runTest {
        sources.value = mapOf(
            trackKey(track.title, track.artist) to listOf(subsonic("old", mapOf("suffix" to "flac"))),
        )
        handler().createMediaItem(track)
        val json = askedJson.single()
        assertTrue(json, json.contains(""""subsonicId":"old""""))
        assertTrue(json, json.contains(""""id":"old""""))
        assertTrue(json, json.contains(""""suffix":"flac""""))
    }

    @Test
    fun `a cached id other than the row's is not played — nor are its fields sent`() = runTest {
        sources.value = mapOf(
            trackKey(track.title, track.artist) to listOf(subsonic("other", mapOf("suffix" to "flac"))),
        )
        handler().createMediaItem(track)
        val json = askedJson.single()
        assertTrue(json, json.contains(""""subsonicId":"old""""))
        assertTrue(json, !json.contains("other"))
        assertTrue(json, !json.contains("flac"))
    }

    @Test
    fun `a recovery after a row-first play names the row's id as failed`() = runTest {
        sources.value = mapOf(trackKey(track.title, track.artist) to listOf(subsonic("other")))
        verdicts[oldUrl] = HttpStatusCode.NotFound
        answer = subsonic("new")
        handler().createMediaItem(track)
        assertEquals("old", saved.single().first?.pluginTrackId)
    }

    @Test
    fun `a DRM plain stream is never probed`() = runTest {
        val drm = plugin.copy(id = "amazon", name = "Amazon Music")
        every { pluginManager.drmPlainStreamPlugin("amazon") } returns drm
        coEvery { pluginManager.requestStreamUrl("amazon", any()) } returns
            """{"ok":true,"url":"https://amazon.example/stream.mp3"}"""
        val item = handler().plainStreamItem(track.copy(resolver = "amazon"), "amazon")
        assertEquals("https://amazon.example/stream.mp3", item!!.localConfiguration!!.uri.toString())
        assertEquals(0, probes)
    }
    @Test
    fun `a player failure whose plug-in names nothing new plays the next source`() = runTest {
        sources.value = mapOf(trackKey(track.title, track.artist) to listOf(subsonic("old")))
        answer = subsonic("old")
        val outcome = handler().recoverAfterPlayerError(track, StreamFailureKind.NOT_AUDIO, online = true)
        assertEquals(StaleFailure.NextSource, outcome)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a player failure with a fresh source replays and saves over the cached one`() = runTest {
        sources.value = mapOf(trackKey(track.title, track.artist) to listOf(subsonic("old")))
        answer = subsonic("new")
        val outcome = handler().recoverAfterPlayerError(track, StreamFailureKind.GONE, online = true)
        assertEquals("new", (outcome as StaleFailure.Replay).source.pluginTrackId)
        assertEquals(subsonic("old"), saved.single().first)
    }

    @Test
    fun `a player failure is recovered once until the track plays`() = runTest {
        answer = subsonic("new")
        val h = handler()
        assertTrue(h.recoverAfterPlayerError(track, StreamFailureKind.NOT_AUDIO, online = true) is StaleFailure.Replay)
        assertEquals(StaleFailure.NextSource, h.recoverAfterPlayerError(track, StreamFailureKind.NOT_AUDIO, online = true))
        assertEquals(1, saved.size)
        h.trackPlayed(track.id)
        assertTrue(h.recoverAfterPlayerError(track, StreamFailureKind.NOT_AUDIO, online = true) is StaleFailure.Replay)
    }

    @Test
    fun `an offline or non-stale player failure is left to the existing handling`() = runTest {
        answer = subsonic("new")
        assertNull(handler().recoverAfterPlayerError(track, StreamFailureKind.NOT_AUDIO, online = false))
        assertNull(handler().recoverAfterPlayerError(track, StreamFailureKind.NETWORK, online = true))
        assertNull(handler().recoverAfterPlayerError(track, StreamFailureKind.AUTH, online = true))
        assertTrue(saved.isEmpty())
    }
}
