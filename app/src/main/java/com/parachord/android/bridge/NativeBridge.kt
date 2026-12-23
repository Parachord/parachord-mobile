package com.parachord.android.bridge

import com.parachord.shared.api.SecretRedaction
import com.parachord.shared.platform.Log
import android.webkit.JavascriptInterface
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.parachord.android.data.metadata.MbidEnrichmentService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TAG = "NativeBridge"

/**
 * The log line for a plugin fetch that failed, with credentials removed: a
 * plugin URL can carry a key (an old `gemini.axe`'s `?key=`, Last.fm's
 * `api_key=`, Subsonic's `t=` / `s=`), and so can the error's message.
 */
internal fun fetchErrorLine(call: String, method: String, url: String, error: String?): String =
    SecretRedaction.redactSecrets("$call error ($method $url): $error")

/** 36-char MusicBrainz Identifier (8-4-4-4-12 hex with dashes). Plugins
 *  validate `track.mbid` against this same shape; we mirror the regex
 *  here so [NativeBridge.resolveMbidForLove] can short-circuit when JS
 *  already has a valid MBID. */
private val MBID_PATTERN = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\$", RegexOption.IGNORE_CASE)

/**
 * Native module bindings exposed to JavaScript via @JavascriptInterface.
 *
 * Provides fetch, storage, logging, and MBID resolution to the JS
 * runtime so .axe resolver plugins, AI providers, and the achordion
 * playback-telemetry plugin can call back into native code.
 *
 * These methods are called synchronously from the WebView thread —
 * they must return without suspending (hence [runBlocking] for storage reads).
 * Long-running calls (HTTP fetches, MBID lookups) use callback patterns
 * keyed by a JS-generated id, with the result delivered back via
 * `WebView.evaluateJavascript` on the main thread.
 */
class NativeBridge(
    private val httpClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val dataStore: DataStore<Preferences>,
    private val mbidEnrichment: MbidEnrichmentService,
    private val appleMusicCatalog: com.parachord.shared.api.AppleMusicCatalog,
    private val settingsStore: com.parachord.shared.settings.SettingsStore,
    /** The `webSession` host bridge; null answers every call `not-ready`. */
    private val webSessionBridge: com.parachord.shared.websession.WebSessionBridge? = null,
    /** `this.host.saveConfig`: the shared [com.parachord.shared.plugin.PluginConfigSaver]; null refuses every save. */
    private val saveConfig: (suspend (pluginId: String, patchJson: String) -> String)? = null,
) {
    /** WebView reference for async fetch callbacks. Set by JsBridge after creation. */
    var webView: android.webkit.WebView? = null
    /** HTTP client for long-running plugin fetches (AI chat/generate, library/playlist sync). */
    private val pluginHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .readTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_LONG_READ_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .callTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_LONG_CALL_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .build()
    }

    /** HTTP client with fast-fail timeouts for resolve/search/stream plugin fetches so
     *  unreachable self-hosted servers or consent redirect loops fail fast. */
    private val fastPluginHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_CONNECT_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .readTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_FAST_READ_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .callTimeout(
                com.parachord.shared.playback.PlaybackTimeouts.PLUGIN_FETCH_FAST_CALL_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
            .build()
    }

    internal fun httpClientForProfile(profile: String?): OkHttpClient =
        if (profile == "long") pluginHttpClient else fastPluginHttpClient

    // ── Fetch ────────────────────────────────────────────────────────

    /**
     * HTTP GET fetch for backward compatibility.
     */
    @JavascriptInterface
    fun fetch(url: String, headersJson: String): String {
        return fetchWithOptions(url, "GET", headersJson, "")
    }

    /**
     * Full HTTP fetch supporting GET, POST, PUT, DELETE with headers and body.
     * Returns a JSON envelope: {"status": 200, "ok": true, "body": "..."}
     */
    @JavascriptInterface
    fun fetchWithOptions(url: String, method: String, headersJson: String, body: String): String {
        return try {
            val requestBuilder = Request.Builder().url(url)

            // Parse and apply headers
            if (headersJson.isNotBlank() && headersJson != "{}") {
                try {
                    val cleaned = headersJson.trim().removePrefix("{").removeSuffix("}")
                    if (cleaned.isNotBlank()) {
                        cleaned.split(",").forEach { pair ->
                            val parts = pair.split(":", limit = 2)
                            if (parts.size == 2) {
                                val key = parts[0].trim().removeSurrounding("\"")
                                val value = parts[1].trim().removeSurrounding("\"")
                                if (key.isNotBlank()) requestBuilder.header(key, value)
                            }
                        }
                    }
                } catch (e: Exception) {
                    // Header values are credentials (API keys), so only the size is logged.
                    Log.w(TAG, "Failed to parse headers (${headersJson.length} chars): ${e::class.simpleName}")
                }
            }

            // Set method and body
            val requestBody = when (method.uppercase()) {
                "POST", "PUT", "PATCH" -> body.toRequestBody("application/json".toMediaType())
                "DELETE" -> if (body.isNotBlank()) body.toRequestBody("application/json".toMediaType()) else null
                else -> null
            }
            requestBuilder.method(method.uppercase(), requestBody)

            val response = pluginHttpClient.newCall(requestBuilder.build()).execute()
            val responseBody = response.body?.string() ?: ""
            val statusCode = response.code
            val isOk = response.isSuccessful

            """{"status":$statusCode,"ok":$isOk,"body":${escapeJsonString(responseBody)}}"""
        } catch (e: Exception) {
            Log.e(TAG, fetchErrorLine("fetch", method, url, e.message))
            """{"status":0,"ok":false,"body":${escapeJsonString(e.message ?: "Network error")}}"""
        }
    }

    // ── Async Fetch ────────────────────────────────────────────────────

    /**
     * Non-blocking fetch that returns immediately and invokes a JS callback
     * when the HTTP response arrives. This frees the WebView JS thread to
     * process other .axe plugin calls concurrently.
     *
     * Called from bootstrap.html's `window.fetch` polyfill. The JS side
     * creates a Promise with a unique callbackId and registers a resolver
     * in `window.__fetchCallbacks[id]`. When the response arrives, we call
     * `window.__fetchCallbacks[id](envelope)` from the main thread.
     */
    @JavascriptInterface
    fun fetchAsync(callbackId: String, url: String, method: String, headersJson: String, body: String) {
        fetchAsyncWithProfile(callbackId, url, method, headersJson, body, "fast")
    }

    /**
     * Profile-aware async fetch (`"fast"` default for resolve/search/stream and
     * helper methods, `"long"` for AI calls and library/playlist/metadata fetches).
     */
    @JavascriptInterface
    fun fetchAsyncWithProfile(
        callbackId: String,
        url: String,
        method: String,
        headersJson: String,
        body: String,
        profile: String,
    ) {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val envelope = try {
                val requestBuilder = Request.Builder().url(url)

                // Parse headers
                if (headersJson.isNotBlank() && headersJson != "{}") {
                    try {
                        val cleaned = headersJson.trim().removePrefix("{").removeSuffix("}")
                        if (cleaned.isNotBlank()) {
                            cleaned.split(",").forEach { pair ->
                                val parts = pair.split(":", limit = 2)
                                if (parts.size == 2) {
                                    val key = parts[0].trim().removeSurrounding("\"")
                                    val value = parts[1].trim().removeSurrounding("\"")
                                    if (key.isNotBlank()) requestBuilder.header(key, value)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                val requestBody = when (method.uppercase()) {
                    "POST", "PUT", "PATCH" -> body.toRequestBody("application/json".toMediaType())
                    "DELETE" -> if (body.isNotBlank()) body.toRequestBody("application/json".toMediaType()) else null
                    else -> null
                }
                requestBuilder.method(method.uppercase(), requestBody)

                val client = httpClientForProfile(profile)
                val response = client.newCall(requestBuilder.build()).execute()
                val responseBody = response.body?.string() ?: ""
                """{"status":${response.code},"ok":${response.isSuccessful},"body":${escapeJsonString(responseBody)}}"""
            } catch (e: Exception) {
                Log.e(TAG, fetchErrorLine("fetchAsync", method, url, e.message))
                """{"status":0,"ok":false,"body":${escapeJsonString(e.message ?: "Network error")}}"""
            }

            // Deliver result back to JS on the main thread
            val escapedEnvelope = envelope.replace("\\", "\\\\").replace("'", "\\'")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "window.__fetchCallbacks && window.__fetchCallbacks['$callbackId'] && window.__fetchCallbacks['$callbackId']('$escapedEnvelope')",
                    null,
                )
            }
        }
    }

    // ── MBID Resolver (for window.resolveMbidForLove) ─────────────────

    /**
     * Async MBID lookup. JS calls this with a `callbackId` (registered
     * in `window.__resolveMbidCallbacks`) and a `trackJson` containing
     * at minimum `{ title, artist, mbid? }`. We dispatch to a coroutine
     * that:
     *
     * 1. If `track.mbid` is already a 36-char UUID, returns it directly.
     * 2. Otherwise, calls [MbidEnrichmentService.getRecordingMbid] which
     *    hits the disk cache first, then ListenBrainz's MBID Mapper at
     *    its confidence threshold.
     * 3. JS-callbacks the result (or null) on the main thread via
     *    `window.__resolveMbidCallbacks[callbackId](mbid)`.
     *
     * Used by the achordion plugin's `resolveMbid(track)` fallback when
     * `track.mbid` isn't present. Without this surface, the plugin
     * silently skips submission for any track lacking an upstream MBID.
     *
     * Pattern mirrors [fetchAsync] — the same callback-id-keyed harness.
     */
    @JavascriptInterface
    fun resolveMbidForLove(callbackId: String, trackJson: String) {
        scope.launch {
            val mbid = try {
                val parsed = Json.parseToJsonElement(trackJson).jsonObject
                val existingMbid = parsed["mbid"]?.jsonPrimitive?.contentOrNull
                if (existingMbid != null && MBID_PATTERN.matches(existingMbid)) {
                    existingMbid
                } else {
                    val title = parsed["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val artist = parsed["artist"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (title != null && artist != null) {
                        mbidEnrichment.getRecordingMbid(artist, title)
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "resolveMbidForLove($callbackId) failed: ${SecretRedaction.redactSecrets(e.message.orEmpty())}")
                null
            }

            // Deliver result back to JS on the main thread. Pass either the
            // MBID string or `null` (literal — JS treats it as a null arg).
            val payload = if (mbid != null) "'${mbid.replace("'", "\\'")}'" else "null"
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "window.__resolveMbidCallbacks && window.__resolveMbidCallbacks['$callbackId'] && window.__resolveMbidCallbacks['$callbackId']($payload)",
                    null,
                )
            }
        }
    }

    /**
     * A read from Apple Music's catalog API with the app's developer token
     * ([com.parachord.shared.api.AppleMusicCatalog]: `/v1/catalog/` paths only,
     * throttled). Backs the Apple Music hooks in bootstrap.html that
     * `applemusic.axe` calls, the way desktop backs them with MusicKit's
     * `api.music(path)`. Same callback-id harness as [resolveMbidForLove];
     * delivers the response body, or `null` so the hook falls back to iTunes.
     */
    @JavascriptInterface
    fun appleMusicCatalogGet(callbackId: String, path: String) {
        scope.launch {
            val body = try {
                appleMusicCatalog.get(path)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "appleMusicCatalogGet($callbackId) failed: ${SecretRedaction.redactSecrets(e.message.orEmpty())}")
                null
            }
            // The body is JSON, so it goes in as a JS expression.
            val payload = body ?: "null"
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "window.__amCatalogCallbacks && window.__amCatalogCallbacks['$callbackId'] && window.__amCatalogCallbacks['$callbackId']($payload)",
                    null,
                )
            }
        }
    }

    /**
     * The Apple Music plugin's personal recommendations (`GET
     * /v1/me/recommendations`): the host hook
     * `window.appleMusicPersonalRecommendations` (bootstrap.html). The Music
     * User Token is read here and never enters JS. Delivers the shared
     * `PersonalRecommendationsResult` envelope to
     * `window.__amRecsCallbacks[callbackId]`.
     */
    @JavascriptInterface
    fun appleMusicPersonalRecommendations(callbackId: String, limit: Int) {
        scope.launch {
            val envelope = try {
                appleMusicCatalog.personalRecommendations(limit, settingsStore.getAppleMusicUserToken()).toJsEnvelope()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "appleMusicPersonalRecommendations($callbackId) failed: ${SecretRedaction.redactSecrets(e.message.orEmpty())}")
                """{"failed":0}"""
            }
            // The envelope is JSON, so it goes in as a JS expression.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "window.__amRecsCallbacks && window.__amRecsCallbacks['$callbackId'] && window.__amRecsCallbacks['$callbackId']($envelope)",
                    null,
                )
            }
        }
    }

    /**
     * The `musicKit` host bridge (bootstrap.html's `musickit-bridge` block):
     * applemusic.axe's sign-in check and favourites, answered by the shared
     * `MusicKitBridgeCalls` with the Music User Token, which never enters JS.
     * Delivers the JSON to `window.__amMusicKitCallbacks[callbackId]`.
     */
    @JavascriptInterface
    fun appleMusicMusicKit(callbackId: String, method: String, arg: String) {
        if (!com.parachord.shared.plugin.MusicKitBridgeCalls.isCallbackId(callbackId)) {
            Log.w(TAG, "appleMusicMusicKit: refused a malformed callback id")
            return
        }
        scope.launch {
            val answer = com.parachord.shared.plugin.MusicKitBridgeCalls.answer(
                method, arg, appleMusicCatalog, settingsStore.getAppleMusicUserToken(),
            )
            // The answer is JSON, so it goes in as a JS expression.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(
                    "window.__amMusicKitCallbacks && window.__amMusicKitCallbacks['$callbackId'] && window.__amMusicKitCallbacks['$callbackId']($answer)",
                    null,
                )
            }
        }
    }

    // ── webSession host bridge ───────────────────────────────────────

    /** The shared plumbing behind [webSessionCall] / [webSessionDecide]. */
    private val webSessionJs = com.parachord.shared.websession.WebSessionJsCalls(
        bridge = webSessionBridge,
        scope = scope,
        evaluate = { script ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(script, null)
            }
        },
    )

    /**
     * One `this.host.webSession` call (bootstrap.html's `__wsCall`): runs the
     * shared [com.parachord.shared.websession.WebSessionBridge] through
     * [com.parachord.shared.websession.WebSessionJsCalls], which delivers its
     * JSON answer to `window.__wsCallbacks[callbackId]`. For signIn, each tick
     * goes to `window.__pcWsSignInTick` and the verdict comes back through
     * [webSessionDecide]. No value (cookie, header, body) is logged.
     */
    @JavascriptInterface
    fun webSessionCall(callbackId: String, method: String, argsJson: String) {
        if (!webSessionJs.call(callbackId, method, argsJson)) {
            Log.w(TAG, "webSessionCall: refused a malformed callback id")
        }
    }

    /** The JS decide()'s verdict for a sign-in tick. */
    @JavascriptInterface
    fun webSessionDecide(callbackId: String, verdict: Boolean) {
        webSessionJs.decide(callbackId, verdict)
    }

    // ── A plugin's own settings ──────────────────────────────────────

    /** The shared plumbing behind [saveConfig]. */
    private val configJs = com.parachord.shared.plugin.PluginConfigJsCalls(
        scope = scope,
        evaluate = { script ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                webView?.evaluateJavascript(script, null)
            }
        },
        save = { pluginId, patchJson ->
            val save = saveConfig ?: throw com.parachord.shared.plugin.PluginConfigSaveException(
                "This app can\u2019t save a plug-in\u2019s settings",
            )
            save(pluginId, patchJson)
        },
    )

    /**
     * `this.host.saveConfig(patch)` (desktop parachord#1728; the supplier's
     * `saveConfig` in bootstrap.html): merges the plugin's patch into its stored
     * settings and answers through `window.__pcSaveConfigCallbacks[callbackId]`.
     * Nothing in the patch is logged.
     */
    @JavascriptInterface
    fun saveConfig(callbackId: String, pluginId: String, patchJson: String) {
        if (!configJs.call(callbackId, pluginId, patchJson)) {
            Log.w(TAG, "saveConfig: refused a malformed callback id")
        }
    }

    // ── Links ────────────────────────────────────────────────────────

    /**
     * The plug-in host contract's `openExternal` (desktop parachord#1561):
     * opens an https link in the person's browser. The resolver-loader admits
     * https only before calling this; it's checked again here.
     */
    @JavascriptInterface
    fun openExternal(url: String) {
        if (!url.startsWith("https://", ignoreCase = true)) return
        val context = webView?.context ?: return
        try {
            context.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            Log.w(TAG, "openExternal failed: ${e.message}")
        }
    }

    // ── Logging ──────────────────────────────────────────────────────

    @JavascriptInterface
    fun log(level: String, message: String) {
        when (level) {
            // Plugin console output can carry the URLs it fetches (an old
            // gemini.axe's ?key=, Subsonic's t= / s=), so it's redacted too.
            "error" -> Log.e(TAG, SecretRedaction.redactSecrets(message))
            "warn" -> Log.w(TAG, SecretRedaction.redactSecrets(message))
            "info" -> Log.i(TAG, SecretRedaction.redactSecrets(message))
            else -> Log.d(TAG, SecretRedaction.redactSecrets(message))
        }
    }

    // ── Storage ──────────────────────────────────────────────────────

    /**
     * Allowed key prefix for plugin storage. All keys MUST start with "plugin."
     * followed by the plugin ID and a dot. This prevents plugins from reading
     * the app's own DataStore keys (OAuth tokens, AI API keys, session
     * credentials, etc.) which share the same DataStore instance.
     *
     * security: C3 — namespace NativeBridge storage per plugin
     */
    private val PLUGIN_KEY_PREFIX = "plugin."

    private fun isAllowedStorageKey(key: String): Boolean =
        key.startsWith(PLUGIN_KEY_PREFIX) &&
            key.indexOf('.', PLUGIN_KEY_PREFIX.length) > PLUGIN_KEY_PREFIX.length

    /**
     * Read a value from DataStore. Synchronous (required by @JavascriptInterface).
     * Uses [runBlocking] — acceptable since DataStore reads from memory cache.
     *
     * Only keys starting with "plugin.<id>." are allowed. Attempts to read
     * app-level keys (tokens, credentials) return null.
     */
    @JavascriptInterface
    fun storageGet(key: String): String? {
        if (!isAllowedStorageKey(key)) {
            Log.w(TAG, "storageGet blocked: key '$key' is not in the plugin namespace")
            return null
        }
        return try {
            runBlocking {
                val prefs = dataStore.data.first()
                prefs[stringPreferencesKey(key)]
            }
        } catch (e: Exception) {
            Log.w(TAG, "storageGet($key) failed: ${e.message}")
            null
        }
    }

    /**
     * Write a value to DataStore asynchronously.
     *
     * Only keys starting with "plugin.<id>." are allowed. Attempts to write
     * app-level keys are silently rejected.
     */
    @JavascriptInterface
    fun storageSet(key: String, value: String) {
        if (!isAllowedStorageKey(key)) {
            Log.w(TAG, "storageSet blocked: key '$key' is not in the plugin namespace")
            return
        }
        scope.launch {
            try {
                dataStore.edit { it[stringPreferencesKey(key)] = value }
            } catch (e: Exception) {
                Log.w(TAG, "storageSet($key) failed: ${e.message}")
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private fun escapeJsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u${c.code.toString(16).padStart(4, '0')}") else sb.append(c)
            }
        }
        sb.append("\"")
        return sb.toString()
    }
}
