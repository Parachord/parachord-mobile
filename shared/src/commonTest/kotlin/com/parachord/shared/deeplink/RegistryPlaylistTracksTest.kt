package com.parachord.shared.deeplink

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A plug-in playlist's tracks keep what the plug-in sent: the cover, the recording id and the length (desktop reads them too). */
class RegistryPlaylistTracksTest {

    private fun resolver(answer: String): ProviderPlaylistResolver {
        val auth = object : AuthTokenProvider {
            override suspend fun tokenFor(realm: AuthRealm): AuthCredential? = null
            override suspend fun invalidate(realm: AuthRealm) {}
        }
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        return ProviderPlaylistResolver(
            spotifyClient = SpotifyClient(http, auth),
            appleMusicClient = AppleMusicClient(http),
            httpClient = http,
            appleMusicDeveloperToken = "dev",
            spotifyAccessToken = { null },
            pluginLookupPlaylistJson = { answer },
        )
    }

    @Test fun aTrackKeepsItsCoverRecordingIdAndLength() = runTest {
        val play = resolver(
            """{"resolverId":"listenbrainz","playlist":{"name":"Weekly Jams","tracks":[
              {"title":"Hooch","artist":"Melvins","album":"Stoner Witch","duration":284,
               "mbid":"4eb9165f","albumArt":"https://coverartarchive.org/release/450a/front-250"}]}}""",
        ).resolve("https://listenbrainz.org/playlist/b756/")!!
        val t = play.tracks.single()
        assertEquals("https://coverartarchive.org/release/450a/front-250", t.artworkUrl)
        assertEquals("4eb9165f", t.mbid)
        assertEquals(284_000L, t.durationMs)
        assertEquals("Stoner Witch", t.album)
    }

    @Test fun aTrackWithoutThemKeepsNone() = runTest {
        val play = resolver(
            """{"resolverId":"listenbrainz","playlist":{"name":"Mix","tracks":[
              {"title":"A","artist":"B","duration":null,"albumArt":"","mbid":" "}]}}""",
        ).resolve("https://listenbrainz.org/playlist/x/")!!
        val t = play.tracks.single()
        assertNull(t.artworkUrl)
        assertNull(t.mbid)
        assertNull(t.durationMs)
    }
}
