package com.parachord.shared.ai

import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUserConfig
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which `.axe` AI providers a chat offers, and whether each can answer
 * ([AiPluginProviders], #398). One rule for both apps: a plug-in that edits its
 * own settings follows its sheet's Enable switch (desktop's `config.enabled`), a
 * plug-in the app configures itself is available once the app has its key, and a
 * `generate`-only plug-in is never offered as a chat provider.
 */
class AiPluginProvidersTest {

    private class FakeSecureStore : SecureTokenStore {
        val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private fun plugin(
        id: String,
        chat: Boolean = true,
        generate: Boolean = true,
        fields: List<PluginManager.PluginConfigField> = emptyList(),
        type: String = "meta-service",
    ) = PluginManager.PluginInfo(
        id = id, name = id, version = "1.0.0", type = type,
        capabilities = buildMap {
            if (chat) put("chat", true)
            if (generate) put("generate", true)
        },
        configFields = fields,
    )

    private val customLlm = plugin(
        "customllm",
        fields = listOf(
            PluginManager.PluginConfigField("apiKey", "password", "API key"),
            PluginManager.PluginConfigField("baseUrl", "text", "Base URL"),
            PluginManager.PluginConfigField("model", "dynamic-select", "Model", allowCustom = true),
        ),
    )
    private val generateOnly = plugin("playlistwriter", chat = false, generate = true)
    private val subsonic = plugin("subsonic", chat = false, generate = false, type = "resolver")

    private fun userConfig(plugins: List<PluginManager.PluginInfo>): PluginUserConfig =
        PluginUserConfig({ plugins }, KvStore(MapSettings()), FakeSecureStore())

    @Test
    fun `the native three are never listed twice — and a generate-only plug-in is no chat provider`() {
        val candidates = AiPluginProviders.candidates(
            listOf(
                plugin("chatgpt"), plugin("claude"), plugin("gemini"),
                customLlm, generateOnly, subsonic, plugin("lastfm", chat = false, generate = false),
            ),
        )
        assertEquals(listOf("customllm"), candidates.map { it.id })
    }

    @Test
    fun `a plug-in with its own settings can answer only when its sheet switched it on`() = runTest {
        val config = userConfig(listOf(customLlm))
        // Nothing saved: off. The app's key for it doesn't count.
        assertFalse(AiPluginProviders.isAvailable(customLlm, config, appApiKey = "sk-app"))
        // Set up but never switched on: still off — a base URL is not consent.
        config.save("customllm", mapOf("baseUrl" to "http://localhost:1234/v1", "apiKey" to "sk-own"))
        assertFalse(AiPluginProviders.isAvailable(customLlm, config, appApiKey = "sk-app"))
        // The switch is the whole gate, and it is the shared switch state's answer.
        config.setEnabled("customllm", true)
        assertTrue(AiPluginProviders.isAvailable(customLlm, config, appApiKey = "sk-app"))
        assertTrue(
            com.parachord.shared.plugin.PluginFields
                .aiServiceSwitchState(customLlm, config.configJson("customllm"))
                .checked,
        )
        config.setEnabled("customllm", false)
        assertFalse(AiPluginProviders.isAvailable(customLlm, config, appApiKey = null))
    }

    @Test
    fun `a plug-in the app configures itself is available once the app has its key`() = runTest {
        // ollama: the app's AI settings hold its key/model, its sheet is the app's.
        val ollama = plugin("ollama", generate = false)
        val config = userConfig(listOf(ollama))
        assertTrue(AiPluginProviders.isAvailable(ollama, config, appApiKey = "a-key"))
        assertFalse(AiPluginProviders.isAvailable(ollama, config, appApiKey = ""))
        assertFalse(AiPluginProviders.isAvailable(ollama, config, appApiKey = null))
    }
}
