package com.parachord.shared.playlist

import com.parachord.shared.deeplink.PlaylistFetchException
import com.parachord.shared.deeplink.fetchPublicPlaylistText
import com.parachord.shared.model.Playlist
import com.parachord.shared.plugin.pluginPlaylistLookupAnswer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A kept-updated playlist whose source is gone for good becomes a snapshot
 * (#872, desktop's `gone-source-snapshot.test.js`): it keeps its tracks and
 * the person is told once. Any other failure keeps it kept updated.
 */
class GoneSourceSnapshotTest {

    // ── desktop's vectors ──

    @Test fun `gone only when the service says so`() {
        assertTrue(isSourceGone(PlaylistSourceGoneException("ListenBrainz")))
        assertTrue(isSourceGone(PlaylistFetchException("HTTP 410", status = 410)))
        assertFalse(isSourceGone(IllegalStateException("Failed to fetch the ListenBrainz playlist: 500")))
        assertFalse(isSourceGone(PlaylistLookupFailedException("Subsonic")))
        assertFalse(isSourceGone(PlaylistFetchException("HTTP 500", status = 500)))
        assertFalse(isSourceGone(null))
    }

    @Test fun `a hosted document is gone on 404 or 410 and never on anything else`() {
        assertTrue(hostedStatusIsGone(404))
        assertTrue(hostedStatusIsGone(410))
        for (s in listOf(0, 401, 403, 429, 500, 503)) assertFalse(hostedStatusIsGone(s))
        assertFalse(hostedStatusIsGone(null))
    }

    @Test fun `what the notice says`() {
        assertEquals(
            "“Daily Jams” is no longer on ListenBrainz, so it’s now a snapshot. Its tracks are kept.",
            goneSnapshotMessage("Daily Jams", "ListenBrainz"),
        )
        assertEquals(
            "“Mix” is no longer on Subsonic, so it’s now a snapshot. Its tracks are kept.",
            goneSnapshotMessage("Mix", "Subsonic"),
        )
        assertEquals(
            "“Mix” is no longer at its link, so it’s now a snapshot. Its tracks are kept.",
            goneSnapshotMessage("Mix", null),
        )
    }

    // ── the plug-in host's lookup answer ──

    @Test fun `a lookup answer that is not-found throws gone and any other error is null`() {
        assertFailsWith<PlaylistSourceGoneException> {
            pluginPlaylistLookupAnswer("error:reason:not-found:Playlist not found")
        }
        assertNull(pluginPlaylistLookupAnswer("error:reason:plan-ineligible:nope"))
        assertNull(pluginPlaylistLookupAnswer("error:Failed to fetch: 500"))
        assertNull(pluginPlaylistLookupAnswer("null"))
        assertNull(pluginPlaylistLookupAnswer(null))
        assertNull(pluginPlaylistLookupAnswer("pending"))
        assertEquals("{\"playlist\":{}}", pluginPlaylistLookupAnswer("{\"playlist\":{}}"))
    }

    @Test fun `a hosted fetch says which status it got`() = runTest {
        val c = HttpClient(MockEngine { respond("", HttpStatusCode.Gone) })
        val e = assertFailsWith<PlaylistFetchException> { fetchPublicPlaylistText(c, "https://example.com/p.xspf", 1024) }
        assertEquals(410, e.status)
    }

    // ── the updater ──

    private class Fixture(vararg initial: Playlist) {
        val playlists = initial.associateBy { it.id }.toMutableMap()
        val notices = mutableListOf<String>()
        val replaced = mutableListOf<String>()
        var serviceError: Exception? = null
        var hostedError: Exception? = null
        val updater = PlaylistLinkUpdater(
            findPlaylist = { playlists[it] },
            linkPlaylists = { playlists.values.filter { it.sourceUrl != null } },
            saveAutoUpdate = { id, auto -> playlists[id] = playlists.getValue(id).copy(autoUpdate = auto) },
            refreshServiceLink = { p -> serviceError?.let { throw it }; replaced += p.id; true },
            checkHostedXspf = { p -> hostedError?.let { throw it }; replaced += p.id; true },
            lastCheckedAt = { null },
            setLastCheckedAt = { _, _ -> },
            now = { SERVICE_LINK_REFRESH_MS },
            notify = { notices += it },
        )
    }

    private val service = Playlist(
        id = "subsonic-import-link-abc", name = "Mix", sourceUrl = "subsonic:playlist:7",
        autoUpdate = true, createdAt = 0, trackCount = 12,
    )
    private val hosted = Playlist(
        id = "hosted-xspf-1", name = "Feed", sourceUrl = "https://example.com/a.xspf",
        autoUpdate = true, createdAt = 0, trackCount = 5,
    )

    @Test fun `a service link whose lookup says gone becomes a snapshot and keeps its tracks and notifies once`() = runTest {
        val f = Fixture(service)
        f.serviceError = PlaylistSourceGoneException("Subsonic")
        assertEquals(1, f.updater.refreshDueServiceLinks())
        val after = f.playlists.getValue(service.id)
        assertEquals(false, after.autoUpdate)
        assertEquals(12, after.trackCount)
        assertTrue(f.replaced.isEmpty())
        assertEquals(listOf("“Mix” is no longer on Subsonic, so it’s now a snapshot. Its tracks are kept."), f.notices)
        // A snapshot is never checked again, so it's told once.
        assertEquals(0, f.updater.refreshDueServiceLinks())
        assertEquals(1, f.notices.size)
    }

    @Test fun `any other failure leaves it kept updated`() = runTest {
        val f = Fixture(service)
        f.serviceError = PlaylistLookupFailedException("Subsonic")
        f.updater.refreshDueServiceLinks()
        assertEquals(true, f.playlists.getValue(service.id).autoUpdate)
        assertTrue(f.notices.isEmpty())
        f.serviceError = PlaylistFetchException("HTTP 500", status = 500)
        f.updater.refreshDueServiceLinks()
        assertEquals(true, f.playlists.getValue(service.id).autoUpdate)
        assertTrue(f.notices.isEmpty())
    }

    @Test fun `a gone service link with no name says its service from its id`() = runTest {
        val f = Fixture(service.copy(id = "spotify-import-link-abc"))
        f.serviceError = PlaylistSourceGoneException(null)
        f.updater.refreshDueServiceLinks()
        assertEquals(listOf("“Mix” is no longer on Spotify, so it’s now a snapshot. Its tracks are kept."), f.notices)
    }

    @Test fun `a hosted XSPF answering 410 becomes a snapshot`() = runTest {
        val f = Fixture(hosted)
        f.hostedError = PlaylistFetchException("HTTP 410", status = 410)
        val message = f.updater.perform(hosted.id, PlaylistLinkAction.CHECK_NOW)
        assertEquals("“Feed” is no longer at its link, so it’s now a snapshot. Its tracks are kept.", message)
        assertEquals(false, f.playlists.getValue(hosted.id).autoUpdate)
        // Check now says it itself: no second notice.
        assertTrue(f.notices.isEmpty())
    }

    @Test fun `the hosted poller's gone rule marks the playlist through the updater`() = runTest {
        val f = Fixture(hosted)
        f.updater.markGone(hosted, serviceName = null)
        assertEquals(false, f.playlists.getValue(hosted.id).autoUpdate)
        assertEquals(listOf("“Feed” is no longer at its link, so it’s now a snapshot. Its tracks are kept."), f.notices)
        // Already a snapshot: nothing more.
        f.updater.markGone(f.playlists.getValue(hosted.id), serviceName = null)
        assertEquals(1, f.notices.size)
    }

    @Test fun `Check now on a gone service link returns the gone message`() = runTest {
        val f = Fixture(service)
        f.serviceError = PlaylistSourceGoneException("Subsonic")
        assertEquals(
            "“Mix” is no longer on Subsonic, so it’s now a snapshot. Its tracks are kept.",
            f.updater.perform(service.id, PlaylistLinkAction.CHECK_NOW),
        )
        assertEquals(false, f.playlists.getValue(service.id).autoUpdate)
        assertTrue(f.notices.isEmpty())
    }

    @Test fun `Check now that fails otherwise says it couldn't check`() = runTest {
        val f = Fixture(service)
        f.serviceError = IllegalStateException("offline")
        assertEquals(PlaylistUpdateCopy.checkFailed("Mix"), f.updater.perform(service.id, PlaylistLinkAction.CHECK_NOW))
        assertEquals(true, f.playlists.getValue(service.id).autoUpdate)
    }

    @Test fun `a gone playlist names its plug-in for a play link's message`() = runTest {
        val gone = assertFailsWith<PlaylistSourceGoneException> {
            com.parachord.shared.plugin.lookupPlaylistNamingGone("subsonic:playlist:7", { "Subsonic" }) {
                pluginPlaylistLookupAnswer("error:reason:not-found:gone")
            }
        }
        assertEquals("Subsonic", gone.serviceName)
        assertEquals("That playlist is no longer on Subsonic.", gone.message)
        // No plug-in claims it (or the name can't be read): the link sentence.
        val unnamed = assertFailsWith<PlaylistSourceGoneException> {
            com.parachord.shared.plugin.lookupPlaylistNamingGone("x", { error("not ready") }) {
                throw PlaylistSourceGoneException(null)
            }
        }
        assertEquals("That playlist is no longer at its link.", unnamed.message)
        // An answer passes through untouched.
        assertEquals("{}", com.parachord.shared.plugin.lookupPlaylistNamingGone("x", { "Subsonic" }) { "{}" })
    }
}
