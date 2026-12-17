package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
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
        saveThrows: Boolean = false,
        answer: suspend () -> ResolvedSource?,
    ) {
        var asked = 0
        val saved = mutableListOf<Pair<ResolvedSource?, ResolvedSource>>()
        val recovery = StaleStreamRecovery(
            probe = probe,
            attempts = StaleSourceAttempts(),
            resolveSingle = { _, _, _, _ -> asked++; answer() },
            saveRecovered = { _, failed, fresh ->
                saved += failed to fresh
                if (saveThrows) error("disk full")
            },
        )
    }

    private suspend fun Harness.check(
        streamUrlFor: suspend (ResolvedSource) -> String? = { newUrl },
    ) = recovery.checkBeforePlay(
        url = oldUrl, trackKey = trackKey, failed = failed, pluginId = plugin, trackId = trackId,
        artist = "Artist", title = "Title", album = null, streamUrlFor = streamUrlFor,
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
        assertEquals(PreflightResult.NoUrlForFresh(fresh), h.check { null })
        val h2 = Harness(probe("application/xml")) { fresh }
        assertEquals(PreflightResult.NoUrlForFresh(fresh), h2.check { "http://h/insecure" })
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

    @Test fun `a save that throws still recovers`() = runTest {
        val fresh = source("new")
        val h = Harness(probe("application/xml"), saveThrows = true) { fresh }
        assertEquals(
            ReaskResult.Recovered(fresh),
            h.recovery.reask(trackKey, failed, plugin, "Artist", "Title", null),
        )
        val h2 = Harness(probe("application/xml"), saveThrows = true) { fresh }
        assertEquals(PreflightResult.Play(newUrl, fresh), h2.check())
        assertEquals(1, h2.saved.size)
    }

    @Test fun `a stream url that throws is no url for the fresh source`() = runTest {
        val fresh = source("new")
        val h = Harness(probe("application/xml")) { fresh }
        assertEquals(PreflightResult.NoUrlForFresh(fresh), h.check { error("plug-in broke") })
    }

    @Test fun `clearTrack leaves a track whose id only starts the same`() = runTest {
        val attempts = StaleSourceAttempts()
        attempts.begin("t1|subsonic")
        attempts.begin("t10|subsonic")
        attempts.clearTrack("t1")
        assertEquals(true, attempts.begin("t1|subsonic"))
        assertEquals(false, attempts.begin("t10|subsonic"))
    }

    @Test fun `a recovering check keeps the attempt taken`() = runTest {
        val h = Harness(probe("application/xml")) { source("new") }
        assertIs<PreflightResult.Play>(h.check())
        assertEquals(PreflightResult.Gone(couldNotAsk = false), h.check())
        assertEquals(1, h.asked)
    }

    @Test fun `a superseded play still saves the fresh source — and keeps the attempt`() = runTest {
        val fresh = source("new")
        val answer = CompletableDeferred<ResolvedSource?>()
        val asking = CompletableDeferred<Unit>()
        val attempts = StaleSourceAttempts()
        val saved = mutableListOf<ResolvedSource>()
        var asked = 0
        val recovery = StaleStreamRecovery(
            probe = probe("application/xml"),
            attempts = attempts,
            resolveSingle = { _, _, _, _ -> asked++; asking.complete(Unit); answer.await() },
            saveRecovered = { _, _, f -> saved += f },
            scope = backgroundScope,
        )
        val play = launch {
            recovery.checkBeforePlay(
                url = oldUrl, trackKey = trackKey, failed = failed, pluginId = plugin, trackId = trackId,
                artist = "Artist", title = "Title", album = null, streamUrlFor = { newUrl },
            )
        }
        asking.await() // the probe runs off the test clock
        play.cancel() // the person skipped while the plug-in was being asked
        answer.complete(fresh)
        runCurrent() // advanceUntilIdle skips backgroundScope's work
        assertEquals(true, play.isCancelled)
        assertEquals(listOf(fresh), saved)
        // The attempt stays taken: the next play of the track does not ask again.
        assertEquals(false, attempts.begin(staleSourceAttemptKey(trackId, "Artist", "Title", plugin)!!))
        assertEquals(1, asked)
    }
}
