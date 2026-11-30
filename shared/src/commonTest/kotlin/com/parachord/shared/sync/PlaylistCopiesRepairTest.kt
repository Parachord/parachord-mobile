package com.parachord.shared.sync

import com.parachord.shared.sync.PlaylistCopies.Remote
import com.parachord.shared.sync.PlaylistCopies.Service
import com.parachord.shared.sync.PlaylistCopies.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #884 step 3: which copy takes over as a playlist's source, and which existing
 * copies are marked (after desktop's copiesToMark, parachord#1711).
 */
class PlaylistCopiesRepairTest {

    private val services = listOf(
        Service("spotify", "Spotify", 1, 300, false, { SpotifySyncProvider.playlistUrlFor(it) }, { SpotifySyncProvider.playlistIdIn(it) }),
        Service("applemusic", "Apple Music", 2, descriptionFixedAtCreate = true),
        Service("listenbrainz", "ListenBrainz", 3, null, false, { ListenBrainzSyncProvider.playlistUrlFor(it) }, { ListenBrainzSyncProvider.playlistIdIn(it) }),
    )
    private val mbid = "1b2c3d4e-0000-4000-8000-000000000001"

    // takeover

    @Test fun `a followed Spotify original linked as a mirror takes over from its Apple Music copy — desktop 1705`() {
        val next = PlaylistCopies.takeover(
            source = Source("applemusic", "p.1", owned = true),
            linked = listOf(Source("spotify", "sp1")),
            remote = Remote("spotify", "sp1", isOwned = false, description = "Road songs"),
            services = services,
        )
        assertEquals(Source("spotify", "sp1", owned = false), next)
    }

    @Test fun `a mirror whose marker names the source never takes over`() {
        assertNull(PlaylistCopies.takeover(
            Source("applemusic", "p.1", owned = true),
            listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, "Synced by Parachord from Apple Music"),
            services,
        ))
    }

    @Test fun `you own both — a higher-ranked mirror takes over from an Apple Music source`() {
        assertEquals(
            Source("spotify", "sp1", owned = true),
            PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("spotify", "sp1")),
                Remote("spotify", "sp1", true, null), services),
        )
        assertNull(PlaylistCopies.takeover(Source("applemusic", "p.1", owned = true), listOf(Source("listenbrainz", mbid)),
            Remote("listenbrainz", mbid, true, null), services))
    }

    @Test fun `rank alone never moves a source off a service that can carry a marker`() {
        // A ListenBrainz playlist you made and mobile copied to Spotify and Apple Music (seen on a Pixel).
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("spotify", "sp1")),
            Remote("spotify", "sp1", true, null), services))
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("applemusic", "p.1")),
            Remote("applemusic", "p.1", true, null), services))
        // Someone else's playlist still moves it.
        assertEquals(Source("spotify", "sp1", owned = false),
            PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = true), listOf(Source("spotify", "sp1")),
                Remote("spotify", "sp1", false, null), services))
    }

    @Test fun `a followed source is never taken over`() {
        assertNull(PlaylistCopies.takeover(Source("listenbrainz", mbid, owned = false), listOf(Source("applemusic", "p.1")),
            Remote("applemusic", "p.1", true, null), services))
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
            Remote("spotify", "other", false, null), services))
    }

    // markFor

    private fun mark(
        source: Source? = Source("applemusic", "p.1", owned = true),
        remote: Remote = Remote("listenbrainz", mbid, true, ""),
        plugin: PlaylistSourceRule.Marker? = null,
        pending: Boolean = false,
        channelOn: Boolean = true,
    ) = PlaylistCopies.markFor("Road songs", source, plugin, remote, pending, channelOn, services)

    @Test fun `an unmarked copy the rule agrees is a copy is marked`() {
        assertEquals("Road songs Synced by Parachord from Apple Music", mark())
    }

    @Test fun `a copy already carrying a marker is left alone — even another source's`() {
        assertNull(mark(remote = Remote("listenbrainz", mbid, true, "x Synced by Parachord from Apple Music")))
        assertNull(mark(remote = Remote("listenbrainz", mbid, true, "Synced by Parachord from Spotify · https://open.spotify.com/playlist/z")))
    }

    @Test fun `a copy the rule would call the source is not marked`() {
        assertNull(mark(source = Source("listenbrainz", mbid, owned = true), remote = Remote("spotify", "sp1", true, null)))
    }

    @Test fun `Apple Music copies — pending — off-channel — someone else's — the source itself — are not marked`() {
        assertNull(mark(source = Source("spotify", "sp1", owned = true), remote = Remote("applemusic", "p.9", true, null)))
        assertNull(mark(pending = true))
        assertNull(mark(channelOn = false))
        assertNull(mark(remote = Remote("listenbrainz", mbid, false, null)))
        assertNull(mark(source = Source("listenbrainz", mbid, owned = true)))
        assertNull(mark(source = null))
    }

    @Test fun `a copy of a plug-in playlist is marked with the plug-in`() {
        assertEquals("Road songs Synced by Parachord from Subsonic",
            mark(source = null, plugin = PlaylistSourceRule.Marker("Subsonic", null)))
    }
}
