package com.parachord.shared.metadata

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmReplyClass
import com.parachord.shared.api.LastFmStatus
import com.parachord.shared.cache.PersistentJsonCache
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * While Last.fm refuses the key (#718) it is left out of the discography's
 * providers, so MusicBrainz's answer is complete and cached; once the key
 * works again Last.fm is asked again.
 */
class LastFmRefusedDiscographyCacheTest {

    private var lastFmCalls = 0
    private val status = LastFmStatus()
    private val client = LastFmClient(HttpClient(MockEngine {
        lastFmCalls++
        respond(REFUSED, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }), status)

    private class MusicBrainz : MetadataProvider {
        var calls = 0
        override val name = "musicbrainz"
        override val priority = 0
        override suspend fun isAvailable() = true
        override suspend fun searchTracks(query: String, limit: Int) = emptyList<TrackSearchResult>()
        override suspend fun searchAlbums(query: String, limit: Int) = emptyList<AlbumSearchResult>()
        override suspend fun searchArtists(query: String, limit: Int) = emptyList<ArtistInfo>()
        override suspend fun getArtistInfo(artistName: String): ArtistInfo? = null
        override suspend fun getAlbumTracks(albumTitle: String, artistName: String): AlbumDetail? = null
        override suspend fun getArtistAlbums(artistName: String, limit: Int): List<AlbumSearchResult> {
            calls++
            return listOf(AlbumSearchResult("Dummy", artistName))
        }
    }

    private val mb = MusicBrainz()
    private var disk: String? = null

    @Test
    fun aRefusedKeyLeavesLastFmOutAndTheDiscographyIsCached() = runTest {
        val s = MetadataService(
            providers = listOf(mb, LastFmProvider(client, "KEY", status)),
            getDisabledProviders = { emptySet() },
            artistAlbumsCache = PersistentJsonCache(
                ListSerializer(AlbumSearchResult.serializer()), { disk }, { disk = it },
                ttlMs = 1_000_000L, maxEntries = 10, scope = backgroundScope,
            ),
        )
        status.record(LastFmReplyClass.KEY_REFUSED, signed = false)

        val first = s.getArtistAlbumsProgressively("Portishead").toList().last()
        assertEquals(listOf("Dummy"), first.map { it.title })
        assertEquals(0, lastFmCalls, "Last.fm isn't asked while its key is refused")
        s.getArtistAlbumsProgressively("Portishead").toList()
        assertEquals(1, mb.calls, "the discography is served from the cache")

        status.record(LastFmReplyClass.OK, signed = false)
        runCatching { s.getArtistAlbumsProgressively("Portishead").toList() }
        assertTrue(lastFmCalls > 0, "Last.fm is asked again once the key works")
    }

    private companion object {
        const val REFUSED = """{"error":10,"message":"Invalid API key"}"""
    }
}
