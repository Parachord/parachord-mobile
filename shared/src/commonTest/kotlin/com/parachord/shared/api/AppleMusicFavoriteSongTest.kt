package com.parachord.shared.api

import com.parachord.shared.plugin.MusicKitBridgeCalls
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The `musicKit` bridge's favourite (desktop's `favoriteSong`, `apple-music-api.test.js` vectors). */
class AppleMusicFavoriteSongTest {

    private class Call(val method: HttpMethod, val url: String, val auth: String?, val mut: String?, val body: String)

    private class Rig(val catalog: AppleMusicCatalog, val calls: MutableList<Call>)

    private fun rig(token: String = "DEV", status: HttpStatusCode = HttpStatusCode.NoContent): Rig {
        val calls = mutableListOf<Call>()
        val engine = MockEngine { req ->
            calls += Call(
                req.method, req.url.toString(), req.headers[HttpHeaders.Authorization], req.headers["Music-User-Token"],
                (req.body as? TextContent)?.text.orEmpty(),
            )
            respond("", status)
        }
        return Rig(AppleMusicCatalog(HttpClient(engine), token, MusicKitCatalogLimiter()), calls)
    }

    @Test
    fun aPersonalRatingOfOneOnTheCatalogSongByPut() = runTest {
        val r = rig()
        assertEquals(FavoriteSongResult.Ok, r.catalog.favoriteSong("907242702", "MUT"))
        val call = r.calls.single()
        assertEquals(HttpMethod.Put, call.method)
        assertEquals("https://api.music.apple.com/v1/me/ratings/songs/907242702", call.url)
        assertEquals("Bearer DEV", call.auth)
        assertEquals("MUT", call.mut)
        assertEquals("""{"type":"rating","attributes":{"value":1}}""", call.body)
    }

    @Test
    fun aLibraryIdOrAnythingNotACatalogIdIsRefusedWithoutAsking() = runTest {
        val r = rig()
        assertEquals(FavoriteSongResult.NoMatch("not-catalog"), r.catalog.favoriteSong("i.7PJNN4mfXlD68R", "MUT"))
        assertEquals(FavoriteSongResult.NoMatch("not-catalog"), r.catalog.favoriteSong("../me/library", "MUT"))
        assertEquals(FavoriteSongResult.NoMatch("not-catalog"), r.catalog.favoriteSong("", "MUT"))
        assertTrue(r.calls.isEmpty())
        assertTrue(isFavoritableSongId("123"))
        assertFalse(isFavoritableSongId(null))
    }

    @Test
    fun aSongAppleDoesNotHaveIsNoMatchAndOtherFailuresAreFailures() = runTest {
        assertEquals(FavoriteSongResult.NoMatch("not-found"), rig(status = HttpStatusCode.NotFound).catalog.favoriteSong("1", "MUT"))
        assertEquals(FavoriteSongResult.Failed(500), rig(status = HttpStatusCode.InternalServerError).catalog.favoriteSong("1", "MUT"))
        assertEquals(FavoriteSongResult.NotReady("token-refused"), rig(status = HttpStatusCode.Forbidden).catalog.favoriteSong("1", "MUT"))
    }

    @Test
    fun noSignInOrNoDeveloperTokenIsNotReadyAndAsksNothing() = runTest {
        val r = rig()
        assertEquals(FavoriteSongResult.NotReady("not-signed-in"), r.catalog.favoriteSong("1", null))
        assertEquals(FavoriteSongResult.NotReady("no-developer-token"), rig(token = "").catalog.favoriteSong("1", "MUT"))
        assertTrue(r.calls.isEmpty())
    }

    @Test
    fun theBridgeAnswersInTheShapeTheBlockReads() = runTest {
        val catalog = rig().catalog
        assertEquals("""{"signedIn":true}""", MusicKitBridgeCalls.answer("isSignedIn", "", catalog, "MUT"))
        assertEquals("""{"signedIn":false}""", MusicKitBridgeCalls.answer("isSignedIn", "", catalog, null))
        assertEquals("""{"ok":true}""", MusicKitBridgeCalls.answer("favoriteSong", "42", catalog, "MUT"))
        assertEquals("""{"ok":false,"reason":"not-catalog"}""", MusicKitBridgeCalls.answer("favoriteSong", "i.x", catalog, "MUT"))
        assertEquals("""{"notReady":"not-signed-in"}""", MusicKitBridgeCalls.answer("favoriteSong", "42", catalog, null))
        assertEquals("""{"failed":0}""", MusicKitBridgeCalls.answer("unfavoriteSong", "42", catalog, "MUT"))
    }

    @Test
    fun onlyTheBridgesOwnCallbackIdsAreAccepted() {
        assertTrue(MusicKitBridgeCalls.isCallbackId("amk_12"))
        assertFalse(MusicKitBridgeCalls.isCallbackId("amk_1'];alert(1);//"))
        assertFalse(MusicKitBridgeCalls.isCallbackId("ws_1"))
    }
}
