package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Healing a dead plug-in stream source: before play and after a failure (#980). */
class StaleStreamRecoveryTest {
    private val plugin = "subsonic"
    private val trackId = "t1"
    private val trackKey = "artist|title"
    private val oldUrl = "https://h/rest/stream.view?id=old"
    private val newUrl = "https://h/rest/stream.view?id=new"

    private fun source(id: String) = ResolvedSource(
        url = pluginTrackUrl(plugin, id),
        sourceType = "stream",
        resolver = plugin,
        pluginTrackId = id,
    )

    private val failed = source("old")

    private fun probe(contentType: String) = StreamUrlProbe(HttpClient(MockEngine {
        respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType))
    }))

    private class Harness(
        probe: StreamUrlProbe,
        answer: suspend () -> ResolvedSource?,
    ) {
        var asked = 0
        val saved = mutableListOf<Pair<ResolvedSource?, ResolvedSource>>()
        val recovery = StaleStreamRecovery(
            probe = probe,
            attempts = StaleSourceAttempts(),
            resolveSingle = { _, _, _, _ -> asked++; answer() },
            saveRecovered = { _, failed, fresh -> saved += failed to fresh },
        )
    }

    private suspend fun Harness.check(streamUrl: String? = newUrl) = recovery.checkBeforePlay(
        url = oldUrl, trackKey = trackKey, failed = failed, pluginId = plugin, trackId = trackId,
        artist = "Artist", title = "Title", album = null, streamUrlFor = { streamUrl },
    )

    private suspend fun Harness.fail(kind: StreamFailureKind, online: Boolean = true) = recovery.onFailure(
        kind = kind, online = online, trackKey = trackKey, failed = failed, pluginId = plugin, trackId = trackId,
        artist = "Artist", title = "Title", album = null,
    )

    @Test fun `gone then a fresh id plays the fresh url`() = runTest {
        val fresh = source("new")
        val h = Harness(probe("application/xml")) { fresh }
        assertEquals(PreflightResult.Play(newUrl, fresh), h.check())
        assertEquals(listOf<Pair<ResolvedSource?, ResolvedSource>>(failed to fresh), h.saved)
    }

    @Test fun `same id again is nothing new`() = runTest {
        val h = Harness(probe("application/xml")) { source("old") }
        assertEquals(PreflightResult.Gone(couldNotAsk = false), h.check())
        assertEquals(0, h.saved.size)
    }

    @Test fun `used attempt skips the re-ask`() = runTest {
        val h = Harness(probe("application/xml")) { source("old") }
        h.check()
        assertEquals(PreflightResult.Gone(couldNotAsk = false), h.check())
        assertEquals(1, h.asked)
    }

    @Test fun `clearTrack re-arms the attempt`() = runTest {
        val h = Harness(probe("application/xml")) { source("old") }
        h.check()
        h.recovery.attempts.clearTrack(trackId)
        h.check()
        assertEquals(2, h.asked)
    }

    @Test fun `a plug-in that throws could not be asked`() = runTest {
        val h = Harness(probe("application/xml")) { error("plug-in broke") }
        assertEquals(PreflightResult.Gone(couldNotAsk = true), h.check())
        assertEquals(0, h.saved.size)
    }

    @Test fun `fresh source without a url`() = runTest {
        val fresh = source("new")
        val h = Harness(probe("application/xml")) { fresh }
        assertEquals(PreflightResult.NoUrlForFresh(fresh), h.check(streamUrl = null))
        val h2 = Harness(probe("application/xml")) { fresh }
        assertEquals(PreflightResult.NoUrlForFresh(fresh), h2.check(streamUrl = "http://h/insecure"))
    }

    @Test fun `unknown verdict plays the original url`() = runTest {
        val h = Harness(StreamUrlProbe(HttpClient(MockEngine { error("offline") }))) { source("new") }
        assertEquals(PreflightResult.Play(oldUrl, failed), h.check())
        assertEquals(0, h.asked)
    }

    @Test fun `audio verdict plays the original url`() = runTest {
        val h = Harness(probe("audio/mpeg")) { source("new") }
        assertEquals(PreflightResult.Play(oldUrl, failed), h.check())
        assertEquals(0, h.asked)
    }

    @Test fun `a track with no title is gone without a re-ask`() = runTest {
        val h = Harness(probe("application/xml")) { source("new") }
        val result = h.recovery.checkBeforePlay(
            url = oldUrl, trackKey = trackKey, failed = failed, pluginId = plugin, trackId = trackId,
            artist = "Artist", title = "", album = null, streamUrlFor = { newUrl },
        )
        assertEquals(PreflightResult.Gone(couldNotAsk = false), result)
        assertEquals(0, h.asked)
    }

    @Test fun `onFailure not audio replays a fresh source once then moves on`() = runTest {
        val fresh = source("new")
        val h = Harness(probe("audio/mpeg")) { fresh }
        assertEquals(StaleFailure.Replay(fresh), h.fail(StreamFailureKind.NOT_AUDIO))
        assertEquals(1, h.saved.size)
        assertIs<StaleFailure.NextSource>(h.fail(StreamFailureKind.NOT_AUDIO))
        assertEquals(1, h.asked)
    }

    @Test fun `onFailure leaves network and offline failures alone`() = runTest {
        val h = Harness(probe("audio/mpeg")) { source("new") }
        assertNull(h.fail(StreamFailureKind.NETWORK))
        assertNull(h.fail(StreamFailureKind.NOT_AUDIO, online = false))
        assertEquals(0, h.asked)
    }

    @Test fun `onFailure with a plug-in that throws fails the start`() = runTest {
        val h = Harness(probe("audio/mpeg")) { error("plug-in broke") }
        assertIs<StaleFailure.StartFailed>(h.fail(StreamFailureKind.GONE))
    }
}
