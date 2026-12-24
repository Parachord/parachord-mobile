package com.parachord.shared.sync

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.AppleMusicLibraryClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.model.SyncSource
import com.parachord.shared.model.Track
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rules for sending the Collection's own saves to a service (#1036, desktop `collection-push.js`). */
class CollectionPushTest {

    private fun track(id: String, spotifyId: String? = "sp-$id", loved: Boolean = true) =
        Track(id = id, title = "T $id", artist = "A", spotifyId = spotifyId, inCollection = loved)

    private fun source(itemId: String, providerId: String, externalId: String? = null) =
        SyncSource(itemId = itemId, itemType = "track", providerId = providerId, externalId = externalId)

    private val nativeId: (Track) -> String? = { it.spotifyId }

    @Test
    fun `a song saved here and not yet on the service is sent`() {
        val plan = CollectionPush.trackPushPlan(
            listOf(track("a")), mapOf("a" to listOf(source("a", CollectionPush.MANUAL))), "spotify", nativeId,
        )
        assertEquals(listOf("sp-a"), plan.map { it.second })
    }

    @Test
    fun `a song already marked for the service is not sent again`() {
        val plan = CollectionPush.trackPushPlan(
            listOf(track("a")),
            mapOf("a" to listOf(source("a", CollectionPush.MANUAL), source("a", "spotify", "sp-a"))),
            "spotify", nativeId,
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `a song with no id for the service is not sent`() {
        val plan = CollectionPush.trackPushPlan(
            listOf(track("a", spotifyId = null)), mapOf("a" to listOf(source("a", CollectionPush.MANUAL))), "spotify", nativeId,
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `a song a sync brought in is not sent`() {
        val plan = CollectionPush.trackPushPlan(
            listOf(track("a")), mapOf("a" to listOf(source("a", "applemusic", "i.1"))), "spotify", nativeId,
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `a song no longer in the collection is not sent`() {
        val plan = CollectionPush.trackPushPlan(
            listOf(track("a", loved = false)), mapOf("a" to listOf(source("a", CollectionPush.MANUAL))), "spotify", nativeId,
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `earlier saves are the loved songs with no sync record`() {
        val rows = listOf(track("a"), track("b"), track("c", loved = false))
        val marked = CollectionPush.earlierSaves(rows, itemsWithSources = setOf("b"))
        assertEquals(listOf("a"), marked.map { it.id })
    }

    @Test
    fun `a kind goes to a service only with both switches on`() {
        val on = SyncSettings(syncTracks = true)
        assertTrue(CollectionPush.kindOn("tracks", on, setOf("tracks")))
        assertFalse(CollectionPush.kindOn("tracks", on, setOf("albums")))
        assertFalse(CollectionPush.kindOn("tracks", SyncSettings(syncTracks = false), setOf("tracks")))
        assertTrue(CollectionPush.kindOn("artists", SyncSettings(syncArtists = true), setOf("artists")))
    }

    private fun appleMusic(status: HttpStatusCode): AppleMusicSyncProvider {
        val engine = MockEngine { respond("", status, headersOf("Content-Type", "application/json")) }
        val http = HttpClient(engine)
        val tokens = object : AuthTokenProvider {
            override suspend fun tokenFor(realm: AuthRealm): AuthCredential? = AuthCredential.BearerWithMUT("dev", "mut")
            override suspend fun invalidate(realm: AuthRealm) {}
        }
        return AppleMusicSyncProvider(AppleMusicLibraryClient(http, tokens), AppleMusicClient(http))
    }

    @Test
    fun `an Apple Music save the service refuses is a failure`() = runTest {
        assertFailsWith<IllegalStateException> { appleMusic(HttpStatusCode.Forbidden).saveTracks(listOf("1")) }
        assertFailsWith<IllegalStateException> { appleMusic(HttpStatusCode.ServiceUnavailable).saveAlbums(listOf("1")) }
    }

    @Test
    fun `an Apple Music save the service accepts returns`() = runTest {
        appleMusic(HttpStatusCode.Accepted).saveTracks(listOf("1"))
    }
}
