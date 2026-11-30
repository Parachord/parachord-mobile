package com.parachord.shared.sync

import com.parachord.shared.sync.PlaylistCopies.Local
import com.parachord.shared.sync.PlaylistCopies.Service
import com.parachord.shared.sync.PlaylistCopies.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #884 step 2, a port of desktop's tests/sync/playlist-copies.test.js
 * (parachord#1707 / #1709): a copy carries the marker naming its source, and a
 * pulled remote that is a copy of a local playlist links to it instead of
 * coming in as a second playlist.
 */
class PlaylistCopiesTest {

    private val services = listOf(
        Service(
            id = SpotifySyncProvider.PROVIDER_ID,
            displayName = "Spotify",
            sourceRank = SpotifySyncProvider.SOURCE_RANK,
            descriptionMaxLength = SpotifySyncProvider.DESCRIPTION_MAX_LENGTH,
            playlistUrl = { SpotifySyncProvider.playlistUrlFor(it) },
            playlistIdFromUrl = { SpotifySyncProvider.playlistIdIn(it) },
        ),
        Service(
            id = AppleMusicSyncProvider.PROVIDER_ID,
            displayName = "Apple Music",
            sourceRank = AppleMusicSyncProvider.SOURCE_RANK,
        ),
        Service(
            id = ListenBrainzSyncProvider.PROVIDER_ID,
            displayName = "ListenBrainz",
            sourceRank = ListenBrainzSyncProvider.SOURCE_RANK,
            playlistUrl = { ListenBrainzSyncProvider.playlistUrlFor(it) },
            playlistIdFromUrl = { ListenBrainzSyncProvider.playlistIdIn(it) },
        ),
    )
    private val mbid = "1b2c3d4e-0000-4000-8000-000000000001"
    private val spotifySource = Source("spotify", "abc", owned = true)

    private fun local(
        id: String = "spotify-abc",
        name: String = "Road Trip",
        source: Source? = spotifySource,
        linked: Set<String> = emptySet(),
    ) = Local(id, name, source, linked)

    private fun owner(
        locals: List<Local>,
        providerId: String = "applemusic",
        externalId: String = "p.copy",
        name: String = "Road Trip",
        description: String? = "",
        owned: Boolean? = true,
    ) = PlaylistCopies.findCopyOwner(externalId, name, description, owned, providerId, locals, services)

    // copyDescription

    @Test fun `a copy of a Spotify playlist names it with its link`() {
        val d = PlaylistCopies.copyDescription("Songs for the drive.", spotifySource, "applemusic", services)
        assertEquals("Songs for the drive. Synced by Parachord from Spotify · https://open.spotify.com/playlist/abc", d)
        assertEquals(
            PlaylistSourceRule.Marker("Spotify", "https://open.spotify.com/playlist/abc"),
            PlaylistSourceRule.parseMarker(d),
        )
    }

    @Test fun `a copy of an Apple Music playlist has no link to give`() {
        val d = PlaylistCopies.copyDescription("", Source("applemusic", "p.1"), "spotify", services)
        assertEquals("Synced by Parachord from Apple Music", d)
    }

    @Test fun `a copy on Spotify fits its 300-character limit`() {
        val d = PlaylistCopies.copyDescription("x".repeat(400), Source("listenbrainz", mbid), "spotify", services)!!
        assertTrue(d.length <= 300)
        assertEquals(
            PlaylistSourceRule.Marker("ListenBrainz", "https://listenbrainz.org/playlist/$mbid"),
            PlaylistSourceRule.parseMarker(d),
        )
    }

    @Test fun `a push back to the source or a playlist made here keeps its text as is`() {
        val own = "Songs for the drive."
        assertEquals(own, PlaylistCopies.copyDescription(own, spotifySource, "spotify", services))
        assertEquals(own, PlaylistCopies.copyDescription(own, null, "applemusic", services))
        assertEquals(own, PlaylistCopies.copyDescription(own, Source("hosted", "x"), "applemusic", services))
        assertNull(PlaylistCopies.copyDescription(null, null, "applemusic", services))
    }

    @Test fun `an old marker on the text is replaced — never stacked`() {
        val d = PlaylistCopies.copyDescription("Songs. Synced by Parachord from Apple Music", spotifySource, "listenbrainz", services)
        assertEquals("Songs. Synced by Parachord from Spotify · https://open.spotify.com/playlist/abc", d)
    }

    // resolveMarker

    @Test fun `a marker resolves by link through the service that knows it`() {
        assertEquals(
            PlaylistSourceRule.MarkedFrom("spotify", "abc"),
            PlaylistCopies.resolveMarker(PlaylistSourceRule.Marker("Spotify", "https://open.spotify.com/playlist/abc"), services),
        )
        assertEquals(
            PlaylistSourceRule.MarkedFrom("listenbrainz", mbid),
            PlaylistCopies.resolveMarker(PlaylistSourceRule.Marker("ListenBrainz", "https://listenbrainz.org/playlist/$mbid"), services),
        )
    }

    @Test fun `a marker with no link resolves by the service name`() {
        assertEquals(
            PlaylistSourceRule.MarkedFrom("applemusic", null),
            PlaylistCopies.resolveMarker(PlaylistSourceRule.Marker("apple music", null), services),
        )
    }

    @Test fun `a marker naming a service it does not know resolves to nothing`() {
        assertNull(PlaylistCopies.resolveMarker(PlaylistSourceRule.Marker("Tidal", null), services))
        assertNull(PlaylistCopies.resolveMarker(null, services))
    }

    // linkSource (mobile: a link import's source)

    @Test fun `a Spotify or ListenBrainz playlist link is a source someone else owns`() {
        assertEquals(Source("spotify", "abc", owned = false), PlaylistCopies.linkSource("https://open.spotify.com/playlist/abc?si=1", services))
        assertEquals(
            Source("listenbrainz", mbid, owned = false),
            PlaylistCopies.linkSource("https://listenbrainz.org/playlist/${mbid.uppercase()}", services),
        )
        assertNull(PlaylistCopies.linkSource("https://example.com/list.xspf", services))
        assertNull(PlaylistCopies.linkSource(null, services))
    }

    // findCopyOwner

    @Test fun `a same-name Apple Music playlist you own is a copy of a followed Spotify playlist — desktop 1705`() {
        val followed = local(source = spotifySource.copy(owned = false))
        assertEquals(followed.id, owner(listOf(followed)))
    }

    @Test fun `you own both — a lower-ranked service is the copy`() {
        assertEquals("spotify-abc", owner(listOf(local())))
    }

    @Test fun `you own both — a higher-ranked service is not a copy`() {
        val amSourced = local(id = "applemusic-p.1", source = Source("applemusic", "p.1", owned = true))
        assertNull(owner(listOf(amSourced), providerId = "spotify", externalId = "sp1"))
    }

    @Test fun `the marker beats the order`() {
        val amSourced = local(id = "applemusic-p.1", source = Source("applemusic", "p.1", owned = true))
        assertEquals(
            amSourced.id,
            owner(listOf(amSourced), providerId = "spotify", externalId = "sp1", description = "Synced by Parachord from Apple Music"),
        )
    }

    @Test fun `a marker with a link finds its playlist even under another name`() {
        val lb = local(id = "listenbrainz-$mbid", name = "Renamed here", source = Source("listenbrainz", mbid, owned = true))
        val marker = "Synced by Parachord from ListenBrainz · https://listenbrainz.org/playlist/$mbid"
        assertEquals(lb.id, owner(listOf(lb), description = marker))
    }

    @Test fun `a marker naming another service does not match by name alone`() {
        assertNull(owner(listOf(local()), description = "Synced by Parachord from ListenBrainz"))
    }

    @Test fun `a playlist someone else owns is never a copy`() {
        assertNull(owner(listOf(local(source = spotifySource.copy(owned = false))), owned = false))
    }

    @Test fun `two same-name candidates decide nothing`() {
        val a = local(id = "spotify-a", source = Source("spotify", "a"))
        val b = local(id = "spotify-b", source = Source("spotify", "b"))
        assertNull(owner(listOf(a, b)))
    }

    @Test fun `a local already linked here or made here or from this provider is not a candidate`() {
        assertNull(owner(listOf(local(linked = setOf("applemusic")))))
        assertNull(owner(listOf(local(id = "local-1", source = null))))
        assertNull(owner(listOf(local(source = Source("applemusic", "p.9")))))
    }

    @Test fun `names match trimmed and case-folded`() {
        assertEquals("spotify-abc", owner(listOf(local(name = "  road trip "))))
        assertEquals("spotify-abc", owner(listOf(local(name = "road trip")), name = "ROAD TRIP"))
    }

    @Test fun `a Spotify link import is the source of its same-name Apple Music copy`() {
        val imported = local(id = "spotify-import-link-1", source = PlaylistCopies.linkSource("https://open.spotify.com/playlist/abc", services))
        assertEquals(imported.id, owner(listOf(imported)))
    }

    // pluginCopySource + copyDescription for a plug-in's link import (desktop parachord#1710 / #1712)

    private val registry = mapOf("plex" to "Plex", "subsonic" to "Subsonic", "spotify" to "Spotify")
    private fun plugin(id: String, url: String?, names: Map<String, String> = registry) =
        PlaylistCopies.pluginCopySource(id, url) { names[it] }

    @Test fun `a Plex playlist names Plex and its link`() {
        assertEquals(
            PlaylistSourceRule.Marker("Plex", "https://app.plex.tv/desktop/#!/playlist?key=1"),
            plugin("plex-import-link-1", "https://app.plex.tv/desktop/#!/playlist?key=1"),
        )
    }

    @Test fun `a Subsonic playlist is named only — its link is not a web link`() {
        assertEquals(PlaylistSourceRule.Marker("Subsonic", null), plugin("subsonic-import-1", "subsonic:playlist:42"))
    }

    @Test fun `the name comes from the plug-in registry — else the id capitalised`() {
        assertEquals("Plex Media Server", plugin("plex-import-1", "https://app.plex.tv/x", mapOf("plex" to "Plex Media Server"))?.serviceName)
        assertEquals("Navidrome", plugin("navidrome-import-1", "https://music.example.com/p/1", emptyMap())?.serviceName)
    }

    @Test fun `nothing for a playlist made here or a hosted XSPF or one with no link`() {
        assertNull(plugin("local-1", "https://example.com/a"))
        assertNull(plugin("hosted-xspf-1", "https://example.com/a.xspf"))
        assertNull(plugin("plex-import-1", null))
        assertNull(plugin("plex-import-1", "  "))
    }

    @Test fun `a copy of a plug-in playlist carries its marker`() {
        val d = PlaylistCopies.copyDescription("Mix.", null, "spotify", services, plugin("subsonic-import-1", "subsonic:playlist:42"))
        assertEquals("Mix. Synced by Parachord from Subsonic", d)
        val plex = PlaylistCopies.copyDescription(null, null, "applemusic", services, plugin("plex-import-1", " https://app.plex.tv/x "))
        assertEquals("Synced by Parachord from Plex · https://app.plex.tv/x", plex)
    }

    @Test fun `a sync-provider source always wins over the plug-in`() {
        val d = PlaylistCopies.copyDescription("", spotifySource, "applemusic", services, PlaylistSourceRule.Marker("Plex", "https://app.plex.tv/x"))
        assertEquals("Synced by Parachord from Spotify · https://open.spotify.com/playlist/abc", d)
        assertEquals("", PlaylistCopies.copyDescription("", spotifySource, "spotify", services, PlaylistSourceRule.Marker("Plex", null)))
    }

    @Test fun `a plug-in name is trimmed and capped at 100 characters`() {
        val d = PlaylistCopies.copyDescription(null, null, "applemusic", services, PlaylistSourceRule.Marker("  " + "P".repeat(150) + " ", null))!!
        assertEquals("Synced by Parachord from " + "P".repeat(100), d)
    }
}
