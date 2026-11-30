package com.parachord.shared.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #894: what deleting a playlist keeps from coming back. The target cases are
 * desktop's `stopSyncingTargets` vectors (tests/renderer/playlist-mirrors.test.js,
 * parachord#1721), in mobile's shapes.
 */
class PlaylistSuppressionTest {
    private fun ref(p: String, id: String) = RemotePlaylistRef(p, id)

    @Test
    fun `the source then every link and sync row — each once and in order`() {
        val targets = PlaylistSuppression.stopSyncingTargets(
            source = ref("spotify", "s1"),
            implied = ref("spotify", "s1"),
            links = listOf(ref("listenbrainz", "lb-1"), ref("applemusic", "am-1"), ref("tidal", "td-1")),
            syncSources = listOf(ref("listenbrainz", "lb-1")),
        )
        assertEquals(
            listOf(ref("spotify", "s1"), ref("listenbrainz", "lb-1"), ref("applemusic", "am-1"), ref("tidal", "td-1")),
            targets,
        )
    }

    @Test
    fun `the remote the id names is kept away even with no source row`() {
        val targets = PlaylistSuppression.stopSyncingTargets(
            source = null,
            implied = ref("applemusic", "p.9"),
            links = listOf(ref("spotify", "s2")),
        )
        assertEquals(listOf(ref("applemusic", "p.9"), ref("spotify", "s2")), targets)
    }

    @Test
    fun `a playlist made here with no links has nothing to keep away`() {
        assertEquals(emptyList(), PlaylistSuppression.stopSyncingTargets(null, null, emptyList()))
        assertEquals(emptyList(), PlaylistSuppression.stopSyncingTargets(ref("spotify", " "), null, emptyList()))
    }

    @Test
    fun `suppressing adds under each provider — lifting takes only that id`() {
        val start = mapOf("spotify" to setOf("old"))
        val after = PlaylistSuppression.suppress(start, listOf(ref("spotify", "s1"), ref("listenbrainz", "lb-1")))
        assertEquals(mapOf("spotify" to setOf("old", "s1"), "listenbrainz" to setOf("lb-1")), after)
        assertTrue(PlaylistSuppression.isSuppressed(after, "spotify", "s1"))
        assertFalse(PlaylistSuppression.isSuppressed(after, "applemusic", "s1"))

        val lifted = PlaylistSuppression.lift(after, "spotify", listOf("s1"))
        assertEquals(mapOf("spotify" to setOf("old"), "listenbrainz" to setOf("lb-1")), lifted)
        assertEquals(mapOf("spotify" to setOf("old")), PlaylistSuppression.lift(lifted, "listenbrainz", listOf("lb-1")))
        assertTrue(PlaylistSuppression.lift(lifted, "spotify", listOf("not-there")) === lifted)
    }

    @Test
    fun `the allowlist loses a deleted id only while another stays`() {
        assertEquals(setOf("a", "c"), PlaylistSuppression.allowlistAfterDelete(setOf("a", "b", "c"), listOf("b")))
        // Empty means "import all" on mobile: the last id stays and the suppression keeps it out.
        assertEquals(setOf("b"), PlaylistSuppression.allowlistAfterDelete(setOf("b"), listOf("b")))
        assertEquals(setOf("c"), PlaylistSuppression.allowlistAfterDelete(setOf("b", "c"), listOf("b", "c")))
        assertEquals(emptySet(), PlaylistSuppression.allowlistAfterDelete(emptySet(), listOf("b")))
    }

    @Test
    fun `a picker shows suppressed ids unticked`() {
        val suppressed = mapOf("spotify" to setOf("s1"))
        assertEquals(setOf("s2"), PlaylistSuppression.untickSuppressed(setOf("s1", "s2"), suppressed, "spotify"))
        assertEquals(setOf("s1"), PlaylistSuppression.untickSuppressed(setOf("s1"), suppressed, "applemusic"))
    }

    @Test
    fun `stored in desktop's shape — unreadable is empty`() {
        val map = mapOf("spotify" to setOf("s1", "s2"), "listenbrainz" to setOf("lb-1"))
        assertEquals(map, PlaylistSuppression.decode(PlaylistSuppression.encode(map)))
        assertEquals(mapOf("applemusic" to setOf("p.1")), PlaylistSuppression.decode("""{"applemusic":["p.1"],"spotify":[]}"""))
        assertEquals(emptyMap(), PlaylistSuppression.decode(null))
        assertEquals(emptyMap(), PlaylistSuppression.decode("not json"))
    }
}
