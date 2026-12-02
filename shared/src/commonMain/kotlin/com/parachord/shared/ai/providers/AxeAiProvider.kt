package com.parachord.shared.ai.providers

import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.DjToolDefinition
import com.parachord.shared.platform.Log
import com.parachord.shared.plugin.PluginManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val TAG = "AxeAiProvider"

/**
 * An `.axe` AI provider, run through [PluginManager]: any marketplace plug-in
 * with `capabilities.chat` / `generate` (customllm, ollama, a future one) joins
 * the same tool-call loop the native providers run in, on both apps.
 *
 * Nothing about a service is reimplemented here — the plug-in owns its endpoint,
 * its dialect and its model list; this is the host glue that converts the shared
 * message/tool shapes and hands over the plug-in's config.
 *
 * [configJson] is how the plug-in is configured: the plug-in's own stored
 * settings when it edits them in its sheet (shared `PluginUserConfig.aiConfig`,
 * desktop's `metaServiceConfigs[id]`), else the app's API key and model for the
 * provider. The plug-in decides what it needs.
 */
class AxeAiProvider(
    override val id: String,
    override val name: String,
    private val pluginManager: PluginManager,
    private val configJson: suspend (AiProviderConfig) -> String,
) : AiChatProvider {

    private val json = Json { ignoreUnknownKeys = true }

    /** Its endpoint's errors are its own to describe (a missing base URL, a 404 path). */
    override val describesOwnErrors: Boolean = true

    override suspend fun chat(
        messages: List<ChatMessage>,
        tools: List<DjToolDefinition>,
        config: AiProviderConfig,
    ): AiChatResponse {
        // Desktop's plug-in messages: flat `tool_calls` the plug-in wraps into
        // its endpoint's own body. OpenAI's nested `function` object here would
        // cost it `name` and `arguments`, and the endpoint would reject the turn.
        val messagesJson = pluginMessages(messages, json).toString()

        val toolsJson = buildJsonArray {
            for (tool in tools) {
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    tool.parameters?.let { params -> put("parameters", params) }
                })
            }
        }.toString()

        val resultJson = try {
            pluginManager.aiChat(id, messagesJson, toolsJson, configJson(config))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The host prefixes its poll's failures; the plug-in's own words are
            // what the person needs ("Set a Base URL first").
            throw IllegalStateException(
                e.message.orEmpty().removePrefix("Plugin call failed: ").trim()
                    .ifBlank { "$name didn't answer." },
            )
        } ?: throw IllegalStateException("$name returned no response")

        return try {
            val result = json.parseToJsonElement(resultJson).jsonObject
            AiChatResponse(
                content = result["content"]?.jsonPrimitive?.contentOrNull ?: "",
                // A tool call's arguments are what makes it do anything: without
                // them the DJ's play/queue_add/search would run with nothing.
                // Both reply shapes are read (`toolCalls` and OpenAI's `tool_calls`).
                toolCalls = toolCallsFromReply(result),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse $name response: ${e.message}")
            // Treat the whole answer as text content (a plug-in that answered prose).
            AiChatResponse(content = resultJson)
        }
    }
}
