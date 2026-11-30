package com.parachord.shared.library

import com.parachord.shared.plugin.PluginManager.PluginInfo
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginLibraryTest {
    private fun json(s: String) = Json.parseToJsonElement(s) as JsonObject

    private fun item(
        title: String? = "Pyramid Song", artist: String? = "Radiohead", album: String? = "Amnesiac",
        albumArtist: String? = "Radiohead", trackNumber: Int? = 2, discNumber: Int? = 1, duration: Int? = 289,
        year: Int? = 2001, addedAt: Long? = 1_700_000_000, source: String? = """{"id":"x1"}""",
    ): JsonObject {
        val parts = buildList {
            title?.let { add(""""title":"$it"""") }
            artist?.let { add(""""artist":"$it"""") }
            album?.let { add(""""album":"$it"""") }
            albumArtist?.let { add(""""albumArtist":"$it"""") }
            trackNumber?.let { add(""""trackNumber":$it""") }
            discNumber?.let { add(""""discNumber":$it""") }
            duration?.let { add(""""duration":$it""") }
            year?.let { add(""""year":$it""") }
            addedAt?.let { add(""""addedAt":$it""") }
            source?.let { add(""""source":$it""") }
        }
        return json("{" + parts.joinToString(",") + "}")
    }

    private fun row(id: String, title: String = id) =
        PluginLibrary.libraryRow("plex", item(title = title, source = """{"id":"$id"}"""))!!

    private fun entry(configKey: String = "k", fullAt: Long = 0, readAt: Long = 0) =
        LibraryCacheEntry(configKey = configKey, fullAt = fullAt, readAt = readAt)

    @Test fun `libraryRow builds a never-saved Subsonic row`() {
        val row = PluginLibrary.libraryRow("subsonic", item(title = "Roads", artist = "Portishead", album = "Dummy",
            albumArtist = null, trackNumber = 3, discNumber = null, duration = 305, year = 1994, addedAt = 1_700_000_000,
            source = """{"id":"42","subsonicId":"42","subsonicServer":"https://music.example.com","albumArt":"https://x/?t=abc&s=def"}"""))!!
        assertEquals("library:subsonic:42", row.track.id)
        assertEquals(false, row.track.inCollection)
        assertEquals("subsonic", row.track.resolver)
        assertEquals("subsonic:track:42", row.track.sourceUrl)
        assertEquals("Portishead", row.track.fileAlbumArtist)
        assertEquals(1, row.track.discNumber)
        assertEquals(3, row.track.trackNumber)
        assertEquals(1994, row.track.year)
        assertEquals(305_000L, row.track.duration)
        assertEquals(1_700_000_000_000L, row.track.addedAt)
        assertNull(row.track.artworkUrl)
        assertEquals(1.0, row.source.confidence)
        assertTrue(row.source.fromLibrary)
        assertEquals("42", row.source.pluginTrackId)
        assertFalse(row.source.pluginFields.orEmpty().containsKey("albumArt"))
        assertEquals("https://music.example.com", row.source.pluginFields?.get("subsonicServer"))
    }

    @Test fun `libraryRow gives a zero addedAt for a missing or non-positive date`() {
        assertEquals(0L, PluginLibrary.libraryRow("plex", item(addedAt = null))!!.track.addedAt)
        assertEquals(0L, PluginLibrary.libraryRow("plex", item(addedAt = -5))!!.track.addedAt)
    }

    @Test fun `libraryRow drops a source field that carries a credential`() {
        val row = PluginLibrary.libraryRow("plex", item(
            source = """{"id":"1","streamUrl":"https://x/s?t=abc&s=def","note":"fine"}"""))!!
        val fields = row.source.pluginFields.orEmpty()
        assertFalse(fields.containsKey("streamUrl"))
        assertEquals("fine", fields["note"])
    }

    @Test fun `libraryRow is null without title artist source or source id`() {
        assertNull(PluginLibrary.libraryRow("plex", item(title = null)))
        assertNull(PluginLibrary.libraryRow("plex", item(artist = null)))
        assertNull(PluginLibrary.libraryRow("plex", item(source = null)))
        assertNull(PluginLibrary.libraryRow("plex", item(source = "{}")))
    }

    @Test fun `libraryRow keys the track by the plugin and source id`() {
        val a = PluginLibrary.libraryRow("plex", item(source = """{"id":"7"}"""))!!
        val b = PluginLibrary.libraryRow("other", item(source = """{"id":"7"}"""))!!
        assertTrue(a.track.id != b.track.id)
    }

    @Test fun `applyLibraryPage replaces on a full read and adds on a later page`() {
        val first = PluginLibrary.applyLibraryPage(listOf(row("a"), row("b")), listOf(row("c")), replace = true)
        assertEquals(listOf("library:plex:c"), first.map { it.track.id })
        assertEquals(listOf("c", "d"), PluginLibrary.applyLibraryPage(first, listOf(row("d"))).map { it.track.id.substringAfterLast(':') })
    }

    @Test fun `applyLibraryPage updates by id and appends without mutating`() {
        val before = listOf(row("a", "Old"), row("b"))
        val out = PluginLibrary.applyLibraryPage(before, listOf(row("a", "New"), row("c")))
        assertEquals(listOf("New", "b", "c"), out.map { it.track.title })
        assertEquals(listOf("Old", "b"), before.map { it.track.title })
    }

    @Test fun `configKey matches desktop`() {
        assertEquals("1tqntet", PluginLibrary.configKey(json("""{"serverUrl":"https://music.example.com","username":"jo","password":"pw"}""")))
        assertEquals("3hn1f", PluginLibrary.configKey(json("{}")))
        assertEquals("1k4etzn", PluginLibrary.configKey(json("""{"b":[1,{"z":null,"a":"x"}],"a":true}""")))
    }

    @Test fun `configKey is stable across key order and holds no value`() {
        val a = PluginLibrary.configKey(json("""{"authToken":"SECRET","libraries":[{"key":"1"}]}"""))
        assertEquals(a, PluginLibrary.configKey(json("""{"libraries":[{"key":"1"}],"authToken":"SECRET"}""")))
        assertTrue(a != PluginLibrary.configKey(json("""{"authToken":"SECRET","libraries":[{"key":"2"}]}""")))
        assertFalse(a.contains("SECRET"))
    }

    private val hour = 3_600_000L
    private val now = 10 * 24 * hour

    @Test fun `refreshPlan reads fully with nothing cached or a changed config or force`() {
        val full = LibraryReadPlan(full = true, since = null)
        assertEquals(full, PluginLibrary.refreshPlan(null, now, "k"))
        assertEquals(full, PluginLibrary.refreshPlan(entry("old", now - hour, now - hour), now, "k"))
        assertEquals(full, PluginLibrary.refreshPlan(entry("k", now - hour, now - hour), now, "k", force = true))
    }

    @Test fun `refreshPlan reads fully after a day`() {
        assertEquals(LibraryReadPlan(true, null), PluginLibrary.refreshPlan(entry("k", now - 25 * hour, now - 7 * hour), now, "k"))
    }

    @Test fun `refreshPlan reads what is new after 6 hours`() {
        assertEquals(LibraryReadPlan(full = false, since = 1), PluginLibrary.refreshPlan(entry("k", 1000, 1000), now = 1000 + 6 * hour, configKey = "k"))
        assertEquals(LibraryReadPlan(false, (now - 7 * hour) / 1000), PluginLibrary.refreshPlan(entry("k", now - 10 * hour, now - 7 * hour), now, "k"))
    }

    @Test fun `refreshPlan reads nothing under 6 hours`() {
        assertNull(PluginLibrary.refreshPlan(entry("k", now - 2 * hour, now - hour), now, "k"))
    }

    private val plugin = PluginInfo(id = "plex", name = "Plex", version = "1", capabilities = mapOf("library" to true))

    @Test fun `showsLibrary needs the capability on a switch not off set up and not signed out`() {
        assertTrue(PluginLibrary.showsLibrary(plugin, active = true, libraryOff = false, configured = true, signedIn = null))
        assertTrue(PluginLibrary.showsLibrary(plugin, true, false, true, true))
        assertFalse(PluginLibrary.showsLibrary(plugin.copy(capabilities = emptyMap()), true, false, true, null))
        assertFalse(PluginLibrary.showsLibrary(plugin, false, false, true, null))
        assertFalse(PluginLibrary.showsLibrary(plugin, true, true, true, null))
        assertFalse(PluginLibrary.showsLibrary(plugin, true, false, false, null))
        assertFalse(PluginLibrary.showsLibrary(plugin, true, false, true, false))
    }

    private fun pageOf(ids: List<String>, next: String? = null) =
        LibraryPage(ids.map { item(title = it, source = """{"id":"$it"}""") }, next)

    @Test fun `readLibrary walks the cursor and starts over on a full read`() = runTest {
        val calls = mutableListOf<Pair<Long?, String?>>()
        val rows = PluginLibrary.readLibrary("plex", LibraryReadPlan(true, null), listOf(row("old")), { since, cursor ->
            calls += since to cursor
            if (cursor == null) pageOf(listOf("a", "b"), "p2") else pageOf(listOf("c"))
        })
        assertEquals(listOf("a", "b", "c"), rows.map { it.track.title })
        assertEquals(listOf<Pair<Long?, String?>>(null to null, null to "p2"), calls)
    }

    @Test fun `readLibrary passes since and updates the previous rows`() = runTest {
        var seen: Long? = null
        val rows = PluginLibrary.readLibrary("plex", LibraryReadPlan(false, 123), listOf(row("a", "Old")), { since, _ ->
            seen = since
            LibraryPage(listOf(item(title = "New", source = """{"id":"a"}"""), item(title = "b", source = """{"id":"b"}""")), null)
        })
        assertEquals(123L, seen)
        assertEquals(listOf("New", "b"), rows.map { it.track.title })
    }

    @Test fun `readLibrary rethrows a page failure`() = runTest {
        assertFailsWith<IllegalStateException> {
            PluginLibrary.readLibrary("plex", LibraryReadPlan(true, null), emptyList(), { _, _ -> throw IllegalStateException("HTTP 500") })
        }
    }

    @Test fun `readLibrary stops after maxPages and throws`() = runTest {
        val e = assertFailsWith<IllegalStateException> {
            PluginLibrary.readLibrary("plex", LibraryReadPlan(true, null), emptyList(), { _, _ -> LibraryPage(emptyList(), "again") }, maxPages = 3)
        }
        assertTrue(e.message!!.contains("stopped after 3 pages"))
    }

    @Test fun `parseLibraryPage reads items and the cursor`() {
        val p = parseLibraryPage("""{"items":[{"title":"a"}],"next":"c2"}""")
        assertEquals(1, p.items.size)
        assertEquals("c2", p.next)
        assertNull(parseLibraryPage("""{"items":[],"next":null}""").next)
        assertEquals(0, parseLibraryPage("""{"items":[]}""").items.size)
    }

    @Test fun `parseLibraryPage throws on an unreadable answer`() {
        assertFailsWith<IllegalStateException> { parseLibraryPage("not json") }
        assertFailsWith<IllegalStateException> { parseLibraryPage("null") }
        assertFailsWith<IllegalStateException> { parseLibraryPage("[]") }
        assertFailsWith<IllegalStateException> { parseLibraryPage("{}") }
        assertFailsWith<IllegalStateException> { parseLibraryPage("""{"items":"x"}""") }
    }

    @Test fun `libraryRow drops every kind of credential field`() {
        val row = PluginLibrary.libraryRow("plex", item(source = """{"id":"1","note":"fine",
            "a":"https://h/x?u=jo&p=pw","b":"https://h/x?X-Plex-Token=T","c":"https://h/x?Password=z","d":"https://h/x?passwd=z",
            "e":"https://user:pass@h/x","f":"https://h/x?apiKey=K","myToken":"abc","dbPassword":"abc","clientSecret":"abc","apikeyHeader":"abc"}"""))!!
        assertEquals(setOf("id", "note"), row.source.pluginFields!!.keys)
    }
}
