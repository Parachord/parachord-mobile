package com.parachord.shared.plugin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The plug-in host contract's `this.host.saveConfig(patch)` (desktop
 * parachord#1728, `docs/architecture/plugins.md`): a plug-in saves its own
 * settings. Plex keeps the token its own PIN sign-in gets this way
 * (parachord#1727).
 *
 * The resolver-loader (desktop's, copied byte for byte) checks the patch
 * (`ResolverLoader.checkConfigPatch`: a plain JSON object, at most 64 KB, no
 * prototype keys) and calls the `plugin-host-supplier` block's `saveConfig`,
 * which sends it here through `NativeBridge.saveConfig`. The host merges it
 * into the plug-in's STORED settings ([PluginUserConfig.savePatch]), never
 * into the config the app hands the plug-in, writes the result into the
 * running plug-in ([PluginManager.reapplyResolverConfigs]) and answers the
 * saved settings.
 */

/** The largest patch a plug-in may save, desktop's `checkConfigPatch` limit. */
const val SAVE_CONFIG_MAX_CHARS = 65536

/** Why a save was refused, in words a plug-in can show. */
class PluginConfigSaveException(message: String) : Exception(message)

/**
 * Desktop's one merge rule (`ResolverLoader.mergeConfigPatch`): each key in
 * [patch] replaces the stored one, and a key set to null is removed. (JSON has
 * no `undefined`, so a key the plug-in left undefined never arrives.)
 */
fun mergeConfigPatch(stored: JsonObject, patch: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(stored)
    for ((key, value) in patch) {
        if (value is JsonNull) out.remove(key) else out[key] = value
    }
    return JsonObject(out)
}

/**
 * Reads a patch sent from JS: a JSON object, at most [SAVE_CONFIG_MAX_CHARS],
 * with no prototype keys. The loader has already checked it; this is the
 * host's own guard, since any script in the runtime can call the bridge.
 */
fun parseConfigPatch(patchJson: String): JsonObject {
    if (patchJson.length > SAVE_CONFIG_MAX_CHARS) throw PluginConfigSaveException("saveConfig settings are too large")
    val patch = try {
        Json.parseToJsonElement(patchJson) as? JsonObject
    } catch (e: Exception) {
        null
    } ?: throw PluginConfigSaveException("saveConfig takes a plain object")
    fun clean(e: JsonElement): Boolean = when (e) {
        is JsonObject -> e.all { (k, v) -> k !in PROTOTYPE_KEYS && clean(v) }
        is kotlinx.serialization.json.JsonArray -> e.all(::clean)
        else -> true
    }
    if (!clean(patch)) throw PluginConfigSaveException("saveConfig takes settings that can be saved as JSON")
    return patch
}

private val PROTOTYPE_KEYS = setOf("__proto__", "constructor", "prototype")

/**
 * What a save does, for both apps: store the merge, write the new config into
 * the running plug-in, then the platform's follow-ups ([afterSave]: the
 * library reads again in full; on iOS the active list follows the plug-in's
 * configured answer). Answers the saved settings' JSON.
 */
class PluginConfigSaver(
    private val userConfig: PluginUserConfig,
    /** A lambda so a Koin binding can take [PluginManager] lazily. */
    private val pluginManager: () -> PluginManager,
    private val afterSave: suspend (pluginId: String) -> Unit = {},
) {
    suspend fun save(pluginId: String, patchJson: String): String {
        val saved = userConfig.savePatch(pluginId, parseConfigPatch(patchJson))
        pluginManager().reapplyResolverConfigs()
        try {
            afterSave(pluginId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            com.parachord.shared.platform.Log.w("PluginConfigSave", "after-save step for $pluginId failed: ${e.message}")
        }
        return saved
    }
}

/**
 * The runtime side of the supplier's `saveConfig`, for both apps: what
 * `NativeBridge.saveConfig` does (Android's `@JavascriptInterface`, iOS's
 * JavaScriptCore callable). The answer goes back to
 * `window.__pcSaveConfigCallbacks[id](ok, value)`: the saved settings, or the
 * refusal's words. Nothing in a patch is logged.
 */
class PluginConfigJsCalls(
    private val scope: CoroutineScope,
    private val evaluate: suspend (String) -> Unit,
    private val save: suspend (pluginId: String, patchJson: String) -> String,
) {
    /** One save; false when [callbackId] isn't one the bootstrap mints. */
    fun call(callbackId: String, pluginId: String, patchJson: String): Boolean {
        if (!CALLBACK_ID.matches(callbackId)) return false
        scope.launch {
            val (ok, value) = try {
                true to save(pluginId, patchJson)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val words = (e as? PluginConfigSaveException)?.message ?: "Couldn’t save the plug-in’s settings"
                if (e !is PluginConfigSaveException) {
                    com.parachord.shared.platform.Log.w("PluginConfigSave", "save for $pluginId failed: ${e::class.simpleName}")
                }
                false to JsonPrimitive(words).toString()
            }
            evaluate(
                "window.__pcSaveConfigCallbacks && window.__pcSaveConfigCallbacks['$callbackId'] && " +
                    "window.__pcSaveConfigCallbacks['$callbackId']($ok, $value)",
            )
        }
        return true
    }

    companion object {
        val CALLBACK_ID = Regex("^[A-Za-z0-9_]{1,64}$")
    }
}
