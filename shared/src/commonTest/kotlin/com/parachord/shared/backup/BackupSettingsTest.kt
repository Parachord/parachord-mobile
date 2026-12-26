package com.parachord.shared.backup

import com.parachord.shared.store.KvValue
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings, pages and the kept/excluded rules — the parts a round trip could quietly mangle. */
class BackupSettingsTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val sample = mapOf(
        "theme_mode" to KvValue.Text("dark"),
        "playback_abr" to KvValue.Flag(true),
        "sort_albums" to KvValue.IntValue(2),
        "spotify_authorized_at" to KvValue.LongValue(1_763_000_000_000L),
        "resolver_volume_offsets" to KvValue.Text("{}"),
        "playback_quality_ratio" to KvValue.FloatValue(1.5f),
        "playback_quality_scale" to KvValue.DoubleValue(0.1),
        "some_set" to KvValue.Texts(listOf("spotify", "applemusic")),
        "artist_with_quotes" to KvValue.Text("Simon \"&\" Garfunkel"),
        "empty" to KvValue.Text(""),
    )

    @Test
    fun settingsRoundTripKeepsEveryType() {
        val decoded = KvSnapshotJson.decode(KvSnapshotJson.encode(sample, json), json)
        assertEquals(sample, decoded)
    }

    @Test
    fun settingsSurviveUtf8AndNewlines() {
        val values = mapOf(
            "greeting" to KvValue.Text("Кино — Группа крови\nsecond line"),
            "emoji" to KvValue.Text("🎵"),
        )
        assertEquals(values, KvSnapshotJson.decode(KvSnapshotJson.encode(values, json), json))
    }

    @Test
    fun pageRoundTripKeepsNumbersExactAndNullsNull() {
        val page = DbPage(
            table = "tracks",
            columns = listOf("id", "title", "duration", "addedAt", "album"),
            rows = listOf(
                listOf("t1", "Song", 245_000L, 1_763_000_000_123L, null),
                listOf("t2", "Other", null, 0L, "Album"),
            ),
        )
        val decoded = DbPageJson.decode("tracks", DbPageJson.encode(page, json), json)
        assertEquals(page.columns, decoded.columns)
        assertEquals(page.rows, decoded.rows)
        // The big timestamp stays a Long, not a Double that lost precision.
        assertTrue(decoded.rows[0][3] is Long)
    }

    @Test
    fun aPageFillsOnlyTheColumnsBothSidesKnow() {
        val page = DbPage(
            table = "tracks",
            columns = listOf("id", "title", "goneColumn"),
            rows = listOf(listOf("t1", "Song", "x")),
        )
        // This version has one extra column (its default applies) and one
        // fewer than the page (that value is dropped).
        val target = listOf(
            DbColumn("id", "TEXT"),
            DbColumn("title", "TEXT"),
            DbColumn("addedAt", "INTEGER"),
        )
        val binding = BackupDatabase.columnBinding(target, page)
        assertEquals(listOf("id" to 0, "title" to 1), binding.map { it.first.name to it.second })
    }

    @Test
    fun columnTypesComeFromTheSchema() {
        assertTrue(DbColumn("duration", "INTEGER").isWhole)
        assertTrue(DbColumn("inCollection", "INTEGER NOT NULL DEFAULT 1").isWhole)
        assertTrue(DbColumn("ratio", "REAL").isDecimal)
        assertEquals(false, DbColumn("title", "TEXT").isWhole)
        assertEquals(false, DbColumn("title", "TEXT").isDecimal)
    }

    // ── Rules ───────────────────────────────────────────────────────

    @Test
    fun oneTimeRepairsAreNeverRestored() {
        // Restoring an older marker would re-run a repair over restored rows.
        assertTrue(BackupRules.keepAsIs("_migration_v1"))
        assertTrue(BackupRules.keepAsIs("migration_am_library_ids_v1"))
        assertTrue(BackupRules.keepAsIs("migration_duration_ms_v1"))
        assertTrue(BackupRules.keepAsIs("local_album_rows_dropped_713"))
        assertTrue(BackupRules.keepAsIs("local_tags_rescan_713"))
        assertTrue(BackupRules.keepAsIs("track_sources_stored_id_purge_566"))
        assertTrue(BackupRules.keepAsIs("sync_data_version"))
    }

    @Test
    fun aRestoreNeverSwitchesTheSyncEngineOrReusesADeviceIdOrCooldown() {
        assertTrue(BackupRules.keepAsIs("sync_engine_mode"))
        assertTrue(BackupRules.keepAsIs("nway_enabled"))
        assertTrue(BackupRules.keepAsIs("nway_propagate"))
        assertTrue(BackupRules.keepAsIs("preferred_spotify_device_id"))
        // Another device's cooldown would silence Spotify here for hours.
        assertTrue(BackupRules.keepAsIs("spotify_rate_limit_cooldown_ms"))
        assertTrue(BackupRules.keepAsIs("spotify_rate_limit_strikes"))
        // Hardware-specific storage volume choice must never transfer across devices.
        assertTrue(BackupRules.keepAsIs(com.parachord.shared.settings.SettingsStore.STORAGE_LOCATION))
        assertEquals(false, BackupRules.isBackedUp(com.parachord.shared.settings.SettingsStore.STORAGE_LOCATION))
    }

    @Test
    fun ordinarySettingsAndQueueStateAreBackedUpButTheQueueIsNot() {
        assertTrue(BackupRules.isBackedUp("theme_mode"))
        assertTrue(BackupRules.isBackedUp("resolver_order"))
        assertTrue(BackupRules.isBackedUp("scrobbler_love_push_enabled"))
        assertTrue(BackupRules.isBackedUp("sync_playlist_channels_spotify-123"))
        assertEquals(false, BackupRules.isBackedUp("persisted_queue_state"))
        assertEquals(false, BackupRules.isBackedUp(com.parachord.shared.settings.SettingsStore.RECENT_PLAY_CONTEXTS))
        assertEquals(false, BackupRules.isBackedUp("persisted_queue_position"))
        assertEquals(false, BackupRules.isBackedUp("sync_engine_mode"))
    }

    @Test
    fun theSummaryReadsOneSongNotOneSongs() {
        val one = BackupContents(BackupManifest(tableRows = mapOf("tracks" to 1L, "playlists" to 2L)))
        assertEquals("1 song, 2 playlists", BackupCopy.summary(one))
        val many = BackupContents(
            BackupManifest(tableRows = mapOf("tracks" to 1204L, "chat_messages" to 1L, "search_history" to 3L)),
        )
        assertEquals("1,204 songs, 1 AI chat, 3 searches", BackupCopy.summary(many))
        assertEquals("no songs or playlists", BackupCopy.summary(BackupContents(BackupManifest())))
    }

    @Test
    fun oneDeviceFactAndOneSeedFlagAreNeverRestored() {
        // iOS's "this plug-in's configured seeding already ran": losing it
        // re-enables a plug-in the person had turned off.
        assertTrue(BackupRules.keepAsIs("plugin_active_seeded_subsonic"))
        assertTrue(BackupRules.keepAsIs("keychain_accessibility_v2"))
        assertTrue(BackupRules.keptKeys.contains("keychain_accessibility_v2"))
    }

    @Test
    fun theFileNameIsTheSameShapeOnBothPlatforms() {
        // 2026-01-15 14:30 UTC in a local timezone is still that minute.
        val name = BackupCopy.suggestedFileName(nowMillis = 1_768_484_000_000L)
        // The local date and time, to the minute, then the extension.
        assertTrue(
            Regex("""^parachord-backup-\d{4}-\d{2}-\d{2}-\d{4}\.pcbackup$""").matches(name),
            name,
        )
    }

    @Test
    fun aPassphraseHasOneMinimum() {
        assertFalse(BackupCopy.canUsePassphrase("short"))
        assertTrue(BackupCopy.canUsePassphrase("long enough"))
    }

    @Test
    fun failuresAreNamedByIdentityNotByTheirMessage() {
        assertEquals(BackupCopy.WRONG_PASSPHRASE, BackupCopy.messageFor(BackupPassphraseException()))
        assertEquals(
            BackupCopy.NOT_A_BACKUP,
            BackupCopy.messageFor(BackupFileException(BackupFileException.Reason.NOT_A_BACKUP)),
        )
        assertEquals(
            BackupCopy.NEWER_FORMAT,
            BackupCopy.messageFor(BackupFileException(BackupFileException.Reason.NEWER_FORMAT)),
        )
        assertEquals(
            BackupCopy.NEWER_SCHEMA,
            BackupCopy.messageFor(BackupFileException(BackupFileException.Reason.NEWER_SCHEMA)),
        )
        assertEquals(
            BackupCopy.UNREADABLE,
            BackupCopy.messageFor(BackupFileException(BackupFileException.Reason.TRUNCATED)),
        )
        // Anything else (a disk error, a platform exception) reads as unreadable.
        assertEquals(BackupCopy.UNREADABLE, BackupCopy.messageFor(IllegalStateException("disk full")))
    }

    @Test
    fun summaryNamesEachTableInWords() {
        assertEquals("songs", BackupRules.tableLabel("tracks"))
        assertEquals("playlists", BackupRules.tableLabel("playlists"))
        // A table the summary doesn't name still falls back to its own name.
        assertEquals("sync_playlist_link", BackupRules.tableLabel("sync_playlist_link"))
    }
}
