package com.parachord.shared.resolver

import com.parachord.shared.plugin.PluginManager
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit-tests the shared [ResolverCoordinator] orchestration (#210, Task 1):
 * the fan-out (spotify lambda + native ids + axe ids), the active/exclude gate,
 * the re-score, and the two return contracts (`resolveScored` unranked vs
 * `resolveRanked` floored+priority-ordered).
 *
 * ## Why narrow lambda inputs instead of `SettingsStore` / `PluginManager`
 *
 * The plan sketched the coordinator constructor as taking the concrete
 * `SettingsStore` + `PluginManager`. Both are platform-tied (SettingsStore wraps
 * a `KvStore`/`SecureTokenStore`; PluginManager wraps a `PluginFileAccess` +
 * `JsRuntime`) and can't be cheaply constructed in `commonTest`. Per the Task 1
 * guidance ("REFACTOR the coordinator to depend on narrow suspend-lambda inputs
 * … the same lambda-forwarding pattern used elsewhere in `shared/`"), the
 * coordinator instead takes `getActive` / `getDisabled` / `getPlugins` lambdas.
 * The Android/iOS bindings close over `settingsStore.getActiveResolvers()`,
 * `settingsStore.getDisabledPlugins()`, and `pluginManager.plugins.value` — so
 * production behavior is identical, and the test stays real (real
 * [ResolverScoring], real [PluginManager.PluginInfo], real [ResolverGating]).
 */
class ResolverCoordinatorTest {

    /** In-memory [ResolverRuntime]: a `resolverId → ResolvedSource` map. Records
     *  which native + axe ids the coordinator actually asked to resolve. */
    private class FakeRuntime(
        override val nativeResolverIds: Set<String>,
        private val natives: Map<String, ResolvedSource> = emptyMap(),
        private val axes: Map<String, ResolvedSource> = emptyMap(),
        /** Ids that throw, as a resolver that couldn't answer does (#566). */
        private val failing: Set<String> = emptySet(),
    ) : ResolverRuntime {
        val askedNative = mutableListOf<String>()
        val askedAxe = mutableListOf<String>()

        override suspend fun resolveNative(
            resolverId: String,
            query: String,
            targetTitle: String?,
            targetArtist: String?,
            album: String?,
        ): ResolvedSource? {
            askedNative += resolverId
            if (resolverId in failing) throw IllegalStateException("offline")
            return natives[resolverId]
        }

        override suspend fun resolveAxe(
            resolverId: String,
            query: String,
            targetTitle: String?,
            targetArtist: String?,
            album: String?,
        ): ResolvedSource? {
            askedAxe += resolverId
            if (resolverId in failing) throw IllegalStateException("plugin timed out")
            return axes[resolverId]
        }
    }

    private fun plugin(id: String, resolve: Boolean = true) =
        PluginManager.PluginInfo(id = id, name = id, version = "1.0.0", capabilities = mapOf("resolve" to resolve))

    private fun source(
        resolver: String,
        matchedTitle: String? = null,
        matchedArtist: String? = null,
        confidence: Double? = 0.9,
    ) = ResolvedSource(
        url = "u-$resolver",
        sourceType = resolver,
        resolver = resolver,
        confidence = confidence,
        matchedTitle = matchedTitle,
        matchedArtist = matchedArtist,
    )

    /** Real [ResolverScoring] with the canonical priority order. In production
     *  the coordinator's `getActive` and `ResolverScoring.getActiveResolvers`
     *  both close over the SAME `settingsStore.getActiveResolvers()` — mirror that
     *  here so the search gate and the rank filter agree. */
    private fun scoring(active: List<String> = emptyList()) = ResolverScoring(
        getResolverOrder = { ResolverScoring.CANONICAL_RESOLVER_ORDER },
        getActiveResolvers = { active },
    )

    private fun coordinator(
        runtime: ResolverRuntime,
        plugins: List<PluginManager.PluginInfo> = emptyList(),
        active: List<String> = emptyList(),
        disabled: Set<String> = emptySet(),
        spotify: suspend (String) -> ResolvedSource? = { null },
        onSpotifyTarget: (MatchTarget) -> Unit = {},
    ) = ResolverCoordinator(
        runtime = runtime,
        scoring = scoring(active),
        getActive = { active },
        getDisabled = { disabled },
        getPlugins = { plugins },
        resolveSpotify = { q, target -> onSpotifyTarget(target); spotify(q) },
    )

    @Test
    fun resolveScored_fansOutSpotifyNativesAxe_unionRescored_unranked() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud", "localfiles"),
            natives = mapOf(
                // applemusic: correct both-match → 0.95
                "applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                // soundcloud: wrong artist (single-axis) → collapses to 0.50, stays present (unranked)
                "soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Wrong Band"),
            ),
            axes = mapOf("bandcamp" to source("bandcamp", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            spotify = { source("spotify", matchedTitle = "Clover", matchedArtist = "Tundra 212") },
        )

        val out = coord.resolveScored("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")
        val byResolver = out.associateBy { it.resolver }

        // Union: spotify + applemusic + soundcloud + bandcamp (localfiles returned null).
        assertEquals(setOf("spotify", "applemusic", "soundcloud", "bandcamp"), byResolver.keys)
        // Re-scored: both-match → 0.95, single-axis → 0.50.
        assertEquals(0.95, byResolver["spotify"]!!.confidence)
        assertEquals(0.95, byResolver["applemusic"]!!.confidence)
        assertEquals(0.95, byResolver["bandcamp"]!!.confidence)
        // UNRANKED: the sub-floor 0.50 source is still present (no floor applied here).
        assertEquals(0.50, byResolver["soundcloud"]!!.confidence)
    }

    @Test
    fun resolveRanked_dropsSubFloor_andOrdersByPriority() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud", "localfiles"),
            natives = mapOf(
                "applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                // single-axis → 0.50, must be dropped by the 0.60 floor
                "soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Wrong Band"),
            ),
        )
        val coord = coordinator(
            runtime,
            spotify = { source("spotify", matchedTitle = "Clover", matchedArtist = "Tundra 212") },
        )

        val out = coord.resolveRanked("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")

        // soundcloud (0.50) dropped by floor; spotify before applemusic by canonical priority.
        assertEquals(listOf("spotify", "applemusic"), out.map { it.resolver })
        assertTrue(out.none { it.resolver == "soundcloud" })
    }

    @Test
    fun excludeResolvers_skipsNamedResolver_neverAsked() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud", "localfiles"),
            natives = mapOf(
                "applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                "soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
            ),
            axes = mapOf("bandcamp" to source("bandcamp", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        var spotifyAsked = false
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            spotify = { spotifyAsked = true; source("spotify") },
        )

        val out = coord.resolveScored(
            "Tundra 212 Clover",
            targetTitle = "Clover",
            targetArtist = "Tundra 212",
            excludeResolvers = setOf("spotify", "soundcloud", "bandcamp"),
        )

        // Excluded spotify (lambda), soundcloud (native), bandcamp (axe) were never asked.
        assertFalse(spotifyAsked)
        assertFalse("soundcloud" in runtime.askedNative)
        assertFalse("bandcamp" in runtime.askedAxe)
        // applemusic (not excluded) still resolved.
        assertTrue("applemusic" in runtime.askedNative)
        assertEquals(setOf("applemusic"), out.map { it.resolver }.toSet())
    }

    @Test
    fun resolveRankedWithHints_andReport_forwardExcludeResolvers() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud"),
            natives = mapOf(
                "applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                "soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
            ),
            axes = mapOf("subsonic" to source("subsonic", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("subsonic")),
            spotify = { source("spotify", matchedTitle = "Clover", matchedArtist = "Tundra 212") },
        )

        val ranked = coord.resolveRankedWithHints(
            "Tundra 212 Clover",
            targetTitle = "Clover",
            targetArtist = "Tundra 212",
            excludeResolvers = setOf("subsonic", "spotify"),
        )
        assertEquals(setOf("applemusic", "soundcloud"), ranked.map { it.resolver }.toSet())
        assertFalse("subsonic" in runtime.askedAxe)

        runtime.askedNative.clear()
        runtime.askedAxe.clear()
        val report = coord.resolveRankedWithHintsReport(
            "Tundra 212 Clover",
            targetTitle = "Clover",
            targetArtist = "Tundra 212",
            excludeResolvers = setOf("subsonic"),
        )
        assertFalse("subsonic" in runtime.askedAxe)
        assertTrue("spotify" in report.sources.map { it.resolver })
        assertTrue("applemusic" in report.sources.map { it.resolver })
    }

    @Test
    fun nativeIdNotInRuntimeSet_isNeverResolved() = runTest {
        // youtube is NOT in nativeResolverIds and has no resolve-capable plugin →
        // it must never be asked as native, and never appear in output.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            natives = mapOf(
                "applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                // even if the fake "knows" youtube, the coordinator must not ask for it
                "youtube" to source("youtube", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
            ),
        )
        val coord = coordinator(runtime, spotify = { null })

        val out = coord.resolveScored("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")

        assertFalse("youtube" in runtime.askedNative)
        assertEquals(listOf("applemusic"), runtime.askedNative)
        assertNull(out.firstOrNull { it.resolver == "youtube" })
        assertNotNull(out.firstOrNull { it.resolver == "applemusic" })
    }

    @Test
    fun emptyResults_returnEmptyList_onBothContracts() = runTest {
        // Nothing registered in the runtime, spotify off → exercises the
        // selectRanked empty-input short-circuit through the coordinator.
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic"))
        val coord = coordinator(runtime, spotify = { null })
        assertEquals(emptyList(), coord.resolveScored("q", "Clover", "Tundra 212"))
        assertEquals(emptyList(), coord.resolveRanked("q", "Clover", "Tundra 212"))
    }

    @Test
    fun spotify_receivesTheTargetTrack_onBothPaths() = runTest {
        val runtime = FakeRuntime(nativeResolverIds = emptySet())
        val targets = mutableListOf<MatchTarget>()
        val coord = coordinator(runtime, onSpotifyTarget = { targets += it })
        coord.resolveScored("Tundra 212 Clover", "Clover", "Tundra 212", targetIsrc = "USRC17607839")
        coord.resolveSingle("spotify", "Tundra 212 Clover", "Clover", "Tundra 212", null, targetMbid = "m-1")
        assertEquals(
            listOf(
                MatchTarget("Clover", "Tundra 212", isrc = "USRC17607839"),
                MatchTarget("Clover", "Tundra 212", mbid = "m-1"),
            ),
            targets,
        )
    }

    // --- resolveSingle (additive single-resolver re-resolution, #210 Task 6) ---

    @Test
    fun resolveSingle_spotify_callsSpotifyLambda() = runTest {
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic"))
        var spotifyAsked = false
        val coord = coordinator(
            runtime,
            spotify = { spotifyAsked = true; source("spotify", "Clover", "Tundra 212") },
        )
        val out = coord.resolveSingle("spotify", "Tundra 212 Clover", "Clover", "Tundra 212", null)
        assertTrue(spotifyAsked)
        assertNotNull(out)
        assertEquals("spotify", out.resolver)
        assertEquals(0.95, out.confidence) // re-scored both-match
    }

    @Test
    fun resolveSingle_native_callsResolveNative() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud", "localfiles"),
            natives = mapOf("applemusic" to source("applemusic", "Clover", "Tundra 212")),
        )
        val coord = coordinator(runtime, spotify = { null })
        val out = coord.resolveSingle("applemusic", "Tundra 212 Clover", "Clover", "Tundra 212", null)
        assertEquals(listOf("applemusic"), runtime.askedNative)
        assertNotNull(out)
        assertEquals("applemusic", out.resolver)
        assertEquals(0.95, out.confidence)
    }

    @Test
    fun resolveSingle_axe_loaded_callsResolveAxe() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            axes = mapOf("bandcamp" to source("bandcamp", "Clover", "Tundra 212")),
        )
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            spotify = { null },
        )
        val out = coord.resolveSingle("bandcamp", "Tundra 212 Clover", "Clover", "Tundra 212", null)
        assertEquals(listOf("bandcamp"), runtime.askedAxe)
        assertNotNull(out)
        assertEquals("bandcamp", out.resolver)
        assertEquals(0.95, out.confidence)
    }

    @Test
    fun resolveSingle_axe_notLoaded_returnsNull_neverAsked() = runTest {
        // bandcamp is not a loaded plugin → must not be asked, must return null.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            axes = mapOf("bandcamp" to source("bandcamp", "Clover", "Tundra 212")),
        )
        val coord = coordinator(runtime, plugins = emptyList(), spotify = { null })
        val out = coord.resolveSingle("bandcamp", "Tundra 212 Clover", "Clover", "Tundra 212", null)
        assertNull(out)
        assertFalse("bandcamp" in runtime.askedAxe)
    }

    @Test
    fun resolveSingle_belowFloor_singleAxis_returnsNull() = runTest {
        // soundcloud matches title only (wrong artist) → 0.50 → below the 0.60 floor → null.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud", "localfiles"),
            natives = mapOf("soundcloud" to source("soundcloud", "Clover", "Wrong Band")),
        )
        val coord = coordinator(runtime, spotify = { null })
        val out = coord.resolveSingle("soundcloud", "Tundra 212 Clover", "Clover", "Tundra 212", null)
        assertNull(out)
    }

    @Test
    fun nonEmptyActive_filtersSpotifyAndAxe_keepsOnlyActive() = runTest {
        // active = [applemusic] only — this is the iOS path (active is always a
        // non-empty seeded set there). spotify (lambda) + bandcamp (axe) must be
        // gated OUT by the `id in active` check; only the applemusic native runs.
        // The other tests only exercise the `active.isEmpty()` (Android) branch.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            natives = mapOf("applemusic" to source("applemusic", "Clover", "Tundra 212")),
            axes = mapOf("bandcamp" to source("bandcamp", "Clover", "Tundra 212")),
        )
        var spotifyAsked = false
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            active = listOf("applemusic"),
            spotify = { spotifyAsked = true; source("spotify", "Clover", "Tundra 212") },
        )
        val out = coord.resolveScored("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")
        assertFalse(spotifyAsked)                        // spotify not in active → never asked
        assertFalse("bandcamp" in runtime.askedAxe)      // bandcamp not in active → never asked
        assertEquals(listOf("applemusic"), runtime.askedNative)
        assertEquals(setOf("applemusic"), out.map { it.resolver }.toSet())
    }

    @Test
    fun resolveRankedWithHints_knownSpotifyId_emitsDirectly_neverSearchesSpotify() = runTest {
        // #211: a track that already carries a spotifyId must NOT fire a Spotify
        // search — the ID is emitted directly (confidence 1.0) and spotify is
        // excluded from the fan-out. AM still resolves via search.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            natives = mapOf("applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        var spotifyAsked = false
        val coord = coordinator(runtime, spotify = { spotifyAsked = true; source("spotify") })

        val out = coord.resolveRankedWithHints(
            "Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212",
            spotifyId = "abc123",
        )

        assertFalse(spotifyAsked) // the whole point: no Spotify search when the ID is known
        val sp = out.first { it.resolver == "spotify" }
        assertEquals("abc123", sp.spotifyId)
        assertEquals(1.0, sp.confidence)
        // spotify (1.0, priority 0) ranks above applemusic (0.95, priority 1).
        assertEquals(listOf("spotify", "applemusic"), out.map { it.resolver })
    }

    @Test
    fun resolveRankedWithHints_noHints_fallsBackToSearch() = runTest {
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic"))
        var spotifyAsked = false
        val coord = coordinator(runtime, spotify = { spotifyAsked = true; source("spotify", "Clover", "Tundra 212") })

        val out = coord.resolveRankedWithHints("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")

        assertTrue(spotifyAsked) // no hint → normal search path
        assertEquals(listOf("spotify"), out.map { it.resolver })
    }

    @Test
    fun resolveRankedWithHints_disabledHintResolver_filteredByActive() = runTest {
        // spotify disabled (active = [applemusic], spotify not in it) → the hint is
        // built but selectRanked's active filter drops it; no Spotify search either.
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            natives = mapOf("applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        var spotifyAsked = false
        val coord = coordinator(
            runtime, active = listOf("applemusic"),
            spotify = { spotifyAsked = true; source("spotify") },
        )

        val out = coord.resolveRankedWithHints(
            "Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212",
            spotifyId = "abc123",
        )

        assertFalse(spotifyAsked)
        assertEquals(setOf("applemusic"), out.map { it.resolver }.toSet()) // spotify hint filtered out
    }

    @Test
    fun aBuyOnlySource_isFoundInTheReport_lastAndNotMissed_andNeverInThePlayableList() = runTest {
        // #727: the sweep still asks the others, and iOS's cache keeps it as found.
        val runtime = FakeRuntime(
            nativeResolverIds = emptySet(),
            axes = mapOf(
                "bandcamp" to source("bandcamp", "Clover", "Tundra 212").copy(streamable = false),
                "youtube" to source("youtube", "Clover", "Tundra 212"),
            ),
        )
        val coord = coordinator(runtime, plugins = listOf(plugin("bandcamp"), plugin("youtube")))

        val report = coord.resolveRankedWithHintsReport("q", targetTitle = "Clover", targetArtist = "Tundra 212")
        assertEquals(listOf("youtube", "bandcamp"), report.sources.map { it.resolver })
        assertFalse("bandcamp" in report.missed)
        assertFalse("bandcamp" in report.failed)

        val playable = coord.resolveRankedWithHints("q", targetTitle = "Clover", targetArtist = "Tundra 212")
        assertEquals(listOf("youtube"), playable.map { it.resolver })
    }

    // --- #566: a resolver that couldn't answer is not one with no match ---

    @Test
    fun resolveScoredReport_aThrowingResolverIsFailed_andTheOthersStillAnswer() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud"),
            natives = mapOf("soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
            failing = setOf("applemusic", "bandcamp"),
        )
        val coord = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            spotify = { throw IllegalStateException("rate limited") },
        )
        val report = coord.resolveScoredReport("Tundra 212 Clover", targetTitle = "Clover", targetArtist = "Tundra 212")
        assertEquals(listOf("soundcloud"), report.sources.map { it.resolver })
        assertEquals(setOf("spotify", "applemusic", "soundcloud", "bandcamp"), report.asked)
        assertEquals(setOf("spotify", "applemusic", "bandcamp"), report.failed)
        assertEquals(emptySet(), report.missed)
    }

    @Test
    fun resolveScoredReport_aNullAnswerIsAMiss_notAFailure() = runTest {
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic"))
        val report = coordinator(runtime).resolveScoredReport("q", "Clover", "Tundra 212")
        assertEquals(emptySet(), report.failed)
        assertEquals(setOf("spotify", "applemusic"), report.missed)
    }

    @Test
    fun resolveScoredReport_onlyResolvers_asksJustThose() = runTest {
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic", "soundcloud"),
            natives = mapOf("applemusic" to source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212")),
        )
        var spotifyAsked = false
        val report = coordinator(
            runtime,
            plugins = listOf(plugin("bandcamp")),
            spotify = { spotifyAsked = true; null },
        ).resolveScoredReport("q", "Clover", "Tundra 212", onlyResolvers = setOf("applemusic"))
        assertEquals(listOf("applemusic"), runtime.askedNative)
        assertEquals(emptyList(), runtime.askedAxe)
        assertFalse(spotifyAsked)
        assertEquals(setOf("applemusic"), report.asked)
    }

    @Test
    fun resolveRankedWithHintsReport_keepsTheHint_andReportsTheFailedSearches() = runTest {
        // The #566 case: every search failed, only the stored Apple Music id is left.
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic", "soundcloud"), failing = setOf("soundcloud"))
        val report = coordinator(runtime, spotify = { throw IllegalStateException("offline") })
            .resolveRankedWithHintsReport("q", "Clover", "Tundra 212", appleMusicId = "1880091921")
        assertEquals(listOf("applemusic"), report.sources.map { it.resolver })
        assertEquals(setOf("spotify", "soundcloud"), report.failed)
        // The hinted resolver isn't searched, so it's neither asked nor failed.
        assertFalse("applemusic" in report.asked)
    }

    @Test
    fun resolveSingle_throwsWhenTheResolverCouldNotAnswer() = runTest {
        val runtime = FakeRuntime(nativeResolverIds = setOf("applemusic"), failing = setOf("applemusic"))
        val failure = runCatching {
            coordinator(runtime).resolveSingle("applemusic", "q", "Clover", "Tundra 212", null)
        }.exceptionOrNull()
        assertNotNull(failure)
    }

    @Test
    fun resolveScored_asksThePlugins_onceTheyHaveLoaded_withoutHoldingBackTheNatives() = runTest {
        // A resolve at launch, before the plugin system has loaded (#598): the
        // natives answer first, and the `.axe` resolvers are still asked.
        val pluginsLoaded = kotlinx.coroutines.CompletableDeferred<List<PluginManager.PluginInfo>>()
        val runtime = FakeRuntime(
            nativeResolverIds = setOf("applemusic"),
            natives = mapOf("applemusic" to source("applemusic", matchedTitle = "Judy Is a Punk", matchedArtist = "Ramones")),
            axes = mapOf("soundcloud" to source("soundcloud", matchedTitle = "Judy Is A Punk", matchedArtist = "The Ramones")),
        )
        val coord = ResolverCoordinator(
            runtime = runtime,
            scoring = scoring(),
            getActive = { emptyList() },
            getDisabled = { emptySet() },
            getPlugins = { pluginsLoaded.await() },
            resolveSpotify = { _, _ -> null },
        )
        val report = async { coord.resolveScoredReport("Ramones Judy Is a Punk", "Judy Is a Punk", "Ramones") }
        testScheduler.runCurrent()
        assertEquals(listOf("applemusic"), runtime.askedNative)
        assertTrue(runtime.askedAxe.isEmpty())
        pluginsLoaded.complete(listOf(plugin("soundcloud")))
        val done = report.await()
        assertEquals(listOf("soundcloud"), runtime.askedAxe)
        assertEquals(setOf("applemusic", "soundcloud"), done.sources.map { it.resolver }.toSet())
        assertTrue("soundcloud" in done.asked)
    }

    // --- #873: a plugin that couldn't be asked is failed, not a miss ---

    /** `.axe` resolves throw [com.parachord.shared.plugin.PluginUnavailableException] until [pluginsUp], as `PluginManager.resolve` does. */
    private class PluginsDownRuntime(private val axes: Map<String, ResolvedSource>) : ResolverRuntime {
        var pluginsUp = false
        val askedAxe = mutableListOf<String>()
        override val nativeResolverIds = setOf("applemusic")
        override suspend fun resolveNative(
            resolverId: String, query: String, targetTitle: String?, targetArtist: String?, album: String?,
        ): ResolvedSource? = source("applemusic", matchedTitle = "Clover", matchedArtist = "Tundra 212")
        override suspend fun resolveAxe(
            resolverId: String, query: String, targetTitle: String?, targetArtist: String?, album: String?,
        ): ResolvedSource? {
            askedAxe += resolverId
            if (!pluginsUp) throw com.parachord.shared.plugin.PluginUnavailableException("Plugins aren't available yet")
            return axes[resolverId]
        }
        private fun source(resolver: String, matchedTitle: String, matchedArtist: String) = ResolvedSource(
            url = "u-$resolver", sourceType = resolver, resolver = resolver, confidence = 0.9,
            matchedTitle = matchedTitle, matchedArtist = matchedArtist,
        )
    }

    @Test
    fun `plugins that couldn't be asked are failed — and the retry asks them once they're up`() = runTest {
        val runtime = PluginsDownRuntime(
            axes = mapOf(
                "bandcamp" to source("bandcamp", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
                "soundcloud" to source("soundcloud", matchedTitle = "Clover", matchedArtist = "Tundra 212"),
            ),
        )
        // The plugins the runtime would load (PluginManager.resolutionPlugins reads them from disk while it's down).
        val c = coordinator(runtime, plugins = listOf(plugin("bandcamp"), plugin("soundcloud")))

        val first = c.resolveScoredReport("Tundra 212 Clover", "Clover", "Tundra 212")
        assertEquals(listOf("applemusic"), first.sources.map { it.resolver })
        assertEquals(setOf("bandcamp", "soundcloud"), first.failed)
        assertFalse(first.missed.any { it == "bandcamp" || it == "soundcloud" }, "a plugin that wasn't asked isn't a miss")

        runtime.pluginsUp = true
        runtime.askedAxe.clear()
        val retry = c.resolveScoredReport("Tundra 212 Clover", "Clover", "Tundra 212", onlyResolvers = first.failed)
        assertEquals(setOf("bandcamp", "soundcloud"), runtime.askedAxe.toSet())
        assertEquals(setOf("bandcamp", "soundcloud"), retry.sources.map { it.resolver }.toSet())
        assertEquals(emptySet(), retry.failed)
    }
}
