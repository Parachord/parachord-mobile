package com.parachord.shared.plugin

import kotlin.concurrent.Volatile
import com.parachord.shared.platform.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.parachord.shared.ui.ServiceColors
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val TAG = "PluginManager"
private const val LOOKUP_POLL_ATTEMPTS = 60
private const val LOOKUP_POLL_INTERVAL_MS = 100L
/** Web-session plugins (e.g. Amazon Music) can wait on a page load/capture budget (15 s). */
const val WEB_SESSION_RESOLVE_POLL_ATTEMPTS = 150
private const val UNLOAD_POLL_ATTEMPTS = 50

/**
 * How long a plugin's `lookupPlaylist` may take, on both apps. Desktop awaits it
 * with no limit; a web-session plugin (Amazon Music) loads pages for it and
 * queues behind its other page loads, so one took 9.6 s in the iOS simulator,
 * past the 5–6 s the apps used to wait (#778).
 */
const val PLAYLIST_LOOKUP_TIMEOUT_MS = 60_000L

/**
 * How long a plugin's `getStreamUrl` may take (desktop awaits it with no
 * limit). Amazon Music's reads the account's purchases first (8 pages, about
 * 8 s on a fresh session), past the 6 s the apps used to wait.
 */
const val STREAM_URL_TIMEOUT_MS = 30_000L

/** [PluginManager.openDrmSession]'s `accept`: the plugin's Widevine DASH reply (Android). */
const val DRM_ACCEPT_WIDEVINE = "dash-widevine"
/** [PluginManager.openDrmSession]'s `accept`: the plugin's FairPlay HLS reply (iOS, desktop #1627). */
const val DRM_ACCEPT_FAIRPLAY = "hls-fairplay"
/** Album search/lookup polls a little past the catalog loader's 8s step cap, so
 *  the loader's timeout (not the poll) decides when a slow catalog gives up. */
private const val ALBUM_POLL_ATTEMPTS = 85

/** How long an AI plug-in's chat/generate call may take (a whole LLM answer; the providers' HTTP client allows 60 s). */
private const val AI_CALL_TIMEOUT_MS = 120_000L

/** How long a plug-in's `listModels` may take before its manifest choices stand in. */
private const val AI_MODELS_TIMEOUT_MS = 20_000L
/** A recommendation provider gets 20 s, desktop's `CACHE_TTL.recommendationProvider`:
 *  nobody waits on it, and ListenBrainz's own retries can take several seconds. */
private const val RECOMMENDATION_POLL_ATTEMPTS = 200
/** A plug-in's library page or playlist list gets about 60 s (#872): a big server answers slowly. */
private const val LIBRARY_POLL_ATTEMPTS = (60_000L / LOOKUP_POLL_INTERVAL_MS).toInt()
/** The loader's own status budget is 8 s; the poll waits a little longer for its failed marker. */
private const val STATUS_POLL_ATTEMPTS = 100

/**
 * Central wrapper for .axe plugin loading and execution.
 *
 * Reads .axe plugins from:
 * 1. Bundled plugins (packaged with the app)
 * 2. Cached plugins (downloaded from marketplace)
 *
 * Deduplicates by semver (higher version wins), loads into the JS
 * ResolverLoader instance, and provides type-safe Kotlin methods for
 * search/resolve/AI/scrobble calls.
 */
class PluginManager constructor(
    private val fileAccess: PluginFileAccess,
    private val jsRuntime: JsRuntime,
    /** This app's version and platform key (`android`/`ios`), for [PluginCompat]. */
    private val appVersion: String = "",
    private val platform: String = "",
    /**
     * The host bridges this app supplies plugins (the plug-in host contract,
     * desktop parachord#1561). A plugin whose `requires.hostBridges` names one
     * not here is never loaded ([PluginCompat.missingHostBridges]). Loading
     * sets `window.__parachordHostBridges` to this set; the supplier's
     * `bridges` getter (the `plugin-host-supplier` block) then hands each
     * plugin `window.__parachordBridge_<name>`, which the platform's bootstrap
     * must define (Android: `webSession` in bootstrap.html).
     */
    private val hostBridges: Set<String> = emptySet(),
) {
    @Serializable
    data class PluginInfo(
        val id: String,
        val name: String,
        val version: String,
        val type: String = "",
        val icon: String = "",
        val color: String = "",
        val capabilities: Map<String, Boolean> = emptyMap(),
        /** The plugin's `settings.configurable` fields, in manifest order (plan parachord-mobile#664). */
        val configFields: List<PluginConfigField> = emptyList(),
        /** The plug-in's own on/off options, `settings.switches` ([PluginSwitches], #992). */
        val switches: List<PluginSwitchDef> = emptyList(),
        /** `settings.requiresAuth`: the plugin needs its config set before it can answer. */
        val requiresAuth: Boolean = false,
        /** `settings.authType` (e.g. `oauth`, `none`). [needsAccount] follows [requiresAuth]; Home's step 1 also reads this. */
        val authType: String? = null,
        /** The plugin implements `signIn` (the account row's Sign in, desktop's AccountRow). */
        val hasSignIn: Boolean = false,
        /** The plugin implements `signOut`. */
        val hasSignOut: Boolean = false,
        /**
         * The plugin implements `signInPromptDecision` (desktop's hiccup rule
         * before a sign-in prompt, parachord#1523): a not-signed-in while its
         * session looks live retries quietly instead of asking.
         */
        val hasSignInPromptDecision: Boolean = false,
        /**
         * The plugin implements BOTH `getPlaybackManifest` and `relayLicense`
         * (desktop's plugin-supplied Widevine path: checked by presence, both
         * or neither).
         */
        val hasDrmPair: Boolean = false,
        /**
         * The plugin implements `getStreamUrl(track, config)`: a plain https
         * URL for the track, built at play time (Subsonic; Amazon Music's
         * purchases beside its DRM pair, desktop parachord#1613). Checked by
         * presence, like [hasDrmPair].
         */
        val hasStreamUrl: Boolean = false,
        /** The plugin implements `confirmSources(tracks, config)`, a check of the one result the app picked (#1007). */
        val hasConfirmSources: Boolean = false,
        /** The manifest's `loves` field, validated (#861, desktop's `loveDescriptor`); null when it isn't one. */
        val loves: com.parachord.shared.loves.LoveDescriptor? = null,
        /** The plugin implements `loveTrack(track, config)`. */
        val hasLoveTrack: Boolean = false,
        /** The plugin implements `getLovedPage(args, config)`. */
        val hasLovedPage: Boolean = false,
        /** The plugin implements `isSignedIn(config)`. */
        val hasIsSignedIn: Boolean = false,
        /** `requires.hostBridges`: bridges the host must supply to load the plugin. */
        val requiredHostBridges: List<String> = emptyList(),
        /** `requires.optionalHostBridges`: bridges the plugin uses when the host supplies them. */
        val optionalHostBridges: List<String> = emptyList(),
    )

    /** One `settings.configurable` field of a plugin manifest, rendered by the settings screen. */
    @Serializable
    data class PluginConfigField(
        val key: String,
        /**
         * The manifest's `type`: `text`, `password`, `select`, `dynamic-select`
         * or `number`. Passwords go to the secure store, never prefs.
         */
        val type: String,
        val label: String,
        val description: String? = null,
        val placeholder: String? = null,
        /** The manifest marks this field required (Spotify's Client ID). */
        val required: Boolean = false,
        /** An advanced field, which a new profile needn't fill in. */
        val advanced: Boolean = false,
        /** The manifest gives the field a default (the key is present, even as `''`). */
        val hasDefault: Boolean = false,
        /** That default as text ("openai", "auto"); "" when none or not a string. */
        val defaultValue: String = "",
        /** A `select`'s choices, in manifest order (empty for every other type). */
        val options: List<PluginConfigOption> = emptyList(),
        /**
         * A `dynamic-select` whose value may be typed freely (`allowCustom`, the
         * customllm model field): its fetched models are suggestions, not a
         * closed list, so an id the endpoint doesn't list still saves.
         */
        val allowCustom: Boolean = false,
        /** A `dynamic-select`'s own choices, shown when a live fetch answers nothing. */
        val fallbackOptions: List<PluginConfigOption> = emptyList(),
    )

    /** One choice of a `select` / `dynamic-select` field (the manifest's `{ value, label }`). */
    @Serializable
    data class PluginConfigOption(val value: String, val label: String)

    private val _plugins = MutableStateFlow<List<PluginInfo>>(emptyList())
    /** Plugins loaded and active on this platform — filtered by capabilities.mobile. */
    val plugins: StateFlow<List<PluginInfo>> = _plugins.asStateFlow()

    private val _allLoadedPlugins = MutableStateFlow<List<PluginInfo>>(emptyList())
    /**
     * All plugins parsed from disk including ones filtered out by platform
     * capabilities (e.g. `mobile: false`). Used by [PluginSyncService] for
     * version comparison so it doesn't keep re-downloading filtered plugins.
     */
    val allLoadedPlugins: StateFlow<List<PluginInfo>> = _allLoadedPlugins.asStateFlow()
    /** Successfully loaded (non-bridge-hidden) plugins, including `mobile: false`. */
    private var loadedPluginInfos: List<PluginInfo> = emptyList()

    private val initMutex = Mutex()
    @Volatile
    private var initialized = false

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Per-resolver config the host supplies, keyed by resolver id: the JSON
     * object a plugin receives as `config` (desktop's `getResolverConfig`).
     * `soundcloud.axe` needs `{ token }` for every call. Asked before each
     * plugin call (see [ensureInitialized]), so a refreshed token reaches the
     * plugin; a provider that refreshes should be cheap while the token is good.
     */
    var resolverConfigProvider: (suspend () -> Map<String, String>)? = null

    private val configMutex = Mutex()
    /** Config JSON last written into each loaded resolver; reset when plugins load. */
    private val appliedConfigs = mutableMapOf<String, String>()

    // ── Initialization ───────────────────────────────────────────────

    /**
     * Initialize the plugin system. Idempotent — safe to call multiple times.
     * Every plugin call goes through here first, so it also brings each
     * resolver's `config` up to date ([resolverConfigProvider]).
     */
    suspend fun ensureInitialized() {
        initPlugins()
        if (initialized) applyResolverConfigs()
    }

    private suspend fun initPlugins() {
        initMutex.withLock {
            if (initialized) return@withLock

            // Initialize JS runtime (waits for bootstrap + resolver-loader.js to load).
            // initialize() returns once the runtime is ready or has given up; if
            // it gave up, don't wait on `ready` (that waited forever, holding
            // this lock), leave `initialized` false so a later call retries,
            // and let plugin calls answer empty meanwhile (resolve and search
            // throw instead, so the resolve is retried: #873).
            jsRuntime.initialize()
            if (!jsRuntime.ready.value) {
                Log.w(TAG, "JS runtime isn't ready; plugins unavailable for now")
                return@withLock
            }

            loadPlugins()
            initialized = true
            Log.d(TAG, "Plugin system initialized with ${_plugins.value.size} plugins")
        }
    }

    /**
     * Hot-reload plugins. Called after marketplace sync downloads new versions.
     * When [onlyIds] is null, unloads all plugins and reloads from disk. When
     * [onlyIds] is non-null, unloads and reloads only those IDs, keeping
     * untouched plugins loaded, initialized, and configured.
     */
    suspend fun reloadPlugins(onlyIds: Set<String>? = null) {
        if (onlyIds != null && onlyIds.isEmpty()) return
        var didReload = false
        initMutex.withLock {
            if (!initialized) return@withLock
            awaitUnloadResolvers(onlyIds)
            if (onlyIds == null) {
                configMutex.withLock { appliedConfigs.clear() }
                expectedPluginsCache = null
                loadPlugins(onlyIds = null)
            } else {
                configMutex.withLock { onlyIds.forEach { appliedConfigs.remove(it) } }
                expectedPluginsCache = null
                loadPlugins(onlyIds = onlyIds)
            }
            didReload = true
            Log.d(TAG, "Plugins reloaded (${onlyIds ?: "all"}): ${_plugins.value.size} active plugins")
        }
        if (!didReload) return
        applyResolverConfigs()
        configuredMutex.withLock {
            if (onlyIds == null) configuredCache.clear() else onlyIds.forEach { configuredCache.remove(it) }
        }
    }

    /**
     * Awaits `resolver-loader.js`'s async `unloadResolver(id)` so each target
     * plugin finishes `cleanup()` and is deleted from `this.resolvers` before
     * its replacement loads.
     */
    private suspend fun awaitUnloadResolvers(ids: Set<String>?) {
        val key = "__unloadDone_${lookupCounter++}"
        val targetExpr = if (ids == null) {
            "window.__resolverLoader.getAllResolvers().map(function(r) { return r.id; })"
        } else {
            "[" + ids.sorted().joinToString(",") { "'${escapeForJs(it)}'" } + "]"
        }
        jsRuntime.evaluate(
            """
            (function() {
                window['$key'] = 'pending';
                (async () => {
                    try {
                        if (window.__resolverLoader) {
                            var ids = $targetExpr;
                            for (var i = 0; i < ids.length; i++) {
                                if (window.__resolverLoader.getResolver(ids[i])) {
                                    await window.__resolverLoader.unloadResolver(ids[i]);
                                }
                            }
                        }
                        window['$key'] = 'ok';
                    } catch (e) {
                        window['$key'] = 'error: ' + ((e && e.message) ? e.message : String(e));
                    }
                })();
            })();
            """.trimIndent(),
        )
        repeat(UNLOAD_POLL_ATTEMPTS) {
            delay(LOOKUP_POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window['$key']")?.unquote()
            if (raw != null && raw != "pending") {
                jsRuntime.evaluate("delete window['$key']; null")
                if (raw != "ok") Log.w(TAG, "Resolver unload finished with: $raw")
                return
            }
        }
        jsRuntime.evaluate("delete window['$key']; null")
        Log.w(TAG, "Timed out waiting for resolver unload (${ids ?: "all"})")
    }

    /**
     * Write the host's config into the running plugins now, after a plugin
     * saved its own settings (`this.host.saveConfig`, [PluginConfigSaver]), so
     * its next `getConfig()` sees them; [appliedConfigs] follows, so the next
     * apply doesn't count the change again.
     */
    suspend fun reapplyResolverConfigs() {
        if (initialized) applyResolverConfigs()
    }

    /**
     * Write the host's config into each resolver it covers (`r.config`, which
     * every resolver-loader call falls back to). Skips the JS round-trip when
     * the config hasn't changed since it was last written.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun applyResolverConfigs() {
        val provider = resolverConfigProvider ?: return
        val configs = try {
            provider()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Resolver config provider failed: ${e.message}")
            return
        }
        configMutex.withLock {
            for ((id, configJson) in configs) {
                if (appliedConfigs[id] == configJson) continue
                val b64 = Base64.encode(configJson.encodeToByteArray())
                val result = jsRuntime.evaluate(
                    "(function() { var r = window.__resolverLoader && window.__resolverLoader.getResolver('${escapeForJs(id)}'); " +
                        "if (!r) return 'missing'; r.config = JSON.parse(atob('$b64')); return 'ok'; })()",
                )?.unquote()
                if (result == "ok") appliedConfigs[id] = configJson
            }
        }
    }

    // ── Plugin Loading ───────────────────────────────────────────────

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun loadPlugins(onlyIds: Set<String>? = null) {
        if (onlyIds == null) {
            // Freshly loaded resolvers start with an empty config.
            configMutex.withLock { appliedConfigs.clear() }
        }
        val all = readPluginFiles()
        val targets = if (onlyIds == null) all else all.filterKeys { it in onlyIds }

        // this.host.appVersion() reads it (the plugin-host-supplier block).
        jsRuntime.evaluate("window.__parachordAppVersion = '${escapeForJs(appVersion)}';")
        // The supplier's `bridges` getter reads this list (the plugin-host-supplier block).
        val bridgeNames = hostBridges.sorted().joinToString(",") { "'${escapeForJs(it)}'" }
        jsRuntime.evaluate("window.__parachordHostBridges = [$bridgeNames];")
        val bridgeHidden = mutableListOf<PluginInfo>()

        // Load into resolver-loader.js
        val pluginInfos = mutableListOf<PluginInfo>()
        for ((id, pair) in targets) {
            val (_, axeJson) = pair
            // A plugin that needs a host bridge this app lacks isn't loaded at
            // all, as on desktop: loaded, its URL patterns would claim links it
            // can't open and every resolve would throw not-ready (#1355).
            val missing = PluginCompat.missingHostBridges(parseRequires(axeJson), hostBridges)
            if (missing.isNotEmpty()) {
                parsePluginInfo(axeJson)?.let { bridgeHidden += it }
                Log.d(TAG, "Not loading '$id': needs ${missing.joinToString()}")
                continue
            }
            try {
                // Base64-encode the .axe JSON to avoid escaping issues with
                // backticks, $, quotes, and newlines in the embedded JS code.
                val b64 = Base64.encode(axeJson.encodeToByteArray())

                jsRuntime.evaluate("""
                    window.__lastPluginResult = 'pending';
                    window.__resolverLoader.loadResolver(JSON.parse(atob('$b64')))
                        .then(function() { window.__lastPluginResult = 'ok'; })
                        .catch(function(e) { window.__lastPluginResult = 'error: ' + e.message; });
                """.trimIndent())

                // Give the promise a moment to resolve (loadResolver is fast — just JSON parsing)
                delay(50)

                val result = jsRuntime.evaluate("window.__lastPluginResult")
                val cleanResult = result?.removeSurrounding("\"")
                if (cleanResult == "ok") {
                    val info = parsePluginInfo(axeJson)
                    if (info != null) pluginInfos.add(info)
                } else {
                    Log.w(TAG, "Failed to load plugin '$id': $cleanResult")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception loading plugin '$id': ${e.message}", e)
            }
        }

        val mergedLoaded = if (onlyIds == null) {
            pluginInfos
        } else {
            loadedPluginInfos.filter { it.id !in onlyIds } + pluginInfos
        }
        loadedPluginInfos = mergedLoaded

        // Publish the full unfiltered set for version-comparison purposes.
        _allLoadedPlugins.value = if (onlyIds == null) {
            (pluginInfos + bridgeHidden).sortedBy { it.name }
        } else {
            (_allLoadedPlugins.value.filter { it.id !in onlyIds } + pluginInfos + bridgeHidden).sortedBy { it.name }
        }
        // Service colours come from the manifests, as on desktop.
        ServiceColors.update(mergedLoaded.associate { it.id to it.color })
        // And their names, for resolverDisplayName (a plugin the app doesn't name itself).
        com.parachord.shared.playback.PluginDisplayNames.update(mergedLoaded.associate { it.id to it.name })

        // Filter out plugins that declare mobile: false in capabilities for the
        // active runtime set that drives UI and routing.
        val platformFiltered = mergedLoaded.filter { it.capabilities["mobile"] != false }
        _plugins.value = platformFiltered.sortedBy { it.name }
        if (mergedLoaded.size != platformFiltered.size) {
            val hidden = mergedLoaded.filter { it.capabilities["mobile"] == false }.map { it.id }
            Log.d(TAG, "Hidden ${hidden.size} plugins not supported on mobile: $hidden")
        }

        // Invoke init() on newly loaded plugins that need it. Per desktop CLAUDE.md
        // `## Achordion Pre-resolution Plugin`, plugins with the
        // `playbackTelemetry: true` capability self-register with
        // `window.scrobbleManager` inside their `init()` function — without
        // this call, they're loaded into the resolver-loader's registry but
        // never run, so dispatch to JS plugins from `ScrobbleManager.kt`
        // hits an empty plugin list. Mirrors desktop's capability-filtered
        // initResolver() invocation in `initResolvers()` (the
        // withGenerate/withChat/withConcerts pattern).
        //
        // Resolver-side native-first plugins (spotify, applemusic, etc.)
        // intentionally don't init their .axe form — Android calls them via
        // native Kotlin paths. AI plugin .axe init isn't needed either
        // (native ChatGPT/Claude/Gemini providers handle the calls).
        // PlaybackTelemetry plugins like achordion are the load-bearing
        // case: they MUST init to register their hooks.
        val newlyLoadedFiltered = pluginInfos.filter { it.capabilities["mobile"] != false }
        for (info in newlyLoadedFiltered) {
            if (info.capabilities["playbackTelemetry"] == true) {
                try {
                    jsRuntime.evaluate(
                        "window.__resolverLoader && window.__resolverLoader.initResolver('${info.id}', {})",
                    )
                    Log.d(TAG, "Initialized playback-telemetry plugin: ${info.id}")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to init plugin '${info.id}': ${e.message}")
                }
            }
        }
    }

    private data class PluginEntry(val id: String, val version: String, val axeJson: String)

    /** The bundled and cached `.axe` files, one per id: the higher version wins. id → (version, axeJson). */
    private fun readPluginFiles(): Map<String, Pair<String, String>> {
        val bundled = readBundledPlugins()
        val cached = readCachedPlugins()
        val all = mutableMapOf<String, Pair<String, String>>()
        for ((id, version, axeJson) in bundled + cached) {
            val existing = all[id]
            if (existing == null || compareSemver(version, existing.first) > 0) {
                all[id] = version to axeJson
            }
        }
        Log.d(TAG, "Found ${all.size} plugins (${bundled.size} bundled, ${cached.size} cached)")
        return all
    }

    /** What [loadPlugins] would load, read from disk without the JS runtime. Cached: only asked while it isn't up. */
    private var expectedPluginsCache: List<PluginInfo>? = null

    private fun expectedPlugins(): List<PluginInfo> = expectedPluginsCache ?: readPluginFiles().values
        .filter { (_, axeJson) -> PluginCompat.missingHostBridges(parseRequires(axeJson), hostBridges).isEmpty() }
        .mapNotNull { (_, axeJson) -> parsePluginInfo(axeJson) }
        .filter { it.capabilities["mobile"] != false }
        .sortedBy { it.name }
        .also { expectedPluginsCache = it }

    /**
     * The plugins resolution asks (#873). Once the plugin system is up, the
     * loaded ones. While the JS runtime isn't ready, the ones it would load,
     * read from disk: each is still asked, and each throws
     * [PluginUnavailableException] from [resolve], so the fan-out records it as
     * failed and retries it, instead of leaving it out and saving the track as
     * if it had answered.
     */
    suspend fun resolutionPlugins(): List<PluginInfo> {
        ensureInitialized()
        return if (initialized) plugins.value else expectedPlugins()
    }

    /** Throws [PluginUnavailableException] unless the plugin system is up and [resolverId] is loaded (#873). */
    fun requireLoaded(resolverId: String) {
        if (!initialized) throw PluginUnavailableException("Plugins aren't available yet; '$resolverId' wasn't asked")
        if (plugins.value.none { it.id == resolverId }) throw PluginUnavailableException("Plugin '$resolverId' isn't loaded")
    }

    private fun readBundledPlugins(): List<PluginEntry> {
        val entries = mutableListOf<PluginEntry>()
        try {
            val files = fileAccess.listBundledPlugins()
            for (filename in files) {
                if (!filename.endsWith(".axe")) continue
                try {
                    val axeJson = fileAccess.readBundledPlugin(filename)
                    val info = parsePluginInfo(axeJson)
                    if (info != null) {
                        entries.add(PluginEntry(info.id, info.version, axeJson))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read bundled plugin '$filename': ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list bundled plugins: ${e.message}", e)
        }
        return entries
    }

    private fun readCachedPlugins(): List<PluginEntry> {
        val entries = mutableListOf<PluginEntry>()
        try {
            val files = fileAccess.listCachedPlugins()
            for (filename in files) {
                if (!filename.endsWith(".axe")) continue
                try {
                    val axeJson = fileAccess.readCachedPlugin(filename)
                    val info = parsePluginInfo(axeJson)
                    // A downloaded copy that needs a newer app is skipped, so the
                    // bundled copy stays in use (#484). It can be on disk after an
                    // app downgrade, or from before sync checked the floor. The
                    // bundled copy is never checked: it was built with this app.
                    val requires = info?.let { requiredAppVersion(axeJson) }
                    if (requires != null) {
                        Log.d(TAG, "Skipping cached ${info.id} v${info.version}: needs Parachord $requires, this is $appVersion")
                    } else if (info != null) {
                        entries.add(PluginEntry(info.id, info.version, axeJson))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read cached plugin '$filename': ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list cached plugins: ${e.message}", e)
        }
        return entries
    }

    // ── Raw JS Evaluation ──────────────────────────────────────────────

    /**
     * Evaluate a raw JS script on the plugin runtime.
     * Used by AxeScrobbler and other components that need direct JS access.
     */
    suspend fun evaluateJs(script: String): String? {
        ensureInitialized()
        return jsRuntime.evaluate(script)?.unquote()
    }

    // ── Resolver Calls ───────────────────────────────────────────────

    /**
     * A resolver plugin's `search(query, config)`: the raw JSON array of its
     * tracks, or null when it answered nothing or has no `search`.
     * Uses the unique-key poll (the bare async IIFE this used to evaluate came
     * back as the unresolved Promise once the plugin awaited a real fetch).
     *
     * A plugin whose config isn't complete isn't asked (null). Throws when the
     * plugin threw or didn't answer in time, or isn't available (the runtime
     * isn't ready, the plugin isn't loaded: [PluginUnavailableException]): a
     * search that couldn't answer, not one with no results.
     */
    /**
     * Poll attempts for a plugin's `resolve` or `search` call (100 ms per attempt).
     * Plugins requiring the `webSession` host bridge may wait on a page load/capture
     * budget, so they get [WEB_SESSION_RESOLVE_POLL_ATTEMPTS] (15 s); others get
     * [LOOKUP_POLL_ATTEMPTS] (6 s).
     */
    fun resolvePollAttempts(resolverId: String): Int {
        val plugin = _plugins.value.firstOrNull { it.id == resolverId }
            ?: _allLoadedPlugins.value.firstOrNull { it.id == resolverId }
        return if (plugin != null && "webSession" in plugin.requiredHostBridges) {
            WEB_SESSION_RESOLVE_POLL_ATTEMPTS
        } else {
            LOOKUP_POLL_ATTEMPTS
        }
    }

    suspend fun search(resolverId: String, query: String): String? {
        ensureInitialized()
        requireLoaded(resolverId)
        if (!isPluginConfigured(resolverId)) {
            Log.d(TAG, "Plugin '$resolverId' isn't configured; skipping search")
            return null
        }
        return pollAsync(
            "srch",
            // One expression (see [getStreamUrl]).
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r) throw new Error('not loaded'); if (!r.search) return null; " +
                "return await r.search('${escapeForJs(query)}', r.config || {}); })()",
            attempts = resolvePollAttempts(resolverId),
            throwOnFailure = true,
        )
    }

    /**
     * A resolver plugin's `resolve(artist, title, album)`: the raw result JSON,
     * or null when the plugin answered with no match. Uses the unique-key poll:
     * a bare `(async () => …)()` evaluates to the unresolved Promise (`{}` on
     * Android) as soon as the plugin awaits a real fetch, so every plugin
     * resolve that searched came back empty.
     *
     * The answer is one track or, as plug-ins switch (desktop parachord#1258
     * step 2), the service's results as an **unfiltered list**. The runtimes
     * hand it to [com.parachord.shared.resolver.pickResolveAnswer], which checks
     * a single track as a one-item list and ranks a list with the shared matcher
     * (mobile #719). So no caller may read this as one object.
     *
     * Throws when the plugin threw or didn't answer in time (#566), or when it
     * couldn't be asked: the JS runtime isn't ready or the plugin isn't loaded
     * ([PluginUnavailableException], #873). That's a resolver that couldn't
     * answer, not one with no match; null is only ever "asked, found nothing".
     */
    suspend fun resolve(resolverId: String, artist: String, title: String, album: String?): String? {
        ensureInitialized()
        requireLoaded(resolverId)
        // A plugin whose config isn't complete stays out of resolution (plan
        // parachord-mobile#664): it would only answer empty, recording a miss
        // for every track while the user hasn't set it up.
        if (!isPluginConfigured(resolverId)) {
            Log.d(TAG, "Plugin '$resolverId' isn't configured; skipping resolve")
            return null
        }
        val idEsc = escapeForJs(resolverId)
        val artistEsc = escapeForJs(artist)
        val titleEsc = escapeForJs(title)
        val albumEsc = if (album != null) "'${escapeForJs(album)}'" else "null"
        return pollAsync(
            "res",
            "await (async () => { const r = window.__resolverLoader.getResolver('$idEsc'); " +
                "if (!r) throw new Error('not loaded'); if (!r.resolve) return null; " +
                "return await r.resolve('$artistEsc', '$titleEsc', $albumEsc, r.config || {}); })()",
            attempts = resolvePollAttempts(resolverId),
            throwOnFailure = true,
        )
    }

    /**
     * The plugin's optional `confirmSources(tracks, config)` (#1007, desktop
     * parachord#1740): [tracksJson] is a list holding the one result the app
     * picked, in the plugin's own shape, and the answer is that list checked.
     * Null when the plugin has none, threw, or didn't answer in time; only
     * [com.parachord.shared.resolver.confirmPick] should read it.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun confirmSources(resolverId: String, tracksJson: String): String? {
        if (plugins.value.none { it.id == resolverId && it.hasConfirmSources }) return null
        val tracks = decodedJsonExpression(Base64.encode(tracksJson.encodeToByteArray()))
        return pollAsync(
            "cfs",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || typeof r.confirmSources !== 'function') return null; " +
                "return await r.confirmSources($tracks, r.config || {}); })()",
            attempts = (com.parachord.shared.resolver.CONFIRM_BUDGET_MS / LOOKUP_POLL_INTERVAL_MS).toInt(),
        )
    }

    /**
     * Registry-driven track URL lookup: the resolver whose `urlPatterns` claim
     * [url] runs its `lookupUrl`. Raw `{track, resolverId}` JSON, or null. Polled
     * like [lookupPlaylist]: the bare async IIFE this used to evaluate returned
     * the unresolved Promise (`[object Promise]` on iOS, `{}` on Android).
     */
    suspend fun lookupUrl(url: String): String? {
        ensureInitialized()
        return pollAsync(
            "lur",
            "await window.__resolverLoader.lookupUrl('${escapeForJs(url)}')",
            attempts = LOOKUP_POLL_ATTEMPTS,
        )
    }

    private var lookupCounter = 0

    /**
     * Registry-driven playlist resolution (#281): the resolver-loader finds the
     * resolver whose `urlPatterns` claim [url] and calls its `lookupPlaylist`.
     * Returns the raw `{playlist, resolverId}` JSON (caller parses), or null if no
     * resolver claims it / it has no `lookupPlaylist` / the lookup fails. Throws
     * [com.parachord.shared.playlist.PlaylistSourceGoneException] when the plug-in
     * says the playlist is gone (`reason: 'not-found'`, #872). This is
     * what makes any resolver "just work" for playlist URLs — no per-provider code.
     *
     * Uses the unique-key POLL (not a bare `(async()=>)()`, which yields the
     * unresolved Promise serialized as `{}` once a real async `fetch` is awaited).
     */
    suspend fun lookupPlaylist(url: String): String? =
        // A gone playlist names its plug-in (#872), for the message a play link shows.
        lookupPlaylistNamingGone(url, { playlistLookupPluginName(it) }) { lookupPlaylistRaw(it) }

    private suspend fun lookupPlaylistRaw(url: String): String? {
        ensureInitialized()
        val key = "lpl_${lookupCounter++}"
        val escaped = escapeForJs(url)
        jsRuntime.evaluate(pluginPlaylistLookupScript(key, escaped))
        repeat((PLAYLIST_LOOKUP_TIMEOUT_MS / LOOKUP_POLL_INTERVAL_MS).toInt()) {
            delay(LOOKUP_POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window.__resolveResults['$key']")?.unquote()
            if (raw != null && raw != "pending") {
                jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
                // A `not-found` reason throws PlaylistSourceGoneException (#872).
                return pluginPlaylistLookupAnswer(raw)
            }
        }
        return null
    }

    /** A loaded plug-in's manifest `name` by its id, or null when none is loaded under it. */
    suspend fun manifestName(pluginId: String): String? {
        ensureInitialized()
        return plugins.value.firstOrNull { it.id == pluginId }?.name?.takeIf { it.isNotBlank() }
    }

    /**
     * The name of the plugin whose `urlPatterns` claim [url] and that implements
     * `lookupPlaylist` (the resolver-loader's `findResolverForUrl`), else null.
     * A playlist link a plugin claims is never imported as an XSPF document (#778).
     */
    suspend fun playlistLookupPluginName(url: String): String? {
        ensureInitialized()
        val raw = pollAsync(
            "cpl",
            loaderCall(
                "(function(){var l=window.__resolverLoader;var id=l.findResolverForUrl&&l.findResolverForUrl('${escapeForJs(url)}');" +
                    "var r=id&&l.getResolver&&l.getResolver(id);" +
                    "return (r&&typeof r.lookupPlaylist==='function')?String(r.name||id):null;})()",
            ),
            attempts = LOOKUP_POLL_ATTEMPTS,
        ) ?: return null
        return runCatching { Json.parseToJsonElement(raw).jsonPrimitive.contentOrNull }.getOrNull()
            ?: raw.trim('"').takeIf { it.isNotBlank() }
    }

    // ── Album search (capabilities.albumSearch, #424) ──────────────────

    /**
     * Loaded resolvers that declare `capabilities.albumSearch` (and so implement
     * `searchAlbums` + `lookupAlbum`), as (id, name). Read from the manifests,
     * so a bundled plugin that predates the capability simply isn't listed
     * until the marketplace sync brings the newer version.
     */
    fun albumSearchResolvers(): List<Pair<String, String>> =
        plugins.value.filter { it.capabilities["albumSearch"] == true }.map { it.id to it.name }

    /**
     * `searchAlbums` on one resolver. Pass [artist] + [title] for an album
     * page's `{ artist, title }` query, or [text] for a free-text search.
     * Returns the raw JSON array, or null.
     */
    suspend fun searchAlbums(resolverId: String, artist: String?, title: String?, text: String?): String? {
        ensureInitialized()
        val query = if (text != null) {
            "'${escapeForJs(text)}'"
        } else {
            "{ artist: '${escapeForJs(artist.orEmpty())}', title: '${escapeForJs(title.orEmpty())}' }"
        }
        return pollAsync(
            "sal",
            "window.__resolverLoader.searchAlbums ? await window.__resolverLoader.searchAlbums('${escapeForJs(resolverId)}', $query) : []",
        )
    }

    /**
     * `lookupAlbum` on the resolver that found the album (not URL-pattern
     * routing: an album url can be private to its plugin). Raw
     * `{ album, resolverId }` JSON, or null.
     */
    suspend fun lookupAlbumFrom(resolverId: String, url: String): String? {
        ensureInitialized()
        return pollAsync(
            "lal",
            "window.__resolverLoader.lookupAlbumFrom ? await window.__resolverLoader.lookupAlbumFrom('${escapeForJs(resolverId)}', '${escapeForJs(url)}') : null",
        )
    }

    /**
     * The active resolvers that can supply an artist photo
     * (`capabilities.artistImage`, desktop parachord#1141), in priority order:
     * not disabled, in [active] when the user narrowed it (an empty list means
     * all), ordered by [order]. The artist-photo chain asks them in turn.
     */
    suspend fun artistImageResolverIds(active: List<String>, disabled: Set<String>, order: List<String>): List<String> {
        ensureInitialized()
        return plugins.value
            .filter { it.capabilities["artistImage"] == true }
            .map { it.id }
            .filter { it !in disabled && (active.isEmpty() || it in active) }
            .sortedBy { id -> order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
    }

    /** One resolver's `searchArtistImage`: an image URL, or null on a miss or error. */
    suspend fun searchArtistImage(resolverId: String, artistName: String): String? {
        ensureInitialized()
        val raw = pollAsync(
            "sai",
            "window.__resolverLoader.searchArtistImage ? await window.__resolverLoader.searchArtistImage(" +
                "'${escapeForJs(resolverId)}', '${escapeForJs(artistName)}') : null",
        ) ?: return null
        // The poll returns the JSON-stringified answer: a quoted URL.
        return runCatching { Json.parseToJsonElement(raw).jsonPrimitive.contentOrNull }.getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    // ── Recommendations (capabilities.recommendations, #606) ───────────

    /**
     * Loaded plugins that can recommend music (`capabilities.recommendations`,
     * desktop parachord#1309), as (id, name) in [plugins] order (by name).
     * Content resolvers and meta-services alike.
     */
    suspend fun recommendationResolvers(): List<Pair<String, String>> {
        ensureInitialized()
        return plugins.value.filter { it.capabilities["recommendations"] == true }.map { it.id to it.name }
    }

    /**
     * One plugin's `getRecommendations(config)`, through the resolver-loader:
     * the raw JSON array of sections (`[]` is a miss). The plugin reads the
     * config the host wrote into it ([resolverConfigProvider]).
     *
     * Throws when the plugin threw or didn't answer in time: the contract says
     * a failed request throws and a miss is an empty answer, so a network blip
     * is never read as "this service has nothing for you".
     */
    suspend fun getRecommendations(resolverId: String): String {
        ensureInitialized()
        return pollAsync(
            "rec",
            loaderCall("await window.__resolverLoader.getRecommendations('${escapeForJs(resolverId)}')"),
            attempts = RECOMMENDATION_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: "[]"
    }

    // ── A plug-in's library and playlists (#872) ───────────────────────

    /** Loaded plugins that declare `capabilities.library`: their library shows in the Collection. */
    fun libraryPlugins(): List<PluginInfo> = plugins.value.filter { it.capabilities["library"] == true }

    /** Loaded plugins that declare `capabilities.playlists`: their playlists can be imported. */
    fun playlistPlugins(): List<PluginInfo> = plugins.value.filter { it.capabilities["playlists"] == true }

    /**
     * One page of a plug-in's `getLibrary(config, { since, cursor })`, as the
     * answer's JSON (`{"items":[...],"next":...}`), for the shared page parser.
     * [since] is epoch seconds or null for a full read; [cursor] is the
     * previous page's `next`, never interpolated raw.
     *
     * Throws when the plug-in is missing or lacks the method, threw, or didn't
     * answer in time: a failed read is never an empty library.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun getLibraryPage(resolverId: String, since: Long?, cursor: String?): String {
        ensureInitialized()
        val cursorLiteral = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(cursor))
        val b64 = Base64.encode(cursorLiteral.encodeToByteArray())
        return pollAsync(
            "glib",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.getLibrary) throw new Error('library not available'); " +
                "return await r.getLibrary(r.config || {}, { since: ${since ?: "null"}, cursor: JSON.parse(atob('$b64')) }); })()",
            attempts = LIBRARY_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: throw IllegalStateException("Plugin returned no library page")
    }

    /**
     * A plug-in's `getPlaylists(config)`: the answer's JSON array. Throws like
     * [getLibraryPage] when the read failed.
     */
    suspend fun getPlaylists(resolverId: String): String {
        ensureInitialized()
        return pollAsync(
            "gpl",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.getPlaylists) throw new Error('playlists not available'); " +
                "return await r.getPlaylists(r.config || {}); })()",
            attempts = LIBRARY_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: throw IllegalStateException("Plugin returned no playlists")
    }

    // ── A plug-in's own loves (#861 step 2, desktop's pluginLoveProvider) ──

    /**
     * Loaded plugins that are love providers of their own: a valid `loves` field
     * and `loveTrack`. One that lists an optional host bridge this app doesn't
     * supply is left out (Apple Music's `musicKit`): its love methods would only
     * fail here, and its rows would read as signed out.
     */
    fun lovePlugins(): List<PluginInfo> = plugins.value.filter { p ->
        p.loves != null && p.hasLoveTrack && p.optionalHostBridges.all { it in hostBridges }
    }

    /** The plugin's own `isSignedIn(config)`. Throws when it threw or didn't answer. */
    suspend fun pluginIsSignedIn(resolverId: String): Boolean {
        ensureInitialized()
        val raw = pollAsync(
            "lsi",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.isSignedIn) throw new Error('not available'); " +
                "return { signedIn: !!(await r.isSignedIn(r.config || {})) }; })()",
            attempts = LOOKUP_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: return false
        return raw.contains("\"signedIn\":true")
    }

    /**
     * The plugin's `loveTrack(track, config)` for [trackJson] (the track with its
     * source on that service in `sources[id]`): the answer's JSON (`{ ok, ref? }`
     * or `{ ok: false, reason }`). Throws when the plugin threw or didn't answer.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun pluginLoveTrack(resolverId: String, trackJson: String): String {
        ensureInitialized()
        val b64 = Base64.encode(trackJson.encodeToByteArray())
        return pollAsync(
            "lvt",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.loveTrack) throw new Error('loves not available'); " +
                "return await r.loveTrack(JSON.parse(atob('$b64')), r.config || {}); })()",
            attempts = LOOKUP_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: "null"
    }

    /**
     * One page of the plugin's `getLovedPage({ cursor, account }, config)`: the
     * answer's JSON. [cursorJson] is the last page's `next` as JSON text, null first. Throws when the read failed, never an empty page.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun pluginLovedPage(resolverId: String, cursorJson: String?, account: String): String {
        ensureInitialized()
        val cursor = cursorJson?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
            ?: kotlinx.serialization.json.JsonNull
        val args = Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            kotlinx.serialization.json.JsonObject(mapOf("cursor" to cursor, "account" to JsonPrimitive(account))),
        )
        val b64 = Base64.encode(args.encodeToByteArray())
        return pollAsync(
            "lvp",
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.getLovedPage) throw new Error('loves not available'); " +
                "return await r.getLovedPage(JSON.parse(atob('$b64')), r.config || {}); })()",
            attempts = LIBRARY_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: throw IllegalStateException("Plugin returned no loved page")
    }

    /** Loaded plugins that declare `capabilities.similarUsers`, as (id, name). */
    suspend fun similarUsersResolvers(): List<Pair<String, String>> {
        ensureInitialized()
        return plugins.value.filter { it.capabilities["similarUsers"] == true }.map { it.id to it.name }
    }

    /**
     * One plugin's `getSimilarUsers(config)`: the raw JSON array of
     * `{ username, similarity, avatarUrl? }`. [configOverrideJson] is the
     * plugin's stored config merged with `excludeUsernames` by the caller.
     * Throws [PluginNotReadyException] / [IllegalStateException] like [getRecommendations].
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun getSimilarUsers(resolverId: String, configOverrideJson: String): String {
        ensureInitialized()
        val b64 = Base64.encode(configOverrideJson.encodeToByteArray())
        return pollAsync(
            "su",
            loaderCall("await window.__resolverLoader.getSimilarUsers('${escapeForJs(resolverId)}', JSON.parse(atob('$b64')))"),
            attempts = RECOMMENDATION_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: "[]"
    }

    /**
     * The next page of an expandable recommendation section: the raw
     * `{items,nextCursor}`, or null when the plugin doesn't paginate.
     */
    suspend fun expandRecommendationSection(resolverId: String, sectionId: String, cursor: String?): String? {
        ensureInitialized()
        val cursorJs = cursor?.let { "'${escapeForJs(it)}'" } ?: "null"
        return pollAsync(
            "recx",
            loaderCall(
                "await window.__resolverLoader.expandRecommendationSection(" +
                    "'${escapeForJs(resolverId)}', '${escapeForJs(sectionId)}', $cursorJs)",
            ),
            attempts = RECOMMENDATION_POLL_ATTEMPTS,
            throwOnFailure = true,
        )
    }

    /** Loaded plugins that declare `capabilities.historyMixes`, as (id, name). */
    suspend fun historyMixResolvers(): List<Pair<String, String>> {
        ensureInitialized()
        return plugins.value.filter { it.capabilities["historyMixes"] == true }.map { it.id to it.name }
    }

    /** One plugin's `getHistoryMixes(config)`: the raw JSON array of mixes. */
    suspend fun getHistoryMixes(resolverId: String): String {
        ensureInitialized()
        return pollAsync(
            "hm",
            loaderCall("await window.__resolverLoader.getHistoryMixes('${escapeForJs(resolverId)}')"),
            attempts = RECOMMENDATION_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: "[]"
    }

    // ── Status and the account (capabilities.status, #707) ────────────

    /** Loaded plugins that report their status (`capabilities.status`). */
    fun statusPlugins(): List<PluginInfo> = plugins.value.filter { it.capabilities["status"] == true }

    /**
     * One plugin's status through the loader's `getStatus(id)` (desktop's
     * `resolver-loader.js`, which races the call against its 8 s
     * `STATUS_BUDGET_MS` and answers `STATUS_READ_FAILED` for a throw or a
     * timeout): the reply's JSON, `null` when the plugin has no status. A poll
     * that gets no answer at all reads as the failed marker, never as blocked.
     */
    suspend fun getStatus(resolverId: String): String? {
        ensureInitialized()
        return pollAsync(
            "st",
            loaderCall("await window.__resolverLoader.getStatus('${escapeForJs(resolverId)}')"),
            attempts = STATUS_POLL_ATTEMPTS,
            throwOnFailure = true,
        )
    }

    /**
     * Calls a plugin's `signIn()` (it waits for the person, so [timeoutMs] is
     * long) or `signOut()`. Answers the plugin's `{ success, error? }` JSON;
     * throws when the plugin threw or didn't answer in time.
     */
    suspend fun callSessionMethod(resolverId: String, method: String, timeoutMs: Long): String? {
        require(method == "signIn" || method == "signOut") { "not a session method: $method" }
        ensureInitialized()
        val id = escapeForJs(resolverId)
        return pollAsync(
            "ss",
            loaderCall(
                "(function(){var r=window.__resolverLoader.getResolver&&window.__resolverLoader.getResolver('$id');" +
                    "if(!r||typeof r.$method!=='function')throw new Error('$method not available');return r;})().$method()",
            ),
            attempts = (timeoutMs / LOOKUP_POLL_INTERVAL_MS).toInt().coerceAtLeast(1),
            throwOnFailure = true,
        )
    }

    /**
     * Wraps a loader [call] as one async-IIFE expression (pollAsync splices it into
     * `var result = <expression>`) that tags a `notReady` plugin error so the poll can
     * tell "not ready yet" from a failure.
     */
    private fun loaderCall(call: String): String =
        "await (async()=>{try{return $call}catch(e){throw new Error((e&&e.notReady?'notReady:':'')+(e&&e.message||e))}})()"

    /**
     * Run an async JS [expression] and return its JSON-stringified result via the
     * unique-key poll (a bare async IIFE yields the unresolved Promise on both
     * runtimes; see docs/agents/plugins-axe.md "Extensibility principle"). Null on null/error/timeout,
     * or, with [throwOnFailure], null only for a null answer and a throw for an
     * error or timeout.
     */
    private suspend fun pollAsync(
        prefix: String,
        expression: String,
        attempts: Int = ALBUM_POLL_ATTEMPTS,
        throwOnFailure: Boolean = false,
    ): String? {
        val key = "${prefix}_${lookupCounter++}"
        jsRuntime.evaluate(
            """
            (function() {
                window.__resolveResults = window.__resolveResults || {};
                window.__resolveResults['$key'] = 'pending';
                (async () => {
                    try {
                        var result = $expression;
                        window.__resolveResults['$key'] = result ? JSON.stringify(result) : 'null';
                    } catch (e) {
                        window.__resolveResults['$key'] = 'error:' + ((e && e.message) ? e.message : String(e));
                    }
                })();
            })();
            """.trimIndent(),
        )
        repeat(attempts) {
            delay(LOOKUP_POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window.__resolveResults['$key']")?.unquote()
            if (raw != null && raw != "pending") {
                jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
                if (raw.startsWith("error:notReady:") && throwOnFailure) {
                    throw PluginNotReadyException("Plugin not ready: ${raw.removePrefix("error:notReady:")}")
                }
                if (raw.startsWith("error:") && throwOnFailure) throw IllegalStateException("Plugin call failed: ${raw.removePrefix("error:")}")
                if (raw == "null" || raw.startsWith("error:")) return null
                return raw
            }
        }
        // Nothing is coming: drop the slot, so a timed-out call leaves nothing behind.
        jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
        if (throwOnFailure) throw IllegalStateException("Plugin call didn't answer in time")
        return null
    }

    /** Loaded plugins that declare `capabilities.html5Stream`, as (id, name) — the resolvers whose playback the host owns (plan parachord-mobile#664). */
    fun html5StreamPlugins(): List<PluginInfo> = plugins.value.filter { it.capabilities["html5Stream"] == true }

    /** The loaded plugin behind [resolverId] when it declares `capabilities.html5Stream`, else null. */
    fun html5StreamPlugin(resolverId: String?): PluginInfo? =
        resolverId?.let { id -> plugins.value.find { it.id == id && it.capabilities["html5Stream"] == true } }

    /**
     * Loaded plugins that declare `capabilities.offline` and can provide a direct
     * stream URL for download (`capabilities.html5Stream` or `getStreamUrl`).
     */
    fun offlineDownloadPlugins(): List<PluginInfo> =
        plugins.value.filter { it.capabilities["offline"] == true && (it.capabilities["html5Stream"] == true || it.hasStreamUrl) }

    /** The loaded plugin behind [resolverId] when it can download tracks for offline playback, else null. */
    fun offlineDownloadPlugin(resolverId: String?): PluginInfo? =
        resolverId?.let { id ->
            plugins.value.find {
                it.id == id && it.capabilities["offline"] == true && (it.capabilities["html5Stream"] == true || it.hasStreamUrl)
            }
        }

    /**
     * An `html5Stream` plugin's `getStreamUrl(track, config)` (plan
     * parachord-mobile#664): the plain stream URL the host plays for [trackJson]
     * — a JSON object shaped like the plugin's own results (`{ "subsonicId": … }`) —
     * or null when the plugin can't build one (not configured).
     *
     * The returned URL carries the plugin's credentials in its query (a
     * Subsonic token+salt pair replays until the password changes), so it
     * lives for THIS play only: never persist it on the track, in the resolver
     * cache, the saved queue, sync, or a log line.
     *
     * Throws when the plugin threw or didn't answer in time (#566): that's a
     * resolver that couldn't answer, not one with no URL.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun getStreamUrl(resolverId: String, trackJson: String): String? {
        ensureInitialized()
        val b64 = Base64.encode(trackJson.encodeToByteArray())
        val raw = pollAsync(
            "gsu",
            // One expression — pollAsync splices this into `var result = <expression>`, so a
            // statement list here is a syntax error and the call never answers.
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.getStreamUrl) return null; " +
                "return await r.getStreamUrl(JSON.parse(atob('$b64')), r.config || {}); })()",
            attempts = LOOKUP_POLL_ATTEMPTS,
            throwOnFailure = true,
        ) ?: return null
        return runCatching {
            (Json.parseToJsonElement(raw) as? JsonPrimitive)?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * The loaded plugin behind [resolverId] when this host plays it through
     * `getStreamUrl` ([playsThroughStreamUrl] for [hostPaths]): an
     * `html5Stream` plugin (Subsonic), or, where the host has no Widevine
     * engine (iOS), a Widevine plugin that also implements `getStreamUrl`
     * (Amazon Music's purchases). By capability and method, never by id.
     */
    fun streamUrlPlugin(resolverId: String?, hostPaths: Set<String>): PluginInfo? =
        resolverId?.let { id -> plugins.value.find { it.id == id && playsThroughStreamUrl(it, hostPaths) } }

    /**
     * The Widevine plugin behind [resolverId] when it also implements
     * `getStreamUrl` (desktop's `drmFallback`, parachord#1613): its plain
     * stream plays when the DRM stream didn't start.
     */
    fun drmPlainStreamPlugin(resolverId: String?): PluginInfo? =
        widevinePlugin(resolverId)?.takeIf { it.hasStreamUrl }

    /**
     * The plugin's `getStreamUrl(track, config)`, with its error kept: the
     * raw `{ok:true,url}` / `{ok:false,error:{reason,message}}` JSON for
     * [com.parachord.shared.playback.PluginStreamReplies.parse], or null with no
     * answer. The URL is a credential for this play only: never log the raw reply.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun requestStreamUrl(resolverId: String, trackJson: String): String? {
        ensureInitialized()
        val b64 = Base64.encode(trackJson.encodeToByteArray())
        return pollAsync(
            "gsr",
            // One expression (see [getStreamUrl]).
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r || !r.getStreamUrl) return { ok: false, error: { reason: 'load-failed', message: 'no getStreamUrl' } }; " +
                "try { const u = await r.getStreamUrl(JSON.parse(atob('$b64')), r.config || {}); " +
                "return { ok: true, url: (typeof u === 'string' && u) ? u : null }; } " +
                "catch (e) { return { ok: false, error: { reason: (e && e.reason) || 'playback-failed', " +
                "message: String((e && e.message) || e).slice(0, 300) } }; } })()",
            attempts = (STREAM_URL_TIMEOUT_MS / LOOKUP_POLL_INTERVAL_MS).toInt(),
        )
    }

    /**
     * The plugin's `signInPromptDecision(inputs)` (desktop's sign-in hiccup
     * rule, parachord#1523): [inputsJson] is `{ reason, cookiesSignedIn,
     * streak: { firstAt, lastAt }, now }`; answers its `{ prompt, streak }`
     * JSON, or null when it doesn't implement it. Throws on a failure.
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    suspend fun signInPromptDecision(resolverId: String, inputsJson: String): String? {
        ensureInitialized()
        val b64 = Base64.encode(inputsJson.encodeToByteArray())
        return pollAsync(
            "sipd",
            loaderCall(
                "(function(){var r=window.__resolverLoader.getResolver&&window.__resolverLoader.getResolver('${escapeForJs(resolverId)}');" +
                    "if(!r||typeof r.signInPromptDecision!=='function')return null;" +
                    "return r.signInPromptDecision(JSON.parse(atob('$b64')));})()",
            ),
            attempts = STATUS_POLL_ATTEMPTS,
            throwOnFailure = true,
        )
    }

    // ── The plugin-supplied Widevine path (capabilities.widevine) ──────

    /**
     * The loaded plugin behind [resolverId] when it plays through the host's
     * Widevine engine: `capabilities.widevine` AND both `getPlaybackManifest`
     * and `relayLicense` (desktop's presence check). Capability-driven, never
     * by id.
     */
    /**
     * The loaded plugin behind [resolverId] when an iOS host plays it as
     * FairPlay HLS: its DRM pair (`getPlaybackManifest` + `relayLicense`),
     * which answers an iOS host with `type: 'hls-fairplay'` (desktop #1627).
     */
    fun fairPlayPlugin(resolverId: String?): PluginInfo? =
        resolverId?.let { id ->
            plugins.value.find { it.id == id && it.capabilities["widevine"] == true && it.hasDrmPair }
        }

    fun widevinePlugin(resolverId: String?): PluginInfo? =
        resolverId?.let { id ->
            plugins.value.find { it.id == id && it.capabilities["widevine"] == true && it.hasDrmPair }
        }

    /**
     * Opens a DRM session: the bootstrap's `__pcDrm.open` calls the plugin's
     * `getPlaybackManifest(track, config)` within [budgetMs] and keeps the
     * plugin's `context` in JS. The raw `{ok, sessionId, manifest, extras}` /
     * `{ok:false, error}` JSON ([com.parachord.shared.playback.drm.PluginDrmReplies.open]),
     * or null with no answer. Never log it: the manifest is content.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun openDrmSession(
        resolverId: String,
        trackJson: String,
        budgetMs: Long,
        /** Which reply this host plays: `dash-widevine` (Android) or `hls-fairplay` (iOS, desktop #1627). */
        accept: String = DRM_ACCEPT_WIDEVINE,
    ): String? {
        ensureInitialized()
        require(accept == DRM_ACCEPT_WIDEVINE || accept == DRM_ACCEPT_FAIRPLAY) { "unknown DRM reply: $accept" }
        val b64 = Base64.encode(trackJson.encodeToByteArray())
        return pollAsync(
            "drmo",
            "await window.__pcDrm.open('${escapeForJs(resolverId)}', JSON.parse(atob('$b64')), $budgetMs, '$accept')",
            attempts = ((budgetMs + 3_000) / LOOKUP_POLL_INTERVAL_MS).toInt(),
        )
    }

    /** One licence round trip through the plugin's `relayLicense` (`__pcDrm.license`); the raw reply JSON or null. */
    suspend fun relayDrmLicense(sessionId: String, challengeB64: String, budgetMs: Long): String? {
        // Base64 only: anything else would be the caller's bug, never sent into JS.
        if (!Regex("^[A-Za-z0-9+/=]*$").matches(challengeB64)) return null
        return pollAsync(
            "drml",
            "await window.__pcDrm.license('${escapeForJs(sessionId)}', '$challengeB64', $budgetMs)",
            attempts = ((budgetMs + 3_000) / LOOKUP_POLL_INTERVAL_MS).toInt(),
        )
    }

    /** Hands a player event to the session's plugin `handlePlayerEvent` (fire and forget on the JS side). */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun sendDrmPlayerEvent(sessionId: String, eventJson: String) {
        val b64 = Base64.encode(eventJson.encodeToByteArray())
        jsRuntime.evaluate(
            "window.__pcDrm && window.__pcDrm.event('${escapeForJs(sessionId)}', JSON.parse(atob('$b64'))); null",
        )
    }

    /** Drops a session's plugin context (`__pcDrm.close`). */
    suspend fun closeDrmSession(sessionId: String) {
        jsRuntime.evaluate("window.__pcDrm && window.__pcDrm.close('${escapeForJs(sessionId)}'); null")
    }

    /**
     * One plugin's `isConfigured(config)`: whether its saved config is complete
     * (desktop's rule — an enabled resolver that isn't configured shows as
     * needing setup and stays out of resolution). A plugin without the function
     * counts as configured. Sync, one evaluate, no request. Answer cached until
     * the config changes ([refreshConfiguredCache]).
     */
    suspend fun isPluginConfigured(resolverId: String): Boolean =
        isPluginConfiguredOrNull(resolverId) ?: true

    /**
     * The plugin's own `isConfigured` answer, or null when it gave none: the
     * runtime isn't ready yet (a cold start can run before the WebView has
     * loaded) or the evaluate failed (the plugin threw). A null is never
     * cached, so the next ask answers once the runtime can.
     *
     * Callers choose what "no answer" means. Resolution ([isPluginConfigured])
     * treats it as configured: a plugin that isn't set up answers null to a
     * resolve anyway, and refusing would record a miss. Home's account state
     * treats it as not connected, so a plugin that isn't set up never shows as
     * connected because its answer was lost.
     */
    suspend fun isPluginConfiguredOrNull(resolverId: String): Boolean? {
        if (plugins.value.find { it.id == resolverId }?.requiresAuth != true) return true
        // The app gates the plugins it sets up itself on its own sign-in state,
        // and nothing refreshes this cache when that changes.
        if (!PluginUserConfig.usesGenericSettings(resolverId)) return true
        configuredMutex.withLock {
            if (configuredCache.containsKey(resolverId)) return configuredCache[resolverId]!!
        }
        ensureInitialized()
        val raw = try {
            jsRuntime.evaluate(
                // No loader or no resolver yet (iOS's JSC host before its
                // plugins load) answers null, which is never cached: caching
                // it would fix the plugin's state for the session (#671 review).
                "(function() { if (!window.__resolverLoader) return null; " +
                    "const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                    "if (!r) return null; if (!r.isConfigured) return true; return !!r.isConfigured(r.config || {}); })()",
            )?.unquote()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (raw != "true" && raw != "false") return null
        val configured = raw == "true"
        configuredMutex.withLock { configuredCache[resolverId] = configured }
        return configured
    }

    /** Forget the cached `isConfigured` answers (a settings save changed the config). */
    suspend fun refreshConfiguredCache(pluginId: String? = null) {
        configuredMutex.withLock {
            if (pluginId == null) configuredCache.clear() else configuredCache.remove(pluginId)
        }
    }

    private val configuredMutex = kotlinx.coroutines.sync.Mutex()
    private val configuredCache = mutableMapOf<String, Boolean>()

    /**
     * One plugin's `search(query, config)` via the unique-key poll, for the
     * settings screen's Test connection: a plugin whose credentials are broken
     * THROWS with the server's status in the message (Subsonic's "40 Wrong
     * username or password"), a working one answers its results. The raw JSON
     * array, or null when the plugin answered nothing.
     */
    suspend fun searchForConnectionTest(resolverId: String): String? {
        ensureInitialized()
        return pollAsync(
            "tst",
            // One expression (see [getStreamUrl]): a statement list here is a
            // syntax error inside pollAsync's `var result = …` wrapper.
            "await (async () => { const r = window.__resolverLoader.getResolver('${escapeForJs(resolverId)}'); " +
                "if (!r) throw new Error('not loaded'); if (!r.search) return null; " +
                "return await r.search('test', r.config || {}); })()",
            attempts = LOOKUP_POLL_ATTEMPTS,
            throwOnFailure = true,
        )
    }

    // ── AI Provider Calls ────────────────────────────────────────────

    /**
     * A chat / generate / `listModels` call on an AI plug-in, through the
     * unique-key poll like every other plug-in call: a bare `(async () => …)()`
     * answers the unresolved Promise (`{}` on Android's WebView,
     * `[object Promise]` on JSC) once the plug-in awaits a request, so the host
     * reads the result from `window.__resolveResults` instead. [argsJson] is the
     * call's argument list as one JSON array, Base64-encoded, so no message, key
     * or endpoint can break out of the script. A plug-in's own error comes back
     * as the poll's error — the chat shows the plug-in's words.
     *
     * `apply` keeps `this` the resolver object, as `r.chat(…)` would: a plug-in
     * reaching `this.lib` still finds it.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun aiPluginCall(pluginId: String, method: String, argsJson: String): String {
        val decoded = decodedJsonExpression(Base64.encode(argsJson.encodeToByteArray()))
        return "await (async()=>{try{" +
            "var r=window.__resolverLoader.getResolver('${escapeForJs(pluginId)}');" +
            "if(!r||typeof r.$method!=='function')throw new Error('$method not available');" +
            "var a=$decoded;" +
            "return r.$method.apply(r,a);" +
            "}catch(e){throw new Error((e&&e.notReady?'notReady:':'')+(e&&e.message||e))}})()"
    }

    /**
     * The JS expression for the JSON document Base64-encoded in [b64]. atob
     * answers a byte-per-char string, so it is decoded as UTF-8 before
     * JSON.parse: a Cyrillic prompt or an accented title must survive intact.
     */
    private fun decodedJsonExpression(b64: String): String =
        "JSON.parse(decodeURIComponent(atob('$b64').split('').map(" +
            "function(c){return '%'+('0'+c.charCodeAt(0).toString(16)).slice(-2)}).join('')))"

    /** A JSON document for [aiPluginCall]'s argument list; anything unreadable is an empty object. */
    private fun jsonArg(raw: String): JsonElement =
        try { json.parseToJsonElement(raw) } catch (_: Exception) { JsonObject(emptyMap()) }

    /** A generate call (AI playlists): the plug-in's reply JSON. */
    suspend fun aiGenerate(pluginId: String, prompt: String, configJson: String, contextJson: String?): String? {
        ensureInitialized()
        val args = buildJsonArray {
            add(JsonPrimitive(prompt))
            add(jsonArg(configJson))
            add(contextJson?.let { jsonArg(it) } ?: JsonNull)
        }.toString()
        return pollAsync(
            "aigen",
            aiPluginCall(pluginId, "generate", args),
            attempts = (AI_CALL_TIMEOUT_MS / LOOKUP_POLL_INTERVAL_MS).toInt(),
            throwOnFailure = true,
        )
    }

    /** A chat call: the plug-in's reply JSON (`{ content, toolCalls }`), or a throw with its own words. */
    suspend fun aiChat(pluginId: String, messagesJson: String, toolsJson: String, configJson: String): String? {
        ensureInitialized()
        val args = buildJsonArray {
            add(jsonArg(messagesJson))
            add(jsonArg(toolsJson))
            add(jsonArg(configJson))
        }.toString()
        return pollAsync(
            "aichat",
            aiPluginCall(pluginId, "chat", args),
            // An LLM answer takes as long as it takes: the providers' own HTTP
            // client allows 60 s, and a local model can be slower.
            attempts = (AI_CALL_TIMEOUT_MS / LOOKUP_POLL_INTERVAL_MS).toInt(),
            throwOnFailure = true,
        )
    }

    /** A plug-in's model list (`[{value,label}]` or `["id"]`), or null when it couldn't answer. */
    suspend fun listModels(pluginId: String, configJson: String): String? {
        ensureInitialized()
        val args = buildJsonArray { add(jsonArg(configJson)) }.toString()
        return pollAsync(
            "aimodels",
            aiPluginCall(pluginId, "listModels", args),
            attempts = (AI_MODELS_TIMEOUT_MS / LOOKUP_POLL_INTERVAL_MS).toInt(),
        )
    }

    /**
     * The models a plug-in's `model` field offers (#398): a `dynamic-select`
     * asks its `listModels(config)` and falls back to the manifest's own
     * choices; a static `select` shows those choices as they are.
     * Empty for a plug-in with no model field.
     */
    suspend fun modelChoices(pluginId: String, configJson: String): List<PluginConfigOption> {
        val field = plugins.value.firstOrNull { it.id == pluginId }
            ?.configFields?.firstOrNull { it.key == "model" }
            ?: return emptyList()
        val fetched = if (PluginFields.isDynamicSelect(field)) {
            PluginFields.parseModelOptions(listModels(pluginId, configJson))
        } else {
            emptyList()
        }
        return PluginFields.options(field, fetched)
    }

    /**
     * The model id a plug-in's manifest seeds its picker with (desktop:
     * `config.model || setting.default`), whether its `model` field is a static
     * `select` or a `dynamic-select`.
     */
    fun modelDefault(pluginId: String): String =
        plugins.value.firstOrNull { it.id == pluginId }
            ?.configFields?.firstOrNull { it.key == "model" }
            ?.defaultValue
            .orEmpty()

    // ── Helpers ───────────────────────────────────────────────────────

    /**
     * Parse and validate .axe JSON content. Returns null (with a warning log)
     * if the content isn't valid JSON, doesn't have the expected shape, or
     * has a suspicious/missing manifest ID.
     * security: M7
     */
    /** An `.axe`'s top-level `requires`, or null when absent or unreadable. */
    private fun parseRequires(axeJson: String): JsonElement? =
        try { json.decodeFromString<AxeFile>(axeJson).requires } catch (_: Exception) { null }

    private fun parsePluginInfo(axeJson: String): PluginInfo? {
        return try {
            val axe = json.decodeFromString<AxeFile>(axeJson)
            val m = axe.manifest
            // Validate required fields (security: M7)
            if (m.id.isBlank()) {
                Log.w(TAG, "Rejecting .axe with blank manifest.id")
                return null
            }
            if (!Regex("^[A-Za-z0-9_-]+$").matches(m.id)) {
                Log.w(TAG, "Rejecting .axe with invalid manifest.id: '${m.id}'")
                return null
            }
            PluginInfo(
                id = m.id,
                name = m.name ?: m.id,
                version = m.version ?: "0.0.0",
                type = m.type ?: "",
                icon = m.icon ?: "",
                color = m.color ?: "",
                capabilities = axe.capabilities ?: emptyMap(),
                configFields = axe.settings?.configurable?.map { (key, field) ->
                    PluginConfigField(
                        key = key,
                        type = field.type,
                        label = field.label ?: key,
                        description = field.description,
                        placeholder = field.placeholder,
                        required = field.required,
                        advanced = field.advanced,
                        hasDefault = field.default != null,
                        defaultValue = (field.default as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "",
                        options = field.options.map { it.toPublic() }.filter { it.value.isNotBlank() },
                        allowCustom = field.allowCustom,
                        fallbackOptions = field.fallbackOptions.map { it.toPublic() }.filter { it.value.isNotBlank() },
                    )
                } ?: emptyList(),
                switches = PluginSwitches.parse(axe.settings?.switches),
                requiresAuth = axe.settings?.requiresAuth ?: false,
                authType = axe.settings?.authType,
                hasSignIn = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("signIn") == true,
                hasSignOut = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("signOut") == true,
                hasSignInPromptDecision = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("signInPromptDecision") == true,
                hasDrmPair = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.let {
                    it.containsKey("getPlaybackManifest") && it.containsKey("relayLicense")
                } == true,
                hasStreamUrl = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("getStreamUrl") == true,
                hasConfirmSources = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("confirmSources") == true,
                loves = com.parachord.shared.loves.loveDescriptor(axe.loves),
                hasLoveTrack = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("loveTrack") == true,
                hasLovedPage = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("getLovedPage") == true,
                hasIsSignedIn = (axe.implementation as? kotlinx.serialization.json.JsonObject)?.containsKey("isSignedIn") == true,
                requiredHostBridges = PluginCompat.requiredHostBridges(axe.requires).orEmpty(),
                optionalHostBridges = PluginCompat.optionalHostBridges(axe.requires).orEmpty(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse .axe manifest: ${e.message}", e)
            null
        }
    }

    /**
     * The app version an `.axe`'s `manifest.minAppVersion` asks of this
     * platform when this app is below it, else null ([PluginCompat]).
     */
    fun requiredAppVersion(axeJson: String): String? = try {
        val manifest = json.decodeFromString<AxeFile>(axeJson).manifest
        PluginCompat.requiredAppVersion(manifest.minAppVersion, appVersion, platform)
    } catch (_: Exception) {
        null
    }

    /** Compare two semver strings. Returns >0 if a > b, <0 if a < b, 0 if equal. */
    fun compareSemver(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va - vb
        }
        return 0
    }

    /** Escape a string for safe embedding in JS template literals (backtick strings). */
    private fun escapeForJs(s: String): String =
        s.replace("\\", "\\\\")
            .replace("`", "\\`")
            .replace("\$", "\\\$")
            .replace("'", "\\'")

    /** Strip outer quotes from evaluateJavascript results. */
    private fun String.unquote(): String {
        if (startsWith("\"") && endsWith("\"") && length >= 2) {
            return substring(1, length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
        }
        return this
    }

    // ── .axe file parsing models ─────────────────────────────────────

    @Serializable
    private data class AxeFile(
        val manifest: AxeManifest,
        val capabilities: Map<String, Boolean>? = null,
        val settings: AxeSettings? = null,
        /** `requires.hostBridges` / `optionalHostBridges` (desktop parachord#1355, #1561). */
        val requires: JsonElement? = null,
        /** The plugin's methods; only their names are read here. */
        val implementation: JsonElement? = null,
        /** The top-level `loves` field (#861). */
        val loves: JsonElement? = null,
    )

    @Serializable
    private data class AxeManifest(
        val id: String,
        val name: String? = null,
        val version: String? = null,
        val type: String? = null,
        val icon: String? = null,
        val color: String? = null,
        val minAppVersion: JsonElement? = null,
    )

    @Serializable
    private data class AxeSettings(
        val requiresAuth: Boolean = false,
        val authType: String? = null,
        val configurable: Map<String, AxeConfigField> = emptyMap(),
        /** The plug-in's own on/off options ([PluginSwitches.parse]). */
        val switches: JsonElement? = null,
    )

    @Serializable
    private data class AxeConfigField(
        val type: String = "text",
        val label: String? = null,
        val description: String? = null,
        val placeholder: String? = null,
        val required: Boolean = false,
        val advanced: Boolean = false,
        val default: JsonElement? = null,
        val options: List<AxeConfigOption> = emptyList(),
        val allowCustom: Boolean = false,
        val fallbackOptions: List<AxeConfigOption> = emptyList(),
    )

}

/** A `select` / `dynamic-select` choice of a manifest. An `.axe` may write a bare string. */
@Serializable(with = AxeConfigOptionSerializer::class)
private data class AxeConfigOption(val value: String, val label: String) {
    fun toPublic(): PluginManager.PluginConfigOption = PluginManager.PluginConfigOption(value, label)
}

/**
 * A manifest's `options` / `fallbackOptions` entry. Every bundled `.axe` writes
 * `{ value, label }`; a bare string is accepted as both (desktop's Select reads
 * either).
 */
private object AxeConfigOptionSerializer : KSerializer<AxeConfigOption> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("AxeConfigOption")

    override fun deserialize(decoder: Decoder): AxeConfigOption {
        val input = decoder as? JsonDecoder ?: throw IllegalArgumentException("A manifest field expects a JSON value")
        val element = input.decodeJsonElement()
        // A bare string is its own value and label; a number or a boolean isn't a choice.
        (element as? JsonPrimitive)?.takeIf { it.isString }?.let {
            return AxeConfigOption(it.content, it.content)
        }
        val obj = element as? JsonObject ?: return AxeConfigOption("", "")
        fun text(key: String) = (obj[key] as? JsonPrimitive)?.content
        val value = text("value") ?: text("id") ?: ""
        return AxeConfigOption(value, text("label") ?: text("name") ?: value)
    }

    override fun serialize(encoder: Encoder, value: AxeConfigOption) {
        throw UnsupportedOperationException("A manifest is only read")
    }
}
