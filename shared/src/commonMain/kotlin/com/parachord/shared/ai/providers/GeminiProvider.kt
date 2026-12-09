package com.parachord.shared.ai.providers

import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiProviderHttpException
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.DjToolDefinition
import com.parachord.shared.ai.ToolCall
import com.parachord.shared.ai.jsonElementToMap
import com.parachord.shared.ai.mapToJsonElement
import com.parachord.shared.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.plugins.retry
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Google Gemini provider using Google AI API.
 * Mirrors desktop's gemini.axe chat implementation.
 *
 * Key differences:
 * - API key in the `x-goog-api-key` header
 * - System prompt as `system_instruction`
 * - Roles: `user`/`model` only (not `assistant`, never `function`)
 * - Tool calls as `functionCall` parts, results as `functionResponse` parts of
 *   one `user` turn ([geminiContents])
 *
 * Migrated from OkHttp to the shared Ktor HttpClient. The shared client
 * already runs with a 60s `requestTimeoutMillis` (see HttpClientFactory)
 * which covers the long AI generation latencies — no per-request timeout
 * override needed.
 */
class GeminiProvider(
    private val httpClient: HttpClient,
    private val json: Json,
) : AiChatProvider {

    override val id = "gemini"
    override val name = "Google Gemini"

    override suspend fun chat(
        messages: List<ChatMessage>,
        tools: List<DjToolDefinition>,
        config: AiProviderConfig,
    ): AiChatResponse {
        if (config.apiKey.isBlank()) throw Exception("Google AI API key not configured")

        val model = config.model.ifBlank { "gemini-2.5-flash" }

        val (systemInstruction, contents) = geminiContents(messages, json)

        // Convert tools to Gemini format
        val geminiTools = buildJsonArray {
            add(buildJsonObject {
                put("functionDeclarations", buildJsonArray {
                    for (tool in tools) {
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            tool.parameters?.let { put("parameters", it) }
                        })
                    }
                })
            })
        }

        // Detect if the system prompt requests JSON-only output and enable structured output mode
        val wantsJson = messages.any { it.role == ChatRole.SYSTEM && it.content.contains("JSON", ignoreCase = true) && it.content.contains("no markdown", ignoreCase = true) }

        val body = buildJsonObject {
            put("contents", contents)
            put("generationConfig", buildJsonObject {
                put("temperature", 0.7)
                if (wantsJson && tools.isEmpty()) {
                    put("responseMimeType", "application/json")
                }
            })
            systemInstruction?.let { put("system_instruction", it) }
            if (tools.isNotEmpty()) put("tools", geminiTools)
        }

        // The key goes in a header, not the URL, so it can't reach a log line
        // or an error message that carries the URL.
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val response = httpClient.post(url) {
            // A billable request: never re-sent after a connection failure.
            retry { noRetry() }
            header("x-goog-api-key", config.apiKey)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(JsonElement.serializer(), body))
        }
        val responseBody = response.bodyAsText()

        if (!response.status.isSuccess()) {
            val errorData = try { json.parseToJsonElement(responseBody).jsonObject } catch (_: Exception) { null }
            val errorMsg = errorData?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.content
                ?: "Gemini API error: ${response.status.value}"
            throw AiProviderHttpException(
                providerId = id,
                status = response.status.value,
                providerMessage = errorMsg,
                message = errorMsg,
            )
        }

        val data = json.parseToJsonElement(responseBody).jsonObject

        // Check for prompt-level safety blocks (no candidates returned)
        val promptFeedback = data["promptFeedback"]?.jsonObject
        val blockReason = promptFeedback?.get("blockReason")?.jsonPrimitive?.content
        if (blockReason != null) {
            throw Exception("Gemini blocked the request: $blockReason")
        }

        val candidate = data["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw Exception("Gemini returned no response candidates")

        // Check candidate-level finish reason for safety blocks
        val finishReason = candidate["finishReason"]?.jsonPrimitive?.content
        if (finishReason == "SAFETY") {
            throw Exception("Gemini blocked the response due to safety filters")
        }

        val parts = candidate["content"]?.jsonObject?.get("parts")?.jsonArray ?: buildJsonArray {}

        return geminiResponse(parts)
    }
}

/**
 * The conversation as Gemini's `contents` (and the system prompt as its
 * `system_instruction`), desktop's `gemini.axe` 2.3.6 shape (parachord#1764):
 *
 * - Only the `user` and `model` roles. Gemini refuses `function` ("Role
 *   'function' is not supported"), which broke every message after the first
 *   tool call (#962).
 * - An assistant turn is one `model` turn: its text part (only if non-blank),
 *   then one `functionCall` part per call, carrying the call's
 *   `thoughtSignature` when Gemini gave one. An assistant turn with neither
 *   text nor calls is skipped, never sent as an empty text part.
 * - The tool results that follow it are ONE `user` turn, one
 *   `functionResponse` part per result, in order.
 */
internal fun geminiContents(messages: List<ChatMessage>, json: Json): Pair<JsonElement?, JsonArray> {
    var systemInstruction: JsonElement? = null
    val contents = mutableListOf<JsonObject>()
    // The open user turn of tool results, appended to until another role comes.
    var toolResults: MutableList<JsonElement>? = null

    fun closeToolResults() {
        toolResults?.let { parts ->
            contents.add(buildJsonObject {
                put("role", "user")
                put("parts", JsonArray(parts))
            })
        }
        toolResults = null
    }

    for (msg in messages) {
        if (msg.role != ChatRole.TOOL) closeToolResults()
        when (msg.role) {
            ChatRole.SYSTEM -> {
                systemInstruction = buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", msg.content) })
                    })
                }
            }
            ChatRole.USER -> contents.add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", msg.content) })
                })
            })
            ChatRole.ASSISTANT -> {
                val calls = msg.toolCalls.orEmpty()
                if (msg.content.isBlank() && calls.isEmpty()) continue
                contents.add(buildJsonObject {
                    put("role", "model")
                    put("parts", buildJsonArray {
                        if (msg.content.isNotBlank()) {
                            add(buildJsonObject { put("text", msg.content) })
                        }
                        // Echo the calls back in order: for parallel calls Gemini
                        // puts the signature on the first one only.
                        for (call in calls) {
                            add(buildJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("name", call.name)
                                    put("args", mapToJsonElement(call.arguments))
                                })
                                call.thoughtSignature?.let { put("thoughtSignature", it) }
                            })
                        }
                    })
                })
            }
            ChatRole.TOOL -> {
                val parts = toolResults ?: mutableListOf<JsonElement>().also { toolResults = it }
                parts.add(buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("name", msg.toolName ?: msg.toolCallId ?: "")
                        put("response", buildJsonObject {
                            // The result as JSON when it is; else wrapped as a string.
                            val parsed = try {
                                json.parseToJsonElement(msg.content)
                            } catch (_: Exception) {
                                buildJsonObject { put("result", msg.content) }
                            }
                            put("content", parsed)
                        })
                    })
                })
            }
        }
    }
    closeToolResults()
    return systemInstruction to JsonArray(contents)
}

/**
 * A candidate's parts as the reply: its text, and a [ToolCall] per
 * `functionCall` part, keeping the part's `thoughtSignature` so it goes back
 * on the same call next time (Gemini 3 refuses a history without it).
 */
internal fun geminiResponse(parts: JsonArray): AiChatResponse {
    var content = ""
    val toolCalls = mutableListOf<ToolCall>()
    for (part in parts) {
        val partObj = part.jsonObject
        partObj["text"]?.jsonPrimitive?.content?.let { content += it }
        partObj["functionCall"]?.jsonObject?.let { fc ->
            toolCalls.add(ToolCall(
                id = "call_${currentTimeMillis()}_${toolCalls.size}",
                name = fc["name"]?.jsonPrimitive?.content ?: "",
                arguments = jsonElementToMap(fc["args"] ?: buildJsonObject {}),
                thoughtSignature = partObj["thoughtSignature"]?.jsonPrimitive?.content,
            ))
        }
    }
    return AiChatResponse(content = content, toolCalls = toolCalls.takeIf { it.isNotEmpty() })
}
