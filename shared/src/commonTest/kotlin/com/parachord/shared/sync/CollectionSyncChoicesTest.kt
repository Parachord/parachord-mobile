package com.parachord.shared.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CollectionSyncChoicesTest {
    @Test
    fun `lists only connected services in the picker's order`() {
        val rows = collectionSyncChoices(setOf("listenbrainz", "spotify"), emptySet())
        assertEquals(listOf("spotify", "listenbrainz"), rows.map { it.providerId })
        assertEquals(listOf("Spotify", "ListenBrainz"), rows.map { it.name })
    }

    @Test
    fun `marks the services that sync`() {
        val rows = collectionSyncChoices(setOf("spotify", "applemusic"), setOf("applemusic"))
        assertEquals(listOf(false, true), rows.map { it.syncing })
        assertEquals(listOf("Not syncing", "Syncing"), rows.map { it.hint })
    }

    @Test
    fun `nothing connected gives no rows`() {
        assertTrue(collectionSyncChoices(emptySet(), setOf("spotify")).isEmpty())
    }

    @Test
    fun `ignores ids that aren't sync services`() {
        assertTrue(collectionSyncChoices(setOf("soundcloud"), emptySet()).isEmpty())
    }
}
