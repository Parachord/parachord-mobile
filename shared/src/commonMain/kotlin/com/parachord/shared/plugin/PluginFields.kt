package com.parachord.shared.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * The generic field editor's rules, ported from desktop's plugin settings
 * (parachord#1003, the customllm plug-in; parachord-mobile#398). One place for
 * both apps: which control a `settings.configurable` field gets, what it shows,
 * where a model list comes from, and whether a chat/generate meta-service is on.
 *
 * Desktop renders these fields by manifest type, never by plugin id:
 * - `text` / `password` / `number` → a text field;
 * - `select` → its `options`;
 * - `dynamic-select` → the plug-in's `listModels(config)` answer, falling back
 *   to its own `fallbackOptions`, and with `allowCustom` a free-text field whose
 *   suggestions are those options (an id the endpoint doesn't list still saves).
 *
 * A field's saved value wins over its manifest `default`, which wins over a
 * `select`'s first option ([effectiveValue]). The default is what the editor
 * shows before anything is saved; the plug-in's config still carries only what
 * the person saved (desktop saves on change, the phones on Save), and every
 * `.axe` falls back to its own default for a key it never got.
 *
 * Pure — no storage, no UI: [PluginUserConfig] holds the values and each app
 * draws the controls.
 */
object PluginFields {
    const val TEXT = "text"
    const val PASSWORD = "password"
    const val SELECT = "select"
    const val DYNAMIC_SELECT = "dynamic-select"
    const val NUMBER = "number"

    /**
     * The fields whose change refetches a `dynamic-select` model list, as
     * desktop's AI settings do: the endpoint and the dialect decide which
     * models the server can serve.
     */
    val MODEL_REFETCH_KEYS: Set<String> = setOf("baseUrl", "endpoint", "api")

    /** Whether changing [key] (a field a person just saved) should refetch the model list. */
    fun refetchesModelList(key: String): Boolean = key in MODEL_REFETCH_KEYS

    /**
     * The control a field gets (desktop's render branches). Both apps switch on
     * this, so neither decides from the raw type string — a new type is handled
     * once, here.
     */
    enum class Control {
        /** A one-line text field. */
        TEXT,
        /** A text field that hides what is typed (secure store). */
        PASSWORD,
        /** A number keyboard (a token budget). */
        NUMBER,
        /** A picker of the field's own choices: a `select`, or a `dynamic-select` that only takes its models. */
        CHOICE,
        /** Free text whose suggestions are a model list (`allowCustom`): an id the endpoint doesn't list still saves. */
        SUGGESTIONS,
    }

    fun control(field: PluginManager.PluginConfigField): Control = when {
        isPassword(field) -> Control.PASSWORD
        isNumber(field) -> Control.NUMBER
        isSelect(field) -> Control.CHOICE
        isDynamicSelect(field) -> if (field.allowCustom) Control.SUGGESTIONS else Control.CHOICE
        else -> Control.TEXT
    }

    fun isPassword(field: PluginManager.PluginConfigField): Boolean = field.type == PASSWORD
    fun isSelect(field: PluginManager.PluginConfigField): Boolean = field.type == SELECT
    fun isDynamicSelect(field: PluginManager.PluginConfigField): Boolean = field.type == DYNAMIC_SELECT
    fun isNumber(field: PluginManager.PluginConfigField): Boolean = field.type == NUMBER

    /** A free-text field with suggestions: `dynamic-select` + `allowCustom` (customllm's model). */
    fun allowsCustom(field: PluginManager.PluginConfigField): Boolean =
        isDynamicSelect(field) && field.allowCustom

    /**
     * The field the sheet calls the key: the first `password` field, else — for
     * a plug-in that authenticates with a key (`authType` `apikey`) — the first
     * field that isn't the model (desktop's AI-settings `authFieldKey`).
     * [hasKey] is the wider test: a service can carry its key under any field.
     */
    fun authFieldKey(fields: List<PluginManager.PluginConfigField>, authType: String? = null): String? =
        fields.firstOrNull { it.type == PASSWORD }?.key
            ?: if (authType == "apikey") fields.firstOrNull { it.key != "model" }?.key else null

    /**
     * That field's label, for "Add your API key below first": desktop's
     * `keyLabel` — its manifest label, `api` and `id` upper-cased, the first
     * letter capitalized, "API key" when the manifest gives none.
     */
    fun authFieldLabel(fields: List<PluginManager.PluginConfigField>, authType: String? = null): String {
        val key = authFieldKey(fields, authType)
        val label = fields.firstOrNull { it.key == key }?.label?.takeIf { it.isNotBlank() } ?: "API key"
        val words = label.lowercase().split(' ', '\t', '\n').filter { it.isNotEmpty() }.map {
            when (it) {
                "api" -> "API"
                "id" -> "ID"
                else -> it
            }
        }
        val normalized = words.joinToString(" ")
        return normalized.replaceFirstChar { it.uppercase() }
    }

    /**
     * What the editor shows for a field: the saved value, else the manifest's
     * `default`, else a `select`'s first option. "" when none of them give one.
     */
    fun effectiveValue(saved: String, field: PluginManager.PluginConfigField): String {
        if (saved.isNotBlank()) return saved
        if (field.defaultValue.isNotBlank()) return field.defaultValue
        return if (isSelect(field)) field.options.firstOrNull()?.value.orEmpty() else ""
    }

    /**
     * The choices to show for a field: a `select`'s own, or a `dynamic-select`'s
     * live answer, else its `fallbackOptions` (desktop's render precedence).
     * A custom (free-text) model field shows the same choices as suggestions.
     */
    fun options(
        field: PluginManager.PluginConfigField,
        fetched: List<PluginManager.PluginConfigOption> = emptyList(),
    ): List<PluginManager.PluginConfigOption> = when {
        isDynamicSelect(field) -> fetched.ifEmpty { field.fallbackOptions }
        else -> field.options
    }

    /** The label of [value] among [options], else the value itself. */
    fun labelOf(options: List<PluginManager.PluginConfigOption>, value: String): String =
        options.firstOrNull { it.value == value }?.label ?: value

    /**
     * Whether a stored config holds the key a service needs. Desktop's
     * `hasKey`: `config[authFieldOf(plugin)] || config.apiKey`, where
     * `authFieldOf` is the first field that isn't the model — so a key a
     * plug-in files under another name still unlocks it.
     */
    fun hasKey(plugin: PluginManager.PluginInfo, configJson: String?): Boolean {
        val firstNonModel = plugin.configFields.firstOrNull { it.key != "model" }?.key
        return listOfNotNull(authFieldKey(plugin.configFields, plugin.authType), firstNonModel, "apiKey")
            .any { storedValue(configJson, it).isNotBlank() }
    }

    /**
     * A plug-in's `listModels(config)` answer: `[{ value, label }]` (customllm)
     * or bare strings (chatgpt's older plugins). A malformed entry is skipped,
     * an unreadable answer is no list — never a throw, so a server that doesn't
     * implement the route just shows fewer suggestions.
     */
    fun parseModelOptions(raw: String?): List<PluginManager.PluginConfigOption> {
        if (raw.isNullOrBlank()) return emptyList()
        val element = try { json.parseToJsonElement(raw) } catch (_: Exception) { return emptyList() }
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { entry ->
            when (entry) {
                // A model id is a string; a bare number or boolean is not one.
                is JsonPrimitive -> entry.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    ?.let { PluginManager.PluginConfigOption(it, it) }
                is JsonObject -> {
                    fun text(key: String) = (entry[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    (text("value") ?: text("id"))?.takeIf { it.isNotBlank() }?.let { value ->
                        PluginManager.PluginConfigOption(value, text("label") ?: value)
                    }
                }
                else -> null
            }
        }
    }

    /**
     * The `dynamic-select` model field — the only one a `listModels` call
     * serves, and the one the editor fetches a list for. A static `select`
     * model field is found by key alone: see
     * [PluginManager.modelChoices].
     */
    fun modelField(fields: List<PluginManager.PluginConfigField>): PluginManager.PluginConfigField? =
        fields.firstOrNull { it.key == "model" && isDynamicSelect(it) }

    /** The key the AI services' on switch is stored under (desktop's `config.enabled`). */
    const val ENABLED_KEY = "enabled"

    /** The stored on switch of a config: true / false, or null when it was never set. */
    fun enabledFlag(configJson: String?): Boolean? {
        if (configJson.isNullOrBlank()) return null
        val obj = try { json.parseToJsonElement(configJson) as? JsonObject } catch (_: Exception) { null }
        return (obj?.get(ENABLED_KEY) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    }

    /**
     * Whether a meta-service is one of the AI services desktop gates with an
     * explicit on switch (`capabilities.chat` / `generate`).
     */
    fun isAiService(plugin: PluginManager.PluginInfo): Boolean =
        plugin.type == "meta-service" && (plugin.capabilities["chat"] == true || plugin.capabilities["generate"] == true)

    /**
     * Whether a plug-in's sheet shows that explicit on switch rather than the
     * plain meta-service toggle: a chat/generate service that edits its own
     * fields in the sheet (#398). The services the app sets up itself (ollama)
     * keep their own toggle, as before.
     */
    fun usesAiSwitch(plugin: PluginManager.PluginInfo): Boolean =
        isAiService(plugin) && PluginUserConfig.usesGenericSettings(plugin.id)

    /**
     * Port of desktop's `pluginSwitchState` for an AI meta-service with a key
     * of its own (desktop's `isGatedService` branch, parachord#1003):
     * - a service that needs a key and has none is off and locked — "Add your
     *   API key below first";
     * - a service that needs a key it has is on unless it was switched off
     *   (`enabled !== false`);
     * - a service that needs no key is on only when it was switched on
     *   (`enabled === true`): a saved key or base URL doesn't count, so a local
     *   server nobody pointed at the AI isn't quietly answering for it.
     *
     * [configJson] is the plug-in's stored config, [enabled] its flag read from
     * it ([enabledFlag]). Off unless [isAiService].
     */
    fun aiServiceSwitchState(
        plugin: PluginManager.PluginInfo,
        configJson: String?,
        enabled: Boolean? = enabledFlag(configJson),
    ): PluginSwitchState {
        if (!isAiService(plugin)) return PluginSwitchState(shown = false, checked = false, disabled = true, hint = "")
        val hint = enableSwitchHint(plugin)
        return when {
            plugin.requiresAuth && !hasKey(plugin, configJson) ->
                PluginSwitchState(
                    shown = true,
                    checked = false,
                    disabled = true,
                    hint = "Add your ${authFieldLabel(plugin.configFields, plugin.authType)} below first",
                )
            plugin.requiresAuth -> PluginSwitchState(shown = true, checked = enabled != false, disabled = false, hint = hint)
            else -> PluginSwitchState(shown = true, checked = enabled == true, disabled = false, hint = hint)
        }
    }

    /**
     * A config JSON from a sheet's field values — what the editor holds for a
     * plug-in, for a rule that reads the config before it is saved.
     */
    fun configJsonOf(values: Map<String, String>): String = JsonObject(
        values.filterValues { it.isNotBlank() }.mapValues { JsonPrimitive(it.value) },
    ).toString()

    /**
     * Whether a save should refetch the model list, as desktop does on change:
     * the endpoint or the dialect decides what the server serves, and the key
     * can unlock the list. Compares with what was saved before, so saving an
     * unrelated field (a token budget) asks the plug-in nothing.
     */
    fun saveRefetchesModelList(
        fields: List<PluginManager.PluginConfigField>,
        before: Map<String, String>,
        saved: Map<String, String>,
    ): Boolean {
        if (modelField(fields) == null) return false
        val key = authFieldKey(fields)
        return saved.any { (field, value) ->
            (refetchesModelList(field) || field == key) && value != before[field].orEmpty()
        }
    }

    /** One key's stored text value in a config JSON ("" when unset). */
    fun storedValue(configJson: String?, key: String): String {
        if (configJson.isNullOrBlank()) return ""
        val obj = try { json.parseToJsonElement(configJson) as? JsonObject } catch (_: Exception) { null }
        return (obj?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    }

    /**
     * The model an AI provider's settings picker shows and uses (desktop:
     * `metaServiceConfigs[id]?.model || modelSetting?.default || ""`): the
     * user's saved choice (kept even if a live fetch omits it or hasn't
     * completed yet), else the plugin manifest's `default`, else the first
     * offered option.
     */
    fun effectiveAiModel(
        savedModel: String,
        pluginDefault: String,
        options: List<PluginManager.PluginConfigOption> = emptyList(),
    ): String = savedModel.takeIf { it.isNotBlank() }
        ?: pluginDefault.takeIf { it.isNotBlank() }
        ?: options.firstOrNull()?.value.orEmpty()

    /**
     * Last-resort model choices for the native AI providers before their `.axe`
     * plugins finish loading: a copy of each bundled manifest's model
     * `fallbackOptions`, value and label alike. `AiFallbackModelsTest` (`:app`)
     * fails when a bundled plugin's list changes and this one doesn't.
     */
    fun fallbackAiModelOptions(providerId: String): List<PluginManager.PluginConfigOption> = when (providerId) {
        "chatgpt" -> listOf(
            PluginManager.PluginConfigOption("gpt-4o-mini", "GPT-4o Mini"),
            PluginManager.PluginConfigOption("gpt-4o", "GPT-4o"),
        )
        "claude" -> listOf(
            PluginManager.PluginConfigOption("claude-opus-5-5", "Claude Opus 5.5"),
            PluginManager.PluginConfigOption("claude-sonnet-5-5", "Claude Sonnet 5.5"),
            PluginManager.PluginConfigOption("claude-haiku-5-5", "Claude Haiku 5.5"),
        )
        "gemini" -> listOf(
            PluginManager.PluginConfigOption("gemini-2.5-flash", "Gemini 2.5 Flash"),
            PluginManager.PluginConfigOption("gemini-2.5-pro", "Gemini 2.5 Pro"),
        )
        "ollama" -> listOf(
            PluginManager.PluginConfigOption("llama3.1", "Llama 3.1 (8B)"),
            PluginManager.PluginConfigOption("qwen3", "Qwen 3"),
            PluginManager.PluginConfigOption("gemma3", "Gemma 3"),
        )
        else -> emptyList()
    }

    /**
     * The model choices to show in an AI provider's picker: the plugin's
     * `modelChoices` answer (`listModels` falling back to manifest
     * `fallbackOptions` / `options`), or [fallbackAiModelOptions] when the
     * plugin hasn't loaded yet.
     */
    fun aiModelOptions(
        providerId: String,
        fetched: List<PluginManager.PluginConfigOption>,
    ): List<PluginManager.PluginConfigOption> = fetched.ifEmpty { fallbackAiModelOptions(providerId) }

    /**
     * Whether Save in an AI provider's settings should be enabled: whenever
     * a new API key is entered or a model is selected (so model-only changes
     * save without re-entering the API key).
     */
    fun canSaveAiProvider(
        apiKeyInput: String,
        selectedModel: String,
    ): Boolean = apiKeyInput.isNotBlank() || selectedModel.isNotBlank()

    /**
     * Whether a plugin's `model` field is `dynamic-select` (shows "Refresh models"),
     * falling back to the known dynamic AI providers before plugins finish loading.
     */
    fun hasDynamicModel(
        plugins: List<PluginManager.PluginInfo>,
        pluginId: String,
    ): Boolean = plugins.firstOrNull { it.id == pluginId }
        ?.let { modelField(it.configFields) != null }
        ?: (pluginId in setOf("chatgpt", "claude", "gemini"))

    private val json = Json { ignoreUnknownKeys = true }
}

/**
 * The config an `.axe` AI provider is called with when the app, not the plug-in,
 * holds its settings: the API key and model the app saved for it (desktop keeps
 * both in `metaServiceConfigs[id]`, one object). A plug-in that edits its own
 * fields is called with those instead ([PluginUserConfig.aiConfig]).
 */
fun aiCallConfig(apiKey: String, model: String, endpoint: String = ""): String {
    val out = LinkedHashMap<String, JsonElement>()
    if (apiKey.isNotBlank()) out["apiKey"] = JsonPrimitive(apiKey)
    if (model.isNotBlank()) out["model"] = JsonPrimitive(model)
    if (endpoint.isNotBlank()) out["endpoint"] = JsonPrimitive(endpoint)
    return JsonObject(out).toString()
}
