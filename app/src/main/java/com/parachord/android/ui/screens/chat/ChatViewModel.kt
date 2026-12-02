package com.parachord.android.ui.screens.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.ai.AiChatProvider
import com.parachord.android.ai.AiChatService
import com.parachord.android.ai.AiProviderConfig
import com.parachord.android.ai.AiProviderInfo
import com.parachord.android.ai.ChatCardEnricher
import com.parachord.android.ai.ChatMessage
import com.parachord.android.ai.ChatRole
import com.parachord.android.ai.providers.ChatGptProvider
import com.parachord.android.ai.providers.ClaudeProvider
import com.parachord.android.ai.providers.GeminiProvider
import com.parachord.android.data.store.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import com.parachord.shared.ai.ChatCardRef
import com.parachord.shared.ai.ChatPlaylistCards
import com.parachord.shared.ai.ChatPlaylistTap
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
class ChatViewModel constructor(
    private val chatService: AiChatService,
    private val settingsStore: SettingsStore,
    private val chatGptProvider: ChatGptProvider,
    private val claudeProvider: ClaudeProvider,
    private val geminiProvider: GeminiProvider,
    val cardEnricher: ChatCardEnricher,
    private val pluginManager: com.parachord.android.plugin.PluginManager,
    private val libraryRepository: com.parachord.shared.repository.LibraryRepository,
    private val pluginUserConfig: com.parachord.shared.plugin.PluginUserConfig,
) : ViewModel() {

    private val nativeProviders: List<AiChatProvider> = listOf(chatGptProvider, claudeProvider, geminiProvider)

    /**
     * The provider a message is sent through: one of the native three, or any
     * `.axe` AI provider beside them (customllm, ollama) — resolved per send, so
     * a plug-in that finishes loading after this screen opened is still found
     * (shared `AiPluginProviders`), and given the plug-in's own settings when its
     * sheet edits them (base URL, dialect, model), else the app's key and model.
     */
    private fun providerFor(providerId: String): AiChatProvider? {
        nativeProviders.firstOrNull { it.id == providerId }?.let { return it }
        val plugin = com.parachord.shared.ai.AiPluginProviders.candidates(pluginManager.plugins.value)
            .firstOrNull { it.id == providerId } ?: return null
        return com.parachord.shared.ai.providers.AxeAiProvider(
            id = plugin.id,
            name = plugin.name,
            pluginManager = pluginManager,
            configJson = { cfg -> pluginUserConfig.aiConfig(plugin.id, cfg.apiKey, cfg.model, cfg.endpoint) },
        )
    }

    private val _selectedProviderId = MutableStateFlow<String?>(null)
    val selectedProviderId: StateFlow<String?> = _selectedProviderId.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _progressText = MutableStateFlow<String?>(null)
    val progressText: StateFlow<String?> = _progressText.asStateFlow()

    val availableProviders: StateFlow<List<AiProviderInfo>> = combine(
        settingsStore.getAiProviderApiKeyFlow("chatgpt"),
        settingsStore.getAiProviderApiKeyFlow("claude"),
        settingsStore.getAiProviderApiKeyFlow("gemini"),
        pluginManager.plugins,
        // A plug-in's settings changed (its sheet's Enable switch, a base URL).
        pluginUserConfig.revision,
    ) { chatGptKey, claudeKey, geminiKey, plugins, _ ->
        val native = listOf(
            AiProviderInfo("chatgpt", "ChatGPT", chatGptKey != null, ""),
            AiProviderInfo("claude", "Claude", claudeKey != null, ""),
            AiProviderInfo("gemini", "Google Gemini", geminiKey != null, ""),
        )
        native + axePluginProviders(plugins)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The `.axe` AI providers beside the native ones, each with whether it can
     * answer: the shared rule (`AiPluginProviders.isAvailable`) — a plug-in whose
     * sheet edits its settings follows its "Enable X" switch, so filling in an
     * endpoint doesn't by itself offer it to the DJ chat.
     */
    private suspend fun axePluginProviders(
        plugins: List<com.parachord.shared.plugin.PluginManager.PluginInfo>,
    ): List<AiProviderInfo> =
        com.parachord.shared.ai.AiPluginProviders.candidates(plugins).map { plugin ->
            AiProviderInfo(
                id = plugin.id,
                name = plugin.name,
                isConfigured = com.parachord.shared.ai.AiPluginProviders.isAvailable(
                    plugin,
                    pluginUserConfig,
                    settingsStore.getAiProviderApiKey(plugin.id),
                ),
                currentModel = "",
            )
        }

    /**
     * The provider whose saved messages are in [messages]. A queued prompt
     * waits for it: sending while the load is still running let the load
     * replace the shown prompt with the old conversation.
     */
    private val _loadedProviderId = MutableStateFlow<String?>(null)

    /** Whether this chat screen is on screen (not left in the back stack). */
    private val _chatOpen = MutableStateFlow(false)

    /**
     * The newest queued prompt this screen saw while it was open; closing
     * drops only that one (shared [com.parachord.shared.deeplink.PendingChatPrompt.generation]).
     */
    private var seenPromptGeneration = -1L

    init {
        // Load last used provider, or auto-select first configured one
        viewModelScope.launch {
            val saved = settingsStore.getSelectedChatProvider()
            availableProviders.collect { providersList ->
                if (_selectedProviderId.value == null) {
                    val target = if (saved != null) {
                        providersList.firstOrNull { it.id == saved && it.isConfigured }
                    } else null
                    val provider = target ?: providersList.firstOrNull { it.isConfigured }
                    provider?.let { selectProvider(it.id) }
                }
            }
        }
        // A queued prompt: a confirmed parachord://chat link, or Home's Ask
        // (DeepLinkViewModel.handleInAppChatPrompt). Sent whenever the chat is
        // open with a provider whose messages are loaded and no reply is in
        // flight (shared ChatPrompt.shouldSend), re-checked when any of those
        // change, as desktop's pending-prompt effect does.
        viewModelScope.launch {
            combine(
                chatService.pendingChatPrompt,
                _chatOpen,
                _loadedProviderId,
                _isLoading,
                availableProviders,
            ) { pending, open, providerId, loading, infos ->
                // Only a provider that can send takes the prompt; otherwise it
                // stays queued rather than being consumed and lost.
                val sendable = providerId?.takeIf { id ->
                    infos.any { it.id == id && it.isConfigured }
                }
                PromptCheck(pending, open, sendable, loading)
            }.collect { check ->
                if (check.open && check.pending != null) {
                    seenPromptGeneration = chatService.pendingChatPromptGeneration
                }
                chatService.takeSendableChatPrompt(check.open, check.providerId, check.loading)
                    ?.let { prompt -> sendMessage(prompt) }
            }
        }
    }

    private data class PromptCheck(val pending: String?, val open: Boolean, val providerId: String?, val loading: Boolean)

    /** The chat screen came on screen ([open]) or left it (covered, or closed). */
    fun setChatOpen(open: Boolean) {
        _chatOpen.value = open
    }

    fun selectProvider(providerId: String) {
        _selectedProviderId.value = providerId
        _loadedProviderId.value = null
        viewModelScope.launch {
            settingsStore.setSelectedChatProvider(providerId)
            val loaded = chatService.getDisplayMessages(providerId)
            if (_selectedProviderId.value != providerId) return@launch
            // A send already under way shows its own messages when its reply lands.
            if (!_isLoading.value) _messages.value = loaded
            _loadedProviderId.value = providerId
        }
    }

    fun sendMessage(text: String) {
        val providerId = _selectedProviderId.value ?: return
        val provider = providerFor(providerId) ?: run {
            // Not a word of it should vanish silently: say the provider is gone
            // (its plug-in was switched off or never loaded).
            _notice.tryEmit(com.parachord.shared.ai.AiProviderErrors.UNAVAILABLE)
            return
        }

        // Set before the coroutine starts, so the pending-prompt check can't
        // send a second prompt in between.
        _isLoading.value = true
        _progressText.value = null
        // Show user message immediately
        _messages.value = _messages.value + ChatMessage(role = ChatRole.USER, content = text)

        viewModelScope.launch {
            try {
                val config = AiProviderConfig(
                    apiKey = settingsStore.getAiProviderApiKey(providerId) ?: "",
                    model = settingsStore.getAiProviderModel(providerId),
                )
                chatService.sendMessage(
                    provider = provider,
                    config = config,
                    userMessage = text,
                    onProgress = { _progressText.value = it },
                )
                // Show the provider selected now, which may not be the one that
                // answered (the user switched during the reply). Before loading
                // ends, so a queued prompt can't be sent before the reply shows.
                _selectedProviderId.value?.let { current ->
                    _messages.value = chatService.getDisplayMessages(current)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatViewModel", "Send failed: ${e::class.simpleName}")
            } finally {
                _isLoading.value = false
                _progressText.value = null
            }
        }
    }

    private val _playlistOffer = MutableStateFlow<PlaylistOffer?>(null)
    /** A playlist card the model never saved, waiting for the user's Save. */
    val playlistOffer: StateFlow<PlaylistOffer?> = _playlistOffer.asStateFlow()

    private val _playlistToOpen = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** A saved playlist a card tap should open. */
    val playlistToOpen: kotlinx.coroutines.flow.SharedFlow<String> = _playlistToOpen

    private val _notice = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    val notice: kotlinx.coroutines.flow.SharedFlow<String> = _notice

    data class PlaylistOffer(val card: ChatCardRef.Playlist, val messageContent: String, val message: String)

    /** A tap on a playlist card (shared [ChatPlaylistCards], desktop's playlist card). */
    fun openPlaylistCard(card: ChatCardRef.Playlist, messageContent: String) {
        viewModelScope.launch {
            val playlists = try {
                libraryRepository.getAllPlaylists().first()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatViewModel", "Playlist card lookup failed: ${e::class.simpleName}")
                _notice.tryEmit(ChatPlaylistCards.OPEN_FAILED_MESSAGE)
                return@launch
            }
            when (val tap = ChatPlaylistCards.tap(card, messageContent, playlists)) {
                is ChatPlaylistTap.Open -> _playlistToOpen.tryEmit(tap.playlistId)
                is ChatPlaylistTap.OfferSave -> _playlistOffer.value =
                    PlaylistOffer(card, messageContent, ChatPlaylistCards.saveOfferMessage(tap.name, tap.trackCount))
                is ChatPlaylistTap.Unavailable -> _notice.tryEmit(tap.message)
            }
        }
    }

    /** The user saved the offered playlist: create it from the message's tracks and open it. */
    fun saveOfferedPlaylist() {
        val offer = _playlistOffer.value ?: return
        _playlistOffer.value = null
        viewModelScope.launch {
            try {
                val (playlist, tracks) = ChatPlaylistCards.draft(offer.card, offer.messageContent)
                libraryRepository.createPlaylistWithTracks(playlist, tracks)
                _playlistToOpen.tryEmit(playlist.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatViewModel", "Saving a chat playlist failed: ${e::class.simpleName}")
                _notice.tryEmit(ChatPlaylistCards.SAVE_FAILED_MESSAGE)
            }
        }
    }

    fun dismissPlaylistOffer() {
        _playlistOffer.value = null
    }

    fun clearChat() {
        val providerId = _selectedProviderId.value ?: return
        viewModelScope.launch {
            chatService.clearHistory(providerId)
            _messages.value = emptyList()
        }
    }

    /**
     * The chat screen closed: a prompt it saw that never went out (no
     * provider was set up) is dropped rather than sent the next time chat
     * opens (shared ChatPrompt.shouldDrop, desktop's shouldDropPendingChatPrompt).
     * Only that prompt: one Home's Ask queued for the next chat screen
     * survives this screen being cleared late.
     */
    override fun onCleared() {
        if (seenPromptGeneration >= 0) chatService.dropPendingChatPrompt(seenPromptGeneration)
        super.onCleared()
    }
}
