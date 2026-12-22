package com.parachord.shared.plugin

import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The host side of a plugin's `settings.configurable` fields (Subsonic's
 * server URL / username / password; plan parachord-mobile#664): what the settings
 * screen edits, where each value lives, and the `config` JSON the plugin
 * receives through [PluginManager.resolverConfigProvider].
 *
 * Storage split (security C4 — encrypt credentials at rest):
 * - `text` fields → the plain [KvStore], as JSON under `plugin_config_<id>`,
 *   never the credential-bearing ones;
 * - `password` fields → [SecureTokenStore] (Keystore / Keychain), one key per
 *   secret, never in plain prefs or backups.
 *
 * - what the plugin saved itself through `this.host.saveConfig`
 *   ([savePatch], desktop parachord#1728: Plex's sign-in token and its
 *   libraries) → [SecureTokenStore] as one JSON object under
 *   `plugin_saved_config_<id>`, since it can hold a token. A patch key that
 *   names a declared field goes to that field's store instead, so a value
 *   lives in one place.
 * - the plugin's own switches (`settings.switches`, [setSwitch], #992) →
 *   the same `plugin_saved_config_<id>` object, as JSON booleans, beside the
 *   `enabled` flag: the plugin reads `config[key] === true`.
 *
 * The plugin's own `isConfigured` decides readiness — this class never
 * second-guesses a plugin's rules.
 */
class PluginUserConfig(
    /** The loaded plugins — a lambda so the Koin binding can take [PluginManager] lazily (no definition cycle, #37). */
    private val plugins: () -> List<PluginManager.PluginInfo>,
    private val kv: KvStore,
    private val secureStore: SecureTokenStore,
    /** Called with the plugin id after a save, so its cached `isConfigured` refreshes ([PluginManager.refreshConfiguredCache]). */
    private val onConfigSaved: suspend (String) -> Unit = {},
) {
    companion object {
        /** KvStore key holding a plugin's text fields as JSON `{field: value}`. */
        const val TEXT_KEY_PREFIX = "plugin_config_"

        /** SecureTokenStore key for one plugin secret. */
        fun secretKey(pluginId: String, field: String): String = "plugin_secret_${pluginId}_$field"

        /** SecureTokenStore key for the settings a plugin saved itself ([savePatch]). */
        fun savedKey(pluginId: String): String = "plugin_saved_config_$pluginId"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Plugins the apps set up themselves: a sign-in (Spotify, SoundCloud,
         * Apple Music, Last.fm, ListenBrainz, Libre.fm), an API key screen (the
         * AI and concert services) or an on/off switch. Most bundled plugins
         * declare `settings.configurable` for desktop's settings page, so the
         * declaration alone can't choose the generic editor: for these it would
         * hide the sign-in, and its empty config would replace the one the app
         * supplies (SoundCloud's token, the Last.fm and ListenBrainz usernames).
         */
        val HOST_CONFIGURED_PLUGIN_IDS: Set<String> = setOf(
            "spotify", "soundcloud", "applemusic", "localfiles", "local-files",
            "lastfm", "listenbrainz", "librefm", "discogs", "wikipedia",
            "chatgpt", "claude", "gemini", "ollama",
            "ticketmaster", "seatgeek", "bandsintown", "songkick",
        )

        /** Whether the plugin's settings are the generic field editor (Subsonic), not a screen of the app's own. */
        fun usesGenericSettings(pluginId: String): Boolean = pluginId !in HOST_CONFIGURED_PLUGIN_IDS
    }

    /** The plugin's configurable fields, in manifest order. */
    fun fields(pluginId: String): List<PluginManager.PluginConfigField> =
        if (!usesGenericSettings(pluginId)) emptyList()
        else plugins().find { it.id == pluginId }?.configFields ?: emptyList()

    /** The value of one field (passwords from the secure store); "" when unset. */
    suspend fun value(pluginId: String, field: PluginManager.PluginConfigField): String =
        if (field.type == "password") {
            secureStore.get(secretKey(pluginId, field.key)).orEmpty()
        } else {
            textValues(pluginId)[field.key].orEmpty()
        }

    /**
     * What the editor shows for one field: its saved value, else the manifest's
     * `default`, else a `select`'s first option ([PluginFields.effectiveValue]).
     */
    suspend fun editorValue(pluginId: String, field: PluginManager.PluginConfigField): String =
        PluginFields.effectiveValue(value(pluginId, field), field)

    /**
     * Save [values] for the plugin's fields (unknown keys ignored; a blank
     * password clears the secret). Every save refreshes the plugin's
     * `isConfigured` answer.
     */
    suspend fun save(pluginId: String, values: Map<String, String>) {
        val fields = fields(pluginId).associateBy { it.key }
        val texts = textValues(pluginId).toMutableMap()
        for ((key, value) in values) {
            val field = fields[key] ?: continue
            if (field.type == "password") {
                if (value.isEmpty()) secureStore.remove(secretKey(pluginId, key))
                else secureStore.set(secretKey(pluginId, key), value)
            } else if (value.isBlank()) {
                texts.remove(key)
            } else {
                texts[key] = value
            }
        }
        kv.setString(TEXT_KEY_PREFIX + pluginId, buildJsonObject { texts.forEach { (k, v) -> put(k, v) } }.toString())
        configCacheMutex.withLock {
            configCache = null
            configGeneration++
        }
        bumpRevision(pluginId)
        onConfigSaved(pluginId)
    }

    /**
     * The plugin's config for [PluginManager.resolverConfigProvider]: the JSON
     * object the plugin receives as `config` — `{ "serverUrl": …, "username": …,
     * "password": … }` for Subsonic — omitting unset fields.
     */
    suspend fun configJson(pluginId: String): String = buildJsonObject {
        if (!usesGenericSettings(pluginId)) {
            // A plug-in the app sets up itself: only its own switches come from
            // here; the rest of its config is the app's (`mergeResolverConfigs`).
            val saved = savedValues(pluginId)
            for (sw in switches(pluginId)) saved[sw.key]?.let { put(sw.key, it) }
            return@buildJsonObject
        }
        for ((key, value) in savedValues(pluginId)) put(key, value)
        for (field in fields(pluginId)) {
            value(pluginId, field).takeIf { it.isNotEmpty() }?.let { put(field.key, it) }
        }
    }.toString()

    /**
     * `this.host.saveConfig(patch)` (desktop parachord#1728): merge [patch]
     * into what's stored for the plugin by desktop's rule
     * ([mergeConfigPatch]: a key replaces, null removes), read fresh, and
     * answer the stored settings' JSON. Only a loaded plugin with generic
     * settings may save: the apps' own sheets keep the others' settings.
     * The patch's values are never logged.
     */
    suspend fun savePatch(pluginId: String, patch: JsonObject): String = saveMutex.withLock {
        if (!usesGenericSettings(pluginId) || plugins().none { it.id == pluginId }) {
            throw PluginConfigSaveException("This app can\u2019t save that plug-in\u2019s settings")
        }
        val fields = fields(pluginId).associateBy { it.key }
        val texts = textValues(pluginId).toMutableMap()
        val rest = LinkedHashMap<String, JsonElement>()
        for ((key, value) in patch) {
            val field = fields[key]
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            when {
                field == null || (value !is JsonNull && text == null) -> rest[key] = value
                field.type == "password" ->
                    if (text.isNullOrEmpty()) secureStore.remove(secretKey(pluginId, key)) else secureStore.set(secretKey(pluginId, key), text)
                text.isNullOrBlank() -> texts.remove(key)
                else -> texts[key] = text
            }
        }
        kv.setString(TEXT_KEY_PREFIX + pluginId, buildJsonObject { texts.forEach { (k, v) -> put(k, v) } }.toString())
        val saved = mergeConfigPatch(savedValues(pluginId), JsonObject(rest))
        if (saved.isEmpty()) secureStore.remove(savedKey(pluginId)) else secureStore.set(savedKey(pluginId), saved.toString())
        configCacheMutex.withLock {
            configCache = null
            configGeneration++
        }
        bumpRevision(pluginId)
        onConfigSaved(pluginId)
        configJson(pluginId)
    }

    private val saveMutex = Mutex()

    private val _revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val _aiRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /**
     * Bumped after every write (a field save, a patch, the AI switch), so a
     * screen that must follow a plug-in's settings — the chat's provider list —
     * recomputes instead of showing what it read before the change.
     */
    val revision: kotlinx.coroutines.flow.StateFlow<Long> = _revision

    /**
     * Bumped alongside [revision] only when the written plug-in is an AI service
     * (`capabilities.chat` / `generate`) or a native AI provider, so AI-only
     * observers (Shuffleupagus's retry latch) ignore unrelated plug-in saves.
     */
    val aiRevision: kotlinx.coroutines.flow.StateFlow<Long> = _aiRevision

    private fun isAiPlugin(pluginId: String): Boolean =
        pluginId in com.parachord.shared.ai.AiPluginProviders.NATIVE_PROVIDER_IDS ||
            plugins().any { it.id == pluginId && PluginFields.isAiService(it) }

    /** Marks the settings as changed; called by every write above. */
    private fun bumpRevision(pluginId: String) {
        _revision.value = _revision.value + 1
        if (isAiPlugin(pluginId)) _aiRevision.value = _aiRevision.value + 1
    }

    /**
     * A chat/generate meta-service's on switch: desktop's `config.enabled`
     * (parachord#1003 / parachord-mobile#398). Kept beside what the plug-in
     * saved itself, since it is part of the config that plug-in reads.
     */
    suspend fun enabledFlag(pluginId: String): Boolean? =
        PluginFields.enabledFlag(savedValues(pluginId).toString())

    /** The plug-in's own switches (`settings.switches`), in manifest order. */
    fun switches(pluginId: String): List<PluginSwitchDef> =
        plugins().find { it.id == pluginId }?.switches ?: emptyList()

    /** The switch rows a settings sheet draws for the plug-in: saved value, else the default. */
    suspend fun switchRows(pluginId: String): List<PluginSwitchRowState> =
        PluginSwitches.rows(switches(pluginId), savedValues(pluginId))

    /**
     * Turn one of the plug-in's own switches on or off: saved in its config as
     * a JSON boolean (desktop's `meta_service_configs[id][key] = on`), so the
     * plug-in reads `config[key] === true`. A key the manifest doesn't declare
     * is ignored.
     */
    suspend fun setSwitch(pluginId: String, key: String, on: Boolean) {
        if (switches(pluginId).none { it.key == key }) return
        saveMutex.withLock {
            val saved = mergeConfigPatch(savedValues(pluginId), buildJsonObject { put(key, on) })
            secureStore.set(savedKey(pluginId), saved.toString())
        }
        dropConfigCache()
        bumpRevision(pluginId)
        onConfigSaved(pluginId)
    }

    /** Switch a chat/generate meta-service on or off (its `config.enabled`). */
    suspend fun setEnabled(pluginId: String, enabled: Boolean) = saveMutex.withLock {
        val saved = mergeConfigPatch(savedValues(pluginId), buildJsonObject { put(PluginFields.ENABLED_KEY, enabled) })
        secureStore.set(savedKey(pluginId), saved.toString())
        dropConfigCache()
        bumpRevision(pluginId)
        // The running plug-in's config is written on the next plug-in call
        // (`applyResolverConfigs`, from `ensureInitialized`), as after a save.
        onConfigSaved(pluginId)
    }

    /**
     * The `config` an `.axe` AI provider is called with: the plug-in's own
     * settings when its sheet edits them (customllm's base URL, dialect and
     * model — desktop's `metaServiceConfigs[id]`), else the API key and model
     * the app saved for it (ollama, a plug-in the app sets up itself).
     */
    suspend fun aiConfig(pluginId: String, apiKey: String = "", model: String = "", endpoint: String = ""): String =
        if (usesGenericSettings(pluginId)) configJson(pluginId) else aiCallConfig(apiKey, model, endpoint)

    private suspend fun dropConfigCache() {
        configCacheMutex.withLock {
            configCache = null
            configGeneration++
        }
    }

    /** What the plugin saved itself ([savePatch]); empty when nothing or unreadable. */
    private fun savedValues(pluginId: String): JsonObject = try {
        secureStore.get(savedKey(pluginId))?.let { json.parseToJsonElement(it) as? JsonObject } ?: JsonObject(emptyMap())
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }

    /**
     * Configs for every loaded plugin edited through the generic editor
     * ([usesGenericSettings]) with configurable fields or settings it saved
     * itself ([savePatch]), and of any other plugin with saved switches
     * ([setSwitch], those values only), for the resolver
     * config provider (merged field by field after the per-service configs,
     * [mergeResolverConfigs], so a plugin's own fields win and its unset ones
     * leave the per-service values in place). Cached — the provider runs before every plugin
     * call, and building this decrypts the secure store once per password
     * field — and the cache drops on [save] or a plugin-set change.
     */
    suspend fun pluginConfigs(): Map<String, String> {
        val plugins = plugins().filter {
            if (usesGenericSettings(it.id)) it.configFields.isNotEmpty() || secureStore.contains(savedKey(it.id))
            // A plug-in the app sets up itself sends only its saved switches.
            else it.switches.isNotEmpty() && secureStore.contains(savedKey(it.id))
        }
        val fingerprint = plugins.joinToString(";") { p ->
            p.id + ":" + p.configFields.joinToString(",") { it.key } + "|" + p.switches.joinToString(",") { it.key }
        }
        val generationAtBuild: Long
        configCacheMutex.withLock {
            val cached = configCache
            if (cached?.first == fingerprint) return cached.second
            generationAtBuild = configGeneration
        }
        val configs = plugins.associate { it.id to configJson(it.id) }
        configCacheMutex.withLock {
            // A save landed while this built: don't store the pre-save configs
            // over the save's cache drop — the next call builds them fresh.
            if (configGeneration == generationAtBuild) configCache = fingerprint to configs
        }
        return configs
    }

    private val configCacheMutex = Mutex()
    private var configCache: Pair<String, Map<String, String>>? = null
    /** Bumped by [save], so an in-flight [pluginConfigs] build doesn't cache stale configs over it. */
    private var configGeneration: Long = 0

    private suspend fun textValues(pluginId: String): Map<String, String> = try {
        val raw = kv.getStringOrNull(TEXT_KEY_PREFIX + pluginId) ?: return emptyMap()
        json.parseToJsonElement(raw).jsonObject.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { key to it }
        }.toMap()
    } catch (_: Exception) {
        emptyMap()
    }
}

/**
 * `active_resolvers` after a field-editor plug-in's config changed (#670): a
 * config that leaves the plug-in configured turns it on, a cleared one turns
 * it off. Where the list holds resolvers (iOS, desktop), the coordinator asks
 * only the ones in it, so a plug-in set up in Settings must join it. Null
 * when nothing changes, including an empty list: nothing has been chosen yet,
 * and an empty list asks every resolver.
 */
fun activeResolversAfterConfig(active: List<String>, pluginId: String, configured: Boolean): List<String>? = when {
    active.isEmpty() -> null
    configured && pluginId !in active -> active + pluginId
    !configured && pluginId in active -> active - pluginId
    else -> null
}

/**
 * The generic field editor's line once the plug-in is set up, under its
 * fields (desktop's `plugin-settings-dialog.js`): the feedback for Save.
 */
const val CREDENTIALS_SAVED = "Credentials saved"

/** Test connection's line when the plug-in's search answered (desktop's wording). */
fun connectionTestOkMessage(resultCount: Int): String =
    "Connected — $resultCount result${if (resultCount == 1) "" else "s"} for \"test\""
