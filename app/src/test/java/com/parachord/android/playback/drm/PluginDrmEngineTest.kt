package com.parachord.android.playback.drm

import android.app.Application
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.datasource.DefaultDataSource
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.shared.playback.drm.PlaybackQualitySettings
import com.parachord.shared.playback.drm.PlaybackQualityTier
import com.parachord.shared.playback.drm.DrmVariant
import com.parachord.shared.playback.drm.PluginDrmExtras
import com.parachord.shared.resolver.ResolvedSource
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Android half of the plugin-supplied Widevine engine: the
 * `parachord-drm://` item routing, the licence round trip through a fake JS
 * bridge, the quality policy over ExoPlayer's tracks, and the track the
 * plugin is handed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginDrmEngineTest {

    /** A fake `__pcDrm`: records the calls, answers what the test sets. */
    private class FakeJs(var licenseReply: String? = null) : PluginDrmJs {
        val licenseCalls = mutableListOf<Pair<String, String>>()
        val events = mutableListOf<Pair<String, String>>()
        val closed = mutableListOf<String>()
        override suspend fun open(resolverId: String, trackJson: String, budgetMs: Long): String? = null
        override suspend fun license(sessionId: String, challengeB64: String, budgetMs: Long): String? {
            licenseCalls += sessionId to challengeB64
            return licenseReply
        }
        override suspend fun event(sessionId: String, eventJson: String) { events += sessionId to eventJson }
        override suspend fun close(sessionId: String) { closed += sessionId }
    }

    private fun sessions(js: PluginDrmJs) =
        PluginDrmSessions(js, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), clock = { 1_000L })

    private fun session(id: String, quality: PlaybackQualitySettings = PlaybackQualitySettings()) = PluginDrmSessions.Session(
        id = id, resolverId = "amazonmusic", trackId = "t1", manifest = MPD, extras = PluginDrmExtras(asin = "B01"),
        quality = quality, albumAsin = null, durationMs = 200_000, openedAtMs = 0,
    )

    /** A fallback factory that only records what it was asked to build. */
    private class RecordingFactory : MediaSource.Factory {
        val built = mutableListOf<MediaItem>()
        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes(): IntArray = intArrayOf(androidx.media3.common.C.CONTENT_TYPE_OTHER)
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            built += mediaItem
            return mockk(relaxed = true)
        }
    }

    private fun factory(sessions: PluginDrmSessions, fallback: RecordingFactory) = PluginDrmMediaSourceFactory(
        fallback = fallback,
        sessions = sessions,
        dataSourceFactory = DefaultDataSource.Factory(RuntimeEnvironment.getApplication()),
        drmSessionManagerFor = { DrmSessionManager.DRM_UNSUPPORTED },
    )

    @Test
    fun `the drm uri names its session and nothing else does`() {
        assertEquals("drm_1_x", PluginDrmUris.sessionIdOf(PluginDrmUris.uriFor("drm_1_x")))
        assertNull(PluginDrmUris.sessionIdOf("content://media/external/audio/media/1"))
        assertNull(PluginDrmUris.sessionIdOf("https://example.com/a.mp3"))
        assertNull(PluginDrmUris.sessionIdOf("android.resource://pkg/raw/silence"))
        assertNull(PluginDrmUris.sessionIdOf("parachord-drm://../etc"))
        assertNull(PluginDrmUris.sessionIdOf(null))
    }

    @Test
    fun `every other item goes to the default factory unchanged`() {
        val fallback = RecordingFactory()
        val item = MediaItem.fromUri("https://example.com/a.mp3")
        factory(sessions(FakeJs()), fallback).createMediaSource(item)
        assertSame(item, fallback.built.single())
    }

    @Test
    fun `a drm item builds a dash source from the session's manifest`() {
        val fallback = RecordingFactory()
        val s = sessions(FakeJs())
        s.register(session("drm_1_a"))
        val source = factory(s, fallback).createMediaSource(MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a")))
        assertTrue(source is DashMediaSource)
        assertTrue(fallback.built.isEmpty())
    }

    @Test
    fun `a drm item whose session closed fails through the default factory`() {
        val fallback = RecordingFactory()
        factory(sessions(FakeJs()), fallback).createMediaSource(MediaItem.fromUri(PluginDrmUris.uriFor("drm_9_gone")))
        assertEquals(1, fallback.built.size)
    }

    @Test
    fun `cache-enabled factory caches only subsonic and amazon items and bypasses local or direct items`() {
        val plainFallback = RecordingFactory()
        val cachedFallback = RecordingFactory()
        val dashCacheDataSource = androidx.media3.datasource.DataSource.Factory {
            mockk<androidx.media3.datasource.DataSource>(relaxed = true)
        }
        var cacheEnabled = false
        val s = sessions(FakeJs())
        s.register(session("drm_1_a"))

        val f = PluginDrmMediaSourceFactory(
            fallback = plainFallback,
            sessions = s,
            dataSourceFactory = DefaultDataSource.Factory(RuntimeEnvironment.getApplication()),
            drmSessionManagerFor = { DrmSessionManager.DRM_UNSUPPORTED },
            cachedFallback = cachedFallback,
            dashCacheDataSourceFactory = dashCacheDataSource,
            isCacheEnabled = { cacheEnabled },
        )

        val subsonicItem = MediaItem.Builder()
            .setUri("https://nav.example/rest/stream.view?id=1")
            .setCustomCacheKey("pcache:subsonic:https://nav.example/rest/stream.view?id=1")
            .build()
        val directItem = MediaItem.fromUri("https://example.com/direct.mp3")
        val localItem = MediaItem.fromUri("content://media/external/audio/media/99")

        // When cache is disabled, even Subsonic goes to plainFallback.
        f.createMediaSource(subsonicItem)
        assertEquals(1, plainFallback.built.size)
        assertEquals(0, cachedFallback.built.size)

        // When cache is enabled, Subsonic goes to cachedFallback while direct and local stay on plainFallback.
        cacheEnabled = true
        f.createMediaSource(subsonicItem)
        f.createMediaSource(directItem)
        f.createMediaSource(localItem)
        assertEquals(3, plainFallback.built.size)
        assertEquals(1, cachedFallback.built.size)
        assertSame(subsonicItem, cachedFallback.built.single())

        // Verify customCacheKey survives MediaItem Bundle round-trip (MediaController -> MediaSession).
        val unbundled = MediaItem.fromBundle(subsonicItem.toBundleIncludeLocalConfiguration())
        assertEquals("pcache:subsonic:https://nav.example/rest/stream.view?id=1", unbundled.localConfiguration?.customCacheKey)
    }

    @Test
    fun `cache-enabled factory uses dashCacheDataSourceFactory only for supported drm resolver`() {
        val plainFallback = RecordingFactory()
        val cachedFallback = RecordingFactory()
        val plainHttp = mockk<androidx.media3.datasource.DataSource.Factory>(relaxed = true)
        val cachedDash = mockk<androidx.media3.datasource.DataSource.Factory>(relaxed = true)
        var cacheEnabled = true
        val s = sessions(FakeJs())

        val f = PluginDrmMediaSourceFactory(
            fallback = plainFallback,
            sessions = s,
            dataSourceFactory = plainHttp,
            drmSessionManagerFor = { DrmSessionManager.DRM_UNSUPPORTED },
            cachedFallback = cachedFallback,
            dashCacheDataSourceFactory = cachedDash,
            isCacheEnabled = { cacheEnabled },
        )

        assertSame(cachedDash, f.dashDataSourceFactoryFor("amazonmusic"))
        assertSame(plainHttp, f.dashDataSourceFactoryFor("otherwidevine"))
        cacheEnabled = false
        assertSame(plainHttp, f.dashDataSourceFactoryFor("amazonmusic"))

        cacheEnabled = true
        s.register(session("drm_amazon"))
        assertTrue(f.createMediaSource(MediaItem.fromUri(PluginDrmUris.uriFor("drm_amazon"))) is DashMediaSource)

        s.register(
            PluginDrmSessions.Session(
                id = "drm_other", resolverId = "otherwidevine", trackId = "t2", manifest = MPD,
                extras = PluginDrmExtras(asin = "X1"), quality = PlaybackQualitySettings(),
                albumAsin = null, durationMs = 200_000, openedAtMs = 0,
            ),
        )
        assertTrue(f.createMediaSource(MediaItem.fromUri(PluginDrmUris.uriFor("drm_other"))) is DashMediaSource)
    }

    @Test
    fun `the licence callback round-trips base64 through the plugin`() {
        val challenge = byteArrayOf(8, 4, 0, -1, 127)
        val licence = byteArrayOf(1, 2, 3, -128)
        val js = FakeJs(licenseReply = """{"ok":true,"license":"${java.util.Base64.getEncoder().encodeToString(licence)}"}""")
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val bytes = PluginDrmLicenseCallback("drm_1_a", s, js, provisioning = null).licenseFor(challenge)
        assertArrayEquals(licence, bytes)
        assertEquals("drm_1_a" to java.util.Base64.getEncoder().encodeToString(challenge), js.licenseCalls.single())
    }

    @Test
    fun `a refused licence throws its fields and is recorded for the session`() {
        val js = FakeJs(licenseReply = """{"ok":false,"error":{"reason":"playback-failed","licenseDenied":false,"denialReason":"CUSTOMER_NOT_ELIGIBLE"}}""")
        val s = sessions(js)
        s.register(session("drm_1_a"))
        s.get("drm_1_a")!!.requestedFamily = "flac"
        try {
            PluginDrmLicenseCallback("drm_1_a", s, js, provisioning = null).licenseFor(byteArrayOf(1))
            fail("expected a refusal")
        } catch (e: PluginDrmLicenseException) {
            assertEquals("CUSTOMER_NOT_ELIGIBLE", e.error.denialReason)
        }
        assertEquals("CUSTOMER_NOT_ELIGIBLE", s.get("drm_1_a")!!.lastLicenseError?.denialReason)
        // The family latches once: the retry plays without FLAC; a second refusal doesn't loop.
        assertTrue(s.latchRefusedFamily("drm_1_a"))
        assertEquals(setOf("flac"), s.families.blockedFamilies)
        assertTrue(!s.latchRefusedFamily("drm_1_a"))
    }

    @Test
    fun `no answer from the plugin is a refused licence`() {
        val js = FakeJs(licenseReply = null)
        val s = sessions(js)
        s.register(session("drm_1_a"))
        try {
            PluginDrmLicenseCallback("drm_1_a", s, js, provisioning = null).licenseFor(byteArrayOf(1))
            fail("expected a refusal")
        } catch (e: PluginDrmLicenseException) {
            assertEquals("playback-failed", e.error.reason)
        }
    }

    @Test
    fun `a newer session closes an older one that never reached the player`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        s.register(session("drm_2_b"))
        assertNull(s.get("drm_1_a"))
        assertEquals(listOf("drm_1_a"), js.closed)
    }

    @Test
    fun `leaving a session that played sends stopped before the close`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        s.onPlayerSession("drm_1_a", 0)
        val ses = s.get("drm_1_a")!!
        s.send(ses.id, ses.tracker.onPlaying(0) { com.parachord.shared.playback.drm.PluginPlayerEvents.playStarted("B01", null, null, null, null, null) })
        s.onPlayerSession(null, 42_000)
        assertEquals(listOf("play-started", "stopped"), js.events.map { it.second.substringAfter("\"type\":\"").substringBefore('"') })
        assertEquals(listOf("drm_1_a"), js.closed)
    }

    @Test
    fun `the selector follows the policy only while the player is on a session`() {
        val s = sessions(FakeJs())
        s.register(session("drm_1_a"))
        assertNull(s.selectionPolicy())
        s.onPlayerSession("drm_1_a", 0)
        assertEquals("drm_1_a", s.selectionPolicy()!!.sessionId)
    }

    private fun track(group: Int, index: Int, codecs: String, bw: Long, handled: Boolean = true) =
        PluginDrmSelection.Track(group, index, handled, DrmVariant("$group/$index", codecs, bw, 48000, 2))

    // Amazon's shape: one adaptation set per family.
    private val tracks = listOf(
        track(0, 0, "opus", 53059), track(0, 1, "opus", 197343), track(0, 2, "opus", 325595),
        track(1, 0, "flac", 1062133), track(1, 1, "flac", 1902230),
        track(2, 0, "ec-3", 770130), track(2, 1, "ec-3", 450130),
    )

    @Test
    fun `locked max plays the top flac rung alone`() {
        val c = PluginDrmSelection.choose(tracks, PlaybackQualitySettings(PlaybackQualityTier.MAX, adaptive = false), emptySet())!!
        assertEquals(1, c.group)
        assertArrayEquals(intArrayOf(1), c.tracks)
    }

    @Test
    fun `adaptive high roams the opus ladder under 500 kbps`() {
        val c = PluginDrmSelection.choose(tracks, PlaybackQualitySettings(PlaybackQualityTier.HIGH, adaptive = true), emptySet())!!
        assertEquals(0, c.group)
        assertArrayEquals(intArrayOf(0, 1, 2), c.tracks)
    }

    @Test
    fun `adaptive standard stays at or below its ceiling`() {
        val c = PluginDrmSelection.choose(tracks, PlaybackQualitySettings(PlaybackQualityTier.STANDARD, adaptive = true), emptySet())!!
        assertArrayEquals(intArrayOf(0, 1), c.tracks)
    }

    @Test
    fun `a refused flac family falls back to opus`() {
        val c = PluginDrmSelection.choose(tracks, PlaybackQualitySettings(PlaybackQualityTier.MAX, adaptive = true), setOf("flac"))!!
        assertEquals(0, c.group)
        assertEquals(325595L, c.picked.bandwidth)
    }

    @Test
    fun `atmos on picks the ec-3 rung locked`() {
        val c = PluginDrmSelection.choose(tracks, PlaybackQualitySettings(PlaybackQualityTier.MAX, adaptive = true, spatial = true), emptySet())!!
        assertEquals(2, c.group)
        assertArrayEquals(intArrayOf(0), c.tracks)
    }

    @Test
    fun `a codec the decoder can't handle is never chosen`() {
        val noFlacDecoder = tracks.map { if (it.variant.codecs == "flac") it.copy(handled = false) else it }
        val c = PluginDrmSelection.choose(noFlacDecoder, PlaybackQualitySettings(PlaybackQualityTier.MAX, adaptive = false), emptySet())!!
        assertEquals("opus", c.picked.codecs)
    }

    @Test
    fun `nothing playable leaves the choice to exoplayer`() {
        assertNull(PluginDrmSelection.choose(listOf(track(0, 0, "mha1.0x0e", 1_000_000)), PlaybackQualitySettings(), emptySet()))
    }

    @Test
    fun `the plugin gets the whole track with its own source record`() {
        val t = TrackEntity(id = "t1", title = "Song", artist = "Artist", album = "Album", duration = 210_000, resolver = "amazonmusic")
        val source = ResolvedSource(
            resolver = "amazonmusic", sourceType = "amazonmusic", url = "amazonmusic:track:amazonmusic-B01",
            pluginFields = mapOf("amazonAsin" to "B01", "id" to "amazonmusic-B01"),
        )
        val json = PluginDrmHandler.trackJson(t, "amazonmusic", source)
        val record = (json["sources"] as kotlinx.serialization.json.JsonObject)["amazonmusic"] as kotlinx.serialization.json.JsonObject
        assertEquals("B01", (record["amazonAsin"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Song", (json["title"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(210L, (json["duration"] as kotlinx.serialization.json.JsonPrimitive).content.toLong())
    }

    // ── The manifest's budget retry (desktop parachord#1603) ─────────

    private class ScriptedOpen(vararg replies: String?) : PluginDrmJs {
        private val queue = ArrayDeque(replies.toList())
        var opens = 0
        override suspend fun open(resolverId: String, trackJson: String, budgetMs: Long): String? {
            opens++
            return queue.removeFirstOrNull()
        }
        override suspend fun license(sessionId: String, challengeB64: String, budgetMs: Long): String? = null
        override suspend fun event(sessionId: String, eventJson: String) {}
        override suspend fun close(sessionId: String) {}
    }

    private fun handler(js: PluginDrmJs): PluginDrmHandler {
        val cache = mockk<com.parachord.android.resolver.TrackResolverCache>(relaxed = true)
        io.mockk.every { cache.trackSources } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
        val settings = mockk<com.parachord.android.data.store.SettingsStore>(relaxed = true)
        io.mockk.coEvery { settings.getPlaybackQualitySettings() } returns PlaybackQualitySettings()
        return PluginDrmHandler(mockk(relaxed = true), sessions(js), js, cache, settings, lazy { mockk(relaxed = true) })
    }

    private val amazonTrack = TrackEntity(id = "t1", title = "Unison", artist = "Björk", resolver = "amazonmusic")
    private val budgetRanOut =
        """{"ok":false,"error":{"reason":"playback-failed","message":"getPlaybackManifest timed out","budgetExpired":true}}"""
    private val opened = """{"ok":true,"sessionId":"drm_1","manifest":"<MPD/>","extras":{}}"""

    @Test
    fun `a manifest whose budget ran out is asked for once more and plays`() {
        val js = ScriptedOpen(budgetRanOut, opened)
        val item = kotlinx.coroutines.runBlocking { handler(js).createMediaItem(amazonTrack) }
        assertEquals(2, js.opens)
        assertEquals("t1", item.mediaId)
    }

    @Test
    fun `a second budget timeout fails the play`() {
        val js = ScriptedOpen(budgetRanOut, budgetRanOut, opened)
        try {
            kotlinx.coroutines.runBlocking { handler(js).createMediaItem(amazonTrack) }
            fail("expected the play to fail")
        } catch (e: PluginDrmPlaybackException) {
            assertTrue(e.error.budgetExpired)
        }
        assertEquals(2, js.opens)
    }

    @Test
    fun `a failure the plugin reported is not asked for again`() {
        val js = ScriptedOpen("""{"ok":false,"error":{"reason":"plan-ineligible","planKey":"prime"}}""", opened)
        try {
            kotlinx.coroutines.runBlocking { handler(js).createMediaItem(amazonTrack) }
            fail("expected the play to fail")
        } catch (e: PluginDrmPlaybackException) {
            assertEquals("plan-ineligible", e.error.reason)
        }
        assertEquals(1, js.opens)
    }

    // ── The start rule and refusals (Pixel test of #762) ─────────────

    @Test
    fun `playing without a licence is the clear lead not a start`() {
        assertTrue(!PluginDrmStartRules.started(isPlaying = true, licensed = false))
        assertTrue(!PluginDrmStartRules.started(isPlaying = false, licensed = true))
        assertTrue(PluginDrmStartRules.started(isPlaying = true, licensed = true))
    }

    private val notEligible = com.parachord.shared.playback.drm.PluginDrmError(
        reason = "playback-failed", denialReason = "CUSTOMER_NOT_ELIGIBLE",
    )

    @Test
    fun `a refusal while starting ends the start wait at once`() {
        assertEquals(
            PluginDrmStartRules.RefusalAction.END_START_WAIT,
            PluginDrmStartRules.onRefusal(inStartWait = true, onPlayerForTrack = true, error = notEligible),
        )
    }

    @Test
    fun `a per-content refusal after the start replays without the family`() {
        assertEquals(
            PluginDrmStartRules.RefusalAction.REPLAY_WITHOUT_FAMILY,
            PluginDrmStartRules.onRefusal(inStartWait = false, onPlayerForTrack = true, error = notEligible),
        )
        assertEquals(
            PluginDrmStartRules.RefusalAction.LEAVE_TO_PLAYER_ERROR,
            PluginDrmStartRules.onRefusal(false, true, com.parachord.shared.playback.drm.PluginDrmError(licenseDenied = true)),
        )
        assertEquals(PluginDrmStartRules.RefusalAction.IGNORE, PluginDrmStartRules.onRefusal(false, false, notEligible))
    }

    @Test
    fun `a drm player error is classified from the recorded refusal`() {
        assertEquals(com.parachord.shared.playback.drm.PluginDrmOutcome.FAMILY_REFUSED, PluginDrmStartRules.playerErrorOutcome(notEligible))
        assertEquals(
            com.parachord.shared.playback.drm.PluginDrmOutcome.LICENSE_DENIED,
            PluginDrmStartRules.playerErrorOutcome(com.parachord.shared.playback.drm.PluginDrmError(licenseDenied = true)),
        )
        assertNull(PluginDrmStartRules.playerErrorOutcome(null))
        assertNull(PluginDrmStartRules.playerErrorOutcome(com.parachord.shared.playback.drm.PluginDrmError(reason = "load-failed")))
    }

    @Test
    fun `licence answers are announced as they land`() {
        val js = FakeJs(licenseReply = """{"ok":true,"license":"AQI="}""")
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val seen = mutableListOf<PluginDrmSessions.LicenceEvent>()
        CoroutineScope(Dispatchers.Unconfined).launch { s.licenceEvents.collect { seen += it } }
        PluginDrmLicenseCallback("drm_1_a", s, js, provisioning = null).licenseFor(byteArrayOf(1))
        assertTrue(s.isLicensed("drm_1_a"))
        js.licenseReply = """{"ok":false,"error":{"reason":"playback-failed","denialReason":"CUSTOMER_NOT_ELIGIBLE"}}"""
        try { PluginDrmLicenseCallback("drm_1_a", s, js, provisioning = null).licenseFor(byteArrayOf(1)) } catch (_: PluginDrmLicenseException) {}
        assertEquals(PluginDrmSessions.LicenceEvent.Licensed("drm_1_a"), seen[0])
        assertEquals("CUSTOMER_NOT_ELIGIBLE", (seen[1] as PluginDrmSessions.LicenceEvent.Refused).error.denialReason)
    }

    @Test
    fun `play-started waits for the licence`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val item = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        io.mockk.every { player.currentMediaItem } returns item
        io.mockk.every { player.isPlaying } returns true
        io.mockk.every { player.currentPosition } returns 600L
        io.mockk.every { player.audioFormat } returns null
        io.mockk.every { player.duration } returns androidx.media3.common.C.TIME_UNSET
        val telemetry = PluginDrmTelemetry(player, s, CoroutineScope(Dispatchers.Unconfined))
        telemetry.onMediaItemTransition(item, 0)
        // The clear lead plays: no play-started.
        telemetry.onIsPlayingChanged(true)
        assertTrue(js.events.isEmpty())
        // The licence lands while it plays: now it started.
        s.recordLicenseSuccess("drm_1_a")
        assertEquals(1, js.events.size)
        assertTrue(js.events.single().second.contains("\"type\":\"play-started\""))
    }

    @Test
    fun `a refused session never sends play-started`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val item = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        io.mockk.every { player.currentMediaItem } returns item
        io.mockk.every { player.isPlaying } returns true
        val telemetry = PluginDrmTelemetry(player, s, CoroutineScope(Dispatchers.Unconfined))
        telemetry.onMediaItemTransition(item, 0)
        telemetry.onIsPlayingChanged(true)
        s.recordLicenseFailure("drm_1_a", notEligible)
        telemetry.onIsPlayingChanged(true)
        assertTrue(js.events.isEmpty())
    }

    @Test
    fun `telemetry publishes CarAudioFormat for DRM and non-DRM ExoPlayer items and clears on silence or idle`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val drmItem = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        val localItem = MediaItem.fromUri("content://media/external/audio/media/42")
        val silenceItem = MediaItem.fromUri("android.resource://com.parachord.android/raw/silence")

        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        val events = mockk<androidx.media3.common.Player.Events>(relaxed = true)
        val seen = mutableListOf<com.parachord.shared.car.CarAudioFormat>()
        val telemetry = PluginDrmTelemetry(
            player = player,
            sessions = s,
            scope = CoroutineScope(Dispatchers.Unconfined),
            onAudioFormat = { seen.add(it) },
        )

        // DRM E-AC-3 JOC → DOLBY_ATMOS
        io.mockk.every { player.currentMediaItem } returns drmItem
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec-3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        telemetry.onEvents(player, events)

        // DRM plain ec-3 (5.1 without JOC) → DOLBY_AUDIO (never immersive)
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec-3")
            .setSampleMimeType("audio/eac3")
            .build()
        telemetry.onEvents(player, events)

        // Local E-AC-3 JOC → DOLBY_ATMOS
        io.mockk.every { player.currentMediaItem } returns localItem
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec+3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        telemetry.onEvents(player, events)

        // Silence keep-alive loop (external playback) → NONE
        io.mockk.every { player.currentMediaItem } returns silenceItem
        telemetry.onEvents(player, events)

        // Local AC-4 → DOLBY_ATMOS, then STATE_IDLE → NONE
        io.mockk.every { player.currentMediaItem } returns localItem
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ac-4")
            .setSampleMimeType("audio/ac4")
            .build()
        telemetry.onEvents(player, events)
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_IDLE
        telemetry.onEvents(player, events)

        assertEquals(
            listOf(
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.DOLBY_AUDIO,
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.NONE,
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.NONE,
            ),
            seen,
        )
    }

    @Test
    fun `telemetry suppresses stale audioFormat across item transitions until READY and clears on ENDED`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val drmItem = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        val localItem = MediaItem.fromUri("content://media/external/audio/media/99")

        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        val events = mockk<androidx.media3.common.Player.Events>(relaxed = true)
        val seen = mutableListOf<com.parachord.shared.car.CarAudioFormat>()
        val telemetry = PluginDrmTelemetry(
            player = player,
            sessions = s,
            scope = CoroutineScope(Dispatchers.Unconfined),
            onAudioFormat = { seen.add(it) },
        )

        // Playing DRM Atmos (audio/eac3-joc) at STATE_READY.
        val jocFormat = androidx.media3.common.Format.Builder()
            .setCodecs("ec-3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        io.mockk.every { player.currentMediaItem } returns drmItem
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        io.mockk.every { player.audioFormat } returns jocFormat
        telemetry.onEvents(player, events)

        // Transition to local stereo track: ExoPlayer synchronously switches currentMediaItem
        // and enters STATE_BUFFERING while previous audio/eac3-joc audioFormat is still cached.
        io.mockk.every { player.currentMediaItem } returns localItem
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_BUFFERING
        telemetry.onMediaItemTransition(localItem, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        telemetry.onEvents(player, events)

        // New item becomes READY with 320 kbps MP3 audioFormat → classifies as TIER_HIGH (never falsely emits DOLBY_ATMOS).
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setSampleMimeType("audio/mpeg")
            .setAverageBitrate(320_000)
            .build()
        telemetry.onEvents(player, events)

        // Now play a local AC-4 track, then reach STATE_ENDED → clears back to NONE.
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ac-4")
            .setSampleMimeType("audio/ac4")
            .build()
        telemetry.onEvents(player, events)
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_ENDED
        telemetry.onEvents(player, events)

        assertEquals(
            listOf(
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.NONE,
                com.parachord.shared.car.CarAudioFormat.TIER_HIGH,
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.NONE,
            ),
            seen,
        )
    }

    @Test
    fun `telemetry publishes Now Playing quality label using the car Atmos rule`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val drmItem = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        val localItem = MediaItem.fromUri("content://media/external/audio/media/42")

        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        val events = mockk<androidx.media3.common.Player.Events>(relaxed = true)
        val labels = mutableListOf<String?>()
        val telemetry = PluginDrmTelemetry(
            player = player,
            sessions = s,
            scope = CoroutineScope(Dispatchers.Unconfined),
            onQualityLabel = { labels.add(it) },
        )

        // DRM E-AC-3 JOC → "Dolby Atmos"
        io.mockk.every { player.currentMediaItem } returns drmItem
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec-3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        telemetry.onEvents(player, events)

        // DRM plain 5.1 E-AC-3 (without JOC) → null (never "Dolby Atmos")
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec-3")
            .setSampleMimeType("audio/eac3")
            .build()
        telemetry.onEvents(player, events)

        // DRM FLAC → "Lossless"
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("flac")
            .setSampleMimeType("audio/flac")
            .build()
        telemetry.onEvents(player, events)

        // Non-DRM local E-AC-3 JOC → null (quality chip is DRM-only)
        io.mockk.every { player.currentMediaItem } returns localItem
        io.mockk.every { player.audioFormat } returns androidx.media3.common.Format.Builder()
            .setCodecs("ec+3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        telemetry.onEvents(player, events)

        assertEquals(
            listOf("Dolby Atmos", null, "Lossless", null),
            labels,
        )
    }

    @Test
    fun `telemetry updates audioFormat and qualityLabel on AnalyticsListener onAudioInputFormatChanged`() {
        val js = FakeJs()
        val s = sessions(js)
        s.register(session("drm_1_a"))
        val drmItem = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))

        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        val formats = mutableListOf<com.parachord.shared.car.CarAudioFormat>()
        val labels = mutableListOf<String?>()
        val telemetry = PluginDrmTelemetry(
            player = player,
            sessions = s,
            scope = CoroutineScope(Dispatchers.Unconfined),
            onQualityLabel = { labels.add(it) },
            onAudioFormat = { formats.add(it) },
        )

        io.mockk.every { player.currentMediaItem } returns drmItem
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY

        val eventTime = mockk<androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime>(relaxed = true)
        val jocFormat = androidx.media3.common.Format.Builder()
            .setCodecs("ec+3")
            .setSampleMimeType("audio/eac3-joc")
            .build()
        val flacFormat = androidx.media3.common.Format.Builder()
            .setCodecs("flac")
            .setSampleMimeType("audio/flac")
            .build()

        // ExoPlayer notifies only AnalyticsListener (not Player.Listener) when the
        // audio decoder input format changes after STATE_READY or on adaptive switches.
        telemetry.onAudioInputFormatChanged(eventTime, jocFormat, null)
        telemetry.onAudioInputFormatChanged(eventTime, flacFormat, null)

        assertEquals(
            listOf(
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                com.parachord.shared.car.CarAudioFormat.TIER_HD,
            ),
            formats,
        )
        assertEquals(listOf("Dolby Atmos", "Lossless"), labels)

        // Lossy bitrate maps to PlaybackQualityTier thresholds: 96 kbps → TIER_SAVER, 320 kbps → TIER_HIGH.
        val lowMp3 = androidx.media3.common.Format.Builder()
            .setSampleMimeType("audio/mpeg")
            .setAverageBitrate(96_000)
            .build()
        val highMp3 = androidx.media3.common.Format.Builder()
            .setSampleMimeType("audio/mpeg")
            .setAverageBitrate(320_000)
            .build()
        telemetry.onAudioInputFormatChanged(eventTime, lowMp3, null)
        assertEquals(com.parachord.shared.car.CarAudioFormat.TIER_SAVER, formats.last())
        telemetry.onAudioInputFormatChanged(eventTime, highMp3, null)
        assertEquals(com.parachord.shared.car.CarAudioFormat.TIER_HIGH, formats.last())

        // During STATE_BUFFERING immediately after a media item transition,
        // onAudioInputFormatChanged must stay gated at NONE until STATE_READY.
        val nextItem = MediaItem.fromUri(PluginDrmUris.uriFor("drm_1_a"))
        telemetry.onMediaItemTransition(nextItem, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_BUFFERING
        io.mockk.every { player.audioFormat } returns jocFormat
        telemetry.onAudioInputFormatChanged(eventTime, jocFormat, null)
        assertEquals(com.parachord.shared.car.CarAudioFormat.NONE, formats.last())

        io.mockk.every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        telemetry.onEvents(player, mockk<androidx.media3.common.Player.Events>(relaxed = true))
        assertEquals(com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS, formats.last())
    }

    companion object {
        private val MPD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT3M30S" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">
              <Period>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation id="1" codecs="opus" bandwidth="197343" audioSamplingRate="48000">
                    <BaseURL>https://cdn.example.com/a/1.mp4</BaseURL>
                    <SegmentBase indexRange="0-100"><Initialization range="0-50"/></SegmentBase>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
    }
}
