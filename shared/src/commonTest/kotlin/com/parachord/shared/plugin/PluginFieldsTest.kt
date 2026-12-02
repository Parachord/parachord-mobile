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
        // No password field (a token passed in the URL, say): the config's plain apiKey.
        assertNull(PluginFields.authFieldKey(listOf(baseUrl, dialect, model)))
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
    fun `a stored config tells whether anything was ever set`() {
        assertFalse(PluginFields.configHasValues("{}"))
        assertFalse(PluginFields.configHasValues(null))
        assertFalse(PluginFields.configHasValues("""{"enabled":true}"""))
        assertTrue(PluginFields.configHasValues("""{"baseUrl":"http://localhost:1234/v1"}"""))
        assertNull(PluginFields.enabledFlag("{}"))
        assertNull(PluginFields.enabledFlag("""{"enabled":"true"}"""))
        assertEquals(true, PluginFields.enabledFlag("""{"enabled":true}"""))
        assertEquals(false, PluginFields.enabledFlag("""{"enabled":false}"""))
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
}
