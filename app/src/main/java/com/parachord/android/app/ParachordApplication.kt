package com.parachord.android.app

import android.app.Application
import com.parachord.android.data.metadata.ImageEnrichmentService
import com.parachord.android.di.androidModule
import com.parachord.android.enrichment.CrossResolverEnrichmentScheduler
import com.parachord.android.playlist.HostedPlaylistScheduler
import com.parachord.shared.di.sharedModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class ParachordApplication : Application() {

    private val hostedPlaylistScheduler: HostedPlaylistScheduler by inject()
    private val imageEnrichmentService: ImageEnrichmentService by inject()
    private val crossResolverEnrichmentScheduler: CrossResolverEnrichmentScheduler by inject()
    private val announcementsRepository: com.parachord.shared.repository.AnnouncementsRepository by inject()
    private val trackTombstoneService: com.parachord.shared.sync.TrackTombstoneService by inject()
    private val settingsStore: com.parachord.android.data.store.SettingsStore by inject()
    private val sqlDriver: app.cash.sqldelight.db.SqlDriver by inject()
    private val kvStore: com.parachord.shared.store.KvStore by inject()
    private val mediaScanner: com.parachord.android.data.scanner.MediaScanner by inject()
    private val pluginStatusStore: com.parachord.shared.plugin.PluginStatusStore by inject()
    private val syncScheduler: com.parachord.android.sync.SyncScheduler by inject()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(CurrentActivityHolder)
        // Undoes the launcher swap the deleted CAL drive UI did on cars (#922):
        // its PackageManager state outlives the update, and would otherwise
        // leave an upgraded car with no Parachord icon.
        com.parachord.android.car.CarLauncherRestore.apply(this)
        startKoin {
            androidContext(this@ParachordApplication)
            modules(sharedModule, androidModule)
        }
        // Hosted XSPF polling is orthogonal to Spotify sync — it should run
        // whenever the app has hosted playlists, regardless of sync settings.
        // The scheduler short-circuits when there are no hosted rows.
        hostedPlaylistScheduler.startInAppTimer()
        hostedPlaylistScheduler.enableWorkManagerPolling()

        // Slow-trickle cross-resolver enrichment (#150): backfills
        // streaming-service IDs for local-files-only tracks so the
        // Achordion contribution loop closes for the ~30% of users who
        // never connect a streaming service. 24h periodic, unmetered +
        // battery-not-low. Idempotent via WorkManager KEEP policy.
        crossResolverEnrichmentScheduler.enable()

        // A copy of a plug-in's link import names that plug-in by its manifest
        // name (#884). A property, since SyncEngine is bound with singleOf; set
        // here because every entry point (a screen, a sync worker) runs this first.
        org.koin.core.context.GlobalContext.get().get<com.parachord.shared.sync.SyncEngine>().pluginNameOf = { id ->
            org.koin.core.context.GlobalContext.get().get<com.parachord.shared.plugin.PluginManager>().manifestName(id)
        }

        // Build the merged Collection now (#713), so its first rebuild has
        // usually finished before a tab or an album page reads it, and start
        // the plug-ins' libraries (#872): their cached rows, then a refresh.
        appScope.launch {
            try {
                org.koin.core.context.GlobalContext.get().get<com.parachord.shared.library.CollectionRepository>()
                org.koin.core.context.GlobalContext.get().get<com.parachord.shared.library.PluginLibraries>().start()
                org.koin.core.context.GlobalContext.get()
                    .get<com.parachord.android.playback.storage.AndroidStorageLocationManager>()
                    .registerMediaReceiver(this@ParachordApplication)
                org.koin.core.context.GlobalContext.get().get<com.parachord.shared.offline.OfflinePlaylistManager>().start()
            } catch (e: Exception) {
                com.parachord.shared.platform.Log.w("ParachordApplication", "Collection not started: ${e.message}")
            }
        }

        // Library sync's schedule (the 15-minute in-app timer and the hourly
        // worker) while any provider syncs. Both were started only when a
        // provider was switched on, so a schedule cancelled by an older build's
        // Spotify stop (which also cancelled Apple Music's and ListenBrainz's)
        // never came back. The worker is KEEP, so this is idempotent.
        appScope.launch {
            try {
                val legacy = settingsStore.getSyncSettings().enabled
                if (com.parachord.shared.sync.isAnySyncProviderEnabled(legacy, settingsStore.getEnabledSyncProviders())) {
                    syncScheduler.startInAppTimer()
                    syncScheduler.enableWorkManagerSync()
                }
            } catch (_: Exception) {
                // Retried next launch.
            }
        }

        // Sweep tombstones older than the 365-day TTL once per launch (#172).
        // Fire-and-forget; never fail startup on a prune error.
        appScope.launch {
            try {
                val pruned = trackTombstoneService.pruneAll()
                if (pruned > 0) {
                    com.parachord.shared.platform.Log.d("ParachordApplication", "Pruned $pruned expired tombstones")
                }
            } catch (_: Exception) {
                // Background sweep; ignore failures.
            }
        }

        // One-time repair of track lengths saved in seconds instead of ms (#349).
        // Idempotent; never fail startup on it.
        appScope.launch {
            try {
                if (com.parachord.shared.db.DurationUnitMigration.runOnce(sqlDriver, kvStore)) {
                    com.parachord.shared.platform.Log.d("ParachordApplication", "Repaired seconds-stored track lengths")
                }
            } catch (_: Exception) {
                // Retried next launch (the flag is only set on success).
            }
        }

        // One-time repair of Apple Music library ids saved where a catalog id
        // belongs (#265). Idempotent; never fail startup on it.
        appScope.launch {
            try {
                if (com.parachord.shared.db.AppleMusicLibraryIdRepair.runOnce(sqlDriver, kvStore)) {
                    com.parachord.shared.platform.Log.d("ParachordApplication", "Cleared Apple Music library ids from catalog-id columns")
                }
            } catch (_: Exception) {
                // Retried next launch (the flag is only set on success).
            }
        }

        // One-time rescan that fills the file tags (#713) on files scanned before
        // they were stored. Only for a library that has scanned files and the
        // audio permission already granted; never asks. Never fail startup on it.
        appScope.launch {
            try {
                mediaScanner.rescanOnceForTags()
            } catch (_: Exception) {
                // Retried next launch.
            }
        }

        // One-time redate of collection items saved as 1970 (#508). Never fail startup on it.
        appScope.launch {
            try {
                if (com.parachord.shared.db.CollectionAddedAtRepair.runOnce(sqlDriver, kvStore)) {
                    com.parachord.shared.platform.Log.d("ParachordApplication", "Redated collection items saved with addedAt = 0")
                }
            } catch (_: Exception) {
                // Retried next launch (the flag is only set on success).
            }
        }

        // BYO Spotify Client ID migration: Parachord no longer ships a
        // built-in Spotify key, so a token minted under the old built-in
        // client is unusable. If no Client ID is set but a stale Spotify
        // token exists, clear it so the fleet stops refreshing on the
        // removed key and the user gets a clean reconnect with their own
        // Client ID (mirrors iOS's launch-time stale-token prune). This is
        // a hard BYO cutover — existing users must reconnect.
        appScope.launch {
            try {
                val clientId = settingsStore.getSpotifyClientId()?.trim().orEmpty()
                if (clientId.isBlank() &&
                    (settingsStore.getSpotifyAccessToken() != null ||
                        settingsStore.getSpotifyRefreshToken() != null)
                ) {
                    settingsStore.clearSpotifyTokens()
                    com.parachord.shared.platform.Log.d(
                        "ParachordApplication",
                        "Cleared stale Spotify token (no BYO Client ID set)",
                    )
                }
            } catch (_: Exception) {
                // Background migration; ignore failures.
            }
        }

        // Keep playlist covers in step with their tracks. At launch, every
        // playlist whose cover is missing, provider stock art, or a mosaic of
        // covers it no longer has gets a fresh 2x2 mosaic (a database-only
        // check; unchanged playlists cost nothing). While the app runs, every
        // track write (sync pull, edit, hosted XSPF update) re-checks that
        // playlist. Rebuilds are bounded (MAX_PLAYLIST_REGEN_CONCURRENCY=4).
        appScope.launch {
            try {
                imageEnrichmentService.watchTrackChanges()
                imageEnrichmentService.regenerateAllPlaylistMosaics()
            } catch (_: Exception) {
                // Background pass; don't take down the app on a failure.
            }
        }

        // The status-capable plugins (capabilities.status, #707): their plan
        // limits decide what plays, so read them once the plugins load.
        appScope.launch {
            try {
                pluginStatusStore.refreshAll()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }

        // Announcements feed (#127). Fire-and-forget cold-start refresh —
        // populates the home-screen banner StateFlow before HomeScreen
        // collects it. Failures inside listAnnouncements() return an empty
        // list and the banner just hides. The MainActivity.onResume path
        // (gated to 6h) handles subsequent foreground returns.
        appScope.launch {
            try {
                announcementsRepository.refreshNow()
            } catch (_: Exception) {
                // Swallow; banner stays hidden until next foreground refresh.
            }
        }
    }
}
