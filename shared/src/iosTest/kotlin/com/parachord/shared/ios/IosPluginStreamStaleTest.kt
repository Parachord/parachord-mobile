package com.parachord.shared.ios

import com.parachord.shared.playback.PreflightResult
import com.parachord.shared.playback.StaleFailure
import com.parachord.shared.playback.StaleSourceAttempts
import com.parachord.shared.playback.StaleStreamRecovery
import com.parachord.shared.playback.StreamUrlProbe
import com.parachord.shared.playback.staleStreamSourceMessage
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The iOS bridge of the stale stream recovery (#980): what Swift reads. */
class IosPluginStreamStaleTest {
    private val plugin = "subsonic"

    private fun source(id: String, confidence: Double = 0.95, resolver: String = plugin) = ResolvedSource(
        url = pluginTrackUrl(resolver, id),
        sourceType = "stream",
        resolver = resolver,
        pluginTrackId = id,
        confidence = confidence,
    )

    private val failed = source("old")

    private fun recovery(answer: suspend () -> ResolvedSource?) = StaleStreamRecovery(
        probe = StreamUrlProbe(HttpClient(MockEngine { respond("", HttpStatusCode.OK) })),
        attempts = StaleSourceAttempts(),
        resolveSingle = { _, _, _, _ -> answer() },
        saveRecovered = { _, _, _ -> },
    )

    private suspend fun fail(
        r: StaleStreamRecovery,
        kind: String,
        online: Boolean = true,
        html5Stream: Boolean = true,
    ) = iosStaleStreamFailure(
        r, html5Stream, kind, online, "key", failed, plugin, "t1", "Artist", "Title", null,
    )

    @Test fun `a fresh id replays`() = runTest {
        assertEquals(IosStaleFailure.REPLAY, fail(recovery { source("new") }, "NOT_AUDIO"))
    }

    @Test fun `nothing new moves to the next source`() = runTest {
        assertEquals(IosStaleFailure.NEXT, fail(recovery { source("old") }, "GONE"))
    }

    @Test fun `a plug-in that could not answer is a start failure`() = runTest {
        assertEquals(IosStaleFailure.START_FAILED, fail(recovery { error("timeout") }, "NOT_AUDIO"))
    }

    @Test fun `the second failure of a track moves on without asking`() = runTest {
        var asked = 0
        val r = recovery { asked++; source("new") }
        fail(r, "NOT_AUDIO")
        assertEquals(IosStaleFailure.NEXT, fail(r, "NOT_AUDIO"))
        assertEquals(1, asked)
    }

    @Test fun `offline or a non-stale kind is left to the app`() = runTest {
        assertNull(fail(recovery { source("new") }, "NOT_AUDIO", online = false))
        assertNull(fail(recovery { source("new") }, "AUTH"))
        assertNull(fail(recovery { source("new") }, "not-a-kind"))
    }

    @Test fun `a plug-in that isn't html5Stream is left to the app without asking`() = runTest {
        var asked = 0
        assertNull(fail(recovery { asked++; source("new") }, "NOT_AUDIO", html5Stream = false))
        assertEquals(0, asked)
    }

    @Test fun `a failing rank keeps the replaced list unranked`() = runTest {
        val fresh = source("new")
        assertEquals(listOf(fresh), iosReplacedSources(listOf(failed), fresh) { error("no prefs") })
    }

    @Test fun `failure names cover every outcome`() {
        assertEquals(IosStaleFailure.REPLAY, StaleFailure.Replay(source("new")).toIosName())
        assertEquals(IosStaleFailure.NEXT, StaleFailure.NextSource.toIosName())
        assertEquals(IosStaleFailure.START_FAILED, StaleFailure.StartFailed.toIosName())
        assertNull((null as StaleFailure?).toIosName())
    }

    @Test fun `the replaced list swaps the plug-in's source then re-ranks`() = runTest {
        val other = source("x", confidence = 0.9, resolver = "bandcamp")
        val fresh = source("new")
        val ranked = iosReplacedSources(listOf(failed, other), fresh) { list -> list.sortedBy { it.resolver } }
        assertEquals(listOf(other, fresh), ranked)
    }

    @Test fun `a preflight play of the same source has no fresh id`() {
        val s = iosPreflightStream(PreflightResult.Play("https://h/a", failed), failed, plugin, "Navidrome")
        assertEquals(IosPluginStream.PLAY, s.kind)
        assertEquals("https://h/a", s.url)
        assertNull(s.freshPluginTrackId)
    }

    @Test fun `a preflight play of a fresh source names its id`() {
        val s = iosPreflightStream(PreflightResult.Play("https://h/b", source("new")), failed, plugin, "Navidrome")
        assertEquals(IosPluginStream.PLAY, s.kind)
        assertEquals("new", s.freshPluginTrackId)
    }

    @Test fun `a gone preflight carries the stale message`() {
        val gone = iosPreflightStream(PreflightResult.Gone(couldNotAsk = true), failed, plugin, "Navidrome")
        assertEquals(IosPluginStream.GONE, gone.kind)
        assertNull(gone.url)
        assertEquals(staleStreamSourceMessage("Navidrome"), gone.message)
        assertTrue(gone.couldNotAsk)
        assertFalse(iosPreflightStream(PreflightResult.Gone(false), failed, plugin, "Navidrome").couldNotAsk)
    }

    @Test fun `no url for the fresh source is the settings result`() {
        val s = iosPreflightStream(PreflightResult.NoUrlForFresh(source("new")), failed, plugin, "Navidrome")
        assertEquals(IosPluginStream.SETTINGS, s.kind)
        assertEquals(com.parachord.shared.playback.checkPluginSettingsMessage(plugin), s.message)
    }

    @Test fun `the cache key matches Swift's resolve request key`() {
        assertEquals("artist\u0001title\u0001", iosResolverCacheKey("Artist", "Title", null))
        assertEquals("a\u0001t\u0001al", iosResolverCacheKey("A", "T", "Al"))
    }
}
