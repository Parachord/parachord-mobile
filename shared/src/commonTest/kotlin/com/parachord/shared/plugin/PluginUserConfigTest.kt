package com.parachord.shared.plugin

import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [PluginUserConfig]: a plugin's `settings.configurable` fields — where each
 * value lives (text in the plain store, passwords in the secure one), the
 * `config` JSON the plugin receives, and the post-save refresh.
 */
class PluginUserConfigTest {

    private class FakeSecureStore : SecureTokenStore {
        val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private val serverUrlField = PluginManager.PluginConfigField("serverUrl", "text", "Server URL", description = "Base URL")
    private val usernameField = PluginManager.PluginConfigField("username", "text", "Username")
    private val passwordField = PluginManager.PluginConfigField("password", "password", "Password")

    private fun config(plugins: () -> List<PluginManager.PluginInfo>): Triple<PluginUserConfig, MapSettings, FakeSecureStore> {
        val backing = MapSettings()
        val secure = FakeSecureStore()
        return Triple(PluginUserConfig(plugins = plugins, kv = KvStore(backing), secureStore = secure), backing, secure)
    }

    private fun subsonicPlugin() = PluginManager.PluginInfo(
        id = "subsonic", name = "Subsonic", version = "0.3.3",
        configFields = listOf(serverUrlField, usernameField, passwordField),
        requiresAuth = true,
    )

    @Test
    fun `save splits text from passwords across the two stores`() = runTest {
        val (userConfig, backing, secure) = config { listOf(subsonicPlugin()) }
        userConfig.save(
            "subsonic",
            mapOf("serverUrl" to "https://nav.example", "username" to "test", "password" to "hunter2"),
        )
        // Text fields land in the plain KvStore as JSON…
        assertEquals(
            """{"serverUrl":"https://nav.example","username":"test"}""",
            backing.getStringOrNull("plugin_config_subsonic"),
        )
        // …and the password only in the secure store.
        assertEquals("hunter2", secure.m[PluginUserConfig.secretKey("subsonic", "password")])
        assertTrue("password" !in backing.keys)
    }

    @Test
    fun `a blank password clears the secret — a blank text field is dropped`() = runTest {
        val (userConfig, backing, secure) = config { listOf(subsonicPlugin()) }
        userConfig.save("subsonic", mapOf("serverUrl" to "https://nav.example", "username" to "test", "password" to "hunter2"))
        userConfig.save("subsonic", mapOf("serverUrl" to "", "username" to "test", "password" to ""))
        assertEquals("""{"username":"test"}""", backing.getStringOrNull("plugin_config_subsonic"))
        assertEquals(null, secure.m[PluginUserConfig.secretKey("subsonic", "password")])
    }

    @Test
    fun `the plugin's config JSON omits unset fields and hides nothing set`() = runTest {
        val (userConfig, _, secure) = config { listOf(subsonicPlugin()) }
        assertEquals("{}", userConfig.configJson("subsonic"))
        userConfig.save("subsonic", mapOf("serverUrl" to "https://nav.example", "username" to "test", "password" to "hunter2"))
        assertEquals(
            """{"serverUrl":"https://nav.example","username":"test","password":"hunter2"}""",
            userConfig.configJson("subsonic"),
        )
        // The password round-trips from the secure store.
        assertEquals("hunter2", secure.m[PluginUserConfig.secretKey("subsonic", "password")])
    }

    @Test
    fun `pluginConfigs covers only plugins with configurable fields`() = runTest {
        val plain = PluginManager.PluginInfo(id = "lastfm", name = "Last.fm", version = "1.0")
        val (userConfig, _, _) = config { listOf(subsonicPlugin(), plain) }
        userConfig.save("subsonic", mapOf("serverUrl" to "https://nav.example", "username" to "test", "password" to "hunter2"))
        assertEquals(setOf("subsonic"), userConfig.pluginConfigs().keys)
    }

    @Test
    fun `saving fires the refresh hook — unknown fields never reach a store`() = runTest {
        val saved = mutableListOf<String>()
        val backing = MapSettings()
        val userConfig = PluginUserConfig(
            plugins = { listOf(subsonicPlugin()) },
            kv = KvStore(backing),
            secureStore = FakeSecureStore(),
            onConfigSaved = { saved.add(it) },
        )
        userConfig.save("subsonic", mapOf("serverUrl" to "https://nav.example", "hackerKey" to "nope"))
        assertEquals(listOf("subsonic"), saved)
        assertEquals("""{"serverUrl":"https://nav.example"}""", backing.getStringOrNull("plugin_config_subsonic"))
    }

    private fun hostPlugin(id: String) = PluginManager.PluginInfo(
        id = id, name = id, version = "1.0",
        configFields = listOf(usernameField, PluginManager.PluginConfigField("apiKey", "text", "API key")),
        requiresAuth = true,
    )

    @Test
    fun `plugins the app sets up itself get no generic config — their own config isn't overwritten`() = runTest {
        val ids = listOf("lastfm", "listenbrainz", "soundcloud", "spotify", "applemusic", "chatgpt", "ticketmaster")
        val (userConfig, _, _) = config { ids.map { hostPlugin(it) } + subsonicPlugin() }
        // Only Subsonic, which has no settings screen of its own.
        assertEquals(setOf("subsonic"), userConfig.pluginConfigs().keys)
    }

    // ── The generic editor's values, the AI switch and the AI call (#398) ──

    private val dialectField = PluginManager.PluginConfigField(
        "api", "select", "API", defaultValue = "openai", hasDefault = true,
        options = listOf(
            PluginManager.PluginConfigOption("openai", "OpenAI-compatible"),
            PluginManager.PluginConfigOption("anthropic", "Anthropic"),
        ),
    )
    private val aiKeyField = PluginManager.PluginConfigField("apiKey", "password", "API key")

    private fun customLlm() = PluginManager.PluginInfo(
        id = "customllm", name = "Custom LLM", version = "1.1.6", type = "meta-service",
        capabilities = mapOf("chat" to true, "generate" to true),
        configFields = listOf(aiKeyField, dialectField),
    )

    @Test
    fun `the editor shows the manifest's default until something is saved`() = runTest {
        val (userConfig, _, _) = config { listOf(customLlm()) }
        assertEquals("openai", userConfig.editorValue("customllm", dialectField))
        assertEquals("", userConfig.editorValue("customllm", aiKeyField))
        userConfig.save("customllm", mapOf("api" to "anthropic"))
        assertEquals("anthropic", userConfig.editorValue("customllm", dialectField))
        // The config still carries only what was saved: the plugin's own
        // fallback for a key it never got is unchanged behaviour.
        assertEquals("""{"api":"anthropic"}""", userConfig.configJson("customllm"))
    }

    @Test
    fun `the AI switch is stored as the plugin config's enabled — and is part of that config`() = runTest {
        val (userConfig, backing, secure) = config { listOf(customLlm()) }
        assertEquals(null, userConfig.enabledFlag("customllm"))
        userConfig.setEnabled("customllm", true)
        assertEquals(true, userConfig.enabledFlag("customllm"))
        // Not a field of its own: it never lands in the plain text store.
        assertEquals(null, backing.getStringOrNull("plugin_config_customllm"))
        assertTrue(secure.m[PluginUserConfig.savedKey("customllm")]!!.contains("\"enabled\":true"))
        // Part of the config the plugin is called with, as desktop's is.
        assertEquals("""{"enabled":true}""", userConfig.configJson("customllm"))
        userConfig.save("customllm", mapOf("api" to "anthropic"))
        assertEquals(true, userConfig.configJson("customllm").contains("\"enabled\":true"))
        assertEquals(true, userConfig.configJson("customllm").contains("\"api\":\"anthropic\""))
        userConfig.setEnabled("customllm", false)
        assertEquals(false, userConfig.enabledFlag("customllm"))
        assertEquals(true, userConfig.configJson("customllm").contains("\"enabled\":false"))
    }

    @Test
    fun `an AI call carries the plugin's own settings`() = runTest {
        val (userConfig, _, _) = config { listOf(customLlm()) }
        userConfig.save("customllm", mapOf("api" to "anthropic", "apiKey" to "sk-own"))
        // Its own settings, never the app's: the app has no key for it. (Key
        // order is the store's, so compare the objects.)
        assertEquals(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"api":"anthropic","apiKey":"sk-own"}"""),
            kotlinx.serialization.json.Json.parseToJsonElement(
                userConfig.aiConfig("customllm", apiKey = "sk-app", model = "gpt-4o-mini"),
            ),
        )
        // A plugin the app sets up itself has no fields: the app's values are the config.
        val (hostConfig, _, _) = config { listOf(hostPlugin("ollama")) }
        assertEquals(
            """{"apiKey":"sk-app","model":"llama3.1"}""",
            hostConfig.aiConfig("ollama", apiKey = "sk-app", model = "llama3.1"),
        )
    }

    @Test
    fun `the generic editor is only for plugins without their own settings`() {
        assertTrue(PluginUserConfig.usesGenericSettings("subsonic"))
        for (id in listOf("lastfm", "listenbrainz", "librefm", "soundcloud", "spotify", "applemusic",
            "localfiles", "discogs", "wikipedia", "chatgpt", "claude", "gemini",
            "ticketmaster", "seatgeek", "bandsintown", "songkick")) {
            assertTrue(!PluginUserConfig.usesGenericSettings(id), id)
        }
    }

    @Test
    fun `aiRevision bumps only for AI plugin config and switch writes`() = runTest {
        val (userConfig, _, _) = config { listOf(subsonicPlugin(), customLlm()) }
        assertEquals(0L, userConfig.revision.value)
        assertEquals(0L, userConfig.aiRevision.value)

        // Non-AI plugin writes advance revision but leave aiRevision unchanged.
        userConfig.save("subsonic", mapOf("serverUrl" to "https://nav.example"))
        assertEquals(1L, userConfig.revision.value)
        assertEquals(0L, userConfig.aiRevision.value)

        // AI plugin saves and enable switches advance both.
        userConfig.save("customllm", mapOf("api" to "anthropic"))
        assertEquals(2L, userConfig.revision.value)
        assertEquals(1L, userConfig.aiRevision.value)

        userConfig.setEnabled("customllm", true)
        assertEquals(3L, userConfig.revision.value)
        assertEquals(2L, userConfig.aiRevision.value)
    }
}
