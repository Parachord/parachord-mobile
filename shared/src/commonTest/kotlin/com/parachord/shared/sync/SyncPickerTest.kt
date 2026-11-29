package com.parachord.shared.sync

import com.parachord.shared.model.Playlist
import com.parachord.shared.playlist.PlaylistSort
import com.parachord.shared.playlist.PlaylistSorting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sync picker's rows and the Sync screen's status text (#591). */
class SyncPickerTest {
    private fun row(
        id: String, name: String, mirror: Boolean = false, created: Long = 0, updated: Long = 0, modified: Long = 0,
        tracksChanged: Long? = null,
    ) = ProviderChannelPlaylist(id, name, 1, null, created, updated, modified, mirror, null, enabled = true, tracksChangedAt = tracksChanged)

    private fun remote(id: String, name: String) =
        SyncedPlaylist(entity = Playlist(id = "spotify-$id", name = name), spotifyId = id, snapshotId = null, trackCount = 3, isOwned = true)

    @Test fun `remote playlists already shown are left out`() {
        val local = listOf(row("spotify-a", "Mine"), row("local-1", "Road Trip", mirror = true))
        val out = SyncPickerRows.merge(
            providerId = "spotify",
            local = local,
            linkedExternalIds = setOf("b"),
            localNames = listOf("Mine", " road TRIP "),
            remote = listOf(remote("a", "Mine"), remote("b", "Copy"), remote("c", "Road Trip"), remote("d", "New one")),
            checked = emptySet(),
        )
        assertEquals(listOf("spotify-a", "local-1", "spotify-d"), out.map { it.localId })
        assertTrue(out.last().notImported)
        assertFalse(out.last().enabled)
    }

    @Test fun `a not-imported row the user checked stays checked`() {
        val out = SyncPickerRows.merge("spotify", emptyList(), emptySet(), emptyList(), listOf(remote("d", "New")), setOf("spotify-d"))
        assertTrue(out.single().enabled)
    }

    @Test fun `only Spotify and Apple Music import playlists`() {
        assertTrue(SyncPickerRows.isPullProvider("spotify"))
        assertTrue(SyncPickerRows.isPullProvider("applemusic"))
        assertFalse(SyncPickerRows.isPullProvider("listenbrainz"))
    }

    @Test fun `recently modified falls back to the created date — not the row's last write`() {
        val rows = listOf(
            row("a", "A", created = 30, updated = 50),
            row("b", "B", created = 20, updated = 10, modified = 90),
            row("c", "C", created = 10, updated = 60),
        )
        assertEquals(listOf("a", "b", "c"), PlaylistSorting.channelRows(rows, PlaylistSort.MODIFIED).map { it.localId })
    }

    @Test fun `recently modified goes by when the tracks last changed`() {
        // b's lastModified moved with a sync pull that changed no track; a's tracks changed later.
        val rows = listOf(
            row("a", "A", modified = 100, tracksChanged = 300),
            row("b", "B", modified = 900, tracksChanged = 200),
            row("c", "C", created = 250, modified = 950),
        )
        assertEquals(listOf("a", "c", "b"), PlaylistSorting.channelRows(rows, PlaylistSort.MODIFIED).map { it.localId })
    }

    @Test fun `the playlists list sorts recently modified by tracks changed`() {
        val list = listOf(
            Playlist(id = "x", name = "X", lastModified = 900, tracksChangedAt = 100),
            Playlist(id = "y", name = "Y", lastModified = 500),
            Playlist(id = "z", name = "Z", createdAt = 50),
        )
        assertEquals(listOf("x", "z", "y"), PlaylistSorting.playlists(list, PlaylistSort.MODIFIED, "").map { it.id })
    }

    @Test fun `a sync that changed no tracks never moves a playlist up`() {
        // A Spotify pull stamps lastModified and updatedAt on every playlist it
        // touches; one never stamped with tracksChangedAt sorts by its created date.
        val sync = 1_000_000L
        val list = listOf(
            Playlist(id = "edited", name = "Edited", createdAt = 10, tracksChangedAt = 500, lastModified = sync, updatedAt = sync),
            Playlist(id = "pulled", name = "Pulled", createdAt = 300, lastModified = sync, updatedAt = sync),
            Playlist(id = "old", name = "Old", createdAt = 200),
        )
        assertEquals(listOf("edited", "pulled", "old"), PlaylistSorting.playlists(list, PlaylistSort.MODIFIED, "").map { it.id })
    }

    // Desktop's vectors (tests/renderer/playlists-sort.test.js). Mobile has no
    // addedAt, so the "added-only" row is left out.
    @Test fun `desktop - by tracksChangedAt — not a lastModified a source save moved`() {
        val list = listOf(
            Playlist(id = "untouched-but-resolved", name = "U", tracksChangedAt = 100, lastModified = 9_000),
            Playlist(id = "edited", name = "E", tracksChangedAt = 5_000, lastModified = 5_000),
        )
        assertEquals(listOf("edited", "untouched-but-resolved"), PlaylistSorting.playlists(list, PlaylistSort.MODIFIED, "").map { it.id })
    }

    @Test fun `desktop - a playlist never stamped falls back to when it was created — never lastModified`() {
        val list = listOf(
            Playlist(id = "created", name = "C", createdAt = 250, lastModified = 9_000),
            Playlist(id = "modified-only", name = "M", lastModified = 9_000),
            Playlist(id = "stamped", name = "S", tracksChangedAt = 400),
        )
        assertEquals(listOf("stamped", "created", "modified-only"), PlaylistSorting.playlists(list, PlaylistSort.MODIFIED, "").map { it.id })
    }

    @Test fun `desktop - one rule — shared with Home`() {
        val p = Playlist(id = "p", name = "P", createdAt = 5, lastModified = 9)
        assertEquals(5L, PlaylistSorting.modifiedTime(p.tracksChangedAt, p.createdAt))
        assertEquals(PlaylistSorting.modifiedTime(p.tracksChangedAt, p.createdAt), com.parachord.shared.home.playlistFreshness(p))
    }

    @Test fun `modified time is tracks changed else created`() {
        assertEquals(7L, PlaylistSorting.modifiedTime(7, 1))
        assertEquals(1L, PlaylistSorting.modifiedTime(null, 1))
        assertEquals(1L, PlaylistSorting.modifiedTime(0, 1))
        assertEquals(0L, PlaylistSorting.modifiedTime(null, 0))
    }

    @Test fun `the playlists list filters by name and sorts`() {
        val list = listOf(Playlist(id = "1", name = "beta", createdAt = 2), Playlist(id = "2", name = "Alpha", createdAt = 1), Playlist(id = "3", name = "Gamma", createdAt = 3))
        assertEquals(listOf("Alpha", "beta", "Gamma"), PlaylistSorting.playlists(list, PlaylistSort.ALPHA_ASC, "").map { it.name })
        assertEquals(listOf("Gamma", "beta", "Alpha"), PlaylistSorting.playlists(list, PlaylistSort.RECENT, " ").map { it.name })
        assertEquals(listOf("Alpha", "Gamma"), PlaylistSorting.playlists(list, PlaylistSort.CREATED, "a").filter { it.name != "beta" }.map { it.name })
        assertEquals(PlaylistSort.RECENT, PlaylistSort.fromName("nope"))
    }

    @Test fun `status text`() {
        assertEquals("Liked Songs · Playlists", SyncStatusText.axesSummary(setOf("playlists", "tracks")))
        assertEquals("", SyncStatusText.axesSummary(emptySet()))
        val now = 10_000_000_000L
        assertEquals("Never", SyncStatusText.lastSynced(0, now))
        assertEquals("Just now", SyncStatusText.lastSynced(now - 59_000, now))
        assertEquals("5 minutes ago", SyncStatusText.lastSynced(now - 5 * 60_000, now))
        assertEquals("3 hours ago", SyncStatusText.lastSynced(now - 3 * 3_600_000L, now))
        assertEquals("2 days ago", SyncStatusText.lastSynced(now - 2 * 86_400_000L, now))
        assertEquals("1 minute ago", SyncStatusText.lastSynced(now - 60_000, now))
        assertEquals("1 hour ago", SyncStatusText.lastSynced(now - 3_600_000L, now))
        assertEquals("1 day ago", SyncStatusText.lastSynced(now - 86_400_000L, now))
    }
}
