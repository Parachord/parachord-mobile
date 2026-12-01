package com.parachord.android.backup

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.backup.BackupCopy
import com.parachord.shared.backup.BackupFileException
import com.parachord.shared.backup.BackupPassphraseException
import com.parachord.shared.backup.BackupPluginFiles
import com.parachord.shared.backup.BackupRestoreResult
import com.parachord.shared.backup.BackupService
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.store.KvSnapshotter
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.KvValue
import com.parachord.shared.store.SecureTokenStore
import com.parachord.shared.sync.KvTombstoneStore
import com.parachord.shared.sync.Tombstone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A whole backup and restore, over a real (in-memory) database: the same code
 * the phone runs, with the passphrase, the encryption and the SQL all in the
 * loop. The destructive direction is the one that matters — a restore must
 * replace everything, leave nothing of the old data, and must not touch the
 * settings it's told to keep.
 */
class BackupServiceTest {

    // ── Fakes ───────────────────────────────────────────────────────

    /** A KvStore over a plain map, with the typed snapshot a real one has. */
    private class TestKv(private val failWrites: Boolean = false) {
        val values = mutableMapOf<String, KvValue>()
        private val snapshotter = object : KvSnapshotter {
            override fun snapshot(): Map<String, KvValue> = values.toMap()
            override fun get(key: String): KvValue? = values[key]
            override fun put(key: String, value: KvValue) {
                if (failWrites) throw IllegalStateException("settings store refused the write")
                values[key] = value
            }
            override fun remove(key: String) { values.remove(key) }
        }
        val store: KvStore = KvStore(
            com.russhwolf.settings.MapSettings(),
            snapshotter,
        )
    }

    private class TestSecrets : SecureTokenStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String): String? = values[key]
        override fun set(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun keys(): Set<String> = values.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(values[key])
    }

    private class TestPlugins : BackupPluginFiles {
        val files = mutableMapOf<String, String>()
        override fun list(): List<String> = files.keys.toList()
        override fun read(name: String): String = files.getValue(name)
        override fun write(name: String, content: String) { files[name] = content }
        override fun delete(name: String) { files.remove(name) }
    }

    private class Rig(val failingSettings: Boolean = false) {
        val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db: ParachordDb = ParachordDb(driver)
        val kv = TestKv(failingSettings)
        val secrets = TestSecrets()
        val plugins = TestPlugins()
        val tombstones = mutableMapOf<String, String>()
        val tombstoneStore = KvTombstoneStore(
            loadBlob = { tombstones["blob"] },
            saveBlob = { tombstones["blob"] = it },
        )
        var cachesCleared = 0
        val service = BackupService(
            driver = driver,
            kv = kv.store,
            secrets = secrets,
            plugins = plugins,
            tombstones = tombstoneStore,
            appVersion = "0.9.14",
            platform = "android",
            clearDerivedCaches = { cachesCleared++ },
        )

        fun track(id: String, title: String, inCollection: Boolean = true, duration: Long? = 245_000L) {
            driver.execute(
                null,
                "INSERT INTO tracks (id, title, artist, album, duration, addedAt, inCollection) " +
                    "VALUES ('$id', '$title', 'Artist', 'Album', ${duration ?: "NULL"}, 1700000000000, ${if (inCollection) 1 else 0})",
                0,
            )
        }

        fun playlist(id: String, name: String) {
            driver.execute(
                null,
                "INSERT INTO playlists (id, name, trackCount, createdAt, lastModified) " +
                    "VALUES ('$id', '$name', 0, 1700000000000, 1700000000000)",
                0,
            )
        }

        fun trackRow(table: String, id: String, column: String = "title"): String? = driver.executeQuery(
            null,
            "SELECT $column FROM $table WHERE id = '$id'",
            { cursor ->
                val found = if (cursor.next().value) cursor.getString(0) else null
                app.cash.sqldelight.db.QueryResult.Value(found)
            },
            0,
        ).value

        fun count(table: String): Long = driver.executeQuery(
            null,
            "SELECT COUNT(*) FROM $table",
            { cursor ->
                cursor.next()
                app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0) ?: 0L)
            },
            0,
        ).value
    }

    // ── Tests ───────────────────────────────────────────────────────

    @Test
    fun aBackupRestoresEverythingAndLeavesNothingOfTheOldData() = runBlocking {
        val source = Rig()
        source.track("t1", "Song One")
        source.track("t2", "Local File", inCollection = false, duration = null)
        source.playlist("local-1", "Road Trip")
        source.kv.values["theme_mode"] = KvValue.Text("dark")
        source.kv.values["scrobbling_enabled"] = KvValue.Flag(true)
        source.kv.values["spotify_authorized_at"] = KvValue.LongValue(1_763_000_000_000L)
        source.kv.values["persisted_queue_state"] = KvValue.Text("{\"queue\":[]}")
        source.secrets.values["spotify_refresh_token"] = "refresh-abc"
        source.plugins.files["subsonic.axe"] = "// subsonic 0.3.3"
        source.tombstoneStore.write(
            mapOf("spotify" to mapOf("sp-1" to Tombstone(1_700_000_000_000L))),
        )

        val bytes = source.service.export("correct horse battery")

        // A different device: its own rows, settings, sign-ins, plug-ins.
        val target = Rig()
        target.track("old-track", "Leftover")
        target.playlist("local-9", "Leftover Playlist")
        target.kv.values["theme_mode"] = KvValue.Text("light")
        target.kv.values["some_setting_the_backup_lacks"] = KvValue.Flag(true)
        target.kv.values["sync_engine_mode"] = KvValue.Text("legacy")
        target.kv.values["_migration_v1"] = KvValue.Flag(true)
        target.secrets.values["lastfm_session_key"] = "old-session"
        target.plugins.files["soundcloud.axe"] = "// old"
        target.plugins.files["subsonic.axe"] = "// stale"

        val result: BackupRestoreResult = target.service.restore(bytes, "correct horse battery")

        // The database is the backup's, not a merge.
        assertEquals(2, target.count("tracks"))
        assertEquals("Song One", target.trackRow("tracks", "t1"))
        assertEquals("Local File", target.trackRow("tracks", "t2"))
        assertNull(target.trackRow("tracks", "old-track"))
        assertEquals(1, target.count("playlists"))
        assertEquals("Road Trip", target.trackRow("playlists", "local-1", "name"))
        assertNull(target.trackRow("playlists", "local-9", "name"))
        assertEquals(2, result.tracks)
        assertEquals(1, result.playlists)

        // Settings are the backup's, and the ones the backup never carries are gone.
        assertEquals(KvValue.Text("dark"), target.kv.values["theme_mode"])
        assertEquals(KvValue.Flag(true), target.kv.values["scrobbling_enabled"])
        assertEquals(KvValue.LongValue(1_763_000_000_000L), target.kv.values["spotify_authorized_at"])
        assertNull(target.kv.values["some_setting_the_backup_lacks"])

        // Kept as this device had it: the sync engine's mode and one-time repairs.
        assertEquals(KvValue.Text("legacy"), target.kv.values["sync_engine_mode"])
        assertEquals(KvValue.Flag(true), target.kv.values["_migration_v1"])

        // The queue is not in a backup, so it goes rather than being restored.
        assertNull(target.kv.values["persisted_queue_state"])

        // Sign-ins and plug-ins are the backup's exactly.
        assertEquals(setOf("spotify_refresh_token"), target.secrets.values.keys)
        assertEquals("refresh-abc", target.secrets.values["spotify_refresh_token"])
        assertEquals(setOf("subsonic.axe"), target.plugins.files.keys)
        assertEquals("// subsonic 0.3.3", target.plugins.files["subsonic.axe"])

        // Tombstones came across.
        assertEquals(
            1_700_000_000_000L,
            target.tombstoneStore.read()["spotify"]?.get("sp-1")?.removedAt,
        )

        // And the device's derived caches were dropped.
        assertEquals(1, target.cachesCleared)
    }

    @Test
    fun inspectSaysWhatIsInTheFileWithoutWritingAnything() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        source.track("t2", "Two")
        source.playlist("local-1", "Mix")
        source.secrets.values["listenbrainz_token"] = "token"

        val bytes = source.service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")
        target.kv.values["theme_mode"] = KvValue.Text("light")

        val contents = target.service.inspect(bytes, "passphrase-123")
        assertEquals(2L, contents.tracks)
        assertEquals(1L, contents.playlists)
        assertEquals(1, contents.manifest.secretsCount)
        assertEquals("0.9.14", contents.manifest.appVersion)
        assertEquals("android", contents.manifest.platform)

        // Nothing changed by looking.
        assertEquals(1, target.count("tracks"))
        assertEquals(KvValue.Text("light"), target.kv.values["theme_mode"])
        assertEquals(0, target.cachesCleared)
    }

    @Test
    fun aWrongPassphraseChangesNothing() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        val bytes = source.service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")
        target.kv.values["theme_mode"] = KvValue.Text("light")

        try {
            target.service.restore(bytes, "passphrase-456")
            fail("expected the wrong passphrase to be refused")
        } catch (e: BackupPassphraseException) {
            // expected
        }
        assertEquals(1, target.count("tracks"))
        assertEquals("Kept", target.trackRow("tracks", "keep"))
        assertEquals(KvValue.Text("light"), target.kv.values["theme_mode"])
    }

    @Test
    fun aTruncatedFileChangesNothing() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        val bytes = source.service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")

        // Cut the file inside the rows, so the database work starts and then
        // can't finish: the transaction must roll back.
        val failure = runCatching { target.service.restore(bytes.copyOf(bytes.size / 2), "passphrase-123") }
        val error = failure.exceptionOrNull()
        assertTrue(
            "expected a refusal, got $error",
            error is BackupPassphraseException || error is BackupFileException,
        )
        assertEquals(1, target.count("tracks"))
        assertEquals("Kept", target.trackRow("tracks", "keep"))
    }

    @Test
    fun aFileWithNoSongsRestoresToAnEmptyLibrary() = runBlocking {
        val source = Rig()
        val bytes = source.service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")

        val result = target.service.restore(bytes, "passphrase-123")
        assertEquals(0, target.count("tracks"))
        assertEquals(0L, result.tracks)
        assertTrue(BackupCopy.summary(target.service.inspect(bytes, "passphrase-123")).isNotEmpty())
    }

    @Test
    fun aSettingsWriteThatFailsIsReportedAsIncompleteNotAsAFailedRestore() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        source.kv.values["theme_mode"] = KvValue.Text("dark")
        val bytes = source.service.export("passphrase-123")

        // A device whose settings store refuses writes (Keystore trouble, a
        // revoked key): the database is already replaced by then, so the
        // restore must say "incomplete", not "failed" and not silently succeed.
        val target = Rig(failingSettings = true)
        target.track("keep", "Kept")

        val result = target.service.restore(bytes, "passphrase-123")

        assertTrue(result.incomplete)
        assertEquals(1, target.count("tracks"))
        assertEquals("One", target.trackRow("tracks", "t1"))
        // The library half landed; the settings half didn't.
        assertNull(target.kv.values["theme_mode"])
    }

    @Test
    fun theSamePassphraseReadsTheFileAndAnotherDoesNot() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        val bytes = source.service.export("a long passphrase")

        assertTrue(source.service.inspect(bytes, "a long passphrase").tracks == 1L)
        try {
            source.service.inspect(bytes, "a long passphrasE")
            fail("expected case to matter")
        } catch (e: BackupPassphraseException) {
            // expected
        }
    }
}
