package com.parachord.shared.playlist

import com.parachord.shared.sync.PlaylistSyncChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Desktop's `playlist-sync-line.test.js` vectors (#898, parachord#1702), plus the menus. */
class PlaylistSyncLineTest {
    private val now = 10L * 24 * 3600 * 1000
    private val names = mapOf("spotify" to "Spotify", "applemusic" to "Apple Music", "listenbrainz" to "ListenBrainz")
    private val nameOf: (String) -> String = { names[it] ?: it }

    private fun ch(id: String, connected: Boolean = true, enabled: Boolean = true, pushTarget: Boolean = true) =
        PlaylistSyncChannel(id, nameOf(id), connected = connected, enabled = enabled, available = true, pushTarget = pushTarget)

    private val channels = listOf(ch("spotify", pushTarget = false), ch("applemusic"), ch("listenbrainz"))
    private val pulledMirrors = listOf("applemusic" to now - 4 * 60_000, "listenbrainz" to now - 30 * 60_000)

    private fun pulled(
        mirrors: List<Pair<String, Long?>> = pulledMirrors,
        channels: List<PlaylistSyncChannel> = this.channels,
        nway: Boolean = false,
        mirrorOnly: Boolean = false,
        mirrorForced: Boolean = false,
        localOnly: Boolean = false,
    ) = PlaylistSyncLine.model("spotify", mirrors, localOnly, channels, nway, mirrorOnly, mirrorForced)

    @Test fun `a playlist pulled from Spotify and pushed to two services is one-way from the source`() {
        val m = pulled()!!
        assertEquals("spotify", m.sourceId)
        assertEquals(
            listOf("spotify" to SyncLineRole.SOURCE, "applemusic" to SyncLineRole.MIRROR, "listenbrainz" to SyncLineRole.MIRROR),
            m.parties.map { it.id to it.role },
        )
        assertFalse(m.twoWay)
        assertFalse(m.paused)
        assertEquals(now - 4 * 60_000, m.lastSyncedAt)
        assertTrue(m.parties.all { it.problem == null })
    }

    @Test fun `N-way is two-way unless the playlist is mirror only or forced one-way`() {
        assertTrue(pulled(nway = true)!!.twoWay)
        assertFalse(pulled(nway = true, mirrorOnly = true)!!.twoWay)
        assertFalse(pulled(nway = true, mirrorForced = true)!!.twoWay)
    }

    @Test fun `a playlist made here and pushed out has Parachord as its origin`() {
        val m = PlaylistSyncLine.model(null, listOf("applemusic" to now - 60_000), false, listOf(ch("applemusic")), false, false, false)!!
        assertNull(m.sourceId)
        assertEquals(listOf("applemusic"), m.parties.map { it.id })
    }

    @Test fun `nothing to show with no source and no mirrors`() {
        assertNull(PlaylistSyncLine.model(null, emptyList(), false, emptyList(), false, false, false))
        assertNull(PlaylistSyncLine.model(null, emptyList(), true, emptyList(), false, false, false))
    }

    @Test fun `the source is never listed as its own mirror`() {
        val m = pulled(mirrors = listOf("spotify" to now, "applemusic" to now))!!
        assertEquals(listOf("spotify", "applemusic"), m.parties.map { it.id })
    }

    @Test fun `kept local only pauses the row`() {
        assertTrue(pulled(localOnly = true)!!.paused)
    }

    @Test fun `a service that isn't connected is signed out`() {
        val m = pulled(channels = listOf(channels[0], ch("applemusic", connected = false), channels[2]))!!
        assertEquals(listOf(null, SyncLineProblem.SIGNED_OUT, null), m.parties.map { it.problem })
    }

    @Test fun `addable is connected push targets it isn't on yet`() {
        val m = pulled(
            mirrors = listOf(pulledMirrors[0]),
            channels = listOf(channels[0], ch("applemusic"), ch("listenbrainz", enabled = false), ch("tidal", enabled = false, connected = false)),
        )!!
        assertEquals(listOf("listenbrainz"), m.addable)
    }

    @Test fun `a channel switched on with no copy yet is pending not addable`() {
        val m = pulled(mirrors = listOf(pulledMirrors[0]), channels = listOf(channels[0], ch("applemusic"), ch("listenbrainz", enabled = true)))!!
        assertEquals(emptyList(), m.addable)
        assertEquals(listOf("listenbrainz"), m.pending)
    }

    private fun sum(m: SyncLineModel?) = PlaylistSyncLine.summary(m, nameOf, now)

    @Test fun `summary one-way from a service`() {
        assertEquals("From Spotify to Apple Music and ListenBrainz · 4m ago", sum(pulled()))
    }

    @Test fun `summary two-way`() {
        assertEquals("Kept the same on Spotify, Apple Music and ListenBrainz · 4m ago", sum(pulled(nway = true)))
    }

    @Test fun `summary made here`() {
        val m = PlaylistSyncLine.model(null, listOf("applemusic" to now - 60_000), false, listOf(ch("applemusic")), false, false, false)
        assertEquals("Sent to Apple Music · 1m ago", sum(m))
    }

    @Test fun `summary pulled with no mirrors and with no sync time yet`() {
        assertEquals("From Spotify", sum(pulled(mirrors = emptyList())))
        assertEquals("From Spotify to Apple Music", sum(pulled(mirrors = listOf("applemusic" to null))))
    }

    @Test fun `summary kept local only`() {
        assertEquals("Kept local only. Changes aren’t sent to Apple Music or ListenBrainz.", sum(pulled(localOnly = true)))
        assertEquals("Kept local only. Changes aren’t sent to any service.", sum(pulled(mirrors = emptyList(), localOnly = true)))
    }

    @Test fun `summary puts a problem first and says what to do`() {
        val m = pulled(channels = listOf(channels[0], ch("applemusic", connected = false), channels[2]))
        assertEquals("Sign in to Apple Music to keep it updated.", sum(m))
    }

    @Test fun `the source's menu opens its settings and never stops it`() {
        val source = pulled()!!.source!!
        val menu = PlaylistSyncLine.partyMenu(source, nameOf)
        assertEquals("Spotify · the source", menu.heading)
        assertEquals(listOf("Spotify sync settings" to SyncLineAction.OPEN_PLUGIN), menu.items.map { it.label to it.action })
        val signedOut = source.copy(problem = SyncLineProblem.SIGNED_OUT)
        assertEquals("Sign in to Spotify", PlaylistSyncLine.partyMenu(signedOut, nameOf).items.single().label)
    }

    @Test fun `a mirror's menu stops it and offers sign in when signed out`() {
        val am = pulled()!!.mirrors.first()
        assertEquals(listOf("Stop syncing to Apple Music…"), PlaylistSyncLine.partyMenu(am, nameOf).items.map { it.label })
        val out = am.copy(problem = SyncLineProblem.SIGNED_OUT, pageUrl = "https://example.com/p")
        val menu = PlaylistSyncLine.partyMenu(out, nameOf)
        assertEquals("Apple Music", menu.heading)
        assertEquals(listOf("Open in Apple Music", "Sign in to Apple Music", "Stop syncing to Apple Music…"), menu.items.map { it.label })
        assertEquals("https://example.com/p", menu.items.first().url)
    }

    @Test fun `the row's menu stops mirrors then lists pending and addable then local only`() {
        val m = pulled(mirrors = listOf(pulledMirrors[0]), channels = listOf(channels[0], ch("applemusic"), ch("listenbrainz", enabled = true), ch("tidal", enabled = false)))!!
        val menu = PlaylistSyncLine.rowMenu(m, nameOf)
        assertEquals("Sync", menu.heading)
        assertEquals(
            listOf("Stop syncing to Apple Music…", "ListenBrainz: on the next sync", "Sync to tidal", "Keep local only"),
            menu.items.map { it.label },
        )
        assertFalse(menu.items[1].enabled)
        assertTrue(menu.items.last().separatorBefore)
        assertEquals("Resume syncing", PlaylistSyncLine.rowMenu(m.copy(paused = true), nameOf).items.last().label)
    }

    @Test fun `descriptions name the source and each mirror's last sync`() {
        val m = pulled()!!
        assertEquals("Spotify: where this playlist comes from", PlaylistSyncLine.partyDescription(m.source!!, nameOf, now))
        assertEquals("Apple Music · synced 4m ago", PlaylistSyncLine.partyDescription(m.mirrors[0], nameOf, now))
    }
}
