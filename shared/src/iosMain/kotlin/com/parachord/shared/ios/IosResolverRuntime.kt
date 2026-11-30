package com.parachord.shared.ios

import com.parachord.shared.platform.Log
import com.parachord.shared.api.auth.retryAfterSoundCloudRejection

import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.plugin.IosJsRuntime
import com.parachord.shared.resolver.AppleMusicCatalogLookup
import com.parachord.shared.resolver.AppleMusicCatalogResolver
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.ResolverRuntime
import com.parachord.shared.resolver.pickResolveAnswer
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * iOS [ResolverRuntime] (#210, D2). Owns the platform-specific native resolver
 * (Apple Music via the catalog HTTP API) and `.axe` execution via the
 * JavaScriptCore unique-key polling workaround.
 *
 * The shared [com.parachord.shared.resolver.ResolverCoordinator] owns the
 * fan-out, the Spotify branch (injected lambda), gating, re-score and ranking.
 * Spotify is NOT a dependency here — it lives entirely in the coordinator.
 *
 * These bodies were moved from `IosResolverCoordinator` (Task 3). Apple Music
 * now resolves through the shared [AppleMusicCatalogResolver], as on Android.
 *
 * ## Concurrency through one JSC context
 *
 * The shared `PluginManager.resolve` reads a bare `(async()=>…)()` IIFE
 * synchronously, which yields `[object Promise]` on JSC (CLAUDE.md mistake
 * #27). We instead kick off the async resolve storing its outcome under a
 * UNIQUE per-call key in `window.__resolveResults`, then poll. A single
 * shared global (like `__lastPluginResult`) would be clobbered when several
 * resolves run concurrently; unique keys keep each call isolated, so the
 * `async { … }` fan-out can interleave on the JSC run loop (each `delay`
 * yields; each fetch callback fires independently).
 */
class IosResolverRuntime(
    private val jsRuntime: IosJsRuntime,
    private val settingsStore: SettingsStore,
    private val trackDao: TrackDao,
    /**
     * The Apple Music catalog search, shared with Android: one throttled
     * catalog GET with the developer token (the app-wide
     * `MusicKitCatalogLimiter`, #241) and the best title + artist match.
     */
    private val appleMusicResolver: AppleMusicCatalogResolver,
    /**
     * Refreshes the SoundCloud sign-in after SoundCloud refused the token the
     * plugin sent ([com.parachord.shared.api.auth.SoundCloudAuth.refreshAfterRejection]);
     * true when a different token is now stored. Null: no retry (#598).
     */
    private val refreshSoundCloudAfterRejection: (suspend (String?) -> Boolean)? = null,
    /**
     * Whether [resolverId] plays through `getStreamUrl` here (Subsonic, Amazon
     * Music's purchases): its results carry no URL, so they're kept under the
     * non-secret placeholder, and a Widevine plugin's own result fields
     * ([ResolvedSource.pluginFields]) ride along for the plugin to read back.
     */
    private val playsThroughStreamUrl: (String) -> Boolean = { false },
    /**
     * Throws when [resolverId] can't be asked: the plugins aren't loaded yet, or
     * this one isn't (`PluginManager.requireLoaded`, #873). Its throw makes the
     * coordinator record the plugin as failed, so it's asked again.
     */
    private val requireLoaded: (String) -> Unit = {},
) : ResolverRuntime {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // Main-confined (all coroutines here run on Dispatchers.Main), so a
    // plain counter is race-free — there is no true parallelism.
    private var callCounter = 0

    // localfiles joins the native set (#219) — resolved from the scanned
    // device-library rows in the DB, played via AVPlayer (no .axe / network).
    override val nativeResolverIds = setOf("applemusic", "localfiles")

    override suspend fun resolveNative(
        resolverId: String,
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        album: String?,
    ): ResolvedSource? = when (resolverId) {
        // No developer token → the catalog makes no request. The album breaks a
        // tie between catalog songs that share artist and title exactly.
        "applemusic" -> resolveAppleMusicNative(query, targetTitle, targetArtist, targetAlbum = album)
        "localfiles" -> resolveLocalFileNative(targetTitle, targetArtist)
        else -> null
    }

    /**
     * Identity-aware dispatch (#402): the Apple Music catalog search returns up to
     * ten hits, so it gets the target ISRC to prefer an exact recording before
     * name matching (desktop `findBestMatch` tier 2; catalog songs carry an ISRC,
     * not an MBID), and the album to break a tie between recordings that share
     * artist and title (mobile #719). Android parity:
     * `AndroidResolverRuntime.resolveNative`.
     */
    override suspend fun resolveNative(
        resolverId: String,
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        album: String?,
        targetIsrc: String?,
        targetMbid: String?,
    ): ResolvedSource? =
        if (resolverId == "applemusic") {
            resolveAppleMusicNative(query, targetTitle, targetArtist, targetIsrc, album)
        } else {
            resolveNative(resolverId, query, targetTitle, targetArtist, album)
        }

    /**
     * Native localfiles resolution (#219) — exact, case-insensitive title+artist
     * match against the scanned device-library rows in the DB; deterministic 1.0
     * confidence (Android parity, AndroidResolverRuntime.resolveLocalFile). The
     * sourceUrl is the MPMediaItem `assetURL` (file://) the scanner persisted, which
     * AVPlayer plays directly (PlaybackRouter already routes "localfiles" → avPlayer).
     */
    private suspend fun resolveLocalFileNative(targetTitle: String?, targetArtist: String?): ResolvedSource? {
        if (targetTitle.isNullOrBlank() || targetArtist.isNullOrBlank()) return null
        val track = trackDao.findLocalFile(targetTitle, targetArtist) ?: return null
        val sourceUrl = track.sourceUrl ?: return null
        return ResolvedSource(
            url = sourceUrl,
            sourceType = "local",
            resolver = "localfiles",
            confidence = 1.0,
            matchedTitle = track.title,
            matchedArtist = track.artist,
            matchedDurationMs = track.duration,
            isrc = com.parachord.shared.resolver.validateIsrc(track.isrc),
            // Recording MBID for the identity tier of scoreConfidence (#402).
            recordingMbid = track.recordingMbid,
            artworkUrl = track.artworkUrl,
        )
    }

    override suspend fun resolveAxe(
        resolverId: String,
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        album: String?,
    ): ResolvedSource? = resolveAxe(resolverId, query, targetTitle, targetArtist, album, null, null)

    /**
     * The album and the target's recording identity ride along: a plug-in that
     * answers its service's results as a list is ranked by the app
     * ([pickResolveAnswer]), the album breaking a tie between recordings that
     * share artist and title exactly, an exact ISRC or recording MBID deciding
     * before any name comparison (mobile #719, desktop parachord#1258 step 1).
     */
    override suspend fun resolveAxe(
        resolverId: String,
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        album: String?,
        targetIsrc: String?,
        targetMbid: String?,
    ): ResolvedSource? {
        val refresh = refreshSoundCloudAfterRejection
            ?: return resolveOne(resolverId, targetArtist ?: "", targetTitle ?: "", album, targetIsrc, targetMbid)
        // A SoundCloud 401 refreshes the sign-in and asks once more (#598).
        return retryAfterSoundCloudRejection(
            resolverId,
            currentToken = { settingsStore.getSoundCloudToken() },
            refreshAfterRejection = refresh,
        ) { resolveOne(resolverId, targetArtist ?: "", targetTitle ?: "", album, targetIsrc, targetMbid) }
    }

    /**
     * Resolve a single track via one `.axe` resolver, awaiting its Promise.
     * Null when the plugin answered with no match; throws when it threw, timed
     * out or returned something unreadable (#566, see [ResolverRuntime]).
     */
    private suspend fun resolveOne(
        resolverId: String,
        artist: String,
        title: String,
        album: String?,
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): ResolvedSource? {
        // The runtime not ready or the plugin not loaded is a resolver that
        // couldn't answer, never "found nothing" (#873).
        requireLoaded(resolverId)
        val key = "res_${callCounter++}"
        val a = artist.jsEsc()
        val t = title.jsEsc()
        val alb = if (album != null) "'${album.jsEsc()}'" else "null"

        jsRuntime.evaluate(
            """
            (function() {
                window.__resolveResults = window.__resolveResults || {};
                window.__resolveResults['$key'] = 'pending';
                (async () => {
                    try {
                        var r = window.__resolverLoader.getResolver('$resolverId');
                        if (!r) throw new Error('not loaded');
                        if (!r.resolve) { window.__resolveResults['$key'] = 'null'; return; }
                        var result = await r.resolve('$a', '$t', $alb, r.config || {});
                        window.__resolveResults['$key'] = result ? JSON.stringify(result) : 'null';
                    } catch (e) {
                        window.__resolveResults['$key'] = 'error:' + ((e && e.message) ? e.message : String(e));
                    }
                })();
            })();
            """.trimIndent(),
        )

        repeat(POLL_ATTEMPTS) {
            delay(POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window.__resolveResults['$key']")
            if (raw != null && raw != "pending") {
                // Free the slot so the map doesn't grow unbounded across plays.
                jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
                if (raw.startsWith("error:")) throw IllegalStateException("$resolverId resolve failed: ${raw.removePrefix("error:")}")
                if (raw == "null") return null
                // One track or the service's results as a list (desktop
                // parachord#1258 step 2): a single object is a one-item list and
                // gets the same check, a list is ranked with the shared matcher,
                // the target's album and identity breaking ties (mobile #719).
                // What follows runs on the chosen candidate, so the id and URL
                // extraction is the same either way.
                val chosen = pickResolveAnswer(raw, title, artist, album, targetIsrc, targetMbid)
                if (chosen == null) {
                    // A plug-in's own pick is only a candidate: say why it was
                    // refused, as desktop does.
                    Log.w("IosResolverRuntime", "$resolverId answered but nothing in it is '$title' by '$artist'")
                    return null
                }
                val parsed = json.decodeFromString<AxeResolveResult>(chosen)

                // ID-based resolvers (Apple Music, Spotify) return NO top-level
                // `url` — they carry a catalog ID (appleMusicId / spotifyUri) and
                // route through MusicKit / Spotify Connect, not AVPlayer. Only
                // URL-based resolvers (soundcloud, bandcamp, direct) carry a
                // playable stream `url`. Accept a source if it has EITHER a
                // playable URL or a routable ID. (Android's AxeResolveResult
                // required `url` because native-first means it only ever runs
                // url-based .axe like bandcamp/youtube — applemusic.axe.resolve
                // never executes there.)
                val playableUrl = parsed.url
                    // The plugin's own `<resolverId>Url` (Bandcamp returns
                    // only `bandcampUrl`).
                    ?: com.parachord.shared.resolver.pluginServiceUrl(chosen, resolverId)
                    ?: parsed.previewUrl
                    ?: parsed.soundcloudUrl
                    ?: parsed.appleMusicUrl
                    ?: parsed.spotifyUrl
                val hasRoutableId = parsed.appleMusicId != null ||
                    parsed.spotifyUri != null || parsed.spotifyId != null ||
                    parsed.soundcloudId != null
                // A plugin played through getStreamUrl (Subsonic, Amazon's
                // purchases) carries no URL: its stream is built at play time.
                // Kept under the non-secret placeholder (`subsonic:track:<id>`),
                // as Android's resolveViaPlugin does.
                val streamPlugin = playsThroughStreamUrl(resolverId)
                val pluginTrackId = com.parachord.shared.resolver.pluginTrackId(chosen, resolverId)
                val pluginFields = if (streamPlugin) com.parachord.shared.resolver.pluginResultFields(chosen) else null
                val placeholder = if (!streamPlugin) null else
                    (pluginTrackId ?: pluginFields?.get("id"))?.let { com.parachord.shared.resolver.pluginTrackUrl(resolverId, it) }
                if (playableUrl == null && !hasRoutableId && placeholder == null) return null

                return ResolvedSource(
                    // For AM/Spotify the router keys off the ID; url is the
                    // best-available stream (e.g. AM 30s previewUrl) or empty.
                    url = playableUrl ?: placeholder ?: "",
                    sourceType = parsed.sourceType ?: resolverId,
                    resolver = resolverId,
                    spotifyUri = parsed.spotifyUri,
                    spotifyId = parsed.spotifyId,
                    soundcloudId = parsed.soundcloudId,
                    soundcloudUrl = parsed.soundcloudUrl,
                    appleMusicId = parsed.appleMusicId,
                    bandcampTrackId = com.parachord.shared.resolver.pluginBandcampTrackId(chosen),
                    pluginTrackId = pluginTrackId,
                    pluginFields = pluginFields,
                    // Optional `.axe` result field — a streaming resolver MAY
                    // supply its ISRC for the MBID fallback. Validated/normalized
                    // so a malformed value never enters the source record (#217).
                    isrc = com.parachord.shared.resolver.validateIsrc(parsed.isrc),
                    // Optional `.axe` recording MBID (`mbid`, then `recordingMbid` —
                    // desktop's precedence) for the identity tier (#402).
                    recordingMbid = parsed.mbid?.takeIf { it.isNotEmpty() }
                        ?: parsed.recordingMbid?.takeIf { it.isNotEmpty() },
                    // Placeholder — overridden by scoreConfidence in resolveSources.
                    confidence = 0.9,
                    matchedTitle = parsed.title,
                    matchedArtist = parsed.artist,
                    matchedDurationMs = parsed.duration,
                    artworkUrl = parsed.albumArt,
                )
            }
        }
        throw IllegalStateException("$resolverId resolve didn't answer in time")
    }

    /**
     * Native Apple Music resolution through the shared catalog search (Android
     * runs the same [AppleMusicCatalogResolver]). Only a found song is a
     * source; its placeholder 0.9 confidence is replaced by `scoreConfidence`
     * in the coordinator's re-score, so a wrong-song hit is still dropped by
     * the 0.60 floor. iOS has no iTunes fallback: a catalog that can't be
     * reached leaves the track to the other resolvers, and is reported as
     * unable to answer (#566) so Apple Music is asked again later.
     */
    private suspend fun resolveAppleMusicNative(
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        targetIsrc: String? = null,
        targetAlbum: String? = null,
    ): ResolvedSource? =
        when (val result = appleMusicResolver.lookup(query, targetTitle, targetArtist, targetIsrc, targetAlbum)) {
            is AppleMusicCatalogLookup.Found -> result.source
            AppleMusicCatalogLookup.Unavailable -> {
                Log.d("IosResolverRuntime", "Apple Music catalog unavailable — Apple Music source skipped")
                throw IllegalStateException("Apple Music catalog unavailable")
            }
            else -> null
        }

    /** The plugin's model `setting` object, read SYNCHRONOUSLY from the loaded
     *  `.axe` (a property read, no Promise) — `{type, default, options, fallbackOptions}`. */
    private suspend fun readModelSetting(pluginId: String): JsonObject? {
        val raw = jsRuntime.evaluate(
            """
            (function() {
                var r = window.__resolverLoader.getResolver('$pluginId');
                var m = (r && r.settings && r.settings.configurable && r.settings.configurable.model)
                     || (r && r.configurable && r.configurable.model);
                return m ? JSON.stringify(m) : 'null';
            })()
            """.trimIndent(),
        )
        return if (raw != null && raw != "null") runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() else null
    }

    /** The plugin's default model id — desktop seeds the picker with this
     *  (`metaServiceConfigs[id].model || modelSetting.default`, app.js:59532). */
    @Throws(Throwable::class)
    suspend fun aiModelDefault(pluginId: String): String =
        readModelSetting(pluginId)?.get("default")?.jsonPrimitive?.contentOrNull ?: ""

    /**
     * Model list for an AI `.axe` plugin, mirroring desktop's render precedence
     * (app.js ~L59519): a `dynamic-select` plugin fetches live via `listModels`,
     * falling back to the plugin's curated `fallbackOptions` when that's empty/keyless;
     * a static `select` plugin shows its curated `options`. All marketplace-driven.
     */
    @Throws(Throwable::class)
    suspend fun aiModels(pluginId: String, apiKey: String): List<String> {
        val setting = readModelSetting(pluginId)
        fun opts(field: String): List<String> =
            setting?.get(field)?.jsonArray?.mapNotNull {
                runCatching { it.jsonObject["value"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            }.orEmpty()
        return if (setting?.get("type")?.jsonPrimitive?.contentOrNull == "dynamic-select") {
            val dynamic = if (apiKey.isNotBlank()) listModelsDynamic(pluginId, apiKey) else emptyList()
            dynamic.ifEmpty { opts("fallbackOptions") }
        } else {
            opts("options")
        }
    }

    /**
     * Run an AI `.axe` plugin's `listModels(config)` via the SAME JSC unique-key
     * polling as [resolveOne] (a bare `(async()=>)()` returns `[object Promise]` on
     * JavaScriptCore). The plugin owns the provider's model API + filtering — this
     * is just the host glue, so iOS shares the marketplace `.axe` like Android does.
     * Returns the model ids the plugin reports; [] on no key / error.
     */
    private suspend fun listModelsDynamic(pluginId: String, apiKey: String): List<String> {
        val key = "lm_${callCounter++}"
        val k = apiKey.jsEsc()
        jsRuntime.evaluate(
            """
            (function() {
                window.__resolveResults = window.__resolveResults || {};
                window.__resolveResults['$key'] = 'pending';
                (async () => {
                    try {
                        var r = window.__resolverLoader.getResolver('$pluginId');
                        if (!r || !r.listModels) { window.__resolveResults['$key'] = 'null'; return; }
                        var result = await r.listModels({ apiKey: '$k' });
                        window.__resolveResults['$key'] = result ? JSON.stringify(result) : 'null';
                    } catch (e) {
                        window.__resolveResults['$key'] = 'error:' + ((e && e.message) ? e.message : String(e));
                    }
                })();
            })();
            """.trimIndent(),
        )
        repeat(POLL_ATTEMPTS) {
            delay(POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window.__resolveResults['$key']")
            if (raw != null && raw != "pending") {
                jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
                if (raw == "null" || raw.startsWith("error:")) return emptyList()
                // The .axe returns [{value,label}, …] (or bare strings) — take the value.
                return runCatching {
                    json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                        runCatching { el.jsonObject["value"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                            ?: runCatching { el.jsonPrimitive.contentOrNull }.getOrNull()
                    }
                }.getOrElse { emptyList() }
            }
        }
        return emptyList()
    }

    /**
     * Registry-driven playlist resolution (#281) — the iOS counterpart of
     * `PluginManager.lookupPlaylist`. Finds the resolver whose `urlPatterns` claim
     * [url] and runs its `lookupPlaylist` via the same JSC unique-key poll as
     * [resolveOne]/[listModelsDynamic]. Returns the raw `{playlist, resolverId}` JSON
     * (caller parses), or null when no resolver claims it / it lacks `lookupPlaylist`
     * / the lookup fails. JSC returns the JS string value raw, so no unquoting.
     * Throws `PlaylistSourceGoneException` when the plug-in says it's gone (#872).
     */
    @Throws(Throwable::class)
    suspend fun lookupPlaylist(url: String): String? {
        val key = "lpl_${callCounter++}"
        val u = url.jsEsc()
        jsRuntime.evaluate(com.parachord.shared.plugin.pluginPlaylistLookupScript(key, u))
        // As long as Android waits (shared PLAYLIST_LOOKUP_TIMEOUT_MS, #778).
        repeat((com.parachord.shared.plugin.PLAYLIST_LOOKUP_TIMEOUT_MS / POLL_INTERVAL_MS).toInt()) {
            delay(POLL_INTERVAL_MS)
            val raw = jsRuntime.evaluate("window.__resolveResults['$key']")
            if (raw != null && raw != "pending") {
                jsRuntime.evaluate("delete window.__resolveResults['$key']; null")
                // A `not-found` reason throws PlaylistSourceGoneException (#872).
                return com.parachord.shared.plugin.pluginPlaylistLookupAnswer(raw)
            }
        }
        return null
    }

    private fun String.jsEsc(): String = replace("\\", "\\\\").replace("'", "\\'")

    private companion object {
        const val POLL_ATTEMPTS = 50
        const val POLL_INTERVAL_MS = 100L
    }
}

/**
 * Wire shape of an `.axe` resolver's `resolve()` JSON result — mirrors
 * Android's `AxeResolveResult`. Mapped to [ResolvedSource] (the `.axe`
 * returns no confidence; that's computed via
 * [com.parachord.shared.resolver.scoreConfidence]).
 */
@Serializable
private data class AxeResolveResult(
    val url: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val duration: Long? = null,
    val sourceType: String? = null,
    val spotifyUri: String? = null,
    val spotifyId: String? = null,
    val spotifyUrl: String? = null,
    val soundcloudId: String? = null,
    val soundcloudUrl: String? = null,
    val appleMusicId: String? = null,
    val appleMusicUrl: String? = null,
    val isrc: String? = null,
    val mbid: String? = null,
    val recordingMbid: String? = null,
    val previewUrl: String? = null,
    val albumArt: String? = null,
)
