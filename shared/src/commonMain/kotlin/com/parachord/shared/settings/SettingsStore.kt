package com.parachord.shared.settings

import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.parachord.shared.store.SettingsMigration
import com.parachord.shared.sync.SyncEngineMode
import kotlin.concurrent.Volatile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * KMP preferences store — successor to the desktop app's electron-store.
 *
 * Phase 9B Stage 3 (Apr 2026) moved this class from `app/` into
 * `shared/commonMain` so iOS can consume the same API. All non-secure
 * preferences live in [KvStore] (multiplatform-settings backed —
 * `SharedPreferences` on Android, `NSUserDefaults` on iOS). OAuth tokens
 * and BYO API keys live in [SecureTokenStore] (per-platform encrypted
 * backing — `EncryptedSharedPreferences` on Android, Keychain on iOS).
 *
 * **Migration to KvStore on Android.** Older installs stored everything
 * in Jetpack DataStore (`parachord_settings`). On first construction
 * with a non-NoOp [SettingsMigration], [ensureMigrated] copies every
 * recognized key from DataStore into KvStore (`parachord_kmp_prefs`)
 * and writes a `_migration_v1` marker. Subsequent launches see the
 * marker and skip the copy. iOS installs start fresh with [SettingsMigration.NoOp].
 *
 * (Phase 9B Stage 2 had a narrower `_migration_sync_v1` marker for the
 * sync key family. Stage 3 supersedes it with a single unified marker
 * — the old marker is left in place but no longer consulted.)
 *
 * security: C4 — encrypt tokens at rest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStore(
    val secureStore: SecureTokenStore,
    private val kv: KvStore,
    private val migration: SettingsMigration = SettingsMigration.NoOp,
    private val appleMusicDeveloperTokenFallback: String = "",
) : com.parachord.shared.sync.SyncSettingsProvider {

    companion object {
        /**
         * Which Apple Music developer token to use (#498, desktop
         * parachord#1216 / #1218). The one saved in Settings wins while it's
         * current: the user's Apple Music sign-in was made with it. An expired
         * saved token falls through to the build's ([onSkip] is told), which
         * the build rotates before it lapses. The saved token is kept, not
         * deleted. When the build has none, the expired saved token is still
         * returned, so MusicKit reports the expiry instead of "not set up".
         */
        fun pickAppleMusicDeveloperToken(
            saved: String?,
            build: String?,
            nowMs: Long = com.parachord.shared.platform.currentTimeMillis(),
            onSkip: () -> Unit = {},
        ): String? {
            val savedToken = saved?.ifBlank { null }
            val buildToken = build?.ifBlank { null }
            if (savedToken != null && buildToken != null &&
                com.parachord.shared.api.AppleMusicTokenExpiry.isExpired(savedToken, nowMs)
            ) {
                onSkip()
                return buildToken
            }
            return savedToken ?: buildToken
        }

        const val THEME_MODE = "theme_mode"
        const val SCROBBLING_ENABLED = "scrobbling_enabled"
        const val PERSIST_QUEUE = "persist_queue"
        /** What a tile on the car's Home does when tapped (`play` / `open`, [com.parachord.shared.car.CarHomeTileTap]). */
        const val CAR_HOME_TILE_TAP = "car_home_tile_tap"
        /** Use Shuffleupagus to interpret natural-language car/Siri voice requests (default on). */
        const val CAR_VOICE_AI_INTENT = "car_voice_ai_intent"
        /** Plugin Widevine streams' quality tier (`max`/`high`/`standard`/`saver`), desktop's key. */
        const val PLAYBACK_QUALITY = "playback_quality"
        /** Adapt the stream's quality to the connection (at or below the tier), desktop's key. */
        const val PLAYBACK_ABR = "playback_abr"
        /** Prefer Dolby Atmos (E-AC-3 JOC) mixes, desktop's key. */
        const val PLAYBACK_SPATIAL = "playback_spatial"
        /** Opt-in disk cache for streams (Subsonic & Amazon Music only; both apps). */
        const val STREAM_CACHE_ENABLED = "exoplayer_cache_enabled"
        /** Maximum stream cache size in bytes. */
        const val STREAM_CACHE_MAX_BYTES = "exoplayer_cache_max_bytes"
        const val PERSISTED_QUEUE_STATE = "persisted_queue_state"
        const val PERSISTED_QUEUE_POSITION = "persisted_queue_position"
        /** Playlists, albums and mixes started and not finished, for Home's Jump back in (#977). */
        const val RECENT_PLAY_CONTEXTS = "recent_play_contexts"
        const val LASTFM_USERNAME = "lastfm_username"
        const val LISTENBRAINZ_USERNAME = "listenbrainz_username"
        const val RESOLVER_ORDER = "resolver_order"
        const val ACTIVE_RESOLVERS = "active_resolvers"
        const val RESOLVER_VOLUME_OFFSETS = "resolver_volume_offsets"
        const val DISABLED_META_PROVIDERS = "disabled_meta_providers"
        const val BLOCKED_RECOMMENDATIONS = "blocked_recommendations"
        const val SEND_LISTENING_HISTORY = "send_listening_history"
        const val CHATGPT_MODEL = "chatgpt_model"
        const val CLAUDE_MODEL = "claude_model"
        const val GEMINI_MODEL = "gemini_model"
        const val SELECTED_CHAT_PROVIDER = "selected_chat_provider"
        const val APPLE_MUSIC_STOREFRONT = "apple_music_storefront"
        const val PREFERRED_SPOTIFY_DEVICE_ID = "preferred_spotify_device_id"
        const val SORT_ARTISTS = "sort_artists"
        const val SORT_ALBUMS = "sort_albums"
        const val SORT_TRACKS = "sort_tracks"
        const val SORT_FRIENDS = "sort_friends"
        const val SORT_PLAYLISTS = "sort_playlists"
        const val DELETED_FRIEND_KEYS = "deleted_friend_keys"
        /** Resolver ids the user switched off for Recommendations (CSV). */
        const val RECOMMENDATIONS_OFF_RESOLVERS = "recommendations_off_resolvers"
        /** Plug-ins whose library is left out of the Collection (CSV, #872). On unless listed. */
        const val LIBRARY_OFF_RESOLVERS = "library_off_resolvers"
        /** Plug-ins whose offline downloads are turned off (CSV). On unless listed. */
        const val OFFLINE_OFF_RESOLVERS = "offline_off_resolvers"
        /** Whether downloaded offline files take precedence over resolver priority when online (default true). */
        const val PREFER_DOWNLOADED_OVER_PRIORITY = "prefer_downloaded_over_priority"
        /** Whether offline playlist downloads are restricted to unmetered (Wi-Fi) networks (default true). */
        const val OFFLINE_WIFI_ONLY = "offline_wifi_only"
        /** Selected storage volume for stream cache and offline downloads ("internal" | "sd_card"). */
        const val STORAGE_LOCATION = "storage_location"
        /** Music plug-ins whose "Play from X" is off (CSV, #707, desktop parachord#1505). */
        const val PLAYBACK_OFF_RESOLVERS = "playback_off_resolvers"
        /** Music plug-ins whose "Use metadata from X" is off (CSV, #707). */
        const val METADATA_OFF_RESOLVERS = "metadata_off_resolvers"
        /** The whole resolver ranking, disabled plug-ins included (CSV, desktop `resolver_order_memory`). */
        const val RESOLVER_ORDER_MEMORY = "resolver_order_memory"
        const val CONCERT_LATITUDE = "concert_latitude"
        const val CONCERT_LONGITUDE = "concert_longitude"
        const val CONCERT_CITY = "concert_city"
        const val CONCERT_RADIUS = "concert_radius_miles"
        const val LAST_PLUGIN_SYNC = "last_plugin_sync_timestamp"
        const val DISABLED_PLUGINS = "disabled_plugins"
        const val SPOTIFY_ACCESS_TOKEN_EXPIRES_AT = "spotify_access_token_expires_at"
        /** When the current Spotify grant was authorized (epoch ms), the start
         *  of its 6-month clock (#352). Same key as desktop; per-device by
         *  design, since each client has its own grant. */
        const val SPOTIFY_AUTHORIZED_AT = "spotify_authorized_at"
        /** When the user last dismissed the pre-expiry warning (epoch ms). */
        const val SPOTIFY_EXPIRY_WARNING_DISMISSED_AT = "spotify_expiry_warning_dismissed_at"

        /** Per-service opt-in toggle for the loved-tracks push. Mirrors
         *  desktop's `scrobbler_love_push_enabled` shape from the design
         *  doc (`docs/plans/2026-05-03-loved-tracks-scrobbler-push-design.md`).
         *  CSV format `service:bool,service:bool` (e.g. `lastfm:true,listenbrainz:false`).
         *  Default for unset service = false (per desktop's "default OFF"). */
        const val LOVE_PUSH_ENABLED = "scrobbler_love_push_enabled"

        /** Idempotency cache: `trackId -> {service: epochMs}` of completed
         *  love pushes. JSON-encoded `{ "<trackId>": { "lastfm": 1234, "listenbrainz": 1235 } }`.
         *  Survives crashes mid-backfill (each successful push writes its
         *  key before moving on, so resume picks up where it left off).
         *  Mirrors desktop's `love_pushed_keys`. */
        const val LOVE_PUSHED_KEYS = "love_pushed_keys"
        /** The loved-tracks import's cursor per service (#861). Desktop's key. */
        const val LOVE_IMPORT_CURSOR = "love_import_cursor"
        /** Home's getting-started state, JSON `{active, played, skipped}` (desktop `home_getting_started`). */
        const val HOME_GETTING_STARTED = "home_getting_started"
        /** Dismissed "Finish setting up" item ids, CSV (desktop `home_setup_dismissed`). */
        const val HOME_SETUP_DISMISSED = "home_setup_dismissed"

        // Sync key family (Phase 9B Stage 2 — already KvStore-resident)
        const val SYNC_ENABLED = "sync_enabled"
        const val SYNC_PROVIDER = "sync_provider"
        const val SYNC_TRACKS = "sync_tracks"
        const val SYNC_ALBUMS = "sync_albums"
        const val SYNC_ARTISTS = "sync_artists"
        const val SYNC_PLAYLISTS = "sync_playlists"
        const val SYNC_SELECTED_PLAYLIST_IDS = "sync_selected_playlist_ids"
        const val SYNC_LAST_COMPLETED_AT = "sync_last_completed_at"
        const val SYNC_PUSH_LOCAL_PLAYLISTS = "sync_push_local_playlists"
        const val SYNC_DATA_VERSION = "sync_data_version"
        // Dedicated one-shot flag for the cross-provider track-dedup wipe. NOT on
        // the SYNC_DATA_VERSION counter — that counter is shared by the playlist
        // dedup migration, and bumping it here would skip migrations that haven't
        // run yet on a fresh-from-old install.
        const val TRACK_DEDUP_V1_DONE = "track_dedup_v1_done"
        const val EARLIER_SAVES_MARKED = "earlier_saves_marked_1036"
        const val WRONG_SONG_PURGE_DONE = "wrong_song_sources_purge"
        const val TRACK_SOURCES_STORED_ID_PURGE_DONE = "track_sources_stored_id_purge_566"
        const val ENABLED_SYNC_PROVIDERS = "enabled_sync_providers"
        // N-way multimaster playlist sync (per-user opt-in, default OFF). Gates
        // the WHOLE N-way path — migration bootstrap, shadow mode, propagation.
        // Inert until flipped on, so Phases 2-3 ship dark.
        const val NWAY_ENABLED = "nway_enabled"
        // Separate, stricter opt-in for N-way PROPAGATION (real pushes). Requires
        // NWAY_ENABLED too. Default OFF — migration + shadow run under
        // NWAY_ENABLED; only this flag lets the engine actually write to
        // providers. Keeps validation (shadow) and writes (propagation) distinct.
        const val NWAY_PROPAGATE = "nway_propagate"

        // Single source of truth for the per-client sync-engine selection
        // (`legacy` | `shadow` | `new` — parachord#911 / mobile#289). Supersedes
        // the two booleans above, which are now derived + write-through (downgrade
        // safety). Lazily consolidated from NWAY_ENABLED/NWAY_PROPAGATE on the
        // first ensureMigrated(). Same key name as desktop's electron-store value.
        const val SYNC_ENGINE_MODE = "sync_engine_mode"

        /** Per-provider opt-in for which collection axes to sync.
         *  Keyed as `sync_collections_<providerId>` ("tracks,albums,artists,playlists").
         *  Absent ⇒ default to ALL axes (preserves the global-toggle behavior
         *  that existed before per-provider opt-in landed). */
        fun syncCollectionsKey(providerId: String) = "sync_collections_$providerId"

        /** Per-provider playlist-push selection. `sync_playlist_mode_<id>` holds
         *  ALL|NONE|SELECTED; `sync_playlist_ids_<id>` holds the CSV of local
         *  playlist ids used when SELECTED. Absent mode ⇒ ALL for spotify /
         *  applemusic, NONE for listenbrainz (desktop parity). */
        fun playlistModeKey(providerId: String) = "sync_playlist_mode_$providerId"
        fun playlistIdsKey(providerId: String) = "sync_playlist_ids_$providerId"

        /** Per-provider PULL allowlist (which remote playlists to import). */
        fun pullPlaylistsKey(providerId: String) = "sync_pull_playlists_$providerId"

        /** Per-playlist channel override (which providers ONE playlist syncs with). */
        fun playlistChannelsKey(localPlaylistId: String) = "sync_playlist_channels_$localPlaylistId"

        /** Per-playlist MIRROR-ONLY flag (one-way mirror FROM the source). */
        fun playlistMirrorOnlyKey(localPlaylistId: String) = "sync_playlist_mirror_only_$localPlaylistId"

        /** Marker key — set to `true` once the one-shot DataStore→KvStore
         *  copy completes. Lives in KvStore so it survives across reboots
         *  without re-running the migration. */
        const val MIGRATION_DONE_V1 = "_migration_v1"

        /** Default canonical resolver order matching the desktop app. */
        private const val DEFAULT_RESOLVER_ORDER =
            "spotify,applemusic,bandcamp,soundcloud,localfiles,subsonic,youtube"
    }

    @Volatile private var migrated = false
    private val migrationMutex = Mutex()

    /**
     * One-shot migration of legacy preferences into [kv]. Idempotent —
     * the marker key in [kv] prevents repeated runs across launches.
     * Mutex-guarded so concurrent first-callers serialize on the same
     * pass instead of racing.
     */
    private suspend fun ensureMigrated() {
        if (migrated) return
        migrationMutex.withLock {
            if (migrated) return
            if (!kv.getBoolean(MIGRATION_DONE_V1)) {
                migration.migrate(kv)
                kv.setBoolean(MIGRATION_DONE_V1, true)
            }
            // One-time consolidation of the two legacy N-way booleans into the
            // single sync_engine_mode key (parachord#911 / #289). Idempotent —
            // only writes when the mode key is still absent, so it runs once per
            // install (existing or fresh) and is behavior-neutral.
            if (kv.getStringOrNull(SYNC_ENGINE_MODE) == null) {
                kv.setString(
                    SYNC_ENGINE_MODE,
                    SyncEngineMode.fromLegacyBooleans(
                        kv.getBoolean(NWAY_ENABLED, default = false),
                        kv.getBoolean(NWAY_PROPAGATE, default = false),
                    ),
                )
            }
            migrated = true
        }
    }

    /** Inline-able migration hook for flow builders. */
    private fun migratedFlow(): Flow<Unit> = flow {
        ensureMigrated()
        emit(Unit)
    }

    // ── Theme / scrobbling / queue ───────────────────────────────────

    val themeMode: Flow<String> = migratedFlow().flatMapConcat {
        kv.observeString(THEME_MODE, default = "system")
    }
    val scrobblingEnabled: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(SCROBBLING_ENABLED, default = false)
    }
    val persistQueue: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(PERSIST_QUEUE, default = true)
    }
    /** Single source of truth for sync-engine selection (parachord#911 / #289). */
    val syncEngineModeFlow: Flow<String> = migratedFlow().flatMapConcat {
        kv.observeString(SYNC_ENGINE_MODE, default = SyncEngineMode.DEFAULT_MODE)
    }
    /** Legacy view — N-way active (shadow|new). Derived from [syncEngineModeFlow]. */
    val nwayEnabledFlow: Flow<Boolean> =
        syncEngineModeFlow.map { SyncEngineMode.nwayActive(it) }

    @Throws(Throwable::class)
    suspend fun setThemeMode(mode: String) {
        ensureMigrated()
        kv.setString(THEME_MODE, mode)
    }

    @Throws(Throwable::class)
    suspend fun setScrobblingEnabled(enabled: Boolean) {
        ensureMigrated()
        kv.setBoolean(SCROBBLING_ENABLED, enabled)
    }

    // ── Playback quality (plugin Widevine streams; desktop's keys) ───

    /** The stored tier, normalized (earlier builds' names map over); `max` by default. */
    val playbackQuality: Flow<com.parachord.shared.playback.drm.PlaybackQualityTier> = migratedFlow().flatMapConcat {
        kv.observeString(PLAYBACK_QUALITY, default = com.parachord.shared.playback.drm.PlaybackQualityTier.DEFAULT.key)
    }.map { com.parachord.shared.playback.drm.PlaybackQualityTier.normalize(it) ?: com.parachord.shared.playback.drm.PlaybackQualityTier.DEFAULT }
    val playbackAbr: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(PLAYBACK_ABR, default = com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_ABR)
    }
    val playbackSpatial: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(PLAYBACK_SPATIAL, default = com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_SPATIAL)
    }

    /** The three settings as a play reads them at its start. */
    @Throws(Throwable::class)
    suspend fun getPlaybackQualitySettings(): com.parachord.shared.playback.drm.PlaybackQualitySettings {
        ensureMigrated()
        return com.parachord.shared.playback.drm.PlaybackQualitySettings(
            tier = com.parachord.shared.playback.drm.PlaybackQualityTier.normalize(kv.getStringOrNull(PLAYBACK_QUALITY))
                ?: com.parachord.shared.playback.drm.PlaybackQualityTier.DEFAULT,
            adaptive = kv.getBoolean(PLAYBACK_ABR, default = com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_ABR),
            spatial = kv.getBoolean(PLAYBACK_SPATIAL, default = com.parachord.shared.playback.drm.DEFAULT_PLAYBACK_SPATIAL),
        )
    }

    @Throws(Throwable::class)
    suspend fun setPlaybackQuality(tier: com.parachord.shared.playback.drm.PlaybackQualityTier) {
        ensureMigrated(); kv.setString(PLAYBACK_QUALITY, tier.key)
    }

    @Throws(Throwable::class)
    suspend fun setPlaybackAbr(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(PLAYBACK_ABR, enabled)
    }

    @Throws(Throwable::class)
    suspend fun setPlaybackSpatial(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(PLAYBACK_SPATIAL, enabled)
    }

    // ── Stream cache (both apps; Subsonic & Amazon Music) ────

    val streamCacheEnabled: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(STREAM_CACHE_ENABLED, default = com.parachord.shared.playback.DEFAULT_STREAM_CACHE_ENABLED)
    }

    val streamCacheMaxBytes: Flow<Long> = migratedFlow().flatMapConcat {
        kv.observeLong(STREAM_CACHE_MAX_BYTES, default = com.parachord.shared.playback.PlaybackCacheLimitPreset.DEFAULT.bytes)
    }.map { com.parachord.shared.playback.PlaybackCacheLimitPreset.normalizeBytes(it) }

    @Throws(Throwable::class)
    suspend fun getStreamCacheSettings(): com.parachord.shared.playback.PlaybackCacheSettings {
        ensureMigrated()
        return com.parachord.shared.playback.PlaybackCacheSettings(
            enabled = kv.getBoolean(STREAM_CACHE_ENABLED, default = com.parachord.shared.playback.DEFAULT_STREAM_CACHE_ENABLED),
            maxBytes = com.parachord.shared.playback.PlaybackCacheLimitPreset.normalizeBytes(
                kv.getLong(STREAM_CACHE_MAX_BYTES, default = com.parachord.shared.playback.PlaybackCacheLimitPreset.DEFAULT.bytes),
            ),
        )
    }

    @Throws(Throwable::class)
    suspend fun setStreamCacheEnabled(enabled: Boolean) {
        ensureMigrated()
        kv.setBoolean(STREAM_CACHE_ENABLED, enabled)
    }

    @Throws(Throwable::class)
    suspend fun setStreamCacheMaxBytes(maxBytes: Long) {
        ensureMigrated()
        kv.setLong(
            STREAM_CACHE_MAX_BYTES,
            com.parachord.shared.playback.PlaybackCacheLimitPreset.normalizeBytes(maxBytes),
        )
    }

    // ── Offline playback ─────────────────────────────────────────────

    /** Prefer downloaded offline audio over resolver priority when online (default ON). */
    val preferDownloadedOverPriorityFlow: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(PREFER_DOWNLOADED_OVER_PRIORITY, default = true)
    }

    @Throws(Throwable::class)
    suspend fun getPreferDownloadedOverPriority(): Boolean {
        ensureMigrated()
        return kv.getBoolean(PREFER_DOWNLOADED_OVER_PRIORITY, default = true)
    }

    @Throws(Throwable::class)
    suspend fun setPreferDownloadedOverPriority(prefer: Boolean) {
        ensureMigrated()
        kv.setBoolean(PREFER_DOWNLOADED_OVER_PRIORITY, prefer)
    }

    /** Restrict offline playlist downloads to unmetered (Wi-Fi) networks (default ON). */
    val offlineWifiOnlyFlow: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(OFFLINE_WIFI_ONLY, default = true)
    }

    @Throws(Throwable::class)
    suspend fun getOfflineWifiOnly(): Boolean {
        ensureMigrated()
        return kv.getBoolean(OFFLINE_WIFI_ONLY, default = true)
    }

    @Throws(Throwable::class)
    suspend fun setOfflineWifiOnly(wifiOnly: Boolean) {
        ensureMigrated()
        kv.setBoolean(OFFLINE_WIFI_ONLY, wifiOnly)
    }

    // ── Storage location (stream cache + offline downloads) ─────────

    val storageLocationFlow: Flow<com.parachord.shared.storage.StorageLocation> = migratedFlow().flatMapConcat {
        kv.observeString(STORAGE_LOCATION).map { raw ->
            com.parachord.shared.storage.StorageLocation.fromKey(raw)
        }
    }

    @Throws(Throwable::class)
    suspend fun getStorageLocation(): com.parachord.shared.storage.StorageLocation {
        ensureMigrated()
        return com.parachord.shared.storage.StorageLocation.fromKey(kv.getStringOrNull(STORAGE_LOCATION))
    }

    @Throws(Throwable::class)
    suspend fun setStorageLocation(location: com.parachord.shared.storage.StorageLocation) {
        ensureMigrated()
        kv.setString(STORAGE_LOCATION, location.key)
    }

    // ── Sort preferences ─────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getSortArtists(): String? {
        ensureMigrated(); return kv.getStringOrNull(SORT_ARTISTS)
    }
    @Throws(Throwable::class)
    suspend fun getSortAlbums(): String? {
        ensureMigrated(); return kv.getStringOrNull(SORT_ALBUMS)
    }
    @Throws(Throwable::class)
    suspend fun getSortTracks(): String? {
        ensureMigrated(); return kv.getStringOrNull(SORT_TRACKS)
    }
    @Throws(Throwable::class)
    suspend fun getSortFriends(): String? {
        ensureMigrated(); return kv.getStringOrNull(SORT_FRIENDS)
    }
    @Throws(Throwable::class)
    suspend fun getSortPlaylists(): String? {
        ensureMigrated(); return kv.getStringOrNull(SORT_PLAYLISTS)
    }

    @Throws(Throwable::class)
    suspend fun setSortArtists(sort: String) { ensureMigrated(); kv.setString(SORT_ARTISTS, sort) }
    @Throws(Throwable::class)
    suspend fun setSortAlbums(sort: String) { ensureMigrated(); kv.setString(SORT_ALBUMS, sort) }
    @Throws(Throwable::class)
    suspend fun setSortTracks(sort: String) { ensureMigrated(); kv.setString(SORT_TRACKS, sort) }
    @Throws(Throwable::class)
    suspend fun setSortFriends(sort: String) { ensureMigrated(); kv.setString(SORT_FRIENDS, sort) }
    @Throws(Throwable::class)
    suspend fun setSortPlaylists(sort: String) {
        ensureMigrated(); kv.setString(SORT_PLAYLISTS, sort)
    }

    // ── Spotify tokens (SecureTokenStore) ────────────────────────────

    @Throws(Throwable::class)
    suspend fun setSpotifyTokens(accessToken: String, refreshToken: String) {
        secureStore.set("spotify_access_token", accessToken)
        secureStore.set("spotify_refresh_token", refreshToken)
    }

    fun getSpotifyAccessTokenFlow(): Flow<String?> =
        secureStore.observe("spotify_access_token")

    @Throws(Throwable::class)
    suspend fun getSpotifyAccessToken(): String? =
        secureStore.get("spotify_access_token")

    @Throws(Throwable::class)
    suspend fun getSpotifyRefreshToken(): String? =
        secureStore.get("spotify_refresh_token")

    @Throws(Throwable::class)
    suspend fun clearSpotifyTokens() {
        secureStore.remove("spotify_access_token")
        secureStore.remove("spotify_refresh_token")
        ensureMigrated(); kv.remove(SPOTIFY_ACCESS_TOKEN_EXPIRES_AT)
        kv.remove(SPOTIFY_AUTHORIZED_AT)
        kv.remove(SPOTIFY_EXPIRY_WARNING_DISMISSED_AT)
    }

    /**
     * Start the Spotify grant's 6-month clock: call on every successful
     * authorization-code exchange (not on a refresh, which doesn't extend the
     * grant). Also clears a dismissed pre-expiry warning, so the new grant's
     * warning shows in full when its time comes.
     */
    @Throws(Throwable::class)
    suspend fun markSpotifyAuthorized(nowMs: Long) {
        ensureMigrated()
        kv.setLong(SPOTIFY_AUTHORIZED_AT, nowMs)
        kv.remove(SPOTIFY_EXPIRY_WARNING_DISMISSED_AT)
    }

    /** When the current grant was authorized, or 0 when not recorded. */
    @Throws(Throwable::class)
    suspend fun getSpotifyAuthorizedAt(): Long {
        ensureMigrated(); return kv.getLong(SPOTIFY_AUTHORIZED_AT, default = 0L)
    }

    @Throws(Throwable::class)
    suspend fun getSpotifyExpiryWarningDismissedAt(): Long {
        ensureMigrated(); return kv.getLong(SPOTIFY_EXPIRY_WARNING_DISMISSED_AT, default = 0L)
    }

    @Throws(Throwable::class)
    suspend fun setSpotifyExpiryWarningDismissedAt(nowMs: Long) {
        ensureMigrated(); kv.setLong(SPOTIFY_EXPIRY_WARNING_DISMISSED_AT, nowMs)
    }

    /**
     * Epoch-millis when the current Spotify access token expires. Computed
     * as `now + expires_in * 1000` after every successful token response
     * (initial auth + refresh). Read by the foreground hook to proactively
     * refresh within a 5-minute window — moves the user-visible discovery
     * moment for a dead refresh token from "tap play, wait 23s in silence"
     * to "open app, banner immediately shows".
     *
     * Returns 0 if never set (treat as "expired / refresh now").
     */
    @Throws(Throwable::class)
    suspend fun getSpotifyAccessTokenExpiresAt(): Long {
        ensureMigrated(); return kv.getLong(SPOTIFY_ACCESS_TOKEN_EXPIRES_AT, default = 0L)
    }

    @Throws(Throwable::class)
    suspend fun setSpotifyAccessTokenExpiresAt(expiresAt: Long) {
        ensureMigrated(); kv.setLong(SPOTIFY_ACCESS_TOKEN_EXPIRES_AT, expiresAt)
    }

    // ── Last.fm session + username ───────────────────────────────────

    fun getLastFmSessionKeyFlow(): Flow<String?> =
        secureStore.observe("lastfm_session_key")

    @Throws(Throwable::class)
    suspend fun getLastFmSessionKey(): String? =
        secureStore.get("lastfm_session_key")

    @Throws(Throwable::class)
    suspend fun setLastFmSession(sessionKey: String) {
        secureStore.set("lastfm_session_key", sessionKey)
    }

    @Throws(Throwable::class)
    suspend fun clearLastFmSession() {
        secureStore.remove("lastfm_session_key")
        ensureMigrated()
        kv.remove(LASTFM_USERNAME)
    }

    @Throws(Throwable::class)
    suspend fun getLastFmUsername(): String? {
        ensureMigrated(); return kv.getStringOrNull(LASTFM_USERNAME)
    }

    fun getLastFmUsernameFlow(): Flow<String?> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(LASTFM_USERNAME)
    }

    @Throws(Throwable::class)
    suspend fun setLastFmUsername(username: String) {
        ensureMigrated(); kv.setString(LASTFM_USERNAME, username)
    }

    // ── ListenBrainz username + token ────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getListenBrainzUsername(): String? {
        ensureMigrated(); return kv.getStringOrNull(LISTENBRAINZ_USERNAME)?.ifBlank { null }
    }

    fun getListenBrainzUsernameFlow(): Flow<String?> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(LISTENBRAINZ_USERNAME).map { it?.ifBlank { null } }
    }

    @Throws(Throwable::class)
    suspend fun setListenBrainzUsername(username: String) {
        ensureMigrated(); kv.setString(LISTENBRAINZ_USERNAME, username)
    }

    @Throws(Throwable::class)
    suspend fun clearListenBrainzUsername() {
        ensureMigrated(); kv.remove(LISTENBRAINZ_USERNAME)
    }

    @Throws(Throwable::class)
    suspend fun getListenBrainzToken(): String? = secureStore.get("listenbrainz_token")

    fun getListenBrainzTokenFlow(): Flow<String?> = secureStore.observe("listenbrainz_token")

    @Throws(Throwable::class)
    suspend fun setListenBrainzToken(token: String) {
        secureStore.set("listenbrainz_token", token)
    }

    @Throws(Throwable::class)
    suspend fun clearListenBrainzToken() {
        secureStore.remove("listenbrainz_token")
    }

    // ── SoundCloud (tokens + BYO credentials) ────────────────────────

    @Throws(Throwable::class)
    suspend fun setSoundCloudToken(token: String) {
        secureStore.set("soundcloud_access_token", token)
    }

    @Throws(Throwable::class)
    suspend fun setSoundCloudTokens(accessToken: String, refreshToken: String) {
        secureStore.set("soundcloud_access_token", accessToken)
        secureStore.set("soundcloud_refresh_token", refreshToken)
    }

    fun getSoundCloudTokenFlow(): Flow<String?> = secureStore.observe("soundcloud_access_token")

    @Throws(Throwable::class)
    suspend fun getSoundCloudToken(): String? = secureStore.get("soundcloud_access_token")

    @Throws(Throwable::class)
    suspend fun getSoundCloudRefreshToken(): String? = secureStore.get("soundcloud_refresh_token")

    /** When the access token stops working (epoch ms), or null when unknown. */
    @Throws(Throwable::class)
    suspend fun getSoundCloudTokenExpiresAt(): Long? =
        secureStore.get("soundcloud_token_expiry")?.toLongOrNull()

    /** When the tokens were last minted or refreshed (epoch ms), or null. */
    @Throws(Throwable::class)
    suspend fun getSoundCloudLastRefreshAt(): Long? =
        secureStore.get("soundcloud_last_refresh")?.toLongOrNull()

    @Throws(Throwable::class)
    suspend fun setSoundCloudTokenTimes(expiresAt: Long, refreshedAt: Long) {
        secureStore.set("soundcloud_token_expiry", expiresAt.toString())
        secureStore.set("soundcloud_last_refresh", refreshedAt.toString())
    }

    @Throws(Throwable::class)
    suspend fun clearSoundCloudToken() {
        secureStore.remove("soundcloud_access_token")
        secureStore.remove("soundcloud_refresh_token")
        secureStore.remove("soundcloud_token_expiry")
        secureStore.remove("soundcloud_last_refresh")
    }

    // Spotify uses a BYO Developer Client ID (PKCE — no secret). Parachord ships
    // no key; the user creates a free app at developer.spotify.com/dashboard.
    @Throws(Throwable::class)
    suspend fun getSpotifyClientId(): String? = secureStore.get("spotify_client_id")
    fun getSpotifyClientIdFlow(): Flow<String?> = secureStore.observe("spotify_client_id")
    @Throws(Throwable::class)
    suspend fun setSpotifyClientId(clientId: String) { secureStore.set("spotify_client_id", clientId) }
    @Throws(Throwable::class)
    suspend fun clearSpotifyClientId() { secureStore.remove("spotify_client_id") }

    @Throws(Throwable::class)
    suspend fun setSoundCloudCredentials(clientId: String, clientSecret: String) {
        secureStore.set("soundcloud_client_id", clientId)
        secureStore.set("soundcloud_client_secret", clientSecret)
    }

    @Throws(Throwable::class)
    suspend fun getSoundCloudClientId(): String? = secureStore.get("soundcloud_client_id")

    @Throws(Throwable::class)
    suspend fun getSoundCloudClientSecret(): String? = secureStore.get("soundcloud_client_secret")

    fun getSoundCloudClientIdFlow(): Flow<String?> = secureStore.observe("soundcloud_client_id")

    @Throws(Throwable::class)
    suspend fun clearSoundCloudCredentials() {
        secureStore.remove("soundcloud_client_id")
        secureStore.remove("soundcloud_client_secret")
        clearSoundCloudToken()
    }

    // ── Resolver order / active / volume offsets ─────────────────────

    @Throws(Throwable::class)
    suspend fun getResolverOrder(): List<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(RESOLVER_ORDER) ?: DEFAULT_RESOLVER_ORDER
        return raw.split(",").filter { it.isNotBlank() }
    }

    fun getResolverOrderFlow(): Flow<List<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(RESOLVER_ORDER).map { raw ->
            (raw ?: DEFAULT_RESOLVER_ORDER).split(",").filter { it.isNotBlank() }
        }
    }

    @Throws(Throwable::class)
    suspend fun setResolverOrder(order: List<String>) {
        ensureMigrated(); kv.setString(RESOLVER_ORDER, order.joinToString(","))
    }

    @Throws(Throwable::class)
    suspend fun getActiveResolvers(): List<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(ACTIVE_RESOLVERS) ?: return emptyList()
        return raw.split(",").filter { it.isNotBlank() }
    }

    fun getActiveResolversFlow(): Flow<List<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(ACTIVE_RESOLVERS).map { raw ->
            raw?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        }
    }

    @Throws(Throwable::class)
    suspend fun setActiveResolvers(resolvers: List<String>) {
        ensureMigrated(); kv.setString(ACTIVE_RESOLVERS, resolvers.joinToString(","))
    }

    @Throws(Throwable::class)
    suspend fun getResolverVolumeOffsets(): Map<String, Int> {
        ensureMigrated()
        val raw = kv.getStringOrNull(RESOLVER_VOLUME_OFFSETS) ?: return defaultVolumeOffsets()
        return raw.split(",").associate { entry ->
            val parts = entry.split(":")
            parts[0] to (parts.getOrNull(1)?.toIntOrNull() ?: 0)
        }
    }

    @Throws(Throwable::class)
    suspend fun setResolverVolumeOffsets(offsets: Map<String, Int>) {
        ensureMigrated()
        kv.setString(
            RESOLVER_VOLUME_OFFSETS,
            offsets.entries.joinToString(",") { (k, v) -> "$k:$v" },
        )
    }

    // ── Car (Android Auto, Android Automotive, CarPlay) ───────────────

    val carHomeTileTap: Flow<com.parachord.shared.car.CarHomeTileTap> = migratedFlow().flatMapConcat {
        kv.observeString(CAR_HOME_TILE_TAP, default = com.parachord.shared.car.CarHomeTileTap.DEFAULT.key)
    }.map { com.parachord.shared.car.CarHomeTileTap.fromKey(it) }

    @Throws(Throwable::class)
    suspend fun getCarHomeTileTap(): com.parachord.shared.car.CarHomeTileTap {
        ensureMigrated(); return com.parachord.shared.car.CarHomeTileTap.fromKey(kv.getStringOrNull(CAR_HOME_TILE_TAP))
    }

    @Throws(Throwable::class)
    suspend fun setCarHomeTileTap(tap: com.parachord.shared.car.CarHomeTileTap) {
        ensureMigrated(); kv.setString(CAR_HOME_TILE_TAP, tap.key)
    }

    val carVoiceAiIntent: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(CAR_VOICE_AI_INTENT, default = true)
    }

    @Throws(Throwable::class)
    suspend fun getCarVoiceAiIntent(): Boolean {
        ensureMigrated(); return kv.getBoolean(CAR_VOICE_AI_INTENT, default = true)
    }

    @Throws(Throwable::class)
    suspend fun setCarVoiceAiIntent(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(CAR_VOICE_AI_INTENT, enabled)
    }

    // ── Queue persistence ────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun setPersistQueue(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(PERSIST_QUEUE, enabled)
    }

    @Throws(Throwable::class)
    suspend fun isPersistQueueEnabled(): Boolean {
        ensureMigrated(); return kv.getBoolean(PERSIST_QUEUE, default = true)
    }

    /** One-shot cross-provider track-dedup migration flag (#cross-provider-track-dedup). */
    override suspend fun getTrackDedupV1Done(): Boolean {
        ensureMigrated(); return kv.getBoolean(TRACK_DEDUP_V1_DONE, default = false)
    }
    override suspend fun setTrackDedupV1Done() {
        ensureMigrated(); kv.setBoolean(TRACK_DEDUP_V1_DONE, true)
    }
    override suspend fun getEarlierSavesMarked(): Boolean {
        ensureMigrated(); return kv.getBoolean(EARLIER_SAVES_MARKED, default = false)
    }
    override suspend fun setEarlierSavesMarked() {
        ensureMigrated(); kv.setBoolean(EARLIER_SAVES_MARKED, true)
    }

    /** One-shot drop of saved track sources a failed resolve left (#566). */
    @Throws(Throwable::class)
    /** Whether the sources and covers of wrong songs were dropped once (`ResolverRetry.holdsWrongSong`). */
    suspend fun isWrongSongPurgeDone(): Boolean {
        ensureMigrated(); return kv.getBoolean(WRONG_SONG_PURGE_DONE, default = false)
    }

    suspend fun setWrongSongPurgeDone() {
        ensureMigrated(); kv.setBoolean(WRONG_SONG_PURGE_DONE, true)
    }

    suspend fun isTrackSourcesStoredIdPurgeDone(): Boolean {
        ensureMigrated(); return kv.getBoolean(TRACK_SOURCES_STORED_ID_PURGE_DONE, default = false)
    }
    @Throws(Throwable::class)
    suspend fun setTrackSourcesStoredIdPurgeDone() {
        ensureMigrated(); kv.setBoolean(TRACK_SOURCES_STORED_ID_PURGE_DONE, true)
    }

    @Throws(Throwable::class)
    suspend fun getPersistedQueueState(): String? {
        ensureMigrated(); return kv.getStringOrNull(PERSISTED_QUEUE_STATE)
    }

    @Throws(Throwable::class)
    suspend fun setPersistedQueueState(json: String) {
        ensureMigrated(); kv.setString(PERSISTED_QUEUE_STATE, json)
    }

    @Throws(Throwable::class)
    suspend fun clearPersistedQueueState() {
        ensureMigrated(); kv.remove(PERSISTED_QUEUE_STATE); kv.remove(PERSISTED_QUEUE_POSITION)
    }

    /** Where the saved queue's current track had got to (`PlaybackResumePosition`, #567). */
    @Throws(Throwable::class)
    suspend fun getPersistedPlaybackPosition(): String? {
        ensureMigrated(); return kv.getStringOrNull(PERSISTED_QUEUE_POSITION)
    }

    @Throws(Throwable::class)
    suspend fun setPersistedPlaybackPosition(json: String) {
        ensureMigrated(); kv.setString(PERSISTED_QUEUE_POSITION, json)
    }

    // ── Libre.fm session ─────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getLibreFmSessionKey(): String? = secureStore.get("librefm_session_key")

    fun getLibreFmSessionKeyFlow(): Flow<String?> = secureStore.observe("librefm_session_key")

    @Throws(Throwable::class)
    suspend fun setLibreFmSession(sessionKey: String) {
        secureStore.set("librefm_session_key", sessionKey)
    }

    @Throws(Throwable::class)
    suspend fun clearLibreFmSession() {
        secureStore.remove("librefm_session_key")
    }

    // ── Discogs token ────────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getDiscogsToken(): String? =
        secureStore.get("discogs_personal_token")?.ifBlank { null }

    @Throws(Throwable::class)
    suspend fun setDiscogsToken(token: String) {
        secureStore.set("discogs_personal_token", token)
    }

    @Throws(Throwable::class)
    suspend fun clearDiscogsToken() {
        secureStore.remove("discogs_personal_token")
    }

    // ── Apple Music ──────────────────────────────────────────────────

    /**
     * The developer token in use: the one saved in Settings while it's
     * current, else the build's ([pickAppleMusicDeveloperToken], #498).
     */
    fun getAppleMusicDeveloperTokenFlow(): Flow<String?> =
        secureStore.observe("apple_music_developer_token").map { saved ->
            pickAppleMusicDeveloperToken(saved, appleMusicDeveloperTokenFallback, onSkip = ::logSkippedDeveloperToken)
        }

    @Throws(Throwable::class)
    suspend fun getAppleMusicDeveloperToken(): String? =
        pickAppleMusicDeveloperToken(
            secureStore.get("apple_music_developer_token"),
            appleMusicDeveloperTokenFallback,
            onSkip = ::logSkippedDeveloperToken,
        )

    @Volatile private var loggedSkippedDeveloperToken = false

    private fun logSkippedDeveloperToken() {
        if (loggedSkippedDeveloperToken) return
        loggedSkippedDeveloperToken = true
        com.parachord.shared.platform.Log.w(
            "SettingsStore",
            "The Apple Music developer token saved in Settings has expired; using the app's built-in token",
        )
    }

    @Throws(Throwable::class)
    suspend fun setAppleMusicDeveloperToken(token: String) {
        secureStore.set("apple_music_developer_token", token)
    }

    @Throws(Throwable::class)
    suspend fun clearAppleMusicDeveloperToken() {
        secureStore.remove("apple_music_developer_token")
    }

    fun getAppleMusicStorefrontFlow(): Flow<String?> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(APPLE_MUSIC_STOREFRONT).map { it?.ifBlank { null } }
    }

    @Throws(Throwable::class)
    suspend fun getAppleMusicStorefront(): String? {
        ensureMigrated(); return kv.getStringOrNull(APPLE_MUSIC_STOREFRONT)?.ifBlank { null }
    }

    @Throws(Throwable::class)
    suspend fun setAppleMusicStorefront(storefront: String) {
        ensureMigrated(); kv.setString(APPLE_MUSIC_STOREFRONT, storefront)
    }

    /** Persisted Apple Music user token (MUT) — allows skipping re-auth on relaunch. */
    @Throws(Throwable::class)
    suspend fun getAppleMusicUserToken(): String? =
        secureStore.get("apple_music_user_token")?.ifBlank { null }

    /** The Music User Token as it changes (the love rows follow an Apple Music sign-in). */
    fun getAppleMusicUserTokenFlow(): Flow<String?> = secureStore.observe("apple_music_user_token")

    @Throws(Throwable::class)
    suspend fun setAppleMusicUserToken(token: String) {
        secureStore.set("apple_music_user_token", token)
    }

    @Throws(Throwable::class)
    suspend fun clearAppleMusicUserToken() {
        secureStore.remove("apple_music_user_token")
    }

    // ── Preferred Spotify Device ─────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getPreferredSpotifyDeviceId(): String? {
        ensureMigrated(); return kv.getStringOrNull(PREFERRED_SPOTIFY_DEVICE_ID)
    }

    fun getPreferredSpotifyDeviceIdFlow(): Flow<String?> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(PREFERRED_SPOTIFY_DEVICE_ID)
    }

    @Throws(Throwable::class)
    suspend fun setPreferredSpotifyDeviceId(deviceId: String) {
        ensureMigrated(); kv.setString(PREFERRED_SPOTIFY_DEVICE_ID, deviceId)
    }

    @Throws(Throwable::class)
    suspend fun clearPreferredSpotifyDeviceId() {
        ensureMigrated(); kv.remove(PREFERRED_SPOTIFY_DEVICE_ID)
    }

    // ── Metadata provider enable/disable ─────────────────────────────

    @Throws(Throwable::class)
    suspend fun getDisabledMetaProviders(): Set<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(DISABLED_META_PROVIDERS) ?: return emptySet()
        return raw.split(",").filter { it.isNotBlank() }.toSet()
    }

    fun getDisabledMetaProvidersFlow(): Flow<Set<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(DISABLED_META_PROVIDERS).map { raw ->
            raw?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
        }
    }

    @Throws(Throwable::class)
    suspend fun setDisabledMetaProviders(disabled: Set<String>) {
        ensureMigrated(); kv.setString(DISABLED_META_PROVIDERS, disabled.joinToString(","))
    }

    @Throws(Throwable::class)
    suspend fun setMetaProviderEnabled(providerName: String, enabled: Boolean) {
        val current = getDisabledMetaProviders().toMutableSet()
        if (enabled) current.remove(providerName) else current.add(providerName)
        setDisabledMetaProviders(current)
    }

    // ── Recommendation Blocklist ─────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getBlockedRecommendations(): Set<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(BLOCKED_RECOMMENDATIONS) ?: return emptySet()
        return raw.split("\n").filter { it.isNotBlank() }.toSet()
    }

    fun getBlockedRecommendationsFlow(): Flow<Set<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(BLOCKED_RECOMMENDATIONS).map { raw ->
            raw?.split("\n")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
        }
    }

    @Throws(Throwable::class)
    suspend fun addBlockedRecommendation(entry: String) {
        ensureMigrated()
        val current = getBlockedRecommendations().toMutableSet()
        current.add(entry)
        kv.setString(BLOCKED_RECOMMENDATIONS, current.joinToString("\n"))
    }

    // ── Listening History for AI ─────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getSendListeningHistory(): Boolean {
        ensureMigrated(); return kv.getBoolean(SEND_LISTENING_HISTORY, default = true)
    }

    fun getSendListeningHistoryFlow(): Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(SEND_LISTENING_HISTORY, default = true)
    }

    @Throws(Throwable::class)
    suspend fun setSendListeningHistory(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(SEND_LISTENING_HISTORY, enabled)
    }

    // ── AI Providers ─────────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getAiProviderApiKey(providerId: String): String? {
        val secureKey = aiApiKeyName(providerId) ?: return null
        return secureStore.get(secureKey)?.ifBlank { null }
    }

    fun getAiProviderApiKeyFlow(providerId: String): Flow<String?> {
        val secureKey = aiApiKeyName(providerId) ?: return flowOf(null)
        return secureStore.observe(secureKey).map { it?.ifBlank { null } }
    }

    @Throws(Throwable::class)
    suspend fun setAiProviderApiKey(providerId: String, apiKey: String) {
        val secureKey = aiApiKeyName(providerId) ?: return
        secureStore.set(secureKey, apiKey)
    }

    @Throws(Throwable::class)
    suspend fun clearAiProviderApiKey(providerId: String) {
        val secureKey = aiApiKeyName(providerId) ?: return
        secureStore.remove(secureKey)
    }

    @Throws(Throwable::class)
    suspend fun getAiProviderModel(providerId: String): String {
        val key = aiModelKey(providerId) ?: return ""
        ensureMigrated()
        return kv.getStringOrNull(key) ?: ""
    }

    fun getAiProviderModelFlow(providerId: String): Flow<String> {
        val key = aiModelKey(providerId) ?: return flowOf("")
        return migratedFlow().flatMapConcat {
            kv.observeStringOrNull(key).map { it ?: "" }
        }
    }

    @Throws(Throwable::class)
    suspend fun setAiProviderModel(providerId: String, model: String) {
        val key = aiModelKey(providerId) ?: return
        ensureMigrated()
        kv.setString(key, model)
    }

    private fun aiApiKeyName(providerId: String): String? = when (providerId) {
        "chatgpt", "claude", "gemini" -> "ai_${providerId}_api_key"
        else -> null
    }

    private fun aiModelKey(providerId: String): String? = when (providerId) {
        "chatgpt" -> CHATGPT_MODEL
        "claude" -> CLAUDE_MODEL
        "gemini" -> GEMINI_MODEL
        else -> null
    }

    // ── Selected Chat Provider ───────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getSelectedChatProvider(): String? {
        ensureMigrated(); return kv.getStringOrNull(SELECTED_CHAT_PROVIDER)?.ifBlank { null }
    }

    @Throws(Throwable::class)
    suspend fun setSelectedChatProvider(providerId: String) {
        ensureMigrated(); kv.setString(SELECTED_CHAT_PROVIDER, providerId)
    }

    // ── Sync Settings (Phase 9B Stage 2 + Stage 3 unified marker) ────

    val syncEnabledFlow: Flow<Boolean> = migratedFlow().flatMapConcat {
        kv.observeBoolean(SYNC_ENABLED, default = false)
    }

    val lastSyncAtFlow: Flow<Long> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(SYNC_LAST_COMPLETED_AT).map { it?.toLongOrNull() ?: 0L }
    }

    fun getSyncSettingsFlow(): Flow<SyncSettings> = migratedFlow().flatMapConcat {
        combine(
            kv.observeBoolean(SYNC_ENABLED, default = false),
            kv.observeString(SYNC_PROVIDER, default = "spotify"),
            kv.observeBoolean(SYNC_TRACKS, default = true),
            kv.observeBoolean(SYNC_ALBUMS, default = true),
            kv.observeBoolean(SYNC_ARTISTS, default = true),
            kv.observeBoolean(SYNC_PLAYLISTS, default = true),
            kv.observeStringOrNull(SYNC_SELECTED_PLAYLIST_IDS),
            kv.observeBoolean(SYNC_PUSH_LOCAL_PLAYLISTS, default = true),
        ) { values ->
            SyncSettings(
                enabled = values[0] as Boolean,
                provider = values[1] as String,
                syncTracks = values[2] as Boolean,
                syncAlbums = values[3] as Boolean,
                syncArtists = values[4] as Boolean,
                syncPlaylists = values[5] as Boolean,
                selectedPlaylistIds = (values[6] as String? ?: "")
                    .split(",").filter { it.isNotBlank() }.toSet(),
                pushLocalPlaylists = values[7] as Boolean,
            )
        }
    }

    override suspend fun getSyncSettings(): SyncSettings {
        ensureMigrated()
        return SyncSettings(
            enabled = kv.getBoolean(SYNC_ENABLED, default = false),
            provider = kv.getString(SYNC_PROVIDER, default = "spotify"),
            syncTracks = kv.getBoolean(SYNC_TRACKS, default = true),
            syncAlbums = kv.getBoolean(SYNC_ALBUMS, default = true),
            syncArtists = kv.getBoolean(SYNC_ARTISTS, default = true),
            syncPlaylists = kv.getBoolean(SYNC_PLAYLISTS, default = true),
            selectedPlaylistIds = (kv.getStringOrNull(SYNC_SELECTED_PLAYLIST_IDS) ?: "")
                .split(",").filter { it.isNotBlank() }.toSet(),
            pushLocalPlaylists = kv.getBoolean(SYNC_PUSH_LOCAL_PLAYLISTS, default = true),
        )
    }

    @Throws(Throwable::class)
    suspend fun saveSyncSettings(settings: SyncSettings) {
        ensureMigrated()
        kv.setBoolean(SYNC_ENABLED, settings.enabled)
        kv.setString(SYNC_PROVIDER, settings.provider)
        kv.setBoolean(SYNC_TRACKS, settings.syncTracks)
        kv.setBoolean(SYNC_ALBUMS, settings.syncAlbums)
        kv.setBoolean(SYNC_ARTISTS, settings.syncArtists)
        kv.setBoolean(SYNC_PLAYLISTS, settings.syncPlaylists)
        kv.setString(SYNC_SELECTED_PLAYLIST_IDS, settings.selectedPlaylistIds.joinToString(","))
        kv.setBoolean(SYNC_PUSH_LOCAL_PLAYLISTS, settings.pushLocalPlaylists)
    }

    @Throws(Throwable::class)
    suspend fun setSyncEnabled(enabled: Boolean) {
        ensureMigrated(); kv.setBoolean(SYNC_ENABLED, enabled)
    }

    /** The single source of truth for sync-engine selection (parachord#911 / #289):
     *  `legacy` | `shadow` | `new`. Consolidated once from the two legacy N-way
     *  booleans in [ensureMigrated], then read straight from [SYNC_ENGINE_MODE]. */
    override suspend fun getSyncEngineMode(): String {
        ensureMigrated()
        return SyncEngineMode.normalize(kv.getStringOrNull(SYNC_ENGINE_MODE))
    }

    @Throws(Throwable::class)
    suspend fun setSyncEngineMode(mode: String) {
        ensureMigrated()
        val m = SyncEngineMode.normalize(mode)
        kv.setString(SYNC_ENGINE_MODE, m)
        // Keep the legacy booleans coherent for downgrade safety + any direct reader.
        kv.setBoolean(NWAY_ENABLED, SyncEngineMode.nwayActive(m))
        kv.setBoolean(NWAY_PROPAGATE, SyncEngineMode.nwayWritesEnabled(m))
    }

    /** N-way active (shadow|new) — gates migration bootstrap + shadow. Derived
     *  from [getSyncEngineMode]. */
    override suspend fun isNwayEnabled(): Boolean =
        SyncEngineMode.nwayActive(getSyncEngineMode())

    /** N-way PROPAGATION (real provider writes) — only `new`. Derived from
     *  [getSyncEngineMode]. */
    override suspend fun isNwayPropagateEnabled(): Boolean =
        SyncEngineMode.nwayWritesEnabled(getSyncEngineMode())

    /** Legacy two-toggle setters, mapped onto [setSyncEngineMode] so the existing
     *  debug UI keeps working against the consolidated mode (and so toggling them
     *  can never produce the incoherent propagate-without-enabled state). */
    @Throws(Throwable::class)
    suspend fun setNwayEnabled(enabled: Boolean) {
        val cur = getSyncEngineMode()
        setSyncEngineMode(
            when {
                !enabled -> SyncEngineMode.LEGACY
                cur == SyncEngineMode.LEGACY -> SyncEngineMode.SHADOW
                else -> cur // already shadow or new
            }
        )
    }

    @Throws(Throwable::class)
    suspend fun setNwayPropagateEnabled(enabled: Boolean) {
        val cur = getSyncEngineMode()
        setSyncEngineMode(
            when {
                enabled -> SyncEngineMode.NEW
                cur == SyncEngineMode.NEW -> SyncEngineMode.SHADOW
                else -> cur
            }
        )
    }

    /** Legacy view — N-way writes enabled (new). Derived from [syncEngineModeFlow]. */
    val nwayPropagateFlow: Flow<Boolean> =
        syncEngineModeFlow.map { SyncEngineMode.nwayWritesEnabled(it) }

    override suspend fun setLastSyncAt(timestamp: Long) {
        ensureMigrated(); kv.setString(SYNC_LAST_COMPLETED_AT, timestamp.toString())
    }

    override suspend fun getSyncDataVersion(): Int {
        ensureMigrated()
        return kv.getStringOrNull(SYNC_DATA_VERSION)?.toIntOrNull() ?: 0
    }

    override suspend fun setSyncDataVersion(version: Int) {
        ensureMigrated(); kv.setString(SYNC_DATA_VERSION, version.toString())
    }

    /**
     * The set of sync provider IDs the user has enabled. Default is
     * `setOf("spotify")`. Stored as a comma-separated string for KvStore
     * portability.
     */
    override suspend fun getEnabledSyncProviders(): Set<String> {
        ensureMigrated()
        return parseEnabledSyncProviders(kv.getStringOrNull(ENABLED_SYNC_PROVIDERS))
    }

    fun getEnabledSyncProvidersFlow(): Flow<Set<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(ENABLED_SYNC_PROVIDERS).map(::parseEnabledSyncProviders)
    }

    override suspend fun setEnabledSyncProviders(providers: Set<String>) {
        ensureMigrated(); kv.setString(ENABLED_SYNC_PROVIDERS, providers.joinToString(","))
    }

    private fun parseEnabledSyncProviders(raw: String?): Set<String> =
        if (raw.isNullOrBlank()) setOf("spotify")
        else raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** All recognized collection axis identifiers. Default-everything
     *  return value when no per-provider opt-in has been set. */
    private val ALL_SYNC_COLLECTIONS = setOf("tracks", "albums", "artists", "playlists")

    override suspend fun getSyncCollectionsForProvider(providerId: String): Set<String> {
        ensureMigrated()
        return parseSyncCollections(kv.getStringOrNull(syncCollectionsKey(providerId)))
    }

    fun getSyncCollectionsForProviderFlow(providerId: String): Flow<Set<String>> =
        migratedFlow().flatMapConcat {
            kv.observeStringOrNull(syncCollectionsKey(providerId)).map(::parseSyncCollections)
        }

    @Throws(Throwable::class)
    suspend fun setSyncCollectionsForProvider(providerId: String, collections: Set<String>) {
        ensureMigrated()
        kv.setString(syncCollectionsKey(providerId), collections.joinToString(","))
    }

    private fun parseSyncCollections(raw: String?): Set<String> =
        if (raw == null) ALL_SYNC_COLLECTIONS
        else if (raw.isBlank()) emptySet()
        else raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    override suspend fun getPlaylistSelection(
        providerId: String,
    ): com.parachord.shared.sync.ProviderPlaylistSelection {
        ensureMigrated()
        val rawMode = kv.getStringOrNull(playlistModeKey(providerId))
        val mode = when (rawMode) {
            "ALL" -> com.parachord.shared.sync.PlaylistSyncMode.ALL
            "NONE" -> com.parachord.shared.sync.PlaylistSyncMode.NONE
            "SELECTED" -> com.parachord.shared.sync.PlaylistSyncMode.SELECTED
            // Unset → provider default (LB=NONE, others=ALL).
            else -> com.parachord.shared.sync.ProviderPlaylistSelection.defaultMode(providerId)
        }
        val ids = (kv.getStringOrNull(playlistIdsKey(providerId)) ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return com.parachord.shared.sync.ProviderPlaylistSelection(mode, ids)
    }

    override suspend fun setPlaylistSelection(
        providerId: String,
        selection: com.parachord.shared.sync.ProviderPlaylistSelection,
    ) {
        ensureMigrated()
        kv.setString(playlistModeKey(providerId), selection.mode.name)
        kv.setString(playlistIdsKey(providerId), selection.localPlaylistIds.joinToString(","))
    }

    override suspend fun getPullPlaylists(providerId: String): Set<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(pullPlaylistsKey(providerId))
        if (raw != null) return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        // Migration: Spotify's pull allowlist used to be the global
        // SYNC_SELECTED_PLAYLIST_IDS. Seed from it so existing installs keep
        // their selection. Other providers default to empty (= import all).
        if (providerId == "spotify") {
            return (kv.getStringOrNull(SYNC_SELECTED_PLAYLIST_IDS) ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
        return emptySet()
    }

    override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {
        ensureMigrated()
        val csv = externalIds.joinToString(",")
        kv.setString(pullPlaylistsKey(providerId), csv)
        // Keep the legacy global key in sync for Spotify so any code still
        // reading SyncSettings.selectedPlaylistIds stays consistent.
        if (providerId == "spotify") kv.setString(SYNC_SELECTED_PLAYLIST_IDS, csv)
    }

    override suspend fun getSuppressedPlaylists(): Map<String, Set<String>> =
        com.parachord.shared.sync.PlaylistSuppression.decode(
            kv.getStringOrNull(com.parachord.shared.sync.PlaylistSuppression.STORE_KEY),
        )

    override suspend fun setSuppressedPlaylists(suppressed: Map<String, Set<String>>) {
        kv.setString(
            com.parachord.shared.sync.PlaylistSuppression.STORE_KEY,
            com.parachord.shared.sync.PlaylistSuppression.encode(suppressed),
        )
    }

    override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? {
        ensureMigrated()
        val raw = kv.getStringOrNull(playlistChannelsKey(localPlaylistId)) ?: return null
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {
        ensureMigrated()
        if (channels == null) {
            kv.remove(playlistChannelsKey(localPlaylistId))
        } else {
            // Empty-but-present override = "syncs with nothing" (fully local) —
            // distinct from null (= no override). Store a sentinel so an empty
            // set round-trips as empty, not as absent.
            kv.setString(playlistChannelsKey(localPlaylistId), if (channels.isEmpty()) " " else channels.joinToString(","))
        }
    }

    override suspend fun getPlaylistMirrorOnly(localPlaylistId: String): Boolean {
        ensureMigrated()
        return kv.getStringOrNull(playlistMirrorOnlyKey(localPlaylistId)) == "true"
    }

    override suspend fun setPlaylistMirrorOnly(localPlaylistId: String, mirrorOnly: Boolean) {
        ensureMigrated()
        if (mirrorOnly) kv.setString(playlistMirrorOnlyKey(localPlaylistId), "true")
        else kv.remove(playlistMirrorOnlyKey(localPlaylistId))
    }

    override suspend fun clearSyncSettings() {
        ensureMigrated()
        kv.remove(SYNC_ENABLED)
        kv.remove(SYNC_PROVIDER)
        kv.remove(SYNC_TRACKS)
        kv.remove(SYNC_ALBUMS)
        kv.remove(SYNC_ARTISTS)
        kv.remove(SYNC_PLAYLISTS)
        kv.remove(SYNC_SELECTED_PLAYLIST_IDS)
        kv.remove(SYNC_LAST_COMPLETED_AT)
        kv.remove(SYNC_PUSH_LOCAL_PLAYLISTS)
    }

    // ── Recommendations off-list ─────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getRecommendationsOffResolvers(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(RECOMMENDATIONS_OFF_RESOLVERS)
    }

    @Throws(Throwable::class)
    suspend fun setRecommendationsOffResolvers(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(RECOMMENDATIONS_OFF_RESOLVERS, ids)
    }

    fun getRecommendationsOffResolversFlow(): Flow<Set<String>> = csvSetFlow(RECOMMENDATIONS_OFF_RESOLVERS)

    // ── Library off-list (#872) ──────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getLibraryOffResolvers(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(LIBRARY_OFF_RESOLVERS)
    }

    @Throws(Throwable::class)
    suspend fun setLibraryOffResolvers(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(LIBRARY_OFF_RESOLVERS, ids)
    }

    fun getLibraryOffResolversFlow(): Flow<Set<String>> = csvSetFlow(LIBRARY_OFF_RESOLVERS)

    // ── Offline downloads off-list ───────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getOfflineOffResolvers(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(OFFLINE_OFF_RESOLVERS)
    }

    @Throws(Throwable::class)
    suspend fun setOfflineOffResolvers(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(OFFLINE_OFF_RESOLVERS, ids)
    }

    fun getOfflineOffResolversFlow(): Flow<Set<String>> = csvSetFlow(OFFLINE_OFF_RESOLVERS)

    // ── Plug-in switches (#707, desktop parachord#1505) ──────────────
    //
    // Each list holds a plug-in's id only while that switch is off, so an
    // empty list (the default) means every switch is on, as on desktop.

    /** "Play from X" off: still searched, still supplies covers and links, never plays. */
    @Throws(Throwable::class)
    suspend fun getPlaybackOffResolvers(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(PLAYBACK_OFF_RESOLVERS)
    }

    @Throws(Throwable::class)
    suspend fun setPlaybackOffResolvers(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(PLAYBACK_OFF_RESOLVERS, ids)
    }

    fun getPlaybackOffResolversFlow(): Flow<Set<String>> = csvSetFlow(PLAYBACK_OFF_RESOLVERS)

    /**
     * A resolver's last plan state (`'1'` blocked, `'owned'` purchases only,
     * `'0'` playable; null never seen), under desktop's key
     * ([com.parachord.shared.plugin.limitStorageKey]). Read and written by
     * [com.parachord.shared.plugin.PluginStatusStore] through
     * [com.parachord.shared.plugin.limitTransition].
     */
    @Throws(Throwable::class)
    suspend fun getPlaybackLimitState(resolverId: String): String? {
        ensureMigrated(); return kv.getStringOrNull(com.parachord.shared.plugin.limitStorageKey(resolverId))
    }

    @Throws(Throwable::class)
    suspend fun setPlaybackLimitState(resolverId: String, state: String) {
        ensureMigrated(); kv.setString(com.parachord.shared.plugin.limitStorageKey(resolverId), state)
    }

    /** "Use metadata from X" off: skipped for covers and artist photos; track search still asks it. */
    @Throws(Throwable::class)
    suspend fun getMetadataOffResolvers(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(METADATA_OFF_RESOLVERS)
    }

    @Throws(Throwable::class)
    suspend fun setMetadataOffResolvers(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(METADATA_OFF_RESOLVERS, ids)
    }

    fun getMetadataOffResolversFlow(): Flow<Set<String>> = csvSetFlow(METADATA_OFF_RESOLVERS)

    /** Turns one of the three switches for [id]: [on] removes it from the list at [key]. */
    @Throws(Throwable::class)
    suspend fun setPluginSwitchOn(key: String, id: String, on: Boolean) {
        ensureMigrated()
        val current = kv.getStringSetCsv(key)
        val next = if (on) current - id else current + id
        if (next != current) kv.setStringSetCsv(key, next)
    }

    /** The whole ranking, disabled plug-ins included ([com.parachord.shared.resolver.ResolverOrderMemory]); empty when never saved. */
    @Throws(Throwable::class)
    suspend fun getResolverOrderMemory(): List<String> {
        ensureMigrated()
        return kv.getStringOrNull(RESOLVER_ORDER_MEMORY)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
    }

    @Throws(Throwable::class)
    suspend fun setResolverOrderMemory(memory: List<String>) {
        ensureMigrated(); kv.setString(RESOLVER_ORDER_MEMORY, memory.joinToString(","))
    }

    private fun csvSetFlow(key: String): Flow<Set<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(key).map { raw ->
            raw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        }
    }

    // ── Deleted Friends (prevent re-sync) ────────────────────────────

    @Throws(Throwable::class)
    suspend fun getDeletedFriendKeys(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(DELETED_FRIEND_KEYS)
    }

    @Throws(Throwable::class)
    suspend fun addDeletedFriendKey(key: String) {
        ensureMigrated()
        val current = kv.getStringSetCsv(DELETED_FRIEND_KEYS).toMutableSet()
        current.add(key)
        kv.setStringSetCsv(DELETED_FRIEND_KEYS, current)
    }

    @Throws(Throwable::class)
    suspend fun removeDeletedFriendKey(key: String) {
        ensureMigrated()
        val current = kv.getStringSetCsv(DELETED_FRIEND_KEYS).toMutableSet()
        current.remove(key)
        kv.setStringSetCsv(DELETED_FRIEND_KEYS, current)
    }

    // ── Concert Location ─────────────────────────────────────────────

    data class ConcertLocation(
        val latitude: Double?,
        val longitude: Double?,
        val city: String?,
        val radiusMiles: Int,
    )

    @Throws(Throwable::class)
    suspend fun getConcertLocation(): ConcertLocation {
        ensureMigrated()
        return ConcertLocation(
            latitude = kv.getStringOrNull(CONCERT_LATITUDE)?.toDoubleOrNull(),
            longitude = kv.getStringOrNull(CONCERT_LONGITUDE)?.toDoubleOrNull(),
            city = kv.getStringOrNull(CONCERT_CITY),
            radiusMiles = kv.getStringOrNull(CONCERT_RADIUS)?.toIntOrNull() ?: 50,
        )
    }

    fun getConcertLocationFlow(): Flow<ConcertLocation> = migratedFlow().flatMapConcat {
        combine(
            kv.observeStringOrNull(CONCERT_LATITUDE),
            kv.observeStringOrNull(CONCERT_LONGITUDE),
            kv.observeStringOrNull(CONCERT_CITY),
            kv.observeStringOrNull(CONCERT_RADIUS),
        ) { lat, lon, city, radius ->
            ConcertLocation(
                latitude = lat?.toDoubleOrNull(),
                longitude = lon?.toDoubleOrNull(),
                city = city,
                radiusMiles = radius?.toIntOrNull() ?: 50,
            )
        }
    }

    @Throws(Throwable::class)
    suspend fun setConcertLocation(lat: Double, lon: Double, city: String, radiusMiles: Int = 50) {
        ensureMigrated()
        kv.setString(CONCERT_LATITUDE, lat.toString())
        kv.setString(CONCERT_LONGITUDE, lon.toString())
        kv.setString(CONCERT_CITY, city)
        kv.setString(CONCERT_RADIUS, radiusMiles.toString())
    }

    @Throws(Throwable::class)
    suspend fun setConcertRadius(radiusMiles: Int) {
        ensureMigrated(); kv.setString(CONCERT_RADIUS, radiusMiles.toString())
    }

    // ── Concert API Keys (BYO) ───────────────────────────────────────

    fun getTicketmasterApiKeyFlow(): Flow<String?> = secureStore.observe("ticketmaster_api_key")
    @Throws(Throwable::class)
    suspend fun getTicketmasterApiKey(): String? = secureStore.get("ticketmaster_api_key")
    @Throws(Throwable::class)
    suspend fun setTicketmasterApiKey(key: String) { secureStore.set("ticketmaster_api_key", key) }
    @Throws(Throwable::class)
    suspend fun clearTicketmasterApiKey() { secureStore.remove("ticketmaster_api_key") }

    fun getSeatGeekClientIdFlow(): Flow<String?> = secureStore.observe("seatgeek_client_id")
    @Throws(Throwable::class)
    suspend fun getSeatGeekClientId(): String? = secureStore.get("seatgeek_client_id")
    @Throws(Throwable::class)
    suspend fun setSeatGeekClientId(id: String) { secureStore.set("seatgeek_client_id", id) }
    @Throws(Throwable::class)
    suspend fun clearSeatGeekClientId() { secureStore.remove("seatgeek_client_id") }

    private fun defaultVolumeOffsets(): Map<String, Int> = mapOf(
        "spotify" to 0,
        "applemusic" to 0,
        "localfiles" to 0,
        "soundcloud" to 0,
        "subsonic" to 0,
        "bandcamp" to -3,
        "youtube" to -6,
    )

    // ── Plugin Sync ──────────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getLastPluginSyncTimestamp(): Long {
        ensureMigrated(); return kv.getLong(LAST_PLUGIN_SYNC, default = 0L)
    }

    @Throws(Throwable::class)
    suspend fun setLastPluginSyncTimestamp(timestamp: Long) {
        ensureMigrated(); kv.setLong(LAST_PLUGIN_SYNC, timestamp)
    }

    // ── Disabled Plugins ─────────────────────────────────────────────

    @Throws(Throwable::class)
    suspend fun getDisabledPlugins(): Set<String> {
        ensureMigrated()
        val raw = kv.getStringOrNull(DISABLED_PLUGINS) ?: return emptySet()
        return raw.split(",").filter { it.isNotBlank() }.toSet()
    }

    fun getDisabledPluginsFlow(): Flow<Set<String>> = migratedFlow().flatMapConcat {
        kv.observeStringOrNull(DISABLED_PLUGINS).map { raw ->
            raw?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
        }
    }

    @Throws(Throwable::class)
    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        ensureMigrated()
        val current = getDisabledPlugins().toMutableSet()
        if (enabled) current.remove(pluginId) else current.add(pluginId)
        kv.setString(DISABLED_PLUGINS, current.joinToString(","))
    }

    // ── Loved-tracks push (issue #125) ────────────────────────────────

    /**
     * Return the per-service love-push enabled map. Unrecognized keys are
     * preserved (forward-compat) but only `lastfm` / `listenbrainz` are
     * meaningful today. Default for any unset service = `false` (defaults
     * OFF per desktop's design doc).
     */
    @Throws(Throwable::class)
    suspend fun getLovePushEnabled(): Map<String, Boolean> {
        ensureMigrated()
        val raw = kv.getStringOrNull(LOVE_PUSH_ENABLED) ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        return raw.split(",").mapNotNull { entry ->
            val parts = entry.split(":")
            if (parts.size != 2) return@mapNotNull null
            val service = parts[0].trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val flag = parts[1].trim().toBooleanStrictOrNull() ?: return@mapNotNull null
            service to flag
        }.toMap()
    }

    /** Flow variant for reactive Settings UI. */
    fun getLovePushEnabledFlow(): Flow<Map<String, Boolean>> = migratedFlow().flatMapConcat {
        kv.observeString(LOVE_PUSH_ENABLED, default = "").map { raw ->
            if (raw.isBlank()) emptyMap()
            else raw.split(",").mapNotNull { entry ->
                val parts = entry.split(":")
                if (parts.size != 2) return@mapNotNull null
                val service = parts[0].trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val flag = parts[1].trim().toBooleanStrictOrNull() ?: return@mapNotNull null
                service to flag
            }.toMap()
        }
    }

    /** Set the toggle for a single service; preserves other services' state. */
    @Throws(Throwable::class)
    suspend fun setLovePushEnabled(service: String, enabled: Boolean) {
        ensureMigrated()
        val current = getLovePushEnabled().toMutableMap()
        current[service] = enabled
        kv.setString(
            LOVE_PUSH_ENABLED,
            current.entries.joinToString(",") { (s, b) -> "$s:$b" },
        )
    }

    /**
     * Idempotency cache: `trackId -> {service: epochMs}` of completed pushes.
     * JSON-encoded so per-service timestamps round-trip cleanly.
     *
     * Format:
     * ```json
     * { "<trackId>": { "lastfm": 1234567890123, "listenbrainz": 1234567891000 } }
     * ```
     *
     * Returns an empty map on no entry / parse failure (corrupted prefs
     * shouldn't block the love-push flow). Reads are infrequent — the
     * service caches in-memory after the first read.
     */
    @Throws(Throwable::class)
    suspend fun getLovePushedKeys(): Map<String, Map<String, com.parachord.shared.loves.LoveMark>> {
        ensureMigrated()
        return parseLoveMarks(kv.getStringOrNull(LOVE_PUSHED_KEYS))
    }

    /** The push marks as they change (the Settings rows' unsent count). */
    fun getLovePushedKeysFlow(): Flow<Map<String, Map<String, com.parachord.shared.loves.LoveMark>>> =
        migratedFlow().flatMapConcat { kv.observeString(LOVE_PUSHED_KEYS, default = "").map { parseLoveMarks(it) } }

    private fun parseLoveMarks(raw: String?): Map<String, Map<String, com.parachord.shared.loves.LoveMark>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val element = kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject
            element.mapNotNull { (trackId, inner) ->
                val marks = (inner as? kotlinx.serialization.json.JsonObject)?.mapNotNull { (service, value) ->
                    com.parachord.shared.loves.loveMarkOf(value)?.let { service to it }
                }?.toMap().orEmpty()
                if (marks.isEmpty()) null else trackId to marks
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Persist the idempotency map. A mark is a timestamp, or `{ at, mbid }` when the
     * push stored a recording MBID (desktop's shape, #861).
     */
    @Throws(Throwable::class)
    suspend fun setLovePushedKeys(map: Map<String, Map<String, com.parachord.shared.loves.LoveMark>>) {
        ensureMigrated()
        val obj = kotlinx.serialization.json.buildJsonObject {
            for ((trackId, services) in map) {
                putJsonObject(trackId) {
                    for ((service, mark) in services) {
                        put(service, com.parachord.shared.loves.loveMarkJson(mark))
                    }
                }
            }
        }
        kv.setString(LOVE_PUSHED_KEYS, obj.toString())
    }

    /**
     * The loved-tracks import's cursor per service (#861, desktop's `love_import_cursor`):
     * the newest loved-at time (seconds) a complete import has read.
     */
    @Throws(Throwable::class)
    suspend fun getLoveImportCursors(): Map<String, Long> {
        ensureMigrated()
        val raw = kv.getStringOrNull(LOVE_IMPORT_CURSOR) ?: return emptyMap()
        return try {
            kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject.mapNotNull { (k, v) ->
                (v as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()?.let { k to it }
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun getLoveImportCursorsFlow(): Flow<Map<String, Long>> = migratedFlow().flatMapConcat {
        kv.observeString(LOVE_IMPORT_CURSOR, default = "").map { raw ->
            try {
                if (raw.isBlank()) emptyMap()
                else kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject.mapNotNull { (k, v) ->
                    (v as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()?.let { k to it }
                }.toMap()
            } catch (_: Exception) {
                emptyMap()
            }
        }
    }

    @Throws(Throwable::class)
    suspend fun setLoveImportCursor(service: String, cursor: Long) {
        val next = getLoveImportCursors() + (service to cursor)
        kv.setString(LOVE_IMPORT_CURSOR, kotlinx.serialization.json.buildJsonObject {
            for ((k, v) in next) put(k, v)
        }.toString())
    }

    /** The saved getting-started state, or null when none is saved or it can't be read. */
    @Throws(Throwable::class)
    suspend fun getHomeGettingStarted(): com.parachord.shared.home.GettingStartedState? {
        ensureMigrated()
        val raw = kv.getStringOrNull(HOME_GETTING_STARTED)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                .decodeFromString(com.parachord.shared.home.GettingStartedState.serializer(), raw)
        } catch (_: Exception) {
            null
        }
    }

    @Throws(Throwable::class)
    suspend fun setHomeGettingStarted(state: com.parachord.shared.home.GettingStartedState) {
        ensureMigrated()
        kv.setString(
            HOME_GETTING_STARTED,
            kotlinx.serialization.json.Json { encodeDefaults = true }
                .encodeToString(com.parachord.shared.home.GettingStartedState.serializer(), state),
        )
    }

    @Throws(Throwable::class)
    suspend fun getHomeSetupDismissed(): Set<String> {
        ensureMigrated(); return kv.getStringSetCsv(HOME_SETUP_DISMISSED)
    }

    @Throws(Throwable::class)
    suspend fun setHomeSetupDismissed(ids: Set<String>) {
        ensureMigrated(); kv.setStringSetCsv(HOME_SETUP_DISMISSED, ids)
    }

    /**
     * When a kept-updated service-link playlist was last looked up again,
     * successful or not (PlaylistLinkUpdater), so it's asked at most once an
     * hour. Null before the first check.
     */
    fun getPlaylistLinkCheckedAt(playlistId: String): Long? =
        kv.getLong("playlist_link_checked_$playlistId", 0L).takeIf { it > 0L }

    suspend fun setPlaylistLinkCheckedAt(playlistId: String, at: Long) {
        kv.setLong("playlist_link_checked_$playlistId", at)
    }
}

/**
 * File-scoped typealias for source compatibility with code that writes
 * `SyncSettings(...)` after importing it from the settings package.
 * The canonical type lives at [com.parachord.shared.sync.SyncSettings].
 */
typealias SyncSettings = com.parachord.shared.sync.SyncSettings
