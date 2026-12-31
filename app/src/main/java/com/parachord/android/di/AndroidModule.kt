package com.parachord.android.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.parachord.android.ai.AiChatService
import com.parachord.android.ai.AiRecommendationService
import com.parachord.shared.recommendations.releaseDateLookup
import com.parachord.android.ai.ChatCardEnricher
import com.parachord.android.ai.ChatContextProvider
import com.parachord.android.ai.providers.ChatGptProvider
import com.parachord.android.ai.providers.ClaudeProvider
import com.parachord.android.ai.providers.GeminiProvider
import com.parachord.android.ai.tools.DjToolExecutor
import com.parachord.android.auth.OAuthManager
import com.parachord.android.data.auth.AndroidAuthTokenProvider
import com.parachord.android.data.auth.AndroidOAuthTokenRefresher
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.api.auth.OAuthTokenRefresher
import com.parachord.android.bridge.JsBridge
import com.parachord.shared.plugin.PluginFileAccess
// SpotifyApi (Retrofit) deleted in Phase 9E.1.8 — replaced by
// com.parachord.shared.api.SpotifyClient bound in sharedModule
import com.parachord.android.data.db.dao.*
import com.parachord.shared.db.DriverFactory
import com.parachord.shared.metadata.DiscogsProvider
import com.parachord.android.data.metadata.ImageEnrichmentService
import com.parachord.android.data.metadata.LastFmProvider
import com.parachord.android.data.metadata.MbidEnrichmentService
import com.parachord.android.data.metadata.MetadataService
import com.parachord.android.data.metadata.MusicBrainzProvider
import com.parachord.android.data.metadata.SpotifyProvider
import com.parachord.shared.metadata.WikipediaProvider
import com.parachord.android.data.network.NetworkMonitor
import com.parachord.android.data.repository.*
import com.parachord.shared.repository.trackArtwork
import com.parachord.android.data.scanner.MediaScanner
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.deeplink.DeepLinkHandler
import com.parachord.android.deeplink.DeepLinkViewModel
import com.parachord.android.deeplink.ExternalLinkResolver
import com.parachord.android.playback.*
import com.parachord.android.playback.handlers.*
import com.parachord.android.playback.scrobbler.*
import com.parachord.android.playlist.HostedPlaylistPoller
import com.parachord.android.playlist.HostedPlaylistScheduler
import com.parachord.android.playlist.PlaylistImportManager
import com.parachord.android.ui.components.CatalogAlbumMenuViewModel
import com.parachord.android.ui.screens.playlists.ServicePlaylistViewModel
import com.parachord.android.plugin.PluginManager
import com.parachord.android.plugin.PluginSyncService
import com.parachord.android.resolver.AndroidResolverRuntime
import com.parachord.android.resolver.ResolverManager
import com.parachord.android.resolver.ResolverScoring
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.sync.AppleMusicSyncProvider
import com.parachord.android.sync.SpotifySyncProvider
import com.parachord.android.sync.SyncEngine
import com.parachord.shared.sync.ListenBrainzSyncProvider
import com.parachord.android.sync.SyncScheduler
import com.parachord.android.ui.MainViewModel
import com.parachord.android.ui.screens.album.AlbumViewModel
import com.parachord.android.ui.screens.artist.ArtistViewModel
import com.parachord.android.ui.screens.chat.ChatViewModel
import com.parachord.android.ui.screens.discover.*
import com.parachord.android.ui.screens.friends.FriendDetailViewModel
import com.parachord.android.ui.screens.friends.FriendsViewModel
import com.parachord.android.ui.screens.history.HistoryViewModel
import com.parachord.android.ui.screens.home.HomeViewModel
import com.parachord.android.ui.screens.library.LibraryViewModel
import com.parachord.android.ui.screens.nowplaying.NowPlayingViewModel
import com.parachord.android.ui.screens.playlists.*
import com.parachord.android.ui.screens.search.SearchViewModel
import com.parachord.android.ui.screens.settings.BackupViewModel
import com.parachord.android.ui.screens.settings.SettingsViewModel
import com.parachord.android.ui.screens.sync.PlaylistSyncChannelsViewModel
import com.parachord.android.ui.screens.sync.SyncViewModel
import com.parachord.android.widget.MiniPlayerWidgetUpdater
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.bind
import org.koin.dsl.module
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.TimeUnit

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Android Koin module — provides all Android-specific dependencies.
 * Replaces the 4 Hilt modules: ApiModule, AppModule, DatabaseModule, ScrobblerModule.
 */
val androidModule = module {

    // ── Core Infrastructure ──────────────────────────────────────────

    single {
        com.parachord.shared.config.AppConfig(
            achordionBearerToken = com.parachord.android.BuildConfig.ACHORDION_BEARER_TOKEN,
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
            lastFmSharedSecret = com.parachord.android.BuildConfig.LASTFM_SHARED_SECRET,
            // BYO — Parachord ships no Spotify key; the user adds theirs in
            // Settings → Spotify (stored via SettingsStore.setSpotifyClientId).
            spotifyClientId = "",
            soundCloudClientId = com.parachord.android.BuildConfig.SOUNDCLOUD_CLIENT_ID,
            soundCloudClientSecret = com.parachord.android.BuildConfig.SOUNDCLOUD_CLIENT_SECRET,
            appleMusicDeveloperToken = com.parachord.android.BuildConfig.APPLE_MUSIC_DEVELOPER_TOKEN,
            ticketmasterApiKey = com.parachord.android.BuildConfig.TICKETMASTER_API_KEY,
            seatGeekClientId = com.parachord.android.BuildConfig.SEATGEEK_CLIENT_ID,
            userAgent = com.parachord.android.net.parachordUserAgent(com.parachord.android.BuildConfig.VERSION_NAME),
            parachordClient = "android",
            appVersion = com.parachord.android.BuildConfig.VERSION_NAME,
            isDebug = com.parachord.android.BuildConfig.DEBUG,
        )
    }

    single {
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }

    single {
        OkHttpClient.Builder()
            // Identify the app on every outbound request. MusicBrainz
            // specifically rate-limits / 403s requests with the default
            // okhttp/x.y.z User-Agent — without this, Fresh Drops and
            // Critical Darlings artwork fetches both fail. Good practice
            // for every other API too.
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header(
                        "User-Agent",
                        com.parachord.android.net.parachordUserAgent(com.parachord.android.BuildConfig.VERSION_NAME),
                    )
                    .build()
                chain.proceed(req)
            }
            .addInterceptor(redactingLoggingInterceptor())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    single<DataStore<Preferences>> { androidContext().dataStore }

    single { DriverFactory(androidContext()).createDriver() }
    single {
        val driver = get<app.cash.sqldelight.db.SqlDriver>()
        // Belt-and-suspenders: existing installs upgraded from the original
        // Room v12 schema won't pick up new tables through SQLDelight's
        // version machinery. Every .sq in this project uses CREATE TABLE IF
        // NOT EXISTS and is safe to re-run; we explicitly run the ones added
        // after the initial port here so the app never starts with a missing
        // table.
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS sync_playlist_link (
                localPlaylistId TEXT NOT NULL,
                providerId      TEXT NOT NULL,
                externalId      TEXT NOT NULL,
                syncedAt        INTEGER NOT NULL,
                PRIMARY KEY (localPlaylistId, providerId)
            )""".trimIndent(),
            0,
        )
        // Multi-provider sync: separate "syncedFrom" source-of-record table.
        // One row per local playlist (at most one pull source), distinct from
        // sync_playlist_link's (localPlaylistId, providerId) many-push-targets.
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS sync_playlist_source (
                localPlaylistId TEXT NOT NULL PRIMARY KEY,
                providerId      TEXT NOT NULL,
                externalId      TEXT NOT NULL,
                snapshotId      TEXT,
                ownerId         TEXT,
                syncedAt        INTEGER NOT NULL
            )""".trimIndent(),
            0,
        )
        // Hosted XSPF polling columns. SQLite has no ADD COLUMN IF NOT EXISTS,
        // so a second run throws "duplicate column name" — harmless, swallow it.
        for (col in listOf("sourceUrl", "sourceContentHash")) {
            try {
                driver.execute(null, "ALTER TABLE playlists ADD COLUMN $col TEXT", 0)
            } catch (_: Exception) {
                // Column already present (idempotent on repeat launches).
            }
        }
        // Multi-provider sync: snapshotId lets us detect remote-side changes
        // per-link. Same idempotent ALTER pattern as above.
        try {
            driver.execute(null, "ALTER TABLE sync_playlist_link ADD COLUMN snapshotId TEXT", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        try {
            driver.execute(null, "ALTER TABLE sync_playlist_link ADD COLUMN pendingAction TEXT", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        try {
            driver.execute(null, "ALTER TABLE playlists ADD COLUMN localOnly INTEGER NOT NULL DEFAULT 0", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // #269: writable (owned OR collaborative on the source). Read-only
        // followed playlists are 0 and never become push/mirror candidates.
        try {
            driver.execute(null, "ALTER TABLE playlists ADD COLUMN writable INTEGER NOT NULL DEFAULT 1", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // Playlist freshness (PlaylistFreshness): when the tracks last changed
        // and how many that change added. Existing rows start unstamped.
        try {
            driver.execute(null, "ALTER TABLE playlists ADD COLUMN tracksChangedAt INTEGER", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        try {
            driver.execute(null, "ALTER TABLE playlists ADD COLUMN lastChangeAdded INTEGER NOT NULL DEFAULT 0", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // How a link import updates (PlaylistUpdateMode); NULL keeps what it did before.
        try {
            driver.execute(null, "ALTER TABLE playlists ADD COLUMN autoUpdate INTEGER", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // N-way reconciliation redesign: persist ISRC on playlist tracks so the
        // unify isrc-tier can bridge the same recording across services (different
        // recording-MBID / drifted title, same ISRC) — the no-false-drop fix.
        try {
            driver.execute(null, "ALTER TABLE playlist_tracks ADD COLUMN trackIsrc TEXT", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // Slow-trickle cross-resolver enrichment (#150): tracks the last time
        // we tried to backfill streaming-service IDs for a localfiles-only
        // track. Same idempotent ALTER pattern as above.
        try {
            driver.execute(null, "ALTER TABLE tracks ADD COLUMN crossResolverEnrichedAt INTEGER", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // Local-files ISRC capture (#238): persisted per-row from the file's ID3
        // TSRC tag at scan time. New installs get it from Track.sq's CREATE TABLE;
        // existing installs need this ALTER. (Unlike streaming ISRC — which stays
        // in-memory — local-file ISRC is intrinsic to the file, read once at scan.)
        try {
            driver.execute(null, "ALTER TABLE tracks ADD COLUMN isrc TEXT", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // Local files are library-only, not loves (#705). The ALTER succeeds only
        // on the launch that adds the column, so the scanned rows are marked
        // library-only exactly once; a heart added later is never undone.
        try {
            driver.execute(null, com.parachord.shared.db.LocalLibraryMigration.ADD_COLUMN, 0)
            driver.execute(null, com.parachord.shared.db.LocalLibraryMigration.MARK_SCANNED_LOCAL_FILES_LIBRARY_ONLY, 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // MusicBrainz ids a save knew (#1043, SavedRowFields). New installs get
        // them from Album.sq / Artist.sq; last in each CREATE (SELECT *).
        for (alter in listOf(
            "ALTER TABLE albums ADD COLUMN releaseGroupMbid TEXT",
            "ALTER TABLE artists ADD COLUMN mbid TEXT",
        )) {
            try {
                driver.execute(null, alter, 0)
            } catch (_: Exception) {
                // Column already present (idempotent on repeat launches).
            }
        }
        // File tags of local files (#713): album artist, disc, track and year.
        // New installs get them from Track.sq's CREATE TABLE. After the #705
        // inCollection ALTER, so the columns stay in the CREATE's order (SELECT *).
        for (alter in listOf(
            "ALTER TABLE tracks ADD COLUMN fileAlbumArtist TEXT",
            "ALTER TABLE tracks ADD COLUMN discNumber INTEGER",
            "ALTER TABLE tracks ADD COLUMN trackNumber INTEGER",
            "ALTER TABLE tracks ADD COLUMN year INTEGER",
        )) {
            try {
                driver.execute(null, alter, 0)
            } catch (_: Exception) {
                // Column already present (idempotent on repeat launches).
            }
        }
        // MediaScanner no longer writes album rows (#713): drop the ones it wrote,
        // once, so local albums stop looking saved. iOS never wrote them.
        kotlinx.coroutines.runBlocking {
            com.parachord.shared.library.LocalAlbumRowsMigration.runOnce(get()) { sql -> driver.execute(null, sql, 0) }
        }
        // ListenBrainz playlist sync (#156): trackRecordingMbid carries the
        // recording MBID per-row so LB push/pull can identify tracks by MBID
        // (LB's only stable ID). New installs get the column from
        // PlaylistTrack.sq's CREATE TABLE; existing installs need this ALTER.
        try {
            driver.execute(null, "ALTER TABLE playlist_tracks ADD COLUMN trackRecordingMbid TEXT", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // N-way missingStreak gate (parachord/parachord#911): presence-tracking on
        // the hydration cache so a single transient complete-fetch omission of a
        // materialized track isn't read as a deletion. New installs get these from
        // TrackProviderIdCache.sq's CREATE; existing installs need these ALTERs.
        try {
            driver.execute(null, "ALTER TABLE track_provider_id_cache ADD COLUMN missingStreak INTEGER NOT NULL DEFAULT 0", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        try {
            driver.execute(null, "ALTER TABLE track_provider_id_cache ADD COLUMN lastSeenAt INTEGER", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // A friend's Last.fm profile hides its recent listening (desktop
        // parachord#1140). New installs get it from Friend.sq's CREATE.
        try {
            driver.execute(null, "ALTER TABLE friends ADD COLUMN hidesListening INTEGER NOT NULL DEFAULT 0", 0)
        } catch (_: Exception) {
            // Column already present (idempotent on repeat launches).
        }
        // N-way multimaster sync (Phase 1): the 3-way-merge baseline (ancestor)
        // per playlist + per-(playlist, provider) change-token/edit-time state.
        // New tables, isolated from the live canonical-source engine. New
        // installs get them from the .sq CREATE TABLEs; existing installs need
        // these explicit re-runs (same frozen-schema reason as above).
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS sync_playlist_baseline (
                localPlaylistId  TEXT NOT NULL PRIMARY KEY,
                baseline         TEXT NOT NULL,
                baselineSyncedAt INTEGER NOT NULL
            )""".trimIndent(),
            0,
        )
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS sync_playlist_nway (
                localPlaylistId TEXT NOT NULL,
                providerId      TEXT NOT NULL,
                changeToken     TEXT,
                editedAt        INTEGER,
                lastSyncedAt    INTEGER NOT NULL,
                PRIMARY KEY (localPlaylistId, providerId)
            )""".trimIndent(),
            0,
        )
        // Negative cache for provider-id hydration (incremental-materialization
        // Task 7): per (identityKey, providerId) the last hydration attempt so the
        // HydrationCoordinator can short-circuit known ids + cooldown repeated
        // misses instead of re-searching every track every sync.
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS track_provider_id_cache (
                identityKey   TEXT NOT NULL,
                providerId    TEXT NOT NULL,
                resolvedId    TEXT,
                lastAttemptAt INTEGER NOT NULL,
                attempts      INTEGER NOT NULL DEFAULT 0,
                missingStreak INTEGER NOT NULL DEFAULT 0,
                lastSeenAt    INTEGER,
                PRIMARY KEY (identityKey, providerId)
            )""".trimIndent(),
            0,
        )
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS offline_playlists (
                playlistId TEXT NOT NULL PRIMARY KEY,
                enabledAt  INTEGER NOT NULL
            )""".trimIndent(),
            0,
        )
        driver.execute(
            null,
            """CREATE TABLE IF NOT EXISTS offline_tracks (
                trackKey      TEXT NOT NULL PRIMARY KEY,
                title         TEXT NOT NULL,
                artist        TEXT NOT NULL,
                resolver      TEXT NOT NULL,
                pluginTrackId TEXT,
                fileName      TEXT,
                mimeType      TEXT,
                sizeBytes     INTEGER NOT NULL DEFAULT 0,
                status        TEXT NOT NULL,
                errorMessage  TEXT,
                updatedAt     INTEGER NOT NULL
            )""".trimIndent(),
            0,
        )
        // Track rows left behind by playlist deletes from before PlaylistDao.delete
        // removed them (foreign keys are off, so the cascade never ran).
        driver.execute(null, com.parachord.shared.db.OrphanPlaylistTracks.DELETE_ORPHANS, 0)
        com.parachord.shared.db.ParachordDb(driver)
    }

    // ShareManager builds Achordion entity-page share URLs (tracks/albums/
    // artists/playlists). Playlists are Achordion-only via their LB MBID anchor
    // (no go.parachord.com smart-link minting — see ShareManager kdoc / #138), so
    // it no longer needs SmartLinksClient.
    single {
        com.parachord.android.share.ShareManager(
            get(), get(), get(), get(), get(),
            com.parachord.shared.share.PlaylistShareCheck(get()) { get<SettingsStore>().getListenBrainzToken() },
        )
    }

    // Spotify Web API — migrated to shared Ktor client (SpotifyClient) in
    // Phase 9E.1.8. Binding lives in sharedModule; per-request auth via
    // AuthTokenProvider for AuthRealm.Spotify. Spotify is the OAuth refresh
    // canary — 401s on api.spotify.com flow through OAuthRefreshPlugin
    // (single-flight refresh, two-strikes → ReauthRequiredException).

    // Apple Music Library + Storefront API — migrated to shared Ktor
    // client (AppleMusicLibraryClient) in Phase 9E.1.7. Binding lives in
    // sharedModule; auth headers (dev-token + MUT) are applied per-request
    // via AuthTokenProvider for AuthRealm.AppleMusicLibrary.

    // ── DAOs ─────────────────────────────────────────────────────────

    single { TrackDao(get(), get()) }
    single { AlbumDao(get()) }
    single { ArtistDao(get()) }
    single { PlaylistDao(get()) }
    single { PlaylistTrackDao(get()) }
    single { FriendDao(get()) }
    single { ChatMessageDao(get(), get()) }
    single { SearchHistoryDao(get()) }
    single { SyncSourceDao(get()) }
    single { SyncPlaylistLinkDao(get()) }
    single { SyncPlaylistSourceDao(get()) }
    single { com.parachord.shared.db.dao.SyncPlaylistBaselineDao(get()) }
    single { com.parachord.shared.db.dao.SyncPlaylistNwayDao(get()) }
    single { com.parachord.shared.db.dao.TrackProviderIdCacheDao(get()) }
    single { com.parachord.shared.db.dao.OfflineDao(get()) }

    // ── Settings & Auth ──────────────────────────────────────────────

    // SecureTokenStore — Android impl is EncryptedSharedPreferences over Android
    // Keystore (AES-256-GCM). The interface lives in shared/commonMain so the
    // shared SettingsStore binds to it without an Android dep. security: C4.
    single<com.parachord.shared.store.SecureTokenStore> {
        com.parachord.shared.store.AndroidSecureTokenStore(androidContext())
    }
    // KvStore — KMP-friendly key-value store backed by SharedPreferences
    // (Phase 9B Stage 1). Stage 3 fully consolidates SettingsStore onto KvStore.
    single { com.parachord.shared.store.KvStoreFactory.create(androidContext()) }
    // Track remove tombstones (#172): durable "user removed this on purpose"
    // markers so sync doesn't re-import a deliberately-removed track. Stored as a
    // single JSON blob in a dedicated SharedPreferences file (independent of other
    // prefs), accessed via synchronous load/save lambdas to keep the shared store
    // KMP-pure. iOS will wire its own TombstoneStore backing when the shell lands.
    single<com.parachord.shared.sync.TombstoneStore> {
        val prefs = androidContext().getSharedPreferences(
            "parachord_tombstones",
            android.content.Context.MODE_PRIVATE,
        )
        com.parachord.shared.sync.KvTombstoneStore(
            loadBlob = { prefs.getString(com.parachord.shared.sync.KvTombstoneStore.KEY, null) },
            saveBlob = { value ->
                prefs.edit().putString(com.parachord.shared.sync.KvTombstoneStore.KEY, value).apply()
            },
        )
    }
    single {
        com.parachord.shared.sync.TrackTombstoneService(get(), androidKindTombstoneStores(androidContext()))
    }
    // Backup & restore (Settings › Backup): everything the app stores, in one
    // encrypted file. The service is shared; only the derived-cache cleaner is
    // Android's (iOS clears its own caches on its side).
    single {
        com.parachord.shared.backup.BackupService(
            driver = get(),
            kv = get(),
            secrets = get(),
            plugins = com.parachord.shared.backup.backupPluginFiles(get()),
            tombstones = get(),
            kindTombstones = androidKindTombstoneStores(androidContext()),
            appVersion = get<com.parachord.shared.config.AppConfig>().appVersion,
            platform = get<com.parachord.shared.config.AppConfig>().parachordClient,
            clearDerivedCaches = { com.parachord.android.backup.BackupCaches.clear(androidContext()) },
        )
    }
    // One-shot DataStore→KvStore migration (Phase 9B Stage 3). Runs the first
    // time SettingsStore accesses KvStore on an upgraded install; subsequent
    // launches see the `_migration_v1` marker and skip the copy.
    single<com.parachord.shared.store.SettingsMigration> {
        com.parachord.android.data.store.AndroidDataStoreMigration(get())
    }
    single {
        com.parachord.shared.settings.SettingsStore(
            secureStore = get(),
            kv = get(),
            migration = get(),
            appleMusicDeveloperTokenFallback = com.parachord.android.BuildConfig.APPLE_MUSIC_DEVELOPER_TOKEN,
        )
    } bind com.parachord.shared.sync.SyncSettingsProvider::class
    // SoundCloud token exchange + refresh (shared with iOS). The user's own
    // app credentials win, then the build's, then Parachord's built-in app
    // (signed in through the loopback listener, SoundCloudLoopback).
    single {
        val settingsStore: com.parachord.shared.settings.SettingsStore = get()
        com.parachord.shared.api.auth.SoundCloudAuth(
            httpClient = get(),
            settingsStore = settingsStore,
            credentials = {
                com.parachord.shared.api.auth.resolveSoundCloudCredentials(
                    settingsStore.getSoundCloudClientId(),
                    settingsStore.getSoundCloudClientSecret(),
                    com.parachord.android.BuildConfig.SOUNDCLOUD_CLIENT_ID,
                    com.parachord.android.BuildConfig.SOUNDCLOUD_CLIENT_SECRET,
                )
            },
        )
    }
    // SoundCloudAuth is passed lazily: it needs the HttpClient, whose token
    // refresher needs OAuthManager (an eager get() is a cycle that crashed
    // every launch, #500).
    single {
        OAuthManager(
            get(), get(), get(), get(),
            soundCloudAuthLazy = lazy { get<com.parachord.shared.api.auth.SoundCloudAuth>() },
            // Lazy: the Last.fm client and the scrobblers need the HttpClient, whose refresher needs
            // OAuthManager (#718; the #500 cycle).
            lastFmClientLazy = lazy { get<com.parachord.shared.api.LastFmClient>() },
            scrobbleManagerLazy = lazy { get<ScrobbleManager>() },
        )
    }
    singleOf(::NetworkMonitor)

    // Auth providers for the shared Ktor HTTP client (OAuthRefreshPlugin, etc.)
    single<AuthTokenProvider> { AndroidAuthTokenProvider(get(), get()) }
    single<OAuthTokenRefresher> { AndroidOAuthTokenRefresher(get(), get()) }

    // ── Playback ─────────────────────────────────────────────────────

    singleOf(::PlaybackStateHolder)
    singleOf(::QueueManager)
    singleOf(::QueuePersistence)
    singleOf(::PlaybackRouter)
    single {
        PlaybackController(
            context = androidContext(),
            stateHolder = get(),
            router = get(),
            queueManager = get(),
            queuePersistence = get(),
            scrobbleManager = get(),
            recentContextsTracker = get(),
            imageEnrichment = get(),
            mbidEnrichment = get(),
            lastFmClient = get(),
            resolverManager = get(),
            resolverScoring = get(),
            trackResolverCache = get(),
            widgetUpdater = get(),
            settingsStore = get(),
            networkMonitor = get(),
            offlinePlaylistManager = get(),
        )
    }
    singleOf(::JsScrobblePluginDispatcher)
    // Unfinished playlists, albums and mixes for Jump back in (#977). The store
    // shares SettingsStore's KvStore, the one a backup reads (RECENT_PLAY_CONTEXTS
    // is in BackupRules.notBackedUpKeys). The tracker runs on Main: QueueManager
    // is touched from the main thread.
    single { com.parachord.shared.home.RecentContextsStore(get<com.parachord.shared.store.KvStore>()) }
    // Albums in progress on other devices and apps, from listening history (#1034).
    single {
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val listenBrainz: com.parachord.shared.api.ListenBrainzClient = get()
        val lastFm: com.parachord.shared.api.LastFmClient = get()
        val metadata: com.parachord.shared.metadata.MetadataService = get()
        val lastFmApiKey = get<com.parachord.shared.config.AppConfig>().lastFmApiKey
        com.parachord.shared.home.ListenedAlbumsRefresher(
            history = { com.parachord.shared.home.listenHistory(settings, listenBrainz, lastFm, lastFmApiKey) },
            trackList = { title, artist -> metadata.loadAlbumTrackList(title, artist)?.tracks },
            store = get(),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.w("ListenedAlbums", "refresh failed", e) },
            ),
        )
    }
    single {
        com.parachord.shared.home.RecentContextsTracker(
            playbackState = get<PlaybackStateHolder>().state.map {
                com.parachord.shared.playback.scrobbler.ScrobbleState(
                    currentTrack = it.currentTrack,
                    isPlaying = it.isPlaying,
                    position = it.position,
                    duration = it.duration,
                )
            },
            queueManager = get(),
            listened = get<ScrobbleManager>().listened,
            store = get(),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                        android.util.Log.e("RecentContexts", "Uncaught: ${e.message}", e)
                    },
            ),
        )
    }
    // ScrobbleManager moved to shared/commonMain (#193). Forward the two
    // platform-coupled concerns: the playback-state flow (mapped from
    // PlaybackStateHolder) and the JS-plugin dispatch (achordion telemetry).
    single {
        val jsDispatcher = get<JsScrobblePluginDispatcher>()
        ScrobbleManager(
            settingsStore = get(),
            playbackStateFlow = get<PlaybackStateHolder>().state.map {
                com.parachord.shared.playback.scrobbler.ScrobbleState(
                    currentTrack = it.currentTrack,
                    isPlaying = it.isPlaying,
                    position = it.position,
                    duration = it.duration,
                )
            },
            scrobblers = get(),
            trackDao = get(),
            mbidEnrichment = get(),
            dispatchToPlugins = jsDispatcher::dispatch,
            // Native Achordion track-links submit on scrobble (#215) — reliable
            // link-cache pre-warm independent of the achordion .axe JS plugin.
            achordionClient = get(),
            // Full resolved-source set so the submit carries every high-confidence
            // per-service link, not just the flat trio (#276).
            resolvedSourcesFor = { track ->
                get<TrackResolverCache>().getSources(track.title, track.artist) ?: emptyList()
            },
            signInNotices = get(),
            // Listens a scrobbler didn't take, sent later (#718).
            failedQueue = get<com.parachord.shared.store.KvStore>().let { kv ->
                com.parachord.shared.playback.scrobbler.FailedScrobbleQueue(
                    load = { kv.getStringOrNull(com.parachord.shared.playback.scrobbler.FailedScrobbleQueue.KV_KEY) },
                    save = { kv.setString(com.parachord.shared.playback.scrobbler.FailedScrobbleQueue.KV_KEY, it) },
                )
            },
        )
    }
    singleOf(::SpotifyPlaybackHandler)
    singleOf(::AppleMusicPlaybackHandler)
    singleOf(::SoundCloudPlaybackHandler)
    singleOf(::SoundCloudWidgetBridge)
    single { com.parachord.shared.plugin.PluginUserConfig(
        plugins = { get<com.parachord.shared.plugin.PluginManager>().plugins.value },
        kv = get(),
        secureStore = get<com.parachord.shared.store.SecureTokenStore>(),
        onConfigSaved = { pluginId -> get<com.parachord.shared.plugin.PluginManager>().refreshConfiguredCache(pluginId) },
    ) }
    single { PluginStreamHandler(get(), get(), get()) }
    // A dead plug-in stream source (a Subsonic id a rescan replaced, #980): the
    // shared probe and recovery; this wiring re-asks the plug-in and saves the
    // fresh source to the cache, the saved rows and the queue.
    single { com.parachord.shared.playback.StreamUrlProbe(get()) }
    single { com.parachord.shared.playback.StaleSourceAttempts() }
    single { com.parachord.shared.playback.SavedPluginSources(get(), get()) }
    single {
        val coordinator: com.parachord.shared.resolver.ResolverCoordinator = get()
        val pluginManager: com.parachord.shared.plugin.PluginManager = get()
        val savedPluginSources: com.parachord.shared.playback.SavedPluginSources = get()
        // Lazy: the cache and playback are only needed once a recovery saves.
        val trackResolverCache = lazy { get<TrackResolverCache>() }
        val queueManager = lazy { get<QueueManager>() }
        val stateHolder = lazy { get<PlaybackStateHolder>() }
        com.parachord.shared.playback.StaleStreamRecovery(
            probe = get(),
            attempts = get(),
            // As iOS's IosResolverCoordinator.resolveSingle: one plug-in, live, no cache.
            resolveSingle = { pluginId, artist, title, album ->
                pluginManager.ensureInitialized()
                coordinator.resolveSingle(
                    resolverId = pluginId,
                    query = "$artist $title",
                    targetTitle = title,
                    targetArtist = artist,
                    album = album,
                )
            },
            saveRecovered = com.parachord.shared.playback.RecoveredSourceSaver(
                replaceCached = { track, fresh ->
                    trackResolverCache.value.replaceSource(track.key, fresh, track.title, track.artist, track.album)
                },
                replaceRows = savedPluginSources::replace,
                queueManager = { queueManager.value },
                // The current track is the controller's, on Main (the saver's main context).
                healCurrentTrack = { heal -> stateHolder.value.update { copy(currentTrack = currentTrack?.let(heal)) } },
            )::save,
        )
    }
    // Storage location selector (Internal storage vs removable SD card) for both
    // ExoPlayerStreamCache and offline playlist downloads.
    single<com.parachord.android.playback.storage.StorageVolumeProvider> {
        com.parachord.android.playback.storage.AndroidStorageVolumeProvider(androidContext())
    }
    single<com.parachord.android.playback.storage.StorageMigrationScheduler> {
        com.parachord.android.playback.storage.WorkManagerStorageMigrationScheduler(androidContext())
    }
    single {
        val playbackController = lazy { get<PlaybackController>() }
        com.parachord.android.playback.storage.AndroidStorageLocationManager(
            settingsStore = get(),
            volumeProvider = get(),
            streamCache = lazy { get<com.parachord.android.playback.cache.ExoPlayerStreamCache>() },
            offlinePlaylistManager = lazy { get<com.parachord.shared.offline.OfflinePlaylistManager>() },
            stopActiveLocalPlayback = { playbackController.value.releaseLocalStorageHandlesForMigration() },
            migrationScheduler = get(),
        )
    }
    single {
        val storageManager: com.parachord.android.playback.storage.AndroidStorageLocationManager = get()
        com.parachord.android.playback.cache.ExoPlayerStreamCache(
            context = androidContext(),
            settingsStore = get(),
            cacheDirProvider = storageManager::currentStreamCacheDir,
            awaitStorageReady = storageManager::awaitReady,
        )
    }
    // Generic offline playlists (shared OfflinePlaylistManager over persistent storage).
    single<com.parachord.shared.offline.OfflineAudioIo> {
        val storageManager: com.parachord.android.playback.storage.AndroidStorageLocationManager = get()
        com.parachord.android.playback.offline.AndroidOfflineAudioIo(
            baseHttpClient = get(),
            directoryProvider = storageManager::currentOfflineAudioDir,
            awaitReady = storageManager::awaitReady,
        )
    }
    single<com.parachord.shared.offline.OfflineSourceProvider> {
        val trackResolverCache: TrackResolverCache = get()
        val resolverManager: ResolverManager = get()
        com.parachord.shared.offline.SharedOfflineSourceProvider(
            pluginLibraries = get(),
            cachedSources = { track ->
                trackResolverCache.awaitLoaded()
                val key = com.parachord.android.resolver.trackKey(track.trackTitle, track.trackArtist)
                trackResolverCache.trackSources.value[key].orEmpty()
            },
            resolveMissing = { track, missingEligible ->
                resolverManager.resolveReport(
                    query = "${track.trackArtist} ${track.trackTitle}",
                    targetTitle = track.trackTitle,
                    targetArtist = track.trackArtist,
                    onlyResolvers = missingEligible,
                    targetIsrc = track.trackIsrc,
                    targetMbid = track.trackRecordingMbid,
                    album = track.trackAlbum,
                ).sources
            },
        )
    }
    single {
        val pluginManager: com.parachord.shared.plugin.PluginManager = get()
        val networkMonitor: NetworkMonitor = get()
        val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            com.parachord.shared.platform.Log.e(
                "OfflinePlaylistManager",
                "Uncaught offline coroutine error: ${throwable::class.simpleName}",
            )
        }
        com.parachord.shared.offline.OfflinePlaylistManager(
            offlineDao = get(),
            playlistTrackDao = get(),
            settingsStore = get(),
            pluginManager = pluginManager,
            audioIo = get(),
            sourceProvider = get(),
            hostPaths = com.parachord.shared.plugin.HostPlayback.ANDROID,
            getNotPlaying = { get<com.parachord.shared.plugin.PluginStatusStore>().notPlayingNow().toSet() },
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default + exceptionHandler,
            ),
            isUnmeteredNetwork = networkMonitor.isUnmetered,
        )
    }
    // The plugin-supplied Widevine path (capabilities.widevine: Amazon Music).
    single<com.parachord.android.playback.drm.PluginDrmJs> { com.parachord.android.playback.drm.PluginManagerDrmJs(get()) }
    single { com.parachord.android.playback.drm.PluginDrmSessions(get()) }
    single {
        com.parachord.android.playback.drm.PluginDrmHandler(
            pluginManager = get(),
            sessions = get(),
            js = get(),
            trackResolverCache = get(),
            settingsStore = get(),
            statusStore = lazy { get<com.parachord.shared.plugin.PluginStatusStore>() },
            signInPrompt = lazy { get<com.parachord.shared.plugin.PluginSignInPrompt>() },
        )
    }
    // Desktop's "sign in to X?" prompt after a not-signed-in refusal (#775, parachord#1523).
    single {
        com.parachord.shared.plugin.PluginSignInPrompt.create(
            pluginManager = get(),
            statusStore = get(),
            screenShowing = { com.parachord.android.app.CurrentActivityHolder.current != null },
        )
    }
    singleOf(::BandcampEmbedBridge)
    single { com.parachord.shared.playback.BandcampEmbedResolver(get()) }
    singleOf(::BandcampPlaybackHandler)
    // One Apple Music catalog limiter app-wide (Apple throttles per token):
    // MusicKit JS's catalog calls, the resolver's catalog search and the
    // plugin host's catalog reads share it.
    single { com.parachord.shared.api.MusicKitCatalogLimiter() }
    single {
        val settings = get<SettingsStore>()
        com.parachord.shared.api.AppleMusicCatalog(
            httpClient = get(),
            // The token MusicKit JS uses too: the one saved in Settings while
            // it's current, else the build's.
            developerToken = { settings.getAppleMusicDeveloperToken() },
            limiter = get(),
        )
    }
    single { com.parachord.shared.resolver.AppleMusicCatalogResolver(get(), get()) }
    singleOf(::MusicKitWebBridge)

    // ── Scrobblers (as set) ──────────────────────────────────────────

    singleOf(::LastFmScrobbler)
    singleOf(::ListenBrainzScrobbler)
    singleOf(::LibreFmScrobbler)
    single<Set<Scrobbler>> {
        setOf(get<LastFmScrobbler>(), get<ListenBrainzScrobbler>(), get<LibreFmScrobbler>())
    }

    // Loves (#861): the push, its retry queue, Send and the loved-tracks import,
    // through the love providers. Explicit binding: defaulted constructor
    // parameters, which singleOf would try to resolve (#37). The library
    // lambdas reach LibraryRepository lazily (it depends on this service).
    single {
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val trackDao: com.parachord.shared.db.dao.TrackDao = get()
        val musicBrainz: com.parachord.shared.api.MusicBrainzClient = get()
        val notices: com.parachord.shared.ui.PendingNotices = get()
        val koin = getKoin()
        val pluginManager: com.parachord.shared.plugin.PluginManager = get()
        // A plug-in's own loves (#861 step 2): `needs: serviceId` first looks for the
        // track's source on that service in the resolver cache (and a server's library).
        val pluginCalls = com.parachord.shared.loves.pluginLoveCalls(pluginManager, get()) { track ->
            koin.get<com.parachord.android.resolver.TrackResolverCache>().getSources(track.title, track.artist).orEmpty()
        }
        com.parachord.shared.loves.LovesService(
            builtIn = listOf(
                com.parachord.shared.loves.LastFmLoveProvider(settings, get(), get()),
                com.parachord.shared.loves.ListenBrainzLoveProvider(settings, get(), get(), musicBrainz),
            ),
            pluginProviders = com.parachord.shared.loves.pluginLoveProviders(pluginManager, pluginCalls),
            settingsStore = settings,
            tombstones = get(),
            lovedTracks = { com.parachord.shared.repository.lovedTracks(trackDao.getAll().first()) },
            insertImported = { rows -> koin.get<com.parachord.shared.repository.LibraryRepository>().addImportedLoves(rows) },
            lookupRecordingTitle = { mbid -> musicBrainz.lookupRecordingTitle(mbid) },
            notify = { message -> notices.post(message) },
        ).also { it.start() }
    }

    // ── Metadata ─────────────────────────────────────────────────────

    // MetadataService is constructed directly from the shared cascading
    // orchestrator. The Android wrapper class was eliminated in favor of
    // building the shared service inline here — the only meaningful
    // contribution of the old wrapper was the iTunes-search artwork
    // enrichment lambda that fixes Cover Art Archive 404s, which now
    // lives next to its only dependency (AppleMusicClient).
    single {
        val settingsStore: com.parachord.shared.settings.SettingsStore = get()
        val appleMusicClient: com.parachord.shared.api.AppleMusicClient = get()
        // The cascade's providers, shared with iOS (#595).
        val providers = get<com.parachord.shared.metadata.MetadataProviders>().all()

        val filesDir = androidContext().filesDir
        val artistImagesFile = java.io.File(filesDir, "artist_images_cache.json")
        val albumTracksFile = java.io.File(filesDir, "album_tracks_cache.json")
        val artistAlbumsFile = java.io.File(filesDir, "artist_albums_cache.json")
        val day = 24L * 60 * 60 * 1000
        com.parachord.shared.metadata.MetadataService(
            providers = providers,
            // Spotify and Apple Music only while their plug-ins are on (#701).
            getDisabledProviders = {
                com.parachord.shared.metadata.metadataProvidersOff(
                    disabledProviders = settingsStore.getDisabledMetaProviders(),
                    activeResolvers = settingsStore.getActiveResolvers(),
                    disabledPlugins = settingsStore.getDisabledPlugins(),
                )
            },
            enrichAlbumArtwork = { artistName, albums ->
                com.parachord.shared.metadata.upgradeCoverArtArchiveArtwork(appleMusicClient, artistName, albums)
            },
            // Persisted like iOS already does: artist images (History/Friends ask
            // for up to 50 per load), album tracklists and discographies (desktop
            // keeps both 30 days). Without these every launch refetched them.
            artistImageCacheRead = { com.parachord.android.data.cache.CacheFiles.read(artistImagesFile) },
            artistImageCacheWrite = { com.parachord.android.data.cache.CacheFiles.write(artistImagesFile, it) },
            albumTracksCache = com.parachord.shared.cache.PersistentJsonCache(
                com.parachord.shared.metadata.AlbumDetail.serializer(),
                read = { com.parachord.android.data.cache.CacheFiles.read(albumTracksFile) },
                write = { com.parachord.android.data.cache.CacheFiles.write(albumTracksFile, it) },
                ttlMs = 30 * day, maxEntries = 400, name = "album tracks",
            ),
            artistAlbumsCache = com.parachord.shared.cache.PersistentJsonCache(
                kotlinx.serialization.builtins.ListSerializer(com.parachord.shared.metadata.AlbumSearchResult.serializer()),
                read = { com.parachord.android.data.cache.CacheFiles.read(artistAlbumsFile) },
                write = { com.parachord.android.data.cache.CacheFiles.write(artistAlbumsFile, it) },
                ttlMs = 30 * day, maxEntries = 200, name = "artist albums",
            ),
            // #424: track lists and album search from the plugins' catalogs
            // (capabilities.albumSearch) when MusicBrainz can't supply them.
            albumCatalog = com.parachord.shared.metadata.AlbumCatalogLoader(
                resolvers = {
                    val plugins = get<com.parachord.shared.plugin.PluginManager>()
                    plugins.ensureInitialized()
                    plugins.albumSearchResolvers()
                },
                searchAlbums = { id, artist, title, text ->
                    get<com.parachord.shared.plugin.PluginManager>().searchAlbums(id, artist, title, text)
                },
                lookupAlbumFrom = { id, url -> get<com.parachord.shared.plugin.PluginManager>().lookupAlbumFrom(id, url) },
                activeResolverIds = { settingsStore.getActiveResolvers() },
                resolverOrder = { settingsStore.getResolverOrder() },
            ),
            // Artist-photo chain (desktop parachord#1141): the active resolvers
            // with capabilities.artistImage, then Deezer's public search.
            artistImageResolvers = {
                get<com.parachord.shared.plugin.PluginManager>().artistImageResolverIds(
                    active = settingsStore.getActiveResolvers(),
                    // "Use metadata from X" off skips its photos too (#707).
                    disabled = settingsStore.getDisabledPlugins() + settingsStore.getMetadataOffResolvers(),
                    order = settingsStore.getResolverOrder(),
                )
            },
            pluginArtistImage = { id, name -> get<com.parachord.shared.plugin.PluginManager>().searchArtistImage(id, name) },
            // "Use metadata from X" off (#707): covers, photos and artist info skip it; search doesn't.
            getMetadataOff = { settingsStore.getMetadataOffResolvers() },
            deezer = com.parachord.shared.metadata.DeezerArtistSearch(get()),
            // #488: ListenBrainz listen counts rank originals above covers in Search.
            searchPopularity = com.parachord.shared.metadata.SearchPopularity(
                fetchListens = { kind, mbids -> get<com.parachord.shared.api.ListenBrainzClient>().getPopularity(kind, mbids) },
            ),
        )
    }
    // The metadata providers, built once by shared code (#595, as iOS).
    single {
        val tracks: com.parachord.shared.db.dao.TrackDao = get()
        com.parachord.shared.metadata.MetadataProviders(
            musicBrainzClient = get(),
            httpClient = get(),
            lastFmClient = get(),
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
            spotifyClient = get(),
            settingsStore = get(),
            appleMusicDeveloperToken = get<com.parachord.shared.config.AppConfig>().appleMusicDeveloperToken,
            // The artist's MBID without asking MusicBrainz (#429): the mapper
            // cache, then the library.
            knownArtistMbid = { name ->
                get<com.parachord.shared.metadata.MbidEnrichmentService>().getCachedArtistMbid(name)
                    ?: tracks.artistMbidForArtist(name)
            },
        )
    }
    single { get<com.parachord.shared.metadata.MetadataProviders>().musicBrainz }
    single { get<com.parachord.shared.metadata.MetadataProviders>().lastFm }
    single { get<com.parachord.shared.metadata.MetadataProviders>().spotify }
    single { get<com.parachord.shared.metadata.MetadataProviders>().wikipedia }
    single { get<com.parachord.shared.metadata.MetadataProviders>().discogs }
    // History's and friends' top lists, cached a day on disk (#595, as iOS).
    single {
        val dir = androidContext().filesDir
        com.parachord.shared.repository.TopListsCache(
            read = { name -> com.parachord.android.data.cache.CacheFiles.read(java.io.File(dir, name)) },
            write = { name, json -> com.parachord.android.data.cache.CacheFiles.write(java.io.File(dir, name), json) },
        )
    }
    // ImageEnrichmentService — shared. The 2x2 mosaic composite step is
    // platform-specific (Coil + Bitmap), forwarded via a suspend lambda.
    // The Ktor HttpClient is also injected so the service can HEAD-check
    // candidate art URLs (used by Critical Darlings + Fresh Drops to
    // verify CAA URLs before showing them to the user).
    single {
        val context = androidContext()
        com.parachord.shared.metadata.ImageEnrichmentService(
            metadataService = get(),
            artistDao = get(),
            albumDao = get(),
            trackDao = get(),
            playlistDao = get(),
            playlistTrackDao = get(),
            httpClient = get(),
            composeMosaic = { playlistId, urls ->
                com.parachord.android.data.metadata.composeMosaicAndroid(context, playlistId, urls)
            },
            mosaicDir = {
                java.io.File(context.filesDir, com.parachord.shared.metadata.PlaylistMosaicPaths.DIR_NAME).absolutePath
            },
            fileExists = { path -> java.io.File(path).exists() },
        )
    }
    // Search covers for rows without one (desktop fetchSearchAlbumArt): Cover
    // Art Archive URLs are HEAD-checked before they show. One instance, so the
    // checks are remembered across queries.
    single {
        com.parachord.shared.metadata.SearchArtwork(
            servesImage = { url -> get<com.parachord.shared.metadata.ImageEnrichmentService>().verifyArtUrl(url) },
        )
    }
    // BrokenArtRetry — an image view whose cover fails to load asks for the art
    // again (once per album/artist per session) and every stored copy of the
    // dead URL is patched: library rows plus the curated list caches.
    single {
        val images: com.parachord.shared.metadata.ImageEnrichmentService = get()
        val metadata: com.parachord.shared.metadata.MetadataService = get()
        val albumDao: com.parachord.shared.db.dao.AlbumDao = get()
        val trackDao: com.parachord.shared.db.dao.TrackDao = get()
        val artistDao: com.parachord.shared.db.dao.ArtistDao = get()
        val playlistTrackDao: com.parachord.shared.db.dao.PlaylistTrackDao = get()
        com.parachord.shared.metadata.BrokenArtRetry(
            refetchAlbumArt = { artist, album, dead -> images.lookupAlbumArt(album, artist, exclude = dead) },
            refetchArtistImage = { artist, dead -> metadata.getArtistImage(artist, exclude = dead) },
            onReplaced = { dead, fresh ->
                albumDao.replaceArtworkUrl(dead, fresh)
                trackDao.replaceArtworkUrl(dead, fresh)
                playlistTrackDao.replaceTrackArtworkUrl(dead, fresh)
                artistDao.replaceImageUrl(dead, fresh)
                get<com.parachord.shared.repository.FreshDropsRepository>().replaceArt(dead, fresh)
                get<com.parachord.shared.repository.CriticalDarlingsRepository>().replaceArt(dead, fresh)
            },
        )
    }
    // MbidEnrichmentService — shared. Disk cache lives at
    // `<filesDir>/mbid_mapper_cache.json` and is wired in via suspend lambdas.
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "mbid_mapper_cache.json")
        com.parachord.shared.metadata.MbidEnrichmentService(
            listenBrainzClient = get(),
            trackDao = get(),
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
            // Service-agnostic ISRC → MBID fallback when the LB mapper is down.
            musicBrainzClient = get(),
        )
    }

    // ── Resolvers ────────────────────────────────────────────────────

    // Android ResolverRuntime (#210, D2): owns native non-Spotify resolution
    // (Apple Music, SoundCloud, local files) + .axe execution.
    singleOf(::AndroidResolverRuntime)
    single { com.parachord.android.resolver.BackgroundResolveSweeper(get(), get(), get(), get(), get()) }

    // Shared ResolverCoordinator (#210): fan-out + Spotify branch + gating +
    // re-score. The Spotify lambda below is the EXACT body of the old
    // ResolverManager.resolveSpotify (token gate + searchTrack + try/catch).
    // NOTE the SHARED ResolverScoring here (lambda-based ctor), distinct from
    // the app-wrapper com.parachord.android.resolver.ResolverScoring bound below.
    single {
        val settingsStore: com.parachord.android.data.store.SettingsStore = get()
        val spotifyClient: com.parachord.shared.api.SpotifyClient = get()
        val pluginManager: com.parachord.android.plugin.PluginManager = get()
        val sharedScoring = com.parachord.shared.resolver.ResolverScoring(
            getResolverOrder = { settingsStore.getResolverOrder() },
            getActiveResolvers = { settingsStore.getActiveResolvers() },
            // A plan that can't play, or "Play from X" off (#707).
            getNotPlaying = { get<com.parachord.shared.plugin.PluginStatusStore>().notPlayingNow() },
        )
        com.parachord.shared.resolver.ResolverCoordinator(
            runtime = get<AndroidResolverRuntime>(),
            scoring = sharedScoring,
            getActive = { settingsStore.getActiveResolvers() },
            getDisabled = { settingsStore.getDisabledPlugins() },
            // While the JS runtime isn't up, the plugins it would load, so each
            // is asked, throws, and is retried (#873).
            getPlugins = { pluginManager.resolutionPlugins() },
            resolveSpotify = { query, target ->
                val token = settingsStore.getSpotifyAccessToken()
                if (token.isNullOrBlank()) {
                    com.parachord.shared.platform.Log.d(
                        "ResolverManager",
                        "Spotify resolve: no access token (disconnected or refresh failed) — skipping '$query'",
                    )
                    null
                } else {
                    try {
                        spotifyClient.searchTrack(query, target)
                    } catch (e: com.parachord.shared.api.auth.ReauthRequiredException) {
                        com.parachord.shared.platform.Log.w(
                            "ResolverManager",
                            "Spotify resolve: reauth required for '$query' — user must reconnect",
                        )
                        null
                    } catch (e: com.parachord.shared.api.SpotifyRateLimitedException) {
                        // 429 / cooldown: Spotify couldn't answer. Rethrown so the
                        // track isn't cached without Spotify (#566); SpotifyClient
                        // already logged the first 429 of the cooldown cycle.
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.parachord.shared.platform.Log.w(
                            "ResolverManager",
                            "Spotify resolve failed for '$query': ${e.message}",
                        )
                        throw e
                    }
                }
            },
        )
    }

    singleOf(::ResolverManager)
    single { ResolverScoring(get(), lazy { get<com.parachord.shared.plugin.PluginStatusStore>() }) }
    // Explicit binding: singleOf ignores the defaulted `persisted` parameter.
    single {
        val file = java.io.File(androidContext().filesDir, "track_sources_cache.json")
        TrackResolverCache(
            resolverManager = get(),
            resolverScoring = get(),
            libraryRepository = get(),
            settingsStore = get(),
            mbidEnrichment = get(),
            playlistTrackDao = get(),
            notPlaying = get<com.parachord.shared.plugin.PluginStatusStore>().notPlaying,
            // A plug-in's library (#872): shown and played, never saved with these.
            librarySources = get<com.parachord.shared.library.PluginLibraries>().sourceIndex,
            // Desktop keeps track sources 7 days.
            persisted = com.parachord.shared.cache.PersistentJsonCache(
                kotlinx.serialization.builtins.ListSerializer(com.parachord.shared.resolver.ResolvedSource.serializer()),
                read = { com.parachord.android.data.cache.CacheFiles.read(file) },
                write = { com.parachord.android.data.cache.CacheFiles.write(file, it) },
                ttlMs = 7L * 24 * 60 * 60 * 1000,
                maxEntries = 8_000,
                name = "track sources",
            ),
        )
    }

    // ── Slow-trickle cross-resolver enrichment (#150) ────────────────
    // The service itself lives in shared/commonMain; the Android Koin
    // binding closes the resolver lambda over ResolverManager.resolveWithHints.
    // Per-source confidence gate at 0.95 — well above the 0.60 floor in
    // ResolverScoring. We don't want to pollute Achordion's match cache
    // with wrong-song matches that scored just above the playback floor.
    single {
        val resolverManager: ResolverManager = get()
        com.parachord.shared.enrichment.CrossResolverEnrichmentService(
            trackDao = get(),
            mbidEnrichmentService = get(),
            achordionClient = get(),
            resolveTrack = { title, artist, album ->
                val sources = resolverManager.resolveWithHints(
                    query = "$artist - $title",
                    targetTitle = title,
                    targetArtist = artist,
                    album = album,
                )
                com.parachord.shared.enrichment.CrossResolverEnrichmentService.ResolvedSources.fromSources(sources)
            },
        )
    }
    single { com.parachord.android.enrichment.CrossResolverEnrichmentScheduler(androidContext()) }

    // GPS device-location helper (FusedLocationProvider) for concert detection.
    single { com.parachord.android.data.location.DeviceLocationProvider(androidContext()) }

    // ── Repositories ─────────────────────────────────────────────────

    // LibraryRepository — shared. MbidEnrichmentService is also shared,
    // but LibraryRepository keeps the lambda forwards for symmetry / so
    // the shared-side signature isn't tightly coupled to MbidEnrichmentService.
    single {
        val mbidEnrichment: com.parachord.android.data.metadata.MbidEnrichmentService = get()
        val loves: com.parachord.shared.loves.LovesService = get()
        com.parachord.shared.repository.LibraryRepository(
            trackDao = get(),
            albumDao = get(),
            artistDao = get(),
            playlistDao = get(),
            playlistTrackDao = get(),
            syncEngine = get(),
            syncPlaylistLinkDao = get(),
            syncPlaylistSourceDao = get(),
            mbidEnrichTrack = { trackId, artist, title ->
                mbidEnrichment.enrichInBackground(trackId, artist, title)
            },
            mbidEnrichBatch = { tracks ->
                mbidEnrichment.enrichBatchInBackground(
                    tracks.map {
                        com.parachord.android.data.metadata.TrackEnrichmentRequest(
                            it.id, it.artist, it.title,
                        )
                    }
                )
            },
            // A heart pushes its love to each service whose push is on (#125 / #861);
            // a removal tombstones it for the loved-tracks import.
            pushLovedTrack = { track -> loves.pushLoved(track) },
            lovedTrackRemoved = { track -> loves.onLoveRemoved(track) },
            lovedTrackAdded = { track -> loves.onLoveAdded(track) },
            tombstones = get(),
            kv = get(),
        )
    }

    // A music server's library in the Collection (#872): never saved. Each
    // plug-in's rows are cached in plugin_library_<id>.json, written only after
    // a read completes.
    single {
        val context = androidContext()
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val pluginManager: com.parachord.shared.plugin.PluginManager = get()
        val statusStore: com.parachord.shared.plugin.PluginStatusStore = get()
        fun file(id: String) = java.io.File(context.filesDir, "plugin_library_$id.json")
        com.parachord.shared.library.PluginLibraries(
            libraryPlugins = { pluginManager.libraryPlugins() },
            pluginsChanged = pluginManager.plugins,
            libraryOff = settings.getLibraryOffResolversFlow(),
            resolverOrder = settings.getResolverOrderFlow(),
            isOn = { p -> androidPluginIsOn(settings, p.id, false, com.parachord.shared.plugin.needsAccount(p)) },
            isConfigured = { id -> pluginManager.isPluginConfiguredOrNull(id) },
            signedIn = { id -> com.parachord.shared.plugin.statusSignedIn(statusStore.statuses.value[id]) },
            config = { id ->
                com.parachord.shared.library.pluginConfigObject(pluginManager.resolverConfigProvider?.invoke()?.get(id))
            },
            fetchPage = { id, since, cursor -> pluginManager.getLibraryPage(id, since, cursor) },
            cacheRead = { id -> com.parachord.android.data.cache.CacheFiles.read(file(id)) },
            cacheWrite = { id, json -> com.parachord.android.data.cache.CacheFiles.write(file(id), json) },
            // Streamed: a big library's file is never held as one string (#872).
            cacheReadEntry = { id ->
                com.parachord.android.data.cache.CacheFiles.readStream(file(id)) { input ->
                    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
                    com.parachord.shared.library.PluginLibraries.cacheJson.decodeFromStream(
                        com.parachord.shared.library.LibraryCacheEntry.serializer(), input,
                    )
                }
            },
            cacheWriteEntry = { id, entry ->
                com.parachord.android.data.cache.CacheFiles.writeStream(file(id)) { output ->
                    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
                    com.parachord.shared.library.PluginLibraries.cacheJson.encodeToStream(
                        com.parachord.shared.library.LibraryCacheEntry.serializer(), entry, output,
                    )
                }
            },
            shownInputs = kotlinx.coroutines.flow.combine(
                settings.getActiveResolversFlow(),
                settings.getDisabledPluginsFlow(),
                settings.getDisabledMetaProvidersFlow(),
                statusStore.statuses,
            ) { a, d, m, st -> listOf(a, d, m, st) },
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                        android.util.Log.e("PluginLibraries", "Library refresh failed: ${e.message}", e)
                    },
            ),
        )
    }

    // The Collection with the local library merged in (#713), the one both apps draw.
    single {
        val trackDao: com.parachord.shared.db.dao.TrackDao = get()
        val albumDao: com.parachord.shared.db.dao.AlbumDao = get()
        val artistDao: com.parachord.shared.db.dao.ArtistDao = get()
        com.parachord.shared.library.CollectionRepository(
            tracks = trackDao.getAll(),
            albums = albumDao.getAll(),
            artists = artistDao.getAll(),
            kv = get(),
            libraryRepository = get(),
            libraryFeeds = get<com.parachord.shared.library.PluginLibraries>().feeds,
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                        android.util.Log.e("CollectionRepository", "Collection rebuild failed: ${e.message}", e)
                    },
            ),
        )
    }

    // Shared Jump back in art lookup for both phone Home and car Home so lookups are deduplicated per session.
    single {
        com.parachord.shared.home.JumpTileArtLookup(
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                        android.util.Log.w("JumpTileArtLookup", "Jump back in art lookup failed: ${e.message}", e)
                    },
            ),
            unsavedArt = { context ->
                val images: com.parachord.shared.metadata.ImageEnrichmentService = get()
                val metadata: com.parachord.shared.metadata.MetadataService = get()
                val playlists: com.parachord.shared.deeplink.ProviderPlaylistResolver = get()
                val weekly: com.parachord.shared.repository.WeeklyPlaylistsRepository = get()
                com.parachord.shared.home.unsavedPlaylistArt(
                    context,
                    albumArt = { album, artist -> images.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadata.getArtistImage(artist) },
                    weeklyTracks = { id ->
                        com.parachord.shared.recommendations.weeklyTracksById(id) { weekly.loadPlaylistTracks(it) }
                    },
                    resolve = { url -> playlists.resolve(url) },
                )
            },
            lookup = { album, artist ->
                get<com.parachord.shared.metadata.ImageEnrichmentService>().lookupAlbumArt(album, artist)
            },
        )
    }

    single { com.parachord.shared.car.CarChildrenChanges() }
    // The car browse tree (Android Auto, and CarPlay through the same logic).
    single {
        com.parachord.shared.car.CarBrowse(
            // A friend's list that landed after their page was built: the car reads the page again.
            onChildrenChanged = get<com.parachord.shared.car.CarChildrenChanges>()::notify,
            // Settings → Auto: whether a Home or Recommendations tile plays or opens its page.
            homeTileTap = { get<SettingsStore>().getCarHomeTileTap() },
            source = com.parachord.shared.car.daoCarLibrarySource(get(), get(), get(), get(), get()),
            // The artist page's Top 10 decides whether it can offer that row, so it
            // asks for real top songs (the label says so); a *tap* falls back further.
            artistTopSongs = { name -> get<com.parachord.shared.playback.CatalogQueues>().artistTopSongs(name) },
            // Artist rows show the artist's photo, as the phone's artist cards do.
            artistImage = { name -> get<com.parachord.shared.metadata.MetadataService>().getArtistImage(name) },
            artistAlbums = { name -> get<com.parachord.shared.metadata.MetadataService>().getArtistAlbums(name) },
            // Home's On air now and Collection › Friends: the saved friends' cached now-playing.
            friends = { get<com.parachord.shared.db.dao.FriendDao>().getAllFriendsSync() },
            // A friend's page: their recent listens and top tracks (the phone's friend page sources).
            friendRecentTracks = { f ->
                com.parachord.shared.repository.firstRecentTracks(get<com.parachord.shared.repository.FriendsRepository>(), f)
            },
            friendTopTracks = { f -> get<com.parachord.shared.repository.FriendsRepository>().listenerTopTracksWithPeriod(f.service, f.username) },
            // Covers for a friend's tracks, as the phone's friend page fills them.
            trackCover = { t -> com.parachord.shared.api.inBackgroundLane { get<com.parachord.shared.metadata.MetadataService>().trackArtwork(t.artist, t.title) } },
            // The Home tab's rows: Jump back in, Made from your listening, Fresh Drops, Critical Darlings.
            home = run {
                val trackDao: com.parachord.shared.db.dao.TrackDao = get()
                val playlistDao: com.parachord.shared.db.dao.PlaylistDao = get()
                val libraryRepository: com.parachord.shared.repository.LibraryRepository = get()
                val mixes: com.parachord.shared.repository.HistoryMixesRepository = get()
                val stateHolder: com.parachord.android.playback.PlaybackStateHolder = get()
                val recentContexts: com.parachord.shared.home.RecentContextsStore = get()
                com.parachord.shared.car.RepositoryCarHome(
                    playlists = { playlistDao.getAllSync() },
                    collectionTracks = { trackDao.getAll().first() },
                    mixesSnapshot = { mixes.mixes.value },
                    loadMixes = { mixes.load() },
                    playing = { stateHolder.state.value.playbackContext },
                    freshDrops = { get<com.parachord.shared.home.HomeSources>().freshDrops.first() },
                    criticalDarlings = { get<com.parachord.shared.home.HomeSources>().criticalDarlings.first() },
                    loadFeeds = { get<com.parachord.shared.home.HomeSources>().loadFeeds(force = false) },
                    recentContexts = { recentContexts.entries.value },
                    refreshListened = { get<com.parachord.shared.home.ListenedAlbumsRefresher>().refreshInBackground() },
                    tileArtLookup = get(),
                    queues = com.parachord.shared.home.HomeQueues(
                        lovedTracks = {
                            com.parachord.shared.repository.recentLoves(
                                trackDao.getAll().first(), com.parachord.shared.home.HOME_RECENT_LOVES,
                            )
                        },
                        playlistTracks = { id ->
                            libraryRepository.getPlaylistTracks(id).first().map { libraryRepository.playlistTrackToTrackEntity(it) }
                        },
                        mixTracks = { url ->
                            get<com.parachord.shared.deeplink.ProviderPlaylistResolver>().resolve(url)
                                ?.let { com.parachord.shared.recommendations.servicePlaylistTracks(it) }
                                .orEmpty()
                        },
                        catalogQueues = get<com.parachord.shared.playback.CatalogQueues>(),
                        // Collection Radio is the car tree's own tile; this queue never asks for it.
                        collectionRadio = { null },
                        weeklyTracks = { id ->
                            com.parachord.shared.recommendations.weeklyTracksById(id) { get<com.parachord.shared.repository.WeeklyPlaylistsRepository>().loadPlaylistTracks(it) }
                        },
                        shuffleOn = { get<com.parachord.shared.playback.QueueManager>().shuffleEnabled },
                    ),
                )
            },
            // For You, on the car: the phone Recommendations page's own cached
            // snapshot, played through the same shared `recommendationItemPlay`.
            recommendations = run {
                val recommendationsRepository: com.parachord.shared.repository.RecommendationsRepository = get()
                val catalogQueues = get<com.parachord.shared.playback.CatalogQueues>()
                com.parachord.shared.car.RepositoryCarRecommendations(
                    pageSnapshot = { recommendationsRepository.page.value },
                    onCardShown = { item -> recommendationsRepository.cardShown(item) },
                    onImageFor = { item -> recommendationsRepository.images.imageFor(item) },
                    // Weekly cards come without a cover: their mosaic's first, as the phone draws.
                    weeklyCovers = com.parachord.shared.recommendations.WeeklyCovers(
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default),
                    ) { id ->
                        get<com.parachord.shared.repository.WeeklyPlaylistsRepository>().loadPlaylistTracks(id).map { it.albumArt }
                    },
                    load = { recommendationsRepository.load(force = false) },
                    configEpoch = { recommendationsRepository.configEpoch.value },
                    playQueue = { row, item, rowItems ->
                        com.parachord.shared.recommendations.recommendationItemPlay(
                                row = row,
                                item = item,
                                rowItems = rowItems,
                                albumQueue = { title, artist -> catalogQueues.album(title, artist) },
                                artistTopSongs = { artist -> catalogQueues.artistPlay(artist) },
                                weeklyTracksLoader = { id ->
                                    get<com.parachord.shared.repository.WeeklyPlaylistsRepository>().loadPlaylistTracks(id)
                                },
                                servicePlaylistResolver = { url ->
                                    get<com.parachord.shared.deeplink.ProviderPlaylistResolver>().resolve(url)
                                },
                        )
                    },
                )
            },
        )
    }
    // ChartsRepository takes `lastFmApiKey` as a constructor parameter
    // (sourced here from BuildConfig). Apple Music marketing-tools RSS
    // feeds + Last.fm chart endpoints all flow through shared Ktor clients
    // — no more raw OkHttp/JSONObject in the chart pipeline.
    single {
        val chartsFile = java.io.File(androidContext().filesDir, "charts_cache.json")
        com.parachord.shared.repository.ChartsRepository(
            appleMusicClient = get(),
            lastFmClient = get(),
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
            cacheRead = { com.parachord.android.data.cache.CacheFiles.read(chartsFile) },
            cacheWrite = { com.parachord.android.data.cache.CacheFiles.write(chartsFile, it) },
        )
    }
    // History + Friends repositories take `lastFmApiKey` as a constructor
    // parameter so the shared classes don't depend on Android BuildConfig.
    // Sourced from the same field that previously lived inline in the repo bodies.
    single {
        com.parachord.shared.repository.HistoryRepository(
            lastFmClient = get(),
            listenBrainzClient = get(),
            settingsStore = get(),
            metadataService = get(),
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
        )
    }
    single {
        com.parachord.shared.repository.FriendsRepository(
            friendDao = get(),
            lastFmClient = get(),
            listenBrainzClient = get(),
            metadataService = get(),
            settingsStore = get(),
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
        )
    }
    // RecommendationsRepository — shared. The recommendations come from the
    // plugins that declare the capability (#606); file I/O via lambdas.
    // Explicit `single {}` (defaulted + lambda params, CLAUDE.md Common Mistakes #37).
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "recommendations_cache.json")
        val releaseDatesFile = java.io.File(context.filesDir, "release_dates_cache.json")
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val musicBrainz: com.parachord.shared.api.MusicBrainzClient = get()
        val similarUsersStore: com.parachord.shared.repository.SimilarUsersStore = get()
        val metadataService: com.parachord.shared.metadata.MetadataService = get()
        val imageEnrichment: com.parachord.shared.metadata.ImageEnrichmentService = get()
        com.parachord.shared.repository.RecommendationsRepository(
            source = com.parachord.shared.repository.PluginRecommendationSource(get()),
            settingsStore = settings,
            aiRecommendations = com.parachord.shared.repository.AiShuffleupagusPicks(
                get<com.parachord.shared.ai.AiRecommendationService>(), settings,
            ),
            releaseDates = com.parachord.shared.recommendations.ReleaseDates(
                load = { com.parachord.android.data.cache.CacheFiles.read(releaseDatesFile) },
                save = { com.parachord.android.data.cache.CacheFiles.write(releaseDatesFile, it) },
                lookup = { title, artist -> musicBrainz.releaseDateLookup(title, artist) },
                nowMs = { System.currentTimeMillis() },
            ),
            // Android gates on connection state, not active_resolvers.
            providerIsOn = { p -> androidPluginIsOn(settings, p.id, p.isMetaService, p.needsAccount) },
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
            similarUsers = { force -> similarUsersStore.usersFor(force) },
            friendExclusions = { similarUsersStore.exclusions() },
            cachedSimilarUsers = { similarUsersStore.cached() },
            canAskSimilarUsers = { similarUsersStore.canAsk() },
            images = com.parachord.shared.recommendations.RecommendationImages(
                artistImage = { name -> metadataService.getArtistImage(name) },
                albumArt = { title, artist -> imageEnrichment.lookupAlbumArt(title, artist) },
            ),
            runtimeConfigChanges = com.parachord.shared.repository.recommendationRuntimeConfigChanges(
                get(), get(), get(),
            ),
        )
    }
    // Home's history mixes (history_mixes_cache.json), from the plugins with
    // `capabilities.historyMixes`. Every mix id goes to Recommendations, whose
    // Playlists row leaves them out. Explicit `single {}` (lambda + defaulted params).
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "history_mixes_cache.json")
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val recommendations: com.parachord.shared.repository.RecommendationsRepository = get()
        val playlists: com.parachord.shared.deeplink.ProviderPlaylistResolver = get()
        com.parachord.shared.repository.HistoryMixesRepository(
            source = com.parachord.shared.repository.PluginHistoryMixSource(get()),
            settingsStore = settings,
            // The same gate RecommendationsRepository gets.
            providerIsOn = { p -> androidPluginIsOn(settings, p.id, p.isMetaService, p.needsAccount) },
            cacheRead = { com.parachord.android.data.cache.CacheFiles.read(cacheFile) },
            cacheWrite = { json -> com.parachord.android.data.cache.CacheFiles.write(cacheFile, json) },
            // Desktop's getPlaylistCovers: coverless tracks get their album's cover, else the artist's photo.
            mosaicCovers = { mix ->
                val images: com.parachord.shared.metadata.ImageEnrichmentService = get()
                val metadata: com.parachord.shared.metadata.MetadataService = get()
                com.parachord.shared.home.historyMixMosaicCovers(
                    mix,
                    albumArt = { album, artist -> images.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadata.getArtistImage(artist) },
                ) { url -> playlists.resolve(url) }
            },
            onMixIds = { ids -> recommendations.excludePlaylistIds(ids) },
        )
    }
    // Concert cards' artist photos, one app-wide cache for Home and the
    // Concerts page. getArtistImage keeps its own persistent cache, so this
    // adds only the session's "asked already" memory.
    single {
        val metadata: com.parachord.shared.metadata.MetadataService = get()
        com.parachord.shared.home.ConcertArtistImages { name -> metadata.getArtistImage(name) }
    }
    // Home's inputs for the shared HomeSession. Explicit `single {}` (a lambda
    // parameter); a single, so the feeds a visit loaded stay for the next one.
    single<com.parachord.shared.home.HomeSources> {
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val playbackState: com.parachord.android.playback.PlaybackStateHolder = get()
        com.parachord.shared.home.RepositoryHomeSources(
            library = get(),
            settings = settings,
            pluginManager = get(),
            pluginUserConfig = get(),
            announcementsRepository = get(),
            historyMixesRepository = get(),
            recommendationsRepository = get(),
            aiRecommendationService = get(),
            freshDropsRepository = get(),
            criticalDarlingsRepository = get(),
            chartsRepository = get(),
            concertsRepository = get(),
            concertArtistSeed = get(),
            concertArtistImages = get(),
            playingContext = playbackState.state.map { it.playbackContext }.distinctUntilChanged(),
            isPlaying = playbackState.state.map { it.isPlaying && !it.isBuffering }.distinctUntilChanged(),
            pluginIsOn = { id, isMeta, needsAccount -> androidPluginIsOn(settings, id, isMeta, needsAccount) },
            pluginStatuses = get<com.parachord.shared.plugin.PluginStatusStore>().statuses,
            notPlaying = get<com.parachord.shared.plugin.PluginStatusStore>().notPlaying,
            limits = get<com.parachord.shared.plugin.PluginStatusStore>().limits,
            recentContexts = get<com.parachord.shared.home.RecentContextsStore>().entries,
            refreshListened = { get<com.parachord.shared.home.ListenedAlbumsRefresher>().refreshInBackground() },
        )
    }
    // Listeners' people (similar_users_cache.json). Explicit `single {}`
    // (lambda + defaulted params, CLAUDE.md Common Mistakes #37).
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "similar_users_cache.json")
        val settings: com.parachord.shared.settings.SettingsStore = get()
        val pluginManager: com.parachord.shared.plugin.PluginManager = get()
        val friendDao: com.parachord.shared.db.dao.FriendDao = get()
        com.parachord.shared.repository.SimilarUsersStore(
            source = com.parachord.shared.repository.PluginSimilarUsersSource(pluginManager),
            friends = {
                com.parachord.shared.repository.friendExclusionsOf(
                    friends = friendDao.getAllFriendsSync(),
                    deletedFriendKeys = settings.getDeletedFriendKeys(),
                    selfAccounts = mapOf(
                        "lastfm" to settings.getLastFmUsername(),
                        "listenbrainz" to settings.getListenBrainzUsername(),
                    ),
                )
            },
            configFor = { id ->
                com.parachord.shared.repository.similarUsersConfig(id, pluginManager.resolverConfigProvider?.invoke())
            },
            providerIsOn = { p -> androidPluginIsOn(settings, p.id, p.isMetaService, p.needsAccount) },
            recommendationsOff = { settings.getRecommendationsOffResolvers() },
            load = { com.parachord.android.data.cache.CacheFiles.read(cacheFile) },
            save = { com.parachord.android.data.cache.CacheFiles.write(cacheFile, it) },
        )
    }
    // FreshDropsRepository takes file I/O + MBID lookups as suspend lambdas
    // so the shared class doesn't depend on `Context` or the (Android-only)
    // `MbidEnrichmentService`. Two cache files + two enrichment-service forwards.
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "fresh_drops_cache.json")
        val rotationFile = java.io.File(context.filesDir, "fresh_drops_rotation.json")
        val artistIdFile = java.io.File(context.filesDir, "fresh_drops_artist_ids.json")
        val mbidEnrichment: com.parachord.android.data.metadata.MbidEnrichmentService = get()
        com.parachord.shared.repository.FreshDropsRepository(
            musicBrainzClient = get(),
            lastFmClient = get(),
            listenBrainzClient = get(),
            settingsStore = get(),
            trackDao = get(),
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
            rotationRead = {
                com.parachord.android.data.cache.CacheFiles.read(rotationFile)
            },
            rotationWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(rotationFile, json)
            },
            mbidLookupCached = { artistName -> mbidEnrichment.getCachedArtistMbid(artistName) },
            mbidLookupViaMapper = { artist, title -> mbidEnrichment.getArtistMbid(artist, title) },
            imageEnrichmentService = get(),
            noteReleaseGroups = { groups -> get<com.parachord.shared.metadata.MetadataService>().rememberReleaseGroups(groups) },
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
            artistIdCache = com.parachord.shared.cache.PersistentJsonCache(
                kotlinx.serialization.serializer<String>(),
                read = { com.parachord.android.data.cache.CacheFiles.read(artistIdFile) },
                write = { com.parachord.android.data.cache.CacheFiles.write(artistIdFile, it) },
                ttlMs = 30L * 24 * 60 * 60 * 1000, maxEntries = 500, name = "fresh drops artist ids",
            ),
        )
    }
    // CriticalDarlingsRepository takes file I/O as suspend lambdas + a Ktor
    // HttpClient (replacing the prior OkHttp `Request.Builder` for the RSS
    // fetch). Cache lives at `<filesDir>/critical_darlings_cache.json`.
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "critical_darlings_cache.json")
        com.parachord.shared.repository.CriticalDarlingsRepository(
            httpClient = get(),
            musicBrainzClient = get(),
            imageEnrichmentService = get(),
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
        )
    }
    singleOf(::WeeklyPlaylistsRepository)
    // AnnouncementsRepository (#127) — consumes Achordion's `/api/announcements`
    // feed. appVersion is sourced from BuildConfig.VERSION_NAME so client-side
    // semver filtering matches the actual installed build. KvStore-backed:
    // last-fetched timestamp + dismissed-ids CSV. Fetched on cold start
    // (ParachordApplication) + onResume gated to 6h (MainActivity).
    single {
        com.parachord.shared.repository.AnnouncementsRepository(
            achordionClient = get(),
            kvStore = get(),
            appVersion = com.parachord.android.BuildConfig.VERSION_NAME,
        )
    }
    // ConcertsRepository takes file I/O as suspend lambdas + per-API
    // BuildConfig key fallbacks (the shared class is platform-agnostic).
    // Cache lives at `<filesDir>/concerts_cache.json`; failures are swallowed.
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "concerts_cache.json")
        com.parachord.shared.repository.ConcertsRepository(
            ticketmasterClient = get(),
            seatGeekClient = get(),
            settingsStore = get(),
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
            ticketmasterApiKeyFallback = com.parachord.android.BuildConfig.TICKETMASTER_API_KEY,
            seatGeekClientIdFallback = com.parachord.android.BuildConfig.SEATGEEK_CLIENT_ID,
        )
    }

    // The concert artist seed (#589), shared with iOS.
    single {
        com.parachord.shared.repository.ConcertArtistSeedSource(
            artistDao = get(),
            trackDao = get(),
            albumDao = get(),
            settingsStore = get(),
            lastFmClient = get(),
            listenBrainzClient = get(),
            lastFmApiKey = com.parachord.android.BuildConfig.LASTFM_API_KEY,
        )
    }

    // ── AI ────────────────────────────────────────────────────────────

    // AiChatService — shared. DjToolExecutor is now a shared interface;
    // the Android `DjToolExecutor` class implements it (its concrete
    // dispatch reaches into PlaybackController / MCP / Parachord
    // controls — those stay Android-only). Koin auto-resolves through
    // the interface since the concrete class is bound below.
    single {
        com.parachord.shared.ai.AiChatService(
            toolExecutor = get<DjToolExecutor>(),
            contextProvider = get(),
            chatMessageDao = get(),
            json = get(),
        )
    }
    // AiRecommendationService — shared. Concrete provider classes are
    // assembled into a Map<String, AiProviderEntry> so the shared service
    // doesn't depend on Android-only provider implementations directly.
    // Disk cache wired in via suspend lambdas pointing at filesDir.
    single {
        val context = androidContext()
        val cacheFile = java.io.File(context.filesDir, "ai_suggestions_cache.json")
        com.parachord.shared.ai.AiRecommendationService(
            settingsStore = get(),
            historyRepository = get(),
            libraryRepository = get(),
            providers = mapOf(
                "chatgpt" to com.parachord.shared.ai.AiProviderEntry(
                    provider = get<ChatGptProvider>(),
                    defaultModel = "gpt-4o-mini",
                ),
                "claude" to com.parachord.shared.ai.AiProviderEntry(
                    provider = get<ClaudeProvider>(),
                    defaultModel = com.parachord.shared.ai.providers.ClaudeModels.DEFAULT,
                ),
                "gemini" to com.parachord.shared.ai.AiProviderEntry(
                    provider = get<GeminiProvider>(),
                    defaultModel = "gemini-2.0-flash",
                ),
            ),
            metadataService = get(),
            cacheRead = {
                com.parachord.android.data.cache.CacheFiles.read(cacheFile)
            },
            cacheWrite = { json ->
                com.parachord.android.data.cache.CacheFiles.write(cacheFile, json)
            },
        )
    }
    // ChatContextProvider — shared. PlaybackStateHolder stays Android-only
    // (PlaybackState carries Android-specific types); the chat context
    // receives only a small snapshot via a suspend lambda.
    single {
        val playbackStateHolder: com.parachord.android.playback.PlaybackStateHolder = get()
        com.parachord.shared.ai.ChatContextProvider(
            getPlaybackSnapshot = {
                val s = playbackStateHolder.state.value
                com.parachord.shared.ai.ChatPlaybackSnapshot(
                    currentTrack = s.currentTrack,
                    isPlaying = s.isPlaying,
                    upNext = s.upNext,
                    shuffleEnabled = s.shuffleEnabled,
                )
            },
            settingsStore = get(),
            historyRepository = get(),
            libraryRepository = get(),
        )
    }
    single {
        ChatCardEnricher(
            metadataService = get(),
            imageEnrichmentService = get(),
            catalogTrackArtwork = com.parachord.shared.metadata.CatalogTrackArtwork(get()),
        )
    }
    singleOf(::ChatGptProvider)
    singleOf(::ClaudeProvider)
    singleOf(::GeminiProvider)
    // The streaming-service search Shuffleupagus's tools use (desktop's
    // `searchResolvers`), shared with iOS.
    single {
        com.parachord.shared.resolver.streamingResolverSearch(
            settingsStore = get(),
            pluginManager = get(),
            spotifyClient = get(),
            appleMusic = get(),
            localFiles = { get<com.parachord.android.data.repository.LibraryRepository>().getLocalFiles() },
        )
    }
    singleOf(::DjToolExecutor)
    // "Play this artist" / "Play album" from every menu, the car's tiles and the DJ
    // chat: one instance, so each surface falls back the same way (top songs, your
    // library, their discography).
    single {
        com.parachord.shared.playback.CatalogQueues(
            get<com.parachord.shared.metadata.MetadataService>(),
            collectionSongs = { get<com.parachord.shared.library.CollectionRepository>().awaitSongs() },
        )
    }

    // Active configured AI provider (native or `.axe`), shared with iOS.
    single {
        com.parachord.shared.ai.ActiveAiProvider(
            nativeProviders = listOf(
                get<ChatGptProvider>(),
                get<ClaudeProvider>(),
                get<GeminiProvider>(),
            ),
            pluginManager = get(),
            pluginUserConfig = get(),
            settingsStore = get(),
        )
    }
    single {
        val settingsStore: com.parachord.shared.settings.SettingsStore = get()
        com.parachord.shared.car.CarVoiceIntentInterpreter(
            activeAiProvider = get(),
            isEnabled = { settingsStore.getCarVoiceAiIntent() },
            timeoutMs = com.parachord.shared.car.CAR_VOICE_AI_WAIT_MS,
        )
    }

    // "Hey Google, play X on Parachord": the shared voice rules over the
    // streaming search, parallel album search, catalog queues, Collection, and Shuffleupagus.
    single {
        val resolverSearch: com.parachord.shared.resolver.ResolverSearch = get()
        val catalogQueues = get<com.parachord.shared.playback.CatalogQueues>()
        val metadataService: com.parachord.shared.metadata.MetadataService = get()
        val voiceIntentInterpreter: com.parachord.shared.car.CarVoiceIntentInterpreter = get()
        com.parachord.shared.car.CarVoice(
            search = { query, limit ->
                resolverSearch.search(query, limit, sourceWaitMs = com.parachord.shared.car.CAR_VOICE_SOURCE_WAIT_MS)
            },
            artistTopSongs = { name -> catalogQueues.artistPlay(name) },
            album = { title, artist -> catalogQueues.album(title, artist) },
            songs = { get<com.parachord.shared.library.CollectionRepository>().awaitSongs() },
            playlists = { get<PlaylistDao>().getAllSync() },
            playlistPlay = { id ->
                get<com.parachord.shared.car.CarBrowse>().playRequest(com.parachord.shared.car.CarIds.playlistPlay(id))
            },
            searchAlbums = { query, limit ->
                metadataService.searchAlbumsForVoice(query, limit, com.parachord.shared.car.CAR_VOICE_SOURCE_WAIT_MS)
            },
            interpretIntent = voiceIntentInterpreter::interpret,
            localFiles = { get<com.parachord.android.data.repository.LibraryRepository>().getLocalFiles() },
        )
    }

    // ── Plugins ──────────────────────────────────────────────────────

    // The webSession host bridge (desktop parachord#1356): one shared
    // WebSessionHost per session over a hidden WebView, for plugins that
    // declare `requires.hostBridges: ["webSession"]` (amazonmusic.axe).
    single {
        val config = com.parachord.shared.websession.WebSessionConfigs.AMAZON_MUSIC
        val host = com.parachord.shared.websession.WebSessionHost(
            config = config,
            platform = com.parachord.android.websession.AndroidWebSessionPlatform(androidContext(), config),
            httpClient = com.parachord.shared.websession.createWebSessionHttpClient(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
        com.parachord.shared.websession.WebSessionBridge(mapOf(config.id to host))
    }
    single {
        JsBridge(
            get(), get(), get(), get(), get(), get(), get(),
            // this.host.saveConfig (desktop parachord#1728); taken when a plugin
            // saves, so the saver's PluginManager (which needs this bridge) isn't
            // built here.
            saveConfig = { pluginId, patchJson -> get<com.parachord.shared.plugin.PluginConfigSaver>().save(pluginId, patchJson) },
        )
    }
    // A plugin saving its own settings: store the merge, write it into the
    // running plugin, then read its library again in full (#872).
    single {
        com.parachord.shared.plugin.PluginConfigSaver(
            userConfig = get(),
            pluginManager = { get<com.parachord.shared.plugin.PluginManager>() },
            afterSave = { pluginId -> get<com.parachord.shared.library.PluginLibraries>().configChanged(pluginId) },
        )
    }
    single { PluginFileAccess(androidContext()) }
    // The status-capable plugins' replies and the one "not playing" list (#707).
    single {
        com.parachord.shared.plugin.PluginStatusStore.create(
            pluginManager = get(),
            settingsStore = get(),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                        com.parachord.shared.platform.Log.e("PluginStatusStore", "Status scope failed", e)
                    },
            ),
            // A plan change clears the resolver's saved sources (#1494).
            // Looked up when it runs: the cache reads this store's notPlaying.
            clearResolver = { id, sourcesToo -> getKoin().get<TrackResolverCache>().clearResolver(id, sourcesToo) },
            // Sign-out, sign-in or a plan change: the refused codec families
            // were this account's (#777). One table for every plugin, as desktop.
            clearDrmPlanBlocks = { getKoin().get<com.parachord.android.playback.drm.PluginDrmSessions>().clearPlanBlocks() },
        )
    }
    single {
        com.parachord.shared.plugin.PluginManager(
            get<PluginFileAccess>(), get<JsBridge>(),
            appVersion = com.parachord.android.BuildConfig.VERSION_NAME, platform = "android",
            // Each needs its JS object in bootstrap.html (window.__parachordBridge_<name>).
            // `widevine` is amazonmusic.axe's optional bridge; it only calls
            // its stop() from cleanup (see bootstrap.html). `musicKit` is
            // applemusic.axe's optional bridge: its sign-in and favourites
            // (its loves), the shared MusicKitBridgeCalls.
            hostBridges = setOf("webSession", "widevine", "musicKit"),
        ).apply {
            // soundcloud.axe's URL / playlist lookups need the sign-in token;
            // lastfm.axe and listenbrainz.axe read the username for
            // getRecommendations (#606).
            val soundCloudAuth = get<com.parachord.shared.api.auth.SoundCloudAuth>()
            val settingsStore = get<com.parachord.shared.settings.SettingsStore>()
            val pluginUserConfig = get<com.parachord.shared.plugin.PluginUserConfig>()
            val appConfig = get<com.parachord.shared.config.AppConfig>()
            resolverConfigProvider = {
                com.parachord.shared.plugin.mergeResolverConfigs(
                    mapOf("soundcloud" to soundCloudAuth.pluginConfigJson()),
                    com.parachord.shared.plugin.metaServicePluginConfigs(settingsStore, appConfig.lastFmApiKey),
                    // A plugin's own configurable fields (Subsonic's server URL /
                    // username / password; plan parachord-mobile#664) — last, so
                    // a field the user set wins, field by field: an unset one
                    // must not erase the account the per-service config supplies.
                    pluginUserConfig.pluginConfigs(),
                )
            }
        }
    }
    single {
        val settingsStore: com.parachord.android.data.store.SettingsStore = get()
        com.parachord.shared.plugin.PluginSyncService(
            httpClient = get(),
            pluginManager = get(),
            fileAccess = get(),
            getLastSyncTimestamp = { settingsStore.getLastPluginSyncTimestamp() },
            setLastSyncTimestamp = { settingsStore.setLastPluginSyncTimestamp(it) },
            appVersion = com.parachord.android.BuildConfig.VERSION_NAME,
            platform = "android",
        )
    }

    // ── Deep Links ───────────────────────────────────────────────────

    singleOf(::DeepLinkHandler)
    singleOf(::ExternalLinkResolver)

    // Protocol play surface (#119–#121): concrete resolver/teardown impls
    // + handler orchestrator. The teardown's listen-along stopper is wired
    // separately at MainActivity startup via setListenAlongStopper().
    single<com.parachord.shared.deeplink.ProtocolInputResolver> {
        val pluginManager = get<com.parachord.shared.plugin.PluginManager>()
        com.parachord.android.deeplink.AndroidProtocolInputResolver(
            musicBrainzClient = get(),
            spotifyClient = get(),
            appleMusicClient = get(),
            metadataService = get(),
            httpClient = get(),
            appleMusicDeveloperToken = get<com.parachord.shared.config.AppConfig>().appleMusicDeveloperToken,
            spotifyAccessToken = { get<com.parachord.shared.settings.SettingsStore>().getSpotifyAccessToken() },
            // Registry fallback for non-native providers (SoundCloud + future, #281).
            pluginLookupPlaylistJson = { url -> pluginManager.lookupPlaylist(url) },
        )
    }
    // Playlist import from a link (#689's groundwork): the shared importer, on the
    // same resolver a play/playlist link uses, with the hosted-XSPF fallback.
    single {
        val pluginManager = get<com.parachord.shared.plugin.PluginManager>()
        com.parachord.shared.deeplink.ProviderPlaylistResolver(
            spotifyClient = get(),
            appleMusicClient = get(),
            httpClient = get(),
            appleMusicDeveloperToken = get<com.parachord.shared.config.AppConfig>().appleMusicDeveloperToken,
            spotifyAccessToken = { get<com.parachord.shared.settings.SettingsStore>().getSpotifyAccessToken() },
            pluginLookupPlaylistJson = { url -> pluginManager.lookupPlaylist(url) },
        )
    }
    single {
        com.parachord.shared.playlist.HostedXspfService(
            httpClient = get(),
            libraryRepository = get(),
            playlistDao = get(),
            playlistTrackDao = get(),
            imageEnrichmentService = get(),
            // A document that's gone becomes a snapshot (#872): one rule, the updater's.
            markGone = { p -> get<com.parachord.shared.playlist.PlaylistLinkUpdater>().markGone(p, serviceName = null) },
        )
    }
    single {
        val hosted = get<com.parachord.shared.playlist.HostedXspfService>()
        com.parachord.shared.playlist.PlaylistUrlImporter(
            providerPlaylists = get(),
            importHostedXspf = { url, autoUpdate -> hosted.importHostedXspf(url, autoUpdate) },
            createPlaylist = { playlist, tracks ->
                get<com.parachord.shared.repository.LibraryRepository>().createPlaylistWithTracks(playlist, tracks)
            },
            findPlaylist = { id -> get<com.parachord.shared.db.dao.PlaylistDao>().getById(id) },
            playlistLookupPluginName = { url -> get<com.parachord.shared.plugin.PluginManager>().playlistLookupPluginName(url) },
            replaceTracks = { id, tracks, sig ->
                get<com.parachord.shared.repository.LibraryRepository>().replaceLinkImportTracks(id, tracks, sig)
            },
            findLinkImport = { url, key -> get<com.parachord.shared.db.dao.PlaylistDao>().getLinkImport(url, key) },
            storeSourceUrl = { id, url -> get<com.parachord.shared.db.dao.PlaylistDao>().setSourceUrlIfMissing(id, url) },
        )
    }
    // Keeps link-imported playlists up to date (#689): Check now, the mode
    // switch, and the hourly lookup of kept-updated service links.
    single {
        val dao = get<com.parachord.shared.db.dao.PlaylistDao>()
        val settings = get<com.parachord.shared.settings.SettingsStore>()
        com.parachord.shared.playlist.PlaylistLinkUpdater(
            findPlaylist = { id -> dao.getById(id) },
            linkPlaylists = { dao.getHosted() },
            saveAutoUpdate = { id, auto -> dao.setAutoUpdate(id, auto) },
            refreshServiceLink = { p -> get<com.parachord.shared.playlist.PlaylistUrlImporter>().refreshServiceLink(p) },
            checkHostedXspf = { p -> get<com.parachord.shared.playlist.HostedXspfService>().check(p) },
            lastCheckedAt = { id -> settings.getPlaylistLinkCheckedAt(id) },
            setLastCheckedAt = { id, at -> settings.setPlaylistLinkCheckedAt(id, at) },
            // A source that's gone (#872): "“X” is no longer on Y, so it’s now a snapshot…".
            // Often found by the background worker, so it waits until a screen shows it.
            notify = { message -> get<com.parachord.shared.ui.PendingNotices>().post(message) },
        )
    }
    // Messages kept until a screen shows them (#872).
    single { com.parachord.shared.ui.PendingNotices(get<com.parachord.shared.store.KvStore>()) }
    // Saves a recommended playlist kept updated, from its card or its opened view (#865).
    single {
        val importer = get<com.parachord.shared.playlist.PlaylistUrlImporter>()
        com.parachord.shared.playlist.ServicePlaylistSaver(
            findSaved = { url -> importer.findImported(url, com.parachord.shared.recommendations.recommendedPlaylistKey(url)) },
            importKeptUpdated = { url, cover ->
                importer.importFromUrl(
                    url,
                    savedKey = com.parachord.shared.recommendations.recommendedPlaylistKey(url),
                    autoUpdate = true,
                    coverArt = cover,
                ).playlistId
            },
        )
    }
    single { com.parachord.android.deeplink.AndroidProtocolPlayTeardown(playbackController = get()) }
    single<com.parachord.shared.deeplink.ProtocolPlayTeardown> { get<com.parachord.android.deeplink.AndroidProtocolPlayTeardown>() }
    // Listen Along lives as long as the process, not a screen (#611).
    single {
        com.parachord.android.playback.ListenAlongManager(
            context = androidContext(),
            playbackController = get(),
            stateHolder = get(),
            friendsRepository = get(),
            teardown = get(),
        )
    }
    single {
        com.parachord.android.deeplink.ProtocolPlayHandler(
            resolver = get(),
            teardown = get(),
            playbackController = get(),
            trackResolverCache = get(),
        )
    }
    single {
        com.parachord.android.deeplink.PlayRadioDispatcher(
            playbackController = get(),
            teardown = get(),
            protocolPlayHandler = get(),
        )
    }
    single {
        com.parachord.android.deeplink.ListenAlongDispatcher(
            friendsRepository = get(),
            teardown = get(),
        )
    }

    // ── Sync ─────────────────────────────────────────────────────────

    singleOf(::SyncEngine)
    // Per-playlist Sync context-menu backend (shared, parity with iOS). Takes
    // the shared SettingsStore / LibraryRepository / PlaylistDao / SyncEngine —
    // all resolve here (the Android SettingsStore / LibraryRepository / SyncEngine
    // are typealias shims to the shared types).
    single {
        com.parachord.shared.sync.PlaylistSyncChannelManager(
            settingsStore = get(),
            libraryRepository = get(),
            playlistDao = get(),
            syncEngine = get(),
        )
    }
    // Bind as SyncProvider so getAll<SyncProvider>() picks it up. Future
    // providers (Apple Music, Tidal) register the same way; SyncEngine
    // accepts the resulting List<SyncProvider> with no per-provider Koin
    // changes required here.
    singleOf(::SpotifySyncProvider) bind com.parachord.shared.sync.SyncProvider::class
    // Explicit binding (NOT singleOf): AppleMusicSyncProvider has an injectable
    // `nowMs: () -> Long = { currentTimeMillis() }` (the iTunes breaker clock, #7d).
    // singleOf would try to resolve that Function0 from the graph and ignore the
    // Kotlin default → NoDefinitionFoundException(Function0) at startup. Construct
    // it explicitly with just the two real deps so nowMs uses its production default.
    single { AppleMusicSyncProvider(get(), get()) } bind com.parachord.shared.sync.SyncProvider::class
    singleOf(::ListenBrainzSyncProvider) bind com.parachord.shared.sync.SyncProvider::class
    single<List<com.parachord.shared.sync.SyncProvider>> { getAll() }
    singleOf(::SyncScheduler)
    // Explicit: a defaulted ctor param under singleOf crashes launch (CLAUDE.md #37).
    single {
        HostedPlaylistPoller(
            httpClient = get(),
            playlistDao = get(),
            playlistTrackDao = get(),
            imageEnrichmentService = get(),
            markGone = { p -> get<com.parachord.shared.playlist.PlaylistLinkUpdater>().markGone(p, serviceName = null) },
        )
    }
    single { HostedPlaylistScheduler(androidContext(), get(), get()) }
    single { MediaScanner(get(), get(), get()) }
    singleOf(::PlaylistImportManager)

    // ── Widget ───────────────────────────────────────────────────────

    single { MiniPlayerWidgetUpdater(get(), get(), lazy { get<PlaybackController>() }, get()) }

    // ── ViewModels ───────────────────────────────────────────────────

    viewModelOf(::MainViewModel)
    viewModel {
        SettingsViewModel(
            settingsStore = get(),
            oAuthManager = get(),
            queuePersistence = get(),
            libreFmScrobbler = get(),
            listenBrainzClient = get(),
            musicKitBridge = get(),
            mediaScanner = get(),
            pluginManager = get(),
            pluginSyncService = get(),
            lovesService = get(),
            libraryRepository = get(),
            syncEngine = get(),
            pluginUserConfig = get(),
            pluginStatusStore = get(),
            playbackController = get(),
            scrobbleManager = get(),
            lastFmStatus = get(),
            scrobblerSignInNotices = get(),
            pluginLibraries = get(),
            playlistUrlImporter = get(),
            exoPlayerStreamCache = get(),
            offlinePlaylistManager = get(),
            storageLocationManager = get(),
        )
    }
    // Settings › Backup: before the library is replaced, the old queue has to go.
    // `QueuePersistence` keeps saving the in-memory queue, so leaving it would
    // write it back over the restored library and bring it back on the next
    // launch. Called on the main thread, as `PlaybackController` requires.
    viewModel {
        val playback = get<PlaybackController>()
        BackupViewModel(
            backupService = get(),
            beforeRestore = {
                // `stopAndClear` takes the current track off screen and off the
                // speakers; `clearQueue` then empties Up Next. Clearing the
                // queue alone left the track playing (and being scrobbled, and
                // re-saved by QueuePersistence) across the swap.
                runCatching { playback.stopAndClear() }
                runCatching { playback.clearQueue() }
            },
        )
    }
    viewModelOf(::HomeViewModel)
    viewModelOf(::LibraryViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::NowPlayingViewModel)
    viewModelOf(::ChatViewModel)
    viewModelOf(::HistoryViewModel)
    viewModelOf(::FriendsViewModel)
    viewModelOf(::FriendDetailViewModel)
    viewModelOf(::ArtistViewModel)
    viewModelOf(::AlbumViewModel)
    viewModelOf(::PlaylistsViewModel)
    viewModelOf(::PlaylistDetailViewModel)
    viewModelOf(::EditPlaylistViewModel)
    viewModelOf(::WeeklyPlaylistViewModel)
    viewModelOf(::ServicePlaylistViewModel)
    viewModelOf(::RecommendationsViewModel)
    viewModelOf(::FreshDropsViewModel)
    viewModelOf(::CriticalDarlingsViewModel)
    viewModelOf(::CatalogAlbumMenuViewModel)
    viewModelOf(::PopOfTheTopsViewModel)
    viewModelOf(::ConcertsViewModel)
    viewModelOf(::SyncViewModel)
    viewModelOf(::PlaylistSyncChannelsViewModel)
    single { com.parachord.android.deeplink.LockedLinkNotifier(androidContext()) }
    viewModelOf(::DeepLinkViewModel)
}

/** `pluginIsOn` as Android decides it: by connection state, not `active_resolvers`. */
private suspend fun androidPluginIsOn(
    settings: com.parachord.shared.settings.SettingsStore,
    id: String,
    isMetaService: Boolean,
    needsAccount: Boolean,
): Boolean {
    val connected = when (id) {
        "spotify" -> settings.getSpotifyAccessToken() != null
        "applemusic" -> settings.getAppleMusicUserToken() != null
        "soundcloud" -> settings.getSoundCloudToken() != null
        else -> true
    }
    return com.parachord.shared.plugin.pluginIsOn(
        id = id,
        isMetaService = isMetaService,
        needsAccount = needsAccount,
        connected = connected,
        activeResolvers = settings.getActiveResolvers(),
        disabledPlugins = settings.getDisabledPlugins(),
        disabledMetaProviders = settings.getDisabledMetaProviders(),
    )
}

/**
 * OkHttp's request log, safe to leave on in debug: `.axe` plugin fetches go
 * through this client (NativeBridge), and their URLs carry keys (an old
 * `gemini.axe` `?key=`, Last.fm's `api_key=`, Subsonic's `t=` / `s=`). Every
 * line goes through the shared [com.parachord.shared.api.SecretRedaction],
 * secret headers are hidden, and release builds log nothing.
 * (OkHttp 4.12 has no `redactQueryParams`; the redacting logger does that job.)
 */
internal fun redactingLoggingInterceptor(
    debug: Boolean = com.parachord.android.BuildConfig.DEBUG,
    sink: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
): HttpLoggingInterceptor =
    HttpLoggingInterceptor { line -> sink.log(com.parachord.shared.api.SecretRedaction.redactSecrets(line)) }.apply {
        level = if (debug) HttpLoggingInterceptor.Level.BASIC else HttpLoggingInterceptor.Level.NONE
        com.parachord.shared.api.SecretRedaction.SECRET_HEADERS.forEach { redactHeader(it) }
    }

/**
 * The album and artist removal markers' stores (#1037), each under its kind's
 * key in the song markers' preferences file. Each store reads the file every
 * time, so the sync's and the backup's copies never disagree.
 */
private fun androidKindTombstoneStores(
    context: android.content.Context,
): Map<com.parachord.shared.sync.TombstoneKind, com.parachord.shared.sync.TombstoneStore> {
    val prefs = context.getSharedPreferences("parachord_tombstones", android.content.Context.MODE_PRIVATE)
    return listOf(com.parachord.shared.sync.TombstoneKind.ALBUMS, com.parachord.shared.sync.TombstoneKind.ARTISTS)
        .associateWith { kind ->
            com.parachord.shared.sync.KvTombstoneStore(
                loadBlob = { prefs.getString(kind.storeKey, null) },
                saveBlob = { value -> prefs.edit().putString(kind.storeKey, value).apply() },
            )
        }
}
