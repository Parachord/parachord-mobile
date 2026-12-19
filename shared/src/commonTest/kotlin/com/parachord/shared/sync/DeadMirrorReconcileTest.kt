package com.parachord.shared.sync

import com.parachord.shared.model.Playlist
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Spec for the probe-gated dead-mirror reconcile. The load-bearing property is
 * [DeadMirrorReconcile.confirmedGone] — a partial fetch or an outage must
 * produce ZERO confirmed removals.
 */
class DeadMirrorReconcileTest {

    @Test
    fun suspectedGone_returns_only_tracked_ids_absent_from_remote() {
        val result = DeadMirrorReconcile.suspectedGone(
            localExternalIds = setOf("a", "b", "c"),
            bulkRemoteIds = setOf("b"),
        )
        assertEquals(setOf("a", "c"), result)
    }

    @Test
    fun answeredGone_only_includes_ids_the_service_answered_404_for() {
        // a 404s; b exists; c couldn't be checked; d never was
        val result = DeadMirrorReconcile.answeredGone(
            suspected = setOf("a", "b", "c", "d"),
            probe = mapOf("a" to RemotePresence.Gone, "b" to RemotePresence.Exists, "c" to RemotePresence.Unknown),
        )
        assertEquals(setOf("a"), result)
    }

    @Test
    fun confirmedGone_needs_the_control_to_clearly_exist() {
        val gone = setOf("a", "b")
        assertEquals(gone, DeadMirrorReconcile.confirmedGone(gone, RemotePresence.Exists))
        for (control in listOf(RemotePresence.Gone, RemotePresence.Unknown, null)) {
            assertEquals(emptySet(), DeadMirrorReconcile.confirmedGone(gone, control), "control: $control")
        }
    }

    @Test
    fun controlFor_prefers_a_playlist_the_user_owns() {
        // Spotify lists its own playlists but answers 404 for them.
        fun listed(id: String, owned: Boolean) = SyncedPlaylist(
            entity = Playlist(id = "spotify-$id", name = id), spotifyId = id, snapshotId = null, trackCount = 1, isOwned = owned,
        )
        assertEquals("mine", DeadMirrorReconcile.controlFor(listOf(listed("discover-weekly", false), listed("mine", true))))
        assertEquals("followed", DeadMirrorReconcile.controlFor(listOf(listed("followed", false))))
        assertEquals(null, DeadMirrorReconcile.controlFor(emptyList()))
    }

    @Test
    fun presence_is_unknown_for_anything_but_a_2xx_or_a_404() {
        assertEquals(RemotePresence.Exists, RemotePresence.fromStatus(200))
        assertEquals(RemotePresence.Gone, RemotePresence.fromStatus(404))
        for (status in listOf(304, 401, 403, 410, 429, 500, 503)) {
            assertEquals(RemotePresence.Unknown, RemotePresence.fromStatus(status), "$status")
        }
    }

    @Test
    fun overrideAfterDetach_drops_dead_provider_keeps_other_live_mirrors() {
        val result = DeadMirrorReconcile.overrideAfterDetach(
            effectiveChannels = setOf("spotify", "applemusic", "listenbrainz"),
            deadProvider = "spotify",
        )
        assertEquals(setOf("applemusic", "listenbrainz"), result)
    }

    @Test
    fun overrideAfterDetach_is_empty_when_dead_was_the_only_channel() {
        val result = DeadMirrorReconcile.overrideAfterDetach(
            effectiveChannels = setOf("spotify"),
            deadProvider = "spotify",
        )
        assertEquals(emptySet(), result)
    }
}
