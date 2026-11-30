package com.parachord.shared.loves

import com.parachord.shared.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Loves in sync (#861 step 3, desktop's `loveSyncRows`). */
class LoveSyncTest {
    private class P(override val id: String, override val name: String, verb: String = "Love") : LoveProvider {
        override val loves = LoveDescriptor(verb, LoveNeeds.NAME, true)
        override val pageSize = 1
        override suspend fun isSignedIn() = true
        override suspend fun loveTrack(track: Track) = LoveResult.NoMatch
        override suspend fun getLovedPage(cursor: String?, account: String) = LovedPage(emptyList())
        override suspend fun importAccount(): String? = null
        override suspend fun rowState() = LoveRowState(true, true, "", "", "")
    }

    private val signedIn = LoveRowState(true, true, "Sign in to scrobble first", "Add your X username first", "Signed out")
    private val signedOut = signedIn.copy(signedIn = false)

    @Test fun `a signed in row reads its switch and the desktop words`() {
        val row = loveSyncRow(P("lastfm", "Last.fm"), signedIn, pushOn = true)
        assertEquals("Last.fm loves", row.menuLabel)
        assertEquals("Push loves to Last.fm", row.toggleLabel)
        assertEquals(true, row.checked)
        assertNull(row.trailing)
        assertEquals("Loved tracks", row.sheetLabel)
        assertEquals("Love it on Last.fm when you love it here", row.sheetHint)
    }

    @Test fun `signed out it reads off with its label and keeps the saved choice`() {
        val row = loveSyncRow(P("lastfm", "Last.fm"), signedOut, pushOn = true)
        assertEquals(false, row.checked)
        assertEquals(true, row.pushOn)
        assertEquals("Signed out", row.trailing)
        assertEquals("Sign in to scrobble first", row.sheetHint)
    }

    @Test fun `another verb reads in its own words`() {
        val row = loveSyncRow(P("subsonic", "Subsonic", verb = "Star"), signedIn, pushOn = false)
        assertEquals("Subsonic stars", row.menuLabel)
        assertEquals("Starred tracks", row.sheetLabel)
        assertEquals("Star it on Subsonic when you love it here", row.sheetHint)
    }

    @Test fun `library sync services keep their switch in their sync sheet`() {
        val rows = listOf("lastfm", "listenbrainz", "subsonic").map { loveSyncRow(P(it, it), signedIn, false) }
        assertEquals(listOf("lastfm", "subsonic"), loveSyncMenuRows(rows).map { it.id })
        assertEquals("listenbrainz", loveSyncSheetRow(rows, "listenbrainz")?.id)
        assertNull(loveSyncSheetRow(rows, "lastfm"))
        assertNull(loveSyncSheetRow(rows, "spotify"))
    }
}
