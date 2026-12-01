package com.parachord.shared.library

import com.parachord.shared.plugin.PluginManager.PluginInfo
import com.parachord.shared.resolver.ResolvedSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginLibrariesTest {
    private val base = 1_800_000_000_000L
    private val hour = 3_600_000L
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun plugin(id: String) = PluginInfo(id = id, name = id, version = "1.0.0", capabilities = mapOf("library" to true))

    private fun row(pluginId: String, id: String, title: String = "T$id", artist: String = "A") =
        PluginLibrary.libraryRow(
            pluginId,
            Json.parseToJsonElement("""{"title":"$title","artist":"$artist","source":{"id":"$id"}}""") as JsonObject,
        )!!

    private fun page(vararg ids: String, next: String? = null): String {
        val items = ids.joinToString(",") { """{"title":"T$it","artist":"A","source":{"id":"$it"}}""" }
        val n = next?.let { "\"$it\"" } ?: "null"
        return """{"items":[$items],"next":$n}"""
    }

    private class Fake(val test: TestScope, ids: List<String>) {
        val plugins = MutableStateFlow(ids)
        val off = MutableStateFlow<Set<String>>(emptySet())
        val order = MutableStateFlow(ids)
        val configs = mutableMapOf<String, JsonObject>()
        val configured = mutableMapOf<String, Boolean?>()
        val signedIn = mutableMapOf<String, Boolean?>()
        val cache = mutableMapOf<String, String>()
        val writes = mutableListOf<String>()
        val fetches = mutableListOf<Triple<String, Long?, String?>>()
        var fetch: suspend (String, Long?, String?) -> String = { _, _, _ -> """{"items":[],"next":null}""" }
        val on = mutableMapOf<String, Boolean>()
        val shownInputs = MutableStateFlow(0)
    }

    private fun config(server: String) = JsonObject(mapOf("serverUrl" to JsonPrimitive(server)))

    private fun TestScope.libraries(f: Fake, scope: CoroutineScope = backgroundScope) = PluginLibraries(
        libraryPlugins = { f.plugins.value.map { plugin(it) } },
        pluginsChanged = f.plugins.map { ids -> ids.map { plugin(it) } },
        libraryOff = f.off,
        resolverOrder = f.order,
        isOn = { p -> f.on[p.id] ?: true },
        isConfigured = { id -> if (f.configured.containsKey(id)) f.configured[id] else true },
        signedIn = { id -> f.signedIn[id] },
        config = { id -> f.configs[id] ?: config("https://one") },
        fetchPage = { id, since, cursor -> f.fetches.add(Triple(id, since, cursor)); f.fetch(id, since, cursor) },
        cacheRead = { id -> f.cache[id] },
        cacheWrite = { id, s -> f.writes.add(id); f.cache[id] = s },
        scope = scope,
        now = { base + testScheduler.currentTime },
        shownInputs = f.shownInputs,
    )

    private fun entry(rows: List<LibraryRow>, configKey: String = PluginLibrary.configKey(JsonObject(mapOf("serverUrl" to JsonPrimitive("https://one")))), fullAt: Long = base, readAt: Long = base) =
        json.encodeToString(LibraryCacheEntry.serializer(), LibraryCacheEntry(rows, configKey, fullAt, readAt))

    private fun PluginLibraries.titles(id: String) = feeds.value.firstOrNull { it.id == id }?.tracks?.map { it.title }

    @Test
    fun `cached rows show at start before any read`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        val never = CompletableDeferred<String>()
        f.fetch = { _, _, _ -> never.await() }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(1, f.fetches.size)
        assertEquals(listOf("T1"), libs.titles("plex"))
    }

    @Test
    fun `a failed read keeps the cached rows`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        f.fetch = { _, _, _ -> throw IllegalStateException("server down") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T1"), libs.titles("plex"))
        assertTrue(f.writes.isEmpty())
    }

    @Test
    fun `a garbled answer keeps the cached rows`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        f.fetch = { _, _, _ -> "<html>" }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T1"), libs.titles("plex"))
        assertTrue(f.writes.isEmpty())
    }

    @Test
    fun `a full read of an empty library empties the rows`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        f.fetch = { _, _, _ -> page() }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(emptyList(), libs.titles("plex"))
        assertEquals(listOf("plex"), f.writes)
        val stored = json.decodeFromString(LibraryCacheEntry.serializer(), f.cache.getValue("plex"))
        assertTrue(stored.rows.isEmpty())
        assertEquals(base, stored.fullAt)
    }

    @Test
    fun `a changed config forces a full read that replaces every row`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1"), row("plex", "2")))
        f.configs["plex"] = config("https://two")
        f.fetch = { _, _, _ -> page("9") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T9"), libs.titles("plex"))
        assertNull(f.fetches.single().second)
        val stored = json.decodeFromString(LibraryCacheEntry.serializer(), f.cache.getValue("plex"))
        assertEquals(PluginLibrary.configKey(config("https://two")), stored.configKey)
    }

    @Test
    fun `configChanged reads that plug-in again in full`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")))
        f.fetch = { _, _, _ -> page("5") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertTrue(f.fetches.isEmpty())
        libs.configChanged("plex")
        runCurrent()
        assertEquals(1, f.fetches.size)
        assertNull(f.fetches.single().second)
        assertEquals(listOf("T5"), libs.titles("plex"))
    }

    @Test
    fun `the switch off removes the feed but keeps the cache and on shows it at once without a read`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")))
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T1"), libs.titles("plex"))
        f.off.value = setOf("plex")
        runCurrent()
        assertNull(libs.titles("plex"))
        assertTrue(libs.sourceIndex.value.isEmpty())
        assertTrue(f.cache.containsKey("plex"))
        f.off.value = emptySet()
        runCurrent()
        assertEquals(listOf("T1"), libs.titles("plex"))
        assertTrue(f.fetches.isEmpty())
        assertTrue(f.writes.isEmpty())
    }

    @Test
    fun `the switch off hides the library at once while a read is still running`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        val gate = CompletableDeferred<Unit>()
        f.fetch = { _, _, _ -> gate.await(); page("8") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(1, f.fetches.size)
        assertEquals(listOf("T1"), libs.titles("plex"))
        f.off.value = setOf("plex")
        runCurrent()
        assertNull(libs.titles("plex"))
        assertTrue(libs.sourceIndex.value.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertNull(libs.titles("plex"))
        assertTrue(libs.sourceIndex.value.isEmpty())
        assertEquals(listOf("plex"), f.writes)
        f.off.value = emptySet()
        runCurrent()
        assertEquals(listOf("T8"), libs.titles("plex"))
    }

    @Test
    fun `a cache file that could not be read is tried again on the next refresh`() = runTest {
        val f = Fake(this, listOf("plex"))
        val good = entry(listOf(row("plex", "1")))
        var calls = 0
        val libs = PluginLibraries(
            libraryPlugins = { listOf(plugin("plex")) },
            pluginsChanged = f.plugins.map { ids -> ids.map { plugin(it) } },
            libraryOff = f.off,
            resolverOrder = f.order,
            isOn = { true },
            isConfigured = { null },
            signedIn = { null },
            config = { config("https://one") },
            fetchPage = { _, _, _ -> page() },
            cacheRead = { calls++; if (calls == 1) throw IllegalStateException("disk busy") else good },
            cacheWrite = { _, _ -> },
            scope = backgroundScope,
            now = { base + testScheduler.currentTime },
        )
        libs.start()
        runCurrent()
        assertNull(libs.titles("plex"))
        libs.refresh()
        assertEquals(listOf("T1"), libs.titles("plex"))
    }

    @Test
    fun `a config change during a read still forces the next read`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        val gate = CompletableDeferred<Unit>()
        f.fetch = { _, _, _ -> gate.await(); page("6") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(1, f.fetches.size)
        libs.configChanged("plex")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, f.fetches.size)
        assertNull(f.fetches[1].second)
    }

    @Test
    fun `signed out or not configured hides the feed and unknown configured skips the read`() = runTest {
        val f = Fake(this, listOf("a", "b", "c"))
        for (id in listOf("a", "b", "c")) f.cache[id] = entry(listOf(row(id, "1")), fullAt = 0, readAt = 0)
        f.signedIn["a"] = false
        f.configured["b"] = false
        f.configured["c"] = null
        f.fetch = { _, _, _ -> page("2") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertNull(libs.titles("a"))
        assertNull(libs.titles("b"))
        assertEquals(listOf("T1"), libs.titles("c"))
        assertTrue(f.fetches.isEmpty())
    }

    @Test
    fun `a plug-in no longer loaded is not shown`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")))
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T1"), libs.titles("plex"))
        f.plugins.value = emptyList()
        runCurrent()
        assertTrue(libs.feeds.value.isEmpty())
    }

    @Test
    fun `the cache file is written only after a complete read`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")), fullAt = 0, readAt = 0)
        f.fetch = { _, _, cursor -> if (cursor == null) page("7", next = "c2") else throw IllegalStateException("page 2 failed") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(2, f.fetches.size)
        assertTrue(f.writes.isEmpty())
        assertEquals(listOf("T1"), libs.titles("plex"))
    }

    @Test
    fun `an unreadable cache file reads as no entry`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = "{not json"
        f.fetch = { _, _, _ -> page("3") }
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("T3"), libs.titles("plex"))
    }

    @Test
    fun `the tick reads what is new after six hours`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1")))
        f.fetch = { _, _, _ -> page("4") }
        val libs = libraries(f)
        libs.start()
        libs.start()
        runCurrent()
        assertTrue(f.fetches.isEmpty())
        advanceTimeBy(6 * hour + 1)
        runCurrent()
        assertEquals(1, f.fetches.size)
        assertEquals(base / 1000, f.fetches.single().second)
        assertEquals(listOf("T1", "T4"), libs.titles("plex"))
    }

    @Test
    fun `feeds follow resolver order`() = runTest {
        val f = Fake(this, listOf("a", "b"))
        f.cache["a"] = entry(listOf(row("a", "1")))
        f.cache["b"] = entry(listOf(row("b", "1")))
        f.order.value = listOf("b", "x", "a")
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(listOf("b", "a"), libs.feeds.value.map { it.id })
        f.order.value = listOf("a", "b")
        runCurrent()
        assertEquals(listOf("a", "b"), libs.feeds.value.map { it.id })
        assertTrue(f.fetches.isEmpty())
    }

    @Test
    fun `sourcesFor returns the library source with fromLibrary and confidence 1`() = runTest {
        val f = Fake(this, listOf("a", "b"))
        f.cache["a"] = entry(listOf(row("a", "1", title = "Song", artist = "Band"), row("a", "2", title = "Song", artist = "Band")))
        f.cache["b"] = entry(listOf(row("b", "1", title = "Song", artist = "Band")))
        val libs = libraries(f)
        libs.start()
        runCurrent()
        val sources = libs.sourcesFor(" song ", "BAND")
        assertEquals(listOf("a", "b"), sources.map { it.resolver })
        assertTrue(sources.all { it.fromLibrary && it.confidence == 1.0 })
        assertTrue(libs.sourcesFor("Other", "Band").isEmpty())
    }

    @Test
    fun `withLibrarySources keeps a cached source of the same resolver and adds the rest`() {
        val cachedPlex = ResolvedSource(url = "plex:track:9", sourceType = "plex", resolver = "plex", confidence = 0.9)
        val spotify = ResolvedSource(url = "spotify:track:1", sourceType = "spotify", resolver = "spotify", confidence = 0.95)
        val libPlex = ResolvedSource(url = "plex:track:1", sourceType = "plex", resolver = "plex", confidence = 1.0, fromLibrary = true)
        val libSub = ResolvedSource(url = "subsonic:track:1", sourceType = "subsonic", resolver = "subsonic", confidence = 1.0, fromLibrary = true)
        assertEquals(listOf(spotify, cachedPlex, libSub), withLibrarySources(listOf(spotify, cachedPlex), listOf(libPlex, libSub)))
        assertEquals(listOf(libPlex), withLibrarySources(null, listOf(libPlex)))
        assertEquals(listOf(spotify), withLibrarySources(listOf(spotify), emptyList()))
        assertNull(withLibrarySources(null, emptyList()))
        assertEquals(emptyList(), withLibrarySources(emptyList(), emptyList()))
    }

    @Test
    fun `withLibrarySources keeps a resolved-to-nothing entry empty`() {
        // The resolvers answered with nothing: the track still reads as resolved.
        assertEquals(emptyList<ResolvedSource>(), withLibrarySources(emptyList(), emptyList()))
        assertNull(withLibrarySources(null, emptyList()))
    }

    @Test
    fun `libraryTrackKey folds case and spaces`() {
        assertEquals("song|band", libraryTrackKey(" Song ", "BAND "))
    }

    @Test
    fun `turning a plug-in off or signing out drops its library at once with no read`() = runTest {
        val f = Fake(this, listOf("plex"))
        f.cache["plex"] = entry(listOf(row("plex", "1", title = "Song", artist = "Band")))
        val libs = libraries(f)
        libs.start()
        runCurrent()
        assertEquals(1, libs.feeds.value.size)
        assertTrue(libs.sourcesFor("Song", "Band").isNotEmpty())
        f.on["plex"] = false
        f.shownInputs.value = 1
        runCurrent()
        assertTrue(libs.feeds.value.isEmpty())
        assertTrue(libs.sourceIndex.value.isEmpty())
        f.on["plex"] = true
        f.signedIn["plex"] = false
        f.shownInputs.value = 2
        runCurrent()
        assertTrue(libs.feeds.value.isEmpty())
        f.signedIn["plex"] = null
        f.shownInputs.value = 3
        runCurrent()
        assertEquals("Song", libs.feeds.value.single().tracks.single().title)
        assertTrue(f.fetches.isEmpty())
        assertTrue(f.writes.isEmpty())
    }

    /** A Subsonic row as Navidrome answers it: 22-character ids, an album id and cover id beside the song's. */
    private fun realisticRow(n: Int): LibraryRow {
        val id = n.toString().padStart(22, 'a')
        return PluginLibrary.libraryRow(
            "subsonic",
            Json.parseToJsonElement(
                """{"title":"A Fairly Ordinary Song Title $n","artist":"Some Band Name","album":"The Album They Made In $n",""" +
                    """"albumArtist":"Some Band Name","duration":245,"trackNumber":7,"discNumber":1,"year":2019,"addedAt":1700000000,""" +
                    """"source":{"id":"$id","subsonicId":"$id","albumId":"al-$id","coverArt":"al-$id","suffix":"flac"}}""",
            ) as JsonObject,
        )!!
    }

    /**
     * A 50,000-row library's cache file stays under 40 MB: 800 characters a row.
     * Measured on 2,000 rows and held per row, since the file grows by the row:
     * building and round-tripping the full 50,000 (a 38-million-character string,
     * decoded and compared) ran the test JVM out of memory in the full run.
     */
    @Test
    fun `a library cache file stays within its size budget per row`() {
        val rows = 2_000
        val entry = LibraryCacheEntry((0 until rows).map { realisticRow(it) }, "k", base, base)
        val text = PluginLibraries.cacheJson.encodeToString(LibraryCacheEntry.serializer(), entry)
        val perRow = text.length / rows
        println("plugin library cache: $rows rows = ${text.length} chars ($perRow per row, ~${perRow * 50_000L} at 50000)")
        assertTrue(perRow * 50_000L < 40_000_000, "a row takes $perRow chars")
        // It reads back as it was.
        assertEquals(entry, PluginLibraries.cacheJson.decodeFromString(LibraryCacheEntry.serializer(), text))
    }

    @Test
    fun `a cache file written with every field still reads`() {
        val entry = LibraryCacheEntry(listOf(realisticRow(1), row("subsonic", "2")), "k", base, base)
        val old = json.encodeToString(LibraryCacheEntry.serializer(), entry)
        assertTrue(old.contains("null"))
        val compact = PluginLibraries.cacheJson.encodeToString(LibraryCacheEntry.serializer(), entry)
        assertTrue(!compact.contains("null") && compact.length < old.length)
        assertEquals(entry, PluginLibraries.cacheJson.decodeFromString(LibraryCacheEntry.serializer(), old))
    }

    @Test
    fun `the streaming cache pair is used in place of the text one`() = runTest {
        val f = Fake(this, listOf("plex"))
        val stored = mutableMapOf("plex" to LibraryCacheEntry(listOf(row("plex", "1")), PluginLibrary.configKey(config("https://one")), 0, 0))
        f.fetch = { _, _, _ -> page("2") }
        val libs = PluginLibraries(
            libraryPlugins = { listOf(plugin("plex")) },
            pluginsChanged = f.plugins.map { ids -> ids.map { plugin(it) } },
            libraryOff = f.off,
            resolverOrder = f.order,
            isOn = { true },
            isConfigured = { true },
            signedIn = { null },
            config = { config("https://one") },
            fetchPage = { id, since, cursor -> f.fetch(id, since, cursor) },
            cacheRead = { error("text read used") },
            cacheWrite = { _, _ -> error("text write used") },
            scope = backgroundScope,
            now = { base + testScheduler.currentTime },
            cacheReadEntry = { id -> stored[id] },
            cacheWriteEntry = { id, e -> stored[id] = e },
        )
        libs.start()
        runCurrent()
        assertEquals(listOf("T2"), libs.titles("plex"))
        assertEquals(listOf("T2"), stored.getValue("plex").rows.map { it.track.title })
    }
}
