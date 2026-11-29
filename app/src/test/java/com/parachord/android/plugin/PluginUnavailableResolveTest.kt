package com.parachord.android.plugin

import com.parachord.shared.plugin.JsRuntime
import com.parachord.shared.plugin.PluginFileAccess
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUnavailableException
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.ResolverCoordinator
import com.parachord.shared.resolver.ResolverRuntime
import com.parachord.shared.resolver.ResolverScoring
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #873 (desktop parachord#1697): when the JS runtime doesn't come up, a plugin
 * that isn't loaded used to answer `null`, "asked and found nothing", and was
 * left out of the fan-out entirely. The track was saved with its native sources
 * and no retry, so Bandcamp and SoundCloud were never asked about it again.
 * Now each plugin the runtime would load is asked, throws, lands in
 * `ResolveReport.failed`, and the retry asks it once the runtime is up.
 */
class PluginUnavailableResolveTest {

    private fun axe(id: String) =
        """{"manifest":{"id":"$id","name":"$id","version":"1.0.0"},"capabilities":{"resolve":true},"implementation":{}}"""

    /** A runtime that stays down until [up], then answers each resolve poll with a match. */
    private class LateRuntime : JsRuntime {
        var up = false
        private val _ready = MutableStateFlow(false)
        override val ready: StateFlow<Boolean> = _ready
        val resolvesAsked = mutableListOf<String>()
        override suspend fun initialize() { _ready.value = up }
        override suspend fun evaluate(script: String): String? {
            if (!up) return null
            Regex("getResolver\\('([a-z]+)'\\); if \\(!r\\) throw").find(script)?.let { resolvesAsked += it.groupValues[1] }
            if (script.startsWith("window.__resolveResults['res_")) {
                val body = """{"url":"https://example.com/clover","title":"Clover","artist":"Tundra 212"}"""
                return Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(body))
            }
            return "\"ok\""
        }
        override fun teardown() {}
    }

    private fun manager(runtime: JsRuntime): PluginManager {
        val files = mockk<PluginFileAccess>(relaxed = true) {
            every { listBundledPlugins() } returns listOf("bandcamp.axe", "soundcloud.axe")
            every { readBundledPlugin("bandcamp.axe") } returns axe("bandcamp")
            every { readBundledPlugin("soundcloud.axe") } returns axe("soundcloud")
            every { listCachedPlugins() } returns emptyList()
        }
        return PluginManager(files, runtime, appVersion = "0.9.13", platform = "android")
    }

    /** The resolve path AndroidResolverRuntime takes: natives answer, `.axe` goes through PluginManager.resolve. */
    private fun runtimeOver(pm: PluginManager) = object : ResolverRuntime {
        override val nativeResolverIds = setOf("applemusic")
        override suspend fun resolveNative(
            resolverId: String, query: String, targetTitle: String?, targetArtist: String?, album: String?,
        ) = ResolvedSource(
            url = "applemusic:song:1", sourceType = "applemusic", resolver = "applemusic",
            appleMusicId = "1", confidence = 0.9, matchedTitle = "Clover", matchedArtist = "Tundra 212",
        )
        override suspend fun resolveAxe(
            resolverId: String, query: String, targetTitle: String?, targetArtist: String?, album: String?,
        ): ResolvedSource? = pm.resolve(resolverId, targetArtist ?: "", targetTitle ?: query, null)?.let {
            ResolvedSource(url = "https://example.com/clover", sourceType = resolverId, resolver = resolverId, confidence = 0.9, matchedTitle = "Clover", matchedArtist = "Tundra 212")
        }
    }

    private fun coordinator(pm: PluginManager) = ResolverCoordinator(
        runtime = runtimeOver(pm),
        scoring = ResolverScoring(getResolverOrder = { ResolverScoring.CANONICAL_RESOLVER_ORDER }, getActiveResolvers = { emptyList() }),
        getActive = { emptyList() },
        getDisabled = { emptySet() },
        getPlugins = { pm.resolutionPlugins() },
        resolveSpotify = { _, _ -> null },
    )

    @Test fun `resolve throws while the runtime isn't ready, never answers null`() = runBlocking {
        val pm = manager(LateRuntime())
        try {
            pm.resolve("bandcamp", "Tundra 212", "Clover", null)
            fail("expected PluginUnavailableException")
        } catch (e: PluginUnavailableException) {
            assertTrue(e.message!!.contains("bandcamp"))
        }
    }

    @Test fun `a plugin that isn't loaded throws once the runtime is up`() = runBlocking {
        val runtime = LateRuntime().apply { up = true }
        val pm = manager(runtime)
        pm.ensureInitialized()
        try {
            pm.resolve("youtube", "Tundra 212", "Clover", null)
            fail("expected PluginUnavailableException")
        } catch (_: PluginUnavailableException) {}
    }

    @Test fun `the runtime down, a track keeps its native sources and the plugins are failed — then the retry asks them`() = runBlocking {
        val runtime = LateRuntime()
        val pm = manager(runtime)
        val c = coordinator(pm)

        val first = c.resolveScoredReport("Tundra 212 Clover", "Clover", "Tundra 212")
        assertEquals(listOf("applemusic"), first.sources.map { it.resolver })
        assertEquals(setOf("bandcamp", "soundcloud"), first.failed)
        assertTrue("nothing was evaluated while the runtime was down", runtime.resolvesAsked.isEmpty())

        runtime.up = true
        val retry = c.resolveScoredReport("Tundra 212 Clover", "Clover", "Tundra 212", onlyResolvers = first.failed)
        assertEquals(setOf("bandcamp", "soundcloud"), runtime.resolvesAsked.toSet())
        assertEquals(setOf("bandcamp", "soundcloud"), retry.sources.map { it.resolver }.toSet())
        assertEquals(emptySet<String>(), retry.failed)
        assertNull(retry.sources.firstOrNull { it.resolver == "applemusic" })
    }
}
