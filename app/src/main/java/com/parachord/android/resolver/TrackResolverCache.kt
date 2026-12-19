package com.parachord.android.resolver

import com.parachord.shared.resolver.ResolverBadges
import com.parachord.shared.platform.Log
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.data.metadata.MbidEnrichmentService
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.resolver.ResolverRetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Centralized, session-wide cache for track resolver results.
 *
 * Mirrors the desktop's ResolutionScheduler approach:
 * - Cross-context deduplication (one track resolved once, all screens benefit)
 * - Concurrent resolution (4 workers, matching desktop)
 * - Priority-based ordering (callers submit with context priority)
 * - Resolved IDs are backfilled into the database for persistence
 *
 * ViewModels observe [trackResolvers] for UI display and call [resolveInBackground]
 * to submit tracks for resolution.
 */
class TrackResolverCache constructor(
    private val resolverManager: ResolverManager,
    private val resolverScoring: ResolverScoring,
    private val libraryRepository: LibraryRepository,
    private val settingsStore: SettingsStore,
    private val mbidEnrichment: MbidEnrichmentService,
    private val playlistTrackDao: com.parachord.android.data.db.dao.PlaylistTrackDao,
    /** The "not playing" list (`PluginStatusStore.notPlaying`, #707): never badged. */
    private val notPlaying: kotlinx.coroutines.flow.Flow<List<String>> = kotlinx.coroutines.flow.flowOf(emptyList()),
    /**
     * Every resolved source, kept across restarts (desktop keeps its track
     * sources 7 days). Without it the cache started empty on every cold start:
     * an Android Auto play had only the track's stored IDs to route by, and
     * every list re-resolved from scratch (#452). All resolvers' sources are
     * kept — Spotify, Apple Music, SoundCloud, Bandcamp, local files, any
     * plugin's — not just the ones with a DB column. Null = memory only.
     */
    private val persisted: com.parachord.shared.cache.PersistentJsonCache<List<ResolvedSource>>? = null,
    /** Clock for the retry back-off; injectable for tests. */
    private val nowMs: () -> Long = System::currentTimeMillis,
    /**
     * The music-server plug-ins' library sources by track key
     * (`PluginLibraries.sourceIndex`, #872). Laid over the resolved sources
     * for display and playback ([trackSources], the badges, [getSources]),
     * never counted as resolved and never saved with them.
     */
    private val librarySources: kotlinx.coroutines.flow.Flow<Map<String, List<ResolvedSource>>> =
        kotlinx.coroutines.flow.flowOf(emptyMap()),
) {
    companion object {
        private const val TAG = "TrackResolverCache"
        /**
         * Permits for the priority lane — used by foreground screens
         * (the playlist the user just opened, the now-playing queue).
         * Matches desktop's 4 workers so a freshly-opened playlist gets
         * the same concurrency it would on desktop.
         */
        private const val MAX_PRIORITY_CONCURRENCY = 4
        /**
         * Permits for the background lane — Home recents, Library
         * sweeps, anything kicked off when the user is NOT looking at
         * the result. Lower so a 200-track library refresh can't starve
         * a freshly-opened playlist of bandwidth.
         */
        private const val MAX_BACKGROUND_CONCURRENCY = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Two semaphores instead of one shared `Semaphore(4)`. A single FIFO
     * lane meant that when a user opened a playlist after Home/Library
     * had already submitted ~200 tracks for resolution, those 200 sat
     * ahead of the playlist's tracks in the queue — visible badges took
     * 30+ seconds to appear, even though MusicBrainz/Last.fm/Spotify
     * could have answered almost immediately.
     *
     * The priority lane is reserved for whatever the user is currently
     * looking at; the background lane handles the rest. Total throughput
     * goes up from 4 → 6 concurrent, and the foreground always has its
     * own dedicated 4 permits regardless of background queue depth.
     */
    private val prioritySemaphore = Semaphore(MAX_PRIORITY_CONCURRENCY)
    private val backgroundSemaphore = Semaphore(MAX_BACKGROUND_CONCURRENCY)

    /**
     * The resolved sources, keyed by "title|artist": what resolution found and
     * what's saved to disk. Resolution's "already resolved" checks read this.
     */
    private val _trackSources = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())

    /** The latest library overlay, for the non-flow reads ([getSources]). */
    private val libraryOverlay = librarySources.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Every source a track can play from, keyed by "title|artist": the resolved
     * ones with the plug-ins' library sources laid over them
     * ([withLibrarySources], #872). What the UI and playback read.
     */
    private val _merged = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())
    val trackSources: StateFlow<Map<String, List<ResolvedSource>>> = _merged.asStateFlow()
    private val mergeLock = Any()

    /**
     * Adds [changed] to the resolved sources and to [trackSources] at once, so a
     * read right after a store sees it (playback resolves, stores and then
     * routes from [trackSources]). Only the changed keys are merged with the
     * overlay; every other entry keeps its instance. With [onlyNew], keys
     * already resolved are left as they are (the startup load).
     */
    private fun updateResolved(changed: Map<String, List<ResolvedSource>>, onlyNew: Boolean = false) {
        synchronized(mergeLock) {
            val current = _trackSources.value
            val apply = if (onlyNew) changed.filterKeys { it !in current } else changed
            if (apply.isEmpty()) return
            _trackSources.value = current + apply
            val overlay = libraryOverlay.value
            val merged = HashMap(_merged.value)
            for ((key, sources) in apply) merged[key] = mergeEntry(sources, overlay[key])
            _merged.value = merged
        }
    }

    /**
     * The overlay changed: rebuild [trackSources] in full, off the caller's
     * thread (the collector runs on [scope]'s Default dispatcher). The merge is
     * computed outside the lock; keys stored meanwhile are merged again before
     * it's published.
     */
    private fun rebuildMerged(overlay: Map<String, List<ResolvedSource>>) {
        val snapshot = _trackSources.value
        val full = mergeLibrary(snapshot, overlay)
        synchronized(mergeLock) {
            val now = _trackSources.value
            if (now === snapshot) {
                _merged.value = full
            } else {
                val patched = HashMap(full)
                for ((key, sources) in now) if (snapshot[key] !== sources) patched[key] = mergeEntry(sources, overlay[key])
                _merged.value = patched
            }
        }
    }

    init {
        scope.launch {
            libraryOverlay.collect { overlay ->
                // One failed rebuild must not stop the overlay for the session.
                try {
                    rebuildMerged(overlay)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Library overlay rebuild failed (${e::class.simpleName})")
                }
            }
        }
    }

    /** One track's merged entry: its resolved sources with its library ones laid over them. */
    private fun mergeEntry(resolved: List<ResolvedSource>?, library: List<ResolvedSource>?): List<ResolvedSource> {
        if (library.isNullOrEmpty()) return resolved.orEmpty()
        return com.parachord.shared.library.withLibrarySources(resolved, library) ?: resolved.orEmpty()
    }

    private fun mergeLibrary(
        resolved: Map<String, List<ResolvedSource>>,
        library: Map<String, List<ResolvedSource>>,
    ): Map<String, List<ResolvedSource>> {
        if (library.isEmpty()) return resolved
        val out = HashMap(resolved)
        for ((key, lib) in library) out[key] = mergeEntry(resolved[key], lib)
        return out
    }

    /** Completes once the saved sources are in [_trackSources]. */
    private val loaded = kotlinx.coroutines.CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                var saved = persisted?.all().orEmpty().filterValues { it.isNotEmpty() }
                // Once: before #566 a resolve whose searches all failed was saved
                // with only the ids the track carried, and never asked again for
                // 7 days. Drop those so they resolve again.
                val p = persisted
                if (p != null && !settingsStore.isTrackSourcesStoredIdPurgeDone()) {
                    val stale = saved.filterValues { ResolverRetry.isStoredIdOnly(it) }.keys
                    if (stale.isNotEmpty()) {
                        p.remove(stale)
                        saved = saved - stale
                        Log.d(TAG, "Dropped ${stale.size} saved track sources left by failed resolves")
                    }
                    settingsStore.setTrackSourcesStoredIdPurgeDone()
                }
                // Once: another song's source or cover on a track (and the
                // cover on local files' rows), which play or show again for
                // as long as they're kept.
                if (p != null && !settingsStore.isWrongSongPurgeDone()) {
                    val wrong = saved.filter { (key, sources) ->
                        ResolverRetry.holdsWrongSong(key.substringBeforeLast('|'), key.substringAfterLast('|'), sources)
                    }.keys
                    if (wrong.isNotEmpty()) {
                        p.remove(wrong)
                        saved = saved - wrong
                        Log.d(TAG, "Dropped ${wrong.size} saved track sources holding another song or its cover")
                    }
                    libraryRepository.clearLookedUpLocalArtwork()
                    settingsStore.setWrongSongPurgeDone()
                }
                // Anything resolved while loading wins over the saved copy.
                if (saved.isNotEmpty()) updateResolved(saved, onlyNew = true)
                Log.d(TAG, "Loaded ${saved.size} saved track sources")
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't load saved track sources: ${e.message}")
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    /**
     * Wait (briefly) for the saved sources to load, so a cold start routes by
     * what was resolved before instead of an empty cache.
     */
    suspend fun awaitLoaded() {
        kotlinx.coroutines.withTimeoutOrNull(3_000) { loaded.await() }
    }

    /**
     * What to ask again for a track whose resolvers failed. The album and the
     * recording identity ride along so a retry picks among a resolver's results
     * exactly as the first ask did (#402, and the album's tie-break, #719).
     */
    private class RetryRequest(
        val title: String,
        val artist: String,
        val isrc: String?,
        val mbid: String?,
        val album: String? = null,
    )

    /**
     * Resolvers that couldn't answer for a track, and when to ask them again
     * (#566). Memory only: after a restart such a track isn't on disk, so it
     * resolves from scratch.
     */
    private class PendingRetry(
        val failed: Set<String>,
        val failures: Int,
        val retryAtMs: Long,
        val request: RetryRequest?,
    )

    private val pendingRetries = mutableMapOf<String, PendingRetry>()

    /** Asks failed resolvers again when they're due ([sweepRetries]). */
    private var sweeper: Job? = null

    /**
     * Record [sources] for [key] in memory, and on disk once every resolver
     * asked has answered.
     *
     * @param failed the resolvers that couldn't answer this time (#566); they
     *   are asked again after [ResolverRetry.failedRetryDelayMs], and until
     *   none are left the sources stay off disk. Kept on disk, a moment without
     *   network showed tracks with only their stored Apple Music id for the 7
     *   days the cache keeps them. Null = not known (a caller that resolved on
     *   its own): any retry already pending for [key] stays.
     */
    private fun store(
        key: String,
        sources: List<ResolvedSource>,
        failed: Set<String>? = null,
        request: RetryRequest? = null,
    ) {
        // A library source (#872) is only ever the overlay's: never kept or
        // saved with the resolved ones, whatever a caller hands back.
        val resolved = sources.filterNot { it.fromLibrary }
        updateResolved(mapOf(key to resolved))
        val waiting = synchronized(pendingRetries) {
            when {
                failed == null -> pendingRetries.containsKey(key)
                failed.isEmpty() -> { pendingRetries.remove(key); false }
                else -> {
                    val previous = pendingRetries[key]
                    val failures = (previous?.failures ?: 0) + 1
                    pendingRetries[key] = PendingRetry(
                        failed, failures, nowMs() + ResolverRetry.failedRetryDelayMs(failures),
                        request ?: previous?.request,
                    )
                    if (sweeper?.isActive != true) sweeper = scope.launch { sweepRetries() }
                    true
                }
            }
        }
        if (waiting) return
        val p = persisted ?: return
        if (resolved.isNotEmpty()) scope.launch { p.put(key, resolved) }
    }

    /**
     * Ask failed resolvers again when their back-off ends, without waiting for
     * a screen to submit the track again: Home only re-submits when its list
     * changes, so a row resolved offline stayed incomplete until the next
     * launch. Runs on the background lane; ends when nothing is pending.
     */
    private suspend fun sweepRetries() {
        while (true) {
            val next = synchronized(pendingRetries) {
                pendingRetries.values.filter { it.request != null }.minOfOrNull { it.retryAtMs }
            } ?: return
            // At least a second between passes: a retry still in flight stays due.
            kotlinx.coroutines.delay((next - nowMs()).coerceAtLeast(1_000))
            val due = synchronized(pendingRetries) {
                pendingRetries.filter { (_, p) -> p.request != null && nowMs() >= p.retryAtMs }.toList()
            }
            for ((key, pending) in due) {
                val existing = _trackSources.value[key]
                val request = pending.request ?: continue
                if (existing == null) {
                    synchronized(pendingRetries) { pendingRetries.remove(key) }
                    continue
                }
                if (!synchronized(inFlight) { inFlight.add(key) }) continue
                scope.launch {
                    try {
                        backgroundSemaphore.withPermit {
                            retryFailed(
                                key, request.title, request.artist, request.isrc,
                                request.mbid, existing, pending.failed, request.album,
                            )
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "Retry for '${request.title}' failed: ${e.message}")
                    } finally {
                        synchronized(inFlight) { inFlight.remove(key) }
                    }
                }
            }
        }
    }

    /**
     * A plan change for [resolverId] (shared [com.parachord.shared.plugin.limitTransition],
     * run by [com.parachord.shared.plugin.PluginStatusStore]; desktop's
     * `clearResolverMisses`): drop its misses, and with [sourcesToo] its found
     * sources as well (entering a purchases-only plan, where a source found on
     * another plan may not be owned). Every track left with no found source of
     * it asks just that resolver again the next time its row is on screen
     * ([dueRetry], visibility-scoped like any resolve), and leaves the saved
     * file, so a restart before then resolves it from scratch. The queue keeps
     * its tracks; one the plan refuses plays another source.
     */
    suspend fun clearResolver(resolverId: String, sourcesToo: Boolean): Unit = kotlinx.coroutines.withContext(Dispatchers.Default) {
        awaitLoaded()
        val snapshot = _trackSources.value
        val changed = mutableMapOf<String, List<ResolvedSource>>()
        val again = mutableSetOf<String>()
        for ((key, sources) in snapshot) {
            val cleared = com.parachord.shared.plugin.clearResolverSources(sources, resolverId, sourcesToo)
            if (cleared !== sources) changed[key] = cleared
            if (com.parachord.shared.plugin.asksResolverAgain(cleared, resolverId)) again += key
        }
        if (changed.isNotEmpty()) updateResolved(changed)
        val now = nowMs()
        synchronized(pendingRetries) {
            for (key in again) {
                val previous = pendingRetries[key]
                pendingRetries[key] = PendingRetry(
                    failed = (previous?.failed.orEmpty()) + resolverId,
                    failures = previous?.failures ?: 0,
                    // One the sweeper already retries keeps its time (the
                    // sweeper isn't visibility-scoped); the rest are due now,
                    // and only a row on screen asks them (no request).
                    retryAtMs = if (previous?.request != null) previous.retryAtMs else now,
                    request = previous?.request,
                )
            }
        }
        if (again.isNotEmpty()) persisted?.remove(again)
        Log.d(TAG, "Cleared $resolverId (sources too: $sourcesToo): ${changed.size} changed, ${again.size} to ask again")
        Unit
    }

    /**
     * A plug-in named a new source for [key] after its saved one stopped
     * playing (#980, shared `StaleStreamRecovery`): [fresh] takes the place of
     * that resolver's entry ([com.parachord.shared.resolver.withReplacedSource]),
     * the list is put back in the user's order with every entry kept
     * ([ResolverScoring.sortedByPriority]), and it's stored and saved like any
     * resolve. A track with no sources yet gets [fresh] alone, with the other
     * services a full lookup asks marked as still to ask (#566's retry, using
     * [title], [artist] and [album]), so its other sources fill in rather than
     * the track being skipped as resolved for the days the cache keeps it.
     */
    suspend fun replaceSource(key: String, fresh: ResolvedSource, title: String, artist: String, album: String?) {
        awaitLoaded()
        val existing = _trackSources.value[key]
        val current = existing.orEmpty()
        val replaced = com.parachord.shared.resolver.withReplacedSource(current, fresh)
        if (replaced === current) return
        val sorted = resolverScoring.sortedByPriority(replaced)
        if (existing != null) {
            store(key, sorted)
        } else {
            val others = servicesAskedIds.value.toSet() - fresh.resolver
            store(key, sorted, others, RetryRequest(title, artist, null, null, album))
        }
    }

    /** The resolvers to ask again for [key] now, or null when none are due. */
    private fun dueRetry(key: String): Set<String>? = synchronized(pendingRetries) {
        pendingRetries[key]?.takeIf { nowMs() >= it.retryAtMs }?.failed
    }

    /**
     * Ask the resolvers that failed for [key] again and merge what they find
     * into its [existing] sources ([ResolverRetry.merge]).
     */
    private suspend fun retryFailed(
        key: String,
        title: String,
        artist: String,
        isrc: String?,
        mbid: String?,
        existing: List<ResolvedSource>,
        resolvers: Set<String>,
        album: String? = null,
    ): List<ResolvedSource> {
        Log.d(TAG, "Asking again for '$title' by $artist: $resolvers")
        val report = whileLooking(key, resolvers.size) { resolverManager.resolveReport(
            query = "$title $artist",
            targetTitle = title,
            targetArtist = artist,
            album = album,
            onlyResolvers = resolvers,
            targetIsrc = isrc,
            targetMbid = mbid,
        ) }
        val merged = ResolverRetry.merge(existing, report)
        store(key, merged, report.failed, RetryRequest(title, artist, isrc, mbid, album))
        return merged
    }

    /**
     * [resolveTrack] for a row that just came on screen (#177, #181): it waits
     * for a priority-lane permit, so a fast scroll queues rows rather than
     * firing them all at once, at most [MAX_PRIORITY_CONCURRENCY] at a time.
     * Call it from the row's [com.parachord.android.ui.components.ResolveWhileVisible],
     * which cancels it when the row leaves the screen, as desktop's
     * `ResolutionScheduler.updateVisibility` aborts rows that scroll away.
     */
    suspend fun resolveTrackForRow(
        title: String,
        artist: String,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        soundcloudId: String? = null,
        isrc: String? = null,
        recordingMbid: String? = null,
        album: String? = null,
    ): List<ResolvedSource> {
        awaitLoaded()
        _trackSources.value[trackKey(title, artist)]?.let { cached ->
            if (dueRetry(trackKey(title, artist)) == null) return withLibrary(trackKey(title, artist), cached)
        }
        return prioritySemaphore.withPermit {
            resolveTrack(title, artist, spotifyId, appleMusicId, soundcloudId, isrc, recordingMbid, album)
        }
    }

    /**
     * One track's sources, for screens that resolve their own rows: the cached
     * ones, with any resolvers that failed asked again once due, or a fresh
     * resolve, stored with what couldn't answer (#566). Use this rather than
     * resolving and calling [putSources], which can't tell a failed resolve
     * from a complete one. The answer includes the track's library sources
     * (#872), which are never stored with the resolved ones.
     */
    suspend fun resolveTrack(
        title: String,
        artist: String,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        soundcloudId: String? = null,
        isrc: String? = null,
        recordingMbid: String? = null,
        album: String? = null,
    ): List<ResolvedSource> = withLibrary(
        trackKey(title, artist),
        resolveTrackOnly(title, artist, spotifyId, appleMusicId, soundcloudId, isrc, recordingMbid, album),
    )

    /** [sources] with the library sources for [key] laid over them. */
    private fun withLibrary(key: String, sources: List<ResolvedSource>): List<ResolvedSource> =
        com.parachord.shared.library.withLibrarySources(sources, libraryOverlay.value[key].orEmpty()).orEmpty()

    private suspend fun resolveTrackOnly(
        title: String,
        artist: String,
        spotifyId: String?,
        appleMusicId: String?,
        soundcloudId: String?,
        isrc: String?,
        recordingMbid: String?,
        album: String? = null,
    ): List<ResolvedSource> {
        awaitLoaded()
        val key = trackKey(title, artist)
        val existing = _trackSources.value[key]
        if (existing != null) {
            val due = dueRetry(key) ?: return existing
            if (!synchronized(inFlight) { inFlight.add(key) }) return existing
            return try {
                retryFailed(key, title, artist, isrc, recordingMbid, existing, due, album)
            } finally {
                synchronized(inFlight) { inFlight.remove(key) }
            }
        }
        val report = whileLooking(key, servicesAskedCount.value) {
            resolverManager.resolveWithHintsReport(
                query = "$title $artist",
                spotifyId = spotifyId,
                appleMusicId = appleMusicId,
                soundcloudId = soundcloudId,
                targetTitle = title,
                targetArtist = artist,
                album = album,
                targetIsrc = isrc,
                targetMbid = recordingMbid,
            )
        }
        if (report.sources.isNotEmpty() || report.failed.isNotEmpty()) {
            store(key, report.sources, report.failed, RetryRequest(title, artist, isrc, recordingMbid, album))
        }
        return report.sources
    }

    private data class BadgeSettings(
        val order: List<String>,
        val active: List<String>,
        val disabled: List<String>,
        val off: List<String>,
    )

    private val badgeMap = IncrementalDerivedMap<List<ResolvedSource>, List<com.parachord.shared.resolver.ResolverBadge>> { _, v, settings ->
        val s = settings as BadgeSettings
        ResolverBadges.badges(v, s.order, s.active, s.disabled, s.off)
    }

    private val durationMap = IncrementalDerivedMap<List<ResolvedSource>, Long> { _, v, order ->
        @Suppress("UNCHECKED_CAST")
        com.parachord.shared.ui.TrackRowRules.durationMs(null, v, order as List<String>)
    }

    /**
     * The badges each track row shows (shared [ResolverBadges], #592, as
     * desktop draws them): playable sources only, from resolvers the user has
     * on, one per resolver, in the user's order. The leftmost is the one that
     * plays.
     */
    private val trackBadges: StateFlow<Map<String, List<com.parachord.shared.resolver.ResolverBadge>>> =
        combine(
            trackSources,
            settingsStore.getResolverOrderFlow(),
            settingsStore.getActiveResolversFlow(),
            settingsStore.getDisabledPluginsFlow(),
            notPlaying,
        ) { sources, resolverOrder, active, disabled, off ->
            // Only the entries a store changed are recomputed; a settings change recomputes all.
            badgeMap.derive(sources, BadgeSettings(resolverOrder, active, disabled.toList(), off))
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** The services a full lookup asks (shared [com.parachord.shared.ui.TrackRowRules.servicesAskedIds]). */
    private val servicesAskedIds: StateFlow<List<String>> =
        combine(
            settingsStore.getResolverOrderFlow(),
            settingsStore.getActiveResolversFlow(),
            settingsStore.getDisabledPluginsFlow(),
            notPlaying,
        ) { order, active, disabled, off ->
            com.parachord.shared.ui.TrackRowRules.servicesAskedIds(order, active, disabled.toList(), off)
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** How many services a full lookup asks (shared [com.parachord.shared.ui.TrackRowRules.servicesAsked]). */
    private val servicesAskedCount: StateFlow<Int> =
        servicesAskedIds.map { it.size }.stateIn(scope, SharingStarted.Eagerly, 0)

    /** Resolver badge names per track key ("title|artist"), leftmost first ([trackBadges]). */
    val trackResolvers: StateFlow<Map<String, List<String>>> =
        trackBadges.map { badges -> badges.mapValues { (_, v) -> v.map { it.resolver } } }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Each badge's confidence per track key, for dimming
     * ([ResolverBadges.DIM_AT_OR_BELOW]): the best source of that resolver.
     */
    val trackResolverConfidences: StateFlow<Map<String, Map<String, Float>>> =
        trackBadges.map { badges ->
            badges.mapValues { (_, v) -> v.associate { it.resolver to it.confidence.toFloat() } }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * The length a resolved source knows, per track key, in ms (#760): the
     * shared `TrackRowRules.durationMs` with no length of the track's own, so a
     * row whose track came without one (an imported link, a Last.fm or
     * ListenBrainz track) shows its source's length. A row asks
     * `TrackRowRules.pickDurationMs(track.duration, this[key])`.
     */
    val trackSourceDurations: StateFlow<Map<String, Long>> =
        combine(trackSources, settingsStore.getResolverOrderFlow()) { sources, order ->
            durationMap.derive(sources, order)
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Best resolved album-art URL per track key ("title|artist") — the
     * highest-priority above-floor source that actually carries artwork. Lets
     * ephemeral, art-less track lists (artist Top Tracks, the play queue, AI
     * recs, etc.) show real album art once they resolve, even when the metadata
     * source had none (#188 / #190). The resolver that plays is the one whose
     * art we show, so it always matches.
     */
    val trackArtwork: StateFlow<Map<String, String>> =
        combine(
            _trackSources,
            settingsStore.getResolverOrderFlow(),
        ) { sources, resolverOrder ->
            sources.mapNotNull { (key, v) ->
                val aboveThreshold = v.filter {
                    (it.confidence ?: 0.0) >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD
                }
                val ordered = if (resolverOrder.isEmpty()) {
                    aboveThreshold
                } else {
                    aboveThreshold.sortedBy { s ->
                        val idx = resolverOrder.indexOf(s.resolver)
                        if (idx == -1) resolverOrder.size else idx
                    }
                }
                val art = ordered.firstNotNullOfOrNull { it.artworkUrl?.takeIf { u -> u.isNotBlank() } }
                if (art != null) key to art else null
            }.toMap()
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Track keys currently being resolved (prevents duplicate in-flight requests). */
    private val inFlight = mutableSetOf<String>()

    /**
     * Observable view of [inFlight] — track keys with a resolution in progress.
     * Drives the row art skeleton (e.g. after a metadata edit, the new title/artist
     * key shows a shimmer until its resolve lands and art backfills onto the row).
     */
    private val _inFlightKeys = MutableStateFlow<Set<String>>(emptySet())
    val inFlightKeys: StateFlow<Set<String>> = _inFlightKeys.asStateFlow()
    private fun publishInFlight() {
        _inFlightKeys.value = synchronized(inFlight) { inFlight.toSet() }
    }

    // ── "Looking": services still being asked, per track key (#922) ──
    // Desktop's `lookingSources` (parachord#1704): how many services a row's
    // lookups are still asking, so a row that already shows a match can say
    // more may come (TrackRowRules.lookingSquares). A map of its own, never
    // stored with the sources, so it can't be saved into a track.

    private val looking = HashMap<String, Int>()
    private var lookingPublish: Job? = null
    private val _lookingSources = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Services still being asked per track key ("title|artist"), published at most every 100 ms. */
    val lookingSources: StateFlow<Map<String, Int>> = _lookingSources.asStateFlow()

    private fun markLooking(key: String, delta: Int) {
        synchronized(looking) {
            val n = (looking[key] ?: 0) + delta
            if (n <= 0) looking.remove(key) else looking[key] = n
            if (lookingPublish?.isActive == true) return
            // Batched, as desktop's 100 ms: a list scrolling past hundreds of
            // rows mustn't redraw for each one.
            lookingPublish = scope.launch {
                kotlinx.coroutines.delay(100)
                _lookingSources.value = synchronized(looking) {
                    lookingPublish = null
                    looking.toMap()
                }
            }
        }
    }

    /**
     * Runs [work] with [key] marked as asking [count] services, cleared in a
     * `finally`, so a failure or a cancelled row never leaves it looking.
     * Desktop's `whileLooking`.
     */
    private suspend fun <T> whileLooking(key: String, count: Int, work: suspend () -> T): T {
        if (count <= 0) return work()
        markLooking(key, count)
        try {
            return work()
        } finally {
            markLooking(key, -count)
        }
    }

    /**
     * Submit tracks for background resolution with concurrent workers.
     *
     * Matches the desktop's context-priority pattern:
     * - Queue tracks (priority 1) should be submitted separately
     * - Page tracks (priority 4) are the normal case
     * - Already-resolved tracks are skipped (cross-context dedup)
     *
     * @param tracks TrackEntities to resolve
     * @param backfillDb If true, persist newly-discovered resolver IDs back to the DB
     */
    /**
     * Submit tracks for resolution.
     *
     * Defaults to [priority] = true: the overwhelming majority of
     * callers are ViewModels resolving the track list the user is
     * currently looking at — desktop matches this pattern with its
     * "page priority 4 > queue priority 1" ordering. The few callers
     * that pre-resolve tracks the user can't see yet (e.g.
     * [com.parachord.android.playback.PlaybackController] warming up
     * upcoming queue items, sync sweeps) opt into the lower-priority
     * lane by explicitly passing `priority = false`.
     */
    fun resolveInBackground(
        tracks: List<TrackEntity>,
        backfillDb: Boolean = true,
        priority: Boolean = true,
    ): Job = scope.launch {
        // Fire MBID mapper lookups in parallel with resolver resolution
        enrichTracksWithMbids(tracks)
        // Tracks resolved in an earlier session are skipped below.
        awaitLoaded()

        // Pick the lane based on whether the caller marks this batch as
        // user-visible. Priority lane gets dedicated permits so a 200-
        // track library sweep can't push a freshly-opened playlist to
        // the back of the queue.
        val sem = if (priority) prioritySemaphore else backgroundSemaphore

        for (track in tracks) {
            val key = trackKey(track.title, track.artist)
            // Already resolved (cross-context dedup), unless resolvers that
            // couldn't answer are due to be asked again (#566).
            val existing = _trackSources.value[key]
            val retry = if (existing != null) dueRetry(key) ?: continue else null
            // Skip if already in-flight from another context
            val shouldResolve = synchronized(inFlight) { inFlight.add(key) }
            if (!shouldResolve) continue
            publishInFlight()

            // Launch concurrent resolution (bounded by chosen semaphore)
            launch {
                try {
                    sem.withPermit {
                        val sources = if (existing != null && retry != null) {
                            retryFailed(
                                key, track.title, track.artist, track.isrc,
                                track.recordingMbid, existing, retry, track.album,
                            )
                        } else {
                            val report = whileLooking(key, servicesAskedCount.value) {
                                resolverManager.resolveWithHintsReport(
                                    query = "${track.title} ${track.artist}",
                                    spotifyId = track.spotifyId,
                                    appleMusicId = track.appleMusicId,
                                    soundcloudId = track.soundcloudId,
                                    targetTitle = track.title,
                                    targetArtist = track.artist,
                                    // The album breaks a tie between recordings that share
                                    // artist and title (#719); the identity decides first (#402).
                                    album = track.album,
                                    targetIsrc = track.isrc,
                                    targetMbid = track.recordingMbid,
                                )
                            }
                            if (report.sources.isNotEmpty() || report.failed.isNotEmpty()) {
                                store(
                                    key, report.sources, report.failed,
                                    RetryRequest(track.title, track.artist, track.isrc, track.recordingMbid, track.album),
                                )
                            }
                            report.sources
                        }
                        if (sources.isNotEmpty() && backfillDb) {
                            backfillResolverIds(track, sources)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to resolve '${track.title}': ${e.message}")
                } finally {
                    synchronized(inFlight) { inFlight.remove(key) }
                    publishInFlight()
                }
            }
        }
    }

    /**
     * Submit playlist tracks (PlaylistTrackEntity doesn't extend TrackEntity,
     * so we accept the raw fields).
     */
    /**
     * Same as [resolveInBackground] but accepts the lighter
     * [PlaylistTrackInfo] (no full TrackEntity row available for
     * playlist track rows). Defaults to [priority] = true for the
     * same reason — playlist detail screens always want their tracks
     * resolved fast, ahead of background sweeps.
     */
    fun resolvePlaylistTracksInBackground(
        tracks: List<PlaylistTrackInfo>,
        priority: Boolean = true,
    ): Job = scope.launch {
        awaitLoaded()
        val sem = if (priority) prioritySemaphore else backgroundSemaphore
        for (track in tracks) {
            val key = trackKey(track.title, track.artist)
            // As in resolveInBackground: skip resolved tracks unless failed
            // resolvers are due to be asked again (#566).
            val existing = _trackSources.value[key]
            val retry = if (existing != null) dueRetry(key) ?: continue else null
            val shouldResolve = synchronized(inFlight) { inFlight.add(key) }
            if (!shouldResolve) continue
            publishInFlight()

            launch {
                try {
                    sem.withPermit {
                        val sources = if (existing != null && retry != null) {
                            retryFailed(
                                key, track.title, track.artist, track.isrc,
                                track.recordingMbid, existing, retry, track.album,
                            )
                        } else {
                            val report = whileLooking(key, servicesAskedCount.value) {
                                resolverManager.resolveWithHintsReport(
                                    query = "${track.title} ${track.artist}",
                                    spotifyId = track.spotifyId,
                                    appleMusicId = track.appleMusicId,
                                    soundcloudId = track.soundcloudId,
                                    targetTitle = track.title,
                                    targetArtist = track.artist,
                                    // The album breaks a tie between recordings that share
                                    // artist and title (#719); the identity decides first (#402).
                                    album = track.album,
                                    targetIsrc = track.isrc,
                                    targetMbid = track.recordingMbid,
                                )
                            }
                            if (report.sources.isNotEmpty() || report.failed.isNotEmpty()) {
                                store(
                                    key, report.sources, report.failed,
                                    RetryRequest(track.title, track.artist, track.isrc, track.recordingMbid, track.album),
                                )
                            }
                            report.sources
                        }
                        if (sources.isNotEmpty()) {
                            backfillPlaylistTrackResolverIds(track, sources)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to resolve '${track.title}': ${e.message}")
                } finally {
                    synchronized(inFlight) { inFlight.remove(key) }
                    publishInFlight()
                }
            }
        }
    }

    /**
     * Persist resolver IDs from the in-memory cache back onto the
     * `playlist_tracks` row so a fresh app start (or process kill) doesn't
     * have to wait for the resolver pipeline to repopulate the badges. The
     * SQL uses COALESCE so source-provided IDs (e.g. Spotify's canonical
     * sync ID) are never overwritten — only currently-NULL slots are filled.
     *
     * No-ops if [PlaylistTrackInfo.playlistId] / [PlaylistTrackInfo.position]
     * weren't supplied (ephemeral playlists like ListenBrainz weekly that
     * don't have a stable row in the DB).
     */
    private suspend fun backfillPlaylistTrackResolverIds(
        track: PlaylistTrackInfo,
        sources: List<ResolvedSource>,
    ) {
        val playlistId = track.playlistId ?: return
        val position = track.position ?: return
        // Wrong-song results (0.50 confidence) must not pollute the row;
        // mirror the threshold filter from the TrackEntity backfill path.
        val valid = sources.filter {
            (it.confidence ?: 0.0) >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD
        }
        val spotifyId = valid.firstOrNull { it.resolver == "spotify" }?.spotifyId
        val spotifyUri = valid.firstOrNull { it.resolver == "spotify" }?.spotifyUri
        val appleMusicId = valid.firstOrNull { it.resolver == "applemusic" }?.appleMusicId
        val soundcloudId = valid.firstOrNull { it.resolver == "soundcloud" }?.soundcloudId
        if (spotifyId != null || spotifyUri != null || appleMusicId != null || soundcloudId != null) {
            try {
                playlistTrackDao.backfillResolverIds(
                    playlistId = playlistId,
                    position = position,
                    title = track.title,
                    artist = track.artist,
                    spotifyId = spotifyId,
                    spotifyUri = spotifyUri,
                    appleMusicId = appleMusicId,
                    soundcloudId = soundcloudId,
                    recordingMbid = null,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to backfill playlist_track resolver IDs for '${track.title}': ${e.message}")
            }
        }

        // Persist artwork from the highest-priority resolver that surfaced
        // one — respecting the user's configured resolver order via
        // [ResolverScoring.selectBest], NOT a hardcoded provider order.
        // Hosted-XSPF tracks come in with `trackArtworkUrl = null` (XSPF
        // has no per-track image data), so the resolver pipeline's first
        // successful result populates the row. `enrichPlaylistArt` Pass 1/2
        // then has nothing to do for these — the resolver already gave us
        // what we needed without an extra MB → Last.fm → Spotify metadata
        // cascade per track.
        val artworkSources = valid.filter { it.artworkUrl != null }
        val bestArtworkSource = if (artworkSources.isNotEmpty()) {
            resolverScoring.selectBest(artworkSources)
        } else null
        val artwork = bestArtworkSource?.artworkUrl
        if (artwork != null) {
            try {
                playlistTrackDao.updateTrackArtwork(playlistId, position, track.title, track.artist, artwork)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to backfill playlist_track artwork for '${track.title}': ${e.message}")
            }
        }
    }

    /**
     * Store pre-resolved sources into the shared cache (e.g. from ViewModel-local
     * resolution).
     *
     * @param failed the resolvers that couldn't answer, when the caller knows
     *   (a [ResolverManager.resolveReport]); null keeps any retry already
     *   pending for the track. Prefer [resolveTrack] for a screen's own rows.
     */
    fun putSources(
        title: String,
        artist: String,
        sources: List<ResolvedSource>,
        failed: Set<String>? = null,
        /**
         * What a retry of the resolvers that failed needs to pick among their
         * results exactly as this resolve did: the album's tie-break (#719) and
         * the recording identity (#402).
         */
        album: String? = null,
        isrc: String? = null,
        mbid: String? = null,
    ) {
        if (sources.isEmpty()) return
        store(trackKey(title, artist), sources, failed, RetryRequest(title, artist, isrc, mbid, album))
    }

    /** Get cached resolvers for a track, or null if not yet resolved. */
    fun getResolvers(title: String, artist: String): List<String>? {
        val key = trackKey(title, artist)
        return trackResolvers.value[key]
    }

    /** The resolved sources only (no library ones, #872), or null if not yet resolved. */
    fun getResolvedSources(title: String, artist: String): List<ResolvedSource>? =
        _trackSources.value[trackKey(title, artist)]?.ifEmpty { null }

    /** The plug-ins' library sources for a track (#872), empty when it has none. */
    fun getLibrarySources(title: String, artist: String): List<ResolvedSource> =
        libraryOverlay.value[trackKey(title, artist)].orEmpty()

    /** Get cached sources for a track, or null if not yet resolved. */
    fun getSources(title: String, artist: String): List<ResolvedSource>? {
        val key = trackKey(title, artist)
        val library = libraryOverlay.value[key].orEmpty()
        return com.parachord.shared.library.withLibrarySources(_trackSources.value[key]?.ifEmpty { null }, library)
    }

    /** Fire MBID mapper lookups for tracks that don't yet have MBIDs. */
    private fun enrichTracksWithMbids(tracks: List<TrackEntity>) {
        val needsEnrichment = tracks.filter { it.recordingMbid == null }
        if (needsEnrichment.isEmpty()) return
        mbidEnrichment.enrichBatchInBackground(
            needsEnrichment.map {
                com.parachord.android.data.metadata.TrackEnrichmentRequest(it.id, it.artist, it.title)
            }
        )
    }

    /** Persist any newly-discovered resolver IDs back to the database. */
    private suspend fun backfillResolverIds(track: TrackEntity, sources: List<ResolvedSource>) {
        // Only backfill IDs from sources above the confidence threshold.
        // Wrong-song results (0.50 confidence) must not pollute the DB,
        // otherwise a row's known matches (KnownIds) would show icons for wrong matches.
        val validSources = sources.filter {
            (it.confidence ?: 0.0) >= ResolverScoring.MIN_CONFIDENCE_THRESHOLD
        }
        val spotifyId = validSources.firstOrNull { it.resolver == "spotify" }?.spotifyId
        val spotifyUri = validSources.firstOrNull { it.resolver == "spotify" }?.spotifyUri
        val appleMusicId = validSources.firstOrNull { it.resolver == "applemusic" }?.appleMusicId
        val soundcloudId = validSources.firstOrNull { it.resolver == "soundcloud" }?.soundcloudId

        // Pick the artwork URL from the highest-priority resolver source that
        // surfaced one — same selection logic as the playlist-track backfill.
        // [ResolverScoring.selectBest] honors the user's configured resolver
        // priority order rather than hardcoding Spotify/AM. Library tracks
        // (e.g. local-only files surfaced through Last.fm/MB metadata) get
        // the same benefit as playlist tracks: the resolver pipeline's first
        // successful artwork hit lands on `tracks.artworkUrl` so Coil has
        // something to render without forcing the metadata cascade to fire
        // every time the row is shown.
        val artworkSources = validSources.filter { it.artworkUrl != null }
        val bestArtworkSource = if (artworkSources.isNotEmpty()) {
            resolverScoring.selectBest(artworkSources)
        } else null
        val artworkUrl = bestArtworkSource?.artworkUrl

        // Only call DB if there's something new to fill in. The COALESCE
        // queries on the DB side are no-ops when the column is already set,
        // but skipping the call entirely saves a transaction.
        val needsIdBackfill = (spotifyId != null && track.spotifyId.isNullOrBlank()) ||
            (spotifyUri != null && track.spotifyUri.isNullOrBlank()) ||
            (appleMusicId != null && track.appleMusicId.isNullOrBlank()) ||
            (soundcloudId != null && track.soundcloudId.isNullOrBlank())
        val needsArtworkBackfill = artworkUrl != null && track.artworkUrl.isNullOrBlank()
        if (needsIdBackfill || needsArtworkBackfill) {
            try {
                libraryRepository.backfillTrackResolverIds(
                    trackId = track.id,
                    spotifyId = spotifyId,
                    spotifyUri = spotifyUri,
                    appleMusicId = appleMusicId,
                    soundcloudId = soundcloudId,
                    artworkUrl = artworkUrl,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to backfill resolver IDs for '${track.title}': ${e.message}")
            }
        }
    }
}

/**
 * Lightweight data holder for playlist track resolution (avoids coupling to
 * entity). [playlistId] + [position] identify the row so freshly-discovered
 * resolver IDs can be backfilled — leave them null on call sites where you
 * don't want the backfill (e.g. ephemeral / weekly playlists).
 */
data class PlaylistTrackInfo(
    val title: String,
    val artist: String,
    val spotifyId: String? = null,
    val appleMusicId: String? = null,
    val soundcloudId: String? = null,
    val playlistId: String? = null,
    val position: Int? = null,
    /** Recording identity for the identity tier of scoreConfidence (#402). */
    val isrc: String? = null,
    val recordingMbid: String? = null,
    /** The album asked for: it breaks a tie between recordings that share artist and title (#719). */
    val album: String? = null,
)

/** A playlist row as the resolver cache takes it. */
fun com.parachord.shared.model.PlaylistTrack.toTrackInfo() = PlaylistTrackInfo(
    title = trackTitle,
    artist = trackArtist,
    spotifyId = trackSpotifyId,
    appleMusicId = trackAppleMusicId,
    soundcloudId = trackSoundcloudId,
    isrc = trackIsrc,
    recordingMbid = trackRecordingMbid,
    album = trackAlbum,
    playlistId = playlistId,
    position = position,
)

/** Canonical key format for track resolver lookups. */
fun trackKey(title: String, artist: String): String =
    com.parachord.shared.library.libraryTrackKey(title, artist)
