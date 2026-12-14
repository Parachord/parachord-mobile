package com.parachord.shared.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The generic field editor's rules ([PluginFields], #398): the controls a
 * `settings.configurable` field gets, what each shows before anything is saved,
 * where a `dynamic-select`'s models come from, and when a chat/generate
 * meta-service counts as on. Desktop's behaviour for the customllm plug-in
 * (parachord#1003) is the reference.
 */
class PluginFieldsTest {

    private fun field(
        key: String,
        type: String = "text",
        defaultValue: String = "",
        options: List<Pair<String, String>> = emptyList(),
        allowCustom: Boolean = false,
        fallbackOptions: List<Pair<String, String>> = emptyList(),
    ) = PluginManager.PluginConfigField(
        key = key,
        type = type,
        label = key,
        hasDefault = defaultValue.isNotEmpty(),
        defaultValue = defaultValue,
        options = options.map { PluginManager.PluginConfigOption(it.first, it.second) },
        allowCustom = allowCustom,
        fallbackOptions = fallbackOptions.map { PluginManager.PluginConfigOption(it.first, it.second) },
    )

    private val dialect = field(
        "api", "select", defaultValue = "openai",
        options = listOf("openai" to "OpenAI-compatible", "anthropic" to "Anthropic"),
    )
    private val model = field(
        "model", "dynamic-select", defaultValue = "",
        allowCustom = true,
        fallbackOptions = listOf("llama3.1" to "Llama 3.1"),
    )
    private val apiKey = field("apiKey", "password").copy(label = "API key")
    private val baseUrl = field("baseUrl")

    private fun customLlm(
        fields: List<PluginManager.PluginConfigField> = listOf(apiKey, dialect, baseUrl, model),
        requiresAuth: Boolean = false,
    ) = PluginManager.PluginInfo(
        id = "customllm", name = "Custom LLM", version = "1.1.6",
        type = "meta-service",
        capabilities = mapOf("chat" to true, "generate" to true),
        configFields = fields,
        requiresAuth = requiresAuth,
    )

    // ── What the editor shows ───────────────────────────────────────

    @Test
    fun `a saved value wins over the manifest default — which wins over a select's first choice`() {
        assertEquals("https://lm.example/v1", PluginFields.effectiveValue("https://lm.example/v1", baseUrl))
        assertEquals("openai", PluginFields.effectiveValue("", dialect))
        assertEquals("anthropic", PluginFields.effectiveValue("anthropic", dialect))
        val noDefault = field("api", "select", options = listOf("anthropic" to "Anthropic", "openai" to "OpenAI"))
        assertEquals("anthropic", PluginFields.effectiveValue("", noDefault))
        assertEquals("", PluginFields.effectiveValue("", baseUrl))
    }

    @Test
    fun `a model list is the fetched one — else the manifest's fallbackOptions — else a select's options`() {
        val live = listOf(PluginManager.PluginConfigOption("qwen3", "Qwen 3"))
        assertEquals(live, PluginFields.options(model, live))
        assertEquals(model.fallbackOptions, PluginFields.options(model, emptyList()))
        assertEquals(dialect.options, PluginFields.options(dialect, live))
    }

    @Test
    fun `the controls follow the manifest's type`() {
        assertTrue(PluginFields.isSelect(dialect))
        assertTrue(PluginFields.isDynamicSelect(model))
        assertTrue(PluginFields.allowsCustom(model))
        assertTrue(PluginFields.isPassword(apiKey))
        assertTrue(PluginFields.isNumber(field("maxTokens", "number")))
        assertFalse(PluginFields.allowsCustom(field("model", "dynamic-select")))
        assertFalse(PluginFields.isSelect(baseUrl))
    }

    @Test
    fun `the API key is the password field — and its label reads as a key`() {
        assertEquals("apiKey", PluginFields.authFieldKey(listOf(apiKey, dialect, baseUrl, model)))
        assertEquals("token", PluginFields.authFieldKey(listOf(field("token", "password"))))
        // No password field: only a plug-in that says it authenticates with a
        // key names its first non-model field (desktop's apikey branch).
        assertNull(PluginFields.authFieldKey(listOf(baseUrl, dialect, model)))
        assertEquals("baseUrl", PluginFields.authFieldKey(listOf(baseUrl, dialect, model), authType = "apikey"))
        // Desktop's keyLabel: the manifest's own label, `api`/`id` upper-cased
        // ("API key" stays "API key", "api token" becomes "API token").
        assertEquals("API key", PluginFields.authFieldLabel(listOf(apiKey)))
        assertEquals("API key", PluginFields.authFieldLabel(emptyList()))
        assertEquals("API token", PluginFields.authFieldLabel(listOf(field("apiKey", "password").copy(label = "api token"))))
        assertEquals("App ID", PluginFields.authFieldLabel(listOf(field("apiKey", "password").copy(label = "app id"))))
    }

    @Test
    fun `only the endpoint and the dialect refetch a model list`() {
        assertTrue(PluginFields.refetchesModelList("baseUrl"))
        assertTrue(PluginFields.refetchesModelList("endpoint"))
        assertTrue(PluginFields.refetchesModelList("api"))
        assertFalse(PluginFields.refetchesModelList("model"))
        assertFalse(PluginFields.refetchesModelList("maxTokens"))
    }

    @Test
    fun `the model field is the model key with a dynamic-select type`() {
        val fields = listOf(apiKey, dialect, baseUrl, model)
        assertEquals("model", PluginFields.modelField(fields)?.key)
        assertNull(PluginFields.modelField(listOf(apiKey, dialect, baseUrl)))
        assertNull(PluginFields.modelField(listOf(field("model", "select", options = listOf("a" to "A")))))
    }

    // ── listModels answers ─────────────────────────────────────────

    @Test
    fun `a model list reads objects and bare strings — and skips what it cannot read`() {
        assertEquals(
            listOf(
                PluginManager.PluginConfigOption("qwen3", "qwen3 (Qwen 3)"),
                PluginManager.PluginConfigOption("gpt-4o-mini", "gpt-4o-mini"),
            ),
            PluginFields.parseModelOptions("""[{"value":"qwen3","label":"qwen3 (Qwen 3)"},{"value":"gpt-4o-mini"}]"""),
        )
        assertEquals(
            listOf(PluginManager.PluginConfigOption("llama3.1", "llama3.1")),
            PluginFields.parseModelOptions("""["llama3.1"]"""),
        )
        // Malformed entries are skipped; an unreadable answer is no list, never a throw.
        assertEquals(
            listOf(PluginManager.PluginConfigOption("a", "a")),
            PluginFields.parseModelOptions("""["a",{"nope":1},7,null]"""),
        )
        assertEquals(emptyList(), PluginFields.parseModelOptions("not json"))
        assertEquals(emptyList(), PluginFields.parseModelOptions("""{"value":"single"}"""))
        assertEquals(emptyList(), PluginFields.parseModelOptions(null))
    }

    // ── The on switch (desktop's config.enabled) ───────────────────

    @Test
    fun `a service that needs no key is on only when it was switched on`() {
        val plugin = customLlm()
        // Nothing saved, no flag: off — a base URL or a key alone must not enable it.
        assertFalse(PluginFields.aiServiceSwitchState(plugin, configJson = "{}").checked)
        assertFalse(
            PluginFields.aiServiceSwitchState(
                plugin,
                configJson = """{"baseUrl":"http://localhost:1234/v1","model":"qwen3"}""",
            ).checked,
        )
        val off = PluginFields.aiServiceSwitchState(plugin, configJson = """{"baseUrl":"x","enabled":false}""")
        assertFalse(off.checked)
        assertFalse(off.disabled)
        assertTrue(PluginFields.aiServiceSwitchState(plugin, configJson = """{"baseUrl":"x","enabled":true}""").checked)
        // The explicit flag is what wins, whatever else is stored.
        assertTrue(PluginFields.aiServiceSwitchState(plugin, configJson = "{}", enabled = true).checked)
    }

    @Test
    fun `a service that needs a key is locked until it has one — then on unless switched off`() {
        val plugin = customLlm(requiresAuth = true)
        val locked = PluginFields.aiServiceSwitchState(plugin, configJson = """{"baseUrl":"http://localhost"}""")
        assertTrue(locked.disabled)
        assertFalse(locked.checked)
        assertEquals("Add your API key below first", locked.hint)

        val withKey = """{"apiKey":"sk-abc"}"""
        assertTrue(PluginFields.aiServiceSwitchState(plugin, configJson = withKey).checked)
        assertFalse(PluginFields.aiServiceSwitchState(plugin, configJson = """{"apiKey":"sk-abc","enabled":false}""").checked)
    }

    @Test
    fun `only a chat or generate meta-service is switched this way`() {
        assertTrue(PluginFields.isAiService(customLlm()))
        assertTrue(PluginFields.usesAiSwitch(customLlm()))
        // A music plug-in, a meta-service without AI, and a service the app sets up itself.
        assertFalse(PluginFields.isAiService(PluginManager.PluginInfo("subsonic", "Subsonic", "1", type = "resolver")))
        assertFalse(
            PluginFields.isAiService(
                PluginManager.PluginInfo("wikipedia", "Wikipedia", "1", type = "meta-service", capabilities = mapOf("biography" to true)),
            ),
        )
        assertTrue(PluginFields.isAiService(PluginManager.PluginInfo("ollama", "Ollama", "1", type = "meta-service", capabilities = mapOf("chat" to true))))
        assertFalse(
            PluginFields.usesAiSwitch(PluginManager.PluginInfo("ollama", "Ollama", "1", type = "meta-service", capabilities = mapOf("chat" to true))),
        )
        assertFalse(PluginFields.aiServiceSwitchState(PluginManager.PluginInfo("x", "X", "1"), "{}").shown)
    }

    @Test
    fun `the stored on switch is read as a boolean — whatever else the config holds`() {
        assertNull(PluginFields.enabledFlag("{}"))
        assertNull(PluginFields.enabledFlag(null))
        assertNull(PluginFields.enabledFlag("""{"enabled":"true"}"""))
        assertEquals(true, PluginFields.enabledFlag("""{"enabled":true}"""))
        assertEquals(false, PluginFields.enabledFlag("""{"enabled":false}"""))
    }

    // ── The control, the key field, and a save's refetch ───────────

    @Test
    fun `the control follows the manifest's type — a model id may be a picker or free text`() {
        assertEquals(PluginFields.Control.CHOICE, PluginFields.control(dialect))
        assertEquals(PluginFields.Control.PASSWORD, PluginFields.control(apiKey))
        assertEquals(PluginFields.Control.NUMBER, PluginFields.control(field("maxTokens", "number")))
        assertEquals(PluginFields.Control.TEXT, PluginFields.control(baseUrl))
        // allowCustom: a typed id with suggestions, not a closed list.
        assertEquals(PluginFields.Control.SUGGESTIONS, PluginFields.control(model))
        assertEquals(
            PluginFields.Control.CHOICE,
            PluginFields.control(field("model", "dynamic-select", fallbackOptions = listOf("a" to "A"))),
        )
    }

    @Test
    fun `a client id or username can be the key field — never the model`() {
        val fields = listOf(field("clientId"), field("model", "dynamic-select"))
        // Desktop's apikey branch: the first field that isn't the model.
        assertEquals("clientId", PluginFields.authFieldKey(fields, authType = "apikey"))
        assertEquals("API key", PluginFields.authFieldLabel(listOf(field("clientId").copy(label = "API key"))))
        // A password field still wins over an earlier text field.
        assertEquals("token", PluginFields.authFieldKey(listOf(field("clientId"), field("token", "password")), "apikey"))
        assertNull(PluginFields.authFieldKey(listOf(field("model", "dynamic-select")), "apikey"))
    }

    @Test
    fun `a key filed under any name still unlocks the service`() {
        val needsKey = customLlm(requiresAuth = true)
        // Desktop's hasKey: the plug-in's own key field, the first field that
        // isn't the model, or a plain apiKey.
        assertTrue(PluginFields.hasKey(needsKey, """{"apiKey":"sk-1"}"""))
        assertFalse(PluginFields.hasKey(needsKey, """{"api":"openai"}"""))
        assertFalse(PluginFields.hasKey(needsKey, "{}"))
        // A plug-in whose first field is its endpoint (no key of its own) reads
        // a saved endpoint as the thing it needed, as desktop's authFieldOf does.
        val endpointFirst = customLlm(fields = listOf(baseUrl, model), requiresAuth = true)
        assertTrue(PluginFields.hasKey(endpointFirst, """{"baseUrl":"http://localhost:1234/v1"}"""))
        // A key the manifest files elsewhere (`clientId`) is found too.
        val withClientId = customLlm(fields = listOf(field("clientId"), baseUrl, model), requiresAuth = true)
        assertTrue(PluginFields.hasKey(withClientId, """{"clientId":"abc"}"""))
        assertFalse(PluginFields.aiServiceSwitchState(withClientId, """{"clientId":"abc"}""").disabled)
    }

    @Test
    fun `a save refetches the model list only when the endpoint — dialect or key — changed`() {
        val fields = listOf(apiKey, dialect, baseUrl, model)
        fun refetch(before: Map<String, String>, saved: Map<String, String>) =
            PluginFields.saveRefetchesModelList(fields, before, saved)

        val before = mapOf("baseUrl" to "http://localhost:1234/v1", "api" to "openai", "apiKey" to "sk-1", "maxTokens" to "1024")
        // The endpoint, the dialect or the key: what the server serves follows them.
        assertTrue(refetch(before, mapOf("baseUrl" to "http://studio.example/v1")))
        assertTrue(refetch(before, mapOf("api" to "anthropic")))
        assertTrue(refetch(before, mapOf("apiKey" to "sk-2")))
        // A re-save of the same values, or an unrelated field: no request.
        assertFalse(refetch(before, mapOf("baseUrl" to "http://localhost:1234/v1")))
        assertFalse(refetch(before, mapOf("maxTokens" to "2048")))
        assertFalse(refetch(before, emptyMap()))
        // A plug-in with no model field has no list to refetch.
        assertFalse(PluginFields.saveRefetchesModelList(listOf(apiKey, baseUrl), before, mapOf("baseUrl" to "x")))
    }

    // ── The config an AI plug-in is called with ────────────────────

    @Test
    fun `an AI call for a plug-in the app configures carries the app's key and model`() {
        assertEquals(
            """{"apiKey":"sk-app","model":"gpt-4o-mini"}""",
            aiCallConfig(apiKey = "sk-app", model = "gpt-4o-mini"),
        )
        assertEquals("""{"model":"llama3.1"}""", aiCallConfig(apiKey = "", model = "llama3.1"))
        assertEquals("""{"endpoint":"http://localhost:11434"}""", aiCallConfig(apiKey = "", model = "", endpoint = "http://localhost:11434"))
        assertEquals("{}", aiCallConfig(apiKey = "", model = ""))
    }

    // ── AI provider model selection & save rules ───────────────────

    @Test
    fun `effectiveAiModel keeps a saved model even before dynamic options load`() {
        val opts = listOf(
            PluginManager.PluginConfigOption("gemini-2.0-flash", "Gemini 2.0 Flash"),
            PluginManager.PluginConfigOption("gemini-2.5-flash", "Gemini 2.5 Flash"),
        )
        // Saved model wins over manifest default and first option, even when not in options.
        assertEquals("gemini-2.5-pro", PluginFields.effectiveAiModel("gemini-2.5-pro", "gemini-2.5-flash", opts))
        // Unset saved model uses manifest default rather than the alphabetically first option.
        assertEquals("gemini-2.5-flash", PluginFields.effectiveAiModel("", "gemini-2.5-flash", opts))
        // When both saved model and default are blank, falls back to first option.
        assertEquals("gemini-2.0-flash", PluginFields.effectiveAiModel("", "", opts))
        assertEquals("", PluginFields.effectiveAiModel("", "", emptyList()))
    }

    @Test
    fun `aiModelOptions prefers plugin options and falls back to shared defaults`() {
        val live = listOf(PluginManager.PluginConfigOption("gemini-2.5-pro", "Gemini 2.5 Pro"))
        assertEquals(live, PluginFields.aiModelOptions("gemini", live))
        assertEquals(
            listOf(
                PluginManager.PluginConfigOption("gemini-2.5-flash", "Gemini 2.5 Flash"),
                PluginManager.PluginConfigOption("gemini-2.5-pro", "Gemini 2.5 Pro"),
            ),
            PluginFields.aiModelOptions("gemini", emptyList()),
        )
        assertTrue(PluginFields.aiModelOptions("unknown", emptyList()).isEmpty())
    }

    @Test
    fun `canSaveAiProvider enables Save for key or model changes`() {
        assertTrue(PluginFields.canSaveAiProvider(apiKeyInput = "", selectedModel = "gemini-2.5-pro"))
        assertTrue(PluginFields.canSaveAiProvider(apiKeyInput = "AIza123", selectedModel = ""))
        assertFalse(PluginFields.canSaveAiProvider(apiKeyInput = "", selectedModel = ""))
    }

    @Test
    fun `hasDynamicModel follows manifest dynamic-select field and falls back before load`() {
        val gemini = customLlm(fields = listOf(apiKey, model.copy(allowCustom = false))).copy(id = "gemini")
        val claude = customLlm(fields = listOf(apiKey, field("model", "select", options = listOf("a" to "A")))).copy(id = "claude")
        assertTrue(PluginFields.hasDynamicModel(listOf(gemini, claude), "gemini"))
        assertFalse(PluginFields.hasDynamicModel(listOf(gemini, claude), "claude"))
        // Before plugins load, known dynamic AI providers return true.
        assertTrue(PluginFields.hasDynamicModel(emptyList(), "gemini"))
        assertTrue(PluginFields.hasDynamicModel(emptyList(), "chatgpt"))
        assertTrue(PluginFields.hasDynamicModel(emptyList(), "claude"))
        assertFalse(PluginFields.hasDynamicModel(emptyList(), "unknown"))
    }
}
