package com.parachord.shared.ai

import com.parachord.shared.ai.providers.AxeAiProvider
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUserConfig
import com.parachord.shared.settings.SettingsStore

/** A resolved AI provider paired with its effective API key, model, and plugin config fingerprint. */
data class ResolvedAiProvider(
    val provider: AiChatProvider,
    val config: AiProviderConfig,
    /** Effective serialized config (including generic `.axe` plugin settings) for change detection. */
    val configFingerprint: String = "",
)

/**
 * Picks the active configured AI provider (native `chatgpt` / `claude` / `gemini`
 * or an enabled `.axe` chat plug-in via [AiPluginProviders]), preferring the user's
 * [SettingsStore.getSelectedChatProvider]. Shared by Android and iOS so voice
 * intent interpretation and any non-chat AI caller follow the exact same rules.
 */
class ActiveAiProvider(
    private val nativeProviders: List<AiChatProvider>,
    private val pluginManager: PluginManager,
    private val pluginUserConfig: PluginUserConfig,
    private val settingsStore: SettingsStore,
) {
    /**
     * Returns the preferred configured provider and its config, or null when no
     * AI provider is configured/enabled.
     */
    suspend fun resolve(): ResolvedAiProvider? {
        val available = AiPluginProviders.providers(pluginManager, pluginUserConfig) {
            settingsStore.getAiProviderApiKey(it)
        }.filter { it.isConfigured }
        if (available.isEmpty()) return null
        val saved = settingsStore.getSelectedChatProvider()
        val chosen = available.firstOrNull { it.id == saved } ?: available.first()
        val provider = resolveProvider(chosen.id) ?: return null
        val apiKey = try {
            settingsStore.getAiProviderApiKey(chosen.id).orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        val model = try {
            settingsStore.getAiProviderModel(chosen.id)
                .ifBlank { pluginManager.modelDefault(chosen.id) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        val configFingerprint = try {
            pluginUserConfig.aiConfig(chosen.id, apiKey, model)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        return ResolvedAiProvider(
            provider = provider,
            config = AiProviderConfig(apiKey = apiKey, model = model),
            configFingerprint = configFingerprint,
        )
    }

    /** True when at least one native or `.axe` chat provider can answer right now. */
    suspend fun hasConfiguredProvider(): Boolean =
        AiPluginProviders.providers(pluginManager, pluginUserConfig) {
            settingsStore.getAiProviderApiKey(it)
        }.any { it.isConfigured }

    /** Resolves a specific provider id to its native or `.axe` [AiChatProvider]. */
    fun resolveProvider(providerId: String): AiChatProvider? {
        nativeProviders.firstOrNull { it.id == providerId }?.let { return it }
        val plugin = AiPluginProviders.candidates(pluginManager.plugins.value)
            .firstOrNull { it.id == providerId } ?: return null
        return AxeAiProvider(
            id = plugin.id,
            name = plugin.name,
            pluginManager = pluginManager,
            configJson = { cfg -> pluginUserConfig.aiConfig(plugin.id, cfg.apiKey, cfg.model, cfg.endpoint) },
        )
    }
}
