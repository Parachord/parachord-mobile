package com.parachord.shared.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Desktop's album-page release badge (`cards.js`, `.release-badge`). */
class ReleaseBadgeSpecTest {
    @Test
    fun `an EP reads EP and the rest in capitals`() {
        assertEquals("EP", ReleaseBadgeSpec.label("ep"))
        assertEquals("LIVE", ReleaseBadgeSpec.label("live"))
        assertEquals("COMPILATION", ReleaseBadgeSpec.label("Compilation"))
    }

    @Test
    fun `the album page shows no badge for a plain album`() {
        assertFalse(ReleaseBadgeSpec.showsOnAlbumPage("album"))
        assertFalse(ReleaseBadgeSpec.showsOnAlbumPage("Album"))
        assertFalse(ReleaseBadgeSpec.showsOnAlbumPage(null))
        assertFalse(ReleaseBadgeSpec.showsOnAlbumPage(""))
        assertTrue(ReleaseBadgeSpec.showsOnAlbumPage("live"))
        assertTrue(ReleaseBadgeSpec.showsOnAlbumPage("ep"))
    }
}
