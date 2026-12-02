package com.parachord.shared.ai.providers

import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two message shapes a tool-calling provider is given, which are not the
 * same (#398):
 *
 * - [openAiMessages] — OpenAI's own wire format, nested `function` objects,
 *   posted by `ChatGptProvider`.
 * - [pluginMessages] — desktop's flat calls, handed to an `.axe` AI plug-in,
 *   which wraps them into its endpoint's body itself (customllm and ollama both
 *   read `tc.name` / `tc.arguments`, so the nested form loses both).
 */
class OpenAiMessagesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val conversation = listOf(
        ChatMessage(role = ChatRole.SYSTEM, content = "You are a DJ"),
        ChatMessage(role = ChatRole.USER, content = "play some Кино"),
        ChatMessage(
            role = ChatRole.ASSISTANT,
            content = "",
            toolCalls = listOf(ToolCall(id = "c1", name = "play", arguments = mapOf("title" to "Группа крови"))),
        ),
        ChatMessage(role = ChatRole.TOOL, content = """{"ok":true}""", toolCallId = "c1", toolName = "play"),
    )

    @Test
    fun `an axe plug-in gets desktop's flat tool calls`() {
        val messages = pluginMessages(conversation, json)
        val assistant = messages[2].jsonObject
        assertEquals("assistant", assistant["role"]?.jsonPrimitive?.content)
        val call = (assistant["tool_calls"] as JsonArray)[0].jsonObject
        // Flat: the plug-in reads tc.name / tc.arguments and builds its own body.
        assertEquals("c1", call["id"]?.jsonPrimitive?.content)
        assertEquals("play", call["name"]?.jsonPrimitive?.content)
        assertEquals("Группа крови", call["arguments"]?.jsonObject?.get("title")?.jsonPrimitive?.content)
        // No OpenAI `function` wrapper: a plug-in given one loses both fields.
        assertTrue("function" !in call)
        // The tool result that continues the round.
        val tool = messages[3].jsonObject
        assertEquals("tool", tool["role"]?.jsonPrimitive?.content)
        assertEquals("c1", tool["tool_call_id"]?.jsonPrimitive?.content)
        assertEquals("play", tool["name"]?.jsonPrimitive?.content)
        assertEquals("""{"ok":true}""", tool["content"]?.jsonPrimitive?.content)
        // Non-ASCII survives as text, not escapes.
        assertEquals("play some Кино", messages[1].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `OpenAI's own API gets the nested function object`() {
        val messages = openAiMessages(conversation, json)
        val call = ((messages[2].jsonObject["tool_calls"]) as JsonArray)[0].jsonObject
        assertEquals("function", call["type"]?.jsonPrimitive?.content)
        val function = call["function"]!!.jsonObject
        assertEquals("play", function["name"]?.jsonPrimitive?.content)
        // `arguments` is a JSON string on the wire, as OpenAI requires.
        val args = function["arguments"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(args.contains("Группа крови"), args)
        assertEquals("c1", (messages[3].jsonObject)["tool_call_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `an assistant turn with no tool call keeps its text in both shapes`() {
        val plain = listOf(ChatMessage(role = ChatRole.ASSISTANT, content = "Playing it now."))
        assertEquals("Playing it now.", pluginMessages(plain, json)[0].jsonObject["content"]?.jsonPrimitive?.content)
        assertEquals("Playing it now.", openAiMessages(plain, json)[0].jsonObject["content"]?.jsonPrimitive?.content)
        assertTrue("tool_calls" !in pluginMessages(plain, json)[0].jsonObject)
    }

    @Test
    fun `a plug-in reply's tool calls are read in either shape`() {
        val flat = Json.parseToJsonElement(
            """{"content":"","toolCalls":[{"id":"c1","name":"play","arguments":{"title":"X"}}]}""",
        ).jsonObject
        val nested = Json.parseToJsonElement(
            """{"content":"","tool_calls":[{"id":"c2","type":"function","function":{"name":"queue_add",
               "arguments":"{\"title\":\"Y\"}"}}]}""",
        ).jsonObject
        val flatCalls = toolCallsFromReply(flat).orEmpty()
        assertEquals("play", flatCalls.single().name)
        assertEquals(mapOf("title" to "X"), flatCalls.single().arguments)
        // A nested reply (an OpenAI-compatible server's own answer) is read too;
        // its arguments string is not JSON here, so they come back empty.
        assertEquals("queue_add", toolCallsFromReply(nested).orEmpty().single().name)
        assertEquals(null, toolCallsFromReply(JsonObject(emptyMap())))
    }
}
