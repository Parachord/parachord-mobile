package com.parachord.shared.ai.providers

import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The request a multi-turn, tool-using conversation sends to Gemini and to
 * Claude (#962), mirroring desktop's `tests/plugins/ai-chat-history.test.js`
 * (parachord#1764).
 */
class AiChatHistoryRequestTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** A turn that ran two tools at once, answered, then a second question. */
    private val conversation = listOf(
        ChatMessage(role = ChatRole.SYSTEM, content = "You are a DJ"),
        ChatMessage(role = ChatRole.USER, content = "make me a playlist"),
        ChatMessage(
            role = ChatRole.ASSISTANT,
            content = "",
            toolCalls = listOf(
                ToolCall(id = "c1", name = "search", arguments = mapOf("query" to "IDLES"), thoughtSignature = "sig-1"),
                ToolCall(id = "c2", name = "search", arguments = mapOf("query" to "Fontaines D.C.")),
            ),
        ),
        ChatMessage(role = ChatRole.TOOL, content = """{"results":1}""", toolCallId = "c1", toolName = "search"),
        ChatMessage(role = ChatRole.TOOL, content = "not json", toolCallId = "c2", toolName = "search"),
        ChatMessage(role = ChatRole.ASSISTANT, content = "Here you go."),
        // A blank assistant turn with no calls: never sent as an empty part.
        ChatMessage(role = ChatRole.ASSISTANT, content = ""),
        ChatMessage(role = ChatRole.USER, content = "and another"),
    )

    private fun JsonObject.role() = this["role"]?.jsonPrimitive?.content
    private fun JsonObject.parts() = this["parts"]!!.jsonArray.map { it.jsonObject }

    // ── Gemini ────────────────────────────────────────────────────────

    @Test
    fun `gemini uses only the user and model roles`() {
        val (_, contents) = geminiContents(conversation, json)
        val roles = contents.map { it.jsonObject.role() }
        assertEquals(listOf("user", "model", "user", "model", "user"), roles)
    }

    @Test
    fun `gemini answers both parallel calls in one user turn after the call`() {
        val (_, contents) = geminiContents(conversation, json)
        val call = contents[1].jsonObject
        assertEquals("model", call.role())
        assertEquals(2, call.parts().count { "functionCall" in it })
        val results = contents[2].jsonObject
        assertEquals("user", results.role())
        val responses = results.parts().map { it["functionResponse"]!!.jsonObject }
        assertEquals(listOf("search", "search"), responses.map { it["name"]?.jsonPrimitive?.content })
        val first = responses[0]["response"]!!.jsonObject["content"]!!.jsonObject
        assertEquals(1, first["results"]!!.jsonPrimitive.int)
        val second = responses[1]["response"]!!.jsonObject["content"]!!.jsonObject
        assertEquals("not json", second["result"]?.jsonPrimitive?.content)
    }

    @Test
    fun `gemini sends no empty parts`() {
        val (_, contents) = geminiContents(conversation, json)
        for (turn in contents) {
            val parts = turn.jsonObject.parts()
            assertTrue(parts.isNotEmpty())
            for (part in parts) {
                part["text"]?.let { assertTrue(it.jsonPrimitive.content.isNotBlank()) }
            }
        }
    }

    @Test
    fun `gemini puts the system prompt in its instruction`() {
        val (system, _) = geminiContents(conversation, json)
        val text = system!!.jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content
        assertEquals("You are a DJ", text)
    }

    @Test
    fun `gemini thoughtSignature round-trips on the same call`() {
        val reply = geminiResponse(buildJsonArray {
            add(buildJsonObject {
                put("functionCall", buildJsonObject {
                    put("name", "play")
                    put("args", buildJsonObject { put("title", "Grace") })
                })
                put("thoughtSignature", "abc123")
            })
            add(buildJsonObject {
                put("functionCall", buildJsonObject { put("name", "queue_add") })
            })
        })
        val calls = reply.toolCalls!!
        assertEquals("abc123", calls[0].thoughtSignature)
        assertNull(calls[1].thoughtSignature)

        val history = listOf(
            ChatMessage(role = ChatRole.USER, content = "play Grace"),
            ChatMessage(role = ChatRole.ASSISTANT, content = "", toolCalls = calls),
        )
        val (_, contents) = geminiContents(history, json)
        val parts = contents[1].jsonObject.parts()
        assertEquals("abc123", parts[0]["thoughtSignature"]?.jsonPrimitive?.content)
        assertEquals("play", parts[0]["functionCall"]!!.jsonObject["name"]?.jsonPrimitive?.content)
        assertTrue("thoughtSignature" !in parts[1])
    }

    // ── Claude ────────────────────────────────────────────────────────

    @Test
    fun `claude groups one turn's tool results into one user message`() {
        val body = claudeRequestBody(conversation, emptyList(), ClaudeModels.DEFAULT)
        val messages = (body["messages"] as JsonArray).map { it.jsonObject }
        val results = messages[2]
        assertEquals("user", results.role())
        val blocks = results["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("c1", "c2"), blocks.map { it["tool_use_id"]?.jsonPrimitive?.content })
        assertTrue(blocks.all { it["type"]?.jsonPrimitive?.content == "tool_result" })
        // The answer and the next question follow it in turn.
        assertEquals("assistant", messages[3].role())
        assertEquals("You are a DJ", body["system"]?.jsonPrimitive?.content)
    }

    @Test
    fun `claude asks for at least 8192 tokens`() {
        val body = claudeRequestBody(conversation, emptyList(), ClaudeModels.DEFAULT)
        assertTrue(body["max_tokens"]!!.jsonPrimitive.int >= 8192)
    }

    @Test
    fun `claude sends the default in place of a retired or blank model`() {
        for (retired in ClaudeModels.RETIRED) {
            assertEquals(ClaudeModels.DEFAULT, ClaudeModels.effective(retired))
        }
        assertEquals(ClaudeModels.DEFAULT, ClaudeModels.effective("claude-sonnet-4-6-20250320"))
        assertEquals(ClaudeModels.DEFAULT, ClaudeModels.effective(" "))
        assertEquals("claude-haiku-5-5", ClaudeModels.effective("claude-haiku-5-5"))
    }

    @Test
    fun `claude's default is not retired`() {
        assertTrue(ClaudeModels.DEFAULT !in ClaudeModels.RETIRED)
    }
}
