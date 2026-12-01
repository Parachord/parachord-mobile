package com.parachord.android.ui.screens.sync

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.dao.PlaylistDao
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.sync.SpotifySyncProvider
import com.parachord.android.sync.SyncEngine
import com.parachord.android.sync.SyncScheduler
import com.parachord.shared.sync.ListenBrainzSyncProvider
import com.parachord.shared.sync.SyncProvider
import com.parachord.shared.sync.ProviderChannelPlaylist
import com.parachord.android.ui.screens.playlists.PlaylistSort
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.isPlaylistPushCandidate
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import com.parachord.shared.loves.syncRowsFlow
class SyncViewModel constructor(
    private val syncEngine: SyncEngine,
    private val syncScheduler: SyncScheduler,
    private val settingsStore: SettingsStore,
    private val playlistDao: PlaylistDao,
    private val channelManager: com.parachord.shared.sync.PlaylistSyncChannelManager,
    private val providers: List<SyncProvider>,
    private val lovesService: com.parachord.shared.loves.LovesService,
    private val pluginManager: com.parachord.shared.plugin.PluginManager,
) : ViewModel() {

    /**
     * Loves in sync (#861 step 3, shared [com.parachord.shared.loves.syncRowsFlow]):
     * every love provider's push switch. The Sync picker shows the ones without
     * library sync (Last.fm, a server's stars); a sync sheet shows its own.
     */
    val loveSyncRows: StateFlow<List<com.parachord.shared.loves.LoveSyncRow>> =
        lovesService.syncRowsFlow(
            settingsStore,
            combine(com.parachord.shared.loves.loveAccountChanges(settingsStore), pluginManager.plugins) { a, p -> a to p },
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** A love row's switch: the plug-in's "Push loves to X", the one setting. */
    fun setLovePush(providerId: String, enabled: Boolean) {
        viewModelScope.launch { settingsStore.setLovePushEnabled(providerId, enabled) }
    }

    /**
     * The config sheet's Keep-or-Remove prompt: the axes the user just
     * unchecked (compared to their previously-saved opt-in) and a
     * count of items affected per axis. The user picks Keep or Remove;
     * Remove fires [SyncEngine.removeItemsForProviderAxis] for each.
     */
    data class RemovalConfirmation(
        val providerId: String,
        val droppedAxes: List<String>,           // e.g. ["artists", "albums"]
        val itemCountByAxis: Map<String, Int>,   // "artists" → 84
    )

    private val _syncProgress = MutableStateFlow(com.parachord.shared.sync.SyncEngine.SyncProgress(com.parachord.shared.sync.SyncEngine.SyncPhase.TRACKS))
    val syncProgress: StateFlow<com.parachord.shared.sync.SyncEngine.SyncProgress> = _syncProgress

    /** True while a full sync is running — drives the Sync-settings status header
     *  (animated indicator + disabled "Sync now"). Set by [syncNow]. */
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    /** Per-provider "what's synced" summary for the Sync-settings cards (#303 item
     *  10), e.g. "Liked Songs · Albums · Playlists". Refreshed by
     *  [loadSyncedSummaries] when the Sync tab shows + after a config change. */
    private val _syncedSummaries = MutableStateFlow<Map<String, String>>(emptyMap())
    val syncedSummaries: StateFlow<Map<String, String>> = _syncedSummaries

    fun loadSyncedSummaries() {
        viewModelScope.launch {
            _syncedSummaries.value = listOf("spotify", "applemusic", "listenbrainz")
                .associateWith { formatAxesSummary(settingsStore.getSyncCollectionsForProvider(it)) }
        }
    }

    private fun formatAxesSummary(axes: Set<String>): String =
        com.parachord.shared.sync.SyncStatusText.axesSummary(axes)

    /** Whether Spotify syncs: the Spotify card's switch. The shared
     *  [com.parachord.shared.sync.syncingProviders] rule, the one the engine
     *  uses, so the card can't read "disabled" while the engine syncs Spotify. */
    val syncEnabled = combine(
        settingsStore.syncEnabledFlow,
        settingsStore.getEnabledSyncProvidersFlow(),
    ) { legacy, enabled ->
        SpotifySyncProvider.PROVIDER_ID in com.parachord.shared.sync.syncingProviders(legacy, enabled)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The Collection's Sync picker rows (shared [com.parachord.shared.sync.collectionSyncChoices]):
     *  the services connected as Settings › Sync shows them (a Spotify or
     *  ListenBrainz token, Apple Music's Music User Token), marked when they sync. */
    val collectionSyncChoices = combine(
        settingsStore.getSpotifyAccessTokenFlow().map { it != null },
        flow { emit(settingsStore.getAppleMusicUserToken() != null) },
        settingsStore.getListenBrainzTokenFlow().map { it != null },
        settingsStore.syncEnabledFlow,
        settingsStore.getEnabledSyncProvidersFlow(),
    ) { spotify, appleMusic, listenBrainz, legacy, enabled ->
        val connected = buildSet {
            if (spotify) add("spotify")
            if (appleMusic) add("applemusic")
            if (listenBrainz) add("listenbrainz")
        }
        com.parachord.shared.sync.collectionSyncChoices(
            connected,
            com.parachord.shared.sync.syncingProviders(legacy, enabled),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val lastSyncAt = settingsStore.lastSyncAtFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    /** Enable a provider's sync AFTER the user confirms via the config sheet (the
     *  toggle-opens-config gate). Axes/channels were already persisted live by the
     *  config sheet; this flips the enable flags and runs a sync of that provider
     *  only, so the progress shown is this provider's. */
    fun enableProviderFromConfig(providerId: String) {
        viewModelScope.launch {
            val enabled = settingsStore.getEnabledSyncProviders() + providerId
            settingsStore.setEnabledSyncProviders(enabled)
            if (providerId == SpotifySyncProvider.PROVIDER_ID) {
                // Legacy SyncSettings drives the Spotify card toggle + the
                // global-toggle codepaths; AM/LB use the per-provider opt-in only.
                val axes = settingsStore.getSyncCollectionsForProvider(providerId)
                settingsStore.saveSyncSettings(SyncSettings(
                    enabled = true,
                    provider = "spotify",
                    syncTracks = "tracks" in axes,
                    syncAlbums = "albums" in axes,
                    syncArtists = "artists" in axes,
                    syncPlaylists = "playlists" in axes,
                    selectedPlaylistIds = emptySet(),
                    pushLocalPlaylists = true,
                ))
            }
            syncScheduler.startInAppTimer()
            syncScheduler.enableWorkManagerSync()
            _isSyncing.value = true
            try {
                syncEngine.syncAll(
                    onProgress = { progress -> _syncProgress.value = progress },
                    providerFilter = providerId,
                )
            } finally {
                _isSyncing.value = false
            }
        }
    }

    fun syncNow() {
        if (_isSyncing.value) return // guard: ignore taps while a sync is running
        _isSyncing.value = true
        viewModelScope.launch {
            try {
                syncEngine.syncAll(
                    onProgress = { progress -> _syncProgress.value = progress },
                )
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /**
     * Stop syncing one provider (its Settings switch, after the keep-or-remove
     * prompt). Spotify's own switch is the legacy `SyncSettings.enabled` flag on
     * Android, so stopping Spotify turns that off too. The background schedule
     * and the settings go only when no provider syncs any more; the others keep
     * syncing.
     */
    fun stopSyncing(providerId: String, removeItems: Boolean) {
        viewModelScope.launch {
            val remaining = syncEngine.disableProvider(providerId, removeItems)
            var legacy = settingsStore.getSyncSettings()
            if (providerId == SpotifySyncProvider.PROVIDER_ID && legacy.enabled) {
                legacy = legacy.copy(enabled = false)
                settingsStore.saveSyncSettings(legacy)
            }
            if (!com.parachord.shared.sync.isAnySyncProviderEnabled(legacy.enabled, remaining)) {
                settingsStore.clearSyncSettings()
                syncScheduler.stopInAppTimer()
                syncScheduler.disableWorkManagerSync()
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // Per-provider sync-config sheet (#266) — the "Configure what syncs"
    // surface reached by tapping an enabled provider. Mirrors iOS's
    // ProviderConfigModel (iosApp SettingsView.swift): a live, per-axis +
    // per-playlist editor, also the enable gate (Settings › Sync's switch,
    // the Collection's Sync picker).
    //
    // Two playlist-picker shapes depending on the provider's sync
    // direction:
    //   - PULL providers (Spotify / Apple Music): the unified channel picker
    //     below (each row writes the playlist's channel override).
    //   - PUSH provider (ListenBrainz): a plain checklist of the local
    //     push-eligible playlists, seeded from the ACTUAL live mirrors
    //     (sync_playlist_link) rather than a selection pref. Unchecking one +
    //     confirming raises a single-action "Stop syncing" prompt (see
    //     [pendingPushRemoval]); the save path does a local-only unlink. Checking
    //     a new one writes a channel override admitting the playlist; the next
    //     sync creates + links it.
    // ─────────────────────────────────────────────────────────────────

    /** Lightweight row for the config-sheet pickers (local id + name + count). */
    data class ConfigPlaylist(
        val id: String,
        val name: String,
        val trackCount: Int,
        val ownerName: String? = null,
        val createdAt: Long = 0L,
        val updatedAt: Long = 0L,
        val lastModified: Long = 0L,
    )

    /** Single-action "Stop syncing" prompt raised when push-mirrored playlists
     *  are deselected in a PUSH provider's picker. [names] drives the copy. */
    data class PushRemovalPrompt(val names: List<String>)

    private val _configProviderId = MutableStateFlow<String?>(null)
    val configProviderId: StateFlow<String?> = _configProviderId

    private val _configLoading = MutableStateFlow(true)
    val configLoading: StateFlow<Boolean> = _configLoading

    /** Axes currently enabled for the config provider (live edit). */
    private val _configAxes = MutableStateFlow<Set<String>>(emptySet())
    val configAxes: StateFlow<Set<String>> = _configAxes

    /** The axes as they were at load — used to detect drops on Done. */
    private var configOriginalAxes: Set<String> = emptySet()

    // Push picker (ListenBrainz). A plain checklist, seeded from the live
    // sync_playlist_link mirrors (NOT the vestigial selection pref). Mutations
    // are buffered in [_configPushChecked] and persisted on Done so a deselect
    // can raise a confirmation first.
    private val _configPushable = MutableStateFlow<List<ConfigPlaylist>>(emptyList())
    val configPushable: StateFlow<List<ConfigPlaylist>> = _configPushable
    /** Local ids currently checked (mirrored) in the push picker. */
    private val _configPushChecked = MutableStateFlow<Set<String>>(emptySet())
    val configPushChecked: StateFlow<Set<String>> = _configPushChecked
    /** Snapshot of the checked set at load — diffed against on Done. */
    private var configOriginalPushChecked: Set<String> = emptySet()

    private val _pendingPushRemoval = MutableStateFlow<PushRemovalPrompt?>(null)
    val pendingPushRemoval: StateFlow<PushRemovalPrompt?> = _pendingPushRemoval

    // ── Unified per-provider channel picker ──────────────────────────
    // The "Configure what syncs" playlist picker, converged onto the authoritative
    // per-playlist channel override (PlaylistSyncChannelManager) — the SAME state
    // the per-playlist Sync context-menu writes, so the two views can't drift
    // (matches desktop's channelOverrides). Each row toggles via setChannel
    // (detach-on-disable, never delete) → no Done-time keep/remove prompt needed.
    private val _configChannelPlaylists = MutableStateFlow<List<ProviderChannelPlaylist>>(emptyList())
    val configChannelPlaylists: StateFlow<List<ProviderChannelPlaylist>> = _configChannelPlaylists

    private val _configChannelSort = MutableStateFlow(PlaylistSort.RECENT)
    val configChannelSort: StateFlow<PlaylistSort> = _configChannelSort

    fun setConfigChannelSort(sort: PlaylistSort) {
        _configChannelSort.value = sort
        _configChannelPlaylists.value = sortChannelPlaylists(_configChannelPlaylists.value, sort)
    }

    /** Toggle a playlist's sync with the active provider — writes the authoritative
     *  channel override (identical to the per-playlist Sync menu). Disable detaches
     *  (keeps the playlist + tracks); enable mirrors/imports on the next sync. */
    fun toggleConfigChannel(localId: String) {
        val providerId = _configProviderId.value ?: return
        val row = _configChannelPlaylists.value.firstOrNull { it.localId == localId } ?: return
        val newEnabled = !row.enabled
        _configChannelPlaylists.value = _configChannelPlaylists.value.map {
            if (it.localId == localId) it.copy(enabled = newEnabled) else it
        }
        viewModelScope.launch { channelManager.setChannel(localId, providerId, newEnabled) }
    }

    private fun sortChannelPlaylists(
        list: List<ProviderChannelPlaylist>,
        sort: PlaylistSort,
    ): List<ProviderChannelPlaylist> = com.parachord.shared.playlist.PlaylistSorting.channelRows(list, sort)

    /** The picker's rows (shared with iOS, #591): local channel rows plus, for
     *  Spotify and Apple Music, their playlists not imported yet (fetched at most
     *  once a minute). */
    private val pickerRows = com.parachord.shared.sync.SyncPickerRows(
        channelManager = channelManager,
        syncEngine = syncEngine,
        playlistDao = playlistDao,
        settings = settingsStore,
        provider = { id -> providers.firstOrNull { it.id == id } },
    )

    // Axis-drop keep/remove prompt (reuses [RemovalConfirmation] + the
    // existing count/remove engine methods).
    private val _configPendingRemoval = MutableStateFlow<RemovalConfirmation?>(null)
    val configPendingRemoval: StateFlow<RemovalConfirmation?> = _configPendingRemoval

    /** Spotify + Apple Music PULL the catalog (choose which service playlists to
     *  import); ListenBrainz PUSHES local playlists up. */
    fun isPullProvider(providerId: String): Boolean =
        com.parachord.shared.sync.SyncPickerRows.isPullProvider(providerId)

    /** ListenBrainz mirrors local playlists OUT (push). */
    fun isPushProvider(providerId: String): Boolean =
        providerId == ListenBrainzSyncProvider.PROVIDER_ID

    /** Axes a provider can sync. ListenBrainz is playlists-only. */
    fun supportedAxes(providerId: String): List<String> =
        if (providerId == com.parachord.shared.sync.ListenBrainzSyncProvider.PROVIDER_ID)
            listOf("playlists")
        else listOf("tracks", "albums", "artists", "playlists")

    /** Open the per-provider config sheet, loading its current state. */
    fun openConfig(providerId: String) {
        _configProviderId.value = providerId
        _configLoading.value = true
        _configPendingRemoval.value = null
        _pendingPushRemoval.value = null
        viewModelScope.launch {
            val ax = settingsStore.getSyncCollectionsForProvider(providerId)
            _configAxes.value = ax
            configOriginalAxes = ax
            // Unified channel picker — every playlist where this provider is an
            // available channel (native imports + push candidates + current
            // mirrors), with enabled state from the SAME authoritative override as
            // the per-playlist Sync menu. PLUS, for pull providers, the provider's
            // own playlists that aren't imported yet (live-fetched) so the user can
            // check them to start syncing.
            val combined = pickerRows.rows(providerId)
            _configChannelPlaylists.value = sortChannelPlaylists(combined, _configChannelSort.value)
            if (isPushProvider(providerId)) {
                // Seed "checked" from the ACTUAL live mirrors (links ∩ existing
                // playlists, pull-source rows excluded), NOT the corrupt/vestigial
                // selection pref. The displayed list = push candidates ∪
                // currently-linked rows, so a linked row that's no longer a
                // candidate still appears and can be UNchecked.
                val all = playlistDao.getAllSync().filter { it.name.isNotBlank() }
                val linkedIds = syncEngine.linkedPlaylistIdsForProvider(providerId)
                val pushable = all
                    .filter { isPlaylistPushCandidate(it, providerId) || it.id in linkedIds }
                    .map { ConfigPlaylist(it.id, it.name, it.trackCount, it.ownerName, it.createdAt, it.updatedAt, it.lastModified) }
                _configPushable.value = pushable
                _configPushChecked.value = linkedIds
                configOriginalPushChecked = linkedIds
            }
            _configLoading.value = false
        }
    }

    fun closeConfig() {
        _configProviderId.value = null
        _configPendingRemoval.value = null
        _pendingPushRemoval.value = null
        loadSyncedSummaries() // #303: refresh the card summaries after a config change
    }

    /** Toggle an axis live; persists immediately (matches iOS). */
    fun toggleConfigAxis(axis: String, on: Boolean) {
        val next = if (on) _configAxes.value + axis else _configAxes.value - axis
        _configAxes.value = next
        val providerId = _configProviderId.value ?: return
        viewModelScope.launch {
            settingsStore.setSyncCollectionsForProvider(providerId, next)
        }
    }

    /** Toggle a push-picker row in memory only — persisted on Done (so a
     *  deselect can raise a confirmation first). */
    fun toggleConfigPushChecked(localId: String) {
        _configPushChecked.value = _configPushChecked.value.let {
            if (localId in it) it - localId else it + localId
        }
    }

    /**
     * Called when the user taps Done. Returns true if a keep/remove prompt was
     * raised (caller must keep the sheet open); false if it persisted cleanly
     * and the sheet may dismiss. Axis-drop prompt takes precedence over the
     * pull-deselect prompt (matches iOS ordering).
     */
    suspend fun configNeedsPrompt(): Boolean {
        val providerId = _configProviderId.value ?: return false
        // 1) Axis-off keep/remove.
        val dropped = configOriginalAxes - _configAxes.value
        val withItems = dropped.filter { syncEngine.countItemsForProviderAxis(providerId, it) > 0 }
        if (withItems.isNotEmpty()) {
            _configPendingRemoval.value = RemovalConfirmation(
                providerId = providerId,
                droppedAxes = withItems,
                itemCountByAxis = withItems.associateWith {
                    syncEngine.countItemsForProviderAxis(providerId, it)
                },
            )
            return true
        }
        // Playlist selection is managed live by the unified channel picker
        // (toggleConfigChannel → channelManager.setChannel, which detaches on
        // disable and never deletes), so there's no Done-time playlist deselect
        // prompt or allowlist write here — only the axis-off prompt above.
        return false
    }

    /** Axis keep — leave dropped axes' items in the collection, stop tracking. */
    fun configConfirmAxisKeep() {
        configOriginalAxes = _configAxes.value
        _configPendingRemoval.value = null
    }

    /** Axis remove — purge dropped axes' provider-sourced items (cross-provider
     *  survival applies). Re-uses the shared [SyncEngine.removeItemsForProviderAxis]. */
    fun configConfirmAxisRemove(onDone: () -> Unit) {
        val confirmation = _configPendingRemoval.value
        val providerId = _configProviderId.value
        viewModelScope.launch {
            try {
                if (confirmation != null && providerId != null) {
                    for (axis in confirmation.droppedAxes) {
                        syncEngine.removeItemsForProviderAxis(providerId, axis)
                    }
                }
            } catch (e: Exception) {
                Log.e("SyncViewModel", "configConfirmAxisRemove failed", e)
            } finally {
                configOriginalAxes = _configAxes.value
                _configPendingRemoval.value = null
                onDone()
            }
        }
    }

    fun configCancelAxisRemoval() { _configPendingRemoval.value = null }

    // ── Push-deselect "Stop syncing" (ListenBrainz) ──────────────────

    /** Confirm the stop-syncing dialog → persist the push diff, then dismiss. */
    fun configConfirmPushStop(onDone: () -> Unit) {
        viewModelScope.launch {
            try {
                applyPushSelection()
            } catch (e: Exception) {
                Log.e("SyncViewModel", "configConfirmPushStop failed", e)
            } finally {
                _pendingPushRemoval.value = null
                onDone()
            }
        }
    }

    /** Cancel the stop-syncing dialog — leave the checked set as-is so the user
     *  can re-check; sheet stays open. */
    fun configCancelPushRemoval() { _pendingPushRemoval.value = null }

    /**
     * Persist the push picker's diff. DESELECTED rows (was linked, now unchecked)
     * get a local-only unlink ([SyncEngine.unlinkPlaylistFromProviderLocally]:
     * link + N-way state torn down, channel override excludes the provider, remote
     * untouched). NEWLY-CHECKED rows get the channel override admitting them
     * ([SyncEngine.linkPlaylistToProviderLocally]); the next sync creates + links.
     * Only the diffed rows are mutated; idempotent (re-baselines on completion).
     */
    private suspend fun applyPushSelection() {
        val providerId = _configProviderId.value ?: return
        val deselected = configOriginalPushChecked - _configPushChecked.value
        val newlyChecked = _configPushChecked.value - configOriginalPushChecked
        for (id in deselected) syncEngine.unlinkPlaylistFromProviderLocally(id, providerId)
        for (id in newlyChecked) syncEngine.linkPlaylistToProviderLocally(id, providerId)
        configOriginalPushChecked = _configPushChecked.value
    }
}
