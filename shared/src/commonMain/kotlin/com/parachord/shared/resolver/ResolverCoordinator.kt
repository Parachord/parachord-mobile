package com.parachord.shared.resolver

import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * What one resolve found, and which resolvers took part (#566).
 *
 * @param sources the sources found (as the method returning it documents:
 *   scored, or ranked and floored).
 * @param asked the resolvers that were asked.
 * @param failed the asked resolvers that couldn't answer (threw). Their
 *   absence from [sources] says nothing about the track: ask them again later,
 *   and don't keep this answer as complete.
 */
data class ResolveReport(
    val sources: List<ResolvedSource>,
    val asked: Set<String> = emptySet(),
    val failed: Set<String> = emptySet(),
) {
    /** Asked resolvers that answered with no match. */
    val missed: Set<String> get() = asked - failed - sources.map { it.resolver }.toSet()
}

/**
 * The single shared resolver-orchestration unit (#210). Collapses the
 * duplicated fan-out logic from Android's `ResolverManager.resolve()` and iOS's
 * `IosResolverCoordinator.resolveSources()` into one `commonMain` class, with
 * the genuinely platform-specific async behind [ResolverRuntime] + an injected
 * Spotify lambda. A resolution-logic change now lives in ONE place; both
 * platforms inherit it.
 *
 * ## Two return contracts (D1)
 *
 * - [resolveScored] — fan out + re-score, **no** ranking/floor. Matches Android
 *   `resolve()` (the 0.60 floor + priority sort run downstream via
 *   `ResolverScoring.selectBest`). A sub-floor 0.50 source is still present.
 * - [resolveRanked] — `scoring.selectRanked(resolveScored(...))`. Matches iOS
 *   `resolveSources()`: drops sub-floor sources, orders by priority.
 *
 * ## Fan-out (D2)
 *
 * spotify (via [resolveSpotify]) + each [ResolverRuntime.nativeResolverIds] id
 * that passes the gate (→ [ResolverRuntime.resolveNative]) + each
 * [ResolverGating.axeResolverIds] id (→ [ResolverRuntime.resolveAxe]). All run
 * in parallel via `coroutineScope { async { … } }`.
 *
 * ## Gate (D3)
 *
 * `isActive(id) = (active.isEmpty() || id in active) && id !in excludeResolvers`
 * for spotify + natives. `.axe` ids come from [ResolverGating.axeResolverIds]
 * (which additionally applies `id !in disabled`), then `id !in excludeResolvers`.
 *
 * ## Constructor: narrow lambda inputs (deviation from the plan sketch)
 *
 * The plan sketched the constructor as taking the concrete `SettingsStore` +
 * `PluginManager`. Both are platform-tied and can't be cheaply constructed in
 * `commonTest`, so — per the Task 1 guidance — the coordinator instead depends
 * on `getActive` / `getDisabled` / `getPlugins` suspend/plain lambdas (the same
 * lambda-forwarding pattern used across `shared/`). The Android/iOS bindings
 * close over `settingsStore.getActiveResolvers()`,
 * `settingsStore.getDisabledPlugins()`, and `pluginManager.plugins.value`, and
 * over the platform's Spotify token-gate + `spotifyClient.searchTrack` for
 * [resolveSpotify]. This keeps the coordinator unit-testable and sidesteps
 * faking Ktor / the JS runtime.
 *
 * @param resolveSpotify resolves Spotify for a query; returns null when Spotify
 *   is off / has no token / errored (the platform binding owns that gate+search).
 *   The [MatchTarget] lets it pick the requested track among the search results
 *   rather than taking the first.
 */
class ResolverCoordinator(
    private val runtime: ResolverRuntime,
    private val scoring: ResolverScoring,
    private val getActive: suspend () -> List<String>,
    private val getDisabled: suspend () -> Set<String>,
    /**
     * The loaded plugins. Suspends until the plugin system has loaded (the
     * platform binding awaits `PluginManager.ensureInitialized()`), so a
     * resolve made at launch still asks the `.axe` resolvers (#598). While the
     * JS runtime isn't ready the bindings pass the plugins it would load
     * (`PluginManager.resolutionPlugins`), whose resolves throw, so they land
     * in [ResolveReport.failed] and are retried rather than left out (#873).
     */
    private val getPlugins: suspend () -> List<PluginManager.PluginInfo>,
    private val resolveSpotify: suspend (query: String, target: MatchTarget) -> ResolvedSource?,
) {
    /**
     * Fan out across spotify + natives + axe, returning the union re-scored
     * against the target — but **unranked and unfloored** (D1). Mirrors
     * Android's `ResolverManager.resolve()`.
     *
     * @param excludeResolvers ids to SKIP this run (e.g. Android's
     *   `resolveWithHints` excludes spotify when it already has an authoritative
     *   ID). Skipped resolvers never reach the network.
     * @param targetIsrc / targetMbid the target track's recording identity (#402),
     *   when known. Feeds the identity tier of the re-score (an exact ISRC or
     *   recording-MBID match scores 1.0) and the native best-match pick. Null =
     *   name-only scoring, exactly as before.
     */
    suspend fun resolveScored(
        query: String,
        targetTitle: String? = null,
        targetArtist: String? = null,
        album: String? = null,
        excludeResolvers: Set<String> = emptySet(),
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): List<ResolvedSource> = resolveScoredReport(
        query, targetTitle, targetArtist, album, excludeResolvers,
        targetIsrc = targetIsrc, targetMbid = targetMbid,
    ).sources

    /**
     * [resolveScored], also saying which resolvers were asked and which
     * couldn't answer (#566). A resolver that throws is recorded in
     * [ResolveReport.failed] and contributes nothing; the others still answer.
     *
     * @param onlyResolvers when set, ask only these (after the usual gate):
     *   a retry of the resolvers that failed last time.
     */
    suspend fun resolveScoredReport(
        query: String,
        targetTitle: String? = null,
        targetArtist: String? = null,
        album: String? = null,
        excludeResolvers: Set<String> = emptySet(),
        onlyResolvers: Set<String>? = null,
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): ResolveReport = coroutineScope {
        val active = getActive()
        val disabled = getDisabled()

        // Gate for spotify + natives (D3). `.axe` ids come pre-filtered from
        // ResolverGating.axeResolverIds (which also applies `id !in disabled`).
        fun wanted(id: String): Boolean =
            id !in excludeResolvers && (onlyResolvers == null || id in onlyResolvers)
        fun isActive(id: String): Boolean =
            (active.isEmpty() || id in active) && wanted(id)

        // One resolver's failure must not sink the others, and must not read
        // as "no match" either.
        suspend fun attempt(id: String, block: suspend () -> ResolvedSource?): ResolverAttempt =
            try {
                ResolverAttempt(id, block(), failed = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ResolverCoordinator", "$id couldn't answer for '$query': ${e.message}")
                ResolverAttempt(id, null, failed = true)
            }

        val tasks = buildList {
            if (isActive("spotify")) {
                add(async {
                    listOf(attempt("spotify") { resolveSpotify(query, MatchTarget(targetTitle, targetArtist, targetIsrc, targetMbid, album)) })
                })
            }
            for (id in runtime.nativeResolverIds) {
                if (isActive(id)) {
                    add(async {
                        listOf(attempt(id) { runtime.resolveNative(id, query, targetTitle, targetArtist, album, targetIsrc, targetMbid) })
                    })
                }
            }
            // The `.axe` set waits for the plugins to load (getPlugins), while
            // spotify and the natives are already asking: on a cold start the
            // resolve used to read an empty plugin list, so no plugin was asked
            // and the answer was saved without SoundCloud or Bandcamp (#598).
            add(async {
                val axeIds = ResolverGating.axeResolverIds(
                    plugins = getPlugins(),
                    active = active,
                    disabled = disabled,
                    // spotify + natives are owned elsewhere — keep them out of the .axe set.
                    nativeResolverIds = runtime.nativeResolverIds + "spotify",
                )
                axeIds.filter { wanted(it) }
                    .map { id ->
                        async {
                            attempt(id) {
                                // The target's identity rides along: a plug-in answering
                                // its service's results as a list (parachord#1258 step 2,
                                // when the plug-ins switch) is ranked by the app, and an
                                // exact ISRC / recording MBID wins before any name
                                // comparison, as it does for a single-track answer.
                                runtime.resolveAxe(id, query, targetTitle, targetArtist, album, targetIsrc, targetMbid)
                            }
                        }
                    }
                    .map { it.await() }
            })
        }

        val attempts = tasks.flatMap { it.await() }
        var results = attempts.mapNotNull { it.source }

        // Re-score only when BOTH target fields are present (Android parity):
        // 0.95 when title AND artist substring-match, 0.50 single-axis. Sources
        // with no matched fields (direct-ID hints) pass through unchanged.
        if (targetTitle != null && targetArtist != null) {
            results = ResolverGating.rescore(results, targetTitle, targetArtist, targetIsrc, targetMbid)
        }
        ResolveReport(
            sources = results,
            asked = attempts.map { it.resolverId }.toSet(),
            failed = attempts.filter { it.failed }.map { it.resolverId }.toSet(),
        )
    }

    private class ResolverAttempt(val resolverId: String, val source: ResolvedSource?, val failed: Boolean)

    /**
     * [resolveScored] + `scoring.selectRanked` (D1): drop sub-floor (< 0.60)
     * sources, order by resolver priority (a [preferredResolver] jumps to the
     * front). Mirrors iOS's `IosResolverCoordinator.resolveSources()`.
     *
     * ### The album, and which edition plays
     *
     * [album] is forwarded to the runtime's `.axe` / native resolve on both
     * platforms and to a plug-in's own `resolve(artist, title, album)`: it
     * breaks a tie between recordings that share artist and title exactly
     * (mobile #719, desktop parachord#1258 step 1), and `applemusic.axe` uses it
     * for its album-search fallback (#424). It is also why Android's
     * `ResolverManager` no longer sends `null` here for `.axe`.
     *
     * No `excludeResolvers` param by design: the ranked path (iOS
     * `resolveSources`) has no exclude concept; Android's exclude-aware path
     * calls [resolveScored] directly (via `resolveWithHints`).
     */
    suspend fun resolveRanked(
        query: String,
        targetTitle: String? = null,
        targetArtist: String? = null,
        album: String? = null,
        preferredResolver: String? = null,
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): List<ResolvedSource> =
        scoring.selectRanked(
            resolveScored(
                query, targetTitle, targetArtist, album,
                targetIsrc = targetIsrc, targetMbid = targetMbid,
            ),
            preferredResolver,
        )

    /**
     * [resolveRanked] but with already-known streaming IDs (#182 parity / #211).
     * When metadata already carries a resolver's ID (e.g. Spotify-connected
     * Album / Artist-Top-Tracks rows arrive with a `spotifyId` from the provider
     * cascade), emit that ID as a direct source (confidence 1.0) and **exclude
     * that resolver from the search fan-out** — so a screen of 15 tracks doesn't
     * fire 15 redundant Spotify *searches* (which trip the shared `client_id`
     * abuse window). The known ID is NOT re-verified: the metadata layer already
     * surfaced it for this user's market, and [com.parachord.shared.playback]'s
     * router falls through to the next source at play time if it's unplayable —
     * so this actually *eliminates* the call rather than swapping search→getTrack.
     *
     * Direct-ID hints also mean the resolver badge survives a Spotify cooldown:
     * we never call Spotify for a hinted resolver, so there's no 429 to drop it.
     * Hints below the active set are still filtered by [ResolverScoring.selectRanked].
     */
    suspend fun resolveRankedWithHints(
        query: String,
        targetTitle: String? = null,
        targetArtist: String? = null,
        album: String? = null,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        soundcloudId: String? = null,
        preferredResolver: String? = null,
        targetIsrc: String? = null,
        targetMbid: String? = null,
        excludeResolvers: Set<String> = emptySet(),
    ): List<ResolvedSource> = resolveRankedWithHintsReport(
        query, targetTitle, targetArtist, album, spotifyId, appleMusicId, soundcloudId,
        preferredResolver, targetIsrc, targetMbid, excludeResolvers,
    ).sources.filterNot { it.purchaseOnly }

    /**
     * [resolveRankedWithHints], also saying which resolvers were asked and which
     * couldn't answer (#566), for a cache that must not keep a failed answer.
     * Its sources include buy-only ones, last (#727): a player leaves them out.
     */
    suspend fun resolveRankedWithHintsReport(
        query: String,
        targetTitle: String? = null,
        targetArtist: String? = null,
        album: String? = null,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        soundcloudId: String? = null,
        preferredResolver: String? = null,
        targetIsrc: String? = null,
        targetMbid: String? = null,
        excludeResolvers: Set<String> = emptySet(),
    ): ResolveReport {
        val hints = buildList {
            if (!spotifyId.isNullOrBlank()) add(
                ResolvedSource(
                    url = "spotify:track:$spotifyId", sourceType = "spotify", resolver = "spotify",
                    spotifyUri = "spotify:track:$spotifyId", spotifyId = spotifyId, confidence = 1.0,
                ),
            )
            // Only a CATALOG id is a usable hint; a library id (`i.…`) would emit a
            // source no catalog lookup can play (#265). Drop it and search instead.
            if (isAppleMusicCatalogId(appleMusicId)) add(
                ResolvedSource(
                    url = "applemusic:song:$appleMusicId", sourceType = "applemusic",
                    resolver = "applemusic", appleMusicId = appleMusicId, confidence = 1.0,
                ),
            )
            if (!soundcloudId.isNullOrBlank()) add(
                ResolvedSource(
                    url = "https://api.soundcloud.com/tracks/$soundcloudId", sourceType = "soundcloud",
                    resolver = "soundcloud", soundcloudId = soundcloudId, confidence = 1.0,
                ),
            )
        }.filterNot { it.resolver in excludeResolvers }
        val exclude = hints.map { it.resolver }.toSet() + excludeResolvers
        val cascade = resolveScoredReport(
            query, targetTitle, targetArtist, album, excludeResolvers = exclude,
            targetIsrc = targetIsrc, targetMbid = targetMbid,
        )
        // Hints win for their resolver (we excluded them from the search); the
        // cascade fills every OTHER resolver. selectRanked applies the active
        // filter + 0.60 floor + priority order to the union. A buy-only source
        // is kept, last (#727): this report is what iOS stores, and it was found.
        return cascade.copy(sources = scoring.rankFound(hints + cascade.sources, preferredResolver))
    }

    /**
     * Resolve ONE specific resolver for a track (additive re-resolution, #1 /
     * #210 Task 6). When the user enables a resolver AFTER a track was already
     * cached, the caller resolves just the newly-enabled resolver and merges it
     * into the existing (still-good) sources — rather than re-resolving
     * everything. Mirrors the pre-#210 iOS `IosResolverCoordinator.resolveSingle`
     * dispatch verbatim:
     *
     * - `spotify` → the injected [resolveSpotify] lambda (already token-gated;
     *   returns null when off / no token / errored).
     * - an id in [ResolverRuntime.nativeResolverIds] → [ResolverRuntime.resolveNative]
     *   (already availability-gated inside the runtime, e.g. blank AM dev-token).
     * - otherwise, ONLY if a resolve-capable plugin with that id is loaded
     *   (via [getPlugins]) → [ResolverRuntime.resolveAxe]; else null.
     *
     * The raw source is re-scored via [scoreConfidence] when it carries a matched
     * title/artist, then returned ONLY if `!noMatch &&
     * confidence >= MIN_CONFIDENCE_THRESHOLD` — else null (the same 0.60 floor
     * the ranked path applies). The iOS layer keeps `pluginManager.ensureInitialized()`
     * on top (platform lifecycle), not here.
     *
     * [targetIsrc] / [targetMbid] are passed through to the `.axe` pick
     * ([pickResolveAnswer]) and the re-score, when the caller has them: the
     * plug-in answers a list, the app ranks it. A caller that passes neither
     * gets name matching, as before.
     *
     * Throws when the resolver couldn't answer (#566), so the caller can retry
     * it sooner than a real no-match (null).
     */
    suspend fun resolveSingle(
        resolverId: String,
        query: String,
        targetTitle: String?,
        targetArtist: String?,
        album: String?,
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): ResolvedSource? {
        val raw = when {
            resolverId == "spotify" -> resolveSpotify(
                query,
                MatchTarget(targetTitle, targetArtist, targetIsrc, targetMbid, album),
            )
            resolverId in runtime.nativeResolverIds ->
                runtime.resolveNative(resolverId, query, targetTitle, targetArtist, album, targetIsrc, targetMbid)
            getPlugins().any { it.id == resolverId } ->
                runtime.resolveAxe(resolverId, query, targetTitle, targetArtist, album, targetIsrc, targetMbid)
            else -> null
        } ?: return null

        val scored = if (raw.matchedTitle != null || raw.matchedArtist != null) {
            raw.copy(
                confidence = scoreConfidence(
                    targetTitle ?: "",
                    targetArtist ?: "",
                    raw.matchedTitle,
                    raw.matchedArtist,
                    targetIsrc = targetIsrc,
                    targetMbid = targetMbid,
                    matchedIsrc = raw.isrc,
                    matchedMbid = raw.recordingMbid,
                ),
            )
        } else {
            raw
        }
        return if (!scored.noMatch && (scored.confidence ?: 0.0) >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD) {
            scored
        } else {
            null
        }
    }
}
