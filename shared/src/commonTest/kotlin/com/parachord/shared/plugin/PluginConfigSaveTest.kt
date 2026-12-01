package com.parachord.shared.plugin

import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `this.host.saveConfig` (desktop parachord#1728): desktop's merge rule, the
 * host's own patch guard, where [PluginUserConfig.savePatch] keeps what a
 * plugin saves, and the answer sent back to JS.
 */
class PluginConfigSaveTest {

    private class FakeSecureStore : SecureTokenStore {
        val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private val plex = PluginManager.PluginInfo(id = "plex", name = "Plex", version = "0.5.1")
    private val subsonic = PluginManager.PluginInfo(
        id = "subsonic", name = "Subsonic", version = "0.3.3",
        configFields = listOf(
            PluginManager.PluginConfigField("username", "text", "Username"),
            PluginManager.PluginConfigField("password", "password", "Password"),
        ),
    )
    private val spotify = PluginManager.PluginInfo(id = "spotify", name = "Spotify", version = "1.0.0")

    private fun userConfig(saved: MutableList<String> = mutableListOf()): Triple<PluginUserConfig, MapSettings, FakeSecureStore> {
        val backing = MapSettings()
        val secure = FakeSecureStore()
        return Triple(
            PluginUserConfig(
                plugins = { listOf(plex, subsonic, spotify) },
                kv = KvStore(backing), secureStore = secure,
                onConfigSaved = { saved += it },
            ),
            backing, secure,
        )
    }

    // ── desktop's mergeConfigPatch vector ────────────────────────────

    @Test
    fun `a key replaces and null removes`() {
        val merged = mergeConfigPatch(obj("""{"a":1,"b":2,"c":3}"""), obj("""{"a":9,"b":null,"d":{"x":1}}"""))
        assertEquals(obj("""{"a":9,"c":3,"d":{"x":1}}"""), merged)
    }

    // ── the host's patch guard ───────────────────────────────────────

    @Test
    fun `anything but a plain JSON object is refused`() {
        for (bad in listOf("null", "\"x\"", "3", "[1]", "not json")) {
            assertFailsWith<PluginConfigSaveException>(bad) { parseConfigPatch(bad) }
        }
    }

    @Test
    fun `a prototype key anywhere is refused`() {
        assertFailsWith<PluginConfigSaveException> { parseConfigPatch("""{"__proto__":{"a":1}}""") }
        assertFailsWith<PluginConfigSaveException> { parseConfigPatch("""{"a":{"constructor":1}}""") }
        assertFailsWith<PluginConfigSaveException> { parseConfigPatch("""{"a":[{"prototype":1}]}""") }
    }

    @Test
    fun `a patch over 64 KB is refused`() {
        val big = "{\"a\":\"" + "x".repeat(SAVE_CONFIG_MAX_CHARS) + "\"}"
        assertFailsWith<PluginConfigSaveException> { parseConfigPatch(big) }
    }

    // ── where a save lands ───────────────────────────────────────────

    @Test
    fun `a sign-in token is kept in the secure store and reaches the plugin's config`() = runTest {
        val saved = mutableListOf<String>()
        val (config, backing, secure) = userConfig(saved)
        val answer = config.savePatch("plex", obj("""{"authToken":"tok","username":"jp","clientId":"c1"}"""))
        assertEquals(obj("""{"authToken":"tok","username":"jp","clientId":"c1"}"""), obj(answer))
        assertTrue(secure.m.getValue(PluginUserConfig.savedKey("plex")).contains("tok"))
        assertTrue(backing.keys.none { backing.getStringOrNull(it)?.contains("tok") == true })
        // A plugin with no declared fields now gets a config at all.
        assertEquals(obj(answer), obj(config.pluginConfigs().getValue("plex")))
        assertEquals(listOf("plex"), saved)
    }

    @Test
    fun `a later save merges into the stored settings — read fresh`() = runTest {
        val (config, _, _) = userConfig()
        config.savePatch("plex", obj("""{"authToken":"tok","username":"jp","clientId":"c1"}"""))
        config.pluginConfigs() // cached
        config.savePatch("plex", obj("""{"libraries":[{"serverId":"s1","key":"3"}]}"""))
        val after = obj(config.pluginConfigs().getValue("plex"))
        assertEquals(obj("""{"authToken":"tok","username":"jp","clientId":"c1","libraries":[{"serverId":"s1","key":"3"}]}"""), after)
    }

    @Test
    fun `sign-out's nulls remove the keys — and an empty result leaves nothing stored`() = runTest {
        val (config, _, secure) = userConfig()
        config.savePatch("plex", obj("""{"authToken":"tok","username":"jp"}"""))
        assertEquals("{}", config.savePatch("plex", obj("""{"authToken":null,"username":null,"libraries":null}""")))
        assertFalse(secure.m.containsKey(PluginUserConfig.savedKey("plex")))
        assertFalse(config.pluginConfigs().containsKey("plex"))
    }

    @Test
    fun `a declared field goes to that field's own store`() = runTest {
        val (config, backing, secure) = userConfig()
        config.savePatch("subsonic", obj("""{"username":"u","password":"p","extra":1}"""))
        assertEquals("""{"username":"u"}""", backing.getStringOrNull("plugin_config_subsonic"))
        assertEquals("p", secure.m[PluginUserConfig.secretKey("subsonic", "password")])
        assertEquals(obj("""{"extra":1,"username":"u","password":"p"}"""), obj(config.configJson("subsonic")))
        config.savePatch("subsonic", obj("""{"password":null}"""))
        assertFalse(secure.m.containsKey(PluginUserConfig.secretKey("subsonic", "password")))
    }

    @Test
    fun `a plugin the app sets up itself — or one not loaded — can't save`() = runTest {
        val (config, _, secure) = userConfig()
        assertFailsWith<PluginConfigSaveException> { config.savePatch("spotify", obj("""{"a":1}""")) }
        assertFailsWith<PluginConfigSaveException> { config.savePatch("nosuch", obj("""{"a":1}""")) }
        assertTrue(secure.m.isEmpty())
    }

    // ── the answer back to JS ────────────────────────────────────────

    @Test
    fun `the saved settings go back to the callback — a refusal its words`() = runTest {
        val scripts = mutableListOf<String>()
        val calls = PluginConfigJsCalls(
            scope = this,
            evaluate = { scripts += it },
            save = { id, patch -> if (id == "plex") patch else throw PluginConfigSaveException("nope") },
        )
        assertTrue(calls.call("sc1_9", "plex", """{"a":1}"""))
        assertTrue(calls.call("sc2_9", "spotify", """{"a":1}"""))
        assertFalse(calls.call("bad id'", "plex", "{}"))
        advanceUntilIdle()
        assertTrue(scripts.any { it.endsWith("['sc1_9'](true, {\"a\":1})") }, scripts.toString())
        assertTrue(scripts.any { it.endsWith("['sc2_9'](false, \"nope\")") }, scripts.toString())
        assertEquals(2, scripts.size)
    }
}
