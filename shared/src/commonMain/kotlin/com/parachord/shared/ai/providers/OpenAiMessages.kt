package com.parachord.shared.ai.providers

import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.ToolCall
import com.parachord.shared.ai.mapToJsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The OpenAI-style message array a tool-calling provider sends — the wire shape
 * `ChatGptProvider` builds and an `.axe` AI plug-in forwards to its own
 * endpoint unchanged (customllm's OpenAI- and Anthropic-compatible paths read
 * exactly these keys, and desktop's `messages` are these objects).
 *
 * - `user` / `system`: `{ role, content }`.
 * - `assistant` with tool calls: `{ role, content, tool_calls: [{ id, type:
 *   "function", function: { name, arguments } }] }` — `arguments` a JSON string,
 *   as every OpenAI-compatible API expects.
 * - `tool`: `{ role, name, tool_call_id, content }`, which is what continues the
 *   round: without `tool_call_id` the next request is rejected.
 *
 * Snake_case throughout: a plug-in passes these straight to its endpoint, so a
 * camelCase key would silently drop the tool round.
 */
fun openAiMessages(messages: List<ChatMessage>, json: Json): JsonArray = buildJsonArray {
    for (msg in messages) {
        add(
            when (msg.role) {
                ChatRole.USER -> buildJsonObject {
                    put("role", "user")
                    put("content", msg.content)
                }
                ChatRole.SYSTEM -> buildJsonObject {
                    put("role", "system")
                    put("content", msg.content)
                }
                ChatRole.ASSISTANT -> buildJsonObject {
                    put("role", "assistant")
                    val calls = msg.toolCalls
                    if (!calls.isNullOrEmpty()) {
                        put("content", JsonNull)
                        put("tool_calls", toolCallsJson(calls, json))
                    } else {
                        put("content", msg.content)
                    }
                }
                ChatRole.TOOL -> buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", msg.toolCallId ?: "")
                    put("content", msg.content)
                    if (msg.toolName != null) put("name", msg.toolName)
                }
            },
        )
    }
}

/** One assistant turn's `tool_calls` array, in the shape each provider's API takes. */
private fun toolCallsJson(calls: List<ToolCall>, json: Json): JsonArray = buildJsonArray {
    for (tc in calls) {
        add(
            buildJsonObject {
                put("id", tc.id)
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", tc.name)
                    put("arguments", json.encodeToString(JsonElement.serializer(), mapToJsonElement(tc.arguments)))
                })
            },
        )
    }
}

/** An `.axe` plug-in's `toolCalls` reply, both shapes it may use (`toolCalls` / `tool_calls`). */
fun toolCallsFromReply(reply: JsonObject): List<ToolCall>? {
    val array = (reply["toolCalls"] ?: reply["tool_calls"]) as? JsonArray ?: return null
    return array.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val call = (obj["function"] as? JsonObject) ?: obj
        ToolCall(
            id = (call["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: (obj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: "",
            name = (call["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "",
            arguments = (call["arguments"] as? JsonElement)?.let { com.parachord.shared.ai.jsonElementToMap(it) }
                ?: emptyMap(),
        )
    }
}
