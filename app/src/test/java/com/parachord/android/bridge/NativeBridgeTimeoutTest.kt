package com.parachord.android.bridge

import com.parachord.shared.playback.PlaybackTimeouts
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Verifies Fix #1 from #1033:
 * 1. `NativeBridge.httpClientForProfile` defaults to the long AI/plugin budget (60s read / 120s call)
 *    and applies the short fast-fail budget (5s connect / 8s read / 12s call) only for `"fast"`.
 * 2. Both `resolver-loader.js` copies are identical and lexically bind `window.__parachordFetchFast`
 *    only to fast resolve/search/stream methods while leaving AI (`chat`/`generate`) and sync
 *    (`getLibrary`/`getPlaylists`) on global `fetch`.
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
    fun `default plugin http client keeps long AI timeout and fast profile uses short fast-fail timeout`() {
        val bridge = newBridge()

        val longClient = bridge.httpClientForProfile("long")
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS.toInt(), longClient.connectTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_READ_TIMEOUT_MS.toInt(), longClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_CALL_TIMEOUT_MS.toInt(), longClient.callTimeoutMillis)

        val defaultClient = bridge.httpClientForProfile(null)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_READ_TIMEOUT_MS.toInt(), defaultClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_LONG_CALL_TIMEOUT_MS.toInt(), defaultClient.callTimeoutMillis)

        val fastClient = bridge.httpClientForProfile("fast")
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS.toInt(), fastClient.connectTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_READ_TIMEOUT_MS.toInt(), fastClient.readTimeoutMillis)
        assertEquals(PlaybackTimeouts.PLUGIN_FETCH_FAST_CALL_TIMEOUT_MS.toInt(), fastClient.callTimeoutMillis)
    }

    @Test
    fun `resolver-loader fast fetch scope leaves AI and library calls on global fetch`() {
        val androidLoader = File("src/main/assets/js/resolver-loader.js").readText()
        val iosLoader = File("../iosApp/Parachord/Resources/resolver-loader.js").readText()
        assertEquals(androidLoader, iosLoader)

        val bootstrap = File("src/main/assets/js/bootstrap.html").readText()
        val iosRuntime = File("../shared/src/iosMain/kotlin/com/parachord/shared/plugin/IosJsRuntime.kt").readText()
        assert(bootstrap.contains("window.fetch = __makeFetch('long')"))
        assert(bootstrap.contains("window.__parachordFetchFast = __makeFetch('fast')"))
        assert(
            bootstrap.substringAfter("window.iTunesRateLimiter")
                .substringBefore("window.createPluginStorage")
                .contains("window.__parachordFetchFast"),
        )
        assert(iosRuntime.contains("window.fetch = __makeFetch('long')"))
        assert(iosRuntime.contains("window.__parachordFetchFast = __makeFetch('fast')"))
        assert(
            iosRuntime.substringAfter("window.iTunesRateLimiter")
                .substringBefore("window.createPluginStorage")
                .contains("window.__parachordFetchFast"),
        )

        val hasNode = try {
            ProcessBuilder("node", "--version").start().waitFor() == 0
        } catch (_: Exception) {
            false
        }
        // Run resolver-loader fast-binding + iTunesRateLimiter verification in Node if available on this host.
        if (hasNode) {
            val script = buildString {
                appendLine("const calls = [];")
                appendLine("global.window = {};")
                appendLine("window.fetch = async (u, opts) => { await Promise.resolve(); calls.push(['long', u, opts && opts.timeoutProfile]); return { ok: true }; };")
                appendLine("window.__parachordFetchFast = async (u, opts) => { await Promise.resolve(); calls.push([(opts && opts.timeoutProfile === 'long') ? 'long' : 'fast', u, opts && opts.timeoutProfile]); return { ok: true }; };")
                appendLine("globalThis.fetch = window.fetch;")
                appendLine(
                    """
                    window.iTunesRateLimiter = {
                      fetch: function(url, options) {
                        var fetcher = typeof window.__parachordFetchFast === 'function' ? window.__parachordFetchFast : window.fetch;
                        return fetcher(url, options);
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
                          search: "async function(q) { await Promise.resolve(); return fetch('https://x/search'); }",
                          isStreamable: "async function() { return fetch('https://x/streamable'); }",
                          itunesSearch: "async function() { return window.iTunesRateLimiter.fetch('https://x/itunes'); }",
                          itunesLong: "async function() { return window.iTunesRateLimiter.fetch('https://x/itunes-long', { timeoutProfile: 'long' }); }",
                          chat: "async function(m) { await Promise.resolve(); return fetch('https://x/chat'); }",
                          getLibrary: "async function() { return fetch('https://x/lib'); }"
                        }
                      });
                      await Promise.all([r.search('a'), r.isStreamable(), r.itunesSearch(), r.itunesLong(), r.chat([]), r.getLibrary()]);
                      const byUrl = Object.fromEntries(calls.map(([profile, url]) => [url, profile]));
                      if (byUrl['https://x/search'] !== 'fast' ||
                          byUrl['https://x/streamable'] !== 'fast' ||
                          byUrl['https://x/itunes'] !== 'fast' ||
                          byUrl['https://x/itunes-long'] !== 'long' ||
                          byUrl['https://x/chat'] !== 'long' ||
                          byUrl['https://x/lib'] !== 'long') {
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
}
