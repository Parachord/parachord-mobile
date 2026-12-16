package com.parachord.android.plugin

import com.parachord.shared.plugin.PluginFields
import com.parachord.shared.plugin.PluginManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `PluginFields.fallbackAiModelOptions` is what an AI provider's model picker
 * shows before its `.axe` plugin loads. It copies the bundled plugin's model
 * `fallbackOptions`, so the picker doesn't change when the plugin arrives.
 * This fails when a bundled plugin's list changes and the shared copy doesn't
 * (#969 shipped ChatGPT and Ollama lists that had already drifted).
 */
class AiFallbackModelsTest {

    // Gradle runs unit tests from the app module's directory.
    private val plugins = File("src/main/assets/plugins")

    private fun manifestFallback(id: String): List<PluginManager.PluginConfigOption> {
        val axe = Json.parseToJsonElement(File(plugins, "$id.axe").readText()).jsonObject
        val model = axe["settings"]?.jsonObject?.get("configurable")?.jsonObject?.get("model") as? JsonObject
            ?: error("$id.axe has no model setting")
        val options = (model["fallbackOptions"] ?: model["options"])?.jsonArray
            ?: error("$id.axe's model setting has no fallbackOptions")
        return options.map {
            val o = it.jsonObject
            val value = o.getValue("value").jsonPrimitive.content
            PluginManager.PluginConfigOption(value, o["label"]?.jsonPrimitive?.content ?: value)
        }
    }

    @Test
    fun `the shared fallback model lists match the bundled plugins`() {
        for (id in listOf("chatgpt", "claude", "gemini", "ollama")) {
            val expected = manifestFallback(id)
            assertTrue("$id.axe lists no fallback models", expected.isNotEmpty())
            assertEquals("$id fallback models differ from $id.axe", expected, PluginFields.fallbackAiModelOptions(id))
        }
    }
}
