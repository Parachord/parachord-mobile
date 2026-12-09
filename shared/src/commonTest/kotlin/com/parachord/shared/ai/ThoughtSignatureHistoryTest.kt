package com.parachord.shared.ai

import com.parachord.shared.ai.tools.DjToolExecutor
import com.parachord.shared.model.ChatMessageRecord
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Gemini's `thoughtSignature` on a tool call survives the saved history (#962):
 * Gemini 3 refuses a history whose function calls lack their signatures, so a
 * chat reopened after the app restarts must still send them.
 */
class ThoughtSignatureHistoryTest {

    private class ListStore : ChatHistoryStore {
        val records = mutableListOf<ChatMessageRecord>()
        override suspend fun deleteOlderThan(cutoffMillis: Long) {}
        override suspend fun getByProvider(providerId: String) = records.filter { it.providerId == providerId }
        override suspend fun insert(record: ChatMessageRecord) { records += record }
        override suspend fun clearByProvider(providerId: String) {}
        override suspend fun clearAll() {}
    }

    private object NoTools : DjToolExecutor {
        override suspend fun execute(name: String, args: Map<String, Any?>): Map<String, Any?> = mapOf("ok" to true)
    }

    /** Calls one tool (with a signature) on the first prompt, then answers; records what it was sent. */
    private class SigningProvider : AiChatProvider {
        override val id = "gemini"
        override val name = "Gemini"
        val sent = mutableListOf<List<ChatMessage>>()
        override suspend fun chat(
            messages: List<ChatMessage>,
            tools: List<DjToolDefinition>,
            config: AiProviderConfig,
        ): AiChatResponse {
            sent += messages
            val toolRan = messages.any { it.role == ChatRole.TOOL }
            return if (messages.last().content == "first" && !toolRan) {
                AiChatResponse(
                    content = "",
                    toolCalls = listOf(ToolCall("c1", "search", mapOf("query" to "x"), thoughtSignature = "sig-1")),
                )
            } else {
                AiChatResponse(content = "done")
            }
        }
    }

    @Test
    fun `a reopened chat sends the call's signature back`() = runTest {
        val store = ListStore()
        val provider = SigningProvider()
        AiChatService(NoTools, systemPrompt = { "system" }, historyStore = store, json = Json)
            .sendMessage(provider, AiProviderConfig(apiKey = "k"), "first")

        // A new service, as after a restart, reads the history from the store.
        AiChatService(NoTools, systemPrompt = { "system" }, historyStore = store, json = Json)
            .sendMessage(provider, AiProviderConfig(apiKey = "k"), "second")

        val call = provider.sent.last()
            .first { it.role == ChatRole.ASSISTANT && !it.toolCalls.isNullOrEmpty() }
            .toolCalls!!.single()
        assertEquals("sig-1", call.thoughtSignature)
        assertEquals("search", call.name)
    }
}
