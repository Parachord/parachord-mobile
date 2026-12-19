package com.parachord.android.plugin

import com.parachord.shared.plugin.JsRuntime
import com.parachord.shared.plugin.PluginFileAccess
import com.parachord.shared.plugin.PluginManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** [PluginManager.confirmSources]: the host call behind the shared `confirmPick` (#1007). */
class PluginConfirmSourcesTest {

    private class Runtime(private val answer: String) : JsRuntime {
        override val ready = MutableStateFlow(false)
        val calls = mutableListOf<String>()
        override suspend fun initialize() { ready.value = true }
        override suspend fun evaluate(script: String): String? {
            if ("r.confirmSources(" in script) calls += script
            if (script.startsWith("window.__resolveResults['cfs_")) {
                return Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(answer))
            }
            return "\"ok\""
        }
        override fun teardown() {}
    }

    private fun axe(id: String, implementation: String) =
        """{"manifest":{"id":"$id","name":"$id","version":"1.0.0"},"capabilities":{"resolve":true},"implementation":{$implementation}}"""

    private fun manager(runtime: JsRuntime): PluginManager {
        val files = mockk<PluginFileAccess>(relaxed = true) {
            every { listBundledPlugins() } returns listOf("bandcamp.axe", "soundcloud.axe")
            every { readBundledPlugin("bandcamp.axe") } returns axe("bandcamp", "\"confirmSources\":\"async function(t){return t}\"")
            every { readBundledPlugin("soundcloud.axe") } returns axe("soundcloud", "")
            every { listCachedPlugins() } returns emptyList()
        }
        return PluginManager(files, runtime, appVersion = "99.0.0", platform = "android").also { runBlocking { it.ensureInitialized() } }
    }

    @Test fun `the plug-in gets the tracks JSON intact and its answer comes back`() = runBlocking {
        val runtime = Runtime("""[{"streamable":false}]""")
        val tracks = """[{"title":"Кино 'quoted' é","artist":"A"}]"""
        assertEquals("""[{"streamable":false}]""", manager(runtime).confirmSources("bandcamp", tracks))
        val b64 = Regex("atob\\('([^']+)'\\)").find(runtime.calls.single())!!.groupValues[1]
        assertEquals(tracks, String(Base64.getDecoder().decode(b64), Charsets.UTF_8))
    }

    @Test fun `a plug-in without confirmSources isn't called`() = runBlocking {
        val runtime = Runtime("[]")
        assertNull(manager(runtime).confirmSources("soundcloud", "[]"))
        assertTrue(runtime.calls.isEmpty())
    }

    @Test fun `an error from the plug-in is no answer`() = runBlocking {
        assertNull(manager(Runtime("error:HTTP 500")).confirmSources("bandcamp", "[]"))
    }
}
