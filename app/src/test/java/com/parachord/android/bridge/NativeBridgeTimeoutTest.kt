package com.parachord.android.bridge

import com.parachord.shared.playback.PlaybackTimeouts
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * Verifies Fix #1 from #1033 (inverted default — fast for resolve/search/stream, explicit opt-in for long):
 * 1. `NativeBridge.httpClientForProfile` defaults to the short fast-fail budget (5s connect / 8s read / 12s call)
 *    for `null` and `"fast"`, and applies the long AI/sync budget (60s read / 120s call) only for `"long"`.
 * 2. Both `resolver-loader.js` copies are identical and lexically bind `window.__parachordFetchLong`
 *    only to explicit `LONG_FETCH_METHODS` (AI, library/playlist/loved sync, recommendations, metadata,
 *    concerts), while leaving resolve/search/stream methods — including helper methods like `this._fetch`
 *    or explicit `window.fetch` — on the fast-fail default `window.fetch`.
 */
class NativeBridgeTimeoutTest {

    private fun newBridge(): NativeBridge = NativeBridge(
        httpClient = OkHttpClient(),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        dataStore = mockk(relaxed = true),
        mbidEnrichment = mockk(relaxed = true),
        appleMusicCatalog = mockk(relaxed = true),
        settingsStore = mockk(relaxed = true),
    )

    @Test
    fun `default plugin http client uses fast timeout and long profile uses extended AI timeout`() {
        val bridge = newBridge()

        val fastClient = bridge.httpClientForProfile("fast")
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS.toInt(), fastClient.connectTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_READ_TIMEOUT_MS.toInt(), fastClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_CALL_TIMEOUT_MS.toInt(), fastClient.callTimeoutMillis)

        val defaultClient = bridge.httpClientForProfile(null)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS.toInt(), defaultClient.connectTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_READ_TIMEOUT_MS.toInt(), defaultClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_CALL_TIMEOUT_MS.toInt(), defaultClient.callTimeoutMillis)

        val longClient = bridge.httpClientForProfile("long")
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS.toInt(), longClient.connectTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_READ_TIMEOUT_MS.toInt(), longClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_CALL_TIMEOUT_MS.toInt(), longClient.callTimeoutMillis)
    }

    @Test
    fun `resolver-loader default fetch is fast and binds long profile only to LONG_FETCH_METHODS`() {
        val androidLoader = File("src/main/assets/js/resolver-loader.js").readText()
        val iosLoader = File("../iosApp/Parachord/Resources/resolver-loader.js").readText()
        assertEquals(androidLoader, iosLoader)

        val bootstrap = File("src/main/assets/js/bootstrap.html").readText()
        val iosRuntime = File("../shared/src/iosMain/kotlin/com/parachord/shared/plugin/IosJsRuntime.kt").readText()
        assert(bootstrap.contains("window.fetch = __makeFetch('fast')"))
        assert(bootstrap.contains("window.__parachordFetchLong = __makeFetch('long')"))
        assert(
            bootstrap.substringAfter("window.iTunesRateLimiter")
                .substringBefore("window.createPluginStorage")
                .contains("window.fetch(url, options)"),
        )
        assert(iosRuntime.contains("window.fetch = __makeFetch('fast')"))
        assert(iosRuntime.contains("window.__parachordFetchLong = __makeFetch('long')"))
        assert(
            iosRuntime.substringAfter("window.iTunesRateLimiter")
                .substringBefore("window.createPluginStorage")
                .contains("window.fetch(url, options)"),
        )
    }

    @Test
    fun `resolver-loader fast vs long fetch routing verified in Node`() {
        val androidLoader = File("src/main/assets/js/resolver-loader.js").readText()
        val hasNode = try {
            ProcessBuilder("node", "--version").start().waitFor() == 0
        } catch (_: Exception) {
            false
        }
        Assume.assumeTrue("node is required to run JS verification", hasNode)

        val script = buildString {
            appendLine("const calls = [];")
            appendLine("global.window = {};")
            appendLine("window.fetch = async (u, opts) => { await Promise.resolve(); calls.push([(opts && opts.timeoutProfile === 'long') ? 'long' : 'fast', u, opts && opts.timeoutProfile]); return { ok: true }; };")
            appendLine("window.__parachordFetchLong = async (u, opts) => { await Promise.resolve(); calls.push([(opts && opts.timeoutProfile === 'fast') ? 'fast' : 'long', u, opts && opts.timeoutProfile]); return { ok: true }; };")
            appendLine("globalThis.fetch = window.fetch;")
            appendLine(
                """
                window.iTunesRateLimiter = {
                  fetch: function(url, options) {
                    return window.fetch(url, options);
                  }
                };
                """.trimIndent(),
            )
            appendLine(androidLoader)
            appendLine(
                """
                (async () => {
                  const loader = new ResolverLoader();
                  const r = loader.createResolverInstance({
                    manifest: { id: 'test', name: 'Test', version: '1.0.0' },
                    capabilities: {},
                    implementation: {
                      _fetch: "async function(u) { return fetch(u); }",
                      _call: "async function(u) { return fetch(u); }",
                      search: "async function(q) { await Promise.resolve(); return fetch('https://x/search'); }",
                      resolve: "async function(a, t) { return this._fetch('https://x/helper'); }",
                      isStreamable: "async function() { return window.fetch('https://x/streamable'); }",
                      itunesSearch: "async function() { return window.iTunesRateLimiter.fetch('https://x/itunes'); }",
                      itunesLong: "async function() { return window.iTunesRateLimiter.fetch('https://x/itunes-long', { timeoutProfile: 'long' }); }",
                      chat: "async function(m) { await Promise.resolve(); return fetch('https://x/chat'); }",
                      getLibrary: "async function() { return this._call('https://x/lib'); }",
                      getRecommendations: "async function() { return fetch('https://x/recs'); }"
                    }
                  });
                  await Promise.all([
                    r.search('a'), r.resolve('a', 't'), r.isStreamable(),
                    r.itunesSearch(), r.itunesLong(),
                    r.chat([]), r.getLibrary(), r.getRecommendations(),
                  ]);
                  const byUrl = Object.fromEntries(calls.map(([profile, url]) => [url, profile]));
                  if (byUrl['https://x/search'] !== 'fast' ||
                      byUrl['https://x/helper'] !== 'fast' ||
                      byUrl['https://x/streamable'] !== 'fast' ||
                      byUrl['https://x/itunes'] !== 'fast' ||
                      byUrl['https://x/itunes-long'] !== 'long' ||
                      byUrl['https://x/chat'] !== 'long' ||
                      byUrl['https://x/lib'] !== 'long' ||
                      byUrl['https://x/recs'] !== 'long') {
                    throw new Error('Unexpected fetch routing: ' + JSON.stringify(calls));
                  }
                })().catch((e) => { console.error(e); process.exit(1); });
                """.trimIndent(),
            )
        }
        val proc = ProcessBuilder("node", "-")
            .redirectErrorStream(true)
            .start()
        proc.outputStream.bufferedWriter().use { it.write(script) }
        val out = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals("Node JS verification failed: $out", 0, exitCode)
    }
}
