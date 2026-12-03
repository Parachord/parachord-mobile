package com.parachord.shared.ai

import com.parachord.shared.plugin.PluginFields
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUserConfig

/**
 * What a chat's provider picker lists (#398): the native three, then the `.axe`
 * AI providers. One rule set, so Android's chat and iOS's list the same
 * providers in the same order and agree on which can answer.
 *
 * A `.axe` provider is a loaded meta-service with `capabilities.chat` (a
 * `generate`-only plug-in writes AI playlists and can't chat, so it's offered
 * nowhere). The three the apps call natively are left out by their ids — a
 * plug-in never replaces a native provider.
 */
object AiPluginProviders {
    /** The three the apps call natively, as (id, the name a picker shows). */
    val NATIVE: List<Pair<String, String>> = listOf(
        "chatgpt" to "ChatGPT",
        "claude" to "Claude",
        "gemini" to "Google Gemini",
    )

    /** The ids the apps run natively. */
    val NATIVE_PROVIDER_IDS: Set<String> = NATIVE.map { it.first }.toSet()

    /**
     * [providers] for a caller holding the manager rather than a plugin list: it
     * waits for the plug-ins to load first, since Home (and a chat opened on a
     * cold start) asks before the plug-in host has finished reading them — an
     * empty list there read as "no AI provider", which put "Set up
     * Shuffleupagus" back on Home for anyone using an `.axe` AI plug-in.
     */
    suspend fun providers(
        pluginManager: PluginManager,
        config: PluginUserConfig,
        apiKeyOf: suspend (String) -> String?,
    ): List<AiProviderInfo> {
        try {
            pluginManager.ensureInitialized()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Not ready: the list is what it can be now, and the caller reads it
            // again on the next visit / settings change.
        }
        return providers(pluginManager.plugins.value, config, apiKeyOf)
    }

    /**
     * Everything a chat's provider picker lists, in order: the native three,
     * available once the app has each one's key ([apiKeyOf]), then the `.axe`
     * providers. One list for both apps, so the picker never differs by phone.
     */
    suspend fun providers(
        plugins: List<PluginManager.PluginInfo>,
        config: PluginUserConfig,
        apiKeyOf: suspend (String) -> String?,
    ): List<AiProviderInfo> {
        // A key store that can't be read (locked keystore, a restored backup)
        // reads as "no key" instead of taking the chat's list down with it.
        suspend fun key(id: String): String? = try {
            apiKeyOf(id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val natives = NATIVE.map { (id, name) ->
            AiProviderInfo(id = id, name = name, isConfigured = !key(id).isNullOrBlank(), currentModel = "")
        }
        val pluginProviders = candidates(plugins).map { plugin ->
            val available = try {
                isAvailable(plugin, config, key(plugin.id))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            AiProviderInfo(id = plugin.id, name = plugin.name, isConfigured = available, currentModel = "")
        }
        return natives + pluginProviders
    }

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
