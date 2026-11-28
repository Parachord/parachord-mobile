package com.parachord.shared.playlist

import com.parachord.shared.model.Playlist
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Desktop's `playlist-update-mode.test.js` vectors (#689, parachord#1422), plus the shared updater. */
class PlaylistUpdateModeTest {
    private fun xspf(autoUpdate: Boolean? = null, createdAt: Long = 100) =
        Playlist(id = "hosted-xspf-1", name = "Feed", sourceUrl = "https://example.com/a.xspf", autoUpdate = autoUpdate, createdAt = createdAt)
    private fun service(autoUpdate: Boolean? = null, createdAt: Long = 100) =
        Playlist(id = "spotify-import-link-abc", name = "Mix", sourceUrl = "https://open.spotify.com/playlist/x", autoUpdate = autoUpdate, createdAt = createdAt)

    @Test fun `a playlist not imported from a link has no mode`() {
        assertNull(playlistUpdateMode(Playlist(id = "local-1", name = "Mine")))
        // A service import from before links were stored can't be updated.
        assertNull(playlistUpdateMode(Playlist(id = "spotify-import-link-abc", name = "Old")))
    }

    @Test fun `the choice on the record wins`() {
        assertEquals(PlaylistUpdateMode.SNAPSHOT, playlistUpdateMode(xspf(autoUpdate = false)))
        assertEquals(PlaylistUpdateMode.AUTO, playlistUpdateMode(service(autoUpdate = true)))
    }

    @Test fun `imports from before the choice keep what they did`() {
        assertEquals(PlaylistUpdateMode.AUTO, playlistUpdateMode(xspf()))
        assertEquals(PlaylistUpdateMode.SNAPSHOT, playlistUpdateMode(service()))
    }

    @Test fun `only a kept-updated XSPF is hosted and polled`() {
        assertTrue(isHostedXspf(xspf()))
        assertFalse(isHostedXspf(xspf(autoUpdate = false)))
        assertFalse(isHostedXspf(service(autoUpdate = true)))
    }

    @Test fun `a kept-updated service link is due an hour after its last check`() {
        val now = 100 + SERVICE_LINK_REFRESH_MS
        assertTrue(serviceLinkRefreshDue(service(autoUpdate = true), lastCheckedAt = 100, now = now))
        assertFalse(serviceLinkRefreshDue(service(autoUpdate = true), lastCheckedAt = 101, now = now))
        // With no check yet, the import time counts.
        assertTrue(serviceLinkRefreshDue(service(autoUpdate = true), lastCheckedAt = null, now = now))
        assertFalse(serviceLinkRefreshDue(service(), lastCheckedAt = 0, now = now))
        assertFalse(serviceLinkRefreshDue(xspf(), lastCheckedAt = 0, now = now))
    }

    @Test fun `the choices read as desktop's`() {
        assertEquals(
            "Checks the link every 5 minutes. Changes there replace this copy, including edits you make here.",
            PlaylistUpdateCopy.options(null).first().hint,
        )
        assertEquals(PlaylistUpdateCopy.SNAPSHOT_HINT, PlaylistUpdateCopy.options("Spotify")[1].hint)
    }

    @Test fun `the page offers check and stop when kept updated — keep updated for a snapshot`() {
        val auto = playlistLinkPage(service(autoUpdate = true))!!
        assertEquals(listOf(PlaylistLinkAction.CHECK_NOW, PlaylistLinkAction.STOP_UPDATING), auto.actions)
        assertEquals("Kept updated from Spotify, checked every hour.", auto.line)
        assertEquals(listOf(PlaylistLinkAction.KEEP_UPDATED), playlistLinkPage(xspf(autoUpdate = false))!!.actions)
        assertNull(playlistLinkPage(Playlist(id = "local-1", name = "Mine")))
    }

    @Test fun `a raw error never reaches the person`() {
        assertEquals(PlaylistUpdateCopy.IMPORT_FAILED, PlaylistUpdateCopy.importFailed(IllegalStateException("HTTP 500 at https://x")))
        assertEquals(
            "Couldn’t load that playlist from Amazon Music. Try again.",
            PlaylistUpdateCopy.importFailed(PlaylistLookupFailedException("Amazon Music")),
        )
    }

    private class Fixture(vararg initial: Playlist) {
        val playlists = initial.associateBy { it.id }.toMutableMap()
        val checkedAt = mutableMapOf<String, Long>()
        val serviceChecks = mutableListOf<String>()
        val hostedChecks = mutableListOf<String>()
        var failService = false
        var now = 0L
        val updater = PlaylistLinkUpdater(
            findPlaylist = { playlists[it] },
            linkPlaylists = { playlists.values.filter { it.sourceUrl != null } },
            saveAutoUpdate = { id, auto -> playlists[id] = playlists.getValue(id).copy(autoUpdate = auto) },
            refreshServiceLink = { p ->
                serviceChecks += p.id
                if (failService) error("offline")
                true
            },
            checkHostedXspf = { p -> hostedChecks += p.id; false },
            lastCheckedAt = { checkedAt[it] },
            setLastCheckedAt = { id, at -> checkedAt[id] = at },
            now = { now },
        )
    }

    @Test fun `the hourly run checks only kept-updated service links that are due — and a failure waits an hour too`() = runTest {
        val f = Fixture(service(autoUpdate = true, createdAt = 0), service(createdAt = 0).copy(id = "spotify-import-link-snap"), xspf(createdAt = 0))
        f.now = SERVICE_LINK_REFRESH_MS
        f.failService = true
        assertEquals(1, f.updater.refreshDueServiceLinks())
        assertEquals(listOf("spotify-import-link-abc"), f.serviceChecks)
        assertTrue(f.hostedChecks.isEmpty())
        f.now += 1
        assertEquals(0, f.updater.refreshDueServiceLinks())
    }

    @Test fun `the page's buttons switch the mode and say how it went`() = runTest {
        val f = Fixture(service(autoUpdate = true))
        assertEquals("“Mix” is now a snapshot", f.updater.perform("spotify-import-link-abc", PlaylistLinkAction.STOP_UPDATING))
        assertEquals(false, f.playlists.getValue("spotify-import-link-abc").autoUpdate)
        assertEquals("Updated “Mix”", f.updater.perform("spotify-import-link-abc", PlaylistLinkAction.KEEP_UPDATED))
        assertEquals(true, f.playlists.getValue("spotify-import-link-abc").autoUpdate)
        assertEquals(listOf("spotify-import-link-abc"), f.serviceChecks)
        f.failService = true
        assertEquals("Couldn’t check “Mix”. Try again.", f.updater.perform("spotify-import-link-abc", PlaylistLinkAction.CHECK_NOW))
    }
}
