package com.parachord.shared.ai

import com.parachord.shared.plugin.PluginFields
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUserConfig

/**
 * The `.axe` AI providers both apps offer beside the native ones (#398). One
 * rule set, so Android's chat and iOS's chat list the same providers and agree
 * on which of them can answer.
 *
 * A provider is a loaded meta-service with `capabilities.chat` or `generate`.
 * The three the apps call natively (ChatGPT, Claude, Gemini) are left out by
 * their ids — a plug-in never replaces a native provider, as before.
 */
object AiPluginProviders {
    /** The ids the apps run natively. */
    val NATIVE_PROVIDER_IDS: Set<String> = setOf("chatgpt", "claude", "gemini")

    /**
     * The `.axe` AI providers to offer in a chat (loaded plugins, native ids
     * excluded). A `generate`-only plug-in is left out: it writes AI playlists
     * and implements no `chat`, so offering it would only fail on the first
     * message.
     */
    fun candidates(plugins: List<PluginManager.PluginInfo>): List<PluginManager.PluginInfo> =
        plugins.filter { it.capabilities["chat"] == true && it.id !in NATIVE_PROVIDER_IDS }

    /**
     * Whether a provider can answer right now.
     *
     * A plug-in that edits its own settings in its sheet (customllm, a future
     * local server) follows that sheet's **Enable X** switch: desktop turns such
     * a service on only by `config.enabled === true`, and a saved key or base
     * URL doesn't count, so filling in an endpoint can't quietly make an AI
     * answer for the DJ chat. A plug-in the app sets up itself (ollama) is
     * available once the app has its key, as it was before this switch existed.
     */
    suspend fun isAvailable(
        plugin: PluginManager.PluginInfo,
        config: PluginUserConfig,
        appApiKey: String?,
    ): Boolean = if (PluginUserConfig.usesGenericSettings(plugin.id)) {
        PluginFields.aiServiceSwitchState(plugin, config.configJson(plugin.id)).checked
    } else {
        !appApiKey.isNullOrBlank()
    }
}
