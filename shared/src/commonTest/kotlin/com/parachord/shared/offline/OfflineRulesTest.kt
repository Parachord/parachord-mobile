package com.parachord.shared.offline

import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.plugin.HostPlayback
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.resolver.ResolvedSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineRulesTest {

    private fun plugin(
        id: String,
        vararg caps: String,
        hasStreamUrl: Boolean = false,
    ) = PluginManager.PluginInfo(
        id = id,
        name = id,
        version = "1.0.0",
        capabilities = caps.associateWith { true },
        hasStreamUrl = hasStreamUrl,
    )

    private val subsonic = plugin("subsonic", "resolve", "stream", "html5Stream", "offline", hasStreamUrl = true)
    private val customOffline = plugin("jellyfin", "resolve", "stream", "html5Stream", "offline", hasStreamUrl = true)
    private val offlineWithoutStream = plugin("brokenoffline", "resolve", "offline")
    private val spotify = plugin("spotify", "resolve", "stream")
    private val appleMusic = plugin("applemusic", "resolve", "stream")
    private val localFiles = plugin("localfiles", "resolve", "local", "stream")

    @Test
    fun `eligibleOfflineResolvers includes offline and local plugins while filtering inactive and disabled`() {
        val eligible = OfflineRules.eligibleOfflineResolvers(
            plugins = listOf(spotify, appleMusic, subsonic, customOffline, offlineWithoutStream, localFiles),
            activeResolvers = listOf("spotify", "subsonic", "jellyfin", "brokenoffline", "localfiles"),
            notPlaying = listOf("jellyfin"),
            offlineOffResolvers = emptySet(),
            hostPaths = HostPlayback.ANDROID,
        )
        assertEquals(setOf("subsonic", "localfiles"), eligible)
    }

    @Test
    fun `eligibleOfflineResolvers excludes resolvers with offline switch turned off`() {
        val eligible = OfflineRules.eligibleOfflineResolvers(
            plugins = listOf(subsonic, customOffline, localFiles),
            activeResolvers = listOf("subsonic", "jellyfin", "localfiles"),
            notPlaying = emptyList(),
            offlineOffResolvers = setOf("subsonic"),
            hostPaths = HostPlayback.IOS,
        )
        assertEquals(setOf("jellyfin", "localfiles"), eligible)
    }

    @Test
    fun `eligibleOfflineResolvers excludes inactive resolvers and respects empty active set as all enabled`() {
        val inactiveExcluded = OfflineRules.eligibleOfflineResolvers(
            plugins = listOf(subsonic, localFiles),
            activeResolvers = listOf("localfiles"),
            notPlaying = emptyList(),
            offlineOffResolvers = emptySet(),
        )
        assertEquals(setOf("localfiles"), inactiveExcluded)

        val emptyActiveMeansAll = OfflineRules.eligibleOfflineResolvers(
            plugins = listOf(subsonic, localFiles),
            activeResolvers = emptyList(),
            notPlaying = emptyList(),
            offlineOffResolvers = emptySet(),
        )
        assertEquals(setOf("subsonic", "localfiles"), emptyActiveMeansAll)
    }

    @Test
    fun `selectOfflineSource uses playback priority order filtered to offline capable resolvers`() {
        val sources = listOf(
            ResolvedSource(url = "spotify:track:sp1", sourceType = "stream", resolver = "spotify", confidence = 0.99, spotifyId = "sp1"),
            ResolvedSource(url = "applemusic:am1", sourceType = "stream", resolver = "applemusic", confidence = 0.98, appleMusicId = "am1"),
            ResolvedSource(url = "subsonic:track:s1", sourceType = "stream", resolver = "subsonic", confidence = 0.85, pluginTrackId = "s1"),
            ResolvedSource(url = "jellyfin:track:j1", sourceType = "stream", resolver = "jellyfin", confidence = 0.95, pluginTrackId = "j1"),
        )
        val picked = OfflineRules.selectOfflineSource(
            sources = sources,
            resolverOrder = listOf("spotify", "applemusic", "subsonic", "jellyfin"),
            eligibleResolvers = setOf("subsonic", "jellyfin"),
        )
        assertEquals("subsonic", picked?.resolver)
    }

    @Test
    fun `selectOfflineSource lets localfiles win when ranked above downloadable resolver`() {
        val sources = listOf(
            ResolvedSource(url = "subsonic:track:s1", sourceType = "stream", resolver = "subsonic", confidence = 0.95, pluginTrackId = "s1"),
            ResolvedSource(url = "file:///music/song.flac", sourceType = "local", resolver = "localfiles", confidence = 0.85),
        )
        val localFirst = OfflineRules.selectOfflineSource(
            sources = sources,
            resolverOrder = listOf("localfiles", "subsonic"),
            eligibleResolvers = setOf("localfiles", "subsonic"),
        )
        assertEquals("localfiles", localFirst?.resolver)

        val subsonicFirst = OfflineRules.selectOfflineSource(
            sources = sources,
            resolverOrder = listOf("subsonic", "localfiles"),
            eligibleResolvers = setOf("localfiles", "subsonic"),
        )
        assertEquals("subsonic", subsonicFirst?.resolver)
    }

    @Test
    fun `selectOfflineSource rejects noMatch purchaseOnly and low confidence sources`() {
        val sources = listOf(
            ResolvedSource(url = "", sourceType = "stream", resolver = "subsonic", confidence = 0.99, noMatch = true),
            ResolvedSource(url = "subsonic:track:buy", sourceType = "stream", resolver = "subsonic", confidence = 0.99, streamable = false),
            ResolvedSource(url = "subsonic:track:low", sourceType = "stream", resolver = "subsonic", confidence = 0.30, pluginTrackId = "low"),
        )
        val picked = OfflineRules.selectOfflineSource(
            sources = sources,
            resolverOrder = listOf("subsonic"),
            eligibleResolvers = setOf("subsonic"),
        )
        assertNull(picked)
    }

    @Test
    fun `pickPlaybackWithOffline enforces online preference offline fallback and manual switch rules`() {
        val downloaded = OfflineDownloadedFile(
            trackKey = "song|artist",
            resolver = "subsonic",
            pluginTrackId = "s1",
            fileName = "abc.mp3",
            fileUri = "file:///offline/abc.mp3",
            sizeBytes = 1024L,
        )

        // No downloaded file -> normal
        assertEquals(
            OfflinePlaybackDecision.UseNormal,
            OfflineRules.pickPlaybackWithOffline(
                downloaded = null,
                topRankedResolver = "spotify",
                online = true,
                preferDownloadedOverPriority = true,
                isManualSwitch = false,
            ),
        )

        // Online + preferDownloaded=true -> uses downloaded even if Spotify ranks higher
        assertIs<OfflinePlaybackDecision.UseDownloaded>(
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "spotify",
                online = true,
                preferDownloadedOverPriority = true,
                isManualSwitch = false,
            ),
        )

        // Online + preferDownloaded=false + higher-priority different resolver -> uses normal
        assertEquals(
            OfflinePlaybackDecision.UseNormal,
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "spotify",
                online = true,
                preferDownloadedOverPriority = false,
                isManualSwitch = false,
            ),
        )

        // Online + preferDownloaded=false + SAME resolver wins -> uses downloaded (never stream-cached)
        assertIs<OfflinePlaybackDecision.UseDownloaded>(
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "subsonic",
                online = true,
                preferDownloadedOverPriority = false,
                isManualSwitch = false,
            ),
        )

        // Online + preferDownloaded=false + no online winner -> uses downloaded
        assertIs<OfflinePlaybackDecision.UseDownloaded>(
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = null,
                online = true,
                preferDownloadedOverPriority = false,
                isManualSwitch = false,
            ),
        )

        // Offline + preferDownloaded=false -> always uses downloaded
        assertIs<OfflinePlaybackDecision.UseDownloaded>(
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "spotify",
                online = false,
                preferDownloadedOverPriority = false,
                isManualSwitch = false,
            ),
        )

        // Manual switch to another resolver -> honors user pick
        assertEquals(
            OfflinePlaybackDecision.UseNormal,
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "spotify",
                online = true,
                preferDownloadedOverPriority = true,
                isManualSwitch = true,
            ),
        )

        // Manual switch to the downloaded resolver -> plays downloaded file directly
        assertIs<OfflinePlaybackDecision.UseDownloaded>(
            OfflineRules.pickPlaybackWithOffline(
                downloaded = downloaded,
                topRankedResolver = "subsonic",
                online = true,
                preferDownloadedOverPriority = false,
                isManualSwitch = true,
            ),
        )
    }

    @Test
    fun `extensionForResponse and isAudioContentType infer extensions and reject error documents`() {
        assertEquals("mp3", OfflineRules.extensionForResponse("audio/mpeg; charset=utf-8"))
        assertEquals("flac", OfflineRules.extensionForResponse("audio/flac"))
        assertEquals("m4a", OfflineRules.extensionForResponse("audio/mp4"))
        assertEquals("ogg", OfflineRules.extensionForResponse("audio/ogg"))
        assertEquals("opus", OfflineRules.extensionForResponse("audio/opus"))
        assertEquals("wav", OfflineRules.extensionForResponse("audio/x-wav"))
        assertEquals(
            "flac",
            OfflineRules.extensionForResponse(
                mimeType = "application/octet-stream",
                contentDisposition = "attachment; filename=\"01 - Track.FLAC\"",
            ),
        )
        assertEquals("mp3", OfflineRules.extensionForResponse("application/octet-stream", null))

        assertTrue(OfflineRules.isAudioContentType("audio/mpeg"))
        assertTrue(OfflineRules.isAudioContentType("application/octet-stream"))
        assertTrue(OfflineRules.isAudioContentType(null))
        assertFalse(OfflineRules.isAudioContentType("text/xml; charset=utf-8"))
        assertFalse(OfflineRules.isAudioContentType("application/xml"))
        assertFalse(OfflineRules.isAudioContentType("application/json"))
        assertFalse(OfflineRules.isAudioContentType("text/html"))
    }

    @Test
    fun `computePlaylistProgress and OfflineCopy format syncing complete and issue states`() {
        val entries = mapOf(
            "a|x" to OfflineTrackEntry("a|x", "A", "X", "subsonic", fileName = "a.mp3", sizeBytes = 2_000_000L, status = OfflineTrackStatus.DOWNLOADED),
            "b|x" to OfflineTrackEntry("b|x", "B", "X", "localfiles", status = OfflineTrackStatus.LOCAL),
            "c|x" to OfflineTrackEntry("c|x", "C", "X", "subsonic", status = OfflineTrackStatus.DOWNLOADING),
            "d|x" to OfflineTrackEntry("d|x", "D", "X", "subsonic", status = OfflineTrackStatus.FAILED),
            "e|x" to OfflineTrackEntry("e|x", "E", "X", "", status = OfflineTrackStatus.UNAVAILABLE),
        )
        val syncing = OfflineRules.computePlaylistProgress(
            playlistId = "p1",
            enabled = true,
            trackKeys = listOf("a|x", "b|x", "c|x", "a|x"), // duplicate key counted once
            entries = entries,
        )
        assertEquals(3, syncing.totalTracks)
        assertEquals(2, syncing.readyTracks)
        assertEquals(1, syncing.downloadingTracks)
        assertTrue(syncing.isSyncing)
        assertEquals("Downloading 2 of 3\u2026", OfflineCopy.playlistStatusLine(syncing))

        val complete = OfflineRules.computePlaylistProgress(
            playlistId = "p1",
            enabled = true,
            trackKeys = listOf("a|x", "b|x"),
            entries = entries,
        )
        assertTrue(complete.isComplete)
        assertFalse(complete.hasIssues)
        assertTrue(OfflineCopy.playlistStatusLine(complete).startsWith(OfflineCopy.AVAILABLE_OFFLINE))

        val withIssues = OfflineRules.computePlaylistProgress(
            playlistId = "p1",
            enabled = true,
            trackKeys = listOf("a|x", "d|x", "e|x"),
            entries = entries,
        )
        assertTrue(withIssues.hasIssues)
        val issueLine = OfflineCopy.playlistStatusLine(withIssues)
        assertTrue("1 of 3 available offline" in issueLine)
        assertTrue("1 failed" in issueLine)
        assertTrue("1 unavailable" in issueLine)

        val waitingPartial = OfflineRules.computePlaylistProgress(
            playlistId = "p1",
            enabled = true,
            trackKeys = listOf("a|x", "c|x"),
            entries = entries,
            waitingForWifi = true,
        )
        assertTrue(waitingPartial.waitingForWifi)
        assertFalse(waitingPartial.isSyncing)
        assertTrue(OfflineCopy.playlistStatusLine(waitingPartial).startsWith("${OfflineCopy.WAITING_FOR_WIFI} \u00B7 1 of 2"))

        val waitingNoneReady = OfflineRules.computePlaylistProgress(
            playlistId = "p1",
            enabled = true,
            trackKeys = listOf("c|x"),
            entries = entries,
            waitingForWifi = true,
        )
        assertTrue(waitingNoneReady.waitingForWifi)
        assertFalse(waitingNoneReady.isSyncing)
        assertEquals(OfflineCopy.WAITING_FOR_WIFI, OfflineCopy.playlistStatusLine(waitingNoneReady))

        assertEquals("No offline downloads", OfflineCopy.storageSummary(0L, 0, 0))
        assertTrue(OfflineCopy.storageSummary(5_242_880L, 1, 1).contains("1 track across 1 playlist"))
        assertTrue(OfflineCopy.storageSummary(5_242_880L, 1_250, 2).contains("1,250 tracks across 2 playlists"))
    }

    @Test
    fun `rowSourceForTrack mergeSourcesForOffline missingEligibleResolvers and combineSourcesForOffline`() {
        val subsonicRow = PlaylistTrack(
            playlistId = "p1",
            position = 0,
            trackTitle = "Track",
            trackArtist = "Artist",
            trackResolver = "subsonic",
            trackSourceUrl = "subsonic:track:42",
        )
        val rowSrc = OfflineRules.rowSourceForTrack(subsonicRow)
        assertEquals("subsonic", rowSrc?.resolver)
        assertEquals("42", rowSrc?.pluginTrackId)
        assertEquals("subsonic", rowSrc?.sourceType)

        val localRow = subsonicRow.copy(trackResolver = "localfiles", trackSourceUrl = "file:///a.flac")
        assertEquals("local", OfflineRules.rowSourceForTrack(localRow)?.sourceType)

        val spotifyCached = ResolvedSource(url = "spotify:track:sp1", sourceType = "stream", resolver = "spotify", confidence = 0.99)
        val merged = OfflineRules.mergeSourcesForOffline(rowSrc, listOf(spotifyCached))
        assertEquals(setOf("spotify", "subsonic"), merged.map { it.resolver }.toSet())

        // Only localfiles is missing from {subsonic, localfiles}; Spotify is never requested.
        val missing = OfflineRules.missingEligibleResolvers(setOf("subsonic", "localfiles"), merged)
        assertEquals(setOf("localfiles"), missing)

        // Fresh live result replaces stale/row source for the same resolver while keeping others.
        val liveLocal = ResolvedSource(url = "file:///b.flac", sourceType = "local", resolver = "localfiles", confidence = 1.0)
        val liveSubsonic = ResolvedSource(url = "subsonic:track:99", sourceType = "subsonic", resolver = "subsonic", confidence = 1.0, pluginTrackId = "99")
        val combined = OfflineRules.combineSourcesForOffline(listOf(liveLocal, liveSubsonic), merged)
        assertEquals("99", combined.first { it.resolver == "subsonic" }.pluginTrackId)
        assertEquals(setOf("localfiles", "subsonic", "spotify"), combined.map { it.resolver }.toSet())
    }
}
