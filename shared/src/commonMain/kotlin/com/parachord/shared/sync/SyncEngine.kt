package com.parachord.shared.sync

import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistBaselineDao
import com.parachord.shared.db.dao.SyncPlaylistNwayDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.db.dao.SyncSourceDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.db.dao.TrackProviderIdCacheDao
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.SyncSource
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

class SyncEngine constructor(
    private val db: ParachordDb,
    private val driver: app.cash.sqldelight.db.SqlDriver,
    private val trackDao: TrackDao,
    private val albumDao: AlbumDao,
    private val artistDao: ArtistDao,
    private val playlistDao: PlaylistDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val syncSourceDao: SyncSourceDao,
    private val syncPlaylistLinkDao: SyncPlaylistLinkDao,
    private val syncPlaylistSourceDao: SyncPlaylistSourceDao,
    // N-way multimaster state (Phase 1 tables). Written by the Phase 2 migration
    // bootstrap; not yet read by live reconciliation. Isolated from the
    // canonical-source link/source DAOs above.
    private val syncPlaylistBaselineDao: SyncPlaylistBaselineDao,
    private val syncPlaylistNwayDao: SyncPlaylistNwayDao,
    // Negative cache for incremental provider-id hydration (incremental-
    // materialization). Threaded into a per-CYCLE [HydrationCoordinator] inside
    // [runNwayPropagation] so an un-findable ADD isn't re-searched every cycle.
    private val trackProviderIdCacheDao: TrackProviderIdCacheDao,
    private val settingsStore: SyncSettingsProvider,
    /**
     * Multi-provider sync surface (Phase 2). Today only Spotify is
     * registered; Phase 4 will add Apple Music. Method bodies still
     * pull `spotifyProvider` out of the list — the iteration over
     * every enabled provider is Phase 3 work. The `first { it.id == "spotify" }
     * + cast` indirection goes away when those bodies are generalized.
     */
    private val providers: List<com.parachord.shared.sync.SyncProvider>,
    private val tombstones: TrackTombstoneService,
) {

    private val spotifyProvider: SpotifySyncProvider
        get() = providers.first { it.id == SpotifySyncProvider.PROVIDER_ID } as SpotifySyncProvider

    /**
     * Runs the send after a save (#1036), so the heart doesn't wait on the
     * network. Its own handler: an uncaught exception in a handler-less scope
     * aborts the iOS process.
     */
    private val saveScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Sending a saved song failed", e) },
    )

    /**
     * Per-sync cap on track-id hydration searches ([hydrateMissingTrackIds]),
     * shared across all providers + playlists in ONE sync (#300). Bounds the
     * MusicBrainz / catalog-search load so a mass re-hydration (e.g. healing many
     * empty ListenBrainz mirrors at once) can't burst thousands of lookups and
     * self-throttle (observed: 2,359 MB 429s in a single sync). Tracks beyond the
     * budget stay un-hydrated and retry next sync — misses are not cached, so the
     * mirrors fill gradually instead of flooding.
     *
     * A settable property, NOT a constructor param: Koin's `singleOf(::SyncEngine)`
     * resolves every ctor param by type and does NOT honor Kotlin defaults, so an
     * unbound `Int` param crashed app startup (#305 regression). Tests override it
     * directly after construction.
     */
    var hydrationBudgetPerSync: Int = HYDRATION_BUDGET_PER_SYNC

    /**
     * A plug-in's manifest name by its id, for the marker on a copy of a
     * playlist imported from that plug-in's link ([PlaylistCopies.pluginCopySource],
     * #884 / desktop parachord#1712). Set at app start from the plug-in registry
     * (a property, not a constructor parameter: Android binds this class with
     * `singleOf`). Unset, the marker names the plug-in by its id capitalised.
     */
    var pluginNameOf: suspend (String) -> String? = { null }

    /**
     * Whether #884 step 3 ([reconcileCopies]) runs: on. Tests switch it off to
     * see a pull without it.
     */
    var copyReconcileEnabled: Boolean = true

    /** Remaining hydration-search budget for the in-flight sync; reset at the top
     *  of [syncPlaylists]. Guarded by [hydrationBudgetMutex] — the searches run in
     *  parallel, so the take-and-decrement must be atomic. */
    private val hydrationBudgetMutex = Mutex()
    private var hydrationBudgetRemaining = 0

    /** `"<playlistId>|<providerId>"` of every push held this sync because tracks
     *  aren't matched yet (#807). Reset with the budget. The push loop doesn't try
     *  a held pair again in the same sync, and [clearLocallyModifiedFlags] keeps a
     *  held playlist flagged, so the next sync pushes it. */
    private val heldPushes = HashSet<String>()
    companion object {
        private const val TAG = "SyncEngine"
        /** Benign skip result when a sync is already running (tryLock held). Not a failure. */
        const val SYNC_IN_PROGRESS = "Sync already in progress"
        private const val MASS_REMOVAL_THRESHOLD_PERCENT = 0.25
        private const val MASS_REMOVAL_THRESHOLD_COUNT = 50

        /**
         * Watchdog ceiling for a single [syncAll] body. If the sync coroutine
         * ever hangs (observed on-device: a MusicBrainz 503 tight-retry loop),
         * the `finally` that releases [syncMutex] + clears [_syncing] never
         * runs and the app reports "already running" forever — no manual sync
         * can ever start again. 10 min is a safety ceiling: a healthy sync
         * finishes well under it, and on timeout the sync RESUMES idempotently
         * next cycle, so a too-aggressive cancel doesn't lose progress.
         *
         * Plain `var` (not `const`) so tests in the `:app` module can shrink it
         * to drive the timeout path deterministically (an `internal` var would
         * be invisible across the module boundary).
         */
        var SYNC_WATCHDOG_TIMEOUT_MS = 10 * 60 * 1000L

        /** Dead-mirror reconcile (workstream B): if more than this many mirrors
         *  look absent from one provider fetch, treat it as a partial/failed
         *  fetch and skip the reconcile rather than probe-storm / mass-act. */
        private const val DEAD_MIRROR_MASS_FLOOR = 30

        /** `sync_playlist_link.syncedAt` of a copy that was made but never got its
         *  tracks: the push loop fills it, and it's never imported. */
        private const val NEVER_SENT = 0L

        /** Consecutive failed ListenBrainz pushes that stop a run's LB push (#291). */
        internal const val LB_PUSH_BREAKER_FAILURES = 3

        /** Desktop's wording (parachord#942). */
        const val LB_PUSH_BREAKER_NOTICE =
            "ListenBrainz rate-limited or unreachable; will resume next sync cycle"

        /** missingStreak gate (parachord/parachord#911): a materialized track's
         *  absence escalates to a real deletion only after this many CONSECUTIVE
         *  complete-fetch omissions — a single transient omission stays protected. */
        private const val MISSING_STREAK_THRESHOLD = 2

        /** Change token stored for a provider while the reconcile HOLDS keys on it
         *  (an omission whose streak is building). It never equals a real snapshot,
         *  and change-detection treats it as changed, so the provider is fetched
         *  again next cycle even when its trackCount happens to match the baseline. */
        private const val NWAY_HELD_TOKEN = "nway-held"

        /** Sentinel for the cross-provider local-row dedup migration
         *  ([migrateMergeCrossProviderDuplicates]), stored in the sync data
         *  version (3 = the v2→v3 track re-fetch). Idempotent: runs once per
         *  install. Version 4 was a one-time Spotify duplicate cleanup that
         *  unfollowed same-named remote playlists by name alone; it was removed
         *  (#684) because it unfollowed originals that desktop still linked to.
         *  Nothing reads 4 any more. Mobile never deletes or unfollows a remote
         *  playlist on its own judgment, only when the user picks the services
         *  ([onPlaylistRemoved], [deletePlaylistOnProvider]). */
        private const val MIGRATION_DEDUP_LOCAL_V1 = 5

        /**
         * Maximum concurrent catalog-search requests during track-id
         * hydration ([hydrateMissingTrackIds]). Apple's iTunes Search
         * starts returning HTTP 429 around 10+ parallel requests; Spotify's
         * catalog search has per-token quotas. 4 keeps us well below either
         * threshold while still hydrating a 100-track playlist in ~30s.
         */
        private const val HYDRATE_MAX_CONCURRENCY = 4

        /** Per-sync hydration-search budget (#300) — see [hydrationBudgetPerSync].
         *  ~2,359 lookups in one heal sync flooded MusicBrainz; cap it so the fill
         *  spreads across syncs instead of bursting. */
        private const val HYDRATION_BUDGET_PER_SYNC = 250
        /** The most playlists one provider's pass moves to a new source in a sync (#884). */
        private const val TAKEOVERS_PER_SYNC = 10

        /**
         * Backfill `sync_playlist_source` from playlist rows whose id prefix
         * identifies a provider pull source. Currently handles the `spotify-`
         * prefix — the convention used by [SpotifySyncProvider.fetchPlaylists]
         * when importing remote playlists into local rows. Idempotent; safe to
         * call on every sync.
         *
         * Mirrors [migrateLinksFromPlaylists] but writes the `syncedFrom`
         * single-source table instead of the per-provider `syncedTo` link map.
         * Where `sync_playlist_link` answers "which remote(s) do we push this
         * local playlist to?", `sync_playlist_source` answers "which remote did
         * this local playlist originally come from?".
         *
         * Defensive: a `spotify-` playlist with a null `spotifyId` column (mid-
         * migration legacy data) is skipped rather than writing a source row
         * with an empty externalId. `local-*` and `hosted-xspf-*` rows are
         * ignored entirely — they may have a `spotifyId` for push, but that's
         * a push target, not a pull source.
         */
        // static for test isolation — avoids constructing SyncEngine with unrelated deps
        suspend fun migrateSourceFromPlaylists(
            db: ParachordDb,
            sourceDao: SyncPlaylistSourceDao,
        ) {
            val providerId = SpotifySyncProvider.PROVIDER_ID
            val now = currentTimeMillis()
            var added = 0
            for (playlist in db.playlistQueries.getAll().executeAsList()) {
                if (impliedPlaylistProvider(playlist.id) != providerId) continue
                val spotifyId = playlist.spotifyId ?: continue
                val existing = sourceDao.selectForLocal(playlist.id)
                if (existing != null
                    && existing.providerId == providerId
                    && existing.externalId == spotifyId
                    && existing.snapshotId == playlist.snapshotId // both-null snapshotId is a legitimate match (Kotlin == → null-safe equals)
                ) continue
                sourceDao.upsert(
                    localPlaylistId = playlist.id,
                    providerId = providerId,
                    externalId = spotifyId,
                    snapshotId = playlist.snapshotId,
                    ownerId = null, // playlist row has ownerName but no ownerId; source ownerId populated at pull time
                    syncedAt = if (playlist.lastModified > 0) playlist.lastModified else now,
                )
                added++
            }
            if (added > 0) {
                Log.d(TAG, "Backfilled $added playlist source(s) into sync_playlist_source")
            }
        }

        /**
         * Heal playlists whose `sync_playlist_source.providerId` doesn't match the
         * provider implied by the playlist's `id` prefix. Mirrors desktop's
         * `healImportedSyncedFromMismatch` (runs in `main.js` alongside
         * `migrateSyncLinksFromPlaylists`).
         *
         * Cross-platform invariant: when one client has a sync bug that flips a
         * Spotify-imported playlist's `syncedFrom.resolver` to `applemusic` (or
         * `undefined`), the OTHER client's launch must silently restore it. Without
         * this on Android, an Android regression corrupts a fleet and only desktop
         * heals.
         *
         * Idempotent. Runs every launch. No-op on healthy data (no log unless N > 0).
         *
         * For each playlist row whose `id` starts with `spotify-`, `applemusic-`,
         * or `listenbrainz-`:
         *   1. Derive `impliedProvider` from the prefix and `externalIdFromPrefix`
         *      from the substring after it.
         *   2. Read the current `sync_playlist_source` row.
         *   3. If existing row matches `impliedProvider`, skip (healthy).
         *   4. Otherwise:
         *      a. If the existing row points at a different provider, demote it
         *         into `sync_playlist_link` (only if no link already exists for
         *         that provider — never overwrite, an existing link may carry a
         *         more-recent snapshot).
         *      b. Restore `sync_playlist_source` with the implied provider +
         *         externalId from the prefix. `snapshotId = null` so the next sync
         *         from that provider repopulates it.
         *      c. Clear `playlist.locallyModified` — the row's state on the
         *         implied provider is now considered canonical.
         *
         * Slot in `syncAll()` between `migrateSourceFromPlaylists` and
         * `migrateMergeCrossProviderDuplicates`: the source backfill must run
         * first (it may CREATE source rows from `spotifyId` for installs that
         * pre-date the source table); the heal then validates / corrects those
         * rows.
         */
        // static for test isolation — avoids constructing SyncEngine with unrelated deps
        suspend fun healImportedSyncedFromMismatch(
            playlistDao: PlaylistDao,
            syncPlaylistSourceDao: SyncPlaylistSourceDao,
            syncPlaylistLinkDao: SyncPlaylistLinkDao,
        ) {
            var healed = 0
            for (playlist in playlistDao.getAllSync()) {
                // Null for local, hosted and link-imported (`spotify-import-…`) rows,
                // which have no pull source.
                val impliedProvider = impliedPlaylistProvider(playlist.id) ?: continue
                val externalIdFromPrefix = impliedPlaylistExternalId(playlist.id) ?: continue

                val existing = syncPlaylistSourceDao.selectForLocal(playlist.id)
                if (existing != null && existing.providerId == impliedProvider) {
                    // Healthy — providerId matches the prefix.
                    continue
                }

                // Demote: if a source points at the wrong provider, preserve its
                // external mapping as a link (push target) — but only if no link
                // already exists. An existing link may carry a more-recent
                // snapshot we shouldn't clobber.
                if (existing != null && existing.providerId != impliedProvider) {
                    val existingLink = syncPlaylistLinkDao.selectForLink(
                        playlist.id, existing.providerId,
                    )
                    if (existingLink == null) {
                        syncPlaylistLinkDao.upsertWithSnapshot(
                            localPlaylistId = playlist.id,
                            providerId = existing.providerId,
                            externalId = existing.externalId,
                            snapshotId = existing.snapshotId,
                            syncedAt = existing.syncedAt,
                        )
                    }
                }

                // Restore the correct syncedFrom. snapshotId = null so the next
                // sync from impliedProvider repopulates it. ownerId = null —
                // playlist row doesn't persist ownerId separately on Android.
                syncPlaylistSourceDao.upsert(
                    localPlaylistId = playlist.id,
                    providerId = impliedProvider,
                    externalId = externalIdFromPrefix,
                    snapshotId = null,
                    ownerId = null,
                    syncedAt = currentTimeMillis(),
                )

                // Clear locallyModified — the row's state on the implied
                // provider is now considered canonical. Android's Playlist
                // model has no `hasUpdates` field; only locallyModified.
                if (playlist.locallyModified) {
                    playlistDao.update(playlist.copy(locallyModified = false))
                }

                healed++
            }
            if (healed > 0) {
                Log.d(TAG, "Healed $healed imported-playlist syncedFrom mismatches")
            }
        }

        /**
         * Remove the pull sources [healImportedSyncedFromMismatch] used to write for
         * playlists imported from a link: it read `spotify-import-<uuid>` as a
         * Spotify playlist with remote id `import-<uuid>`. Such a source showed a
         * phantom mirror chip and became the authoritative copy in the N-way
         * reconcile. Idempotent and cheap (one query); nothing writes these rows
         * any more, so after the first run it finds nothing.
         */
        // static for test isolation — avoids constructing SyncEngine with unrelated deps
        suspend fun removeLinkImportPullSources(sourceDao: SyncPlaylistSourceDao) {
            val bogus = sourceDao.selectAll().filter {
                isLinkImportedPlaylistId(it.localPlaylistId) && it.externalId.startsWith("import-")
            }
            bogus.forEach { sourceDao.deleteForLocal(it.localPlaylistId) }
            if (bogus.isNotEmpty()) {
                Log.d(TAG, "Removed ${bogus.size} bogus pull source(s) from link-imported playlists")
            }
        }
    }

    private val syncMutex = Mutex()

    /** Notices for the current [syncAll] run; guarded by [syncMutex]. */
    private val runNotices = mutableListOf<String>()

    // True while a syncAll is running (any trigger: manual, the in-app timer,
    // WorkManager). UIs observe this to show a "Syncing…" state regardless of
    // who started it, and to treat a tryLock skip as benign, not a failure.
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing

    // Coarse current-phase signal (tracks/albums/artists/playlists/complete) so
    // the UI can show "Syncing… (playlists)" and we can SEE which phase hangs.
    // Null when idle.
    private val _syncPhase = MutableStateFlow<String?>(null)
    val syncPhase: StateFlow<String?> = _syncPhase

    // Rich staged progress (phase + current/total + provider-named message) for
    // ANY sync trigger, so a UI can show "Syncing Apple Music albums… (N/M)". The
    // Android VM captures progress via its own onProgress callback; this
    // engine-level flow makes the same data available to iOS (and any other
    // observer) regardless of who started the sync. Null when idle.
    private val _syncProgress = MutableStateFlow<SyncProgress?>(null)
    val syncProgress: StateFlow<SyncProgress?> = _syncProgress

    /** True when an Apple Music LIBRARY call 401s (stale Music-User-Token). The UI
     *  surfaces a "Reconnect Apple Music" banner instead of silently showing 0
     *  results; self-clears once an AM library fetch succeeds again. */
    private val _appleMusicReauthRequired = MutableStateFlow(false)
    val appleMusicReauthRequired: StateFlow<Boolean> = _appleMusicReauthRequired
    fun clearAppleMusicReauth() { _appleMusicReauthRequired.value = false }

    // N-way SHADOW report (Phase 3 dev surface). Holds the LATEST cycle's
    // would-do entries for every migrated playlist that has a pending delta.
    // Populated only while isNwayEnabled; reviewed in Android Settings before
    // propagation is switched on. Empty = shadow saw no pending changes.
    private val _nwayShadowLog = MutableStateFlow<List<NwayShadowEntry>>(emptyList())
    val nwayShadowLog: StateFlow<List<NwayShadowEntry>> = _nwayShadowLog

    // N-way PROPAGATION report (Phase 4 dev surface). Holds the LATEST
    // [runNwayPropagation] cycle's per-playlist outcome — what was (or, in
    // dry-run, WOULD be) pushed, or why it aborted. Reviewed in Android Settings
    // to validate real-library behavior before/while real writes are enabled.
    private val _nwayPropagationLog = MutableStateFlow<List<NwayPropagationEntry>>(emptyList())
    val nwayPropagationLog: StateFlow<List<NwayPropagationEntry>> = _nwayPropagationLog

    data class TypeSyncResult(
        val added: Int = 0,
        val removed: Int = 0,
        val updated: Int = 0,
        val unchanged: Int = 0,
    )

    data class FullSyncResult(
        val tracks: TypeSyncResult = TypeSyncResult(),
        val albums: TypeSyncResult = TypeSyncResult(),
        val artists: TypeSyncResult = TypeSyncResult(),
        val playlists: TypeSyncResult = TypeSyncResult(),
        val success: Boolean = true,
        val error: String? = null,
        /** Non-fatal things the user should know (a provider skipped part of
         *  the run). Shown after a manual sync; logged otherwise. */
        val notices: List<String> = emptyList(),
    )

    enum class SyncPhase {
        TRACKS, ALBUMS, ARTISTS, PLAYLISTS, COMPLETE
    }

    data class SyncProgress(
        val phase: SyncPhase,
        val current: Int = 0,
        val total: Int = 0,
        val message: String = "",
    )

    suspend fun syncAll(
        onProgress: (SyncProgress) -> Unit = {},
        providerFilter: String? = null,
    ): FullSyncResult {
        val settings = settingsStore.getSyncSettings()
        // NOT `settings.enabled` alone — that flag is Spotify-only, so an
        // Apple-Music- or ListenBrainz-only setup would silently no-op (#377).
        if (!isAnySyncProviderEnabled(settings.enabled, settingsStore.getEnabledSyncProviders())) {
            return FullSyncResult(success = false, error = "Sync not enabled")
        }

        // Skip-if-held (not wait-if-held): the in-app timer, WorkManager, and
        // manual sync can all fire at once. Running them serially would waste
        // work and — before the three-layer dedup — produce remote duplicates.
        if (!syncMutex.tryLock()) {
            Log.i(TAG, "Sync already in progress, skipping")
            return FullSyncResult(success = false, error = SYNC_IN_PROGRESS)
        }
        _syncing.value = true
        runNotices.clear()

        // When called from a single-provider wizard, filter the enabled
        // providers down to just the one being configured. Otherwise
        // showing AM-wizard progress would be drowned out by Spotify's
        // simultaneous sync (which runs unconditionally because syncAll
        // iterates every enabled provider). Prog UX needs to look like
        // it's only syncing what the user asked it to.
        val activeProviderId = providerFilter
        val providerLabel = if (activeProviderId != null) {
            providers.firstOrNull { it.id == activeProviderId }?.displayName ?: activeProviderId
        } else null

        // Mirror every progress emission onto the engine-level [syncProgress] flow
        // (so iOS/observers see staged progress for ANY trigger) while still
        // forwarding to the caller's onProgress (Android's VM capture path).
        val emit: (SyncProgress) -> Unit = { p -> _syncProgress.value = p; onProgress(p) }

        return try {
            // Watchdog: if the sync body hangs (e.g. a MusicBrainz 503
            // tight-retry never returns), withTimeout cancels it so the
            // `finally` below still runs and releases the mutex + clears the
            // syncing indicator. The TimeoutCancellationException is caught
            // SPECIFICALLY below, before the generic catch.
            withTimeout(SYNC_WATCHDOG_TIMEOUT_MS) {
            var trackResult = TypeSyncResult()
            var albumResult = TypeSyncResult()
            var artistResult = TypeSyncResult()
            var playlistResult = TypeSyncResult()

            if (settings.syncTracks) {
                _syncPhase.value = "tracks"
                emit(SyncProgress(SyncPhase.TRACKS,
                    message = if (providerLabel != null) "Syncing $providerLabel songs..."
                              else "Syncing Spotify Liked Songs..."))
                trackResult = syncTracks(emit, activeProviderId)
                pushSavedTracks(activeProviderId)
            }

            if (settings.syncAlbums) {
                _syncPhase.value = "albums"
                emit(SyncProgress(SyncPhase.ALBUMS,
                    message = if (providerLabel != null) "Syncing $providerLabel albums..."
                              else "Syncing saved albums..."))
                albumResult = syncAlbums(emit, activeProviderId)
            }

            if (settings.syncArtists) {
                _syncPhase.value = "artists"
                emit(SyncProgress(SyncPhase.ARTISTS,
                    message = if (providerLabel != null) "Syncing $providerLabel artists..."
                              else "Syncing followed artists..."))
                artistResult = syncArtists(emit, activeProviderId)
            }

            if (settings.syncPlaylists) {
                _syncPhase.value = "playlists"
                emit(SyncProgress(SyncPhase.PLAYLISTS,
                    message = if (providerLabel != null) "Syncing $providerLabel playlists..."
                              else "Syncing playlists..."))
                playlistResult = syncPlaylists(settings, emit, activeProviderId)
            }

            settingsStore.setLastSyncAt(currentTimeMillis())

            val result = FullSyncResult(
                tracks = trackResult,
                albums = albumResult,
                artists = artistResult,
                playlists = playlistResult,
                notices = runNotices.toList(),
            )
            emit(SyncProgress(SyncPhase.COMPLETE, message = "Sync complete"))
            Log.d(TAG, "Sync complete: $result")
            result
            }
        } catch (e: TimeoutCancellationException) {
            // Caught BEFORE the generic catch: a TimeoutCancellationException is
            // a CancellationException, so swallowing it in the generic catch
            // would both mislabel it ("Sync failed") and wrongly suppress a
            // cancellation. The `finally` below still runs and releases the
            // mutex + clears the syncing indicator. The aborted sync resumes
            // idempotently next cycle.
            Log.e(TAG, "Sync watchdog: timed out after ${SYNC_WATCHDOG_TIMEOUT_MS / 60000} min — aborting; will resume next cycle")
            FullSyncResult(success = false, error = "Sync timed out")
        } catch (e: Exception) {
            Log.e(TAG, "Sync failed", e)
            FullSyncResult(success = false, error = e.message)
        } finally {
            _syncPhase.value = null
            _syncProgress.value = null
            _syncing.value = false
            syncMutex.unlock()
        }
    }

    // ── Track sync ───────────────────────────────────────────────

    private suspend fun syncTracks(
        onProgress: (SyncProgress) -> Unit,
        providerFilter: String? = null,
    ): TypeSyncResult {
        // One-time cross-provider track-dedup wipe (runs before any fetch below).
        migrateCrossProviderTrackDedup()
        // Spotify legacy path runs only when no filter, OR the filter
        // selects Spotify. Skipping it for non-Spotify wizards keeps
        // the user-visible progress bar focused on the provider the
        // wizard is configuring.
        val enabled = syncingProviders()
        // Spotify legacy path gates on BOTH the enabled set AND the axis. A
        // connected-but-not-enabled Spotify (OAuth token present, but the user
        // never turned Spotify sync on) must NOT sync — albums/artists already
        // gate on the set via their generic provider loop, but the tracks +
        // playlists legacy paths historically checked only `providerHasAxis`
        // (which defaults to ALL), so a connected Spotify synced uninvited.
        val runSpotify = (providerFilter == null || providerFilter == SpotifySyncProvider.PROVIDER_ID)
            && SpotifySyncProvider.PROVIDER_ID in enabled
            && providerHasAxis(SpotifySyncProvider.PROVIDER_ID, "tracks")
        var aggregate = if (runSpotify) syncTracksForSpotify(onProgress) else TypeSyncResult()

        val others = providers.filter {
            it.id in enabled && it.id != SpotifySyncProvider.PROVIDER_ID
                && (providerFilter == null || providerFilter == it.id)
        }
        for (provider in others) {
            if (!providerHasAxis(provider.id, "tracks")) continue
            aggregate += syncTracksForProvider(provider, onProgress)
        }
        return aggregate
    }

    /**
     * One-shot cross-provider track-dedup migration. Older syncs stored saved
     * tracks with provider-prefixed ids (`spotify-…` / `applemusic-…`) and no
     * ISRC, so the same recording is two rows. Those rows have no ISRC to merge
     * in place, so wipe the synced track rows + their sources once (prefix-
     * agnostic — collected from `sync_sources`, since `deleteSyncedTracks` only
     * catches `spotify-%`) and let the normal re-fetch re-create them with
     * canonical ISRC-keyed ids that merge across providers. Gated on a dedicated
     * flag (not the shared sync data version).
     */
    private suspend fun migrateCrossProviderTrackDedup() {
        if (settingsStore.getTrackDedupV1Done()) return
        val trackItemIds = providers
            .flatMap { syncSourceDao.getAllByProvider(it.id) }
            .filter { it.itemType == "track" }
            .map { it.itemId }
            .toSet()
        if (trackItemIds.isNotEmpty()) {
            Log.d(TAG, "track dedup migration: wiping ${trackItemIds.size} synced tracks for clean re-sync")
            providers.forEach { syncSourceDao.deleteByProviderAndType(it.id, "track") }
            trackItemIds.forEach { id -> trackDao.getById(id)?.let { trackDao.delete(it) } }
        }
        settingsStore.setTrackDedupV1Done()
    }

    /** Per-provider axis opt-in lookup. Defaults to all axes for back-compat. */
    private suspend fun providerHasAxis(providerId: String, axis: String): Boolean =
        axis in settingsStore.getSyncCollectionsForProvider(providerId)

    /**
     * Which of [candidateExternalIds] are DEFINITELY gone from [provider]. Every
     * caller that removes, detaches or clears a mirror goes through here.
     *
     * A mirror absent from the provider's just-fetched list ([listed], plus
     * [knownToExist]: playlists this sync fetched by id) is only a SUSPECT, since
     * the fetch may have been partial. Each suspect is asked about
     * ([SyncProvider.remotePlaylistPresence]). And when one answers 404, one
     * playlist the list DOES hold is asked about too, last, so an outage that
     * began during the checks is caught: unless it clearly exists, the 404s mean
     * nothing and none is acted on (#1009). Only suspects are asked about, and the
     * extra request is made only after a 404, so a clean sync costs none. The rules
     * are [DeadMirrorReconcile]'s.
     */
    private suspend fun confirmedGoneMirrors(
        provider: SyncProvider,
        candidateExternalIds: Set<String>,
        listed: Collection<SyncedPlaylist>,
        knownToExist: Set<String> = emptySet(),
    ): Set<String> {
        val suspected = DeadMirrorReconcile.suspectedGone(
            candidateExternalIds, listed.map { it.spotifyId }.toSet() + knownToExist,
        )
        if (suspected.isEmpty()) return emptySet()
        // Mass-disappearance floor (workstream B): if an implausible number of
        // mirrors vanished from a single fetch, that's almost certainly a
        // partial/failed fetch — refuse to act AND skip the probe storm. A
        // genuine bulk deletion stays a per-device manual action; under-removing
        // is always safer than mass-detaching live playlists.
        if (suspected.size > DEAD_MIRROR_MASS_FLOOR) {
            Log.w(TAG, "dead-mirror: ${provider.id} — ${suspected.size} mirror(s) absent (> floor $DEAD_MIRROR_MASS_FLOOR); treating as a partial fetch, skipping reconcile")
            return emptySet()
        }
        val answered = DeadMirrorReconcile.answeredGone(suspected, suspected.associateWith { remotePresence(provider, it) })
        if (answered.isEmpty()) return emptySet()
        val control = DeadMirrorReconcile.controlFor(listed)?.let { remotePresence(provider, it) }
        val gone = DeadMirrorReconcile.confirmedGone(answered, control)
        if (gone.isEmpty()) {
            Log.w(TAG, "dead-mirror: ${provider.id} — ${answered.size} mirror(s) answered 404, but a playlist it lists " +
                "didn't clearly exist (${control ?: "nothing listed"}); acting on none")
        } else {
            Log.w(TAG, "dead-mirror: ${provider.id} — ${gone.size}/${suspected.size} suspected mirror(s) confirmed GONE (404)")
        }
        return gone
    }

    /** [SyncProvider.remotePlaylistPresence], with a thrown check read as Unknown. */
    private suspend fun remotePresence(provider: SyncProvider, externalId: String): RemotePresence = try {
        provider.remotePlaylistPresence(externalId)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        RemotePresence.Unknown
    }

    /**
     * Stop syncing a playlist with a service whose copy is gone: drop the link and
     * the N-way token, and write a channel override without [providerId], which
     * hides its icon and keeps the push loop from making the copy again. The
     * playlist and its other mirrors stay. The override is seeded from the
     * EFFECTIVE channels, read before the link goes, so a service the user turned
     * off isn't turned back on ([DeadMirrorReconcile.overrideAfterDetach]). The
     * link is dropped first: if writing the override fails, the next sync sees the
     * missing link rather than an override hiding an orphan.
     */
    private suspend fun detachMirror(localPlaylistId: String, providerId: String) {
        val effective = getPlaylistMirrors(localPlaylistId).keys.toSet()
        syncPlaylistLinkDao.deleteForLink(localPlaylistId, providerId)
        syncPlaylistNwayDao.deleteForLink(localPlaylistId, providerId)
        settingsStore.setPlaylistChannels(localPlaylistId, DeadMirrorReconcile.overrideAfterDetach(effective, providerId))
    }

    /**
     * Playlists synced from [provider] whose remote is confirmed gone ([goneIds])
     * stop syncing with it and stay here, tracks and all (#693, as desktop). The
     * person may have deleted the remote to tidy up, or something else did; either
     * way the list here may be the only one left. Hosted XSPF and `local-*`
     * playlists are skipped: the service only held a copy, and the push loop
     * detaches that.
     */
    private suspend fun keepPlaylistsWithGoneSource(
        provider: SyncProvider,
        localSources: List<SyncSource>,
        goneIds: Set<String>,
    ) {
        for (source in localSources) {
            if (source.externalId == null || source.externalId !in goneIds) continue
            val playlist = playlistDao.getById(source.itemId)
            if (playlist?.sourceUrl != null || playlist?.id?.startsWith("local-") == true) continue
            syncSourceDao.deleteByKey(source.itemId, "playlist", provider.id)
            if (playlist == null) continue
            detachMirror(playlist.id, provider.id)
            Log.w(TAG, "'${playlist.name}' was deleted on ${provider.id}; kept here, no longer synced with it")
        }
    }

    /**
     * STALE-MIRROR-CHIP reconcile — the companion to the push-link detach
     * ([pushPlaylistsForProvider]) and the source-row removal. For a SURVIVING
     * playlist that still SHOWS a chip for [provider] whose remote is CONFIRMED
     * gone (404), drop JUST that chip: write the channel override excluding the
     * provider (the authoritative chip-hider — it filters [getPlaylistMirrors]) and
     * clear any dead push-link + N-way echo token. NEVER deletes the playlist or its
     * other mirrors.
     *
     * Covers the gap the other two cleanups miss: a chip derived from the id-prefix
     * (a `listenbrainz-*` row) or the N-way source row, where the user deleted the
     * mirror on the service but the local row persists because it has OTHER mirrors.
     * The push detach only sees `sync_playlist_link` mirrors on push-CANDIDATE rows;
     * [keepPlaylistsWithGoneSource] only sees `sync_source` rows. Reuses
     * [confirmedGoneMirrors] (same checks + mass-floor) and the caller's [listed]
     * playlists from the pull (no extra fetch); [alreadyGone] are
     * externalIds the caller already probe-confirmed gone, so we never re-probe them.
     * A token-less provider's probe can't tell, so this is inert without auth.
     */
    private suspend fun reconcileStaleMirrorChips(
        provider: SyncProvider,
        listed: Collection<SyncedPlaylist>,
        knownToExist: Set<String>,
        alreadyGone: Set<String>,
    ) {
        val pid = provider.id
        // Every playlist currently SHOWING a chip for this provider, with its
        // externalId (override-aware — only chips actually displayed; a survivor
        // keeps its prefix/source chip until detached here).
        val shown = playlistDao.getAllSync().mapNotNull { p ->
            getPlaylistMirrors(p.id)[pid]?.let { ext -> Triple(p.id, p.name, ext) }
        }
        if (shown.isEmpty()) return
        val chipExts = shown.map { it.third }.toSet()
        val gone = (alreadyGone intersect chipExts) +
            confirmedGoneMirrors(provider, chipExts - alreadyGone, listed, knownToExist)
        if (gone.isEmpty()) return
        for ((plId, plName, ext) in shown) {
            if (ext !in gone) continue
            // Drop the chip only — keep the playlist + its other mirrors.
            detachMirror(plId, pid)
            Log.w(TAG, "stale-chip reconcile: '$plName' $pid mirror $ext confirmed 404 — chip dropped, playlist kept")
        }
    }

    private suspend fun syncTracksForSpotify(
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = SpotifySyncProvider.PROVIDER_ID
        val localSources = syncSourceDao.getByProvider(providerId, "track")
        val localCount = localSources.size
        val latest = syncSourceDao.getMostRecentByProvider(providerId, "track")

        // One-time fixup (v2→v3): wipe synced tracks and re-fetch cleanly to fix
        // duplicates + correct addedAt timestamps from Spotify
        if (settingsStore.getSyncDataVersion() < 3) {
            Log.d(TAG, "v3 migration: clearing synced tracks for clean re-sync")
            syncSourceDao.deleteByProviderAndType(providerId, "track")
            trackDao.deleteSyncedTracks()
            val result = syncTracksClean(onProgress)
            // Set to 3: later versions belong to the playlist migrations.
            settingsStore.setSyncDataVersion(3)
            return result
        }

        val remote = spotifyProvider.fetchTracks(
            localCount = localCount,
            latestExternalId = latest?.externalId,
            onProgress = { current, total ->
                onProgress(SyncProgress(SyncPhase.TRACKS, current, total, "Syncing Spotify Liked Songs..."))
            },
        ) ?: return TypeSyncResult(unchanged = localCount)

        return applyTrackDiff(remote, localSources, providerId)
    }

    /**
     * Generic per-provider track sync. Used for non-Spotify providers
     * (Apple Music; future providers). Spotify keeps its dedicated
     * path because of the v2→v3 migration that's specific to legacy
     * Spotify imports.
     */
    private suspend fun syncTracksForProvider(
        provider: com.parachord.shared.sync.SyncProvider,
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = provider.id
        val localSources = syncSourceDao.getByProvider(providerId, "track")
        val localCount = localSources.size
        val latest = syncSourceDao.getMostRecentByProvider(providerId, "track")
        val remote = try {
            provider.fetchTracks(
                localCount = localCount,
                latestExternalId = latest?.externalId,
                onProgress = { current, total ->
                    onProgress(SyncProgress(SyncPhase.TRACKS, current, total, "Syncing ${provider.displayName} library..."))
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch tracks from ${provider.displayName}", e)
            return TypeSyncResult()
        } ?: return TypeSyncResult(unchanged = localCount)
        return applyTrackDiff(remote, localSources, providerId)
    }

    private operator fun TypeSyncResult.plus(other: TypeSyncResult): TypeSyncResult =
        TypeSyncResult(
            added = added + other.added,
            removed = removed + other.removed,
            updated = updated + other.updated,
            unchanged = unchanged + other.unchanged,
        )

    /** Clean sync after wiping synced tracks — no local sources to diff against. */
    private suspend fun syncTracksClean(
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = SpotifySyncProvider.PROVIDER_ID
        val remote = spotifyProvider.fetchTracks(
            localCount = 0,
            latestExternalId = null,
            onProgress = { current, total ->
                onProgress(SyncProgress(SyncPhase.TRACKS, current, total, "Syncing Spotify Liked Songs..."))
            },
        ) ?: return TypeSyncResult()

        return applyTrackDiff(remote, emptyList(), providerId)
    }

    private suspend fun applyTrackDiff(
        remoteIn: List<SyncedTrack>,
        localSources: List<SyncSource>,
        providerId: String,
    ): TypeSyncResult {
        // Drop tracks the user removed on purpose (and re-arm their TTL on every
        // hit), so a still-present remote track isn't re-imported against the
        // user's intent (#172). Mirrors desktop "filter remote before diff".
        val tombResult = tombstones.filterRemote(remoteIn, providerId) { it.spotifyId }
        val remote = tombResult.filtered ?: remoteIn
        if (tombResult.dropped > 0) {
            Log.d(TAG, "applyTrackDiff: tombstones dropped ${tombResult.dropped} remote tracks for $providerId")
        }
        // Match each remote track to the row that already holds it (#682,
        // desktop parachord#1404 / #1419): the exact link, then the provider's
        // native id, then artist + title with compatible albums. Only loved
        // rows take part; a local file the user never hearted stays out.
        val sourcesByItem = syncSourceDao.getByType("track").groupBy { it.itemId }
        val rows = trackDao.getAllOnce().filter { it.inCollection }.map { t ->
            SyncTrackMatch.LocalRow(t, sourcesByItem[t.id].orEmpty().associateBy { it.providerId })
        }
        val provider = providers.firstOrNull { it.id == providerId }
        val match = SyncTrackMatch.match(remote, rows, providerId) { provider?.nativeTrackId(it) }

        // Removals work from the rows matched, not from remote ids: a row
        // matched by native id or name keeps its own id. A link whose external
        // id the remote still lists is never removed, whatever the matching
        // decided: the provider still has the track.
        val remoteExternalIds = remote.mapTo(HashSet()) { it.spotifyId }
        var toRemove = localSources.filter { it.itemId !in match.claimed && it.externalId !in remoteExternalIds }
        Log.i(
            TAG,
            "applyTrackDiff[$providerId]: remote=${remote.size}, localSources=${localSources.size}, " +
                "toAdd=${match.unmatched.size}, toRemove=${toRemove.size}, matched=${match.pairs.size}, " +
                "merged=${match.merged.size}, duplicates=${match.duplicates.size}",
        )

        if (toRemove.size > localSources.size * MASS_REMOVAL_THRESHOLD_PERCENT
            && toRemove.size > MASS_REMOVAL_THRESHOLD_COUNT
        ) {
            Log.w(TAG, "Mass removal safeguard: would remove ${toRemove.size}/${localSources.size} tracks, skipping removals")
            toRemove = emptyList()
        }

        val now = currentTimeMillis()

        // BATCHED writes — load existing canonical rows in a handful of getByIds
        // queries (chunked) and write with insertAll, instead of a getById+insert
        // per track. The per-row form made a large first-time Apple Music sync
        // crawl for minutes (thousands of sequential DB round-trips), which read
        // as a stuck "Syncing…".
        run {
            // MERGE: rows already in the collection for one recording fold into
            // the keeper: its fields win, ids it lacks and sync sources from
            // providers it lacks come from the others. A merge, not a removal:
            // no tombstone, no remote unsave, not counted as removed.
            val keepers = HashMap<String, Track>()
            val keeperSources = HashMap<String, MutableMap<String, SyncSource>>()
            for (pair in match.pairs) {
                keepers[pair.local.track.id] = pair.local.track
                keeperSources[pair.local.track.id] = pair.local.syncSources.toMutableMap()
            }
            for (m in match.merged) {
                val keeper = keepers[m.keeperId] ?: continue
                keepers[m.keeperId] = mergeSyncedTrack(keeper, m.row.track).copy(inCollection = true)
                val sources = keeperSources.getOrPut(m.keeperId) { mutableMapOf() }
                for ((pid, src) in m.row.syncSources) {
                    if (pid !in sources) sources[pid] = src.copy(itemId = m.keeperId)
                }
                syncSourceDao.deleteAllForItem(m.row.track.id, "track")
                trackDao.delete(m.row.track)
            }

            // MATCHED: the row keeps its id and its own album; it gains this
            // provider's ids and sync source, pointing at the row matched.
            if (match.pairs.isNotEmpty()) {
                val updatedRows = ArrayList<Track>(match.pairs.size)
                val sources = ArrayList<SyncSource>()
                for (pair in match.pairs) {
                    val id = pair.local.track.id
                    val base = keepers[id] ?: pair.local.track
                    val mergedRow = mergeSyncedTrack(base, pair.remote.entity)
                    // A row matched by native id or name keeps its own album (desktop
                    // parachord#1404): a no-album love stays one.
                    updatedRows.add(if (pair.viaExactLink) mergedRow else mergedRow.copy(album = base.album, albumId = base.albumId))
                    val own = keeperSources[id].orEmpty()
                    for ((pid, src) in own) if (pid != providerId && src.itemId == id && pair.local.syncSources[pid] == null) sources.add(src)
                    val existing = own[providerId]
                    sources.add(
                        SyncSource(
                            itemId = id, itemType = "track", providerId = providerId,
                            externalId = pair.remote.spotifyId,
                            addedAt = existing?.addedAt ?: pair.remote.addedAt,
                            syncedAt = now,
                        ),
                    )
                }
                trackDao.insertAll(updatedRows)
                syncSourceDao.insertAll(sources)
            }

            // ADD: no row holds the track. The canonical (ISRC-keyed) row may
            // already exist outside the collection, so merge onto it.
            // `seen` collapses an intra-batch duplicate canonical id to one row.
            val toAdd = match.unmatched
            if (toAdd.isNotEmpty()) {
                val existingById = trackDao.getByIds(toAdd.map { it.entity.id }).associateBy { it.id }
                val seen = HashSet<String>()
                val newRows = ArrayList<Track>(toAdd.size)
                val sources = ArrayList<SyncSource>(toAdd.size)
                for (synced in toAdd) {
                    if (!seen.add(synced.entity.id)) continue
                    sources.add(
                        SyncSource(
                            itemId = synced.entity.id, itemType = "track", providerId = providerId,
                            externalId = synced.spotifyId, addedAt = synced.addedAt, syncedAt = now,
                        ),
                    )
                    val existing = existingById[synced.entity.id]
                    newRows.add(
                        if (existing != null) mergeSyncedTrack(existing, synced.entity).copy(inCollection = true)
                        else synced.entity,
                    )
                }
                trackDao.insertAll(newRows)
                syncSourceDao.insertAll(sources)
            }

            toRemove.forEach { source ->
                syncSourceDao.deleteByKey(source.itemId, "track", providerId)
                val remaining = syncSourceDao.getByItem(source.itemId, "track")
                if (remaining.isEmpty()) {
                    trackDao.getById(source.itemId)?.let { trackDao.delete(it) }
                }
            }
        }

        return TypeSyncResult(
            added = match.unmatched.size,
            removed = toRemove.size,
            updated = match.pairs.size,
            unchanged = match.pairs.size,
        )
    }

    /**
     * Additive merge of an incoming synced track's service IDs onto an existing
     * (possibly other-provider) canonical row. Never overwrites a populated field
     * (null-only fill, mirroring backfillResolverIds); keeps the existing display
     * metadata so the first provider to add the song owns its title/artist/art.
     */
    private fun mergeSyncedTrack(existing: Track, incoming: Track): Track = existing.copy(
        spotifyId = existing.spotifyId ?: incoming.spotifyId,
        appleMusicId = existing.appleMusicId ?: incoming.appleMusicId,
        soundcloudId = existing.soundcloudId ?: incoming.soundcloudId,
        spotifyUri = existing.spotifyUri ?: incoming.spotifyUri,
        isrc = existing.isrc ?: incoming.isrc,
        recordingMbid = existing.recordingMbid ?: incoming.recordingMbid,
        artworkUrl = existing.artworkUrl ?: incoming.artworkUrl,
        album = existing.album ?: incoming.album,
        albumId = existing.albumId ?: incoming.albumId,
    )

    // ── Album sync ───────────────────────────────────────────────

    private suspend fun syncAlbums(
        onProgress: (SyncProgress) -> Unit,
        providerFilter: String? = null,
    ): TypeSyncResult {
        val enabled = syncingProviders()
        var aggregate = TypeSyncResult()
        for (provider in providers.filter {
            it.id in enabled && (providerFilter == null || providerFilter == it.id)
        }) {
            if (!providerHasAxis(provider.id, "albums")) continue
            aggregate += syncAlbumsForProvider(provider, onProgress)
        }
        return aggregate
    }

    private suspend fun syncAlbumsForProvider(
        provider: com.parachord.shared.sync.SyncProvider,
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = provider.id
        val localSources = syncSourceDao.getByProvider(providerId, "album")
        val localCount = localSources.size
        val latest = syncSourceDao.getMostRecentByProvider(providerId, "album")

        // Detect entity-table wipes: if `sync_sources` says we have N
        // albums for this provider but the `albums` table has fewer
        // rows with the matching id-prefix, lie to the provider about
        // localCount so its unchanged-shortcut mismatches and forces a
        // full refetch. Without this, a corrupted entity table never
        // self-heals — the provider keeps short-circuiting on probe
        // matches forever. See "Why did synced Albums/Artists
        // disappear?" debugging session 2026-04-25.
        val entityCount = albumDao.countByIdPrefix("$providerId-")
        val effectiveLocalCount = if (entityCount < localCount) {
            Log.w(TAG, "albums entity-table out of sync for $providerId: " +
                "$entityCount entities vs $localCount sources — forcing refetch")
            0
        } else localCount

        val remote = try {
            provider.fetchAlbums(
                localCount = effectiveLocalCount,
                latestExternalId = if (effectiveLocalCount == 0) null else latest?.externalId,
                onProgress = { current, total ->
                    onProgress(SyncProgress(SyncPhase.ALBUMS, current, total, "Syncing ${provider.displayName} albums..."))
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch albums from ${provider.displayName}", e)
            return TypeSyncResult()
        } ?: return TypeSyncResult(unchanged = localCount)

        return applyAlbumDiff(remote, localSources, providerId)
    }

    private suspend fun applyAlbumDiff(
        remoteIn: List<SyncedAlbum>,
        localSources: List<SyncSource>,
        providerId: String,
    ): TypeSyncResult {
        // Drop albums the user removed on purpose, as applyTrackDiff does for
        // songs (#1037, desktop parachord#1815): Apple Music can't unsave an
        // album, and a failed Spotify removal leaves it saved.
        val remote = filterRemoved(TombstoneKind.ALBUMS, remoteIn, providerId) { it.spotifyId }
        val remoteByExternalId = remote.associateBy { it.spotifyId }
        val localByExternalId = localSources.associateBy { it.externalId }

        val toAdd = remote.filter { it.spotifyId !in localByExternalId }
        var toRemove = localSources.filter { it.externalId !in remoteByExternalId }
        val unchanged = remote.filter { it.spotifyId in localByExternalId }

        if (toRemove.size > localSources.size * MASS_REMOVAL_THRESHOLD_PERCENT
            && toRemove.size > MASS_REMOVAL_THRESHOLD_COUNT
        ) {
            Log.w(TAG, "Mass removal safeguard: albums, skipping removals")
            toRemove = emptyList()
        }

        val now = currentTimeMillis()

        run {
            if (toAdd.isNotEmpty()) {
                val existingAdd = albumDao.getByIds(toAdd.map { it.entity.id }).associate { it.id to it.addedAt }
                albumDao.insertAll(toAdd.map { it.entity.copy(addedAt = keptAddedAt(existingAdd[it.entity.id], it.entity.addedAt)) })
                syncSourceDao.insertAll(toAdd.map { synced ->
                    SyncSource(
                        itemId = synced.entity.id,
                        itemType = "album",
                        providerId = providerId,
                        externalId = synced.spotifyId,
                        addedAt = synced.addedAt,
                        syncedAt = now,
                    )
                })
            }

            toRemove.forEach { source ->
                syncSourceDao.deleteByKey(source.itemId, "album", providerId)
                val remaining = syncSourceDao.getByItem(source.itemId, "album")
                if (remaining.isEmpty()) {
                    albumDao.getById(source.itemId)?.let { albumDao.delete(it) }
                }
            }

            if (unchanged.isNotEmpty()) {
                val existing = albumDao.getByIds(unchanged.map { it.entity.id }).associate { it.id to it.addedAt }
                albumDao.insertAll(unchanged.map { it.entity.copy(addedAt = keptAddedAt(existing[it.entity.id], it.entity.addedAt)) })
                syncSourceDao.insertAll(unchanged.mapNotNull { synced ->
                    localByExternalId[synced.spotifyId]?.copy(syncedAt = now)
                })
            }
        }

        return TypeSyncResult(added = toAdd.size, removed = toRemove.size, updated = unchanged.size)
    }

    // ── Artist sync ──────────────────────────────────────────────

    private suspend fun syncArtists(
        onProgress: (SyncProgress) -> Unit,
        providerFilter: String? = null,
    ): TypeSyncResult {
        val enabled = syncingProviders()
        var aggregate = TypeSyncResult()
        for (provider in providers.filter {
            it.id in enabled && (providerFilter == null || providerFilter == it.id)
        }) {
            if (!providerHasAxis(provider.id, "artists")) continue
            aggregate += syncArtistsForProvider(provider, onProgress)
        }
        return aggregate
    }

    private suspend fun syncArtistsForProvider(
        provider: com.parachord.shared.sync.SyncProvider,
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = provider.id
        val localSources = syncSourceDao.getByProvider(providerId, "artist")
        val localCount = localSources.size

        // Same entity-table-wipe guard as syncAlbumsForProvider — see
        // its KDoc for context. Force refetch when artist entity rows
        // for this provider's id-prefix fall below the source count.
        val entityCount = artistDao.countByIdPrefix("$providerId-")
        val effectiveLocalCount = if (entityCount < localCount) {
            Log.w(TAG, "artists entity-table out of sync for $providerId: " +
                "$entityCount entities vs $localCount sources — forcing refetch")
            0
        } else localCount

        val remote = try {
            provider.fetchArtists(
                localCount = effectiveLocalCount,
                onProgress = { current, total ->
                    onProgress(SyncProgress(SyncPhase.ARTISTS, current, total, "Syncing ${provider.displayName} artists..."))
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch artists from ${provider.displayName}", e)
            return TypeSyncResult()
        }?.let { fetched ->
            // Artists the user removed on purpose stay removed (#1037).
            filterRemoved(TombstoneKind.ARTISTS, fetched, providerId) { it.spotifyId }
        } ?: return TypeSyncResult(unchanged = localCount)

        val remoteByExternalId = remote.associateBy { it.spotifyId }
        val localByExternalId = localSources.associateBy { it.externalId }

        val toAdd = remote.filter { it.spotifyId !in localByExternalId }
        var toRemove = localSources.filter { it.externalId !in remoteByExternalId }
        val unchanged = remote.filter { it.spotifyId in localByExternalId }

        if (toRemove.size > localSources.size * MASS_REMOVAL_THRESHOLD_PERCENT
            && toRemove.size > MASS_REMOVAL_THRESHOLD_COUNT
        ) {
            Log.w(TAG, "Mass removal safeguard: artists, skipping removals")
            toRemove = emptyList()
        }

        val now = currentTimeMillis()

        run {
            if (toAdd.isNotEmpty()) {
                val existingAdd = artistDao.getByIds(toAdd.map { it.entity.id }).associate { it.id to it.addedAt }
                artistDao.insertAll(toAdd.map { it.entity.copy(addedAt = keptAddedAt(existingAdd[it.entity.id], it.entity.addedAt)) })
                syncSourceDao.insertAll(toAdd.map { synced ->
                    SyncSource(
                        itemId = synced.entity.id,
                        itemType = "artist",
                        providerId = providerId,
                        externalId = synced.spotifyId,
                        syncedAt = now,
                    )
                })
            }

            toRemove.forEach { source ->
                syncSourceDao.deleteByKey(source.itemId, "artist", providerId)
                val remaining = syncSourceDao.getByItem(source.itemId, "artist")
                if (remaining.isEmpty()) {
                    artistDao.deleteById(source.itemId)
                }
            }

            if (unchanged.isNotEmpty()) {
                val existing = artistDao.getByIds(unchanged.map { it.entity.id }).associate { it.id to it.addedAt }
                artistDao.insertAll(unchanged.map { it.entity.copy(addedAt = keptAddedAt(existing[it.entity.id], it.entity.addedAt)) })
                syncSourceDao.insertAll(unchanged.mapNotNull { synced ->
                    localByExternalId[synced.spotifyId]?.copy(syncedAt = now)
                })
            }
        }

        return TypeSyncResult(added = toAdd.size, removed = toRemove.size, updated = unchanged.size)
    }

    /**
     * Backfill [syncPlaylistLinkDao] from any playlist rows that already have
     * a `spotifyId` set. Idempotent — safe to run on every sync. Ensures the
     * durable link map survives upgrades from pre-link-map installs and stays
     * in sync if an older push path wrote `spotifyId` without writing a link.
     */
    /**
     * One-shot cleanup: merge duplicate local playlist rows that exist
     * because of the cross-provider name-match gap in earlier builds.
     *
     * Before commit ef5a3c2, syncing the same playlist on both Spotify
     * and AM produced two local rows ("Workout 2024" appearing as both
     * `spotify-X` and `applemusic-Y`). This migration finds those
     * groups and collapses them into a single canonical row, moving
     * the AM-side `sync_source` and `sync_playlist_link` (and
     * `sync_playlist_source`, when not already claimed by a different
     * provider) onto the keeper, then deleting the duplicate.
     *
     * Keeper selection: richest `trackCount`, oldest `createdAt` as
     * tiebreak — same heuristic as [findCrossProviderNameMatch] for
     * forward-going pulls. Excludes `local-*` rows (those duplicates
     * are handled by the existing push-path dedup).
     *
     * Idempotent: sets a sync-data version flag so it runs at most once
     * per install. Subsequent syncs use the new pull-path name-match
     * (commit ef5a3c2) so duplicates can't reappear.
     */
    private suspend fun migrateMergeCrossProviderDuplicates() {
        if (settingsStore.getSyncDataVersion() >= MIGRATION_DEDUP_LOCAL_V1) return

        val all = playlistDao.getAllSync().filter { !it.id.startsWith("local-") }
        val byName = all.groupBy { it.name.trim().lowercase() }.filterValues { it.size > 1 }
        if (byName.isEmpty()) {
            settingsStore.setSyncDataVersion(MIGRATION_DEDUP_LOCAL_V1)
            Log.d(TAG, "Cross-provider dedup migration: no duplicates found")
            return
        }

        var mergedCount = 0
        for ((nameKey, group) in byName) {
            // Keeper = richest trackCount, then oldest createdAt
            val keeper = group.maxWithOrNull(
                compareBy<Playlist> { it.trackCount }.thenByDescending { it.createdAt }
            ) ?: continue
            val duplicates = group.filter { it.id != keeper.id }
            if (duplicates.isEmpty()) continue

            Log.d(TAG, "Merging ${duplicates.size} duplicate(s) of '$nameKey' into ${keeper.id}")

            val keeperLinks = syncPlaylistLinkDao.selectAll()
                .filter { it.localPlaylistId == keeper.id }
                .associateBy { it.providerId }
            val keeperHasSource = syncPlaylistSourceDao.selectForLocal(keeper.id) != null

            for (dup in duplicates) {
                // Move sync_source rows: re-key from dup.id → keeper.id.
                // The PK is (itemId, itemType, providerId) so insert
                // OR REPLACE handles the case where keeper already has
                // a row for the same provider (dup wins because it has
                // a real externalId; keeper's was likely a stub).
                val dupSources = syncSourceDao.getByItem(dup.id, "playlist")
                for (src in dupSources) {
                    syncSourceDao.insert(SyncSource(
                        itemId = keeper.id,
                        itemType = "playlist",
                        providerId = src.providerId,
                        externalId = src.externalId,
                        addedAt = src.addedAt,
                        syncedAt = src.syncedAt,
                    ))
                    syncSourceDao.deleteByKey(dup.id, "playlist", src.providerId)
                }

                // Move sync_playlist_link rows: only when keeper doesn't
                // already have a link for that provider (otherwise we'd
                // overwrite keeper's externalId, which might break an
                // existing valid mirror).
                val dupLinks = syncPlaylistLinkDao.selectAll()
                    .filter { it.localPlaylistId == dup.id }
                for (link in dupLinks) {
                    if (link.providerId !in keeperLinks) {
                        syncPlaylistLinkDao.upsertWithSnapshot(
                            localPlaylistId = keeper.id,
                            providerId = link.providerId,
                            externalId = link.externalId,
                            snapshotId = link.snapshotId,
                            syncedAt = link.syncedAt,
                        )
                    }
                }
                syncPlaylistLinkDao.deleteForLocal(dup.id)

                // Move sync_playlist_source: only when keeper has no
                // syncedFrom yet. Otherwise keeper's pull source wins
                // (preserves syncedFrom invariant from docs/agents/sync-and-playlists.md).
                val dupSource = syncPlaylistSourceDao.selectForLocal(dup.id)
                if (dupSource != null && !keeperHasSource) {
                    syncPlaylistSourceDao.upsert(
                        localPlaylistId = keeper.id,
                        providerId = dupSource.providerId,
                        externalId = dupSource.externalId,
                        snapshotId = dupSource.snapshotId,
                        ownerId = dupSource.ownerId,
                        syncedAt = dupSource.syncedAt,
                    )
                }
                syncPlaylistSourceDao.deleteForLocal(dup.id)

                // Drop the duplicate's tracks; keeper's stay canonical.
                playlistTrackDao.deleteByPlaylistId(dup.id)
                playlistDao.delete(dup)
                mergedCount++
            }
        }

        settingsStore.setSyncDataVersion(MIGRATION_DEDUP_LOCAL_V1)
        Log.d(TAG, "Cross-provider dedup migration: merged $mergedCount duplicate row(s)")
    }

    /**
     * Repair AM artwork URLs that were stored before
     * [com.parachord.android.sync.AppleMusicSyncProvider.resolveArtworkUrl]
     * landed — pre-fix AM pulls persisted Apple's raw URLs with the
     * `{w}` `{h}` placeholders intact, which Coil and the mosaic
     * generator can't fetch. Substitutes 600x600 in place. Touches
     * playlists, playlist_tracks, tracks, albums, and artists tables.
     * Idempotent: a URL with no placeholders is a no-op replacement.
     */
    private suspend fun repairAppleMusicArtworkPlaceholders() {
        var fixed = 0
        for (pl in playlistDao.getAllSync()) {
            val art = pl.artworkUrl ?: continue
            if ("{w}" !in art && "{h}" !in art) continue
            playlistDao.update(pl.copy(
                artworkUrl = art.replace("{w}", "600").replace("{h}", "600")
            ))
            fixed++
        }
        if (fixed > 0) {
            Log.d(TAG, "repairAppleMusicArtworkPlaceholders: fixed $fixed playlist row(s)")
        }
        // Bulk SQL for the row-y tables (playlist_tracks, albums, tracks,
        // artists). Raw driver execute because SQLDelight's UPDATE setter
        // parser doesn't accept REPLACE() function calls. Each statement
        // is idempotent — rows without `{w}`/`{h}` are excluded by the
        // WHERE clause and untouched. Originally only walked
        // playlist_tracks; extended 2026-04-29 after a user reported
        // 7,318 AM albums with literal `.../{w}x{h}bb.jpg` URLs in their
        // collection (artwork was never resolved at sync time on those
        // rows; possibly imported via a path that bypassed
        // AppleMusicSyncProvider.resolveArtworkUrl, possibly Apple
        // returned the raw template for some albums). Walk all four
        // entity tables defensively.
        val placeholderRepairs = listOf(
            "playlist_tracks" to "trackArtworkUrl",
            "albums" to "artworkUrl",
            "tracks" to "artworkUrl",
            "artists" to "imageUrl",
        )
        for ((table, column) in placeholderRepairs) {
            try {
                driver.execute(
                    null,
                    "UPDATE $table " +
                        "SET $column = REPLACE(REPLACE($column, '{w}', '600'), '{h}', '600') " +
                        "WHERE $column LIKE '%{w}%' OR $column LIKE '%{h}%'",
                    0,
                )
            } catch (e: Exception) {
                Log.w(TAG, "$table.$column artwork-placeholder repair failed", e)
            }
        }
    }

    /**
     * Walk every playlist whose `trackCount` field doesn't match its
     * actual `playlist_tracks` row count, and fix it. Cheap (one
     * query + one update per mismatched row). Runs every sync cycle
     * because the AM-side trackCount drift can re-emerge any time
     * a snapshot-matched cycle skips pullPlaylist (which is the only
     * other path that writes trackCount).
     */
    private suspend fun reconcileTrackCounts() {
        var fixed = 0
        for (playlist in playlistDao.getAllSync()) {
            val actual = playlistTrackDao.getByPlaylistIdSync(playlist.id).size
            if (playlist.trackCount != actual) {
                playlistDao.update(playlist.copy(trackCount = actual))
                fixed++
            }
        }
        if (fixed > 0) {
            Log.d(TAG, "reconcileTrackCounts: fixed $fixed playlist(s)")
        }
    }

    private suspend fun migrateLinksFromPlaylists() {
        val providerId = SpotifySyncProvider.PROVIDER_ID
        var added = 0
        for (playlist in playlistDao.getAllSync()) {
            val spotifyId = playlist.spotifyId ?: continue
            val existing = syncPlaylistLinkDao.selectForLink(playlist.id, providerId)
            if (existing?.externalId == spotifyId) continue
            syncPlaylistLinkDao.upsert(
                localPlaylistId = playlist.id,
                providerId = providerId,
                externalId = spotifyId,
                syncedAt = if (playlist.lastModified > 0) playlist.lastModified
                else currentTimeMillis(),
            )
            added++
        }
        if (added > 0) {
            Log.d(TAG, "Backfilled $added playlist link(s) from spotifyId into sync_playlist_link")
        }
    }

    // ── Playlist sync ────────────────────────────────────────────

    /**
     * N-way migration bootstrap (Phase 2). Run once per synced playlist the
     * first time N-way is enabled: seed the 3-way-merge baseline from the
     * current LOCAL tracklist and seed each mirror's N-way state from the token
     * we already have stored. Idempotent (skips a playlist that already has a
     * baseline row) and READ-ONLY against providers — the "normalize mirrors"
     * push from the design is DEFERRED to the propagation phase so the merge
     * logic is validated (shadow mode) before we ever push. Gated entirely on
     * [SyncSettingsProvider.isNwayEnabled]; inert (early return) while OFF.
     */
    private suspend fun migrateAllPlaylistsToNway(force: Boolean = false) {
        if (!force && !settingsStore.isNwayEnabled()) return
        val channels = getAllEffectivePlaylistChannels()
        if (channels.isEmpty()) return
        var migrated = 0
        for ((localId, providers) in channels) {
            if (providers.isEmpty()) continue
            val playlist = playlistDao.getById(localId) ?: continue
            if (migratePlaylistToNway(playlist)) migrated++
        }
        if (migrated > 0) Log.d(TAG, "N-way migration: seeded baseline for $migrated playlist(s)")
    }

    /**
     * Seed one playlist's baseline + per-provider N-way state. Returns true if
     * it migrated, false if already migrated (idempotent). No provider writes —
     * each mirror's `changeToken` is seeded from the canonical-source snapshot
     * we already hold; `editedAt = now` is a bootstrap floor (the true
     * per-provider edit time is captured the next time that token changes).
     */
    private suspend fun migratePlaylistToNway(playlist: Playlist): Boolean {
        val existing = syncPlaylistBaselineDao.selectForLocal(playlist.id)
        val localTracks = playlistTrackDao.getByPlaylistIdSync(playlist.id)
        // Skip if already migrated in the current (TrackKeys) format. An existing
        // row that decodes EMPTY while the playlist has tracks is the old Phase
        // 1/2 single-key-string format → re-seed it as TrackKeys.
        if (existing != null && (existing.tracks.isNotEmpty() || localTracks.isEmpty())) return false
        val now = currentTimeMillis()
        syncPlaylistBaselineDao.upsert(playlist.id, nwayBaselineTrackKeys(localTracks), now)
        val source = syncPlaylistSourceDao.selectForLocal(playlist.id)
        for ((providerId, _) in getPlaylistMirrors(playlist.id)) {
            val token = syncPlaylistLinkDao.selectForLink(playlist.id, providerId)?.snapshotId
                ?: source?.takeIf { it.providerId == providerId }?.snapshotId
            syncPlaylistNwayDao.upsert(playlist.id, providerId, token, now, now)
        }
        return true
    }

    /** One copy's pre-unification TrackKeys + detection result, gathered before
     *  [unifyTrackKeys] rewrites them to representative keys. */
    private data class ShadowCopyInput(
        val id: String,
        val keys: List<TrackKeys>,
        val editedAt: Long,
        val changed: Boolean,
    )

    /**
     * N-way SHADOW MODE (Phase 3). For every migrated playlist, detect which
     * copies changed, fetch only those, run the 3-way merge, and **LOG what it
     * would do — push nothing, mutate nothing** (not the baseline, not the
     * tokens). Lets us validate the merge against real libraries at zero risk
     * before propagation (Phase 4) is switched on. Gated on
     * [SyncSettingsProvider.isNwayEnabled]; inert (early return) while OFF.
     */
    /**
     * On-demand N-way SHADOW scan (Phase 3 dev validation). Detects divergence
     * CHEAPLY — ONE paginated playlist-list call per enabled provider (each
     * [SyncedPlaylist] already carries snapshot + trackCount), fetching a full
     * tracklist ONLY for a mirror that actually changed. Runs the merge,
     * populates [nwayShadowLog]. Pushes nothing, mutates nothing. Dev-triggered
     * (NOT per-sync — see syncPlaylists), so routine syncs pay nothing. Gated on
     * isNwayEnabled.
     */
    suspend fun runNwayShadowScan() {
        if (!settingsStore.isNwayEnabled()) return
        val baselines = syncPlaylistBaselineDao.selectAll()
        if (baselines.isEmpty()) {
            _nwayShadowLog.value = emptyList()
            return
        }
        // One list call per enabled provider → externalId -> SyncedPlaylist.
        val enabled = syncingProviders()
        val remoteLists = mutableMapOf<String, Map<String, SyncedPlaylist>>()
        for (provider in providers.filter { it.id in enabled }) {
            remoteLists[provider.id] = runCatching {
                provider.fetchPlaylists(null).associateBy { it.spotifyId }
            }.getOrElse { emptyMap() }
        }
        val entries = mutableListOf<NwayShadowEntry>()
        for (baseline in baselines) {
            try {
                shadowReconcilePlaylist(baseline, remoteLists)?.let { entries.add(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Partial-fetch guard: a changed copy whose tracklist-fetch
                // failed aborts THIS playlist for the cycle — never read a
                // failed fetch as "removed everything".
                Log.d(TAG, "N-way SHADOW: skipped '${baseline.localPlaylistId}' (${e.message})")
            }
        }
        _nwayShadowLog.value = entries
    }

    private suspend fun shadowReconcilePlaylist(
        baseline: SyncPlaylistBaselineDao.Baseline,
        remoteLists: Map<String, Map<String, SyncedPlaylist>>,
    ): NwayShadowEntry? {
        val localId = baseline.localPlaylistId
        val playlist = playlistDao.getById(localId) ?: return null
        // Kept local only (#898): nothing is sent, so no copy is reconciled. The
        // baseline stays as it was, so Resume picks up from there.
        if (playlist.localOnly) return null
        val mirrors = getPlaylistMirrors(localId)
        if (mirrors.isEmpty()) return null
        val storedTokens = syncPlaylistNwayDao.selectForLocal(localId).associateBy { it.providerId }
        val now = currentTimeMillis()

        // Gather each copy's TrackKeys (NOT yet unified). An unchanged copy reuses
        // the baseline's TrackKeys (no fetch). editedAt = detection-time (now) for
        // changed provider copies is a Phase 4 refinement (Spotify MAX(added_at) /
        // AM·LB last_modified); it only affects ORDER, not presence.
        val inputs = mutableListOf<ShadowCopyInput>()
        val localChanged = playlist.locallyModified || playlist.lastModified > baseline.baselineSyncedAt
        inputs.add(
            ShadowCopyInput(
                "local",
                nwayBaselineTrackKeys(playlistTrackDao.getByPlaylistIdSync(localId)),
                playlist.lastModified,
                localChanged,
            ),
        )
        for ((providerId, externalId) in mirrors) {
            val provider = providers.firstOrNull { it.id == providerId } ?: continue
            val listEntry = remoteLists[providerId]?.get(externalId)
            val storedToken = storedTokens[providerId]?.changeToken
            val changed = when {
                listEntry == null -> false // not in the owned list (deleted/unowned) — skip
                storedToken == NWAY_HELD_TOKEN -> true // re-check a held omission
                listEntry.snapshotId != null -> listEntry.snapshotId != storedToken
                else -> listEntry.trackCount != baseline.tracks.size
            }
            if (!changed) {
                inputs.add(ShadowCopyInput(providerId, baseline.tracks, now, changed = false))
                continue
            }
            val keys = provider.fetchPlaylistTracks(externalId).map {
                trackKeysOf(isrc = it.trackIsrc, recordingMbid = it.trackRecordingMbid, artist = it.trackArtist, title = it.trackTitle)
            }
            inputs.add(ShadowCopyInput(providerId, keys, now, changed = true))
        }

        // Cross-copy key unification (Phase 4): unify baseline + all copies so the
        // same song matches across services BEFORE the merge runs on the resulting
        // representative keys. This is what collapses the norm-/mbid- false-drops.
        val unified = unifyTrackKeys(listOf(baseline.tracks) + inputs.map { it.keys })
        val baselineRepr = unified[0]
        val copies = inputs.mapIndexed { i, c -> NwayCopyState(c.id, unified[i + 1], c.editedAt, c.changed) }

        val plan = computeNwayShadowPlan(baselineRepr, copies) ?: return null
        val dropFraction = nwayBaselineDropFraction(baselineRepr, plan.merged)
        val dropPercent = (dropFraction * 100).toInt()
        // Total-wipe floor only (matches propagation): "would abort" iff the merge
        // collapses a non-empty playlist to ZERO. Large non-empty drops propagate.
        val massChange = plan.merged.isEmpty() && baselineRepr.isNotEmpty()
        Log.d(
            TAG,
            "N-way SHADOW [${playlist.name}]: changed=${plan.changedCopyIds} → merged ${plan.merged.size} " +
                "track(s), wouldPush=${plan.wouldPushTo}, drop=$dropPercent%" +
                (if (massChange) " — TOTAL-WIPE, would abort" else "") +
                " [no push — shadow mode]",
        )
        return NwayShadowEntry(
            playlistName = playlist.name,
            localPlaylistId = localId,
            changedCopies = plan.changedCopyIds,
            mergedCount = plan.merged.size,
            wouldPushTo = plan.wouldPushTo,
            dropPercent = dropPercent,
            massChange = massChange,
        )
    }

    /** One copy's pre-unification TrackKeys + the actual [PlaylistTrack]s behind
     *  them (needed to resolve merged representative keys back to tracks for the
     *  push — Trap 1). For an unchanged copy [tracks] is empty (its keys reuse the
     *  baseline; it can still be a push target, but its current tracks aren't
     *  needed to build the merged list). */
    private data class PropagationCopyInput(
        val id: String,
        val tracks: List<PlaylistTrack>,
        val keys: List<TrackKeys>,
        val editedAt: Long,
        val changed: Boolean,
    )

    /**
     * N-way PROPAGATION (Phase 4) — the REAL writes. For every migrated playlist,
     * detect which copies changed, fetch only those, run the unify + 3-way merge,
     * then push the merged tracklist to every WRITABLE copy that lags it, capture
     * each provider's post-push token (echo suppression), and advance the
     * baseline so the next cycle detects every copy as unchanged.
     *
     * Gated on BOTH [SyncSettingsProvider.isNwayEnabled] and
     * [SyncSettingsProvider.isNwayPropagateEnabled] — inert (early return) unless
     * both are on. [dryRun] computes + logs the plan (and resolves the merged
     * tracks) but skips the actual provider writes — the on-device validation
     * step before real writes are enabled.
     *
     * Mirrors [runNwayShadowScan]'s cheap-detection structure (one paginated
     * list call per enabled provider; full-tracklist fetch only for a CHANGED
     * mirror) with the same CancellationException-rethrow + partial-fetch guard.
     */
    /**
     * Dev/recovery: wipe all N-way tracking state — every playlist's baseline
     * ancestor + per-provider change tokens — and clear the in-memory reports.
     * The next sync re-runs the migration bootstrap (re-seeds each baseline from
     * the current local tracklist) and re-detects from scratch. Used to recover a
     * playlist left in a bad state by the pre-fix executor (baseline advanced past
     * an unfilled mirror → stuck in mass-change-abort).
     *
     * NOTE: a clean re-seed re-fills an EMPTY mirror only when the merge sees it
     * as "lagging" (first-fill, baseline empty), not as a deletion — the deeper
     * "fill an empty mirror whose source already has content" case is part of the
     * deferred reconciliation redesign. For a stuck content-bearing playlist whose
     * mirrors are empty, deleting the empty mirror (or re-importing) is the
     * reliable recovery; the fixed hydration then fills it via the normal push.
     */
    suspend fun resetNwayState() {
        for (b in syncPlaylistBaselineDao.selectAll()) {
            syncPlaylistBaselineDao.deleteForLocal(b.localPlaylistId)
        }
        for (s in syncPlaylistNwayDao.selectAll()) {
            syncPlaylistNwayDao.deleteForLocal(s.localPlaylistId)
        }
        _nwayPropagationLog.value = emptyList()
        _nwayShadowLog.value = emptyList()
        Log.d(TAG, "N-way state reset — baselines + tokens cleared; next sync re-seeds")
    }

    suspend fun runNwayPropagation(dryRun: Boolean = false, force: Boolean = false) {
        // A DRY-RUN (preview only, no writes) needs just isNwayEnabled so the
        // user can validate the readout on their real library BEFORE arming
        // writes. REAL writes require the stricter isNwayPropagateEnabled too.
        // [force] bypasses the isNwayEnabled gate for the migration PREVIEW
        // ([previewMigration]) — the user is previewing what `new` would do while
        // still in `legacy`/`shadow`. Still dryRun ⇒ no writes.
        Log.d(TAG, "N-way PROPAGATE: run requested (dryRun=$dryRun, force=$force)")
        if (!force && !settingsStore.isNwayEnabled()) {
            Log.d(TAG, "N-way PROPAGATE: skipped — N-way not enabled")
            return
        }
        if (!dryRun && !settingsStore.isNwayPropagateEnabled()) {
            Log.d(TAG, "N-way PROPAGATE: skipped — real writes not enabled (enable the toggle, or use dry-run)")
            return
        }
        val baselines = syncPlaylistBaselineDao.selectAll()
        if (baselines.isEmpty()) {
            Log.d(TAG, "N-way PROPAGATE: no baselines yet — run a SYNC first so migration seeds them " +
                "(or you just tapped Reset state)")
            return
        }
        Log.d(TAG, "N-way PROPAGATE: ${baselines.size} baseline(s) to reconcile")
        val remoteLists = fetchEnabledProviderPlaylistLists()
        // ONE HydrationCoordinator per cycle — its per-cycle live-search budget +
        // cooldown span the whole run, so an un-findable ADD isn't re-searched per
        // playlist (see [newHydrationCoordinator]).
        val coordinator = newHydrationCoordinator()
        val entries = mutableListOf<NwayPropagationEntry>()
        for (baseline in baselines) {
            try {
                propagateReconcilePlaylist(baseline, remoteLists, coordinator, dryRun)?.let { entries.add(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Partial-fetch guard: a changed copy whose tracklist-fetch failed
                // aborts THIS playlist for the cycle — never push a partial/empty.
                Log.d(TAG, "N-way PROPAGATE: skipped '${baseline.localPlaylistId}' (${e.message})")
            }
        }
        _nwayPropagationLog.value = entries
    }

    /**
     * Dry-run reconcile for the legacy → N-way migration PREVIEW (#289 brick #5).
     * FORCES the reconcile even in `legacy`/`shadow` (the user is previewing what
     * `new` would do before flipping `sync_engine_mode`), seeds the N-way baselines
     * on-demand if needed, writes NOTHING, and shapes the result into a
     * [MigrationShadowOutput] for [summarizeMigrationPlan]. Each `would-push` entry
     * carries its per-target named add/remove tracks.
     */
    suspend fun previewMigration(): MigrationShadowOutput {
        // Phase-0 baseline seed (no-network, idempotent) so the preview has
        // baselines to reconcile even when the user is still on `legacy`.
        migrateAllPlaylistsToNway(force = true)
        runNwayPropagation(dryRun = true, force = true)
        val entries = _nwayPropagationLog.value
        return MigrationShadowOutput(
            results = entries.map {
                MigrationReconcileResult(
                    status = it.status,
                    localId = it.localPlaylistId,
                    displayName = it.playlistName,
                    perTarget = it.perTarget,
                )
            },
            cycles = syncPlaylistBaselineDao.selectAll().size,
            errors = emptyList(),
        )
    }

    /** One paginated playlist-list call per enabled provider → externalId map. */
    private suspend fun fetchEnabledProviderPlaylistLists(): Map<String, Map<String, SyncedPlaylist>> {
        val enabled = syncingProviders()
        val out = mutableMapOf<String, Map<String, SyncedPlaylist>>()
        for (provider in providers.filter { it.id in enabled }) {
            out[provider.id] = runCatching {
                provider.fetchPlaylists(null).associateBy { it.spotifyId }
            }.getOrElse { emptyMap() }
        }
        return out
    }

    /**
     * One [HydrationCoordinator] per propagation cycle. The per-cycle live-search
     * budget + the negative-cache cooldown span the WHOLE run, so an un-findable
     * ADD is searched at most a few times across the whole library, never once per
     * playlist per cycle (the death-spiral [hydrateMissingTrackIds] would cause).
     *
     * [HydrationCoordinator.persistRowId] additively backfills the freshly-resolved
     * native id onto the LOCAL `playlist_track` row (null-only COALESCE — never
     * overwrites a populated id), so subsequent cycles read the id off the row and
     * skip the search entirely. The track carries its own `playlistId` + `position`,
     * so no per-playlist closure rebind is needed — the per-cycle coordinator
     * persists to the right row directly. Column mapping mirrors [applyResolvedId].
     */
    private fun newHydrationCoordinator(): HydrationCoordinator =
        HydrationCoordinator(
            cache = trackProviderIdCacheDao,
            persistRowId = { track, providerId, nativeId ->
                when (providerId) {
                    SpotifySyncProvider.PROVIDER_ID -> playlistTrackDao.backfillResolverIds(
                        playlistId = track.playlistId,
                        position = track.position,
                        title = track.trackTitle,
                        artist = track.trackArtist,
                        spotifyId = nativeId.removePrefix("spotify:track:").takeIf { it.isNotBlank() },
                        spotifyUri = nativeId,
                        appleMusicId = null,
                        soundcloudId = null,
                        recordingMbid = null,
                    )
                    AppleMusicSyncProvider.PROVIDER_ID -> playlistTrackDao.backfillResolverIds(
                        playlistId = track.playlistId,
                        position = track.position,
                        title = track.trackTitle,
                        artist = track.trackArtist,
                        spotifyId = null,
                        spotifyUri = null,
                        appleMusicId = nativeId,
                        soundcloudId = null,
                        recordingMbid = null,
                    )
                    ListenBrainzSyncProvider.PROVIDER_ID -> playlistTrackDao.backfillResolverIds(
                        playlistId = track.playlistId,
                        position = track.position,
                        title = track.trackTitle,
                        artist = track.trackArtist,
                        spotifyId = null,
                        spotifyUri = null,
                        appleMusicId = null,
                        soundcloudId = null,
                        recordingMbid = nativeId,
                    )
                    else -> { /* unknown provider — cache-only, no row column to backfill */ }
                }
            },
        )

    /**
     * Run propagation for a SINGLE playlist (dev — scoped real-write validation
     * so the user can fill one playlist without firing the whole 141-baseline
     * run). Same gates as [runNwayPropagation]; updates that playlist's entry in
     * [nwayPropagationLog] in place.
     */
    suspend fun runNwayPropagationForPlaylist(localPlaylistId: String, dryRun: Boolean = false) {
        Log.d(TAG, "N-way PROPAGATE(single): run requested for $localPlaylistId (dryRun=$dryRun)")
        if (!settingsStore.isNwayEnabled()) return
        if (!dryRun && !settingsStore.isNwayPropagateEnabled()) {
            Log.d(TAG, "N-way PROPAGATE(single): skipped — real writes not enabled")
            return
        }
        val baseline = syncPlaylistBaselineDao.selectForLocal(localPlaylistId) ?: run {
            Log.d(TAG, "N-way PROPAGATE(single): no baseline for $localPlaylistId")
            return
        }
        val remoteLists = fetchEnabledProviderPlaylistLists()
        val coordinator = newHydrationCoordinator()
        val entry = try {
            propagateReconcilePlaylist(baseline, remoteLists, coordinator, dryRun)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "N-way PROPAGATE(single): skipped '$localPlaylistId' (${e.message})")
            null
        } ?: return
        val cur = _nwayPropagationLog.value
        _nwayPropagationLog.value =
            if (cur.any { it.localPlaylistId == localPlaylistId }) {
                cur.map { if (it.localPlaylistId == localPlaylistId) entry else it }
            } else {
                cur + entry
            }
    }

    /**
     * Pending-detection bridge for the merge augmentation: is the track behind
     * representative [representativeKey] PENDING (un-materialized) on [providerId]?
     *
     * The merge keyspace (representative keys) can be ISRC-tier, but the hydration
     * cache is keyed by [canonicalTrackKey] of a [PlaylistTrack] — which IGNORES
     * isrc (mbid→norm only) — so a representative key can't index the cache
     * directly. Bridge: representativeKey → [keyToTrack] (the concrete track) →
     * `canonicalTrackKey(track)` → `cache.select(thatKey, providerId)`.
     *
     * Cache-key collision residual (honest acknowledgement): because the cache key
     * is `canonicalTrackKey(track)` (mbid→norm, ISRC-ignored), two DISTINCT merge
     * representative keys that collapse to the same `norm-artist|title` (e.g. two
     * no-MBID recordings with identical artist|title) index the SAME cache row —
     * inheriting the accepted, fixture-pinned `norm`-tier collision residual that
     * `unifyTrackKeys`/`canonicalTrackKey` already document. The harm is bounded
     * (rare within a single playlist; never drops a present track via this path).
     *
     * PENDING (return true) = cache entry ABSENT, no fetch has ever SEEN the track
     * on this provider (`lastSeenAt` null), OR it is materialized but its absence
     * has NOT yet streak-escalated. The conservative SAFE default: without positive
     * evidence the provider ever held this track we must NOT let its absence drive a
     * deletion. A non-null `resolvedId` is NOT that evidence — it only proves the id
     * was found, and an add that resolved but never landed would otherwise escalate
     * into deleting the user's own track everywhere. Even a materialized track stays
     * protected until it has been omitted from
     * the provider's COMPLETE fetch for [MISSING_STREAK_THRESHOLD] consecutive cycles
     * (the missingStreak gate). A single transient complete-fetch omission (a region-
     * filtered, or silently-short-but-count-matching fetch) is NOT a deletion; only a
     * sustained absence is genuine deletion evidence → return false → delete-wins
     * drops it. A key with no resolvable track is treated as pending (never deleted).
     */
    private suspend fun isProviderPendingForKey(
        providerId: String,
        representativeKey: String,
        keyToTrack: Map<String, PlaylistTrack>,
    ): Boolean {
        val track = keyToTrack[representativeKey] ?: return true
        val cacheKey = canonicalTrackKey(track)
        val entry = trackProviderIdCacheDao.select(cacheKey, providerId) ?: return true
        if (entry.lastSeenAt == null) return true // never seen there → pending
        // Materialized: still PENDING (protected) until its absence streak-escalates.
        return entry.missingStreak < MISSING_STREAK_THRESHOLD
    }

    /**
     * True when a fetch has SEEN the track behind [representativeKey] on
     * [providerId] — it was materialized there, so an omission is counting toward
     * the missingStreak gate. While the streak builds, the reconcile HOLDS the key:
     * it stays in canonical but is not pushed back to that provider. Pushing it back
     * would make the next fetch see it again and reset the streak, so a deletion
     * there could never reach the threshold.
     */
    private suspend fun seenOnProvider(
        providerId: String,
        representativeKey: String,
        keyToTrack: Map<String, PlaylistTrack>,
    ): Boolean {
        val track = keyToTrack[representativeKey] ?: return false
        return trackProviderIdCacheDao.select(canonicalTrackKey(track), providerId)?.lastSeenAt != null
    }

    /**
     * True when a materialized track's absence has cleared the missingStreak gate
     * (>= [MISSING_STREAK_THRESHOLD] consecutive complete-fetch omissions) — its
     * absence is now genuine deletion evidence. Used by the authoritative-source
     * path (a churning pull-source's rotate-out only escalates past the gate).
     */
    private suspend fun streakEscalated(
        providerId: String,
        representativeKey: String,
        keyToTrack: Map<String, PlaylistTrack>,
    ): Boolean {
        val track = keyToTrack[representativeKey] ?: return false
        val cacheKey = canonicalTrackKey(track)
        val entry = trackProviderIdCacheDao.select(cacheKey, providerId) ?: return false
        if (entry.lastSeenAt == null) return false // never seen there → never a deletion
        return entry.missingStreak >= MISSING_STREAK_THRESHOLD
    }

    /**
     * Mark every [canonical] track the provider's remote holds as SEEN there. With
     * [reread] the remote is fetched again (the materialize just added tracks);
     * otherwise [remote] — the copy fetched before materializing — is used. A failed
     * re-read records nothing: unseen tracks stay pending, the safe direction.
     */
    private suspend fun recordCanonicalOnRemote(
        provider: SyncProvider,
        externalId: String,
        canonical: List<PlaylistTrack>,
        remote: List<PlaylistTrack>,
        reread: Boolean,
        now: Long,
    ) {
        val observed = if (!reread) remote else try {
            provider.fetchPlaylistTracks(externalId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "N-way PROPAGATE: ${provider.id} re-read after materialize failed (${e.message})")
            return
        }
        for ((track, nativeId) in canonicalTracksOnRemote(provider, canonical, observed)) {
            trackProviderIdCacheDao.recordPresent(canonicalTrackKey(track), provider.id, nativeId, now)
        }
    }

    private suspend fun propagateReconcilePlaylist(
        baseline: SyncPlaylistBaselineDao.Baseline,
        remoteLists: Map<String, Map<String, SyncedPlaylist>>,
        coordinator: HydrationCoordinator,
        dryRun: Boolean,
    ): NwayPropagationEntry? {
        val localId = baseline.localPlaylistId
        val playlist = playlistDao.getById(localId) ?: return null
        val mirrors = getPlaylistMirrors(localId)
        if (mirrors.isEmpty()) return null
        val storedTokens = syncPlaylistNwayDao.selectForLocal(localId).associateBy { it.providerId }
        val now = currentTimeMillis()

        // Gather each copy WITH its tracks (local always; CHANGED providers fetched;
        // unchanged providers reuse the baseline keys, no fetch, no tracks).
        val inputs = mutableListOf<PropagationCopyInput>()
        val localTracks = playlistTrackDao.getByPlaylistIdSync(localId).sortedBy { it.position }
        val localKeys = localTracks.map {
            trackKeysOf(isrc = it.trackIsrc, recordingMbid = it.trackRecordingMbid, artist = it.trackArtist, title = it.trackTitle)
        }
        val localChanged = playlist.locallyModified || playlist.lastModified > baseline.baselineSyncedAt
        inputs.add(PropagationCopyInput("local", localTracks, localKeys, playlist.lastModified, localChanged))

        for ((providerId, externalId) in mirrors) {
            val provider = providers.firstOrNull { it.id == providerId } ?: continue
            val listEntry = remoteLists[providerId]?.get(externalId)
            val storedToken = storedTokens[providerId]?.changeToken
            val changed = when {
                listEntry == null -> false // not in the owned list (deleted/unowned) — skip
                storedToken == NWAY_HELD_TOKEN -> true // re-check a held omission
                listEntry.snapshotId != null -> listEntry.snapshotId != storedToken
                else -> listEntry.trackCount != baseline.tracks.size
            }
            if (!changed) {
                inputs.add(PropagationCopyInput(providerId, emptyList(), baseline.tracks, now, changed = false))
                continue
            }
            val tracks = provider.fetchPlaylistTracks(externalId)
            // PARTIAL-FETCH FLOOR — the no-false-drop guard the empty-mirror rule is
            // only the collapse-to-zero SUBSET of. A CHANGED mirror whose fetch
            // returned FEWER rows than the provider's HONEST trackCount was TRUNCATED
            // (pagination cut-off, a throttled later page, a short 200) — NOT a
            // deletion. A truncated copy diffed as truth would union-remove the
            // missing tracks from the HEALTHY mirrors (a 3-of-5 Spotify fetch actively
            // removing 2 from the LB mirror). So a SHORT fetch (empty, OR length < the
            // honest trackCount) degrades to changed=false + keys=[] (no delete delta;
            // A9 still re-pushes the merge to it so it gets filled). Strict < so a
            // legit ADD that GROWS past baseline still flows through as a real change.
            // Applies to EVERY changed mirror including the authoritative source — a
            // truncated source can't manufacture an authoritative deletion. The
            // trackCount must be an authoritative count (Spotify tracks.total, LB/AM
            // full-list length), NOT one derived from the truncated page body.
            // (Mirrors desktop playlist-reconcile.js partial-fetch floor.)
            val expectedCount = listEntry?.trackCount
            val incomplete = tracks.isEmpty() || (expectedCount != null && tracks.size < expectedCount)
            if (incomplete && baseline.tracks.isNotEmpty()) {
                if (tracks.isNotEmpty()) {
                    Log.w(TAG, "N-way PROPAGATE [${playlist.name}]: $providerId PARTIAL fetch " +
                        "(${tracks.size}/$expectedCount) — fill target, NOT a deletion")
                } else {
                    Log.d(TAG, "N-way PROPAGATE [${playlist.name}]: $providerId mirror empty — fill target, not a deletion")
                }
                inputs.add(PropagationCopyInput(providerId, emptyList(), emptyList(), now, changed = false))
                continue
            }
            val keys = tracks.map {
                trackKeysOf(isrc = it.trackIsrc, recordingMbid = it.trackRecordingMbid, artist = it.trackArtist, title = it.trackTitle)
            }
            inputs.add(PropagationCopyInput(providerId, tracks, keys, now, changed = true))
        }

        // Cross-copy key unification (same as shadow) so the same song matches
        // across services before the merge runs on the representative keys.
        val unified = unifyTrackKeys(listOf(baseline.tracks) + inputs.map { it.keys })
        val baselineRepr = unified[0]
        val copies = inputs.mapIndexed { i, c -> NwayCopyState(c.id, unified[i + 1], c.editedAt, c.changed) }

        // Per-copy writability: only the canonical SOURCE copy (the id-prefix
        // provider) is gated on the playlist's `writable` flag — a followed
        // (read-only) source must not receive merged changes back. `local` and
        // every other (owned/collaborative) mirror stay writable. #269: this is
        // exactly what keeps followed playlists mirroring OUT but never back IN.
        val sourcePrefix = impliedPlaylistProvider(localId)
        val writableById = inputs.associate { c ->
            c.id to if (c.id != "local" && c.id == sourcePrefix) playlist.writable else true
        }

        // Trap 1 — resolve representative keys → tracks. Build keyToTrack from the
        // copies that carry real tracks (local FIRST so its richer metadata wins).
        // Built AHEAD of the presence vote + authority + augmentation so each can
        // bridge a representative key → its concrete track → the hydration cache
        // (the cache is keyed by canonicalTrackKey(track), which IGNORES isrc, so a
        // representative key — possibly isrc-tier — can't be looked up directly).
        val keyToTrack = linkedMapOf<String, PlaylistTrack>()
        // ISRC backfill map: the FIRST non-blank ISRC seen for a representative
        // key across ANY copy. keyToTrack prefers local (richer metadata) but
        // local DB rows carry no ISRC (it's transient), so without this the ISRC →
        // MusicBrainz `/isrc/` fallback can't fire for a track that also exists
        // locally. Spotify's freshly-fetched copy DOES carry external_ids.isrc, so
        // harvest it here and graft it onto the merged track below.
        val keyToIsrc = linkedMapOf<String, String>()
        inputs.forEachIndexed { i, c ->
            val reprKeys = unified[i + 1]
            c.tracks.forEachIndexed { j, t ->
                val key = reprKeys[j]
                if (key !in keyToTrack) keyToTrack[key] = t
                val isrc = t.trackIsrc
                if (!isrc.isNullOrBlank() && key !in keyToIsrc) keyToIsrc[key] = isrc
            }
        }

        // ── PRESENCE VOTE (missingStreak gate) ──────────────────────────────────
        // Every CHANGED (⇒ COMPLETE, post partial-fetch floor) provider copy is
        // fresh evidence of what that provider currently holds: reset the streak for
        // each baseline key it shows, step it for each it omits. Only complete
        // fetches vote, so a truncated/unchanged copy never moves a streak. This is
        // the persisted memory that lets a SINGLE transient complete-fetch omission
        // stay protected while a genuine deletion (omitted ≥ MISSING_STREAK_THRESHOLD
        // consecutive cycles) escalates. GATED OFF in shadow/dryRun: streak escalation
        // is a REAL-propagation mechanism and shadow must stay side-effect-free, so
        // while dryRun streaks never advance and a transiently-absent materialized
        // track is always protected. (Mirrors desktop A5.5.)
        // CRITICAL: never remove the !dryRun guard — shadow must not mutate the
        // production cache, or a preview run would falsely escalate streaks and
        // surface phantom deletes the next REAL cycle.
        // A shown track is recorded even with no cache entry yet (recordPresent
        // creates it): a track whose native id was already on the row never gets a
        // hydration entry, and without one its later omission could never count.
        if (!dryRun) {
            for ((i, copy) in copies.withIndex()) {
                if (copy.id == "local" || !copy.changed) continue
                val provider = providers.firstOrNull { it.id == copy.id } ?: continue
                val fetched = inputs[i].tracks
                val present = copy.keys.toSet()
                for ((j, k) in copy.keys.withIndex()) {
                    val track = keyToTrack[k] ?: continue
                    val nativeId = fetched.getOrNull(j)?.let { provider.nativeIdOf(it) }?.takeIf { it.isNotBlank() }
                    trackProviderIdCacheDao.recordPresent(canonicalTrackKey(track), copy.id, nativeId, now)
                }
                for (k in baselineRepr) {
                    if (k in present) continue
                    val track = keyToTrack[k] ?: continue
                    trackProviderIdCacheDao.recordMissing(canonicalTrackKey(track), copy.id)
                }
            }
        }

        // ── PULL-SOURCE AUTHORITY (Daily Brew / SiriusXMU rotate-out fix) ───────────
        // The authoritative PULL SOURCE has the authority to DROP a baseline track:
        // when a churning source (Spotify Daily Brew rotates ~40/day; hosted-XSPF
        // replaces daily) rotates a track OUT, that absence reads as a genuine
        // deletion — NOT re-added by the pending augmentation. Add-only mirrors
        // (Apple Music) still keep genuine catalog-gap tracks (augmentation stays ON).
        //
        //   • sync_playlist_source.providerId's copy is authoritative for an imported
        //     playlist (the source ROW, not the id-prefix — a cross-provider push
        //     mirror's prefix can differ from the real pull source).
        //   • the LOCAL copy is authoritative for a hosted-XSPF playlist (sourceUrl).
        //   • NONE for a local-authored multimaster playlist → augment all.
        //
        // Authority is granted ONLY when the source is REMOVAL-CAPABLE. An add-only
        // source (TrackRemoveMode.Unsupported) cannot legitimately "drop" a track.
        val pullSource = syncPlaylistSourceDao.selectForLocal(localId)
        val authoritativeCopyId: String? = when {
            pullSource != null -> {
                val sourceProvider = providers.firstOrNull { it.id == pullSource.providerId }
                if (sourceProvider != null &&
                    sourceProvider.features.trackRemoveMode != TrackRemoveMode.Unsupported
                ) pullSource.providerId else null
            }
            // A playlist kept updated from its link (#689): the link, so the local copy, is the truth.
            com.parachord.shared.playlist.playlistUpdateMode(playlist) == com.parachord.shared.playlist.PlaylistUpdateMode.AUTO -> "local"
            else -> null                            // local-authored multimaster — augment all
        }
        // Refinement A (desktop playlist-reconcile.js addOnlyPullSourceId): a pull
        // source that can't remove tracks (Apple Music) can never prove a deletion,
        // so its copy re-adds EVERY lacked key below, with no missingStreak gate —
        // otherwise a track it omits for two cycles would delete-win everywhere.
        val addOnlyPullSourceId: String? =
            pullSource?.providerId?.takeIf { authoritativeCopyId == null }

        // The baseline keys the AUTHORITATIVE copy itself dropped this cycle — these
        // must NEVER be re-augmented onto ANY copy (a source deletion is final).
        // Computed only when the authoritative copy is CHANGED (an unchanged copy
        // reuses baseline.tracks, so it dropped nothing).
        //
        // SINGLE-AUTHORITY (one-way mirror) → drops are IMMEDIATELY authoritative,
        // no streak gate. Three cases collapse here:
        //   • 'local'    — a hosted-XSPF source (in-process, never a truncated fetch);
        //   • !writable  — a FOLLOWED (read-only) provider source. A wrong drop
        //     SELF-HEALS next cycle (the source re-asserts the track), so the gate
        //     buys nothing but would lag/break a daily-rotating ALGORITHMIC playlist
        //     (a followed Daily Brew rotating ~40/day → the d81305c accumulation);
        //   • mirrorOnly — the user flagged an OWNED-but-dynamic playlist (e.g. a
        //     SmarterPlaylists-managed Daily Brew that Spotify reports as user-owned)
        //     as a one-way mirror in its Sync menu — the writability split alone can't
        //     tell it apart from a hand-curated owned playlist.
        // The streak gate (#277) therefore applies ONLY to an OWNED, non-mirror
        // provider source, where a single transient complete-fetch omission could lose
        // a user edit: it stays protected until the omission is sustained
        // ≥ MISSING_STREAK_THRESHOLD consecutive cycles.
        val authoritativeCopy = authoritativeCopyId?.let { aid ->
            copies.firstOrNull { it.id == aid }?.takeIf { it.changed }
        }
        val mirrorOnly = settingsStore.getPlaylistMirrorOnly(localId)
        val immediateAuthority = authoritativeCopyId == "local" || mirrorOnly || !playlist.writable
        val authoritativeDropped: Set<String> = if (authoritativeCopy == null) emptySet() else {
            val present = authoritativeCopy.keys.toSet()
            baselineRepr.filter { k ->
                k !in present &&
                    (immediateAuthority || streakEscalated(authoritativeCopyId!!, k, keyToTrack))
            }.toSet()
        }

        // ── PENDING-AWARE MERGE AUGMENTATION (catalog-gap phantom-deletion fix) ──
        // A track a provider couldn't MATERIALIZE (an un-hydratable ADD left PENDING)
        // is, to the merge, indistinguishable from one the user DELETED there —
        // delete-always-wins reads its absence as a deletion and drops it everywhere
        // (the P1b catalog-gap phantom deletion). The executor protects the WRITE, but
        // the MERGE runs UPSTREAM and would over-delete without this. So a CHANGED copy
        // that LACKS a baseline key gets it re-added unless the absence is GENUINE
        // deletion evidence:
        //   • AUTHORITATIVE source copy: re-add every lacked key EXCEPT those whose
        //     absence streak-escalated (authoritativeDropped) — a single transient
        //     omission doesn't drop, a sustained one finally does.
        //   • other mirrors: re-add a lacked key only if the source didn't drop it AND
        //     it's pending for this provider (never-materialized, OR materialized but
        //     not yet missing ≥ MISSING_STREAK_THRESHOLD consecutive complete fetches).
        //   • an add-only pull source: re-add every lacked key (Refinement A above).
        //   • a mirror of a ONE-WAY playlist: re-add every lacked key the source
        //     didn't drop — the mirror is restored, its omission never counts.
        //
        // HOLD: a re-added key the provider was SEEN holding is an omission the
        // streak is counting. It stays in canonical (protected everywhere else) but
        // is NOT materialized back onto that provider — see [heldByCopy] below.
        // A ONE-WAY playlist (hosted XSPF, followed source, user-flagged mirrorOnly)
        // takes no edits back from its mirrors: a mirror's omission is restored
        // from the source, never gated toward a deletion.
        val oneWay = immediateAuthority && (authoritativeCopyId != null || addOnlyPullSourceId != null)
        val heldByCopy = mutableMapOf<String, Set<String>>()
        val augmentedCopies = copies.map { copy ->
            if (copy.id == "local" || !copy.changed) return@map copy
            val present = copy.keys.toSet()
            val lacked = baselineRepr.filter { it !in present }
            if (lacked.isEmpty()) return@map copy
            // gated = these re-adds wait on the missingStreak gate, so the seen ones are HELD
            val (toReadd, gated) = when {
                copy.id == authoritativeCopyId -> lacked.filter { it !in authoritativeDropped } to !immediateAuthority
                copy.id == addOnlyPullSourceId -> lacked to false
                oneWay -> lacked.filter { it !in authoritativeDropped } to false
                else -> lacked.filter {
                    it !in authoritativeDropped && isProviderPendingForKey(copy.id, it, keyToTrack)
                } to true
            }
            if (gated) {
                val held = toReadd.filter { seenOnProvider(copy.id, it, keyToTrack) }.toSet()
                if (held.isNotEmpty()) heldByCopy[copy.id] = held
            }
            if (toReadd.isEmpty()) copy else copy.copy(keys = copy.keys + toReadd)
        }

        // The merge runs on the AUGMENTED copies (phantom deletes suppressed); the
        // resulting `merged` is canonical. A provider augmented to equal the
        // baseline may now contribute no delta (filtered from the merge) — its
        // genuine lag is recovered below from the UN-augmented copies, decoupling
        // the materialize-target decision from the merge.
        val plan = computeNwayPropagationPlan(baselineRepr, augmentedCopies, writableById)
        if (plan?.massChangeAbort == true) {
            // Total-wipe floor only: the merge collapsed a non-empty playlist to
            // ZERO. Large non-empty turnover is NOT blocked (propagate-all-changes).
            Log.d(TAG, "N-way PROPAGATE [${playlist.name}]: TOTAL-WIPE (merge → 0 tracks) — abort, no push")
            return NwayPropagationEntry(playlist.name, localId, plan.merged.size, plan.pushTargets, "total-wipe-abort")
        }

        // Canonical = the merge's output when there's a delta; otherwise the
        // baseline (a pending-only fill re-attempt converged the merge to baseline).
        val mergedRepr = plan?.merged ?: baselineRepr

        // MATERIALIZE TARGETS — decoupled from the merge. A WRITABLE copy is a
        // target iff its CURRENT (un-augmented) representative keys lag the
        // canonical: i.e. it's missing a canonical track (a pending fill to
        // re-attempt now the catalog may have recovered) OR it carries a track the
        // canonical dropped (a delete to propagate). Augmentation hides a pending
        // provider's lag from the merge's wouldPushTo; computing the lag from the
        // un-augmented keys recovers it so the executor re-attempts the fill. The
        // executor fetches each mirror's ACTUAL remote and diffs, so a converged
        // mirror no-ops and an un-findable add stays pending (coordinator cooldown).
        // A copy's target list is the canonical minus the keys HELD for it, so a
        // provider lagging only by a held key isn't a target at all.
        fun reprFor(copyId: String): List<String> =
            heldByCopy[copyId]?.let { held -> mergedRepr.filter { it !in held } } ?: mergedRepr
        val pushTargets = copies.filter { c ->
            val expected = reprFor(c.id)
            writableById[c.id] != false && (c.keys.toSet() != expected.toSet() || c.keys.size != expected.size)
        }.map { c -> c.id }

        // Held providers get the sentinel token so next cycle fetches them again and
        // the streak can grow (or reset). A provider that held keys last cycle but
        // holds none now, and isn't a push target (whose token the push loop
        // refreshes), gets the snapshot this cycle observed instead. Written before
        // the converged short-circuit, since a cycle that only holds returns there.
        if (!dryRun) {
            for (c in copies) {
                if (c.id == "local") continue
                if (!heldByCopy[c.id].isNullOrEmpty()) {
                    syncPlaylistNwayDao.upsert(localId, c.id, NWAY_HELD_TOKEN, now, now)
                } else if (storedTokens[c.id]?.changeToken == NWAY_HELD_TOKEN && c.changed && c.id !in pushTargets) {
                    val snapshot = mirrors[c.id]?.let { remoteLists[c.id]?.get(it)?.snapshotId }
                    syncPlaylistNwayDao.upsert(localId, c.id, snapshot, now, now)
                }
            }
        }

        // TRULY-CONVERGED SHORT-CIRCUIT — no merge delta AND no writable mirror
        // lags ⇒ idempotent no-op: don't fetch, don't materialize, don't advance.
        // (Keeps `idempotency ×2` green + avoids per-cycle fetches on a converged
        // playlist.) When the plan IS non-null there's a real delta; when a mirror
        // lags there's a pending fill / pending delete to apply — proceed in both.
        if (plan == null && pushTargets.all { it == "local" }) return null

        val resolved = mergedRepr.map { keyToTrack[it] }
        if (resolved.any { it == null }) {
            Log.d(TAG, "N-way PROPAGATE [${playlist.name}]: ${resolved.count { it == null }} merged " +
                "key(s) unresolved to a track — abort (never push a partial list)")
            return NwayPropagationEntry(playlist.name, localId, mergedRepr.size, pushTargets, "partial-abort")
        }
        val mergedTracks = mergedRepr.mapIndexed { idx, key ->
            val t = keyToTrack.getValue(key)
            // Graft the harvested ISRC (if the chosen track lacks one) so LB
            // hydration's /isrc/ fallback works during a mapper outage.
            t.copy(playlistId = localId, position = idx, trackIsrc = t.trackIsrc ?: keyToIsrc[key])
        }
        // The migration preview's view of one provider: the canonical minus its held
        // keys, so it doesn't list a held track as an add the real run won't make.
        fun canonicalFor(providerId: String): List<PlaylistTrack> =
            heldByCopy[providerId]?.let { held -> mergedTracks.filterIndexed { i, _ -> mergedRepr[i] !in held } }
                ?: mergedTracks

        if (dryRun) {
            // Per-target named diff for the migration preview (#289 brick #5). For
            // each writable REMOTE target, diff the canonical against the target's
            // CURRENT remote: a changed copy's tracks are already fetched; an
            // unchanged-but-lagging mirror is fetched FRESH so a removed track still
            // has a name. Drops "local" (not a provider mirror) + targets whose
            // effective diff is empty (so summarizeMigrationPlan counts them noop).
            val previewTargets = pushTargets.filter { it != "local" }.mapNotNull { tid ->
                val ext = mirrors[tid] ?: return@mapNotNull null
                val input = inputs.firstOrNull { it.id == tid }
                val provider = providers.firstOrNull { it.id == tid }
                // A FAILED fresh-fetch (429 / network) must NOT be read as an empty
                // remote — that fabricates a phantom "add" for EVERY canonical track
                // (#298: an LB rate-limit burst showed 649 spurious adds). On an
                // unknown remote, skip the target instead of diffing against [].
                val fetchRemote: (suspend (String) -> List<PlaylistTrack>)? =
                    provider?.let { p -> { e -> p.fetchPlaylistTracks(e) } }
                val remoteTracks = resolvePreviewRemoteTracks(
                    changedTracks = if (input != null && input.changed) input.tracks else null,
                    externalId = ext,
                    fetch = fetchRemote,
                ) ?: return@mapNotNull null
                buildMigrationPerTarget(tid, canonicalFor(tid), remoteTracks)
            }.filter { it.addTracks.isNotEmpty() || it.removeTracks.isNotEmpty() }
            Log.d(TAG, "N-way PROPAGATE (DRY-RUN) [${playlist.name}]: would push ${mergedTracks.size} " +
                "track(s) to $pushTargets [no write]")
            return NwayPropagationEntry(
                playlist.name, localId, mergedTracks.size, pushTargets, "would-push",
                perTarget = previewTargets,
            )
        }

        // ── PUSH (NON-DESTRUCTIVE INCREMENTAL MATERIALIZE) ──────────────
        // Apply the merged canonical to each WRITABLE target via the per-provider,
        // capability-dispatched [materializeToProvider]. Each target is independent
        // (an Apple-Music catalog miss never blocks ListenBrainz).
        //
        // Why this is whole-cycle-safe WITHOUT a coverage SKIP / fill-target marker
        // / replace-all (all of which this swap deletes): the executor's removes come
        // ONLY from a POSITIVE identity-diff (a REMOTE track absent from canonical),
        // so a track the provider can't hydrate is left a PENDING ADD — the remote
        // keeps everything else, never shrinks. A catalog gap is therefore inherently
        // non-destructive every cycle; the baseline can advance unconditionally
        // (materialization completeness is tracked PER-TRACK via the diff + the
        // hydration cache, not via pinning the whole-playlist baseline). The
        // coordinator's per-cycle budget + cooldown keep an un-findable ADD from
        // re-searching every cycle.
        var added = 0
        var removed = 0
        var pendingAdds = 0
        var unsupportedRemoves = 0
        val pushedTo = mutableListOf<String>()
        for (targetId in pushTargets) {
            if (targetId == "local") { pushedTo.add("local"); continue }
            val provider = providers.firstOrNull { it.id == targetId } ?: continue
            val externalId = mirrors[targetId] ?: continue
            // Each target is materialized in its OWN try/catch so ONE provider's
            // failure (e.g. Apple Music HTTP 400 when its mirror is stale/404) only
            // skips THAT provider — the others (LB, Spotify) still materialize. The
            // comment above ("an Apple-Music catalog miss never blocks ListenBrainz")
            // is true for coverage MISSES via the non-destructive diff; this guard
            // extends the same isolation to thrown EXCEPTIONS. A thrown provider is
            // left un-materialized = it lags canonical next cycle (the hydration cache
            // has no confirmed entry ⇒ its missing tracks read as PENDING, not a
            // deletion), so it's safely retried and the baseline can still advance.
            try {
                val remote = provider.fetchPlaylistTracks(externalId)
                // The diff runs against the FULL canonical, so a held track the user
                // put back in the meantime is never removed; a held track only has its
                // ADD suppressed (it counts as pending while its streak builds).
                val heldCacheKeys = heldByCopy[targetId].orEmpty()
                    .mapNotNull { k -> keyToTrack[k]?.let { canonicalTrackKey(it) } }.toSet()
                val res = materializeToProvider(
                    provider = provider,
                    externalId = externalId,
                    canonical = mergedTracks,
                    remote = remote,
                    resolveNativeId = { track ->
                        if (canonicalTrackKey(track) in heldCacheKeys) null else coordinator.resolve(provider, track)
                    },
                )
                added += res.added
                removed += res.removed
                pendingAdds += res.pendingAdds
                unsupportedRemoves += res.unsupportedRemoves
                // Record what the provider now holds, so a later removal there can
                // count toward the missingStreak gate. When something was added, re-read
                // the remote: a resolved id is not proof the add landed.
                recordCanonicalOnRemote(provider, externalId, mergedTracks, remote, reread = res.added > 0, now = now)
                // Refresh the per-provider change token for echo suppression. A snapshot
                // provider (Spotify/AM) returns its fresh token; a snapshot-less provider
                // (LB) returns null → next-cycle detection falls back to trackCount, which
                // now equals the merged size → no re-detect. On a fetch failure here we
                // leave the old token; the next cycle re-detects and re-materializes
                // (idempotent — the diff yields no ops once converged).
                // A provider with HELD keys keeps the NWAY_HELD_TOKEN written above, so
                // the next cycle fetches it again and the omission's streak can grow (or reset).
                if (heldByCopy[targetId].isNullOrEmpty()) {
                    val token = runCatching { provider.getPlaylistSnapshotId(externalId) }.getOrNull()
                    syncPlaylistNwayDao.upsert(localId, provider.id, token, now, now)
                }
                pushedTo.add(provider.id)
                Log.d(TAG, "N-way PROPAGATE [${playlist.name}]: ${provider.id} materialized " +
                    "+$added/-$removed (pending $pendingAdds, unsupported-remove $unsupportedRemoves)")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "N-way PROPAGATE [${playlist.name}]: ${provider.id} materialize " +
                    "failed — skipping this provider, others continue", e)
                // SELF-HEAL: a materialize failure CAN mean the remote mirror was
                // deleted on the provider's side (Apple Music returns HTTP 400/404
                // on a stale/404 mirror, and the per-provider isolation above just
                // skips it — so the dead link would persist forever and that
                // provider stays permanently empty for this playlist). If — and ONLY
                // if — it's confirmed gone, clear the dead link + N-way token so the
                // next sync's create-or-link path mints a fresh mirror. Clearing a
                // live one would make a duplicate, so it takes the same checks as
                // every other removal: absent from the list this run fetched, a 404,
                // and a listed playlist that answers (a failed list confirms nothing).
                val mirrorGone = externalId in confirmedGoneMirrors(
                    provider, setOf(externalId), remoteLists[provider.id].orEmpty().values,
                )
                if (mirrorGone) {
                    Log.w(TAG, "N-way PROPAGATE [${playlist.name}]: ${provider.id} mirror " +
                        "$externalId is GONE (404) — clearing dead link for recreation next sync")
                    syncPlaylistLinkDao.deleteForLink(localId, provider.id)
                    syncPlaylistNwayDao.deleteForLink(localId, provider.id)
                }
            }
        }

        // Persist the merged list to the LOCAL rows. mergedTracks was built before
        // materialize, so this OVERWRITES the ids the coordinator just backfilled
        // (persistRowId); they carry forward through the hydration cache, not the
        // row. One consequence: an LB hit never lands an MBID on the row here, so
        // the row's cache key can't drift norm- → mbid- mid-life. If this ever
        // keeps the backfilled ids, carry the cache entries across too
        // (TrackProviderIdCacheDao.copyEntriesToKey, as hydrateMissingTrackIds does).
        playlistTrackDao.replaceAll(localId, mergedTracks)

        // Advance the baseline + clear locallyModified EVERY cycle. Decoupled from
        // any "all covered" gate (deleted): the executor is non-destructive, so a
        // catalog gap leaves the provider holding a coverable subset with the missing
        // track tracked as a PENDING ADD (re-attempted, budget-permitting, next cycle
        // via the hydration cache) — never a phantom deletion when the baseline
        // advances. Pinning the baseline is no longer how completeness is enforced.
        syncPlaylistBaselineDao.upsert(localId, nwayBaselineTrackKeys(mergedTracks), now)
        playlistDao.clearLocallyModified(localId)
        return NwayPropagationEntry(
            playlist.name, localId, mergedTracks.size, pushedTo, "pushed",
            pendingAdds = pendingAdds, unsupportedRemoves = unsupportedRemoves,
        )
    }

    private suspend fun syncPlaylists(
        settings: SyncSettings,
        onProgress: (SyncProgress) -> Unit,
        providerFilter: String? = null,
    ): TypeSyncResult {
        val providerId = SpotifySyncProvider.PROVIDER_ID
        var added = 0
        var updated = 0
        var unchanged = 0

        // Reset the per-sync hydration-search budget (#300): bounds total track-id
        // lookups this sync so a mass re-hydration (healing many empty LB mirrors)
        // can't flood MusicBrainz. The rest defer to next sync (misses uncached).
        hydrationBudgetMutex.withLock {
            hydrationBudgetRemaining = hydrationBudgetPerSync
            heldPushes.clear()
        }

        // Idempotent startup migration: make sure any playlist that already
        // has a `spotifyId` set has a matching row in `sync_playlist_link`.
        // Cheap (single query + conditional upsert) and guarantees the
        // durable map is populated even if older syncs wrote `spotifyId`
        // without writing a link. Mirrors desktop's
        // migrateSyncLinksFromPlaylists (main.js).
        migrateLinksFromPlaylists()

        // One-time idempotent cleanup: the N-way swap deleted the
        // NWAY_FILL_PENDING_ACTION="nway-fill" writer, but stale 'nway-fill'
        // values linger in sync_playlist_link.pendingAction on real installs.
        // The legacy push (`pushPlaylistsForProvider`) skips any non-null
        // pendingAction, so a stale marker permanently strands the playlist
        // (never syncs while N-way real-writes are default-OFF). Null them out.
        syncPlaylistLinkDao.clearStaleNwayFillMarkers()

        // Sibling backfill for the per-playlist pull-source table. Any
        // `spotify-<externalId>` playlist row from a prior import that
        // predates Phase 1's `sync_playlist_source` table gets a
        // `syncedFrom` row so future pull cycles have a stable key beyond
        // the id-prefix convention.
        migrateSourceFromPlaylists(db, syncPlaylistSourceDao)

        // Heal `spotify-*` / `applemusic-*` rows whose
        // `sync_playlist_source.providerId` doesn't match the id prefix.
        // Mirrors desktop's `healImportedSyncedFromMismatch` (runs in
        // main.js alongside migrateSyncLinksFromPlaylists). Cross-
        // platform invariant: when one client has a sync bug that flips
        // a Spotify-imported playlist's syncedFrom to applemusic, the
        // OTHER client's launch must silently restore it. Without this
        // on Android, an Android regression corrupts a fleet and only
        // desktop heals.
        //
        // Runs AFTER migrateSourceFromPlaylists so the backfill has
        // populated any missing rows from `spotifyId`, and BEFORE
        // migrateMergeCrossProviderDuplicates so the dedup pass sees
        // the corrected providerId values.
        healImportedSyncedFromMismatch(
            playlistDao,
            syncPlaylistSourceDao,
            syncPlaylistLinkDao,
        )
        removeLinkImportPullSources(syncPlaylistSourceDao)

        // N-way migration bootstrap (Phase 2) — gated on isNwayEnabled (OFF by
        // default → inert). Seeds the baseline + per-provider state for every
        // synced playlist the first time N-way activates. Runs AFTER the
        // link/source migrations so mirrors are resolved; read-only vs providers
        // (the normalize push is deferred to the propagation phase).
        migrateAllPlaylistsToNway()

        // N-way SHADOW MODE (Phase 3) is dev-triggered ON DEMAND via
        // [runNwayShadowScan] — NOT run inline here. Per-sync shadow would add a
        // playlist-list fetch (and, pre-fix, a per-playlist tracklist fetch) to
        // every background sync; keeping it on-demand means routine syncs pay
        // nothing for it. Phase 4 integrates real propagation into the sync.

        // One-shot cleanup for installs that pre-date the cross-provider
        // pull-path name-match (commit ef5a3c2). Walks all playlist
        // rows, finds duplicates by name across providers, merges them
        // into a single canonical row. Runs at most once per install.
        migrateMergeCrossProviderDuplicates()

        // Self-healing trackCount reconciliation. Earlier AM pulls
        // inserted Playlist rows with trackCount=0 (AM's library
        // playlist response always carries 0; the field doesn't exist
        // on the response). Later pulls would only update trackCount
        // via pullPlaylist (which runs on snapshot mismatch). Steady-
        // state matched-snapshot rows therefore display "0 tracks" in
        // the playlist list even when playlist_tracks actually has
        // rows. Cheap to run every cycle — single SQL pass over the
        // playlists table joined with the playlist_tracks counts.
        reconcileTrackCounts()

        // Self-healing AM artwork URL repair. Earlier AM pulls stored
        // raw `{w}x{h}` placeholder URLs from Apple's response; Coil
        // can't fetch those, so playlist mosaics never generated
        // (because the per-track artwork URLs they composed from
        // weren't fetchable). Now resolveArtworkUrl substitutes
        // 600x600 at write time, but existing rows still carry the
        // raw placeholders. Fix them in place — cheap and idempotent.
        repairAppleMusicArtworkPlaceholders()

        // `new`-mode mutual-exclusion guard (parachord#911 / mobile#289 brick #3).
        // In `new` the N-way reconcile is the SOLE playlist authority, so the
        // LEGACY playlist push / create / import below MUST stand down — otherwise
        // both engines write the shared remotes AND the local playlist state at
        // once. Scoped to PLAYLIST sync only: library/collection sync (tracks /
        // albums / artists) runs elsewhere and is unaffected. The idempotent
        // heals / migrations + the N-way baseline seed above run in EVERY mode
        // (shared local-state maintenance N-way also relies on). INERT in
        // `legacy` / `shadow`: legacyPlaylistSyncEnabled is true there, so we fall
        // through to the full legacy block below UNCHANGED — the existing
        // SyncEngine integration tests (which run in legacy mode) prove it.
        if (!SyncEngineMode.legacyPlaylistSyncEnabled(settingsStore.getSyncEngineMode())) {
            if (providerFilter == null) runNwayPropagation()
            return TypeSyncResult(added = added, updated = updated, unchanged = unchanged)
        }

        // ── Spotify pull (inline; predates the per-provider helper) ──
        // Spotify's pull still runs inline rather than through
        // `pullPlaylistsForProvider`; it no longer deletes anything remote
        // (the old by-name duplicate cleanup that lived after it was removed,
        // #684). When Spotify has opted out
        // of the playlists axis (per-provider opt-in via the wizard),
        // skip the fetch entirely — the push and non-Spotify-pull loops
        // below have their own per-axis gates.
        // Gate the Spotify pull on the enabled set too (not just the axis) — a
        // connected-but-not-enabled Spotify must not pull playlists. The removal
        // cleanup below is ALSO gated on this flag: skipping the fetch leaves
        // `remotePlaylists` empty, and an empty remote must NOT be read as
        // "everything was deleted remotely" (that would wipe the user's Spotify
        // playlist rows).
        val spotifyPlaylistsEnabled = SpotifySyncProvider.PROVIDER_ID in syncingProviders()
            && providerHasAxis(SpotifySyncProvider.PROVIDER_ID, "playlists")
            && (providerFilter == null || providerFilter == SpotifySyncProvider.PROVIDER_ID)
        val remotePlaylists = if (spotifyPlaylistsEnabled) {
            spotifyProvider.fetchPlaylists { current, total ->
                onProgress(SyncProgress(SyncPhase.PLAYLISTS, current, total, "Fetching playlists..."))
            }
        } else emptyList()

        // #269 self-heal: refresh writable for EVERY pulled Spotify playlist. The
        // per-playlist reconcile below only sets writable on the create path and
        // skips unchanged existing rows — so a followed playlist (writable=false)
        // would otherwise keep its stale default writable=1 and keep mirroring.
        // Cheap targeted update; runs even on a no-op sync.
        for (remote in remotePlaylists) {
            val existing = playlistDao.getBySpotifyId(remote.spotifyId)
            if (existing != null && existing.writable != remote.entity.writable) {
                playlistDao.setWritable(existing.id, remote.entity.writable)
                Log.d(TAG, "#269: refreshed writable=${remote.entity.writable} for '${existing.name}'")
            }
        }

        // Pull allowlist (per-provider) + per-playlist channel override. The
        // override is authoritative for a given playlist; otherwise the allowlist
        // (empty = import all) applies.
        val spotifyAllow = settingsStore.getPullPlaylists(SpotifySyncProvider.PROVIDER_ID)
        // A remote whose playlist was deleted here is never pulled again (#894),
        // whatever the override or the allowlist says.
        val suppressedSpotify = settingsStore.getSuppressedPlaylists()
        val selectedRemote = remotePlaylists.filter {
            if (PlaylistSuppression.isSuppressed(suppressedSpotify, providerId, it.spotifyId)) return@filter false
            val override = settingsStore.getPlaylistChannels("spotify-${it.spotifyId}")
            if (override != null) SpotifySyncProvider.PROVIDER_ID in override
            else spotifyAllow.isEmpty() || it.spotifyId in spotifyAllow
        }

        val localSources = syncSourceDao.getByProvider(providerId, "playlist")
        val localByExternalId = localSources.associateBy { it.externalId }

        for ((index, remote) in selectedRemote.withIndex()) {
            // Before any playlist is read: an edit saved later is after this time.
            val checkedAt = currentTimeMillis()
            onProgress(SyncProgress(
                SyncPhase.PLAYLISTS,
                index + 1,
                selectedRemote.size,
                "Syncing playlist: ${remote.entity.name}",
            ))
            val existingSource = localByExternalId[remote.spotifyId]

            if (existingSource == null) {
                val now = currentTimeMillis()
                // Check if a playlist with this spotifyId already exists under a
                // different primary key (e.g. pushed local playlist or import).
                // If so, merge into the existing entry to avoid duplicates.
                var existingBySpotifyId = playlistDao.getBySpotifyId(remote.spotifyId)

                // A copy of a local playlist (the source rule), else the
                // cross-provider name match: if Spotify's pull sees "Workout
                // 2024" with no Spotify-side sync_source and an AM-pulled local
                // row has that name, link Spotify to it instead of creating a
                // duplicate `spotify-X` next to `applemusic-Y`
                // ([findPulledPlaylistMatch]).
                if (existingBySpotifyId == null) {
                    existingBySpotifyId = findPulledPlaylistMatch(remote, providerId)
                }
                val targetId = existingBySpotifyId?.id ?: remote.entity.id

                // Per-playlist channel override on the MATCHED local row, as the
                // other providers' pull checks it: the upfront `selectedRemote`
                // filter keys the override on the would-be id (`spotify-<id>`),
                // which misses a playlist matched under another id (a
                // `listenbrainz-*` row, a pushed `local-*` row). Spotify turned
                // off for it in the playlist's Sync menu means no link here.
                if (existingBySpotifyId != null && existingBySpotifyId.id != remote.entity.id) {
                    val ov = settingsStore.getPlaylistChannels(existingBySpotifyId.id)
                    if (ov != null && providerId !in ov) {
                        Log.d(TAG, "Pull skip: '${existingBySpotifyId.name}' channel override excludes $providerId")
                        continue
                    }
                }

                // Phase 3 — cross-provider syncedFrom preservation.
                // If the local row we're matching already has a `syncedFrom`
                // pointing at a DIFFERENT provider, this match fired because
                // the local is a push target for the current provider — its
                // pull source is elsewhere. Don't clobber syncedFrom and
                // don't refetch tracks (the source provider is authoritative).
                // Only the sync_playlist_link's syncedAt advances. Without
                // this guard, the original pull-source provider would see the
                // local as a new playlist on its next sync and create a
                // duplicate remote.
                //
                // **Hosted-XSPF preservation (bugfix Apr 2026):** hosted XSPF
                // playlists are *also* push-mirror targets — the XSPF URL is
                // canonical (poller-driven), and Spotify/AM remotes are
                // downstream mirrors via the auto-push filter. They mark
                // canonicality with `sourceUrl != null` instead of a
                // `sync_playlist_source` row, so the existing pull-source
                // check missed them. Without this guard, the import path
                // matched the hosted-XSPF local row by name (because the
                // pushed Spotify/AM mirror has the same name), then deleted
                // the local row + tracks and re-inserted using the remote's
                // entity (sourceUrl=null, often 0 tracks if the push
                // hadn't hydrated track IDs yet). Result: hosted playlist
                // disappears, replaced by an empty `spotify-*` / `applemusic-*`
                // row with no `🌐 Hosted` chip.
                val existingPullSource = if (existingBySpotifyId != null) {
                    syncPlaylistSourceDao.selectForLocal(existingBySpotifyId.id)
                } else null
                val isCrossProviderPushMirror = existingPullSource != null
                    && existingPullSource.providerId != providerId
                val isHostedXspf = existingBySpotifyId?.sourceUrl != null
                // A copy made from this playlist whose tracks never arrived: empty, so
                // importing it would replace the playlist with nothing. The push loop
                // fills it.
                if (existingBySpotifyId != null &&
                    syncPlaylistLinkDao.selectForLink(existingBySpotifyId.id, providerId)?.syncedAt == NEVER_SENT
                ) {
                    Log.d(TAG, "Pull skip: '${remote.entity.name}' on $providerId is a copy still waiting for its tracks")
                    unchanged++
                    continue
                }
                val preserveLocal = isCrossProviderPushMirror || isHostedXspf

                if (existingBySpotifyId != null && existingBySpotifyId.id != remote.entity.id && !preserveLocal) {
                    // Remove the old entry's tracks — they'll be replaced below
                    playlistTrackDao.deleteByPlaylistId(existingBySpotifyId.id)
                    playlistDao.delete(existingBySpotifyId)
                    // Clean up any orphaned sync source for the old ID
                    syncSourceDao.deleteAllForItem(existingBySpotifyId.id, "playlist")
                }

                if (preserveLocal) {
                    // Preserve the existing local row + tracks + sourceUrl /
                    // syncedFrom. Just record that we synced with this
                    // provider as a push mirror by updating
                    // sync_playlist_link.syncedAt.
                    val mirrorReason = when {
                        isHostedXspf -> "sourceUrl=${existingBySpotifyId!!.sourceUrl}"
                        else -> "syncedFrom=${existingPullSource!!.providerId}"
                    }
                    Log.d(TAG, "Cross-provider push mirror for ${existingBySpotifyId!!.id}: " +
                        "$mirrorReason; preserving local tracks")
                    syncPlaylistLinkDao.upsertWithSnapshot(
                        localPlaylistId = existingBySpotifyId.id,
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        snapshotId = remote.snapshotId,
                        syncedAt = copySyncTime(existingBySpotifyId, providerId, checkedAt),
                    )
                    syncSourceDao.insert(SyncSource(
                        itemId = existingBySpotifyId.id,
                        itemType = "playlist",
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        syncedAt = currentTimeMillis(),
                    ))
                    unchanged++
                    continue
                }

                playlistDao.insert(remote.entity.copy(
                    id = targetId,
                    createdAt = existingBySpotifyId?.createdAt ?: now,
                    updatedAt = now,
                    lastModified = now,
                ))
                val tracks = spotifyProvider.fetchPlaylistTracks(remote.spotifyId)
                val remappedTracks = if (targetId != remote.entity.id) {
                    tracks.map { it.copy(playlistId = targetId) }
                } else {
                    tracks
                }
                playlistTrackDao.replaceAll(targetId, remappedTracks)
                syncSourceDao.insert(SyncSource(
                    itemId = targetId,
                    itemType = "playlist",
                    providerId = providerId,
                    externalId = remote.spotifyId,
                    syncedAt = currentTimeMillis(),
                ))
                // Standard pull-source path: record syncedFrom for this
                // provider so subsequent imports recognize it as own source
                // (and Phase 4's AM-import branch correctly identifies us
                // as a cross-provider push mirror at that point).
                syncPlaylistSourceDao.upsert(
                    localPlaylistId = targetId,
                    providerId = providerId,
                    externalId = remote.spotifyId,
                    snapshotId = remote.snapshotId,
                    ownerId = null,
                    syncedAt = currentTimeMillis(),
                )
                added++
            } else {
                // Read before the playlist, so an edit saved while it's checked is
                // still newer than the source's `syncedAt` (hasRealLocalEdits).
                val localPlaylist = playlistDao.getById(existingSource.itemId)
                if (localPlaylist == null) {
                    unchanged++
                    continue
                }

                // Cross-provider push-mirror guard, as in
                // pullPlaylistsForProvider's UPDATE branch. A Spotify playlist
                // linked to a local row whose pull source is another provider
                // (a ListenBrainz or Apple Music playlist matched by name on
                // the first sync) is a mirror: never pullPlaylist over it. The
                // CREATE branch already kept such a row, but the playlist's
                // legacy snapshotId is never Spotify's, so the next sync took
                // the snapshot branch below and replaced the playlist's tracks
                // with the Spotify copy's: a new mirror holding only the
                // tracks found on Spotify, or none (seen on a Pixel, Nov 2026).
                val pullSource = syncPlaylistSourceDao.selectForLocal(localPlaylist.id)
                if (pullSource != null && pullSource.providerId != providerId) {
                    syncPlaylistLinkDao.upsertWithSnapshot(
                        localPlaylistId = localPlaylist.id,
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        snapshotId = remote.snapshotId,
                        syncedAt = copySyncTime(localPlaylist, providerId, checkedAt),
                    )
                    syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                    // The push loop leaves out a playlist that already has a Spotify
                    // id, so an edit reaches its Spotify copy from here.
                    if (settings.pushLocalPlaylists && remote.isOwned && copyNeedsPush(localPlaylist, providerId) &&
                        providerId in effectivePlaylistChannels(localPlaylist.id) &&
                        playlistTrackDao.getByPlaylistIdSync(localPlaylist.id).isNotEmpty()
                    ) {
                        pushPlaylist(localPlaylist, spotifyProvider)
                        updated++
                        continue
                    }
                    unchanged++
                    continue
                }

                val remoteSnapshotId = remote.snapshotId
                val localSnapshotId = localPlaylist.snapshotId
                val localModified = localPlaylist.locallyModified
                val isHosted = localPlaylist.sourceUrl != null

                // Self-heal for "Spotify-sourced playlist with 0 actual
                // tracks" (Daily Brew, Daily Mix, etc. that AM clobbered
                // before the cross-provider push-mirror guard landed).
                // Force a refetch from Spotify even if snapshot matches
                // — Spotify is the canonical source, and we trust it to
                // give us non-empty tracks.
                // A cross-provider pull source returned above, so the pull
                // source here is Spotify or none.
                val ownPullSource = true
                val localTrackCount = playlistTrackDao.getByPlaylistIdSync(localPlaylist.id).size
                val needsTrackRecovery = ownPullSource && localTrackCount == 0
                    && remote.trackCount > 0

                when {
                    // Hosted XSPF: XSPF is canonical. Only push (when the
                    // poller flipped locallyModified); never pull, because the
                    // next poll tick would revert any pulled Spotify state
                    // within 5 minutes anyway. Desktop parity.
                    isHosted && localModified && localPlaylist.lastModified > existingSource.syncedAt -> {
                        pushPlaylist(localPlaylist, spotifyProvider)
                        updated++
                    }
                    isHosted -> {
                        syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                        unchanged++
                    }
                    // An edit made here that the source doesn't have goes to the source,
                    // and is never pulled over, however many syncs ago it was made
                    // (#693). The `locallyModified` flag isn't asked: a pull sets it to
                    // carry the pulled tracks to the other mirrors (rule 1), and pushing
                    // those back re-sent the whole list, which Apple Music can only
                    // append (#802). An unflagged playlist with no tracks here is the
                    // recovery case below, not an edit.
                    hasRealLocalEdits(localPlaylist, existingSource, remote) &&
                        (localModified || !needsTrackRecovery) -> {
                        pushPlaylist(localPlaylist, spotifyProvider)
                        updated++
                    }
                    remoteSnapshotId != localSnapshotId || needsTrackRecovery -> {
                        if (needsTrackRecovery) {
                            Log.d(TAG, "Self-heal: Spotify playlist " +
                                "'${localPlaylist.name}' has 0 local tracks (remote=" +
                                "${remote.trackCount}); forcing refetch despite snapshot match")
                        }
                        pullPlaylist(localPlaylist, remote)
                        updated++
                    }
                    else -> {
                        refreshSourceCover(localPlaylist, remote.entity.artworkUrl)
                        syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                        unchanged++
                    }
                }
            }
        }

        // #884 step 3: a copy that should be the source takes over.
        if (spotifyPlaylistsEnabled) reconcileCopies(spotifyProvider, remotePlaylists)

        // ── Phase 4.5: per-provider push loop ────────────────────────
        // Iterate every enabled SyncProvider; for each, push the
        // playlists eligible for that provider (see `isPushCandidate`)
        // through the three-layer dedup + create-or-link logic.
        //
        // Spotify's existing behavior is preserved exactly — same
        // candidate filter (local-* and hosted-XSPF), same dedup, same
        // post-push row update. Apple Music adds a second iteration
        // when the user has it enabled in `enabled_sync_providers`;
        // for AM the candidate set ALSO includes Spotify-imported
        // playlists since the Phase 3 syncedFrom guard correctly skips
        // any playlist whose pull source matches the current push
        // target (Spotify-imported playlists' source IS Spotify, so
        // Spotify push skips them; AM push doesn't, so they propagate
        // into AM as expected).
        if (settings.pushLocalPlaylists) {
            val enabledProviderIds = syncingProviders()
            val enabledProviders = providers.filter {
                it.id in enabledProviderIds && (providerFilter == null || providerFilter == it.id)
            }
            for (provider in enabledProviders) {
                // Per-provider axis opt-in — skip push for providers that
                // didn't enable the playlists axis in their wizard.
                if (!providerHasAxis(provider.id, "playlists")) continue
                // Spotify already loaded `remotePlaylists` above; reuse it for
                // Spotify and fetch fresh for any other provider.
                val providerRemote = if (provider.id == SpotifySyncProvider.PROVIDER_ID) {
                    remotePlaylists
                } else {
                    try {
                        _syncPhase.value = "playlists · ${provider.id} fetch-remote"
                        provider.fetchPlaylists(null)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to fetch ${provider.id} playlists for push pass", e)
                        continue
                    }
                }
                val pushed = pushPlaylistsForProvider(
                    provider = provider,
                    remotePlaylists = providerRemote,
                )
                added += pushed
            }
        }

        // Handle remote removals — ONLY when the Spotify pull actually ran. If
        // Spotify is connected but not enabled (or the playlists axis is off),
        // `remotePlaylists`/`selectedRemote` are empty by design, and treating
        // that empty list as the source of truth would detach every Spotify
        // playlist. Skip the cleanup entirely in that case.
        // Suspected against the full `remotePlaylists`, NOT `selectedRemote`: a
        // merely-deselected-but-present playlist stays (deselection is handled by
        // the picker's keep/remove prompt), as in the non-Spotify helper.
        if (spotifyPlaylistsEnabled) {
            val goneIds = confirmedGoneMirrors(
                spotifyProvider, localSources.mapNotNull { it.externalId }.toSet(), remotePlaylists,
            )
            keepPlaylistsWithGoneSource(spotifyProvider, localSources, goneIds)
        }

        // ── Phase 5: pull from non-Spotify enabled providers ─────────
        // The Spotify pull above is left inline because it's coupled
        // with the dedup-cleanup migration block (one-time Spotify-only
        // fix). Other providers (Apple Music today; Tidal-style future
        // ones) run through the helper, which mirrors the Spotify
        // import/cleanup body but parameterized on `provider`.
        val enabledProviderIds = syncingProviders()
        val nonSpotifyProviders = providers.filter {
            it.id in enabledProviderIds && it.id != SpotifySyncProvider.PROVIDER_ID
                && (providerFilter == null || providerFilter == it.id)
        }
        for (provider in nonSpotifyProviders) {
            if (!providerHasAxis(provider.id, "playlists")) continue
            val pullResult = pullPlaylistsForProvider(provider, onProgress)
            added += pullResult.added
            updated += pullResult.updated
            unchanged += pullResult.unchanged
        }

        // Phase 3 — Fix 4 (multi-provider mirror propagation):
        // Clear `locallyModified` for any playlist whose relevant mirrors
        // are all caught up. `relevantMirrors` excludes the source
        // provider — the push loop never targets it (Fix 3 guard) so its
        // syncedAt would never advance and would strand the flag forever.
        // Phase 5 generalizes to all enabled providers (was Spotify-only).
        clearLocallyModifiedFlags(enabledProviderIds)

        // N-way PROPAGATION (Phase 4) — runs AFTER the normal pull/push so it sees
        // the freshest local + remote state and reconciles any remaining
        // cross-provider divergence the single-source push loop can't (e.g. an
        // edit pulled in via Spotify that must mirror OUT to Apple Music + LB).
        // Internally gated on isNwayEnabled() && isNwayPropagateEnabled() — a no-op
        // (early return) unless the user has armed real writes. Echo-suppressed
        // (post-push token + advanced baseline) so it never re-pushes a converged
        // playlist on the next cycle. Per-playlist pushes are sequential and go
        // through the gated SpotifyClient (150ms inter-request gap + concurrency
        // cap), so a many-playlist cycle is naturally staggered against the
        // account-wide rate limit. Skipped on a provider-filtered partial sync.
        if (providerFilter == null) {
            runNwayPropagation()
        }

        return TypeSyncResult(added = added, updated = updated, unchanged = unchanged)
    }

    /**
     * Phase 5 — generic per-provider pull branch. Fetches the provider's
     * remote playlists, runs the import-or-update flow with the cross-
     * provider `syncedFrom` preservation guard, and cleans up sources
     * for remotes that have been deselected or deleted upstream.
     *
     * Mirrors the inline Spotify pull body in [syncPlaylists] but
     * parameterized on `provider` and stripped of the one-time dedup-
     * cleanup migration (Spotify-only by design).
     */
    private suspend fun pullPlaylistsForProvider(
        provider: com.parachord.shared.sync.SyncProvider,
        onProgress: (SyncProgress) -> Unit,
    ): TypeSyncResult {
        val providerId = provider.id
        var added = 0
        var updated = 0
        var unchanged = 0

        val remotePlaylists = try {
            provider.fetchPlaylists { current, total ->
                onProgress(SyncProgress(SyncPhase.PLAYLISTS, current, total, "Fetching ${provider.displayName} playlists..."))
            }.also {
                // Library fetch succeeded — AM is reconnected; clear any banner.
                if (providerId == "applemusic") _appleMusicReauthRequired.value = false
            }
        } catch (e: AppleMusicReauthRequiredException) {
            // Stale Music-User-Token. Don't silently show "0 playlists" — surface a
            // "Reconnect Apple Music" banner via the StateFlow.
            Log.e(TAG, "Apple Music reauth required (playlists) — surfacing reconnect banner", e)
            _appleMusicReauthRequired.value = true
            return TypeSyncResult()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch playlists from ${provider.displayName}", e)
            return TypeSyncResult()
        }

        // Per-provider PULL allowlist (the user's "which of my <provider>
        // playlists to sync" choice). EMPTY = import all. The IMPORT loop uses
        // the filtered list; the REMOVAL cleanup below intentionally uses the
        // FULL `remotePlaylists` so a merely-deselected (but still-remote)
        // playlist is NOT auto-deleted here — the picker's keep/remove prompt
        // handles deselection explicitly (detach to keep, delete to remove).
        val pullAllow = settingsStore.getPullPlaylists(providerId)
        val suppressed = settingsStore.getSuppressedPlaylists()
        suspend fun pullable(remote: SyncedPlaylist): Boolean {
            // A remote whose playlist was deleted here is never pulled again (#894).
            if (PlaylistSuppression.isSuppressed(suppressed, providerId, remote.spotifyId)) return false
            val override = settingsStore.getPlaylistChannels("$providerId-${remote.spotifyId}")
            return if (override != null) providerId in override
            else pullAllow.isEmpty() || remote.spotifyId in pullAllow
        }

        val localSources = syncSourceDao.getByProvider(providerId, "playlist")
        val localByExternalId = localSources.associateBy { it.externalId }

        // Playlists we pull from this provider that its list left out.
        // Apple Music's library list omits some playlists that still exist,
        // so they were never refreshed (one stayed at its June contents, its
        // tracks without Apple Music ids). Fetch each by id and handle it like
        // a listed one; a null answer leaves it to the removal probe below.
        val listedIds = remotePlaylists.map { it.spotifyId }.toSet()
        val unlisted = localSources.mapNotNull { source ->
            val externalId = source.externalId ?: return@mapNotNull null
            if (externalId in listedIds) return@mapNotNull null
            if (syncPlaylistSourceDao.selectForLocal(source.itemId)?.providerId != providerId) return@mapNotNull null
            provider.fetchPlaylist(externalId, knownName = playlistDao.getById(source.itemId)?.name)?.also {
                Log.d(TAG, "Pull: ${provider.displayName} list left out '${it.entity.name}'; fetched it by id")
            }
        }
        val importPlaylists = (remotePlaylists + unlisted).filter { pullable(it) }

        for ((index, remote) in importPlaylists.withIndex()) {
            // Before any playlist is read: an edit saved later is after this time.
            val checkedAt = currentTimeMillis()
            _syncPhase.value = "playlists · $providerId pull ${index + 1}/${importPlaylists.size}"
            onProgress(SyncProgress(
                SyncPhase.PLAYLISTS,
                index + 1,
                importPlaylists.size,
                "Syncing ${provider.displayName} playlist: ${remote.entity.name}",
            ))
            val existingSource = localByExternalId[remote.spotifyId]

            if (existingSource == null) {
                val now = currentTimeMillis()
                // The "merge into existing" path here used playlist.spotifyId
                // for Spotify; for other providers there's no equivalent
                // scalar — the link table is the lookup.
                var existingByLink = syncPlaylistLinkDao.selectByExternalId(providerId, remote.spotifyId)
                var existingLocalPlaylist = existingByLink?.let { playlistDao.getById(it.localPlaylistId) }

                // A copy of a local playlist (the source rule), else the
                // cross-provider name match ([findPulledPlaylistMatch]). When
                // neither the sync_source nor sync_playlist_link rows have
                // anything for (this-provider, this-external-id), check whether
                // an existing local row from a DIFFERENT provider has
                // the same playlist name. If so, treat it as a cross-
                // provider push mirror — link this provider's remote
                // to the existing local and preserve the original
                // tracks. Without this fallback, syncing the same
                // playlist on both Spotify and AM produces two local
                // rows ("Workout 2024" appearing twice).
                if (existingLocalPlaylist == null) {
                    existingLocalPlaylist = findPulledPlaylistMatch(remote, providerId)
                }
                val targetId = existingLocalPlaylist?.id ?: remote.entity.id

                // Per-playlist channel override on the MATCHED local row. The
                // upfront `importPlaylists` filter keys the override on the
                // would-be id (`<provider>-<remoteId>`), which MISSES a
                // cross-mirrored playlist whose local row has a DIFFERENT id
                // (e.g. a Spotify-imported `spotify-X` row that's also on LB —
                // the LB pull's would-be id is `listenbrainz-<mbid>`). Re-check
                // against the resolved local id so turning a provider off in the
                // playlist Sync menu actually stops the re-link/re-import here.
                if (existingLocalPlaylist != null) {
                    val ov = settingsStore.getPlaylistChannels(existingLocalPlaylist.id)
                    if (ov != null && providerId !in ov) {
                        Log.d(TAG, "Pull skip: '${existingLocalPlaylist.name}' channel override excludes $providerId")
                        continue
                    }
                }

                // Phase 3 — cross-provider syncedFrom preservation:
                // if the local row's pull source points at a DIFFERENT
                // provider, this match fired because we're a push mirror
                // for that local. Don't refetch tracks; only update the
                // link's syncedAt + sync_source row.
                //
                // **Hosted-XSPF preservation (bugfix Apr 2026):** see the
                // matching guard in the inline Spotify pull above for the
                // full rationale. Hosted-XSPF playlists mark canonicality
                // with `sourceUrl != null` rather than a sync_playlist_source
                // row, so the existing pull-source check alone missed them
                // and the AM/Tidal/etc. import path was clobbering them
                // identically to the Spotify path.
                val existingPullSource = if (existingLocalPlaylist != null) {
                    syncPlaylistSourceDao.selectForLocal(existingLocalPlaylist.id)
                } else null
                val isCrossProviderPushMirror = existingPullSource != null
                    && existingPullSource.providerId != providerId
                val isHostedXspf = existingLocalPlaylist?.sourceUrl != null
                // A copy made from this playlist whose tracks never arrived: empty, so
                // importing it would replace the playlist with nothing. The push loop
                // fills it.
                if (existingLocalPlaylist != null &&
                    syncPlaylistLinkDao.selectForLink(existingLocalPlaylist.id, providerId)?.syncedAt == NEVER_SENT
                ) {
                    Log.d(TAG, "Pull skip: '${remote.entity.name}' on $providerId is a copy still waiting for its tracks")
                    unchanged++
                    continue
                }
                val preserveLocal = isCrossProviderPushMirror || isHostedXspf

                if (existingLocalPlaylist != null && existingLocalPlaylist.id != remote.entity.id && !preserveLocal) {
                    playlistTrackDao.deleteByPlaylistId(existingLocalPlaylist.id)
                    playlistDao.delete(existingLocalPlaylist)
                    syncSourceDao.deleteAllForItem(existingLocalPlaylist.id, "playlist")
                }

                if (preserveLocal) {
                    val mirrorReason = when {
                        isHostedXspf -> "sourceUrl=${existingLocalPlaylist!!.sourceUrl}"
                        else -> "syncedFrom=${existingPullSource!!.providerId}"
                    }
                    Log.d(TAG, "Cross-provider push mirror for ${existingLocalPlaylist!!.id}: " +
                        "$mirrorReason; preserving local tracks")
                    syncPlaylistLinkDao.upsertWithSnapshot(
                        localPlaylistId = existingLocalPlaylist.id,
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        snapshotId = remote.snapshotId,
                        syncedAt = copySyncTime(existingLocalPlaylist, providerId, checkedAt),
                    )
                    syncSourceDao.insert(SyncSource(
                        itemId = existingLocalPlaylist.id,
                        itemType = "playlist",
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        syncedAt = currentTimeMillis(),
                    ))
                    unchanged++
                    continue
                }

                val tracks = try {
                    provider.fetchPlaylistTracks(remote.spotifyId)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to fetch tracks for ${provider.displayName} playlist ${remote.spotifyId}", e)
                    emptyList()
                }
                // Insert with the real trackCount from the fetched tracks.
                // AM's playlist response always carries trackCount=0
                // (the field isn't on the library endpoint), so without
                // this override every AM-pulled playlist would show
                // "0 tracks" in the UI even when tracks were fetched
                // successfully.
                playlistDao.insert(remote.entity.copy(
                    id = targetId,
                    createdAt = existingLocalPlaylist?.createdAt ?: now,
                    updatedAt = now,
                    lastModified = now,
                    trackCount = tracks.size,
                ))
                val remappedTracks = if (targetId != remote.entity.id) {
                    tracks.map { it.copy(playlistId = targetId) }
                } else {
                    tracks
                }
                playlistTrackDao.replaceAll(targetId, remappedTracks)
                syncSourceDao.insert(SyncSource(
                    itemId = targetId,
                    itemType = "playlist",
                    providerId = providerId,
                    externalId = remote.spotifyId,
                    syncedAt = currentTimeMillis(),
                ))
                syncPlaylistSourceDao.upsert(
                    localPlaylistId = targetId,
                    providerId = providerId,
                    externalId = remote.spotifyId,
                    snapshotId = remote.snapshotId,
                    ownerId = null,
                    syncedAt = currentTimeMillis(),
                )
                syncPlaylistLinkDao.upsertWithSnapshot(
                    localPlaylistId = targetId,
                    providerId = providerId,
                    externalId = remote.spotifyId,
                    snapshotId = remote.snapshotId,
                )
                added++
            } else {
                // Read before the playlist, so an edit saved while it's checked is
                // still newer than the source's `syncedAt` (hasRealLocalEdits).
                val localPlaylist = playlistDao.getById(existingSource.itemId)
                if (localPlaylist == null) {
                    unchanged++
                    continue
                }

                // Cross-provider push-mirror guard. The CREATE branch
                // already has this guard (line ~1178); the UPDATE branch
                // didn't, which let AM destructively pullPlaylist over a
                // Spotify-pulled keeper after the dedup migration moved
                // AM's sync_source onto it. Symptom: 79-track Spotify
                // playlist gets clobbered with AM's empty track list,
                // artwork swaps to AM's stock art, etc.
                //
                // Rule: if the local row's syncedFrom points at a
                // DIFFERENT provider, we are a push mirror — only
                // refresh the link's snapshotId + syncedAt, NEVER call
                // pullPlaylist (which deletes + reinserts tracks).
                val pullSource = syncPlaylistSourceDao.selectForLocal(localPlaylist.id)
                val isCrossProviderPushMirror = pullSource != null
                    && pullSource.providerId != providerId
                if (isCrossProviderPushMirror) {
                    syncPlaylistLinkDao.upsertWithSnapshot(
                        localPlaylistId = localPlaylist.id,
                        providerId = providerId,
                        externalId = remote.spotifyId,
                        snapshotId = remote.snapshotId,
                        syncedAt = copySyncTime(localPlaylist, providerId, checkedAt),
                    )
                    syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                    unchanged++
                    continue
                }

                // Per-provider snapshot: read from the link table (NOT
                // from playlist.snapshotId, which is the Spotify-only
                // legacy scalar).
                val link = syncPlaylistLinkDao.selectForLink(localPlaylist.id, providerId)
                val remoteSnapshotId = remote.snapshotId
                val localSnapshotId = link?.snapshotId
                val localModified = localPlaylist.locallyModified
                val isHosted = localPlaylist.sourceUrl != null

                // Self-heal for "playlist with 0 tracks" — if the
                // local has zero tracks AND we're its pull source
                // (i.e. NOT a cross-provider push mirror — that case
                // already returned above), force a refetch even if
                // the snapshot matches. Fixes the case where an
                // earlier sync stored the snapshot but persisted 0
                // tracks (Apple's library-tracks endpoint is flaky
                // for some playlists; the fetchPlaylistTracks
                // ?include=tracks fallback runs only when actually
                // called, not for cached-empty rows).
                val localTrackCount = playlistTrackDao.getByPlaylistIdSync(localPlaylist.id).size
                val ownPullSource = pullSource?.providerId == providerId
                val needsTrackRecovery = ownPullSource && localTrackCount == 0

                when {
                    isHosted && localModified && localPlaylist.lastModified > existingSource.syncedAt -> {
                        pushPlaylist(localPlaylist, provider)
                        updated++
                    }
                    isHosted -> {
                        syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                        unchanged++
                    }
                    // An edit made here that the source doesn't have goes to the source,
                    // and is never pulled over, however many syncs ago it was made
                    // (#693). The `locallyModified` flag isn't asked: a pull sets it to
                    // carry the pulled tracks to the other mirrors (rule 1), and pushing
                    // those back re-sent the whole list, which Apple Music can only
                    // append (#802). An unflagged playlist with no tracks here is the
                    // recovery case below, not an edit.
                    hasRealLocalEdits(localPlaylist, existingSource, remote) &&
                        (localModified || !needsTrackRecovery) -> {
                        pushPlaylist(localPlaylist, provider)
                        updated++
                    }
                    // Receive a changed remote (e.g. edited on desktop, pushed to
                    // LB). Snapshot/last-modified is the primary signal; a
                    // track-count difference is a cheap, robust fallback so a
                    // remote edit is caught even if the timestamp were stale.
                    // `remote.trackCount > 0` guards providers that don't report
                    // a real count (Apple Music's library list always returns 0)
                    // — they fall back to the snapshot check only.
                    remoteSnapshotId != localSnapshotId || needsTrackRecovery ||
                        (remote.trackCount > 0 && remote.trackCount != localTrackCount) -> {
                        if (needsTrackRecovery) {
                            Log.d(TAG, "Self-heal: ${provider.id} playlist " +
                                "'${localPlaylist.name}' has 0 local tracks; " +
                                "forcing refetch despite snapshot match")
                        }
                        pullPlaylist(localPlaylist, remote, provider)
                        updated++
                    }
                    else -> {
                        if (ownPullSource) refreshSourceCover(localPlaylist, remote.entity.artworkUrl)
                        syncSourceDao.insert(existingSource.copy(syncedAt = checkedAt))
                        unchanged++
                    }
                }
            }
        }

        // Sources deleted on the service, as in the Spotify path: confirmed gone,
        // never just missing from the list, and the playlist stays here.
        val fetchedById = unlisted.map { it.spotifyId }.toSet()
        val goneIds = confirmedGoneMirrors(
            provider, localSources.mapNotNull { it.externalId }.toSet(), remotePlaylists, fetchedById,
        )
        keepPlaylistsWithGoneSource(provider, localSources, goneIds)

        // Stale-mirror-CHIP cleanup (companion to the source cleanup above + the push
        // detach): a SURVIVING playlist that still shows a chip for this provider
        // whose remote is confirmed-gone (404) gets just the chip dropped (channel
        // override), NOT the playlist. Covers id-prefix-derived (`listenbrainz-*`) /
        // N-way-source chips the row removal never reaches. Reuses the list and
        // the goneIds already checked above (no extra fetch, no re-probe).
        reconcileStaleMirrorChips(provider, remotePlaylists, fetchedById, goneIds)

        // #884 step 3: a copy that should be the source takes over.
        reconcileCopies(provider, remotePlaylists)

        return TypeSyncResult(added = added, updated = updated, unchanged = unchanged)
    }

    /**
     * Whether a playlist was edited here since its source last had the same tracks,
     * desktop's `hasRealLocalEdits` (`sync-engine/auto-pull.js`). Read from times
     * alone, never the `locallyModified` flag, which answers a different question
     * (do the other mirrors need a push?) both ways: a pull sets it, and the push
     * loop and [clearLocallyModifiedFlags] clear it once the mirrors have the edit,
     * whether or not the source took it (#693). A pull and a push to the source
     * stamp `syncedAt` no earlier than the edit they carried, and nothing else
     * moves it past an edit, so the edit keeps counting until the source has it.
     *
     * Never for a playlist the service itself owns ([SyncedPlaylist.sourceOnly]):
     * an edit can't reach it, so its own version always wins, as on desktop.
     */
    private fun hasRealLocalEdits(playlist: Playlist, source: SyncSource, remote: SyncedPlaylist): Boolean =
        !remote.sourceOnly && playlist.lastModified > source.syncedAt

    /**
     * Sweep `locallyModified` playlists and clear the flag iff every
     * relevant push mirror's `syncedAt` has advanced past the row's
     * `lastModified`. Relevant mirrors are the enabled providers that
     * have a `sync_playlist_link` row for this playlist, EXCLUDING the
     * pull source (since the push loop's Fix 3 guard never pushes back
     * to source). When `relevantMirrors` is empty (e.g. source-only
     * playlists), the flag clears immediately.
     *
     * Mirrors desktop's post-push clear logic (app.js L5916+).
     */
    private suspend fun clearLocallyModifiedFlags(enabledProviders: Set<String>) {
        val candidates = playlistDao.getLocallyModified()
        val held = hydrationBudgetMutex.withLock { heldPushes.map { it.substringBefore('|') }.toSet() }
        for (playlist in candidates) {
            // A push held for unmatched tracks (#807) hasn't reached its mirror,
            // however recent the link's sync time is: keep the flag for the next sync.
            if (playlist.id in held) continue
            val sourceProvider = syncPlaylistSourceDao.selectForLocal(playlist.id)?.providerId
            val mirrors = syncPlaylistLinkDao.selectForLocal(playlist.id)
            val relevantMirrors = mirrors.filter { link ->
                link.providerId in enabledProviders && link.providerId != sourceProvider
            }
            if (relevantMirrors.isEmpty()) {
                playlistDao.clearLocallyModified(playlist.id)
                continue
            }
            val allCaught = relevantMirrors.all { it.syncedAt >= playlist.lastModified }
            if (allCaught) playlistDao.clearLocallyModified(playlist.id)
        }
    }

    /**
     * Phase 4.5 — generic per-provider push branch. Iterates the
     * provider-aware candidates, runs three-layer dedup against the
     * provider's owned remote playlists, creates or links each one,
     * pushes the tracks (filtered to those that have the relevant
     * external ID), and records both the durable
     * `sync_playlist_link` row and the legacy `sync_source` row.
     *
     * Spotify-specific scalars (`playlists.spotifyId`,
     * `playlists.snapshotId`) are written ONLY when pushing to
     * Spotify — for any other provider, the link table is the
     * single source of truth (per Decision 5).
     *
     * Returns the number of new pushes (newly-linked or freshly
     * created remotes).
     */
    private suspend fun pushPlaylistsForProvider(
        provider: com.parachord.shared.sync.SyncProvider,
        remotePlaylists: List<SyncedPlaylist>,
    ): Int {
        val providerId = provider.id
        var added = 0
        // ListenBrainz circuit breaker (#291, desktop parachord#942): after
        // LB_PUSH_BREAKER_FAILURES consecutive failed pushes, stop this run's
        // LB push instead of grinding through every playlist against a rate
        // limit or outage. A success resets it; a 404 (deleted on LB) is a
        // real answer, not a failure.
        val breaker = providerId == ListenBrainzSyncProvider.PROVIDER_ID
        var consecutiveFailures = 0

        // A playlist is pushed to [providerId] when it's type-eligible
        // ([isPushCandidate]) AND the provider is in its EFFECTIVE channels (see
        // [shouldPushToProvider]): an explicit per-playlist override, OR an existing
        // mirror LINK, OR the provider's mode-default push selection. Reading the
        // LINK — not just the override/selection — is #300: a row already mirrored to
        // LB but lacking an explicit override (the picker keeps the link as truth and
        // writes no override on a no-op) was silently dropped from the push.
        // ListenBrainz still defaults to a NONE selection, so a fresh install with no
        // LB links never pushes to LB (candidates empty → whole push short-circuits).
        val allPlaylists = playlistDao.getAllSync()
        // Kept local only (#898, desktop's push loops): the links stay, nothing is sent.
        val candidates = allPlaylists.filter {
            it.name.isNotBlank() && !it.localOnly && shouldPushToProvider(it, providerId)
        }

        val remoteById = remotePlaylists.associateBy { it.spotifyId }
        // A suppressed remote belongs to a playlist deleted here (#894): a
        // same-named playlist makes its own copy rather than taking it over
        // (desktop's create gateway, parachord#1721).
        val suppressedHere = settingsStore.getSuppressedPlaylists()
        val ownedRemoteByName = remotePlaylists
            .filter { it.isOwned && !PlaylistSuppression.isSuppressed(suppressedHere, providerId, it.spotifyId) }
            .groupBy { it.entity.name.trim().lowercase() }

        // Pre-fetch each candidate's link once: reused by the mass-floor pre-pass
        // below AND by the per-playlist dedup loop (so the link is read once, not
        // twice).
        val linksByPlaylistId = candidates.associate {
            it.id to syncPlaylistLinkDao.selectForLink(it.id, providerId)
        }

        // Dead-mirror DETACH mass-floor (push-path companion to
        // confirmedGoneMirrors' bail). On a partial/truncated provider fetch where
        // many candidates are all mirrored to THIS provider, every link looks stale
        // (absent from remoteById), and each would be asked about one by one
        // through the rate-limit gate — a slow probe-storm. If an implausible number of links are absent
        // at once, that's almost certainly a partial fetch: skip the dead-mirror
        // probe/detach entirely for this push pass (keep all links, don't probe).
        // The normal id-link / Layer-3 dedup still runs; only the dead-mirror branch
        // is gated. Under-removing is always safer than detaching live mirrors.
        val suspectedDeadLinks = candidates.count {
            val link = linksByPlaylistId[it.id]
            link != null && link.externalId !in remoteById
        }
        val goneLinkIds = if (suspectedDeadLinks > DEAD_MIRROR_MASS_FLOOR) {
            Log.w(TAG, "dead-mirror push: $providerId — $suspectedDeadLinks candidate link(s) absent from fetch (> floor $DEAD_MIRROR_MASS_FLOOR); treating as a partial fetch, skipping detach-probe")
            emptySet()
        } else {
            // Only links the loop below would act on: a playlist's pull source is
            // never pushed, and the pull pass checks those.
            val toCheck = candidates.mapNotNull { candidate ->
                linksByPlaylistId[candidate.id]?.takeIf {
                    it.pendingAction == null && it.externalId !in remoteById &&
                        syncPlaylistSourceDao.selectForLocal(candidate.id)?.providerId != providerId
                }?.externalId
            }.toSet()
            confirmedGoneMirrors(provider, toCheck, remotePlaylists)
        }

        for ((pIdx, playlist) in candidates.withIndex()) {
            _syncPhase.value = "playlists · $providerId push ${pIdx + 1}/${candidates.size}"
            if (hydrationBudgetMutex.withLock { "${playlist.id}|$providerId" in heldPushes }) continue
            try {
                // Phase 3 — Fix 3 + pendingAction skip. Nothing writes
                // "remote-deleted" and no screen reads it: a dead mirror is
                // detached below instead, and this skip runs before that probe,
                // so a flagged mirror would never detach (#527). Lift the link
                // lookup here so the dedup-Layer-1 block below can reuse it
                // without a second query.
                val link = linksByPlaylistId[playlist.id]
                if (link?.pendingAction != null) {
                    Log.d(TAG, "Skipping push for ${playlist.id} on $providerId — pendingAction=${link.pendingAction}")
                    continue
                }

                // Phase 3 — Fix 3: provider-scoped `syncedFrom` guard.
                // Only skip when the CURRENT push target equals the
                // playlist's pull source — never blanket-skip on
                // `syncedFrom != null`. A Spotify-imported playlist
                // must remain pushable to Apple Music.
                val pullSource = syncPlaylistSourceDao.selectForLocal(playlist.id)
                if (pullSource?.providerId == providerId) {
                    Log.d(TAG, "Skipping push for ${playlist.id} on $providerId — its pull source")
                    continue
                }

                // Three-layer dedup — mirrors desktop's
                // sync:create-playlist IPC handler. Each layer yields an
                // `existing` remote we can link to instead of creating a
                // duplicate. Stop at the first hit; fall through to
                // create only if all three miss.

                // Layer 1: durable sync_playlist_link map.
                var existing: SyncedPlaylist? = null
                var matchSource = ""
                if (link != null) {
                    val fromLink = remoteById[link.externalId]
                    if (fromLink != null && fromLink.isOwned) {
                        existing = fromLink
                        matchSource = "id-link"
                    } else {
                        // The stored mirror isn't in the just-fetched remote list.
                        // Absence is NOT proof of deletion (the fetch may have been
                        // partial), and blindly clearing the link here makes Layer 3
                        // re-create a DUPLICATE. Only one confirmed gone above is acted on.
                        if (link.externalId !in goneLinkIds) {
                            Log.d(TAG, "Link $providerId:${link.externalId} for ${playlist.id} absent from fetch but not confirmed gone — keeping link, skipping push")
                            continue
                        }
                        // Confirmed gone: DETACH this dead mirror instead of re-creating
                        // it, so the chip disappears (both platforms) and this loop won't
                        // recreate it; the user re-enables it in the Sync menu.
                        detachMirror(playlist.id, providerId)
                        Log.w(TAG, "dead-mirror detach: '${playlist.name}' $providerId mirror ${link.externalId} confirmed 404 — channel override excludes $providerId, link dropped")
                        continue
                    }
                }

                // Cheap unchanged short-circuit — Spotify / Apple Music ONLY.
                // An already-linked, unmodified playlist has nothing to push, so
                // skip the hydrate + replace. (Spotify also short-circuits
                // structurally via its spotifyId==null candidate filter; AM's
                // append-only PUT degradation makes a blind re-push actively
                // harmful — it APPENDS duplicates — so both must keep this skip.)
                //
                // ListenBrainz is DELIBERATELY EXCLUDED (#300). For LB the link's
                // EXISTENCE is NOT proof the mirror is in sync: a push that created
                // the link but failed to materialize tracks — an empty add (0
                // hydrated MBIDs) or a >100-track add that 400'd on LB's per-call
                // cap — leaves the mirror EMPTY behind a live, "synced-looking"
                // link. Skipping it here stranded it empty forever (College Daze,
                // Springadingding, Starred, Huff'n Duster, …). LB instead falls
                // through to the rule-6 remote-tracklist compare below
                // ([remoteTracklistMatches]), which RE-FILLS an empty/short mirror
                // yet still skips the WRITE when the remote genuinely matches (no
                // last_modified churn) — the cost is one lightweight READ per LB
                // link per sync.
                val needsPush = copyNeedsPush(playlist, providerId)
                if (matchSource == "id-link" && !needsPush &&
                    providerId != ListenBrainzSyncProvider.PROVIDER_ID
                ) {
                    continue
                }

                // Layer 2: playlist.spotifyId (Spotify-only convenience
                // cache; the candidate filter already excludes rows
                // with this set when iterating Spotify, so this only
                // ever matters as defense-in-depth).
                if (existing == null && providerId == SpotifySyncProvider.PROVIDER_ID && playlist.spotifyId != null) {
                    val fromField = remoteById[playlist.spotifyId]
                    if (fromField != null && fromField.isOwned) {
                        existing = fromField
                        matchSource = "playlist-field"
                    }
                }

                // Layer 3: name match (case-insensitive, trimmed, owned).
                if (existing == null) {
                    val nameCandidates = ownedRemoteByName[playlist.name.trim().lowercase()]
                    val pick = nameCandidates?.maxByOrNull { it.trackCount }
                    if (pick != null) {
                        existing = pick
                        matchSource = if ((nameCandidates.size) > 1)
                            "name-match (${nameCandidates.size} candidates)"
                        else "name-match"
                    }
                }

                // #269 disambiguation guard: NEVER claim a remote that's already
                // linked to a DIFFERENT local playlist. With two same-name local
                // rows (e.g. a followed playlist + your own copy), the name-match
                // above would otherwise link BOTH to the same remote mirror,
                // tangling them. A remote (provider, externalId) belongs to at
                // most one local row; if this candidate is taken, drop it and
                // fall through to create a separate mirror. (Layer 1's own-link
                // match is exempt — it IS this playlist's link.)
                if (existing != null && matchSource != "id-link") {
                    val owner = syncPlaylistLinkDao.selectByExternalId(providerId, existing.spotifyId)
                    if (owner != null && owner.localPlaylistId != playlist.id) {
                        Log.d(
                            TAG,
                            "#269: $providerId remote ${existing.spotifyId} already linked to " +
                                "'${owner.localPlaylistId}' — not claiming it for '${playlist.name}'",
                        )
                        existing = null
                        matchSource = ""
                    }
                }

                // Resolve the pushable tracklist BEFORE deciding to create a
                // remote. A playlist with no pushable tracks must NEVER create
                // a fresh empty mirror (desktop's "don't create an empty
                // mirror" rule). This is what flooded ListenBrainz with
                // hundreds of 0-track playlists: Apple-Music-imported rows
                // whose tracks were never fetched locally have an empty
                // `playlist_track` table, so the create ran but the track push
                // was skipped — leaving an empty remote playlist. Hydration is
                // a no-op for a 0-track playlist, so this adds no cost there.
                val readAt = currentTimeMillis()
                val rawTracks = playlistTrackDao.getByPlaylistIdSync(playlist.id)
                val tracks = hydrateMissingTrackIds(playlist.id, rawTracks, provider)
                val externalTrackIds = extractExternalTrackIds(tracks, providerId)
                val unmatched = unconfirmedMissingIds(tracks, provider)
                if (unmatched > 0) {
                    // A push replaces the remote's whole list, so pushing now would
                    // drop every track we just haven't matched yet (#807). Wait for
                    // the next sync; the playlist stays flagged.
                    Log.d(TAG, "Hold push '${playlist.name}' to $providerId — $unmatched of ${tracks.size} tracks not matched yet")
                    hydrationBudgetMutex.withLock { heldPushes += "${playlist.id}|$providerId" }
                    continue
                }
                if (externalTrackIds.isEmpty() && existing == null) {
                    Log.d(TAG, "Skip push '${playlist.name}' to $providerId — 0 pushable tracks, refusing to create an empty mirror")
                    continue
                }

                val externalId: String
                val snapshotId: String?
                if (existing != null) {
                    Log.d(TAG, "Linked '${playlist.name}' to existing $providerId playlist ${existing.spotifyId} via $matchSource")
                    externalId = existing.spotifyId
                    snapshotId = existing.snapshotId
                } else {
                    // A copy of a playlist from another service carries the
                    // marker naming it, so another client can tell it's a copy
                    // (PlaylistCopies, #884 / desktop parachord#1707). Mobile sets a
                    // description only here, so no later push can erase it.
                    val services = copyServices()
                    val pluginName = linkImportOrigin(playlist.id)?.let { pluginId ->
                        try { pluginNameOf(pluginId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
                    }
                    val description = PlaylistCopies.copyDescription(
                        playlist.description, copySource(playlist, services), providerId, services,
                        PlaylistCopies.pluginCopySource(playlist.id, playlist.sourceUrl) { pluginName },
                    )
                    val created = provider.createPlaylist(playlist.name, description)
                    externalId = created.externalId
                    snapshotId = created.snapshotId
                    Log.d(TAG, "Created $providerId playlist '${playlist.name}' ($externalId)")
                }

                // Write the durable link IMMEDIATELY — before track push
                // and before the playlist row update. If either of those
                // fails, the link still protects the next sync from
                // creating a fresh duplicate. Its time stays put until the
                // tracks are sent, so a failed send is retried.
                syncPlaylistLinkDao.upsertWithSnapshot(
                    localPlaylistId = playlist.id,
                    providerId = providerId,
                    externalId = externalId,
                    snapshotId = snapshotId,
                    syncedAt = link?.syncedAt ?: NEVER_SENT,
                )

                if (externalTrackIds.isNotEmpty()) {
                    // Skip-unchanged short-circuit (desktop's
                    // canShortCircuitPlaylistUpdate, sync-providers/listenbrainz.js
                    // "Step 3.5"). `replacePlaylistTracks` is a delete-all +
                    // add-all on LB, so re-pushing an identical tracklist every
                    // cycle bumps the remote's last_modified and burns API calls
                    // for no benefit (the Achordion maintainer flagged ~128
                    // playlists "modified" in a day from exactly this). When the
                    // remote already matches the intended list we skip it.
                    //
                    // Currently wired for ListenBrainz only: Spotify already
                    // short-circuits structurally via its `spotifyId == null`
                    // candidate exclusion, and Apple Music's append-only PUT
                    // degradation makes a remote-compare unreliable. A
                    // copy that doesn't have the latest edit always re-pushes, so
                    // a local edit is never short-circuited.
                    val canShortCircuit = providerId == ListenBrainzSyncProvider.PROVIDER_ID &&
                        !needsPush &&
                        remoteTracklistMatches(provider, externalId, externalTrackIds)
                    if (canShortCircuit) {
                        Log.d(TAG, "Skip-unchanged: '${playlist.name}' on $providerId — remote already matches (${externalTrackIds.size} tracks)")
                    } else {
                        provider.replacePlaylistTracksNamed(externalId, pushedTracks(tracks, providerId))
                    }
                }

                // Spotify-specific scalars stay write-through for backward
                // compat with code that still reads playlist.spotifyId
                // directly. For other providers, the link table is
                // authoritative (per Decision 5).
                if (providerId == SpotifySyncProvider.PROVIDER_ID) {
                    updateAfterPush(playlist) { it.copy(spotifyId = externalId, snapshotId = snapshotId) }
                }
                // As of the tracks that were sent: an edit saved since is still unsent.
                syncPlaylistLinkDao.upsertWithSnapshot(
                    localPlaylistId = playlist.id,
                    providerId = providerId,
                    externalId = externalId,
                    snapshotId = snapshotId,
                    syncedAt = readAt,
                )
                syncSourceDao.insert(SyncSource(
                    itemId = playlist.id,
                    itemType = "playlist",
                    providerId = providerId,
                    externalId = externalId,
                    syncedAt = readAt,
                ))
                added++
                consecutiveFailures = 0
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "Failed to push playlist ${playlist.name} to $providerId", e)
                val remoteDeleted = e is com.parachord.shared.api.ListenBrainzHttpException && e.status == 404
                if (breaker && !remoteDeleted && ++consecutiveFailures >= LB_PUSH_BREAKER_FAILURES) {
                    Log.w(TAG, "ListenBrainz push: $consecutiveFailures failures in a row; stopping until the next sync")
                    runNotices += LB_PUSH_BREAKER_NOTICE
                    break
                }
            }
        }
        return added
    }

    /**
     * Per-provider push-eligibility predicate. Spotify pushes only
     * locally-created (`local-*`) and hosted-XSPF playlists, matching
     * legacy behavior — and excludes rows that are already linked
     * (`spotifyId != null`). Apple Music has the same baseline plus
     * Spotify-imported playlists (`spotify-*`), since the Phase 3
     * `syncedFrom` guard correctly skips a Spotify-imported playlist
     * when targeting Spotify but not when targeting Apple Music.
     */
    private fun isPushCandidate(playlist: Playlist, providerId: String): Boolean =
        isPlaylistPushCandidate(playlist, providerId)

    /**
     * Whether [playlist] should be PUSHED to [providerId] this cycle: type-eligible
     * ([isPushCandidate]) AND the provider is in the playlist's EFFECTIVE channels —
     * an explicit per-playlist override, OR an existing mirror LINK, OR the provider's
     * mode-default push selection. Honoring the LINK (not just override/selection) is
     * #300: the push picker keeps the link as the source of truth and writes NO
     * override on a no-op, so a row already mirrored to a provider but lacking an
     * explicit override would otherwise be silently dropped from the push. An explicit
     * override stays authoritative (it short-circuits [effectivePlaylistChannels]), so
     * a deselected provider is still respected over a lingering link.
     */
    suspend fun shouldPushToProvider(playlist: Playlist, providerId: String): Boolean =
        isPushCandidate(playlist, providerId) && providerId in effectivePlaylistChannels(playlist.id)

    /**
     * Extracts the per-provider external IDs from a playlist's tracks.
     * Tracks without the relevant ID are silently skipped — call
     * [hydrateMissingTrackIds] beforehand to populate IDs via catalog
     * search.
     */
    private fun extractExternalTrackIds(
        tracks: List<PlaylistTrack>,
        providerId: String,
    ): List<String> = when (providerId) {
        SpotifySyncProvider.PROVIDER_ID -> tracks.mapNotNull { it.trackSpotifyUri }
        AppleMusicSyncProvider.PROVIDER_ID -> tracks.mapNotNull { it.trackAppleMusicId }
        ListenBrainzSyncProvider.PROVIDER_ID -> tracks.mapNotNull { it.trackRecordingMbid }
        else -> emptyList()
    }

    /**
     * [extractExternalTrackIds] with each track's name ([trackNameKey]), for
     * [SyncProvider.replacePlaylistTracksNamed]: the same ids in the same order.
     */
    private fun pushedTracks(tracks: List<PlaylistTrack>, providerId: String): List<PushedTrack> {
        val id: (PlaylistTrack) -> String? = when (providerId) {
            SpotifySyncProvider.PROVIDER_ID -> { t -> t.trackSpotifyUri }
            AppleMusicSyncProvider.PROVIDER_ID -> { t -> t.trackAppleMusicId }
            ListenBrainzSyncProvider.PROVIDER_ID -> { t -> t.trackRecordingMbid }
            else -> { _ -> null }
        }
        return tracks.mapNotNull { t -> id(t)?.let { PushedTrack(it, trackNameKey(t.trackArtist, t.trackTitle)) } }
    }

    /**
     * Skip-unchanged check: true when [provider]'s CURRENT remote tracklist
     * for [externalPlaylistId] already equals [intendedExternalIds] exactly —
     * same IDs, same order. Ports the desktop's push short-circuit
     * (sync-providers/listenbrainz.js "Step 3.5", parachord#796): an
     * order-aware compare against the live remote, so the caller can skip a
     * `replacePlaylistTracks` (delete-all + add-all) that would otherwise be a
     * no-op costing one remote `last_modified` bump per cycle.
     *
     * Order-aware: ListenBrainz honors playlist order, so a reorder must fall
     * through to a real replace. Case-insensitive: recording MBIDs are hex and
     * the remote vs. local store may differ in case.
     *
     * Provider-generic (uses [SyncProvider.fetchPlaylistTracks] +
     * [extractExternalTrackIds]) but only the LB push wires it today — see the
     * call site. On any fetch failure it returns false: we never skip a push
     * because we couldn't confirm the remote state.
     */
    private suspend fun remoteTracklistMatches(
        provider: com.parachord.shared.sync.SyncProvider,
        externalPlaylistId: String,
        intendedExternalIds: List<String>,
    ): Boolean = try {
        val remoteTracks = provider.fetchPlaylistTracks(externalPlaylistId)
        val remoteIds = extractExternalTrackIds(remoteTracks, provider.id)
        remoteIds.size == intendedExternalIds.size &&
            remoteIds.indices.all { i ->
                remoteIds[i].equals(intendedExternalIds[i], ignoreCase = true)
            }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG, "Short-circuit check failed for $externalPlaylistId on ${provider.id}; will push", e)
        false
    }

    /**
     * True if [track] is missing the external ID required to push it on
     * [providerId]. Used by [hydrateMissingTrackIds] to identify which
     * tracks need a catalog-search round-trip before push.
     */
    /**
     * How many of [tracks] lack [provider]'s id without having been searched and
     * found missing from its catalog (#807). A legacy push replaces the remote's
     * whole list with the tracks that have an id, so a track merely waiting to be
     * matched (past this sync's search budget, its search unanswered during a
     * rate-limit pause, or never searched) would be removed from the remote.
     * Both push paths wait while this is above zero. A track searched and not
     * found (a cached miss: no id, at least one attempt) doesn't hold the push:
     * the service doesn't have it, so leaving it out is right, as on desktop.
     */
    private suspend fun unconfirmedMissingIds(
        tracks: List<PlaylistTrack>,
        provider: com.parachord.shared.sync.SyncProvider,
    ): Int = tracks.count { t ->
        missingProviderId(t, provider.id) && run {
            val entry = trackProviderIdCacheDao.select(canonicalTrackKey(t), provider.id)
            !(entry != null && entry.resolvedId.isNullOrBlank() && entry.attempts > 0)
        }
    }

    private fun missingProviderId(track: PlaylistTrack, providerId: String): Boolean = when (providerId) {
        SpotifySyncProvider.PROVIDER_ID -> track.trackSpotifyUri.isNullOrBlank()
        AppleMusicSyncProvider.PROVIDER_ID -> track.trackAppleMusicId.isNullOrBlank()
        ListenBrainzSyncProvider.PROVIDER_ID -> track.trackRecordingMbid.isNullOrBlank()
        else -> true
    }

    /**
     * Apply a freshly-resolved provider ID to a [PlaylistTrack] row.
     * For Spotify the resolved value is the full `spotify:track:<id>`
     * URI; we also derive the bare `<id>` for the legacy `trackSpotifyId`
     * scalar. For Apple Music the resolved value is the bare numeric
     * catalog ID — written directly into `trackAppleMusicId`.
     */
    private fun applyResolvedId(
        track: PlaylistTrack,
        providerId: String,
        resolvedId: String,
    ): PlaylistTrack = when (providerId) {
        SpotifySyncProvider.PROVIDER_ID -> {
            val bareId = resolvedId.removePrefix("spotify:track:")
            track.copy(
                trackSpotifyUri = resolvedId,
                trackSpotifyId = bareId.takeIf { it.isNotBlank() } ?: track.trackSpotifyId,
            )
        }
        AppleMusicSyncProvider.PROVIDER_ID -> track.copy(trackAppleMusicId = resolvedId)
        ListenBrainzSyncProvider.PROVIDER_ID -> track.copy(trackRecordingMbid = resolvedId)
        else -> track
    }

    /**
     * Catalog-search-based ID hydration (un-defers Decision D1).
     *
     * For each track in [tracks] missing the provider's ID, calls
     * [com.parachord.shared.sync.SyncProvider.searchForTrackId] and persists
     * the resolved ID back to the playlist_track row. Returns the
     * (potentially-updated) track list ready for [extractExternalTrackIds].
     *
     * Without this step, a freshly-imported hosted XSPF would push a 0-track
     * mirror to Apple Music (since the tracks lack `trackAppleMusicId`),
     * which then poisons the next sync's import-by-name path. With this
     * step, every track that the provider's catalog can match gets pushed.
     *
     * **Persistence:** uses [PlaylistTrackDao.replaceAll] (atomic delete +
     * insert in a single SQLDelight transaction) so the playlist isn't
     * briefly empty during the write. The track list returned reflects
     * the just-persisted state.
     *
     * **Concurrency:** runs catalog-search calls in parallel via
     * `coroutineScope { ... }.awaitAll()`. SpotifyClient is rate-limited by
     * Ktor's HttpTimeout; the AM iTunes Search API is unauthenticated and
     * pacing is governed by `INTER_REQUEST_DELAY_MS` inside
     * [AppleMusicSyncProvider.searchForTrackId]. Worst case is a ~10-15s
     * one-time hydration on first sync of a 50-track hosted playlist —
     * subsequent syncs hit the persisted IDs and skip the search.
     */
    private suspend fun hydrateMissingTrackIds(
        playlistId: String,
        tracks: List<PlaylistTrack>,
        provider: com.parachord.shared.sync.SyncProvider,
        persist: Boolean = true,
    ): List<PlaylistTrack> {
        val needsHydration = tracks.filter { missingProviderId(it, provider.id) }
        if (needsHydration.isEmpty()) return tracks

        // Cooldown-cache pre-pass (#300). Route each missing track through the
        // persistent provider-id cache (the same [TrackProviderIdCacheDao] the
        // N-way HydrationCoordinator uses) BEFORE spending the budget:
        //  - a cached HIT (a previously-resolved id) is reused with NO search;
        //  - a recent MISS within the (7d→30d) cooldown is SKIPPED — re-tried only
        //    after the cooldown, so MusicBrainz community additions still land, just
        //    not re-searched every sync (the death-spiral fix);
        //  - the rest are SEARCHABLE (fresh or cooldown-expired).
        // Without this, a mass re-hydration burns the whole budget re-searching the
        // same un-findable tracks every cycle, starving the playlists behind them.
        val now = currentTimeMillis()
        val cachedHits = HashMap<Int, String>()
        val searchable = ArrayList<Triple<PlaylistTrack, String, Long>>(needsHydration.size)
        for (t in needsHydration) {
            val key = canonicalTrackKey(t)
            val e = trackProviderIdCacheDao.select(key, provider.id)
            when {
                !e?.resolvedId.isNullOrBlank() -> cachedHits[t.position] = e!!.resolvedId!!
                e != null && now - e.lastAttemptAt < HydrationCoordinator.cooldownMs(e.attempts) -> Unit // in cooldown
                else -> searchable.add(Triple(t, key, e?.attempts ?: 0L))
            }
        }

        // Per-sync budget (#300): caps only LIVE searches — cache hits + cooldown
        // skips cost nothing. Tracks beyond the budget defer to the next sync.
        val claimed = hydrationBudgetMutex.withLock {
            val take = minOf(searchable.size, hydrationBudgetRemaining)
            hydrationBudgetRemaining -= take
            take
        }
        val toSearch = searchable.take(claimed)
        if (cachedHits.isEmpty() && toSearch.isEmpty()) {
            Log.d(TAG, "Hydrate: $playlistId on ${provider.id} — ${needsHydration.size} missing, all in cooldown or budget-deferred this sync")
            return tracks
        }
        Log.d(TAG, "Hydrating $playlistId on ${provider.id}: ${cachedHits.size} cached + ${toSearch.size} live" +
            (if (toSearch.size < searchable.size) " (budget-limited; ${searchable.size - toSearch.size} defer)" else "") +
            (if (searchable.size < needsHydration.size) "; ${needsHydration.size - searchable.size} in cooldown" else ""))

        // Bound concurrency: 4 in-flight keeps latency reasonable without tripping
        // iTunes/Spotify per-token rate limits.
        val hydrationSem = Semaphore(HYDRATE_MAX_CONCURRENCY)
        val searched: List<Pair<Int, String?>> = coroutineScope {
            toSearch.map { (track, key, priorAttempts) ->
                async {
                    val resolvedId = hydrationSem.withPermit {
                        val id = try {
                            provider.searchForTrackId(
                                title = track.trackTitle,
                                artist = track.trackArtist,
                                album = track.trackAlbum,
                                isrc = track.trackIsrc,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: TrackIdLookupUnreachableException) {
                            // Nobody answered (rate-limit, outage, network). Not a
                            // miss: leave the track pending for the next sync without
                            // stamping the 7→30-day cooldown (same rule as
                            // HydrationCoordinator, #394).
                            return@withPermit null
                        } catch (e: Exception) {
                            Log.w(TAG, "hydrate: search threw for '${track.trackTitle}'", e)
                            null
                        }
                        // Record the attempt: a hit caches the id for cross-playlist
                        // reuse; a miss stamps the cooldown (attempts++ → 7d→30d).
                        trackProviderIdCacheDao.upsert(key, provider.id, id, currentTimeMillis(), priorAttempts + 1L)
                        id
                    }
                    track.position to resolvedId
                }
            }.awaitAll()
        }

        val resolvedByPosition: Map<Int, String> = buildMap {
            putAll(cachedHits)
            for ((pos, id) in searched) if (id != null) put(pos, id)
        }

        if (resolvedByPosition.isEmpty()) {
            Log.d(TAG, "Hydrate: no IDs resolved for $playlistId on ${provider.id}")
            return tracks
        }

        val updatedTracks = tracks.map { track ->
            val newId = resolvedByPosition[track.position]
            if (newId != null) applyResolvedId(track, provider.id, newId) else track
        }

        // [persist] = false lets a caller hydrate purely in-memory (returns the
        // resolved list without writing the rows) — used by the propagation
        // coverage pre-check so an under-covered ABORT leaves no partial mutation.
        if (persist) {
            playlistTrackDao.replaceAll(playlistId, updatedTracks)
            // A ListenBrainz hit writes the MBID onto the row, which moves its
            // cache key from norm- to mbid-. Carry the other providers' entries
            // across, or their miss cooldowns are lost and they re-search.
            for ((before, after) in tracks.zip(updatedTracks)) {
                trackProviderIdCacheDao.copyEntriesToKey(canonicalTrackKey(before), canonicalTrackKey(after))
            }
            Log.d(TAG, "Hydrated ${resolvedByPosition.size} ${provider.id} IDs into $playlistId " +
                "(${tracks.size - resolvedByPosition.size - (tracks.size - needsHydration.size)} unresolved)")
        }
        return updatedTracks
    }

    /**
     * Push a locally-modified playlist's tracks to a previously-linked
     * remote on [provider]. Used by the import-branch's update flow
     * when the local rev is newer than the remote.
     *
     * Resolves the external ID from `sync_playlist_link` for the
     * provider; falls back to the legacy `playlist.spotifyId` scalar
     * only for Spotify (backward-compat with installs that predate
     * Phase 1's link table). For any other provider, no link → no push.
     */
    private suspend fun pushPlaylist(
        playlist: Playlist,
        provider: com.parachord.shared.sync.SyncProvider,
    ) {
        // Resilience: a single playlist's push failure (e.g. an Apple Music
        // HTTP 400 from replacePlaylistTracks) must NOT abort the whole sync
        // cycle. The import/pull call sites that invoke pushPlaylist are not
        // wrapped per-playlist, so an uncaught throw bubbles to the top-level
        // syncAll catch and kills every remaining provider/playlist. Match the
        // sibling pushPlaylistsForProvider loop's per-playlist catch. PRESERVE
        // two exceptions: CancellationException (KMP cancellation rule) and
        // AppleMusicReauthRequiredException (a 401 reauth must surface to the
        // higher-level handler — a transient 400 must not).
        // Kept local only (#898, desktop's push loops): the links stay, nothing is sent.
        if (playlist.localOnly) return
        // Already held this sync for unmatched tracks (#807): don't search again.
        if (hydrationBudgetMutex.withLock { "${playlist.id}|${provider.id}" in heldPushes }) return
        try {
            val link = syncPlaylistLinkDao.selectForLink(playlist.id, provider.id)
            // Resolve the external id: link table is authoritative; legacy
            // playlist.spotifyId is a fallback for Spotify only (backward
            // compat with installs that predate Phase 1's link table).
            val externalIdNullable: String? = link?.externalId
                ?: if (provider.id == SpotifySyncProvider.PROVIDER_ID) playlist.spotifyId else null
            val externalId: String = externalIdNullable ?: run {
                Log.w(TAG, "pushPlaylist: no link for ${playlist.id} on ${provider.id}; skip")
                return
            }
            val readAt = currentTimeMillis()
            val rawTracks = playlistTrackDao.getByPlaylistIdSync(playlist.id)
            // Hydrate provider-specific IDs for tracks lacking them — see
            // [hydrateMissingTrackIds] for rationale. Same pattern as the
            // first-push branch above.
            val tracks = hydrateMissingTrackIds(playlist.id, rawTracks, provider)
            val externalTrackIds = extractExternalTrackIds(tracks, provider.id)
            val unmatched = unconfirmedMissingIds(tracks, provider)
            if (unmatched > 0) {
                // Same rule as the push loop (#807): never replace the remote list
                // while tracks are only waiting to be matched. Stays flagged.
                Log.d(TAG, "Hold push '${playlist.name}' to ${provider.id} — $unmatched of ${tracks.size} tracks not matched yet")
                hydrationBudgetMutex.withLock { heldPushes += "${playlist.id}|${provider.id}" }
                return
            }
            val snapshotId = provider.replacePlaylistTracksNamed(externalId, pushedTracks(tracks, provider.id))

            // Spotify-specific scalars stay write-through for backward compat
            // (per Decision 5). For other providers, only the link's
            // snapshot column is the source of truth.
            if (provider.id == SpotifySyncProvider.PROVIDER_ID) {
                updateAfterPush(playlist) { it.copy(snapshotId = snapshotId ?: it.snapshotId) }
            }
            if (link != null || snapshotId != null) {
                syncPlaylistLinkDao.upsertWithSnapshot(
                    localPlaylistId = playlist.id,
                    providerId = provider.id,
                    externalId = externalId,
                    snapshotId = snapshotId ?: link?.snapshotId,
                    syncedAt = readAt,
                )
            }

            // As of the tracks that were sent: an edit saved since is still unsent.
            val source = syncSourceDao.get(playlist.id, "playlist", provider.id)
            if (source != null) {
                syncSourceDao.insert(source.copy(syncedAt = readAt))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: AppleMusicReauthRequiredException) {
            throw e // reauth must surface to the higher-level handler; do not swallow
        } catch (e: Exception) {
            Log.e(TAG, "Failed to push playlist ${playlist.name} to ${provider.id} — continuing sync", e)
        }
    }

    /**
     * Save a playlist after a push: [change] on the row as it is NOW. [pushed] is the
     * row the push read, possibly minutes ago: saving that one back would undo an edit
     * made since, and its time, which is how the next sync knows about it. The
     * `locallyModified` flag is left alone: this service has the edit, but the others
     * may not, so only [clearLocallyModifiedFlags] clears it.
     */
    private suspend fun updateAfterPush(pushed: Playlist, change: (Playlist) -> Playlist) {
        val current = playlistDao.getById(pushed.id) ?: return
        playlistDao.update(change(current))
    }

    /**
     * Whether [playlist]'s copy on [providerId] lacks its tracks: never sent, or edited
     * here (or pulled from its source) since they were. The flag alone can't say which
     * copy is behind, since it stays up until all of them have the edit.
     */
    private suspend fun copyNeedsPush(playlist: Playlist, providerId: String): Boolean {
        val sentAt = syncPlaylistLinkDao.selectForLink(playlist.id, providerId)?.syncedAt ?: return playlist.locallyModified
        return sentAt == NEVER_SENT || (playlist.locallyModified && sentAt < playlist.lastModified)
    }

    /**
     * The `sync_playlist_link.syncedAt` to save when a sync has seen the copy but sent
     * it nothing: [checkedAt] (read before [playlist] was), unless it still needs a
     * push. Moving the time then would read as the copy having the edit.
     */
    private suspend fun copySyncTime(playlist: Playlist, providerId: String, checkedAt: Long): Long =
        if (!copyNeedsPush(playlist, providerId)) checkedAt
        else syncPlaylistLinkDao.selectForLink(playlist.id, providerId)?.syncedAt ?: NEVER_SENT

    private suspend fun pullPlaylist(
        localPlaylist: Playlist,
        remote: SyncedPlaylist,
        provider: com.parachord.shared.sync.SyncProvider = spotifyProvider,
    ) {
        // Fetch tracks first, then update playlist metadata with actual count
        // (use update, not insert/REPLACE, because REPLACE does DELETE+INSERT
        // which CASCADE-deletes playlist_tracks)
        val tracks = provider.fetchPlaylistTracks(remote.spotifyId)

        // Edited here while the tracks were loading: leave it, snapshot included, and
        // the next sync sends the edit (desktop's `keepEditsMadeDuringPull`, #693).
        val current = playlistDao.getById(localPlaylist.id) ?: return
        if (current.lastModified != localPlaylist.lastModified) {
            Log.d(TAG, "pullPlaylist: '${localPlaylist.name}' was edited during the pull; keeping the edit")
            return
        }

        // Empty-remote safety net: if the provider returned 0 tracks
        // AND we currently have non-zero tracks locally, treat the
        // empty result as an API hiccup (Apple Music's library
        // playlist tracks endpoint returns empty for many shared/
        // curated playlists; Spotify rate-limits can return empty
        // pages). Do NOT delete the local tracks. The next snapshot
        // change will trigger another pull and we'll get real data
        // then. Worst case: a legitimately-emptied playlist takes
        // one extra sync to reflect — way better than blowing away
        // a 79-track playlist on a single bad response.
        val existingTrackCount = playlistTrackDao.getByPlaylistIdSync(localPlaylist.id).size
        if (tracks.isEmpty() && existingTrackCount > 0) {
            Log.w(TAG, "pullPlaylist: ${provider.id} returned 0 tracks for " +
                "'${remote.entity.name}' but local has $existingTrackCount — " +
                "treating as transient and preserving local tracks")
            // Still refresh metadata + link so syncedAt advances and we
            // don't loop on the same mismatch every cycle.
            val now = currentTimeMillis()
            val resolvedArtwork = preserveLocalMosaic(localPlaylist.artworkUrl, remote.entity.artworkUrl)
            playlistDao.update(localPlaylist.copy(
                name = remote.entity.name,
                description = remote.entity.description,
                artworkUrl = resolvedArtwork,
                updatedAt = now,
            ))
            syncPlaylistLinkDao.upsertWithSnapshot(
                localPlaylistId = localPlaylist.id,
                providerId = provider.id,
                externalId = remote.spotifyId,
                snapshotId = remote.snapshotId,
            )
            return
        }

        playlistTrackDao.replaceAll(localPlaylist.id, tracks)

        val now = currentTimeMillis()
        // Fix 1 (multi-provider mirror propagation): a pull replaces the
        // local tracks with the remote's. If this playlist also has push-
        // mirror entries on OTHER providers, those copies are now stale.
        // Flag locallyModified so the next push loop catches them up.
        // Without this, an Android-edit → Spotify → desktop pull stops
        // at the desktop and never reaches Apple Music.
        val hasOtherMirrors = syncPlaylistLinkDao.hasOtherMirrors(
            localPlaylist.id, provider.id,
        )
        // Spotify-specific scalars stay write-through (per Decision 5).
        // For other providers, sync_playlist_link.snapshotId is the
        // source of truth and gets refreshed via the upsert below.
        // Preserve locally-generated mosaic art (`file:` URLs into `playlist_mosaics/`)
        // from being overwritten by the provider's stock playlist art. Mosaics are
        // built from album-art tiles in ImageEnrichmentService and are the canonical
        // visual identity for playlists in Parachord. The provider's art gets used
        // only when we have no local mosaic yet.
        val resolvedArtwork = preserveLocalMosaic(localPlaylist.artworkUrl, remote.entity.artworkUrl)
        if (provider.id == SpotifySyncProvider.PROVIDER_ID) {
            playlistDao.update(localPlaylist.copy(
                name = remote.entity.name,
                description = remote.entity.description,
                artworkUrl = resolvedArtwork,
                trackCount = tracks.size,
                snapshotId = remote.snapshotId,
                updatedAt = now,
                lastModified = now,
                locallyModified = hasOtherMirrors,
                ownerName = remote.entity.ownerName,
            ))
        } else {
            playlistDao.update(localPlaylist.copy(
                name = remote.entity.name,
                description = remote.entity.description,
                artworkUrl = resolvedArtwork,
                trackCount = tracks.size,
                updatedAt = now,
                lastModified = now,
                locallyModified = hasOtherMirrors,
                ownerName = remote.entity.ownerName,
            ))
        }
        // Refresh the link snapshot for this provider — the per-provider
        // pull-vs-push decision in the next sync cycle reads from here
        // (not from the legacy playlists.snapshotId scalar).
        syncPlaylistLinkDao.upsertWithSnapshot(
            localPlaylistId = localPlaylist.id,
            providerId = provider.id,
            externalId = remote.spotifyId,
            snapshotId = remote.snapshotId,
        )

        val source = syncSourceDao.get(localPlaylist.id, "playlist", provider.id)
        if (source != null) {
            syncSourceDao.insert(source.copy(syncedAt = now))
        }
    }

    // ── Saves made here (#1036) ──────────────────────────────────

    /**
     * The services a save or removal of [kind] goes to now: syncing (a paused
     * one is never called), with [kind] switched on globally and for it
     * ([CollectionPush.kindOn]). Removals write their tombstones whatever
     * this says, so a skipped removal still holds when sync resumes.
     */
    private suspend fun providersForKind(kind: String): Set<String> {
        val settings = settingsStore.getSyncSettings()
        return syncingProviders().filterTo(HashSet()) {
            CollectionPush.kindOn(kind, settings, settingsStore.getSyncCollectionsForProvider(it))
        }
    }

    /**
     * A song hearted here (desktop `addTrackToCollection`, parachord#1814):
     * it gets the [CollectionPush.MANUAL] record, then goes to each service
     * [providersForKind] picks in the background. A save that fails is sent
     * again by the next sync's [pushSavedTracks].
     */
    suspend fun onTrackSaved(track: Track) {
        syncSourceDao.insert(CollectionPush.manualSource(track))
        saveScope.launch { sendSavedTrack(track) }
    }

    private suspend fun sendSavedTrack(track: Track) {
        val sendTo = providersForKind("tracks")
        for (provider in providers) {
            if (provider.id !in sendTo) continue
            if (syncSourceDao.get(track.id, "track", provider.id) != null) continue
            val externalId = provider.nativeTrackId(track) ?: continue
            try {
                provider.saveTracks(listOf(externalId))
                markSent(listOf(track to externalId), provider.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Saving a song to ${provider.displayName} failed; the next sync tries again", e)
            }
        }
    }

    /**
     * The background push (desktop `pushCollection`): songs saved here that a
     * service syncing songs doesn't have yet, offline or paused saves and
     * earlier hearts included. Marks what each successful call sent.
     */
    private suspend fun pushSavedTracks(providerFilter: String?) {
        markEarlierSaves()
        val sendTo = providersForKind("tracks")
        val rows = trackDao.getAllOnce()
        val sourcesByItem = syncSourceDao.getByType("track").groupBy { it.itemId }
        for (provider in providers) {
            if (provider.id !in sendTo || (providerFilter != null && providerFilter != provider.id)) continue
            val plan = CollectionPush.trackPushPlan(rows, sourcesByItem, provider.id) { provider.nativeTrackId(it) }
            if (plan.isEmpty()) continue
            try {
                provider.saveTracks(plan.map { it.second }.distinct())
                markSent(plan, provider.id)
                Log.i(TAG, "Sent ${plan.size} songs saved here to ${provider.displayName}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sending ${plan.size} saved songs to ${provider.displayName} failed; the next sync tries again", e)
            }
        }
    }

    private suspend fun markSent(sent: List<Pair<Track, String>>, providerId: String) {
        val now = currentTimeMillis()
        syncSourceDao.insertAll(sent.map { (track, externalId) ->
            SyncSource(
                itemId = track.id, itemType = "track", providerId = providerId,
                externalId = externalId, addedAt = track.addedAt, syncedAt = now,
            )
        })
    }

    /**
     * Once: songs hearted before saves were marked get the
     * [CollectionPush.MANUAL] record ([CollectionPush.earlierSaves]), after
     * the first song pull so a copy the service already has is matched first.
     */
    private suspend fun markEarlierSaves() {
        if (settingsStore.getEarlierSavesMarked()) return
        val withSources = syncSourceDao.getByType("track").mapTo(HashSet()) { it.itemId }
        val earlier = CollectionPush.earlierSaves(trackDao.getAllOnce(), withSources)
        if (earlier.isNotEmpty()) syncSourceDao.insertAll(earlier.map(CollectionPush::manualSource))
        settingsStore.setEarlierSavesMarked()
        Log.i(TAG, "Marked ${earlier.size} earlier hearts as saved here")
    }

    // ── Bidirectional removal ────────────────────────────────────

    suspend fun onTrackRemoved(track: Track) {
        val sources = syncSourceDao.getByItem(track.id, "track")
        val providersById = providers.associateBy { it.id }
        // Tombstone EVERY synced provider for this track up front, so a failed or
        // unsupported remote removal can't be undone by the next sync's re-import (#172).
        val entries = sources.mapNotNull { s ->
            s.externalId?.let { TombstoneEntry(s.providerId, it) }
        }
        if (entries.isNotEmpty()) tombstones.addAll(entries)
        val sendTo = providersForKind("tracks")
        for (source in sources) {
            val externalId = source.externalId ?: continue
            val provider = providersById[source.providerId]?.takeIf { it.id in sendTo } ?: continue
            try {
                provider.removeTracks(listOf(externalId))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove track from ${provider.displayName}", e)
            }
        }
        syncSourceDao.deleteAllForItem(track.id, "track")
    }

    /**
     * Drops the remote [items] a [kind] tombstone marks as removed for
     * [providerId], re-arming each hit's TTL. Shared by the album and artist
     * syncs (#1037); songs go through [applyTrackDiff]'s own call.
     */
    private suspend fun <T> filterRemoved(
        kind: TombstoneKind,
        items: List<T>,
        providerId: String,
        externalIdOf: (T) -> String?,
    ): List<T> {
        val result = tombstones.forKind(kind).filterRemote(items, providerId, externalIdOf)
        if (result.dropped > 0) {
            Log.d(TAG, "tombstones dropped ${result.dropped} remote ${kind.name.lowercase()} for $providerId")
        }
        return result.filtered ?: items
    }

    /**
     * Marks every synced service id of a removed album or artist before any
     * service is asked, so a removal the service doesn't carry out (Apple
     * Music albums, a failed or offline call) isn't undone by the next sync
     * (#1037, as [onTrackRemoved] does for songs).
     */
    private suspend fun tombstoneSources(kind: TombstoneKind, sources: List<SyncSource>) {
        val entries = sources.mapNotNull { s -> s.externalId?.let { TombstoneEntry(s.providerId, it) } }
        if (entries.isNotEmpty()) tombstones.forKind(kind).addAll(entries)
    }

    suspend fun onAlbumRemoved(album: Album) {
        val sources = syncSourceDao.getByItem(album.id, "album")
        tombstoneSources(TombstoneKind.ALBUMS, sources)
        val providersById = providers.associateBy { it.id }
        val sendTo = providersForKind("albums")
        for (source in sources) {
            val externalId = source.externalId ?: continue
            val provider = providersById[source.providerId]?.takeIf { it.id in sendTo } ?: continue
            try {
                provider.removeAlbums(listOf(externalId))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove album from ${provider.displayName}", e)
            }
        }
        syncSourceDao.deleteAllForItem(album.id, "album")
    }

    suspend fun onArtistRemoved(artist: Artist) {
        val sources = syncSourceDao.getByItem(artist.id, "artist")
        tombstoneSources(TombstoneKind.ARTISTS, sources)
        val providersById = providers.associateBy { it.id }
        val sendTo = providersForKind("artists")
        for (source in sources) {
            val externalId = source.externalId ?: continue
            val provider = providersById[source.providerId]?.takeIf { it.id in sendTo } ?: continue
            try {
                provider.unfollowArtists(listOf(externalId))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to unfollow artist on ${provider.displayName}", e)
            }
        }
        syncSourceDao.deleteAllForItem(artist.id, "artist")
    }

    /**
     * Per-provider result of attempting to delete a playlist's remote
     * mirror. Surfaced to the UI so the user can be told when an Apple
     * Music mirror couldn't be deleted via the API (Decision D8) — the
     * playlist still exists in Apple Music and the user has to remove
     * it from the Music app manually.
     */
    data class PlaylistDeletionAttempt(
        val providerId: String,
        val providerDisplayName: String,
        val externalId: String,
        val result: com.parachord.shared.sync.DeleteResult,
    )

    /**
     * Phase 6.5 — sync-aware playlist deletion. Iterates the playlist's
     * `sync_playlist_link` rows and calls each provider's
     * [com.parachord.shared.sync.SyncProvider.deletePlaylist], returning
     * the per-provider results. Cleanup of the local link rows + sync
     * sources happens regardless of provider response so the local
     * state stays consistent — if Apple Music returns Unsupported, we
     * unlink Parachord-side and surface the limitation to the user.
     *
     * Caller is responsible for the actual local row deletion
     * (`playlistDao.delete`) — this method only handles the remote
     * cleanup so it composes with `LibraryRepository.deletePlaylist`
     * without ordering surprises.
     *
     * [deleteFromProviders] is required and is the user's own choice: the
     * delete dialog names each service and the user picks which ones lose
     * their copy (#684). There is no "every mirror" default, so no caller can
     * delete or unfollow a remote playlist the user didn't pick. On Spotify a
     * delete is an unfollow, which the owner can't undo in Spotify's app, and
     * another client (desktop) may still link to that copy.
     */
    suspend fun onPlaylistRemoved(
        playlist: Playlist,
        deleteFromProviders: Set<String>,
    ): List<PlaylistDeletionAttempt> {
        val attempts = mutableListOf<PlaylistDeletionAttempt>()
        val mirrors = getPlaylistMirrors(playlist.id)
        for ((providerId, externalId) in mirrors) {
            // Only the user-selected providers get a remote delete; the rest
            // keep their remote playlist. Local cleanup below runs regardless.
            if (providerId !in deleteFromProviders) continue
            val provider = providers.firstOrNull { it.id == providerId } ?: continue
            val result = try {
                provider.deletePlaylist(externalId)
            } catch (e: Exception) {
                Log.e(TAG, "deletePlaylist threw for $providerId:$externalId", e)
                com.parachord.shared.sync.DeleteResult.Failed(e)
            }
            attempts.add(PlaylistDeletionAttempt(
                providerId = providerId,
                providerDisplayName = provider.displayName,
                externalId = externalId,
                result = result,
            ))
        }
        // Keep every remote the playlist had from coming back (#894, desktop
        // parachord#1721): whether or not the person deleted it on a service,
        // a kept remote would otherwise be imported again as a new playlist on
        // the next pull. Read before the rows below are dropped.
        suppressRemotesOf(playlist.id)
        // Local cleanup — drop every link, sync source, and the pull source so
        // the next sync can't re-link the deleted playlist.
        syncPlaylistLinkDao.deleteForLocal(playlist.id)
        syncSourceDao.getByItem(playlist.id, "playlist").forEach {
            syncSourceDao.deleteByKey(playlist.id, "playlist", it.providerId)
        }
        syncPlaylistSourceDao.deleteForLocal(playlist.id)
        return attempts
    }

    /**
     * Suppress every remote [localPlaylistId] has ([PlaylistSuppression]): its
     * pull source, the remote its id names, its push links and its sync
     * sources. Each provider's pull allowlist loses those ids too, while
     * another stays (desktop's `unselectTargets`; an emptied allowlist would
     * mean "import all" here).
     */
    private suspend fun suppressRemotesOf(localPlaylistId: String) {
        val source = syncPlaylistSourceDao.selectForLocal(localPlaylistId)
            ?.let { RemotePlaylistRef(it.providerId, it.externalId) }
        val implied = impliedPlaylistProvider(localPlaylistId)?.let { provider ->
            impliedPlaylistExternalId(localPlaylistId)?.let { RemotePlaylistRef(provider, it) }
        }
        val links = syncPlaylistLinkDao.selectForLocal(localPlaylistId)
            .map { RemotePlaylistRef(it.providerId, it.externalId) }
        val sources = syncSourceDao.getByItem(localPlaylistId, "playlist")
            .mapNotNull { row -> row.externalId?.let { RemotePlaylistRef(row.providerId, it) } }
        val targets = PlaylistSuppression.stopSyncingTargets(source, implied, links, sources)
        if (targets.isEmpty()) return
        settingsStore.setSuppressedPlaylists(
            PlaylistSuppression.suppress(settingsStore.getSuppressedPlaylists(), targets),
        )
        for ((providerId, refs) in targets.groupBy { it.providerId }) {
            val allow = settingsStore.getPullPlaylists(providerId)
            val trimmed = PlaylistSuppression.allowlistAfterDelete(allow, refs.map { it.externalId })
            if (trimmed != allow) settingsStore.setPullPlaylists(providerId, trimmed)
        }
        Log.d(TAG, "Deleted playlist $localPlaylistId: kept ${targets.size} remote(s) from importing again")
    }

    /**
     * Detach a playlist from sync entirely WITHOUT deleting it: drop its sync
     * sources, push links, and pull-source row, keeping the local row. Used by
     * the per-playlist "keep local copy, stop syncing" choice. The caller MUST
     * also exclude this playlist's external id from the provider's pull
     * allowlist ([SyncSettingsProvider.setPullPlaylists]) — otherwise the next
     * pull re-imports it by name-match. The row survives as a local-only copy.
     */
    suspend fun detachPlaylistFromSync(localPlaylistId: String) {
        syncPlaylistLinkDao.deleteForLocal(localPlaylistId)
        syncSourceDao.getByItem(localPlaylistId, "playlist").forEach {
            syncSourceDao.deleteByKey(localPlaylistId, "playlist", it.providerId)
        }
        syncPlaylistSourceDao.deleteForLocal(localPlaylistId)
    }

    /**
     * Delete a playlist from ONE provider's remote (used by the Sync menu's
     * "delete from this service" choice). Returns the [DeleteResult] so the UI
     * can surface an Unsupported (e.g. Apple Music can't delete via its API).
     * Does NOT touch the local row or other mirrors — pair with
     * [detachPlaylistFromProvider] for the local cleanup.
     */
    suspend fun deletePlaylistOnProvider(
        providerId: String,
        externalId: String,
    ): com.parachord.shared.sync.DeleteResult {
        val provider = providers.firstOrNull { it.id == providerId }
            ?: return com.parachord.shared.sync.DeleteResult.Unsupported(0)
        return try {
            provider.deletePlaylist(externalId)
        } catch (e: Exception) {
            Log.e(TAG, "deletePlaylistOnProvider threw for $providerId:$externalId", e)
            com.parachord.shared.sync.DeleteResult.Failed(e)
        }
    }

    /**
     * Detach a playlist from ONE provider's sync, leaving every OTHER provider's
     * linkage intact. Used by the per-provider pull picker's "keep local copy"
     * choice: deselecting a playlist in the Spotify picker must NOT strip its
     * ListenBrainz link — doing so makes the LB pull's name-match
     * ([findCrossProviderNameMatch] requires "no link for this provider") re-claim
     * the row and re-import a DUPLICATE on the next sync. Removing only the
     * deselected provider's source + link keeps the row recognized by its other
     * mirrors, so nothing re-imports. Also clears the pull-source row only when
     * it points at THIS provider.
     */
    suspend fun detachPlaylistFromProvider(localPlaylistId: String, providerId: String) {
        syncPlaylistLinkDao.deleteForLink(localPlaylistId, providerId)
        syncSourceDao.deleteByKey(localPlaylistId, "playlist", providerId)
        val pullSource = syncPlaylistSourceDao.selectForLocal(localPlaylistId)
        if (pullSource?.providerId == providerId) {
            syncPlaylistSourceDao.deleteForLocal(localPlaylistId)
        }
    }

    /**
     * Local ids that currently mirror to [providerId] AND still exist in the
     * `playlists` table, EXCLUDING any whose pull-source is [providerId] (so an
     * LB-imported `listenbrainz-*` row — whose pull import wrote a
     * `sync_playlist_link[listenbrainz]` row — is NOT surfaced as a push target
     * the user could un-check and thereby corrupt its own pull sync). Seeds the
     * #266 push-config picker's "checked" set. Orphan links (no playlist row)
     * are dropped here; their cleanup is a separate workstream.
     */
    suspend fun linkedPlaylistIdsForProvider(providerId: String): Set<String> {
        // Override-AWARE: a playlist syncs to [providerId] if its per-playlist
        // channel OVERRIDE includes it (authoritative — set by the Sync context
        // menu OR this picker), OR — when there's no override — it has an actual
        // mirror link. Without the override branch the picker reads only links, so
        // a playlist just enabled via the Sync menu (override set, link not created
        // until the next sync's push) shows UN-checked here — the two UIs disagree.
        // Both UIs write the channel override, so both must READ it too.
        val all = playlistDao.getAllSync()
        val linkedIds = syncPlaylistLinkDao.selectForProvider(providerId)
            .map { it.localPlaylistId }
            .toSet()
        return all
            .filter { p ->
                val override = settingsStore.getPlaylistChannels(p.id)
                if (override != null) providerId in override else p.id in linkedIds
            }
            // Never surface a playlist whose PULL SOURCE is this provider (a
            // `<provider>-*` import) — un-checking it would corrupt its pull sync.
            .filter { syncPlaylistSourceDao.selectForLocal(it.id)?.providerId != providerId }
            .map { it.id }
            .toSet()
    }

    /** Every EXTERNAL playlist id linked to this provider (push-mirror targets).
     *  The config picker dedups its live-fetch against these so a pushed mirror
     *  copy on the provider isn't shown a SECOND time as a fake 0-track
     *  "not imported" row alongside the real mirror row. */
    suspend fun linkedExternalIdsForProvider(providerId: String): Set<String> =
        syncPlaylistLinkDao.selectForProvider(providerId).map { it.externalId }.toSet()

    /**
     * Local-only "stop pushing this playlist to [providerId]" for a PUSH
     * provider (#266). Removes the durable link + N-way echo-state, and writes
     * an authoritative channel override that EXCLUDES [providerId] so neither the
     * legacy push loop (candidates filter) nor N-way ([getPlaylistMirrors]
     * filter) re-adds it next cycle — including masking the id-prefix re-add for
     * `<provider>-*` rows. NEVER deletes the remote playlist. NEVER touches the
     * baseline (the shared 3-way-merge ancestor for the row's OTHER providers).
     */
    suspend fun unlinkPlaylistFromProviderLocally(localPlaylistId: String, providerId: String) {
        Log.d(TAG, "LBpush: unlink $localPlaylistId from $providerId")
        // 1. Drop the durable push link → removed from getPlaylistMirrors' link
        //    source AND from the legacy three-layer dedup's Layer-1 reuse.
        syncPlaylistLinkDao.deleteForLink(localPlaylistId, providerId)
        // 2. Clear per-(playlist,provider) N-way change-token / editedAt echo state.
        syncPlaylistNwayDao.deleteForLink(localPlaylistId, providerId)
        // 3. Authoritative channel override (allowlist) that survives the next
        //    sync AND masks the id-prefix re-add. Seed from the EFFECTIVE channel
        //    set (mode-defaults folded in) so other providers (Spotify/AM) on the
        //    same row — including mode-default mirrors with no link row yet — are
        //    preserved, then drop only [providerId].
        val current = effectivePlaylistChannels(localPlaylistId)
        settingsStore.setPlaylistChannels(localPlaylistId, current - providerId)
    }

    /**
     * Providers a playlist EFFECTIVELY syncs with right now: the authoritative
     * channel override if present, else the live mirror set (links + id-prefix +
     * pull-source via getPlaylistMirrors) UNIONED with each ENABLED provider whose
     * per-provider push mode currently admits this playlist (e.g. Spotify's default
     * mode=ALL mirrors every push-candidate row with no link row yet). This is the
     * SAFE seed for writing a channel-override allowlist — seeding from
     * getPlaylistMirrors() alone silently DROPS a mode-default Spotify/AM mirror
     * that has no link yet (data loss).
     */
    private suspend fun effectivePlaylistChannels(localPlaylistId: String): Set<String> {
        settingsStore.getPlaylistChannels(localPlaylistId)?.let { return it }
        val playlist = playlistDao.getById(localPlaylistId) ?: return emptySet()
        val result = getPlaylistMirrors(localPlaylistId).keys.toMutableSet()
        for (pid in syncingProviders()) {
            if (pid in result) continue
            // Mode-default mirror only for playlists that auto-mirror — a
            // ListenBrainz-imported playlist is opt-in (it gains a provider only via
            // an explicit override), so it must NOT seed a mode-default Spotify/AM
            // channel here (keeps this seed consistent with the push gate above).
            if (isPushCandidate(playlist, pid) &&
                autoMirrorsByDefault(playlist) &&
                settingsStore.getPlaylistSelection(pid).includes(localPlaylistId)) {
                result.add(pid)
            }
        }
        return result
    }

    /**
     * Local-only "start pushing this playlist to [providerId]" for a PUSH
     * provider (#266). Writes the channel override (allowlist) ADDING
     * [providerId] so the row is admitted into the push candidate set. Does NOT
     * create the link or push — `pushPlaylistsForProvider` does that on the next
     * sync (createPlaylist → upsertWithSnapshot link → track push).
     */
    suspend fun linkPlaylistToProviderLocally(localPlaylistId: String, providerId: String) {
        Log.d(TAG, "LBpush: link $localPlaylistId to $providerId")
        val current = effectivePlaylistChannels(localPlaylistId)
        settingsStore.setPlaylistChannels(localPlaylistId, current + providerId)
    }

    /**
     * All remote mirrors of a local playlist: providerId -> externalId. Union of
     * the id-prefix-derived source, the pull-source row, and every push link.
     * Each entry is a remote we can show a chip for / offer to delete from.
     */
    suspend fun getPlaylistMirrors(localPlaylistId: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        // Not for a link-imported `spotify-import-…` row: no provider owns it.
        impliedPlaylistProvider(localPlaylistId)?.let { provider ->
            impliedPlaylistExternalId(localPlaylistId)?.let { out[provider] = it }
        }
        syncPlaylistSourceDao.selectForLocal(localPlaylistId)?.let { out[it.providerId] = it.externalId }
        // Push links last — they carry the authoritative externalId.
        syncPlaylistLinkDao.selectForLocal(localPlaylistId).forEach { out[it.providerId] = it.externalId }
        // A per-playlist channel override is authoritative — hide providers the
        // user turned off (so chips / delete options reflect the live sync state,
        // not the id-prefix of a since-detached row).
        val override = settingsStore.getPlaylistChannels(localPlaylistId)
        return if (override == null) out else out.filterKeys { it in override }
    }

    /**
     * localPlaylistId -> the providers it EFFECTIVELY syncs with (override, else
     * id-prefix source + push links). Batch, for the playlist-list source chips
     * so they reflect the live channel state rather than the row's id-prefix.
     */
    suspend fun getAllEffectivePlaylistChannels(): Map<String, List<String>> {
        val links = syncPlaylistLinkDao.selectAll()
            .groupBy { it.localPlaylistId }
            .mapValues { e -> e.value.map { it.providerId }.toMutableSet() }
        val out = mutableMapOf<String, List<String>>()
        for (p in playlistDao.getAllSync()) {
            val override = settingsStore.getPlaylistChannels(p.id)
            val effective = override ?: buildSet {
                impliedPlaylistProvider(p.id)?.let { add(it) }
                links[p.id]?.let { addAll(it) }
            }
            out[p.id] = effective.toList()
        }
        return out
    }

    /**
     * localPlaylistId -> the providers it mirrors to (push links). Batch (one
     * query) for the playlist-list source chips. The id-prefix source is derived
     * by the UI; this adds the cross-provider push mirrors the id can't reveal.
     */
    suspend fun getAllPlaylistLinkProviders(): Map<String, List<String>> =
        syncPlaylistLinkDao.selectAll()
            .groupBy { it.localPlaylistId }
            .mapValues { e -> e.value.map { it.providerId }.distinct() }

    /** The providers that sync now: the enabled set, with Spotify only while
     *  its own switch is on (shared [syncingProviders], both apps). */
    private suspend fun syncingProviders(): Set<String> =
        syncingProviders(settingsStore.getSyncSettings().enabled, settingsStore.getEnabledSyncProviders())

    // ── Stop syncing ─────────────────────────────────────────────

    /**
     * Stop syncing ONE provider, from a Settings switch, on both apps: its sync
     * data goes ([stopProviderSync]; [removeItems] also deletes what only it
     * synced) and it leaves `enabled_sync_providers`. Returns the providers left
     * in that set. The legacy `SyncSettings.enabled` flag means different things
     * on the two apps (see [isAnySyncProviderEnabled]), so the caller sets it.
     *
     * Every other provider keeps syncing. Android's Spotify stop used to wipe
     * every sync setting (the last-sync time with it) and cancel the background
     * schedule while Apple Music and ListenBrainz were still on, and it left
     * Spotify in the set, so the engine kept syncing Spotify under a card that
     * read "Syncing disabled".
     */
    suspend fun disableProvider(providerId: String, removeItems: Boolean): Set<String> {
        stopProviderSync(providerId, removeItems)
        val remaining = settingsStore.getEnabledSyncProviders() - providerId
        settingsStore.setEnabledSyncProviders(remaining)
        return remaining
    }

    /**
     * Stop syncing ONE provider (multi-provider). [removeItems] deletes items
     * sourced ONLY by this provider; an item still sourced by another provider
     * survives (it just loses this provider's `sync_source`). Settings / enabled-
     * provider-set management is the CALLER's job (iOS `setSyncProviderEnabled`,
     * Android wizard) — this only touches the per-provider sync data.
     */
    suspend fun stopProviderSync(providerId: String, removeItems: Boolean) {
        if (removeItems) {
            val allSources = syncSourceDao.getAllByProvider(providerId)
            for (source in allSources) {
                val otherSources = syncSourceDao.getByItem(source.itemId, source.itemType)
                    .filter { it.providerId != providerId }
                if (otherSources.isEmpty()) {
                    when (source.itemType) {
                        "track" -> trackDao.getById(source.itemId)?.let { trackDao.delete(it) }
                        "album" -> albumDao.getById(source.itemId)?.let { albumDao.delete(it) }
                        "artist" -> artistDao.deleteById(source.itemId)
                        "playlist" -> {
                            playlistDao.getById(source.itemId)?.let { playlistDao.delete(it) }
                            playlistTrackDao.deleteByPlaylistId(source.itemId)
                        }
                    }
                }
            }
        }
        syncSourceDao.deleteAllForProvider(providerId)
        syncPlaylistLinkDao.deleteForProvider(providerId)
        // Drop the hydration negative-cache rows for this provider too, so they
        // don't orphan across a disconnect/reconnect cycle (Task-7 review #3).
        trackProviderIdCacheDao.deleteForProvider(providerId)
    }

    /**
     * Per-axis cleanup: walk every `sync_sources` row for
     * (`providerId`, [axis]) and remove the underlying entity row IF
     * no other provider has a `sync_sources` row pointing at it. Used
     * by the wizard's opt-out flow when the user un-checks an axis
     * they had previously enabled — they get to choose Keep (no-op)
     * or Remove (this method).
     *
     * [axis] values: `"tracks"` / `"albums"` / `"artists"` / `"playlists"`.
     * Internally translates to the singular `itemType` used by the
     * sync_sources schema (`"track"` / `"album"` / `"artist"` / `"playlist"`).
     *
     * Cross-provider survival: an item that's also synced from another
     * provider stays in the library — only the dropped provider's
     * sync_source row is deleted, not the entity. This matches the
     * existing `stopSyncing(removeItems = true)` behavior at the
     * provider level, applied at axis granularity.
     */
    suspend fun removeItemsForProviderAxis(providerId: String, axis: String): Int {
        val itemType = when (axis) {
            "tracks" -> "track"
            "albums" -> "album"
            "artists" -> "artist"
            "playlists" -> "playlist"
            else -> return 0
        }
        val table = when (itemType) {
            "track" -> "tracks"
            "album" -> "albums"
            "artist" -> "artists"
            "playlist" -> "playlists"
            else -> return 0
        }

        // Snapshot how many sync_source rows we're about to act on.
        // Used for the return value AND for logging.
        val scanned = syncSourceDao.getByProvider(providerId, itemType).size
        if (scanned == 0) return 0

        // Bulk SQL inside a single transaction. The previous implementation
        // walked sources in a Kotlin for-loop calling 4 DAO methods per
        // iteration (`getByItem`, `deleteByKey`, `getById`, `delete`). For
        // 7,000+ rows that meant ~30,000 sequential DB round-trips, taking
        // 30+ seconds during which Flow observers (`albumDao.getAll()` etc.)
        // re-emitted continuously while the table was mid-mutation. That
        // race produced an NPE in the SQLDelight cursor mapper —
        // `AlbumQueries.getAll$lambda$0` reading a transient null `id` from
        // a cursor pointing at a row in flight.
        //
        // The bulk approach: one transaction, three SQL statements, ~10ms
        // for any axis size. Observers see the table go from "before" to
        // "after" atomically — no intermediate state, no race window.
        //
        // Cross-provider survival: the entity-table delete uses NOT EXISTS
        // against `sync_sources` filtered by other-provider rows, so an
        // album that's ALSO synced from Spotify survives the AM purge
        // (only its `sync_sources` row for `providerId` gets deleted).
        // Spotify and AM use disjoint id prefixes (`spotify-*` /
        // `applemusic-*`), so in practice nothing survives — but the guard
        // matters for any future provider that might share ids.
        try {
            db.transaction {
                // 1. Delete entity rows that have no OTHER-provider sync_source
                //    pointing at them.
                driver.execute(
                    null,
                    """
                    DELETE FROM $table
                    WHERE id IN (
                        SELECT s.itemId FROM sync_sources s
                        WHERE s.providerId = ? AND s.itemType = ?
                          AND NOT EXISTS (
                              SELECT 1 FROM sync_sources s2
                              WHERE s2.itemId = s.itemId
                                AND s2.itemType = ?
                                AND s2.providerId != ?
                          )
                    )
                    """.trimIndent(),
                    4,
                ) {
                    bindString(0, providerId)
                    bindString(1, itemType)
                    bindString(2, itemType)
                    bindString(3, providerId)
                }

                // 2. Playlist-only side effects: drop tracks + per-provider
                //    link / source rows whose local playlist row was just
                //    deleted. Skip-if-not-deleted is implicit since FK
                //    targets are already gone.
                if (itemType == "playlist") {
                    driver.execute(
                        null,
                        """
                        DELETE FROM playlist_tracks
                        WHERE playlistId IN (
                            SELECT s.itemId FROM sync_sources s
                            WHERE s.providerId = ? AND s.itemType = 'playlist'
                              AND NOT EXISTS (
                                  SELECT 1 FROM sync_sources s2
                                  WHERE s2.itemId = s.itemId
                                    AND s2.itemType = 'playlist'
                                    AND s2.providerId != ?
                              )
                        )
                        """.trimIndent(),
                        2,
                    ) {
                        bindString(0, providerId)
                        bindString(1, providerId)
                    }
                    driver.execute(
                        null,
                        """
                        DELETE FROM sync_playlist_link
                        WHERE localPlaylistId IN (
                            SELECT s.itemId FROM sync_sources s
                            WHERE s.providerId = ? AND s.itemType = 'playlist'
                              AND NOT EXISTS (
                                  SELECT 1 FROM sync_sources s2
                                  WHERE s2.itemId = s.itemId
                                    AND s2.itemType = 'playlist'
                                    AND s2.providerId != ?
                              )
                        )
                        """.trimIndent(),
                        2,
                    ) {
                        bindString(0, providerId)
                        bindString(1, providerId)
                    }
                    driver.execute(
                        null,
                        """
                        DELETE FROM sync_playlist_source
                        WHERE localPlaylistId IN (
                            SELECT s.itemId FROM sync_sources s
                            WHERE s.providerId = ? AND s.itemType = 'playlist'
                              AND NOT EXISTS (
                                  SELECT 1 FROM sync_sources s2
                                  WHERE s2.itemId = s.itemId
                                    AND s2.itemType = 'playlist'
                                    AND s2.providerId != ?
                              )
                        )
                        """.trimIndent(),
                        2,
                    ) {
                        bindString(0, providerId)
                        bindString(1, providerId)
                    }
                }

                // 3. Delete this provider's sync_source rows (always last,
                //    so the NOT EXISTS subqueries above still see them).
                driver.execute(
                    null,
                    "DELETE FROM sync_sources WHERE providerId = ? AND itemType = ?",
                    2,
                ) {
                    bindString(0, providerId)
                    bindString(1, itemType)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "removeItemsForProviderAxis bulk delete failed " +
                "(provider=$providerId axis=$axis): ${e.message}", e)
            return 0
        }

        Log.d(TAG, "Per-axis purge: provider=$providerId axis=$axis " +
            "scanned=$scanned (atomic bulk delete; entities tracked under " +
            "another provider survived via NOT EXISTS guard)")
        return scanned
    }

    /** Quick count for the wizard's confirmation prompt — number of
     *  items the user has on this provider+axis that would be touched
     *  by [removeItemsForProviderAxis]. Includes both purge-able rows
     *  and rows that would survive under another provider. */
    suspend fun countItemsForProviderAxis(providerId: String, axis: String): Int {
        val itemType = when (axis) {
            "tracks" -> "track"
            "albums" -> "album"
            "artists" -> "artist"
            "playlists" -> "playlist"
            else -> return 0
        }
        return syncSourceDao.getByProvider(providerId, itemType).size
    }

    /**
     * Don't overwrite a locally-generated mosaic with the provider's
     * stock playlist art. Mosaics live under `filesDir/playlist_mosaics/`
     * and are written as `file:` URIs (`file:/…` on Android, `file:///…` on
     * iOS) by [com.parachord.shared.metadata.ImageEnrichmentService.enrichPlaylistArt].
     * Returns:
     *  - the existing mosaic when it's a local `file:` path (don't overwrite)
     *  - the remote URL when there's no existing artwork
     *  - the existing remote URL when both are remote (no-op churn)
     */
    private fun preserveLocalMosaic(existing: String?, remote: String?): String? =
        com.parachord.shared.metadata.PlaylistCovers.coverAfterPull(existing, remote)

    /**
     * The source's cover when it changed while the tracks didn't (#852): the
     * unchanged-snapshot branches skip the pull, so a new cover, or a cover
     * kept as a mosaic before #852, never landed. Desktop's sync doesn't skip
     * a playlist whose reported cover differs either.
     */
    private suspend fun refreshSourceCover(local: Playlist, remoteArt: String?) {
        val next = preserveLocalMosaic(local.artworkUrl, remoteArt)
        if (next == local.artworkUrl) return
        val existing = local.artworkUrl
        // Only over the art seen here, so a cover set meanwhile is kept.
        if (existing == null) next?.let { playlistDao.updateArtworkById(local.id, it) }
        else playlistDao.replaceArtworkById(local.id, expected = existing, artworkUrl = next)
    }

    /**
     * Cross-provider name-match dedup for the pull path. Returns the
     * existing local playlist that should "absorb" [remoteName] from
     * [currentProviderId], or null if no match.
     *
     * Used to prevent duplicate local rows when the same playlist
     * exists on both Spotify and Apple Music. Without this, AM's pull
     * after Spotify's pull creates `applemusic-Y` next to `spotify-X`
     * for "Workout 2024" — two visible rows for the same playlist.
     *
     * Match rules (mirror of the push-path name dedup at line 1273):
     * - case-insensitive, trimmed name equality
     * - exclude rows that already have a link for [currentProviderId]
     *   (those are this-provider's own playlists; matching them would
     *   collapse two distinct remotes into one local)
     * - exclude `local-*` rows (those are Parachord-originated and
     *   handled by the push-path dedup)
     * - if multiple match, pick the one with the most tracks
     *   (richest wins, deterministic tiebreak)
     */
    private fun copyServices(): List<PlaylistCopies.Service> = providers.map { it.copyService() }

    /**
     * Where [playlist] came from, for its copies' marker and the source rule: its
     * pull source, else the sync provider whose playlist link it was imported
     * from. Owned unless it's read-only there (a followed playlist).
     */
    private suspend fun copySource(playlist: Playlist, services: List<PlaylistCopies.Service>): PlaylistCopies.Source? {
        syncPlaylistSourceDao.selectForLocal(playlist.id)?.let {
            return PlaylistCopies.Source(it.providerId, it.externalId, owned = playlist.writable)
        }
        return PlaylistCopies.linkSource(playlist.sourceUrl, services)
    }

    /**
     * #884 step 3, run at the end of each provider's pull with that provider's
     * playlist list: a playlist whose source is really one of its copies, by a
     * marker or the Apple Music rule ([PlaylistCopies.takeover]), moves to that
     * copy ([rekeyPlaylist]). At most [TAKEOVERS_PER_SYNC] a sync. Mobile doesn't
     * mark the copies it already holds (desktop's `copiesToMark`): some of its
     * links came from name matches, so they aren't a record of what it made. New
     * copies get the marker when they're created.
     */
    private suspend fun reconcileCopies(provider: SyncProvider, remotes: List<SyncedPlaylist>) {
        if (!copyReconcileEnabled) return
        val providerId = provider.id
        val services = copyServices()
        val byExternalId = remotes.associateBy { it.spotifyId }
        try {
            // A mirror here that should be the source (the Apple Music rule), or
            // a source here whose marker names one of its mirrors.
            val sources = syncPlaylistSourceDao.selectAll()
            val linksByLocal = syncPlaylistLinkDao.selectAll().groupBy { it.localPlaylistId }
            var moved = 0
            for (src in sources) {
                if (moved >= TAKEOVERS_PER_SYNC) break
                val playlist = playlistDao.getById(src.localPlaylistId) ?: continue
                val linked = linksByLocal[src.localPlaylistId].orEmpty()
                    .filter { it.providerId != src.providerId && it.pendingAction == null }
                    .map { PlaylistCopies.Source(it.providerId, it.externalId) }
                val here = if (src.providerId == providerId) {
                    byExternalId[src.externalId]
                } else {
                    linked.firstOrNull { it.providerId == providerId }?.let { byExternalId[it.externalId] }
                } ?: continue
                // Another local playlist already holds this remote as its copy: this
                // row is a duplicate of it, and moving it would pick its own copy
                // rather than the playlist the marker or the other client means
                // (seen on a Pixel: a duplicate "Graduation 2022" moved to its own
                // Apple Music copy, not desktop's). Leave it.
                val claimedElsewhere = linksByLocal.any { (localId, links) ->
                    localId != src.localPlaylistId &&
                        links.any { it.providerId == providerId && it.externalId == here.spotifyId }
                }
                if (claimedElsewhere) continue
                val next = PlaylistCopies.takeover(
                    source = PlaylistCopies.Source(src.providerId, src.externalId, owned = playlist.writable),
                    linked = linked,
                    remote = PlaylistCopies.Remote(providerId, here.spotifyId, here.isOwned, here.entity.description),
                    services = services,
                ) ?: continue
                val newId = if (next.providerId == providerId) here.entity.id else "${next.providerId}-${next.externalId}"
                val writable = if (next.providerId == providerId) here.writable else null
                if (rekeyPlaylist(playlist, src, next, newId, writable)) moved++
            }

        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Copy reconcile for $providerId failed: ${e.message}")
        }
    }

    /**
     * Moves [playlist] to the source the rule chose (#884 step 3): it takes the
     * id a pull from [next]'s provider would give it ([newId]), so every rule
     * that reads a playlist's service from its id (the startup heal, push
     * candidacy, the N-way reconcile) agrees with the new source. Its tracks,
     * links, baseline, N-way tokens and sync sources move with it in one
     * transaction; [next] becomes the pull source (no snapshot, so the next pull
     * from it is an ordinary one), and the old source becomes a mirror. Its
     * channel override, mirror-only flag and SELECTED push picks move too, and a
     * playlist that no longer mirrors by default ([autoMirrorsByDefault]) keeps
     * the channels it had. Nothing is created or deleted on any service. False
     * when a playlist already has [newId].
     */
    private suspend fun rekeyPlaylist(
        playlist: Playlist,
        oldSource: SyncPlaylistSourceDao.Source,
        next: PlaylistCopies.Source,
        newId: String,
        writable: Boolean?,
    ): Boolean {
        val oldId = playlist.id
        if (newId == oldId) return false
        if (playlistDao.getById(newId) != null) {
            Log.w(TAG, "Source takeover for '${playlist.name}' skipped: $newId already exists")
            return false
        }
        val channelsBefore = effectivePlaylistChannels(oldId)
        val overrideBefore = settingsStore.getPlaylistChannels(oldId)
        val mirrorOnly = settingsStore.getPlaylistMirrorOnly(oldId)
        val oldLink = syncPlaylistLinkDao.selectForLink(oldId, oldSource.providerId)
        val newLink = syncPlaylistLinkDao.selectForLink(oldId, next.providerId)
        db.transaction {
            for (sql in listOf(
                "UPDATE playlists SET id = ? WHERE id = ?",
                "UPDATE playlist_tracks SET playlistId = ? WHERE playlistId = ?",
                "UPDATE sync_playlist_link SET localPlaylistId = ? WHERE localPlaylistId = ?",
                "UPDATE sync_playlist_source SET localPlaylistId = ? WHERE localPlaylistId = ?",
                "UPDATE sync_playlist_baseline SET localPlaylistId = ? WHERE localPlaylistId = ?",
                "UPDATE sync_playlist_nway SET localPlaylistId = ? WHERE localPlaylistId = ?",
                "UPDATE sync_sources SET itemId = ? WHERE itemId = ? AND itemType = 'playlist'",
            )) {
                driver.execute(null, sql, 2) {
                    bindString(0, newId)
                    bindString(1, oldId)
                }
            }
        }
        // The new source is no longer a mirror; the old one becomes one.
        syncPlaylistLinkDao.deleteForLink(newId, next.providerId)
        syncPlaylistSourceDao.upsert(newId, next.providerId, next.externalId, snapshotId = null, ownerId = null)
        syncPlaylistLinkDao.upsertWithSnapshot(
            localPlaylistId = newId,
            providerId = oldSource.providerId,
            externalId = oldSource.externalId,
            snapshotId = oldLink?.snapshotId ?: oldSource.snapshotId,
        )
        val moved = playlistDao.getById(newId)
        if (moved != null) {
            playlistDao.update(moved.copy(
                writable = writable ?: moved.writable,
                spotifyId = if (next.providerId == SpotifySyncProvider.PROVIDER_ID) next.externalId else moved.spotifyId,
            ))
        }
        // Per-playlist settings follow the id.
        when {
            overrideBefore != null -> settingsStore.setPlaylistChannels(newId, overrideBefore)
            moved != null && !autoMirrorsByDefault(moved) -> settingsStore.setPlaylistChannels(newId, channelsBefore)
        }
        if (overrideBefore != null) settingsStore.setPlaylistChannels(oldId, null)
        if (mirrorOnly) {
            settingsStore.setPlaylistMirrorOnly(newId, true)
            settingsStore.setPlaylistMirrorOnly(oldId, false)
        }
        for (pid in providers.map { it.id }) {
            val selection = settingsStore.getPlaylistSelection(pid)
            if (selection.mode == PlaylistSyncMode.SELECTED && oldId in selection.localPlaylistIds) {
                settingsStore.setPlaylistSelection(pid, selection.copy(localPlaylistIds = selection.localPlaylistIds - oldId + newId))
            }
        }
        Log.d(TAG, "Source takeover: '${playlist.name}' $oldId (from ${oldSource.providerId}) → $newId " +
            "(from ${next.providerId}); ${oldSource.providerId} is now its mirror" +
            if (newLink == null) " (the new source had no link)" else "")
        return true
    }

    /**
     * The local playlist a pulled [remote], linked to nothing, belongs to. First
     * the source rule ([PlaylistCopies.findCopyOwner]): a copy of a local
     * playlist from another service (its marker, a source you don't own, or the
     * service order) is that playlist's mirror, whatever its name when its
     * marker links it. A remote that carries a marker the rule can't place is
     * never matched by name: the marker says which playlist it's a copy of.
     * Otherwise the cross-provider name match, as before (step 3 of #884 decides
     * when the remote should become the source instead).
     */
    private suspend fun findPulledPlaylistMatch(remote: SyncedPlaylist, providerId: String): Playlist? {
        val services = copyServices()
        val all = playlistDao.getAllSync()
        val sources = syncPlaylistSourceDao.selectAll().associateBy { it.localPlaylistId }
        val linked = syncPlaylistLinkDao.selectForProvider(providerId).map { it.localPlaylistId }.toSet()
        val locals = all.map { p ->
            val src = sources[p.id]?.let { PlaylistCopies.Source(it.providerId, it.externalId, owned = p.writable) }
                ?: PlaylistCopies.linkSource(p.sourceUrl, services)
            PlaylistCopies.Local(p.id, p.name, src, if (p.id in linked) setOf(providerId) else emptySet())
        }
        val ownerId = PlaylistCopies.findCopyOwner(
            remoteExternalId = remote.spotifyId,
            remoteName = remote.entity.name,
            remoteDescription = remote.entity.description,
            remoteIsOwned = remote.isOwned,
            providerId = providerId,
            locals = locals,
            services = services,
        )
        if (ownerId != null) {
            val owner = all.firstOrNull { it.id == ownerId }
            if (owner != null) {
                // The caller links it, unless the playlist's channels leave this
                // provider out (it then skips the remote and logs why).
                Log.d(TAG, "Pull: $providerId '${remote.entity.name}' is a copy of ${owner.id}")
                return owner
            }
        }
        if (PlaylistSourceRule.parseMarker(remote.entity.description) != null) return null
        val nameMatch = findCrossProviderNameMatch(remote.entity.name, providerId)
        if (nameMatch != null) {
            Log.d(TAG, "Pull name-match: $providerId remote '${remote.entity.name}' matches existing local ${nameMatch.id}")
        }
        return nameMatch
    }

    private suspend fun findCrossProviderNameMatch(
        remoteName: String,
        currentProviderId: String,
    ): Playlist? {
        val key = remoteName.trim().lowercase()
        if (key.isEmpty()) return null
        val candidates = playlistDao.getAllSync().filter { local ->
            local.name.trim().lowercase() == key
                && !local.id.startsWith("local-")
                && syncPlaylistLinkDao.selectForLink(local.id, currentProviderId) == null
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { it.trackCount }
    }
}

/**
 * The date a re-synced album or artist row keeps (#508). Sync rewrites every
 * row it pulls, and a provider with no date of its own (Spotify follows,
 * Apple Music artists, undated library albums) dates it the sync time, so
 * without this every artist would read "added today" after each sync. An
 * existing non-zero date wins; a 0 left by older builds takes the incoming one.
 */
internal fun keptAddedAt(existing: Long?, incoming: Long): Long =
    if (existing != null && existing > 0) existing else incoming
