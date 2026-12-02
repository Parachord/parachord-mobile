package com.parachord.android.plugin

import com.parachord.shared.plugin.JsRuntime
import com.parachord.shared.plugin.PluginFileAccess
import com.parachord.shared.plugin.PluginManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the manifest parser makes of a `settings.configurable` field (#398): the
 * customllm plug-in's shape — a `select` with labelled options, a
 * `dynamic-select` that takes a typed id (`allowCustom`) with its own
 * `fallbackOptions`, and a password key — which the generic field editor draws
 * (shared `PluginFields`). The loader is a stub: only the manifest matters.
 */
class PluginFieldsManifestTest {

    private class FakeRuntime : JsRuntime {
        override val ready: StateFlow<Boolean> = MutableStateFlow(true)
        override suspend fun initialize() {}
        override fun teardown() {}
        /** The loader's promise resolved: `loadResolver` parsed the `.axe`. */
        override suspend fun evaluate(script: String): String? =
            if (script.trim() == "window.__lastPluginResult") "\"ok\"" else null
    }

    /** customllm's manifest as the marketplace ships it (1.1.6, `mobile` on). */
    private val customLlm = """
    {
      "manifest": {
        "id": "customllm",
        "name": "Custom LLM",
        "type": "meta-service",
        "version": "1.1.6",
        "icon": "plug",
        "color": "#8b5cf6",
        "author": "Parachord Team",
        "description": "Use your own AI server"
      },
      "capabilities": { "generate": true, "chat": true, "mobile": true },
      "settings": {
        "requiresAuth": false,
        "authType": "none",
        "configurable": {
          "apiKey": {
            "type": "password",
            "label": "API key",
            "placeholder": "sk-… (optional)"
          },
          "api": {
            "type": "select",
            "label": "API",
            "options": [
              { "value": "openai", "label": "OpenAI-compatible (chat/completions)" },
              { "value": "anthropic", "label": "Anthropic (messages)" }
            ],
            "default": "openai"
          },
          "baseUrl": {
            "type": "text",
            "label": "Base URL",
            "placeholder": "http://localhost:1234/v1"
          },
          "model": {
            "type": "dynamic-select",
            "allowCustom": true,
            "label": "Model",
            "default": "",
            "fallbackOptions": []
          },
          "maxTokens": {
            "type": "text",
            "label": "Max tokens (optional)"
          },
          "reasoningEffort": {
            "type": "select",
            "label": "Reasoning",
            "options": [ { "value": "off", "label": "Off" }, { "value": "auto", "label": "Auto" } ],
            "default": "auto"
          }
        }
      },
      "implementation": { "chat": "function () {}", "generate": "function () {}" }
    }
    """.trimIndent()

    private fun manager(vararg axe: Pair<String, String>): PluginManager {
        val files = mockk<PluginFileAccess>(relaxed = true) {
            every { listBundledPlugins() } returns emptyList()
            every { listCachedPlugins() } returns axe.map { it.first }
            every { readCachedPlugin(any()) } answers {
                axe.first { it.first == firstArg<String>() }.second
            }
        }
        return PluginManager(files, FakeRuntime(), appVersion = "0.9.15", platform = "android")
    }

    @Test
    fun `a select carries its labelled options and its default`() = runBlocking {
        val pm = manager("customllm.axe" to customLlm)
        pm.ensureInitialized()
        val plugin = pm.plugins.value.first { it.id == "customllm" }
        val api = plugin.configFields.first { it.key == "api" }
        assertEquals("select", api.type)
        assertEquals("openai", api.defaultValue)
        assertTrue(api.hasDefault)
        assertEquals(listOf("openai", "anthropic"), api.options.map { it.value })
        assertEquals("OpenAI-compatible (chat/completions)", api.options.first().label)
        // A chat/generate meta-service the sheet switches with config.enabled.
        assertTrue(com.parachord.shared.plugin.PluginFields.isAiService(plugin))
        assertTrue(com.parachord.shared.plugin.PluginFields.usesAiSwitch(plugin))
        assertEquals(false, plugin.requiresAuth)
    }

    @Test
    fun `a dynamic-select that allows a typed id is read as one`() = runBlocking {
        val pm = manager("customllm.axe" to customLlm)
        pm.ensureInitialized()
        val plugin = pm.plugins.value.first { it.id == "customllm" }
        val model = plugin.configFields.first { it.key == "model" }
        assertEquals("dynamic-select", model.type)
        assertTrue(model.allowCustom)
        assertEquals(emptyList<PluginManager.PluginConfigOption>(), model.fallbackOptions)
        // Its choices come from the plug-in's listModels, not the manifest.
        assertEquals("model", com.parachord.shared.plugin.PluginFields.modelField(plugin.configFields)?.key)
        // The password key is what "Add your API key below first" names.
        assertEquals("apiKey", com.parachord.shared.plugin.PluginFields.authFieldKey(plugin.configFields))
    }
}
