package com.parachord.shared.playback

import com.parachord.shared.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A plug-in that names a new id for a track (#980): the queue's copies of the
 * track carrying the dead placeholder take the new one, in Up Next, history and
 * the unshuffled order; everything else is left as it was.
 */
class QueueManagerReplaceTracksTest {
    private fun t(id: String, url: String? = null, resolver: String? = "subsonic") =
        Track(id = id, title = id, artist = "artist", resolver = resolver, sourceUrl = url)

    @Test
    fun `the dead placeholder takes the new one in Up Next and history`() {
        val q = QueueManager()
        val a = t("a", "subsonic:track:old")
        val b = t("b", "subsonic:track:old")
        val c = t("c", "subsonic:track:other")
        q.setQueue(listOf(a, b, c), 0)
        q.skipNext(a)
        q.replaceTracks { withPluginTrackReplaced(it, "subsonic", "old", "new") }
        assertEquals(listOf("subsonic:track:new"), q.history.map { it.sourceUrl })
        assertEquals(listOf("subsonic:track:other"), q.snapshot.value.upNext.map { it.sourceUrl })
    }

    @Test
    fun `the unshuffled order is healed too`() {
        val q = QueueManager()
        val tracks = listOf(t("a"), t("b", "subsonic:track:old"), t("c"))
        q.setQueue(tracks, 0, shuffle = true)
        q.replaceTracks { withPluginTrackReplaced(it, "subsonic", "old", "new") }
        assertEquals("subsonic:track:new", q.savedOriginalOrder!!.single { it.id == "b" }.sourceUrl)
        assertEquals("subsonic:track:new", q.snapshot.value.upNext.single { it.id == "b" }.sourceUrl)
    }

    @Test
    fun `a track of another plug-in or another id is left alone`() {
        val plex = t("p", "subsonic:track:old", resolver = "plex")
        assertSame(plex, withPluginTrackReplaced(plex, "subsonic", "old", "new"))
        val other = t("o", "subsonic:track:older")
        assertSame(other, withPluginTrackReplaced(other, "subsonic", "old", "new"))
        val healed = withPluginTrackReplaced(t("h", "subsonic:track:old"), "subsonic", "old", "new")
        assertEquals("subsonic:track:new", healed.sourceUrl)
    }
}
