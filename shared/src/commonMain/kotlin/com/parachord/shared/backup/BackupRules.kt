package com.parachord.shared.backup

import com.parachord.shared.settings.SettingsStore

/**
 * What a backup carries and what a restore must leave alone. The rules are
 * here rather than in either app, so a backup written on a phone restores the
 * same way everywhere.
 */
object BackupRules {

    /**
     * Settings keys a restore leaves exactly as this device has them.
     *
     * These are facts about *this* installation, not the person's data:
     * one-time repair markers (dropping them would re-run a repair over
     * restored rows), the queue-restore marker, the sync engine's mode
     * (a restore must never switch it, desktop's rule), the device's own
     * Spotify Connect id, and the persisted rate-limit cooldown (restoring
     * another device's cooldown would silence Spotify here for hours).
     */
    val keptKeys: Set<String> = setOf(
        SettingsStore.MIGRATION_DONE_V1,
        SettingsStore.TRACK_DEDUP_V1_DONE,
        SettingsStore.EARLIER_SAVES_MARKED,
        SettingsStore.WRONG_SONG_PURGE_DONE,
        SettingsStore.TRACK_SOURCES_STORED_ID_PURGE_DONE,
        SettingsStore.SYNC_DATA_VERSION,
        SettingsStore.SYNC_ENGINE_MODE,
        SettingsStore.NWAY_ENABLED,
        SettingsStore.NWAY_PROPAGATE,
        SettingsStore.PREFERRED_SPOTIFY_DEVICE_ID,
        SettingsStore.STORAGE_LOCATION,
        "local_album_rows_dropped_713",
        "local_tags_rescan_713",
        "keychain_accessibility_v2",
    )

    /** Same idea for families of keys (`migration_am_library_ids_v1`, …). */
    val keptPrefixes: List<String> = listOf(
        "migration_",
        "spotify_rate_limit_",
        // iOS: "this plug-in's configured-and-listed seeding already ran". An
        // Android backup has no such keys, so without this a restore would
        // re-seed and silently re-enable a plug-in the person had turned off.
        "plugin_active_seeded_",
    )

    /**
     * Settings a backup never carries. The queue is device state pointing at
     * files and streams this device may not have; restoring it would put a
     * track on screen that can't play.
     */
    val notBackedUpKeys: Set<String> = setOf(
        SettingsStore.PERSISTED_QUEUE_STATE,
        SettingsStore.PERSISTED_QUEUE_POSITION,
        // What was started on this device, pointing at queues it may not have.
        SettingsStore.RECENT_PLAY_CONTEXTS,
    )

    /** True when a restore must leave [key] as this device has it. */
    fun keepAsIs(key: String): Boolean =
        key in keptKeys || keptPrefixes.any { key.startsWith(it) }

    /** True when a backup should carry [key] at all. */
    fun isBackedUp(key: String): Boolean = !keepAsIs(key) && key !in notBackedUpKeys

    /** One database table and the words a count of it is shown with. */
    data class SummaryTable(val table: String, val singular: String, val plural: String)

    /**
     * Database tables in the summary's order, with the word each is shown as.
     * A table not named here is still backed up and restored — only its row in
     * the confirm dialog's summary is skipped.
     */
    val summaryTables: List<SummaryTable> = listOf(
        SummaryTable("tracks", "song", "songs"),
        SummaryTable("albums", "album", "albums"),
        SummaryTable("artists", "artist", "artists"),
        SummaryTable("playlists", "playlist", "playlists"),
        SummaryTable("friends", "friend", "friends"),
        SummaryTable("chat_messages", "AI chat", "AI chats"),
        SummaryTable("search_history", "search", "searches"),
    )

    /** How progress names a table ("songs", "AI chats"); the table's own name when unnamed. */
    fun tableLabel(table: String): String =
        summaryTables.firstOrNull { it.table == table }?.plural ?: table

    // ── Derived caches ──────────────────────────────────────────────

    /**
     * Cache files both apps write, all derived from the data a restore
     * replaces: resolver results, cover and photo lookups, chart and
     * recommendation answers, a server's library, top lists. A restore drops
     * them so nothing resolved from the replaced library survives into the
     * restored one. Neither app's *data* files are here — the tombstones
     * (`track_tombstones.json`, `album_tombstones.json`,
     * `artist_tombstones.json`) and the playlist mosaics are restored or
     * rebuilt on their own.
     */
    val derivedCacheFiles: List<String> = listOf(
        "resolver-cache.json", // iOS, before its versioned name
        "ai_suggestions_cache.json",
        "album_tracks_cache.json",
        "artist_albums_cache.json",
        "artist_images_cache.json",
        "charts_cache.json",
        "concerts_cache.json",
        "critical_darlings_cache.json",
        "fresh_drops_artist_ids.json",
        "fresh_drops_cache.json",
        "fresh_drops_rotation.json",
        "history_mixes_cache.json",
        "history_top_albums.json",
        "history_top_artists.json",
        "history_top_tracks.json",
        "mbid_mapper_cache.json",
        "recommendations_cache.json",
        "release_dates_cache.json",
        "similar_users_cache.json",
        "track_sources_cache.json",
    )

    /** Files with a per-thing name: `plugin_library_<plug-in>.json`, `resolver-cache-v3.json`. */
    val derivedCacheFilePrefixes: List<String> = listOf(
        "plugin_library_",
        "resolver-cache-",
    )

    fun isDerivedCacheFile(name: String): Boolean =
        name in derivedCacheFiles || derivedCacheFilePrefixes.any { name.startsWith(it) }
}
