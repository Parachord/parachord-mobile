package com.parachord.shared.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaylistSyncBadgesTest {
    @Test
    fun `services follow the fixed order — then others by id`() {
        val ids = PlaylistSyncBadges.sorted(listOf("tidal", "listenbrainz", "spotify", "applemusic", "spotify"))
        assertEquals(listOf("spotify", "applemusic", "listenbrainz", "tidal"), ids)
    }

    @Test
    fun `page links exist for the three services only`() {
        assertEquals("https://open.spotify.com/playlist/abc", PlaylistSyncBadges.pageUrl("spotify", "abc"))
        assertEquals("https://listenbrainz.org/playlist/abc/", PlaylistSyncBadges.pageUrl("listenbrainz", "abc"))
        assertEquals("https://music.apple.com/library/playlist/abc", PlaylistSyncBadges.pageUrl("applemusic", "abc"))
        assertNull(PlaylistSyncBadges.pageUrl("tidal", "abc"))
    }
}
