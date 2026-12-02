package com.parachord.shared.loves

import com.parachord.shared.model.Track
import com.parachord.shared.resolver.ResolvedSource
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A plug-in's own loves (#861 step 2, desktop's `pluginLoveProvider` and `findLoveSource`). */
class PluginLoveProviderTest {
    private class FakeCalls(
        var configured: Boolean = true,
        var signedIn: Boolean = false,
        val config: Map<String, String> = mapOf("username" to "alice"),
        val known: List<ResolvedSource> = emptyList(),
        val searchAnswer: String? = null,
        val loveAnswer: String = """{"ok":true,"ref":"song-1"}""",
        val page: String = """{"items":[],"next":null}""",
    ) : PluginLoveCalls {
        val loved = mutableListOf<JsonObject>()
        val searched = mutableListOf<String>()
        override suspend fun isSignedIn(pluginId: String) = signedIn
        override suspend fun isConfigured(pluginId: String) = configured
        override suspend fun config(pluginId: String) = JsonObject(config.mapValues { JsonPrimitive(it.value) })
        override suspend fun loveTrack(pluginId: String, trackJson: String): String {
            loved += Json.parseToJsonElement(trackJson).jsonObject
            return loveAnswer
        }
        override suspend fun lovedPage(pluginId: String, cursorJson: String?, account: String) = page
        override suspend fun search(pluginId: String, query: String): String? { searched += query; return searchAnswer }
        override suspend fun knownSources(track: Track) = known
    }

    private val serviceId = LoveDescriptor("Love", LoveNeeds.SERVICE_ID, canImport = true)
    private val track = Track(id = "t", title = "Map Ref", artist = "Wire")

    private fun provider(calls: PluginLoveCalls, loves: LoveDescriptor = serviceId, hasPage: Boolean = true, hasSignedIn: Boolean = false) =
        PluginLoveProvider("subsonic", "Subsonic", loves, hasPage, hasSignedIn, calls)

    @Test fun `a verified source goes to the plugin as its own record`() = runTest {
        val calls = FakeCalls(known = listOf(ResolvedSource(url = "subsonic:track:42", sourceType = "stream", resolver = "subsonic", pluginTrackId = "42", confidence = 0.95)))
        val result = provider(calls).loveTrack(track)
        assertEquals(LoveResult.Loved("song-1"), result)
        val source = calls.loved.single()["sources"]!!.jsonObject["subsonic"]!!.jsonObject
        assertEquals("42", (source["subsonicId"] as JsonPrimitive).content)
        assertEquals(emptyList(), calls.searched)
    }

    @Test fun `a miss or a low confidence source falls back to the plugin search`() = runTest {
        val calls = FakeCalls(
            known = listOf(ResolvedSource(url = "x", sourceType = "stream", resolver = "subsonic", pluginTrackId = "9", confidence = 0.5)),
            searchAnswer = """[{"title":"Other","artist":"Someone","subsonicId":"1"},{"title":"Map Ref","artist":"Wire","subsonicId":"7"}]""",
        )
        provider(calls).loveTrack(track)
        assertEquals(listOf("Wire Map Ref"), calls.searched)
        val source = calls.loved.single()["sources"]!!.jsonObject["subsonic"]!!.jsonObject
        assertEquals("7", (source["subsonicId"] as JsonPrimitive).content)
    }

    @Test fun `no track on the service is no match and the plugin is not asked`() = runTest {
        val calls = FakeCalls(searchAnswer = """[{"title":"Other","artist":"Someone","subsonicId":"1"}]""")
        assertEquals(LoveResult.NoMatch, provider(calls).loveTrack(track))
        assertEquals(emptyList(), calls.loved)
    }

    @Test fun `anything but ok true reads as no match`() = runTest {
        val calls = FakeCalls(loveAnswer = """{"ok":false,"reason":"no-match"}""")
        assertEquals(LoveResult.NoMatch, provider(calls, loves = serviceId.copy(needs = LoveNeeds.NAME)).loveTrack(track))
        assertTrue(calls.loved.single()["sources"] == null)
    }

    @Test fun `signed in is set up unless the plugin can say`() = runTest {
        assertEquals(true, provider(FakeCalls(configured = true)).isSignedIn())
        assertEquals(false, provider(FakeCalls(configured = true, signedIn = false), hasSignedIn = true).isSignedIn())
        val state = provider(FakeCalls(configured = false)).rowState()
        assertEquals(LoveRowState(false, false, "Set up Subsonic first", "Set up Subsonic first", "Not set up"), state)
    }

    @Test fun `the import reads the configured username`() = runTest {
        assertEquals("alice", provider(FakeCalls()).importAccount())
        assertEquals("subsonic", provider(FakeCalls(config = emptyMap())).importAccount())
        assertNull(provider(FakeCalls(configured = false)).importAccount())
    }

    @Test fun `a plugin with no loved page cannot import`() {
        assertEquals(false, provider(FakeCalls(), hasPage = false).loves.canImport)
    }

    @Test fun `a page keeps each love source and its cursor as JSON`() = runTest {
        val calls = FakeCalls(page = """{"items":[{"artist":"Wire","title":"Map Ref","lovedAt":1700000000,"source":{"subsonicId":"7"}},{"title":"no artist"}],"total":2,"next":{"offset":50}}""")
        val page = provider(calls).getLovedPage(null, "alice")
        assertEquals(1, page.loves.size)
        assertEquals(1, page.skipped)
        assertEquals("subsonic", page.loves[0].service)
        assertEquals("7", (page.loves[0].source!!["subsonicId"] as JsonPrimitive).content)
        assertEquals("""{"offset":50}""", page.next)
    }

    @Test fun `the manifest descriptor is validated`() {
        fun d(s: String) = loveDescriptor(Json.parseToJsonElement(s))
        assertEquals(LoveDescriptor("Love", LoveNeeds.SERVICE_ID, true, null), d("""{"contract":1,"verb":"Love","needs":"serviceId","canImport":true}"""))
        assertEquals(LoveDescriptor("Favorite", LoveNeeds.MBID, false, 50), d("""{"contract":1,"verb":" Favorite ","needs":"mbid","pageSize":50}"""))
        assertNull(d("""{"contract":2,"verb":"Love","needs":"mbid"}"""))
        assertNull(d("""{"contract":1,"verb":"","needs":"mbid"}"""))
        assertNull(d("""{"contract":1,"verb":"Love","needs":"isrc"}"""))
        assertNull(loveDescriptor(null))
    }

    @Test fun `a built-in provider wins over a plugin with its id`() {
        val builtIn = object : LoveProvider by provider(FakeCalls()) { override val id = "lastfm" }
        val plugin = PluginLoveProvider("lastfm", "Last.fm axe", serviceId, true, false, FakeCalls())
        val subsonic = provider(FakeCalls())
        val service = LovesService(
            builtIn = listOf(builtIn),
            settingsStore = com.parachord.shared.settings.SettingsStore(
                object : com.parachord.shared.store.SecureTokenStore {
                    override fun get(key: String): String? = null
                    override fun set(key: String, value: String) {}
                    override fun remove(key: String) {}
                    override fun contains(key: String) = false
                    override fun keys(): Set<String> = emptySet()
                    override fun observe(key: String) = kotlinx.coroutines.flow.flowOf<String?>(null)
                },
                com.parachord.shared.store.KvStore(com.russhwolf.settings.MapSettings()),
            ),
            tombstones = com.parachord.shared.sync.TrackTombstoneService(object : com.parachord.shared.sync.TombstoneStore {
                override fun read() = mutableMapOf<String, MutableMap<String, com.parachord.shared.sync.Tombstone>>()
                override fun write(data: Map<String, Map<String, com.parachord.shared.sync.Tombstone>>) {}
            }),
            lovedTracks = { emptyList() },
            insertImported = { emptyList() },
            pluginProviders = { listOf(plugin, subsonic) },
        )
        assertEquals(listOf("lastfm", "subsonic"), service.providers.map { it.id })
        assertTrue(service.providers.first() === builtIn)
    }

    private val favorite = LoveDescriptor("Favorite", LoveNeeds.SERVICE_ID, canImport = false)

    private fun appleMusic(calls: PluginLoveCalls) =
        PluginLoveProvider("applemusic", "Apple Music", favorite, hasLovedPage = false, hasIsSignedIn = true, calls = calls)

    @Test fun `a native Apple Music source goes to the plugin as appleMusicId`() = runTest {
        val calls = FakeCalls(known = listOf(ResolvedSource(url = "https://music.apple.com/x", sourceType = "applemusic", resolver = "applemusic", appleMusicId = "907242702", confidence = 0.95)))
        assertEquals(LoveResult.Loved("song-1"), appleMusic(calls).loveTrack(track))
        val source = calls.loved.single()["sources"]!!.jsonObject["applemusic"]!!.jsonObject
        assertEquals("907242702", (source["appleMusicId"] as JsonPrimitive).content)
        assertEquals(emptyList(), calls.searched)
    }

    @Test fun `the catalog id a saved track carries needs no search`() = runTest {
        val calls = FakeCalls()
        appleMusic(calls).loveTrack(track.copy(appleMusicId = "1440"))
        val source = calls.loved.single()["sources"]!!.jsonObject["applemusic"]!!.jsonObject
        assertEquals("1440", (source["appleMusicId"] as JsonPrimitive).content)
        assertEquals(emptyList(), calls.searched)
    }

    @Test fun `a library id is no stored source and the plugin search decides`() = runTest {
        val calls = FakeCalls(searchAnswer = "[]")
        assertEquals(LoveResult.NoMatch, appleMusic(calls).loveTrack(track.copy(appleMusicId = "i.7PJNN4mfXlD68R")))
        assertEquals(listOf("Wire Map Ref"), calls.searched)
    }

    @Test fun `Apple Music reads the sign in its plugin reports and never imports`() = runTest {
        assertEquals(false, appleMusic(FakeCalls(signedIn = false)).rowState().signedIn)
        assertEquals(true, appleMusic(FakeCalls(signedIn = true)).rowState().signedIn)
        assertEquals(false, appleMusic(FakeCalls()).loves.canImport)
    }
}
