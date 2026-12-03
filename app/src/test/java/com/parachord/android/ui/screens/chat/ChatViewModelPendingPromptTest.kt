package com.parachord.android.ui.screens.chat

import com.parachord.android.ai.providers.ChatGptProvider
import com.parachord.android.ai.providers.ClaudeProvider
import com.parachord.android.ai.providers.GeminiProvider
import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.ai.AiChatResponse
import com.parachord.shared.ai.AiChatService
import com.parachord.shared.ai.ChatHistoryStore
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatRole
import com.parachord.shared.ai.tools.DjToolExecutor
import com.parachord.shared.model.ChatMessageRecord
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Home's Ask queues a prompt and opens the chat. The chat used to send it
 * while it was still loading the provider's messages, and the load replaced
 * the shown prompt with the old conversation. It now sends once the messages
 * are loaded, and only while its screen is open.
 */
class ChatViewModelPendingPromptTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(testDispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    /** Saved history that takes a moment to read, like the database. */
    private class SlowStore : ChatHistoryStore {
        override suspend fun deleteOlderThan(cutoffMillis: Long) {}
        override suspend fun getByProvider(providerId: String): List<ChatMessageRecord> {
            delay(200)
            return listOf(ChatMessageRecord(providerId = providerId, role = "USER", content = if (providerId == "chatgpt") "earlier" else "earlier for $providerId", timestamp = Long.MAX_VALUE / 2))
        }
        override suspend fun insert(record: ChatMessageRecord) {}
        override suspend fun clearByProvider(providerId: String) {}
        override suspend fun clearAll() {}
    }

    private val chatService = AiChatService(
        toolExecutor = object : DjToolExecutor {
            override suspend fun execute(name: String, args: Map<String, Any?>): Map<String, Any?> = emptyMap()
        },
        systemPrompt = { "system" },
        historyStore = SlowStore(),
        json = Json,
    )

    private fun viewModel(
        claudeConfigured: Boolean = false,
        chatGptConfigured: Boolean = true,
        keyLookupThrows: Boolean = false,
        replyGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
    ): ChatViewModel {
        val settings = mockk<SettingsStore>(relaxed = true)
        every { settings.getAiProviderApiKeyFlow("chatgpt") } returns flowOf(if (chatGptConfigured) "key" else null)
        every { settings.getAiProviderApiKeyFlow("claude") } returns flowOf(if (claudeConfigured) "key" else null)
        every { settings.getAiProviderApiKeyFlow("gemini") } returns flowOf(null)
        coEvery { settings.getSelectedChatProvider() } returns null
        coEvery { settings.setSelectedChatProvider(any()) } coAnswers { delay(50) }
        if (keyLookupThrows) {
            coEvery { settings.getAiProviderApiKey(any()) } throws IllegalStateException("keystore locked")
        } else {
            // One store behind both reads: a key the flow doesn't show isn't
            // there for the chat's provider list either (#398 reads it directly).
            coEvery { settings.getAiProviderApiKey(any()) } returns "key"
            coEvery { settings.getAiProviderApiKey("chatgpt") } returns if (chatGptConfigured) "key" else null
            coEvery { settings.getAiProviderApiKey("claude") } returns if (claudeConfigured) "key" else null
            coEvery { settings.getAiProviderApiKey("gemini") } returns null
        }
        coEvery { settings.getAiProviderModel(any()) } returns ""

        val chatGpt = mockk<ChatGptProvider>()
        every { chatGpt.id } returns "chatgpt"
        every { chatGpt.name } returns "ChatGPT"
        coEvery { chatGpt.chat(any(), any(), any()) } coAnswers {
            replyGate?.await()
            val messages = firstArg<List<ChatMessage>>()
            AiChatResponse(content = "reply to " + messages.last().content)
        }
        val claude = mockk<ClaudeProvider>(relaxed = true).also { every { it.id } returns "claude" }
        val gemini = mockk<GeminiProvider>(relaxed = true).also { every { it.id } returns "gemini" }
        val plugins = mockk<com.parachord.android.plugin.PluginManager>(relaxed = true)
        every { plugins.plugins } returns MutableStateFlow(emptyList())
        // The chat recomputes its providers when a plug-in's settings change
        // (#398): the flow has to be a real one, or the combine never emits.
        val userConfig = mockk<com.parachord.shared.plugin.PluginUserConfig>(relaxed = true)
        every { userConfig.revision } returns MutableStateFlow(0L)

        return ChatViewModel(
            chatService, settings, chatGpt, claude, gemini, mockk(relaxed = true), plugins, mockk(relaxed = true),
            userConfig,
        )
    }

    @Test
    fun `an Ask prompt shows with its reply after the old conversation`() = runTest(testDispatcher) {
        chatService.setPendingChatPrompt("Make me a playlist", fromApp = true)
        val vm = viewModel()
        // availableProviders is WhileSubscribed: the screen collects it.
        backgroundScope.launch { vm.availableProviders.collect {} }
        vm.setChatOpen(true)
        advanceUntilIdle()

        assertEquals(
            listOf("earlier", "Make me a playlist", "reply to Make me a playlist"),
            vm.messages.value.filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }.map { it.content },
        )
        assertEquals(null, chatService.pendingChatPrompt.value)
    }

    @Test
    fun `a prompt queued while the chat is open is sent too`() = runTest(testDispatcher) {
        val vm = viewModel()
        // availableProviders is WhileSubscribed: the screen collects it.
        backgroundScope.launch { vm.availableProviders.collect {} }
        vm.setChatOpen(true)
        advanceUntilIdle()

        chatService.setPendingChatPrompt("one more", fromApp = true)
        advanceUntilIdle()

        assertEquals("reply to one more", vm.messages.value.last().content)
    }

    @Test
    fun `a chat screen that is not open leaves the prompt for the one that is`() = runTest(testDispatcher) {
        val vm = viewModel()
        // availableProviders is WhileSubscribed: the screen collects it.
        backgroundScope.launch { vm.availableProviders.collect {} }
        advanceUntilIdle()

        chatService.setPendingChatPrompt("for the new screen", fromApp = true)
        advanceUntilIdle()

        assertEquals("for the new screen", chatService.pendingChatPrompt.value)
        assertEquals(listOf("earlier"), vm.messages.value.map { it.content })
    }

    @Test
    fun `a send that throws resets loading`() = runTest(testDispatcher) {
        val vm = viewModel(keyLookupThrows = true)
        backgroundScope.launch { vm.availableProviders.collect {} }
        vm.setChatOpen(true)
        advanceUntilIdle()
        vm.sendMessage("hello")
        advanceUntilIdle()
        assertEquals(false, vm.isLoading.value)
    }

    @Test
    fun `a prompt waits while no provider can send it`() = runTest(testDispatcher) {
        chatService.setPendingChatPrompt("hold on", fromApp = true)
        val vm = viewModel(chatGptConfigured = false)
        backgroundScope.launch { vm.availableProviders.collect {} }
        vm.setChatOpen(true)
        advanceUntilIdle()
        assertEquals("hold on", chatService.pendingChatPrompt.value)
    }

    @Test
    fun `switching provider during a reply shows the selected provider afterwards`() = runTest(testDispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val vm = viewModel(claudeConfigured = true, replyGate = gate)
        backgroundScope.launch { vm.availableProviders.collect {} }
        vm.setChatOpen(true)
        advanceUntilIdle()
        assertEquals("chatgpt", vm.selectedProviderId.value)
        vm.sendMessage("hello")
        advanceUntilIdle()
        vm.selectProvider("claude")
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("earlier for claude"), vm.messages.value.map { it.content })
    }
}
