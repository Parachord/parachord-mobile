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
 * The OpenAI-style message array a provider sends to OpenAI's own API, which is
 * what `ChatGptProvider` posts: tool calls nested as OpenAI's wire format wants
 * them (`{ id, type: "function", function: { name, arguments } }`, `arguments` a
 * JSON string).
 *
 * An `.axe` AI plug-in gets [pluginMessages] instead: desktop hands a plug-in
 * the calls flat, because the plug-in builds its endpoint's own body from them.
 */
fun openAiMessages(messages: List<ChatMessage>, json: Json): JsonArray = buildJsonArray {
    for (msg in messages) {
        add(
            if (msg.role == ChatRole.ASSISTANT) {
                buildJsonObject {
                    put("role", "assistant")
                    val calls = msg.toolCalls
                    if (!calls.isNullOrEmpty()) {
                        put("content", JsonNull)
                        put("tool_calls", toolCallsJson(calls, json))
                    } else {
                        put("content", msg.content)
                    }
                }
            } else {
                messageJson(msg, json)
            },
        )
    }
}

/** A user, system or tool turn: the rows both shapes spell the same way. */
private fun messageJson(msg: ChatMessage, json: Json): JsonObject = buildJsonObject {
    when (msg.role) {
        ChatRole.USER -> {
            put("role", "user")
            put("content", msg.content)
        }
        ChatRole.SYSTEM -> {
            put("role", "system")
            put("content", msg.content)
        }
        ChatRole.TOOL -> {
            put("role", "tool")
            put("tool_call_id", msg.toolCallId ?: "")
            put("content", msg.content)
            if (msg.toolName != null) put("name", msg.toolName)
        }
        else -> put("content", msg.content)
    }
}

/**
 * The messages an `.axe` AI plug-in is called with — desktop's shape
 * (`app.js`'s `this.messages`), which both shipped chat plug-ins read:
 *
 * - `assistant` with tool calls: `{ role, content, tool_calls: [{ id, name,
 *   arguments }] }` — **flat**, `arguments` the object itself. customllm and
 *   ollama wrap these into their endpoint's format themselves; given OpenAI's
 *   nested `function` object they lose `name` and `arguments` and the endpoint
 *   rejects the turn.
 * - `tool`: `{ role, name, tool_call_id, content }`, which continues the round.
 *
 * Snake_case throughout, as desktop's are.
 */
fun pluginMessages(messages: List<ChatMessage>, json: Json): JsonArray = buildJsonArray {
    for (msg in messages) {
        add(
            when (msg.role) {
                ChatRole.ASSISTANT -> buildJsonObject {
                    put("role", "assistant")
                    val calls = msg.toolCalls
                    if (!calls.isNullOrEmpty()) {
                        put("content", msg.content)
                        put("tool_calls", buildJsonArray {
                            for (tc in calls) {
                                add(buildJsonObject {
                                    put("id", tc.id)
                                    put("name", tc.name)
                                    put("arguments", mapToJsonElement(tc.arguments))
                                })
                            }
                        })
                    } else {
                        put("content", msg.content)
                    }
                }
                else -> messageJson(msg, json)
            },
        )
    }
}

/** One assistant turn's `tool_calls` array, in the shape OpenAI's API takes. */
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
