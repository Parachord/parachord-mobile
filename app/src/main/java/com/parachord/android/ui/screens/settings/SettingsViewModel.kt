package com.parachord.android.ui.screens.settings

import com.parachord.shared.ui.UiMessages
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.parachord.android.auth.OAuthManager
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.api.AppleMusicTokenExpiry
import com.parachord.shared.playback.ResolverVolume
import com.parachord.shared.sync.MigrationReport
import com.parachord.shared.sync.buildMigrationReport
import com.parachord.shared.sync.summarizeMigrationPlan
import com.parachord.android.data.scanner.MediaScanner
import com.parachord.android.data.scanner.ScanProgress
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.shared.loves.LovesService
import com.parachord.shared.loves.rowsFlow
import com.parachord.android.playback.QueuePersistence
import com.parachord.android.playback.handlers.MusicKitWebBridge
import com.parachord.android.playback.scrobbler.LibreFmScrobbler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
class SettingsViewModel constructor(
    private val settingsStore: SettingsStore,
    private val oAuthManager: OAuthManager,
    private val queuePersistence: QueuePersistence,
    private val libreFmScrobbler: LibreFmScrobbler,
    private val listenBrainzClient: ListenBrainzClient,
    private val musicKitBridge: MusicKitWebBridge,
    private val mediaScanner: MediaScanner,
    private val pluginManager: com.parachord.android.plugin.PluginManager,
    private val pluginSyncService: com.parachord.shared.plugin.PluginSyncService,
    private val lovesService: LovesService,
    private val libraryRepository: LibraryRepository,
    private val syncEngine: com.parachord.android.sync.SyncEngine,
    private val pluginUserConfig: com.parachord.shared.plugin.PluginUserConfig,
    private val pluginStatusStore: com.parachord.shared.plugin.PluginStatusStore,
    private val playbackController: com.parachord.android.playback.PlaybackController,
    private val scrobbleManager: com.parachord.shared.playback.scrobbler.ScrobbleManager,
    private val lastFmStatus: com.parachord.shared.api.LastFmStatus,
    private val scrobblerSignInNotices: com.parachord.shared.playback.scrobbler.ScrobblerSignInNotices,
    private val pluginLibraries: com.parachord.shared.library.PluginLibraries,
    private val playlistUrlImporter: com.parachord.shared.playlist.PlaylistUrlImporter,
    private val exoPlayerStreamCache: com.parachord.android.playback.cache.ExoPlayerStreamCache,
    private val offlinePlaylistManager: com.parachord.shared.offline.OfflinePlaylistManager,
    private val storageLocationManager: com.parachord.android.playback.storage.AndroidStorageLocationManager,
) : ViewModel() {

    // ── Scrobbler status (#718) ──────────────────────────────────────
    /** Session invalid and the key works: offer Sign in again (shared `ScrobblerStatus`). */
    val lastFmOffersSignIn: StateFlow<Boolean> =
        kotlinx.coroutines.flow.combine(lastFmStatus.keyRefused, lastFmStatus.sessionInvalid) { key, session ->
            com.parachord.shared.playback.scrobbler.ScrobblerStatus.offersLastFmSignIn(key, session)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Last.fm's status line, null while it works (shared `ScrobblerStatus`). */
    val lastFmStatusLine: StateFlow<String?> =
        kotlinx.coroutines.flow.combine(lastFmStatus.keyRefused, lastFmStatus.sessionInvalid) { key, session ->
            com.parachord.shared.playback.scrobbler.ScrobblerStatus.lastFmLine(key, session)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val listenBrainzStatusLine: StateFlow<String?> = scrobblerSignInNotices.rejected
        .map { com.parachord.shared.playback.scrobbler.ScrobblerStatus.listenBrainzLine(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // ── N-way multimaster (dev) ──────────────────────────────────────
    /** Dev opt-in for the N-way playlist sync engine. Default OFF. While ON,
     *  sync runs migration + SHADOW mode (logs + [nwayShadowLog], no pushes). */
    val nwayEnabled: StateFlow<Boolean> = settingsStore.nwayEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setNwayEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setNwayEnabled(enabled) }
    }

    /** The latest shadow scan's plan — what propagation WOULD do. */
    val nwayShadowLog: StateFlow<List<com.parachord.shared.sync.NwayShadowEntry>> =
        syncEngine.nwayShadowLog

    private val _shadowScanning = MutableStateFlow(false)
    val shadowScanning: StateFlow<Boolean> = _shadowScanning.asStateFlow()

    /** Run the on-demand N-way shadow scan (cheap: one list call per provider,
     *  fetches a tracklist only for a changed mirror). Pushes nothing. */
    fun runShadowScan() {
        viewModelScope.launch {
            _shadowScanning.value = true
            try {
                syncEngine.runNwayShadowScan()
            } finally {
                _shadowScanning.value = false
            }
        }
    }

    /** Stricter opt-in for N-way PROPAGATION — REAL provider writes. Requires
     *  [nwayEnabled] too. Default OFF. A dry-run runs under [nwayEnabled] alone;
     *  only real writes are gated on this. */
    val nwayPropagateEnabled: StateFlow<Boolean> = settingsStore.nwayPropagateFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setNwayPropagateEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setNwayPropagateEnabled(enabled) }
    }

    /** The latest propagation run's per-playlist outcome (would-push / pushed /
     *  abort) — the dev validation readout. */
    val nwayPropagationLog: StateFlow<List<com.parachord.shared.sync.NwayPropagationEntry>> =
        syncEngine.nwayPropagationLog

    private val _propagating = MutableStateFlow(false)
    val propagating: StateFlow<Boolean> = _propagating.asStateFlow()

    /** Run the on-demand N-way propagation. [dryRun] = true previews + populates
     *  [nwayPropagationLog] WITHOUT any provider write (needs only [nwayEnabled]);
     *  [dryRun] = false performs REAL writes (needs [nwayPropagateEnabled] too). */
    fun runPropagation(dryRun: Boolean) {
        viewModelScope.launch {
            _propagating.value = true
            try {
                syncEngine.runNwayPropagation(dryRun = dryRun)
            } finally {
                _propagating.value = false
            }
        }
    }

    // ── Legacy → N-way migration preview (#289 brick #5) ─────────────
    private val _migrationPreview = MutableStateFlow<MigrationPreviewState>(MigrationPreviewState.Hidden)
    val migrationPreview: StateFlow<MigrationPreviewState> = _migrationPreview.asStateFlow()

    private val _migrationReport = MutableStateFlow<MigrationReport?>(null)
    val migrationReport: StateFlow<MigrationReport?> = _migrationReport.asStateFlow()

    /** Open the "Use new sync" preview — a FORCED, no-write dry-run reconcile
     *  shaped into the render model (runs even on `legacy`). */
    fun openMigrationPreview() {
        viewModelScope.launch {
            _migrationPreview.value = MigrationPreviewState.Loading
            try {
                _migrationPreview.value =
                    MigrationPreviewState.Loaded(summarizeMigrationPlan(syncEngine.previewMigration()))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _migrationPreview.value = MigrationPreviewState.Error(e.message ?: "preview failed")
            }
        }
    }

    /** Accept the cutover — RECOMPUTE the dry-run first (the remote may have drifted
     *  since the user looked); flip `sync_engine_mode='new'` only if the plan is
     *  unchanged, else re-render the fresh plan so the user accepts what they see. */
    fun acceptMigration() {
        val prev = (_migrationPreview.value as? MigrationPreviewState.Loaded)?.summary ?: return
        viewModelScope.launch {
            _migrationPreview.value = MigrationPreviewState.Loading
            try {
                val fresh = summarizeMigrationPlan(syncEngine.previewMigration())
                val drifted = fresh.totalAdds != prev.totalAdds || fresh.totalRemoves != prev.totalRemoves ||
                    fresh.changed.size != prev.changed.size || fresh.protectedList.size != prev.protectedList.size
                if (drifted) {
                    _migrationPreview.value = MigrationPreviewState.Loaded(fresh, recomputed = true)
                } else {
                    settingsStore.setSyncEngineMode("new")
                    _migrationPreview.value = MigrationPreviewState.Hidden
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _migrationPreview.value = MigrationPreviewState.Error(e.message ?: "accept failed")
            }
        }
    }

    /** Build the prefilled GitHub-issue report for the current preview; the screen
     *  copies the body + opens the URL, then clears via [clearMigrationReport]. */
    fun reportMigrationProblem() {
        val summary = (_migrationPreview.value as? MigrationPreviewState.Loaded)?.summary ?: return
        _migrationReport.value = buildMigrationReport(summary, com.parachord.android.BuildConfig.VERSION_NAME)
    }

    fun clearMigrationReport() { _migrationReport.value = null }

    fun cancelMigration() { _migrationPreview.value = MigrationPreviewState.Hidden }

    /** Dev: run propagation for ONE playlist (scoped real-write validation) so a
     *  single playlist can be filled without firing the whole baseline run. */
    fun runPropagationForPlaylist(localPlaylistId: String, dryRun: Boolean) {
        viewModelScope.launch {
            _propagating.value = true
            try {
                syncEngine.runNwayPropagationForPlaylist(localPlaylistId, dryRun = dryRun)
            } finally {
                _propagating.value = false
            }
        }
    }

    /** Dev/recovery: wipe all N-way baselines + per-provider tokens so the next
     *  sync re-seeds from scratch (recovers a playlist stuck by the pre-fix
     *  executor). */
    fun resetNwayState() {
        viewModelScope.launch { syncEngine.resetNwayState() }
    }

    /** Loaded .axe plugins — drives the dynamic plugin list in Settings. */
    val loadedPlugins: StateFlow<List<com.parachord.shared.plugin.PluginManager.PluginInfo>> =
        pluginManager.plugins

    // ── Plugin configurable fields (Subsonic; plan parachord-mobile#664) ──

    /** One plugin's Test connection result. */
    sealed interface PluginConnectionTest {
        data object Running : PluginConnectionTest
        data class Ok(val resultCount: Int) : PluginConnectionTest
        data class Failed(val message: String) : PluginConnectionTest
    }

    /** Field values being edited, per plugin id (field key → value). */
    private val _pluginConfigValues = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())
    val pluginConfigValues: StateFlow<Map<String, Map<String, String>>> = _pluginConfigValues.asStateFlow()

    /** A plug-in's own switches (`settings.switches`, #992) as its sheet draws them, per plugin id. */
    private val _pluginSwitchRows = MutableStateFlow<Map<String, List<com.parachord.shared.plugin.PluginSwitchRowState>>>(emptyMap())
    val pluginSwitchRows: StateFlow<Map<String, List<com.parachord.shared.plugin.PluginSwitchRowState>>> = _pluginSwitchRows.asStateFlow()

    /** Turn one of a plug-in's own switches on or off; saved as a JSON boolean in its config. */
    fun setPluginSwitch(pluginId: String, key: String, on: Boolean) {
        viewModelScope.launch {
            pluginUserConfig.setSwitch(pluginId, key, on)
            _pluginSwitchRows.value = _pluginSwitchRows.value + (pluginId to pluginUserConfig.switchRows(pluginId))
        }
    }

    /** Test connection results, per plugin id. */
    private val _pluginConnectionTests = MutableStateFlow<Map<String, PluginConnectionTest>>(emptyMap())
    val pluginConnectionTests: StateFlow<Map<String, PluginConnectionTest>> = _pluginConnectionTests.asStateFlow()

    /** The plugins' own `isConfigured` answers, per plugin id. */
    private val _pluginConfigured = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val pluginConfigured: StateFlow<Map<String, Boolean>> = _pluginConfigured.asStateFlow()

    /** Refresh the configured state of every plugin with configurable fields (Settings opens, plugins load). */
    fun refreshPluginConfiguredStates() {
        viewModelScope.launch {
            for (plugin in pluginManager.plugins.value.filter {
                it.configFields.isNotEmpty() && com.parachord.shared.plugin.PluginUserConfig.usesGenericSettings(it.id)
            }) {
                refreshPluginConfigured(plugin.id)
            }
        }
    }

    /** A plugin's configurable fields, in manifest order. */
    fun pluginConfigFields(pluginId: String): List<com.parachord.shared.plugin.PluginManager.PluginConfigField> =
        pluginUserConfig.fields(pluginId)

    /** Load a plugin's saved config into [pluginConfigValues] for editing. */
    fun loadPluginConfig(pluginId: String) {
        viewModelScope.launch {
            val values = mutableMapOf<String, String>()
            for (field in pluginUserConfig.fields(pluginId)) {
                values[field.key] = pluginUserConfig.value(pluginId, field)
            }
            _pluginConfigValues.value = _pluginConfigValues.value + (pluginId to values)
            _pluginSwitchRows.value = _pluginSwitchRows.value + (pluginId to pluginUserConfig.switchRows(pluginId))
            refreshPluginConfigured(pluginId)
        }
    }

    /**
     * A plug-in's `dynamic-select` choices (#398): what its `listModels(config)`
     * answered, and whether a read is running. An answer that listed nothing
     * leaves its manifest's `fallbackOptions` in place, with Refresh models.
     */
    data class PluginModels(
        val loading: Boolean = false,
        val options: List<com.parachord.shared.plugin.PluginManager.PluginConfigOption> = emptyList(),
    )

    private val _pluginModels = MutableStateFlow<Map<String, PluginModels>>(emptyMap())
    val pluginModels: StateFlow<Map<String, PluginModels>> = _pluginModels.asStateFlow()

    /**
     * Ask the plug-in for its model list with the config it has now (desktop's
     * `fetchDynamicModels`): the sheet's first open, and after a change to the
     * endpoint or the dialect, which decide what its server serves.
     */
    fun loadPluginModels(pluginId: String, values: Map<String, String>? = null) {
        if (pluginManager.plugins.value.firstOrNull { it.id == pluginId }?.let {
                com.parachord.shared.plugin.PluginFields.modelField(it.configFields)
            } == null
        ) {
            return
        }
        viewModelScope.launch {
            _pluginModels.value = _pluginModels.value + (pluginId to PluginModels(loading = true))
            val options = try {
                // The sheet's own values when it has them (a base URL typed but
                // not yet saved), else the stored ones — then its live list, else
                // its manifest's own choices (shared precedence).
                pluginManager.modelChoices(
                    pluginId,
                    values?.let { com.parachord.shared.plugin.PluginFields.configJsonOf(it) }
                        ?: pluginUserConfig.configJson(pluginId),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SettingsVM", "Failed to load models for $pluginId: ${e.message}")
                emptyList()
            }
            _pluginModels.value = _pluginModels.value + (pluginId to PluginModels(loading = false, options = options))
        }
    }

    /**
     * A chat/generate meta-service's on switch: desktop's `config.enabled`
     * (#398). Null until the plug-in has one (never switched).
     */
    private val _pluginAiEnabled = MutableStateFlow<Map<String, Boolean?>>(emptyMap())
    val pluginAiEnabled: StateFlow<Map<String, Boolean?>> = _pluginAiEnabled.asStateFlow()

    fun loadPluginAiEnabled(pluginId: String) {
        viewModelScope.launch {
            _pluginAiEnabled.value = _pluginAiEnabled.value + (pluginId to pluginUserConfig.enabledFlag(pluginId))
        }
    }

    /** Switch an AI plug-in on or off (its `config.enabled`); a chat offers it from then on. */
    fun setPluginAiEnabled(pluginId: String, enabled: Boolean) {
        viewModelScope.launch {
            // The switch shows what the store holds: a write that fails (a
            // locked keystore) leaves it reading as it was.
            val stored = try {
                pluginUserConfig.setEnabled(pluginId, enabled)
                enabled
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SettingsVM", "Couldn't switch $pluginId: ${e.message}")
                pluginUserConfig.enabledFlag(pluginId) ?: false
            }
            _pluginAiEnabled.value = _pluginAiEnabled.value + (pluginId to stored)
        }
    }

    /** Save the plugin's fields (passwords to the secure store) and re-test its readiness. */
    fun savePluginConfig(pluginId: String, values: Map<String, String>) {
        viewModelScope.launch {
            val fields = pluginUserConfig.fields(pluginId)
            // What was saved before this edit, to tell a change from a re-save.
            val before = fields.associate { it.key to pluginUserConfig.value(pluginId, it) }
            pluginUserConfig.save(pluginId, values)
            // A changed endpoint, dialect or key changes what the server can
            // serve, so its model list is read again (desktop's refetchModels, #398).
            if (com.parachord.shared.plugin.PluginFields.saveRefetchesModelList(fields, before, values)) {
                loadPluginModels(pluginId)
            }
            loadPluginConfig(pluginId)
            // Another server (#872): its library is read again in full.
            pluginLibraries.configChanged(pluginId)
            // Its love rows follow whether it's set up (#861).
            lovesService.refreshRows()
        }
    }

    /** Run the plugin's own search as a connection test: it throws with the server's status in the message when the credentials are wrong. */
    fun testPluginConnection(pluginId: String) {
        viewModelScope.launch {
            _pluginConnectionTests.value = _pluginConnectionTests.value + (pluginId to PluginConnectionTest.Running)
            val result = try {
                val raw = pluginManager.searchForConnectionTest(pluginId)
                val count = raw?.let {
                    runCatching {
                        (kotlinx.serialization.json.Json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonArray)?.size
                    }.getOrNull()
                } ?: 0
                PluginConnectionTest.Ok(count)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                PluginConnectionTest.Failed(e.message ?: "Connection failed")
            }
            _pluginConnectionTests.value = _pluginConnectionTests.value + (pluginId to result)
        }
    }

    // ── A server's playlists (#872, desktop's PluginPlaylists) ───────

    /** Each plug-in's Playlists section (shared `loadPluginPlaylists`), per plugin id. */
    private val _pluginPlaylists =
        MutableStateFlow<Map<String, com.parachord.shared.playlist.PluginPlaylistsState>>(emptyMap())
    val pluginPlaylists: StateFlow<Map<String, com.parachord.shared.playlist.PluginPlaylistsState>> =
        _pluginPlaylists.asStateFlow()

    /** Read [pluginId]'s playlists, showing the skeleton while it reads. */
    fun loadPluginPlaylists(pluginId: String) {
        _pluginPlaylists.value = _pluginPlaylists.value +
            (pluginId to com.parachord.shared.playlist.PluginPlaylistsState.Loading)
        viewModelScope.launch {
            val state = com.parachord.shared.playlist.loadPluginPlaylists(
                pluginId,
                getPlaylists = { pluginManager.getPlaylists(it) },
                isImported = { playlistUrlImporter.isImported(it) },
            )
            _pluginPlaylists.value = _pluginPlaylists.value + (pluginId to state)
        }
    }

    /**
     * After an import: mark the rows shown as Imported again (shared
     * `withImportedMarks`) without asking the server, so a list on screen is
     * never replaced by a failed read.
     */
    fun refreshPluginPlaylistMarks(pluginId: String) {
        viewModelScope.launch {
            val shown = _pluginPlaylists.value[pluginId] ?: return@launch
            val marked = com.parachord.shared.playlist.withImportedMarks(shown) { playlistUrlImporter.isImported(it) }
            // Only over the list it marked: a reload started meanwhile wins.
            if (_pluginPlaylists.value[pluginId] === shown) {
                _pluginPlaylists.value = _pluginPlaylists.value + (pluginId to marked)
            }
        }
    }

    private suspend fun refreshPluginConfigured(pluginId: String) {
        val configured = try {
            pluginManager.isPluginConfigured(pluginId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }
        _pluginConfigured.value = _pluginConfigured.value + (pluginId to configured)
    }

    // ── Dynamic AI Model Lists ───────────────────────────────────────

    private val _aiProviderModels = MutableStateFlow<Map<String, PluginModels>>(emptyMap())
    val aiProviderModels: StateFlow<Map<String, PluginModels>> = _aiProviderModels.asStateFlow()
    private val modelLoadJobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    fun aiModelDefault(providerId: String): String = pluginManager.modelDefault(providerId)

    /**
     * The models an AI provider's `.axe` plug-in offers, as iOS reads them
     * (`PluginManager.modelChoices`): its live `listModels`, else its
     * manifest's `fallbackOptions` (a static `select`'s `options`). Empty only
     * when the plug-in isn't loaded; the screen then shows its shared fallback list.
     */
    fun loadModelsForProvider(providerId: String, apiKeyOverride: String? = null) {
        modelLoadJobs[providerId]?.cancel()
        modelLoadJobs[providerId] = viewModelScope.launch {
            val previous = _aiProviderModels.value[providerId]?.options.orEmpty()
            _aiProviderModels.value = _aiProviderModels.value + (
                providerId to PluginModels(loading = true, options = previous)
            )
            val models = try {
                val apiKey = when {
                    apiKeyOverride == null -> settingsStore.getAiProviderApiKey(providerId) ?: ""
                    apiKeyOverride.isNotBlank() -> apiKeyOverride
                    else -> ""
                }
                pluginManager.modelChoices(providerId, pluginUserConfig.aiConfig(providerId, apiKey))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SettingsVM", "Failed to load models for $providerId: ${e.message}")
                emptyList()
            }
            _aiProviderModels.value = _aiProviderModels.value + (
                providerId to PluginModels(loading = false, options = models)
            )
        }
    }

    val themeMode: StateFlow<String> = settingsStore.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "system")

    val scrobblingEnabled: StateFlow<Boolean> = settingsStore.scrobblingEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val spotifyConnected: StateFlow<Boolean> = settingsStore.getSpotifyAccessTokenFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * The user's BYO Spotify Developer Client ID. Parachord ships no Spotify
     * key, so each user creates their own app at developer.spotify.com and
     * pastes the Client ID here. Empty = Spotify unusable (mirrors iOS).
     */
    val spotifyClientId: StateFlow<String> = settingsStore.getSpotifyClientIdFlow()
        .map { it ?: "" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** One-shot error surfaced when Connect is attempted without a Client ID. */
    val spotifyError: MutableStateFlow<String?> = MutableStateFlow(null)

    /** Whether a preferred Spotify device ID is saved. */
    val hasPreferredSpotifyDevice: StateFlow<Boolean> = settingsStore.getPreferredSpotifyDeviceIdFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val lastFmConnected: StateFlow<Boolean> = settingsStore.getLastFmSessionKeyFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val listenBrainzConnected: StateFlow<Boolean> = settingsStore.getListenBrainzTokenFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val libreFmConnected: StateFlow<Boolean> = settingsStore.getLibreFmSessionKeyFlow()
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val soundCloudConnected: StateFlow<Boolean> = settingsStore.getSoundCloudTokenFlow()
        .map { !it.isNullOrBlank() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val persistQueue: StateFlow<Boolean> = settingsStore.persistQueue
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Settings → Auto: what a tile on the car's Home does. */
    val carHomeTileTap: StateFlow<com.parachord.shared.car.CarHomeTileTap> = settingsStore.carHomeTileTap
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.car.CarHomeTileTap.DEFAULT)

    fun setCarHomeTileTap(tap: com.parachord.shared.car.CarHomeTileTap) {
        viewModelScope.launch { settingsStore.setCarHomeTileTap(tap) }
    }

    /** Settings → Auto: use Shuffleupagus to interpret natural-language voice requests. */
    val carVoiceAiIntent: StateFlow<Boolean> = settingsStore.carVoiceAiIntent
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setCarVoiceAiIntent(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setCarVoiceAiIntent(enabled) }
    }

    /** Playback Quality for plugin Widevine streams (desktop's keys and defaults). */
    val playbackQuality: StateFlow<com.parachord.shared.playback.drm.PlaybackQualityTier> = settingsStore.playbackQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.drm.PlaybackQualityTier.DEFAULT)
    val playbackAbr: StateFlow<Boolean> = settingsStore.playbackAbr
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_ABR)
    val playbackSpatial: StateFlow<Boolean> = settingsStore.playbackSpatial
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_SPATIAL)

    /** The three together, for each plug-in sheet's Playback quality line. */
    val playbackQualitySettings: StateFlow<com.parachord.shared.playback.drm.PlaybackQualitySettings> =
        kotlinx.coroutines.flow.combine(settingsStore.playbackQuality, settingsStore.playbackAbr, settingsStore.playbackSpatial) { t, a, s ->
            com.parachord.shared.playback.drm.PlaybackQualitySettings(t, a, s)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.drm.PlaybackQualitySettings())

    /** What can play Dolby Atmos here now (decoders read once, pass-through read each time): the Atmos switch's hint. */
    val audioCapabilities: com.parachord.shared.playback.drm.DeviceAudioCapabilities
        get() = com.parachord.android.playback.drm.AudioDecoders.capabilities

    /** The Playback Quality section's copy, naming the loaded plug-ins that follow it. */
    val playbackQualityCopy: StateFlow<com.parachord.shared.playback.drm.PlaybackQualityCopy> =
        pluginManager.plugins
            .map { com.parachord.shared.playback.drm.PlaybackQualityCopy.build(it, com.parachord.shared.playback.drm.PlaybackPlatform.ANDROID) }
            .stateIn(
                viewModelScope, SharingStarted.WhileSubscribed(5_000),
                com.parachord.shared.playback.drm.PlaybackQualityCopy.build(emptyList(), com.parachord.shared.playback.drm.PlaybackPlatform.ANDROID),
            )

    fun setPlaybackQuality(tier: com.parachord.shared.playback.drm.PlaybackQualityTier) {
        viewModelScope.launch { settingsStore.setPlaybackQuality(tier) }
    }

    fun setPlaybackAbr(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setPlaybackAbr(enabled) }
    }

    fun setPlaybackSpatial(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setPlaybackSpatial(enabled) }
    }

    // ── Storage Location (Internal storage vs removable SD card) ────────────

    sealed class StorageSwitchPrompt {
        data class Confirm(
            val target: com.parachord.shared.storage.StorageLocation,
            val decision: com.parachord.shared.storage.StorageSwitchDecision.Ready,
        ) : StorageSwitchPrompt()

        data class InsufficientSpace(
            val target: com.parachord.shared.storage.StorageLocation,
            val requiredBytes: Long,
            val availableBytes: Long,
        ) : StorageSwitchPrompt()
    }

    val selectedStorageLocation: StateFlow<com.parachord.shared.storage.StorageLocation> =
        storageLocationManager.selectedLocation

    val internalStorageVolume: StateFlow<com.parachord.shared.storage.StorageVolumeStatus> =
        storageLocationManager.internalVolume

    val sdCardStorageVolume: StateFlow<com.parachord.shared.storage.StorageVolumeStatus> =
        storageLocationManager.sdCardVolume

    val storageMigrationState: StateFlow<com.parachord.shared.storage.StorageMigrationState> =
        storageLocationManager.migrationState

    private val _pendingStorageSwitch = MutableStateFlow<StorageSwitchPrompt?>(null)
    val pendingStorageSwitch: StateFlow<StorageSwitchPrompt?> = _pendingStorageSwitch.asStateFlow()

    fun refreshStorageVolumes() {
        viewModelScope.launch {
            storageLocationManager.refreshVolumes()
        }
    }

    fun requestStorageLocationSwitch(target: com.parachord.shared.storage.StorageLocation) {
        if (storageMigrationState.value is com.parachord.shared.storage.StorageMigrationState.Migrating) return
        viewModelScope.launch {
            when (val decision = storageLocationManager.evaluateSwitch(target)) {
                com.parachord.shared.storage.StorageSwitchDecision.AlreadySelected -> Unit
                com.parachord.shared.storage.StorageSwitchDecision.TargetUnavailable -> {
                    _toastEvents.emit(
                        com.parachord.shared.storage.StorageLocationCopy.errorToast(
                            com.parachord.shared.storage.StorageMigrationError.TARGET_UNAVAILABLE,
                            target,
                        ),
                    )
                }
                is com.parachord.shared.storage.StorageSwitchDecision.InsufficientSpace -> {
                    _pendingStorageSwitch.value = StorageSwitchPrompt.InsufficientSpace(
                        target = target,
                        requiredBytes = decision.requiredBytes,
                        availableBytes = decision.availableBytes,
                    )
                }
                is com.parachord.shared.storage.StorageSwitchDecision.Ready -> {
                    _pendingStorageSwitch.value = StorageSwitchPrompt.Confirm(
                        target = target,
                        decision = decision,
                    )
                }
            }
        }
    }

    fun dismissStorageSwitchPrompt() {
        _pendingStorageSwitch.value = null
    }

    fun confirmStorageLocationSwitch(target: com.parachord.shared.storage.StorageLocation) {
        _pendingStorageSwitch.value = null
        storageLocationManager.startSwitchLocation(target)
    }

    /**
     * Consume a terminal [StorageMigrationState] (Completed or Failed) once so
     * Settings shows a toast even if the user navigated away during migration
     * and returned after it finished.
     */
    fun consumeStorageMigrationFeedback(
        state: com.parachord.shared.storage.StorageMigrationState,
    ): String? {
        val message = when (state) {
            is com.parachord.shared.storage.StorageMigrationState.Completed ->
                com.parachord.shared.storage.StorageLocationCopy.completedToast(state.target)
            is com.parachord.shared.storage.StorageMigrationState.Failed ->
                com.parachord.shared.storage.StorageLocationCopy.errorToast(
                    error = state.reason,
                    target = state.target,
                    requiredBytes = state.requiredBytes,
                    availableBytes = state.availableBytes,
                )
            else -> return null
        }
        storageLocationManager.clearMigrationFeedback()
        return message
    }

    // ── Stream Cache (Subsonic & Amazon Music only; ExoPlayer SimpleCache) ───

    val streamCacheEnabled: StateFlow<Boolean> = settingsStore.streamCacheEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.DEFAULT_STREAM_CACHE_ENABLED)

    val streamCacheMaxBytes: StateFlow<Long> = settingsStore.streamCacheMaxBytes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.parachord.shared.playback.PlaybackCacheLimitPreset.DEFAULT.bytes)

    val streamCacheUsageBytes: StateFlow<Long> = exoPlayerStreamCache.cacheUsageBytes

    fun setStreamCacheEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setStreamCacheEnabled(enabled) }
    }

    fun setStreamCacheMaxBytes(maxBytes: Long) {
        viewModelScope.launch { settingsStore.setStreamCacheMaxBytes(maxBytes) }
    }

    fun refreshStreamCacheUsage() {
        exoPlayerStreamCache.refreshUsage()
    }

    fun clearStreamCache() {
        viewModelScope.launch {
            exoPlayerStreamCache.clearCache()
            _toastEvents.emit(com.parachord.shared.playback.PlaybackCacheCopy.CLEARED_TOAST)
        }
    }

    // ── Offline Playback ─────────────────────────────────────────────

    val offlineWifiOnly: StateFlow<Boolean> = settingsStore.offlineWifiOnlyFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val preferDownloadedOverPriority: StateFlow<Boolean> = settingsStore.preferDownloadedOverPriorityFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val offlineStorageBytes: StateFlow<Long> = offlinePlaylistManager.totalStorageBytes
    val offlineDownloadedTrackCount: StateFlow<Int> = offlinePlaylistManager.downloadedTrackCount
    val offlinePlaylistCount: StateFlow<Int> = offlinePlaylistManager.offlinePlaylistIds
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    fun setOfflineWifiOnly(wifiOnly: Boolean) {
        viewModelScope.launch { settingsStore.setOfflineWifiOnly(wifiOnly) }
    }

    fun setPreferDownloadedOverPriority(prefer: Boolean) {
        viewModelScope.launch { settingsStore.setPreferDownloadedOverPriority(prefer) }
    }

    fun clearAllOfflineDownloads() {
        viewModelScope.launch {
            offlinePlaylistManager.clearAllDownloads()
            _toastEvents.emit(com.parachord.shared.offline.OfflineCopy.CLEARED_TOAST)
        }
    }

    /** Set of disabled metadata provider names (e.g. "discogs", "wikipedia"). */
    val disabledMetaProviders: StateFlow<Set<String>> = settingsStore.getDisabledMetaProvidersFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Plugins explicitly disabled by the user. */
    val disabledPlugins: StateFlow<Set<String>> = settingsStore.getDisabledPluginsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        viewModelScope.launch { settingsStore.setPluginEnabled(pluginId, enabled) }
    }

    /** Save an API key for a plugin (stored as {pluginId}_api_key in DataStore). */
    fun savePluginApiKey(pluginId: String, apiKey: String) {
        viewModelScope.launch { settingsStore.setAiProviderApiKey(pluginId, apiKey) }
    }

    fun clearPluginApiKey(pluginId: String) {
        viewModelScope.launch { settingsStore.clearAiProviderApiKey(pluginId) }
    }

    /** Check if a plugin has a stored API key (synchronous for composable use). */
    fun hasPluginApiKey(pluginId: String): Boolean {
        return kotlinx.coroutines.runBlocking {
            settingsStore.getAiProviderApiKey(pluginId) != null
        }
    }

    /**
     * Plugin sync status for the Settings UI — drives the spinner on the
     * "Check for updates" button and the result banner/toast.
     */
    sealed class PluginSyncStatus {
        data object Idle : PluginSyncStatus()
        data object Syncing : PluginSyncStatus()
        data class Done(val added: Int, val updated: Int, val failed: Int) : PluginSyncStatus()
        data class Error(val message: String) : PluginSyncStatus()
    }

    private val _pluginSyncStatus = MutableStateFlow<PluginSyncStatus>(PluginSyncStatus.Idle)
    val pluginSyncStatus: StateFlow<PluginSyncStatus> = _pluginSyncStatus.asStateFlow()

    /** Manually trigger plugin sync from marketplace. */
    fun syncPlugins() {
        if (_pluginSyncStatus.value is PluginSyncStatus.Syncing) return // Already running
        viewModelScope.launch {
            _pluginSyncStatus.value = PluginSyncStatus.Syncing
            try {
                val result = pluginSyncService.sync()
                _pluginSyncStatus.value = PluginSyncStatus.Done(
                    added = result.added.size,
                    updated = result.updated.size,
                    failed = result.failed.size,
                )
                Log.d("SettingsVM", "Plugin sync: ${result.added.size} added, ${result.updated.size} updated, ${result.failed.size} failed")
            } catch (e: Exception) {
                Log.w("SettingsVM", "Plugin sync failed: ${e.message}")
                _pluginSyncStatus.value = PluginSyncStatus.Error(e.message ?: "Sync failed")
            }
            // Auto-clear status after 4s so the banner goes away
            kotlinx.coroutines.delay(4000)
            if (_pluginSyncStatus.value !is PluginSyncStatus.Syncing) {
                _pluginSyncStatus.value = PluginSyncStatus.Idle
            }
        }
    }

    val resolverOrder: StateFlow<List<String>> = settingsStore.getResolverOrderFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // ── Resolver enable/disable (#213, iOS/desktop parity) ────────────
    // User intent (`active_resolvers`): resolvers the user wants ON. The
    // shared ResolverCoordinator gates native resolvers on this set and
    // ResolverScoring filters cached sources/badges on it, so removing an id
    // here fully disables a resolver for playback AND the UI — without
    // disconnecting (the credential/connection state is untouched). Empty =
    // "all on" (the legacy default), so the FIRST disable seeds the full live
    // catalog minus that id (otherwise an empty→{id-removed} write would
    // accidentally disable every OTHER resolver, including bandcamp's .axe).
    val activeResolvers: StateFlow<Set<String>> = settingsStore.getActiveResolversFlow()
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Native resolvers with a real implementation, used to seed `active_resolvers`. */
    private val nativeResolverIds = listOf("spotify", "applemusic", "soundcloud", "localfiles")

    /** The full live resolver catalog (native + loaded resolve-capable .axe, mobile-allowed). */
    private fun resolverCatalogIds(): List<String> {
        val axe = loadedPlugins.value
            .filter { it.capabilities["resolve"] == true && it.capabilities["mobile"] != false }
            .map { it.id }
        return (nativeResolverIds + axe).distinct()
    }

    /** Empty `active_resolvers` = all on. */
    fun isResolverEnabled(id: String, active: Set<String>): Boolean = active.isEmpty() || id in active

    /**
     * Toggle a resolver on/off WITHOUT disconnecting (#213). Writes only
     * `active_resolvers` (the coordinator + scoring gate) — NOT `disabled_plugins`,
     * so the connection state is left intact; turning Spotify or Apple Music off
     * here also stops their metadata calls (`metadataProvidersOff`, #701) (a resolver
     * toggle ≠ a service kill). On a fresh `active_resolvers` (all-on default) the
     * set is first seeded with the full catalog so only [id] is affected.
     */
    fun setResolverEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            val current = settingsStore.getActiveResolvers()
            val base = (if (current.isEmpty()) resolverCatalogIds() else current).toMutableSet()
            if (enabled) base.add(id) else base.remove(id)
            settingsStore.setActiveResolvers(base.toList())
            if (enabled) {
                // "Enable X" is the one on switch now (#707): a hidden old kill
                // switch (the sheet's second "Enabled", `disabled_plugins` /
                // `disabled_meta_providers`) mustn't keep it off.
                if (id in settingsStore.getDisabledPlugins()) settingsStore.setPluginEnabled(id, true)
                if (id in settingsStore.getDisabledMetaProviders()) settingsStore.setMetaProviderEnabled(id, true)
                // Back where the user ranked it (desktop's insertRemembered).
                val order = settingsStore.getResolverOrder()
                if (id !in order) {
                    settingsStore.setResolverOrder(
                        com.parachord.shared.resolver.ResolverOrderMemory.insertRemembered(order, id, settingsStore.getResolverOrderMemory()),
                    )
                }
            }
        }
    }

    // ── Plug-in switches and status (#707, desktop parachord#1505) ────

    /** "Play from X" off (`playback_off_resolvers`). */
    val playbackOffResolvers: StateFlow<Set<String>> = settingsStore.getPlaybackOffResolversFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** "Use metadata from X" off (`metadata_off_resolvers`). */
    val metadataOffResolvers: StateFlow<Set<String>> = settingsStore.getMetadataOffResolversFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** "Use recommendations from X" off (`recommendations_off_resolvers`). */
    val recommendationsOffResolvers: StateFlow<Set<String>> = settingsStore.getRecommendationsOffResolversFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** "Show my library in the Collection" off (`library_off_resolvers`, #872). */
    val libraryOffResolvers: StateFlow<Set<String>> = settingsStore.getLibraryOffResolversFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** "Allow offline downloads" off (`offline_off_resolvers`). */
    val offlineOffResolvers: StateFlow<Set<String>> = settingsStore.getOfflineOffResolversFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** The status-capable plugins' replies (the account row). */
    val pluginStatuses: StateFlow<Map<String, com.parachord.shared.plugin.PluginStatusEntry>> = pluginStatusStore.statuses

    /** The plugins' plan limits. */
    val playbackLimits: StateFlow<Map<String, com.parachord.shared.home.PlaybackLimit>> = pluginStatusStore.limits

    /** The plug-ins that are on but don't play: unnumbered in the priority list. */
    val notPlayingResolvers: StateFlow<List<String>> = pluginStatusStore.notPlaying

    /**
     * What the app knows about each plug-in's sign-in (#782, desktop
     * parachord#1615 `pluginAccounts`): the host's own sign-ins (Spotify,
     * SoundCloud, Apple Music) with each status plug-in's reply over them
     * (shared `signedInMap`). A host sign-in is left out (no verdict) until its
     * check has answered: the stored token read, or MusicKit configured.
     */
    val pluginAccounts: StateFlow<Map<String, Boolean>> = kotlinx.coroutines.flow.combine(
        settingsStore.getSpotifyAccessTokenFlow().map<String?, Boolean?> { it != null },
        settingsStore.getSoundCloudTokenFlow().map<String?, Boolean?> { !it.isNullOrBlank() },
        kotlinx.coroutines.flow.combine(musicKitBridge.configured, musicKitBridge.authorized) { configured, authorized ->
            if (configured) authorized else null
        },
        pluginStatusStore.statuses,
    ) { spotify, soundCloud, appleMusic, statuses ->
        val host = buildMap {
            spotify?.let { put("spotify", it) }
            soundCloud?.let { put("soundcloud", it) }
            appleMusic?.let { put("applemusic", it) }
        }
        com.parachord.shared.plugin.signedInMap(host, statuses)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun setPlaybackOn(id: String, on: Boolean) {
        viewModelScope.launch { settingsStore.setPluginSwitchOn(SettingsStore.PLAYBACK_OFF_RESOLVERS, id, on) }
    }

    fun setMetadataOn(id: String, on: Boolean) {
        viewModelScope.launch { settingsStore.setPluginSwitchOn(SettingsStore.METADATA_OFF_RESOLVERS, id, on) }
    }

    fun setRecommendationsOn(id: String, on: Boolean) {
        viewModelScope.launch { settingsStore.setPluginSwitchOn(SettingsStore.RECOMMENDATIONS_OFF_RESOLVERS, id, on) }
    }

    fun setLibraryOn(id: String, on: Boolean) {
        viewModelScope.launch { settingsStore.setPluginSwitchOn(SettingsStore.LIBRARY_OFF_RESOLVERS, id, on) }
    }

    fun setOfflineOn(id: String, on: Boolean) {
        viewModelScope.launch { settingsStore.setPluginSwitchOn(SettingsStore.OFFLINE_OFF_RESOLVERS, id, on) }
    }

    /** Reads the plugins' status again: when Settings or one plugin's sheet opens. */
    fun refreshPluginStatus(id: String? = null) {
        viewModelScope.launch {
            if (id == null) pluginStatusStore.refreshAll() else pluginStatusStore.refresh(id)
        }
    }

    private val _pluginSessionBusy = MutableStateFlow<String?>(null)
    /** The plugin whose Sign in / Sign out is running, or null. */
    val pluginSessionBusy: StateFlow<String?> = _pluginSessionBusy.asStateFlow()

    private val _pluginSessionMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One message per Sign in / Sign out, for a toast. */
    val pluginSessionMessages: SharedFlow<String> = _pluginSessionMessages.asSharedFlow()

    /** The account row's Sign in / Sign out: the plugin's own method, then its status again. */
    fun pluginSession(id: String, name: String, signIn: Boolean) {
        if (_pluginSessionBusy.value != null) return
        _pluginSessionBusy.value = id
        // Not the view model's scope: a sign-in waits for the person, who may
        // leave Settings meanwhile; the result still lands in the store.
        sessionScope.launch {
            try {
                val result = if (signIn) pluginStatusStore.signIn(id, name) else pluginStatusStore.signOut(id, name)
                _pluginSessionMessages.tryEmit(result.message)
            } finally {
                _pluginSessionBusy.value = null
            }
        }
    }

    private val sessionScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.w("SettingsVM", "Plugin session failed: ${e.message}") },
    )

    /** Re-enable a resolver when it (re)connects, so a prior disable doesn't persist
     *  through a disconnect/reconnect. No-op when `active_resolvers` is the all-on default. */
    private fun ensureResolverEnabledOnConnect(id: String) {
        viewModelScope.launch {
            val current = settingsStore.getActiveResolvers()
            if (current.isNotEmpty() && id !in current) {
                settingsStore.setActiveResolvers(current + id)
            }
        }
    }

    fun setResolverOrder(order: List<String>) {
        viewModelScope.launch { settingsStore.setResolverOrder(order) }
    }

    /**
     * A drag in the priority list: [playing] in its new order. The saved order
     * keeps every other plug-in (off, not playing, not connected) right after
     * the one it followed (desktop's `rememberOrder`), not appended to the end,
     * and the same ranking is remembered in `resolver_order_memory`.
     */
    fun reorderResolvers(playing: List<String>) {
        viewModelScope.launch {
            val current = settingsStore.getResolverOrder()
            val memory = settingsStore.getResolverOrderMemory().ifEmpty { current }
            val ranked = com.parachord.shared.resolver.ResolverOrderMemory.rememberOrder(
                com.parachord.shared.resolver.ResolverOrderMemory.rememberOrder(memory, current),
                playing,
            )
            settingsStore.setResolverOrderMemory(ranked)
            settingsStore.setResolverOrder(ranked)
        }
    }

    val chatGptConnected: StateFlow<Boolean> = settingsStore.getAiProviderApiKeyFlow("chatgpt")
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val claudeConnected: StateFlow<Boolean> = settingsStore.getAiProviderApiKeyFlow("claude")
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val geminiConnected: StateFlow<Boolean> = settingsStore.getAiProviderApiKeyFlow("gemini")
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val sendListeningHistory: StateFlow<Boolean> = settingsStore.getSendListeningHistoryFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setSendListeningHistory(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setSendListeningHistory(enabled) }
    }

    /** Tracks Libre.fm auth error state for UI feedback. */
    val libreFmAuthError: MutableStateFlow<String?> = MutableStateFlow(null)

    fun setPersistQueue(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setPersistQueue(enabled)
            if (!enabled) queuePersistence.clearPersistedQueue()
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch { settingsStore.setThemeMode(mode) }
    }

    fun setScrobbling(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setScrobblingEnabled(enabled) }
    }

    /**
     * Save (or clear, when blank) the BYO Spotify Client ID. Clearing any
     * prior Connect error since a fresh save is a new attempt. A Client ID
     * gain/loss flips Spotify's usability (mirrors iOS `setSpotifyClientId`).
     */
    fun setSpotifyClientId(id: String) {
        val trimmed = id.trim()
        viewModelScope.launch { settingsStore.setSpotifyClientId(trimmed) }
        spotifyError.value = null
    }

    /** Launch the Spotify OAuth flow using the user's stored BYO Client ID. */
    fun connectSpotify() {
        viewModelScope.launch {
            val clientId = settingsStore.getSpotifyClientId()?.trim().orEmpty()
            if (clientId.isBlank()) {
                spotifyError.value = "Enter your Spotify Client ID first."
                return@launch
            }
            spotifyError.value = null
            oAuthManager.launchSpotifyAuth(clientId)
            ensureResolverEnabledOnConnect("spotify")
        }
    }

    fun connectLastFm(apiKey: String) {
        oAuthManager.launchLastFmAuth(apiKey)
    }

    fun disconnectSpotify() {
        viewModelScope.launch { settingsStore.clearSpotifyTokens() }
    }

    fun clearPreferredSpotifyDevice() {
        viewModelScope.launch { settingsStore.clearPreferredSpotifyDeviceId() }
    }

    fun disconnectLastFm() {
        viewModelScope.launch { settingsStore.clearLastFmSession() }
    }

    // --- Apple Music ---

    val appleMusicDeveloperToken: StateFlow<String?> = settingsStore.getAppleMusicDeveloperTokenFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val appleMusicStorefront: StateFlow<String?> = settingsStore.getAppleMusicStorefrontFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val appleMusicConfigured: StateFlow<Boolean> = musicKitBridge.configured

    val appleMusicAuthorized: StateFlow<Boolean> = musicKitBridge.authorized

    fun setAppleMusicDeveloperToken(token: String) {
        viewModelScope.launch {
            settingsStore.setAppleMusicDeveloperToken(token)
            musicKitBridge.configure()
        }
    }

    fun setAppleMusicStorefront(storefront: String) {
        viewModelScope.launch { settingsStore.setAppleMusicStorefront(storefront) }
    }

    /** Per-resolver dB offsets (desktop parity). Applied by PlaybackController
     *  (ExoPlayer gain) and SpotifyPlaybackHandler (Connect device volume). */
    private val _resolverVolumeOffsets = MutableStateFlow<Map<String, Int>>(emptyMap())
    val resolverVolumeOffsets: StateFlow<Map<String, Int>> = _resolverVolumeOffsets

    init {
        viewModelScope.launch {
            _resolverVolumeOffsets.value = settingsStore.getResolverVolumeOffsets()
        }
    }

    fun setResolverVolumeOffset(resolverId: String, db: Int) {
        val clamped = db.coerceIn(ResolverVolume.MIN_OFFSET_DB, ResolverVolume.MAX_OFFSET_DB)
        // Optimistic: the slider must track the finger, not the disk write.
        _resolverVolumeOffsets.value = _resolverVolumeOffsets.value + (resolverId to clamped)
        viewModelScope.launch {
            settingsStore.setResolverVolumeOffsets(_resolverVolumeOffsets.value)
        }
        // Playing from this resolver now? Apply it at once (debounced there).
        playbackController.onResolverVolumeOffsetChanged(resolverId)
    }

    private val _appleMusicConnecting = MutableStateFlow(false)
    val appleMusicConnecting: StateFlow<Boolean> = _appleMusicConnecting

    /** One-shot user-facing messages for the Settings screen to surface. */
    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    fun connectAppleMusic() {
        viewModelScope.launch {
            _appleMusicConnecting.value = true
            try {
                val authorized = musicKitBridge.authorize()
                if (authorized) {
                    ensureResolverEnabledOnConnect("applemusic")
                } else if (!AppleMusicTokenExpiry.isExpired(
                        settingsStore.getAppleMusicDeveloperToken(),
                    )
                ) {
                    // Never drop this on the floor. Discarding authorize()'s
                    // result is half of why the Sept 2026 expiry presented as
                    // "Connect does nothing at all".
                    //
                    // The expired-key case is deliberately excluded: the
                    // bridge already emitted developerTokenExpired, which
                    // MainViewModel surfaces app-wide with the accurate
                    // message. Toasting here too would just double it.
                    _toastEvents.emit("Couldn't connect to Apple Music — please try again")
                }
            } finally {
                _appleMusicConnecting.value = false
            }
        }
    }

    fun disconnectAppleMusic() {
        viewModelScope.launch {
            settingsStore.clearAppleMusicDeveloperToken()
            musicKitBridge.disconnect()
            // Also drop AM from the enabled-sync-providers set so the
            // sync engine stops trying to call AM endpoints with a
            // missing/cleared MUT.
            val current = settingsStore.getEnabledSyncProviders()
            settingsStore.setEnabledSyncProviders(current - "applemusic")
        }
    }

    // ── Apple Music sync (Phase 6) ──────────────────────────────────
    // Multi-provider sync is keyed on `enabled_sync_providers` in
    // DataStore; this exposes the AM-specific bit reactively for the
    // settings toggle. The toggle is only visible when AM is
    // authorized (MUT present); the reactive flow recomputes whenever
    // either input changes. Spotify keeps its existing dedicated
    // toggle (sync_enabled boolean) for backward compatibility — both
    // signals feed the same sync engine.
    val appleMusicSyncEnabled: StateFlow<Boolean> =
        settingsStore.getEnabledSyncProvidersFlow()
            .map { "applemusic" in it }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setAppleMusicSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val current = settingsStore.getEnabledSyncProviders()
            val next = if (enabled) current + "applemusic" else current - "applemusic"
            settingsStore.setEnabledSyncProviders(next)
        }
    }

    // ── ListenBrainz sync (Task 19) ──────────────────────────────────
    // Mirrors the AM toggle above. Only visible when LB is authorized
    // (token present). Writes to enabled_sync_providers, which the
    // multi-provider sync engine reads on every cycle. Loved tracks
    // continue to sync separately via the scrobbler pipeline — this
    // toggle controls playlist sync (push Parachord playlists to LB).
    val listenBrainzSyncEnabled: StateFlow<Boolean> =
        settingsStore.getEnabledSyncProvidersFlow()
            .map { "listenbrainz" in it }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setListenBrainzSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val current = settingsStore.getEnabledSyncProviders()
            val next = if (enabled) current + "listenbrainz" else current - "listenbrainz"
            settingsStore.setEnabledSyncProviders(next)
        }
    }

    // --- SoundCloud ---

    /**
     * Why the last SoundCloud sign-in didn't finish (port 8888 busy, SoundCloud
     * refused the code), or null.
     */
    val soundCloudSignInError: StateFlow<String?> = oAuthManager.soundCloudSignInError

    /**
     * Whether the user has saved their own SoundCloud app credentials. Optional:
     * without them, Connect signs in to Parachord's built-in app.
     */
    val soundCloudCredentialsSaved: StateFlow<Boolean> = settingsStore.getSoundCloudClientIdFlow()
        .map { !it.isNullOrBlank() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun saveSoundCloudCredentials(clientId: String, clientSecret: String) {
        viewModelScope.launch {
            settingsStore.setSoundCloudCredentials(clientId, clientSecret)
        }
    }

    fun connectSoundCloud() {
        viewModelScope.launch {
            oAuthManager.launchSoundCloudAuth()
        }
        ensureResolverEnabledOnConnect("soundcloud")
    }

    fun disconnectSoundCloud() {
        viewModelScope.launch { settingsStore.clearSoundCloudToken() }
    }

    fun clearSoundCloudCredentials() {
        viewModelScope.launch { settingsStore.clearSoundCloudCredentials() }
    }

    // --- ListenBrainz ---

    /** Error state for LB token validation feedback. */
    val listenBrainzAuthError: MutableStateFlow<String?> = MutableStateFlow(null)

    fun setListenBrainzToken(token: String) {
        listenBrainzAuthError.value = null
        viewModelScope.launch {
            // Validate the token and extract the username (mirrors desktop's validateToken)
            val username = listenBrainzClient.validateToken(token)
            if (username != null) {
                settingsStore.setListenBrainzToken(token)
                settingsStore.setListenBrainzUsername(username)
                Log.d("SettingsVM", "ListenBrainz connected as: $username")
                // Send what was queued for ListenBrainz meanwhile (#718).
                scrobbleManager.retryQueued("listenbrainz")
            } else {
                listenBrainzAuthError.value = UiMessages.LISTENBRAINZ_INVALID_TOKEN
            }
        }
    }

    fun disconnectListenBrainz() {
        viewModelScope.launch {
            settingsStore.clearListenBrainzToken()
            settingsStore.clearListenBrainzUsername()
        }
    }

    // --- Libre.fm ---

    fun connectLibreFm(username: String, password: String) {
        libreFmAuthError.value = null
        viewModelScope.launch {
            val result = libreFmScrobbler.authenticate(username, password)
            if (result == null) {
                libreFmAuthError.value = "Authentication failed. Check your credentials."
            } else {
                // Send what was queued for Libre.fm meanwhile (#718).
                scrobbleManager.retryQueued("librefm")
            }
        }
    }

    fun disconnectLibreFm() {
        viewModelScope.launch { settingsStore.clearLibreFmSession() }
    }

    // --- Meta provider enable/disable ---

    fun setMetaProviderEnabled(providerName: String, enabled: Boolean) {
        viewModelScope.launch { settingsStore.setMetaProviderEnabled(providerName, enabled) }
    }

    private val aiModelFlows = mutableMapOf<String, StateFlow<String>>()

    fun saveAiProviderConfig(providerId: String, apiKey: String, model: String) {
        viewModelScope.launch {
            settingsStore.setAiProviderApiKey(providerId, apiKey)
            if (model.isNotBlank()) settingsStore.setAiProviderModel(providerId, model)
            loadModelsForProvider(providerId, apiKey)
        }
    }

    fun saveAiModel(providerId: String, model: String) {
        viewModelScope.launch { settingsStore.setAiProviderModel(providerId, model) }
    }

    /** Get the currently saved model for a provider (cached per provider to avoid recomposition resets). */
    fun getAiModel(providerId: String): StateFlow<String> =
        aiModelFlows.getOrPut(providerId) {
            settingsStore.getAiProviderModelFlow(providerId)
                .stateIn(viewModelScope, SharingStarted.Eagerly, "")
        }

    fun clearAiProvider(providerId: String) {
        viewModelScope.launch {
            settingsStore.clearAiProviderApiKey(providerId)
            loadModelsForProvider(providerId, apiKeyOverride = "")
        }
    }

    // --- Local Files Scanning ---

    val scanProgress: StateFlow<ScanProgress> = mediaScanner.progress

    fun scanLocalFiles() {
        viewModelScope.launch { mediaScanner.scan() }
    }

    // --- Concert Providers (Ticketmaster / SeatGeek) ---

    val ticketmasterConnected: StateFlow<Boolean> = settingsStore.getTicketmasterApiKeyFlow()
        .map { !it.isNullOrBlank() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val seatGeekConnected: StateFlow<Boolean> = settingsStore.getSeatGeekClientIdFlow()
        .map { !it.isNullOrBlank() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setTicketmasterApiKey(key: String) {
        viewModelScope.launch { settingsStore.setTicketmasterApiKey(key) }
    }

    fun clearTicketmasterApiKey() {
        viewModelScope.launch { settingsStore.clearTicketmasterApiKey() }
    }

    fun setSeatGeekClientId(id: String) {
        viewModelScope.launch { settingsStore.setSeatGeekClientId(id) }
    }

    fun clearSeatGeekClientId() {
        viewModelScope.launch { settingsStore.clearSeatGeekClientId() }
    }

    // --- Concert Location ---

    val concertLocation: StateFlow<com.parachord.android.data.store.ConcertLocation> =
        settingsStore.getConcertLocationFlow()
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                com.parachord.android.data.store.ConcertLocation(null, null, null, 50),
            )

    fun setConcertLocation(lat: Double, lon: Double, city: String) {
        viewModelScope.launch { settingsStore.setConcertLocation(lat, lon, city) }
    }

    // --- Loved tracks (#861): Import, Push and Send through the love providers ---

    /** Each love provider's Settings rows (shared `loveRowsView`). */
    val loveRows: StateFlow<Map<String, com.parachord.shared.loves.LoveRowsView>> =
        lovesService.rowsFlow(
            settingsStore,
            libraryRepository.getAllTracks().map { com.parachord.shared.repository.lovedTracks(it) },
            kotlinx.coroutines.flow.combine(
                com.parachord.shared.loves.loveAccountChanges(settingsStore),
                pluginManager.plugins,
            ) { a, p -> a to p },
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** The question an import asks before it also loves on other services: (service, question). */
    private val _loveImportQuestion =
        MutableStateFlow<Pair<String, com.parachord.shared.loves.LoveImportStart.Confirm>?>(null)
    val loveImportQuestion: StateFlow<Pair<String, com.parachord.shared.loves.LoveImportStart.Confirm>?> =
        _loveImportQuestion.asStateFlow()

    /** "Push loves to X". */
    fun setLovePushEnabled(service: String, enabled: Boolean) {
        viewModelScope.launch { settingsStore.setLovePushEnabled(service, enabled) }
    }

    /** "Send N loved tracks to X". It runs on the loves service, so leaving Settings doesn't stop it. */
    fun sendLoves(service: String) = lovesService.startSend(service)

    /** "Import loved tracks": asks first when the loves will also go to other services. */
    fun importLoves(service: String) {
        viewModelScope.launch {
            when (val start = lovesService.prepareImport(service)) {
                is com.parachord.shared.loves.LoveImportStart.Confirm -> _loveImportQuestion.value = service to start
                is com.parachord.shared.loves.LoveImportStart.Blocked -> Unit // already a notice
                com.parachord.shared.loves.LoveImportStart.Ready -> lovesService.startImport(service)
                com.parachord.shared.loves.LoveImportStart.NotAvailable -> Unit
            }
        }
    }

    /** The answer to [loveImportQuestion]. */
    fun answerLoveImport(confirmed: Boolean) {
        val (service, _) = _loveImportQuestion.value ?: return
        _loveImportQuestion.value = null
        if (confirmed) lovesService.startImport(service, crossConfirmed = true) else lovesService.cancelImport(service)
    }
}
