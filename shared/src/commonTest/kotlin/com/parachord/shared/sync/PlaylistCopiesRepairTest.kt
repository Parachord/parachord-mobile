package com.parachord.shared.sync

import com.parachord.shared.sync.PlaylistCopies.Remote
import com.parachord.shared.sync.PlaylistCopies.Service
import com.parachord.shared.sync.PlaylistCopies.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #884 step 3: which copy takes over as a playlist's source. Only a marker moves
 * one, except an Apple Music source (which can't carry one) to an owned, unmarked,
 * higher-ranked copy.
 */
class PlaylistCopiesRepairTest {

    private val services = listOf(
        Service("spotify", "Spotify", 1, 300, false, { SpotifySyncProvider.playlistUrlFor(it) }, { SpotifySyncProvider.playlistIdIn(it) }),
        Service("applemusic", "Apple Music", 2, descriptionFixedAtCreate = true),
        Service("listenbrainz", "ListenBrainz", 3, null, false, { ListenBrainzSyncProvider.playlistUrlFor(it) }, { ListenBrainzSyncProvider.playlistIdIn(it) }),
    )
    private val mbid = "1b2c3d4e-0000-4000-8000-000000000001"

    // takeover

    @Test fun `an owned unmarked Spotify copy takes over from an Apple Music source — desktop 1705`() {
        assertEquals(
            Source("spotify", "sp1", owned = true),
            PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
                Remote("spotify", "sp1", true, "Road songs"), services),
        )
    }

    @Test fun `a Spotify copy that carries any marker never takes over`() {
        // Desktop marks the Spotify copy of a playlist made in Apple Music.
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, "Synced by Parachord from Apple Music"), services))
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, "Synced by Parachord from ListenBrainz"), services))
    }

    @Test fun `a playlist you only follow never takes over — even from Apple Music`() {
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", false, null), services))
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", null, null), services))
    }

    @Test fun `a lower-ranked copy never takes over from Apple Music`() {
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("listenbrainz", mbid)),
            Remote("listenbrainz", mbid, true, null), services))
    }

    @Test fun `a followed Apple Music source stays`() {
        // Apple's own playlists (Favorite Songs) read as someone else's.
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = false), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, null), services))
    }

    @Test fun `nothing moves a Spotify or ListenBrainz source but a marker`() {
        // Seen on a Pixel: ListenBrainz playlists moved onto same-named public Spotify playlists.
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", false, null), services))
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, null), services))
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("applemusic", "p.1")),
            Remote("applemusic", "p.1", true, null), services))
        assertNull(PlaylistCopies.takeover(Source("spotify", "sp1", owned = true), listOf(Source("listenbrainz", mbid)),
            Remote("listenbrainz", mbid, false, null), services))
    }

    @Test fun `a source whose marker names one of its mirrors hands over to that mirror`() {
        val marker = "Mix. Synced by Parachord from ListenBrainz · https://listenbrainz.org/playlist/$mbid"
        assertEquals(
            Source("listenbrainz", mbid, owned = null),
            PlaylistCopies.takeover(Source("spotify", "sp1", owned = true), listOf(Source("listenbrainz", mbid)),
                Remote("spotify", "sp1", true, marker), services),
        )
        // A marker naming a service it has no mirror on, or itself, decides nothing.
        assertNull(PlaylistCopies.takeover(Source("spotify", "sp1", owned = true), listOf(Source("applemusic", "p.1")),
            Remote("spotify", "sp1", true, marker), services))
        assertNull(PlaylistCopies.takeover(Source("spotify", "sp1", owned = true), listOf(Source("listenbrainz", mbid)),
            Remote("spotify", "sp1", true, "Synced by Parachord from Spotify"), services))
    }

    @Test fun `a remote that is neither the source nor a linked mirror decides nothing`() {
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "other", true, null), services))
    }
}
