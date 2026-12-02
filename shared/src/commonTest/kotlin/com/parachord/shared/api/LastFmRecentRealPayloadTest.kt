package com.parachord.shared.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A real user.getrecenttracks answer (Dec 2026, trimmed to three tracks) decodes. */
class LastFmRecentRealPayloadTest {
    @Test
    fun realRecentTracksAnswerDecodes() = runTest {
        val body = """{"recenttracks": {"track": [{"artist": {"mbid": "c4593b34-2a94-4e44-ae10-4a0f4c0b4da8", "#text": "Sylvan Esso"}, "streamable": "0", "image": [{"size": "small", "#text": "https://lastfm-img.freetls.fastly.net/i/u/34s/84e5ece7f16def5c3824d2ca2af9a7f3.jpg"}], "mbid": "c741d685-fe71-41b1-9360-771cd1cc508e", "album": {"mbid": "88c8f541-f033-47f5-a9a0-29909e14eee5", "#text": "Ow \u221e"}, "name": "Hot Slob", "url": "https://www.last.fm/music/Sylvan+Esso/_/Hot+Slob", "date": {"uts": "1796221385", "#text": "02 Dec 2026, 14:23"}}, {"artist": {"mbid": "08bc3361-3c2b-4a3e-b9ba-2fa334c02424", "#text": "Mourn"}, "streamable": "0", "image": [{"size": "small", "#text": "https://lastfm-img.freetls.fastly.net/i/u/34s/37100cf87c474b33cbb2eea8e40ab8f2.jpg"}], "mbid": "0a0a11ce-0191-489e-9c0d-020d2781cdd8", "album": {"mbid": "1c3e8b82-b224-4252-b8ff-0224f9be7f51", "#text": "Mourn"}, "name": "Otitis", "url": "https://www.last.fm/music/Mourn/_/Otitis", "date": {"uts": "1796221271", "#text": "02 Dec 2026, 14:21"}}, {"artist": {"mbid": "", "#text": "Sailor Honeymoon"}, "streamable": "0", "image": [{"size": "small", "#text": "https://lastfm-img.freetls.fastly.net/i/u/34s/2f29015b738015bc57773e188dd985fd.jpg"}], "mbid": "", "album": {"mbid": "3103f6bc-0105-4f5d-8975-770ffaf0060c", "#text": "The Worst of Sailor Honeymoon"}, "name": "My Band", "url": "https://www.last.fm/music/Sailor+Honeymoon/_/My+Band", "date": {"uts": "1796221143", "#text": "02 Dec 2026, 14:19"}}], "@attr": {"user": "phredspin", "totalPages": "2288", "page": "1", "perPage": "50", "total": "114358"}}}"""
        val client = LastFmClient(HttpClient(MockEngine {
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }))
        val r = client.getUserRecentTracks(user = "u", apiKey = "k", limit = 3)
        assertEquals(3, r.recenttracks?.track?.size)
        assertEquals("Hot Slob", r.recenttracks?.track?.first()?.name)
    }
}
