package com.parachord.android.plugin

import com.parachord.shared.plugin.JsRuntime
import com.parachord.shared.plugin.PluginFileAccess
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginSyncService
import com.parachord.shared.plugin.WEB_SESSION_RESOLVE_POLL_ATTEMPTS
import com.parachord.shared.ui.ServiceColors
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Covers `PluginInfo.requiredHostBridges`, capability-driven
 * `resolvePollAttempts` (15 s for `webSession` plugins, 6 s otherwise),
 * partial `reloadPlugins(onlyIds)` with awaited async unload, and
 * `PluginSyncService.sync()` passing only added/updated IDs to reload.
 */
@OptIn(ExperimentalEncodingApi::class)
class PluginManagerReloadAndTimeoutTest {

    private class MemoryPluginFiles(
        val bundled: MutableMap<String, String> = mutableMapOf(),
        val cached: MutableMap<String, String> = mutableMapOf(),
    ) {
        val fileAccess: PluginFileAccess = mockk(relaxed = true) {
            every { listBundledPlugins() } answers { bundled.keys.toList() }
            every { readBundledPlugin(any()) } answers {
                val name = firstArg<String>()
                bundled[name] ?: throw IllegalArgumentException("Missing bundled $name")
            }
            every { listCachedPlugins() } answers { cached.keys.toList() }
            every { readCachedPlugin(any()) } answers {
                val name = firstArg<String>()
                cached[name] ?: throw IllegalArgumentException("Missing cached $name")
            }
            every { writeCachedPlugin(any(), any()) } answers {
                cached[firstArg()] = secondArg()
            }
            every { deleteCachedPlugin(any()) } answers {
                cached.remove(firstArg<String>())
                Unit
            }
        }
    }

    private class RecordingJsRuntime(
        private val unloadPendingPolls: Int = 1,
        private val keepResolvePending: Boolean = false,
    ) : JsRuntime {
        override val ready: StateFlow<Boolean> = MutableStateFlow(true)
        val events = mutableListOf<String>()
        val loadedIds = mutableListOf<String>()
        val initedIds = mutableListOf<String>()
        val configAppliedIds = mutableListOf<String>()
        val unloadedTargets = mutableListOf<String>()
        var resolvePollReads = 0

        private var remainingUnloadPending = unloadPendingPolls
        private val unloadKeyRegex = Regex("""window\['(__unloadDone_\d+)'\] = 'pending'""")
        private val unloadPollRegex = Regex("""window\['(__unloadDone_\d+)'\]""")
        private val loadB64Regex = Regex("""atob\('([^']+)'\)""")
        private val initRegex = Regex("""initResolver\('([^']+)'""")
        private val configIdRegex = Regex("""getResolver\('([^']+)'\); if \(!r\) return 'missing'; r\.config =""")
        private val resolvePollRegex = Regex("""window\.__resolveResults\['((?:res|srch)_\d+)'\]""")

        override suspend fun initialize() {}

        override suspend fun evaluate(script: String): String? {
            if (script.contains("__unloadDone_") && script.contains("= 'pending'")) {
                val key = unloadKeyRegex.find(script)?.groupValues?.get(1) ?: "unknown"
                val targetList = Regex("""var ids = \[([^\]]*)\]""").find(script)?.groupValues?.get(1) ?: "all"
                remainingUnloadPending = unloadPendingPolls
                unloadedTargets += targetList
                events += "unload_start:$key:$targetList"
                return null
            }
            if (script.startsWith("window['__unloadDone_") && !script.contains("delete ")) {
                val key = unloadPollRegex.find(script)?.groupValues?.get(1) ?: "unknown"
                if (remainingUnloadPending > 0) {
                    remainingUnloadPending--
                    events += "unload_poll:$key:pending"
                    return "\"pending\""
                }
                events += "unload_poll:$key:ok"
                return "\"ok\""
            }
            if (script.contains("window.__resolverLoader.loadResolver(")) {
                val b64 = loadB64Regex.find(script)?.groupValues?.get(1)
                val id = b64?.let {
                    val json = Base64.decode(it).decodeToString()
                    Regex(""""id"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)
                } ?: "unknown"
                loadedIds += id
                events += "load:$id"
                return null
            }
            if (script == "window.__lastPluginResult") {
                return "\"ok\""
            }
            initRegex.find(script)?.let { match ->
                val id = match.groupValues[1]
                initedIds += id
                events += "init:$id"
                return null
            }
            configIdRegex.find(script)?.let { match ->
                val id = match.groupValues[1]
                configAppliedIds += id
                events += "config:$id"
                return "\"ok\""
            }
            if (keepResolvePending && script.startsWith("window.__resolveResults['") && !script.contains("delete ")) {
                if (resolvePollRegex.containsMatchIn(script)) {
                    resolvePollReads++
                    return "\"pending\""
                }
            }
            return null
        }

        override fun teardown() {}
    }

    private fun axe(
        id: String,
        name: String = id,
        version: String = "1.0.0",
        color: String = "#123456",
        capabilities: String = "{}",
        requires: String? = null,
    ): String {
        val reqPart = requires?.let { ""","requires":$it""" } ?: ""
        return """{"manifest":{"id":"$id","name":"$name","version":"$version","color":"$color"},"capabilities":$capabilities$reqPart,"implementation":{}}"""
    }

    @Test
    fun `parses requiredHostBridges and uses 150 poll attempts only for webSession plugins`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "websession-svc.axe" to axe(
                    id = "websession-svc",
                    name = "Web Session Svc",
                    requires = """{"hostBridges":["webSession"],"optionalHostBridges":["widevine"]}""",
                ),
                "plain-svc.axe" to axe(
                    id = "plain-svc",
                    name = "Plain Svc",
                    requires = """{"optionalHostBridges":["widevine"]}""",
                ),
            ),
        )
        val runtime = RecordingJsRuntime()
        val pm = PluginManager(
            fileAccess = files.fileAccess,
            jsRuntime = runtime,
            appVersion = "1.0.0",
            platform = "android",
            hostBridges = setOf("webSession", "widevine"),
        )
        pm.ensureInitialized()

        val wsInfo = pm.plugins.value.first { it.id == "websession-svc" }
        val plainInfo = pm.plugins.value.first { it.id == "plain-svc" }

        assertEquals(listOf("webSession"), wsInfo.requiredHostBridges)
        assertEquals(listOf("widevine"), wsInfo.optionalHostBridges)
        assertEquals(emptyList<String>(), plainInfo.requiredHostBridges)
        assertEquals(WEB_SESSION_RESOLVE_POLL_ATTEMPTS, pm.resolvePollAttempts("websession-svc"))
        assertEquals(150, pm.resolvePollAttempts("websession-svc"))
        assertEquals(60, pm.resolvePollAttempts("plain-svc"))
        assertEquals(60, pm.resolvePollAttempts("unknown-svc"))
    }

    @Test
    fun `resolve and search poll 150 times for webSession plugin and 60 times otherwise`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "ws.axe" to axe(id = "ws", requires = """{"hostBridges":["webSession"]}"""),
                "plain.axe" to axe(id = "plain"),
            ),
        )
        val runtime = RecordingJsRuntime(keepResolvePending = true)
        val pm = PluginManager(
            fileAccess = files.fileAccess,
            jsRuntime = runtime,
            appVersion = "1.0.0",
            platform = "android",
            hostBridges = setOf("webSession"),
        )
        pm.ensureInitialized()

        runtime.resolvePollReads = 0
        runCatching { pm.resolve("ws", "Artist", "Title", null) }
        assertEquals(150, runtime.resolvePollReads)

        runtime.resolvePollReads = 0
        runCatching { pm.search("ws", "Artist Title") }
        assertEquals(150, runtime.resolvePollReads)

        runtime.resolvePollReads = 0
        runCatching { pm.resolve("plain", "Artist", "Title", null) }
        assertEquals(60, runtime.resolvePollReads)

        runtime.resolvePollReads = 0
        runCatching { pm.search("plain", "Artist Title") }
        assertEquals(60, runtime.resolvePollReads)
    }

    @Test
    fun `partial reloadPlugins awaits unload — touches only target IDs — preserves untouched state`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "achordion.axe" to axe(
                    id = "achordion",
                    name = "Achordion",
                    version = "1.0.0",
                    color = "#111111",
                    capabilities = """{"playbackTelemetry":true}""",
                ),
                "alpha.axe" to axe(id = "alpha", name = "Alpha", version = "1.0.0", color = "#222222"),
                "beta.axe" to axe(id = "beta", name = "Beta", version = "1.0.0", color = "#333333"),
                "hidden.axe" to axe(
                    id = "hidden",
                    name = "Hidden",
                    version = "1.0.0",
                    requires = """{"hostBridges":["missingBridge"]}""",
                ),
            ),
        )
        val runtime = RecordingJsRuntime(unloadPendingPolls = 2)
        val pm = PluginManager(
            fileAccess = files.fileAccess,
            jsRuntime = runtime,
            appVersion = "1.0.0",
            platform = "android",
        )
        pm.resolverConfigProvider = {
            mapOf(
                "achordion" to """{"k":"a"}""",
                "alpha" to """{"k":"1"}""",
                "beta" to """{"k":"2"}""",
                "gamma" to """{"k":"3"}""",
            )
        }
        pm.ensureInitialized()

        runtime.events.clear()
        runtime.loadedIds.clear()
        runtime.initedIds.clear()
        runtime.configAppliedIds.clear()
        runtime.unloadedTargets.clear()

        // Empty set is a complete no-op.
        pm.reloadPlugins(onlyIds = emptySet())
        assertTrue(runtime.events.isEmpty())

        // Update beta and add telemetry plugin gamma.
        files.cached["beta.axe"] = axe(id = "beta", name = "Beta", version = "2.0.0", color = "#444444")
        files.cached["gamma.axe"] = axe(
            id = "gamma",
            name = "Gamma",
            version = "1.0.0",
            color = "#555555",
            capabilities = """{"playbackTelemetry":true}""",
        )

        pm.reloadPlugins(onlyIds = setOf("beta", "gamma"))

        assertEquals(listOf("'beta','gamma'"), runtime.unloadedTargets)
        val unloadOkIdx = runtime.events.indexOfFirst { it.startsWith("unload_poll:") && it.endsWith(":ok") }
        val firstLoadIdx = runtime.events.indexOfFirst { it.startsWith("load:") }
        assertTrue("unload must finish before loading: ${runtime.events}", unloadOkIdx in 0 until firstLoadIdx)

        assertEquals(setOf("beta", "gamma"), runtime.loadedIds.toSet())
        assertEquals(listOf("gamma"), runtime.initedIds)
        assertEquals(setOf("beta", "gamma"), runtime.configAppliedIds.toSet())

        val activeById = pm.plugins.value.associateBy { it.id }
        assertEquals(setOf("achordion", "alpha", "beta", "gamma"), activeById.keys)
        assertEquals("2.0.0", activeById["beta"]?.version)
        assertEquals("1.0.0", activeById["achordion"]?.version)
        assertEquals("1.0.0", activeById["alpha"]?.version)

        val allById = pm.allLoadedPlugins.value.associateBy { it.id }
        assertEquals(setOf("achordion", "alpha", "beta", "gamma", "hidden"), allById.keys)
        assertEquals(0x222222, ServiceColors.color("alpha"))
        assertEquals(0x444444, ServiceColors.color("beta"))
        assertEquals(0x555555, ServiceColors.color("gamma"))
    }

    @Test
    fun `partial reload drops plugin from active plugins if update adds missing host bridge`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "alpha.axe" to axe(id = "alpha", name = "Alpha", version = "1.0.0", color = "#222222"),
                "beta.axe" to axe(id = "beta", name = "Beta", version = "1.0.0", color = "#333333"),
            ),
        )
        val runtime = RecordingJsRuntime(unloadPendingPolls = 0)
        val pm = PluginManager(
            fileAccess = files.fileAccess,
            jsRuntime = runtime,
            appVersion = "1.0.0",
            platform = "android",
        )
        pm.ensureInitialized()
        assertTrue(pm.plugins.value.any { it.id == "beta" })

        files.cached["beta.axe"] = axe(
            id = "beta",
            name = "Beta",
            version = "2.0.0",
            color = "#444444",
            requires = """{"hostBridges":["missingBridge"]}""",
        )

        pm.reloadPlugins(onlyIds = setOf("beta"))

        assertFalse(pm.plugins.value.any { it.id == "beta" })
        assertTrue(pm.plugins.value.any { it.id == "alpha" })
        assertEquals("2.0.0", pm.allLoadedPlugins.value.first { it.id == "beta" }.version)
        assertEquals(0x222222, ServiceColors.color("alpha"))
    }

    @Test
    fun `PluginSyncService reloads only added and updated plugin IDs`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "alpha.axe" to axe(id = "alpha", name = "Alpha", version = "1.0.0"),
                "beta.axe" to axe(id = "beta", name = "Beta", version = "1.0.0"),
            ),
        )
        val runtime = RecordingJsRuntime(unloadPendingPolls = 0)
        val pm = PluginManager(files.fileAccess, runtime, appVersion = "1.0.0", platform = "android")
        pm.ensureInitialized()
        runtime.loadedIds.clear()
        runtime.unloadedTargets.clear()

        val manifest = """
            {"plugins":[
                {"id":"alpha","version":"1.0.0"},
                {"id":"beta","version":"2.0.0"},
                {"id":"gamma","version":"1.0.0"}
            ]}
        """.trimIndent()
        val engine = MockEngine { req ->
            when {
                req.url.encodedPath.endsWith("manifest.json") -> respond(manifest, HttpStatusCode.OK)
                req.url.encodedPath.endsWith("beta.axe") -> respond(axe("beta", "Beta", "2.0.0"), HttpStatusCode.OK)
                req.url.encodedPath.endsWith("gamma.axe") -> respond(axe("gamma", "Gamma", "1.0.0"), HttpStatusCode.OK)
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val syncService = PluginSyncService(
            httpClient = HttpClient(engine),
            pluginManager = pm,
            fileAccess = files.fileAccess,
            getLastSyncTimestamp = { 0L },
            setLastSyncTimestamp = {},
            appVersion = "1.0.0",
            platform = "android",
        )

        val result = syncService.sync()

        assertEquals(listOf("gamma"), result.added)
        assertEquals(listOf("beta"), result.updated)
        assertEquals(1, result.unchanged)
        assertEquals(listOf("'beta','gamma'"), runtime.unloadedTargets)
        assertEquals(setOf("beta", "gamma"), runtime.loadedIds.toSet())
    }

    @Test
    fun `full reloadPlugins unloads all — reloads all — re-inits telemetry — re-applies all configs`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "achordion.axe" to axe(
                    id = "achordion",
                    name = "Achordion",
                    version = "1.0.0",
                    color = "#111111",
                    capabilities = """{"playbackTelemetry":true}""",
                ),
                "alpha.axe" to axe(id = "alpha", name = "Alpha", version = "1.0.0", color = "#222222"),
            ),
        )
        val runtime = RecordingJsRuntime(unloadPendingPolls = 1)
        val pm = PluginManager(files.fileAccess, runtime, appVersion = "1.0.0", platform = "android")
        pm.resolverConfigProvider = {
            mapOf("achordion" to """{"k":"a"}""", "alpha" to """{"k":"1"}""")
        }
        pm.ensureInitialized()

        runtime.events.clear()
        runtime.loadedIds.clear()
        runtime.initedIds.clear()
        runtime.configAppliedIds.clear()
        runtime.unloadedTargets.clear()

        pm.reloadPlugins(onlyIds = null)

        assertEquals(listOf("all"), runtime.unloadedTargets)
        assertEquals(setOf("achordion", "alpha"), runtime.loadedIds.toSet())
        assertEquals(listOf("achordion"), runtime.initedIds)
        assertEquals(setOf("achordion", "alpha"), runtime.configAppliedIds.toSet())
    }

    @Test
    fun `partial reload removes deleted target from plugins — allLoadedPlugins — ServiceColors`() = runTest {
        val files = MemoryPluginFiles(
            bundled = mutableMapOf(
                "alpha.axe" to axe(id = "alpha", name = "Alpha", version = "1.0.0", color = "#222222"),
            ),
            cached = mutableMapOf(
                "temp.axe" to axe(id = "temp", name = "Temp", version = "1.0.0", color = "#999999"),
            ),
        )
        val runtime = RecordingJsRuntime(unloadPendingPolls = 0)
        val pm = PluginManager(files.fileAccess, runtime, appVersion = "1.0.0", platform = "android")
        pm.ensureInitialized()
        assertTrue(pm.plugins.value.any { it.id == "temp" })
        assertEquals(0x999999, ServiceColors.color("temp"))

        files.cached.remove("temp.axe")
        pm.reloadPlugins(onlyIds = setOf("temp"))

        assertFalse(pm.plugins.value.any { it.id == "temp" })
        assertFalse(pm.allLoadedPlugins.value.any { it.id == "temp" })
        assertTrue(pm.plugins.value.any { it.id == "alpha" })
        assertEquals(ServiceColors.DEFAULT, ServiceColors.color("temp"))
        assertEquals(0x222222, ServiceColors.color("alpha"))
    }
}
