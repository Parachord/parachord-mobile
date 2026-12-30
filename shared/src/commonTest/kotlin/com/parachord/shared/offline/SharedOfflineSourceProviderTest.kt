package com.parachord.shared.offline

import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.resolver.ResolvedSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedOfflineSourceProviderTest {

    @Test
    fun `reuses row cached and library sources and skips live resolve when all eligible resolvers are known`() = runTest {
        var liveCalled = false
        val provider = SharedOfflineSourceProvider(
            librarySources = { _, _ ->
                listOf(
                    ResolvedSource(
                        url = "subsonic:track:lib1",
                        sourceType = "subsonic",
                        resolver = "subsonic",
                        confidence = 0.92,
                        pluginTrackId = "lib1",
                    ),
                )
            },
            cachedSources = {
                listOf(
                    ResolvedSource(
                        url = "spotify:track:sp1",
                        sourceType = "stream",
                        resolver = "spotify",
                        confidence = 0.99,
                        spotifyId = "sp1",
                    ),
                )
            },
            resolveMissing = { _, _ ->
                liveCalled = true
                emptyList()
            },
        )

        val track = PlaylistTrack(
            playlistId = "p1",
            position = 0,
            trackTitle = "Song",
            trackArtist = "Artist",
            trackResolver = "localfiles",
            trackSourceUrl = "file:///local/song.flac",
        )
        val result = provider.resolveForOffline(track, setOf("subsonic", "localfiles"))

        assertEquals(false, liveCalled)
        assertEquals(setOf("spotify", "subsonic", "localfiles"), result.map { it.resolver }.toSet())
    }

    @Test
    fun `queries live resolver only for missing eligible resolvers and prefers live results`() = runTest {
        var queriedResolvers: Set<String>? = null
        val provider = SharedOfflineSourceProvider(
            librarySources = { _, _ -> emptyList() },
            cachedSources = {
                listOf(
                    ResolvedSource(
                        url = "spotify:track:sp1",
                        sourceType = "stream",
                        resolver = "spotify",
                        confidence = 0.99,
                        spotifyId = "sp1",
                    ),
                    ResolvedSource(
                        url = "subsonic:track:cached1",
                        sourceType = "subsonic",
                        resolver = "subsonic",
                        confidence = 0.90,
                        pluginTrackId = "cached1",
                    ),
                )
            },
            resolveMissing = { _, missing ->
                queriedResolvers = missing
                listOf(
                    ResolvedSource(
                        url = "jellyfin:track:live1",
                        sourceType = "jellyfin",
                        resolver = "jellyfin",
                        confidence = 0.95,
                        pluginTrackId = "live1",
                    ),
                )
            },
        )

        val track = PlaylistTrack(
            playlistId = "p1",
            position = 0,
            trackTitle = "Song",
            trackArtist = "Artist",
        )
        val result = provider.resolveForOffline(track, setOf("subsonic", "jellyfin"))

        assertEquals(setOf("jellyfin"), queriedResolvers)
        assertEquals(setOf("spotify", "subsonic", "jellyfin"), result.map { it.resolver }.toSet())
        assertTrue(result.any { it.resolver == "jellyfin" && it.pluginTrackId == "live1" })
    }
}
