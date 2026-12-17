package com.parachord.shared.playback

import com.parachord.shared.model.Track
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackUrl
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** Saving a recovered plug-in source, one rule for both apps (#980). */
class RecoveredSourceSaverTest {
    private val plugin = "subsonic"

    private fun source(id: String?) = ResolvedSource(
        url = if (id != null) pluginTrackUrl(plugin, id) else "https://h/x",
        sourceType = "stream",
        resolver = plugin,
        pluginTrackId = id,
    )

    private fun t(id: String, url: String?) = Track(id = id, title = id, artist = "artist", resolver = plugin, sourceUrl = url)

    private val key = RecoveredTrack("key", "Title", "Artist", null)

    private class Harness {
        val steps = mutableListOf<String>()
        val rows = mutableListOf<Triple<String, String, String>>()
        val queue = QueueManager()
        var current: Track? = null
        val saver = RecoveredSourceSaver(
            replaceCached = { track, fresh -> steps += "cache ${track.key} ${fresh.pluginTrackId}" },
            replaceRows = { p, old, new -> steps += "rows"; rows += Triple(p, old, new) },
            queueManager = { steps += "queue"; queue },
            healCurrentTrack = { heal -> steps += "current"; current = current?.let(heal) },
            mainContext = EmptyCoroutineContext,
        )
    }

    @Test fun `a new id updates the cache — rows — queue and current track in that order`() = runTest {
        val h = Harness()
        h.queue.setQueue(listOf(t("z", null), t("a", "subsonic:track:old"), t("b", "subsonic:track:other")), 0)
        h.current = t("c", "subsonic:track:old")
        h.saver.save(key, source("old"), source("new"))
        assertEquals(listOf("cache key new", "rows", "queue", "current"), h.steps)
        assertEquals(listOf(Triple(plugin, "old", "new")), h.rows)
        assertEquals(
            listOf("subsonic:track:new", "subsonic:track:other"),
            h.queue.snapshot.value.upNext.map { it.sourceUrl },
        )
        assertEquals("subsonic:track:new", h.current?.sourceUrl)
    }

    @Test fun `the same id only updates the cache`() = runTest {
        val h = Harness()
        h.saver.save(key, source("old"), source("old"))
        assertEquals(listOf("cache key old"), h.steps)
    }

    @Test fun `an unknown old id only updates the cache`() = runTest {
        val h = Harness()
        h.saver.save(key, null, source("new"))
        assertEquals(listOf("cache key new"), h.steps)
    }

    @Test fun `the failed placeholder url names the old id`() = runTest {
        val h = Harness()
        val failed = ResolvedSource(url = pluginTrackUrl(plugin, "old"), sourceType = "stream", resolver = plugin)
        h.saver.save(key, failed, source("new"))
        assertEquals(listOf(Triple(plugin, "old", "new")), h.rows)
    }
}
