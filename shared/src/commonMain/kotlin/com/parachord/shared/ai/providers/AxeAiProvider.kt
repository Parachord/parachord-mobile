package com.parachord.shared.ai.providers

import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.DjToolDefinition
import com.parachord.shared.ai.ToolCall
import com.parachord.shared.ai.jsonElementToMap
import com.parachord.shared.ai.mapToJsonElement
import com.parachord.shared.platform.Log
import com.parachord.shared.plugin.PluginFields
import com.parachord.shared.plugin.PluginManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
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

    override suspend fun chat(
        messages: List<ChatMessage>,
        tools: List<DjToolDefinition>,
        config: AiProviderConfig,
    ): AiChatResponse {
        val messagesJson = buildJsonArray {
            for (msg in messages) {
                add(buildJsonObject {
                    put("role", msg.role.name.lowercase())
                    put("content", msg.content)
                    val toolCalls = msg.toolCalls
                    if (toolCalls != null) {
                        put("toolCalls", buildJsonArray {
                            for (tc in toolCalls) {
                                add(buildJsonObject {
                                    put("id", tc.id)
                                    put("name", tc.name)
                                    put("arguments", mapToJsonElement(tc.arguments))
                                })
                            }
                        })
                    }
                    if (msg.toolCallId != null) put("toolCallId", msg.toolCallId)
                    if (msg.toolName != null) put("toolName", msg.toolName)
                })
            }
        }.toString()

        val toolsJson = buildJsonArray {
            for (tool in tools) {
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    tool.parameters?.let { params -> put("parameters", params) }
                })
            }
        }.toString()

        val resultJson = pluginManager.aiChat(id, messagesJson, toolsJson, configJson(config))
            ?: throw IllegalStateException("$name returned no response")

        return try {
            val result = json.parseToJsonElement(resultJson).jsonObject
            AiChatResponse(
                content = result["content"]?.jsonPrimitive?.contentOrNull ?: "",
                // A tool call's arguments are what makes it do anything: without
                // them the DJ's play/queue_add/search would run with nothing.
                toolCalls = result["toolCalls"]?.jsonArray?.map { tc ->
                    val obj = tc.jsonObject
                    ToolCall(
                        id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                        name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
                        arguments = obj["arguments"]?.let { jsonElementToMap(it) } ?: emptyMap(),
                    )
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse $name response: ${e.message}")
            // Treat the whole answer as text content (a plug-in that answered prose).
            AiChatResponse(content = resultJson)
        }
    }

    /**
     * The plug-in's model list: its `listModels(config)` answer, else the models
     * its manifest already carries — a `select`'s curated `options`, or a
     * `dynamic-select`'s `fallbackOptions` (desktop's render precedence).
     */
    suspend fun listModels(config: AiProviderConfig): List<String> {
        val field = PluginFields.modelField(
            pluginManager.plugins.value.firstOrNull { it.id == id }?.configFields.orEmpty(),
        ) ?: return emptyList()
        val fetched = PluginFields.parseModelOptions(pluginManager.listModels(id, configJson(config)))
        return PluginFields.options(field, fetched).map { it.value }
    }
}
