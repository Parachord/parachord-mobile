package com.parachord.shared.sync

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.AppleMusicLibraryClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Apple can't replace a library playlist's tracks, so a push appends only what
 * the playlist lacks (#820). That needs the whole playlist: a read that stops
 * partway made every track past the cut look missing, and they were appended
 * again. A read that can't reach the end throws, and the push appends nothing.
 */
class AppleMusicPartialReadTest {

    private val json = headersOf("Content-Type", "application/json")

    private fun songs(ids: IntRange) = ids.joinToString(",") { n ->
        """{"id":"i.$n","type":"library-songs","attributes":{"name":"Song $n","artistName":"Artist",
            "playParams":{"id":"i.$n","kind":"song","isLibrary":true,"catalogId":"$n"}}}"""
    }

    private fun page(ids: IntRange, nextOffset: Int?): String {
        val next = nextOffset?.let { ""","next":"/v1/me/library/playlists/p.1/tracks?offset=$it"""" } ?: ""
        return """{"data":[${songs(ids)}]$next}"""
    }

    /** [pages] maps a requested offset to (status, body). */
    private class Recorder {
        val appended = mutableListOf<String>()
        val trackOffsets = mutableListOf<Int>()
        val put = mutableListOf<String>()
    }

    private fun provider(
        rec: Recorder,
        putStatus: HttpStatusCode = HttpStatusCode.Unauthorized,
        pages: (Int) -> Pair<HttpStatusCode, String>,
    ): AppleMusicSyncProvider {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/tracks") && req.method == HttpMethod.Put -> {
                    val body = (req.body as io.ktor.http.content.TextContent).text
                    rec.put += Regex("\"id\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }
                    respond("", putStatus, json)
                }
                path.endsWith("/tracks") && req.method == HttpMethod.Post -> {
                    val body = (req.body as io.ktor.http.content.TextContent).text
                    rec.appended += Regex("\"id\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }
                    respond("", HttpStatusCode.Created, json)
                }
                path.endsWith("/tracks") -> {
                    val offset = req.url.parameters["offset"]?.toInt() ?: 0
                    rec.trackOffsets += offset
                    val (status, body) = pages(offset)
                    respond(body, status, json)
                }
                path.endsWith("/me/library/playlists") -> respond("""{"data":[]}""", HttpStatusCode.OK, json)
                else -> respond("{}", HttpStatusCode.NotFound, json)
            }
        }
        val http = HttpClient(engine)
        val tokens = object : AuthTokenProvider {
            override suspend fun tokenFor(realm: AuthRealm): AuthCredential? = AuthCredential.BearerWithMUT("dev", "mut")
            override suspend fun invalidate(realm: AuthRealm) {}
        }
        return AppleMusicSyncProvider(AppleMusicLibraryClient(http, tokens), AppleMusicClient(http))
    }

    private val intended = (1..250).map { it.toString() }

    @Test fun aReadThat404sOnPage3_throws_andAppendsNothing() = runTest {
        val rec = Recorder()
        val p = provider(rec) { offset ->
            when (offset) {
                0 -> HttpStatusCode.OK to page(1..100, 100)
                100 -> HttpStatusCode.OK to page(101..200, 200)
                else -> HttpStatusCode.NotFound to "{}"
            }
        }
        assertTrue(runCatching { p.fetchPlaylistTracks("p.1") }.isFailure, "a read cut off by a 404 must throw")
        assertTrue(runCatching { p.replacePlaylistTracks("p.1", intended) }.isFailure, "the push must fail")
        assertEquals(emptyList(), rec.appended)
    }

    @Test fun aShortMiddlePage_isNotTheEnd_theReadFollowsNext() = runTest {
        // Apple's page 2 holds 60 songs but says there's more, starting at offset 200.
        val rec = Recorder()
        val p = provider(rec) { offset ->
            when (offset) {
                0 -> HttpStatusCode.OK to page(1..100, 100)
                100 -> HttpStatusCode.OK to page(101..160, 200)
                200 -> HttpStatusCode.OK to page(201..250, null)
                else -> HttpStatusCode.NotFound to "{}"
            }
        }
        val read = p.fetchPlaylistTracks("p.1").map { it.trackAppleMusicId }
        assertEquals((1..160).map { "$it" } + (201..250).map { "$it" }, read)
        assertEquals(listOf(0, 100, 200), rec.trackOffsets, "reads at Apple's next offset, not offset + page size")

        p.replacePlaylistTracks("p.1", intended)
        assertEquals((161..200).map { "$it" }, rec.appended, "only the songs the playlist really lacks")
    }

    @Test fun anEmptyMiddlePageThatSaysThereIsMore_throws_andAppendsNothing() = runTest {
        val rec = Recorder()
        val p = provider(rec) { offset ->
            when (offset) {
                0 -> HttpStatusCode.OK to page(1..100, 100)
                else -> HttpStatusCode.OK to """{"data":[],"next":"/v1/me/library/playlists/p.1/tracks?offset=200"}"""
            }
        }
        assertTrue(runCatching { p.fetchPlaylistTracks("p.1") }.isFailure)
        assertTrue(runCatching { p.replacePlaylistTracks("p.1", intended) }.isFailure)
        assertEquals(emptyList(), rec.appended)
    }

    @Test fun a404OnTheFirstPage_isAnEmptyPlaylist() = runTest {
        val rec = Recorder()
        val p = provider(rec) { HttpStatusCode.NotFound to "{}" }
        assertEquals(emptyList(), p.fetchPlaylistTracks("p.1"))
        p.replacePlaylistTracks("p.1", listOf("1", "2"))
        assertEquals(listOf("1", "2"), rec.appended)
    }

    @Test fun aSinglePageRead_isComplete() = runTest {
        val rec = Recorder()
        val p = provider(rec) { HttpStatusCode.OK to page(1..40, null) }
        assertEquals(40, p.fetchPlaylistTracks("p.1").size)
        p.replacePlaylistTracks("p.1", (1..42).map { "$it" })
        assertEquals(listOf("41", "42"), rec.appended)
    }

    // ── A song Apple lists under another id (#883, desktop parachord#1706) ──

    private val winterSleep = """{"data":[
        {"id":"i.a","type":"library-songs","attributes":{"name":"We're Sleeping","artistName":"Winter Sleep",
          "playParams":{"id":"i.a","kind":"song","isLibrary":true,"catalogId":"1091770108"}}}]}"""

    private val intendedNamed = listOf(
        PushedTrack("1091770000", trackNameKey("Winter Sleep", "We're Sleeping")),
        PushedTrack("2222", trackNameKey("Winter Sleep", "Cold Hands")),
    )

    @Test fun aSongAppleListsUnderAnotherId_isNotAppendedAgain() = runTest {
        val rec = Recorder()
        val p = provider(rec) { HttpStatusCode.OK to winterSleep }
        p.replacePlaylistTracksNamed("p.1", intendedNamed)
        assertEquals(listOf("2222"), rec.appended, "only the different song by the same artist")
    }

    @Test fun aReplace_keepsTheIdAppleAlreadyHas() = runTest {
        val rec = Recorder()
        val p = provider(rec, putStatus = HttpStatusCode.NoContent) { HttpStatusCode.OK to winterSleep }
        p.replacePlaylistTracksNamed("p.1", intendedNamed)
        assertEquals(listOf("1091770108", "2222"), rec.put)
        assertEquals(emptyList(), rec.appended)
    }
}
