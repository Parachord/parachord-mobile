package com.parachord.shared.plugin

import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A plug-in's own on/off options (`settings.switches`, #992; desktop
 * `plugin-extras.js` → `switchesOf` / `switchOn` / `PluginSwitches`).
 */
class PluginSwitchesTest {

    private class FakeSecureStore : SecureTokenStore {
        val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    // Subsonic 0.7.0's two switches, as its manifest declares them.
    private val manifestSwitches = Json.parseToJsonElement(
        """
        {
          "reportPlays": { "label": "Report plays to your server", "hint": "Adds to its play counts.", "default": false },
          "sendPassword": { "label": "Send the password itself", "hint": "For servers that keep only a hash." }
        }
        """,
    )

    private fun subsonic() = PluginManager.PluginInfo(
        id = "subsonic", name = "Subsonic", version = "0.7.0",
        configFields = listOf(PluginManager.PluginConfigField("serverUrl", "text", "Server URL")),
        switches = PluginSwitches.parse(manifestSwitches),
    )

    private fun config(vararg plugins: PluginManager.PluginInfo): Pair<PluginUserConfig, FakeSecureStore> {
        val secure = FakeSecureStore()
        return PluginUserConfig(plugins = { plugins.toList() }, kv = KvStore(MapSettings()), secureStore = secure) to secure
    }

    @Test
    fun `parse keeps manifest order with labels and hints as given`() {
        val defs = PluginSwitches.parse(manifestSwitches)
        assertEquals(listOf("reportPlays", "sendPassword"), defs.map { it.key })
        assertEquals("Report plays to your server", defs[0].label)
        assertEquals("Adds to its play counts.", defs[0].hint)
        assertFalse(defs[1].default)
    }

    @Test
    fun `parse drops entries without a label and anything that isn't an object`() {
        val defs = PluginSwitches.parse(
            Json.parseToJsonElement("""{ "a": { "label": "  " }, "b": { "hint": "x" }, "c": "on", "d": { "label": "D", "default": true } }"""),
        )
        assertEquals(listOf("d"), defs.map { it.key })
        assertTrue(defs[0].default)
        assertTrue(PluginSwitches.parse(Json.parseToJsonElement("""[{ "label": "A" }]""")).isEmpty())
        assertTrue(PluginSwitches.parse(null).isEmpty())
    }

    @Test
    fun `a switch reads its default until a boolean is saved — off unless the default is true`() {
        val off = PluginSwitchDef("k", "K", "", default = false)
        val on = PluginSwitchDef("k", "K", "", default = true)
        assertFalse(PluginSwitches.isOn(off, null))
        assertTrue(PluginSwitches.isOn(on, null))
        assertTrue(PluginSwitches.isOn(off, JsonObject(mapOf("k" to JsonPrimitive(true)))))
        assertFalse(PluginSwitches.isOn(on, JsonObject(mapOf("k" to JsonPrimitive(false)))))
        // A string isn't a saved value: the plug-in reads `=== true`.
        assertFalse(PluginSwitches.isOn(off, JsonObject(mapOf("k" to JsonPrimitive("true")))))
    }

    @Test
    fun `turning a switch on saves a JSON boolean the plug-in receives in its config`() = runTest {
        val (userConfig, _) = config(subsonic())
        assertEquals(listOf(false, false), userConfig.switchRows("subsonic").map { it.on })

        userConfig.setSwitch("subsonic", "sendPassword", true)

        assertEquals(listOf(false, true), userConfig.switchRows("subsonic").map { it.on })
        val sent = Json.parseToJsonElement(userConfig.configJson("subsonic")).jsonObject
        assertEquals(JsonPrimitive(true), sent["sendPassword"])
        assertTrue(sent["sendPassword"] is JsonPrimitive && !(sent["sendPassword"] as JsonPrimitive).isString)
        // An unsaved switch isn't sent, as on desktop.
        assertNull(sent["reportPlays"])
        val viaProvider = Json.parseToJsonElement(userConfig.pluginConfigs().getValue("subsonic")).jsonObject
        assertEquals(JsonPrimitive(true), viaProvider["sendPassword"])

        userConfig.setSwitch("subsonic", "sendPassword", false)
        val off = Json.parseToJsonElement(userConfig.configJson("subsonic")).jsonObject
        assertEquals(JsonPrimitive(false), off["sendPassword"])
    }

    @Test
    fun `a key the manifest doesn't declare is never saved`() = runTest {
        val (userConfig, secure) = config(subsonic())
        userConfig.setSwitch("subsonic", "somethingElse", true)
        assertNull(secure.m[PluginUserConfig.savedKey("subsonic")])
    }

    @Test
    fun `a plug-in with no switches draws no rows`() = runTest {
        val (userConfig, _) = config(subsonic().copy(switches = emptyList()))
        assertTrue(userConfig.switchRows("subsonic").isEmpty())
    }

    @Test
    fun `a plug-in the app sets up itself gets only its switches from here`() = runTest {
        val spotify = PluginManager.PluginInfo(
            id = "spotify", name = "Spotify", version = "1.0",
            switches = listOf(PluginSwitchDef("lowData", "Use less data", "", default = false)),
        )
        val (userConfig, secure) = config(spotify)
        assertTrue(userConfig.pluginConfigs().isEmpty())
        // Something else saved beside it stays out of its config.
        secure.m[PluginUserConfig.savedKey("spotify")] = """{"other":"x"}"""
        userConfig.setSwitch("spotify", "lowData", true)
        assertEquals("""{"lowData":true}""", userConfig.pluginConfigs()["spotify"])
    }
}
