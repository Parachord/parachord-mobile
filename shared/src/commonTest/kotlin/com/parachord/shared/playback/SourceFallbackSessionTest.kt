package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceFallbackSessionTest {

    private fun src(resolver: String) = ResolvedSource(
        url = "https://example.com/$resolver",
        sourceType = resolver,
        resolver = resolver,
        confidence = 0.9,
    )

    @Test
    fun `cumulative exclusions and live resolve reuse work across hops`() {
        val session = SourceFallbackSession()
        session.exclude("subsonic")
        val filtered = session.filterExcluded(listOf(src("subsonic"), src("spotify")))
        assertEquals(listOf("spotify"), filtered.map { it.resolver })

        session.recordLiveResolve(listOf(src("applemusic"), src("soundcloud")), couldNotAnswer = false)
        assertTrue(session.didLiveResolve)

        val hop = session.forNextHop()
        hop.exclude("applemusic")
        assertEquals(setOf("subsonic", "applemusic"), hop.excludedResolvers)
        assertEquals(listOf("soundcloud"), hop.remainingLiveSources().map { it.resolver })
    }

    @Test
    fun `live re-resolve is allowed once when online terminal failures occur on cached sources`() {
        val session = SourceFallbackSession()
        session.hasTerminalFailure = true
        session.markTriedFailure("subsonic")
        session.markTriedFailure("spotify")
        assertTrue(session.shouldLiveReResolve(online = true))
        assertFalse(session.shouldLiveReResolve(online = false))

        session.prepareLiveReResolve()
        assertEquals(setOf("subsonic", "spotify"), session.excludedResolvers)
        assertTrue(session.failedResolversThisHop.isEmpty())

        session.recordLiveResolve(emptyList(), couldNotAnswer = false)
        session.markTriedFailure("applemusic")
        assertFalse(session.shouldLiveReResolve(online = true))
    }

    @Test
    fun `specific start failure message is not overwritten by generic fallback failure`() {
        val session = SourceFallbackSession()
        session.recordStartFailure(
            message = "Spotify Premium is required for playback",
            timedOut = false,
            isSettingsError = false,
        )
        session.recordStartFailure(
            message = PLAY_START_FAILED_MESSAGE,
            timedOut = false,
            isSettingsError = false,
        )

        val outcome = session.classifyExhausted(online = true, trackTitle = "Pyramid Song")
        assertEquals(PlayFailure.SOURCE_FAILED, outcome.failure)
        assertEquals("Spotify Premium is required for playback", outcome.refusedMessage)
    }

    @Test
    fun `settings error takes precedence over offline suppression and stops on track`() {
        val session = SourceFallbackSession()
        session.recordPluginStreamFailure(
            isRefusal = false,
            isSettings = true,
            message = checkPluginSettingsMessage("subsonic"),
            serviceName = "Subsonic",
        )

        val outcome = session.classifyExhausted(online = false, trackTitle = "Track")
        assertEquals(PlayFailure.START_FAILED, outcome.failure)
        assertEquals(checkPluginSettingsMessage("subsonic"), outcome.refusedMessage)
    }

    @Test
    fun `offline terminal failure clears carried message so Play awaits network`() {
        val session = SourceFallbackSession()
        session.recordPrePlayPlayerFailure("subsonic", unreachableStreamServerMessage("Subsonic"))
        session.resolversCouldNotAnswer = true

        val outcome = session.classifyExhausted(online = false, trackTitle = "Track")
        assertEquals(PlayFailure.START_FAILED, outcome.failure)
        assertNull(outcome.refusedMessage)
    }

    @Test
    fun `embed refusal classifies as EMBED_REFUSED with open link when online`() {
        val session = SourceFallbackSession()
        session.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )

        val outcome = session.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.EMBED_REFUSED, outcome.failure)
        assertEquals("SoundCloud", outcome.openService)
        assertEquals("https://soundcloud.com/artist/track", outcome.openUrl)
        assertEquals(SoundCloudWidget.refusedMessage("SoundCloud", "Track", "blocked"), outcome.refusedMessage)
    }

    @Test
    fun `forNextHop carries failedResolversThisHop into next hop excludedResolvers`() {
        val session = SourceFallbackSession()
        session.markTriedFailure("spotify")
        val hop = session.forNextHop()
        hop.recordPrePlayPlayerFailure("subsonic", "unreachable")
        assertEquals(setOf("spotify", "subsonic"), hop.excludedResolvers)
        assertTrue(hop.failedResolversThisHop.isEmpty())
    }

    @Test
    fun `forNextHop carries resolversCouldNotAnswer and a clean recordLiveResolve clears it`() {
        val session = SourceFallbackSession()
        session.recordLiveResolve(emptyList(), couldNotAnswer = true)
        assertTrue(session.resolversCouldNotAnswer)

        session.recordLiveResolve(listOf(src("subsonic")), couldNotAnswer = false)
        assertFalse(session.resolversCouldNotAnswer)
    }

    @Test
    fun `a source the live re-resolve found failing on the next hop stops when a lookup could not answer`() {
        // iOS: the live re-resolve partly couldn't answer but found Subsonic, which then
        // failed in AVPlayer. Its next hop must still know a lookup couldn't answer, so the
        // queue stops on the track for Play (START_FAILED) as Android's single session does,
        // instead of skipping it on a bad network (#566).
        val session = SourceFallbackSession()
        session.recordLiveResolve(listOf(src("subsonic")), couldNotAnswer = true)
        val hop = session.forNextHop()
        assertTrue(hop.resolversCouldNotAnswer)
        hop.recordPrePlayPlayerFailure("subsonic", "unreachable")

        val outcome = hop.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.START_FAILED, outcome.failure)
    }

    @Test
    fun `a gone stream source on a later hop allows the live re-resolve`() {
        // iOS's async stale hop: the plug-in's server no longer has the track. Marking it
        // tried lets a live re-resolve look for another copy, as Android's stale path does.
        val session = SourceFallbackSession()
        val hop = session.forNextHop()
        hop.recordStaleSource("Subsonic no longer has this track")
        hop.markTriedFailure("subsonic")
        hop.exclude("subsonic")

        assertTrue(hop.shouldLiveReResolve(online = true))
    }

    @Test
    fun `a Spotify failure with its own message replaces an earlier embed refusal`() {
        val session = SourceFallbackSession()
        session.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )
        session.recordSpotifyFailed("spotify", SpotifyPlayMessages.PREMIUM_REQUIRED)

        val outcome = session.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.SOURCE_FAILED, outcome.failure)
        assertEquals(SpotifyPlayMessages.PREMIUM_REQUIRED, outcome.refusedMessage)
        assertNull(outcome.openService)
        assertTrue("spotify" in session.excludedResolvers)
    }

    @Test
    fun `a Spotify failure without a message keeps an earlier embed refusal`() {
        val session = SourceFallbackSession()
        session.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )
        session.recordSpotifyFailed("spotify")

        val outcome = session.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.EMBED_REFUSED, outcome.failure)
        assertEquals("SoundCloud", outcome.openService)
    }

    @Test
    fun `embed refusal followed by specific start failure surfaces specific message instead of EMBED_REFUSED`() {
        val session = SourceFallbackSession()
        session.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )
        session.recordStartFailure(
            message = "Spotify Premium is required for playback",
            timedOut = false,
            isSettingsError = false,
        )

        val outcome = session.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.SOURCE_FAILED, outcome.failure)
        assertEquals("Spotify Premium is required for playback", outcome.refusedMessage)
        assertNull(outcome.openService)
        assertNull(outcome.openUrl)
    }

    @Test
    fun `embed refusal followed by generic start failure preserves EMBED_REFUSED`() {
        val session = SourceFallbackSession()
        session.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )
        session.recordStartFailure(
            message = PLAY_START_FAILED_MESSAGE,
            timedOut = false,
            isSettingsError = false,
        )

        val outcome = session.classifyExhausted(online = true, trackTitle = "Track")
        assertEquals(PlayFailure.EMBED_REFUSED, outcome.failure)
        assertEquals("SoundCloud", outcome.openService)
        assertEquals("https://soundcloud.com/artist/track", outcome.openUrl)
    }

    @Test
    fun `retryable failure followed by embed refusal across hops still allows live re-resolve`() {
        val session = SourceFallbackSession()
        session.recordPrePlayPlayerFailure("subsonic", PLAY_START_FAILED_MESSAGE)

        val hop2 = session.forNextHop()
        hop2.recordEmbedRefused(
            serviceName = "SoundCloud",
            url = "https://soundcloud.com/artist/track",
            refusalReason = "blocked",
            resolverId = "soundcloud",
        )

        assertTrue(hop2.shouldLiveReResolve(online = true))
        assertEquals(setOf("subsonic", "soundcloud"), hop2.excludedResolvers)
    }
}
