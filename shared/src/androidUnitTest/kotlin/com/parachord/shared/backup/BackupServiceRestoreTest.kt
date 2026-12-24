package com.parachord.shared.backup

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.store.KvSnapshotter
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.KvValue
import com.parachord.shared.store.SecureTokenStore
import com.parachord.shared.sync.KvTombstoneStore
import com.parachord.shared.sync.MemoryTombstoneStore
import com.parachord.shared.sync.TombstoneKind
import com.parachord.shared.sync.Tombstone
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A whole backup and restore over a real (in-memory) database: the same code
 * the phones run, with the passphrase, the encryption, the frames and the SQL
 * all in the loop.
 *
 * It lives here rather than in `:app` because the archive's writer is internal
 * to this module — which is what lets the refusals be tested with real files
 * (a dropped frame, a table this build lacks, a newer schema) instead of only
 * the happy path and a byte-level truncation.
 */
class BackupServiceRestoreTest {

    // ── Fakes ───────────────────────────────────────────────────────

    /** A KvStore over a plain map, with the typed snapshot a real one has. */
    private class TestKv(private val failWrites: Boolean = false) {
        val values = mutableMapOf<String, KvValue>()
        private val snapshotter = object : KvSnapshotter {
            override fun snapshot(): Map<String, KvValue> = values.toMap()
            override fun get(key: String): KvValue? = values[key]
            override fun put(key: String, value: KvValue) {
                if (failWrites) error("settings store refused the write")
                values[key] = value
            }
            override fun remove(key: String) { values.remove(key) }
        }
        val store: KvStore = KvStore(MapSettings(), snapshotter)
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

    private class Rig(val failingSettings: Boolean = false, withKinds: Boolean = true) {
        val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val kv = TestKv(failingSettings)
        val secrets = TestSecrets()
        val plugins = TestPlugins()
        val tombstoneBlob = mutableMapOf<String, String>()
        val tombstoneStore = KvTombstoneStore(
            loadBlob = { tombstoneBlob["blob"] },
            saveBlob = { tombstoneBlob["blob"] = it },
        )
        val albumMarkers = MemoryTombstoneStore()
        val artistMarkers = MemoryTombstoneStore()
        var cachesCleared = 0
        val service = BackupService(
            driver = driver,
            kv = kv.store,
            secrets = secrets,
            plugins = plugins,
            tombstones = tombstoneStore,
            kindTombstones = if (withKinds) {
                mapOf(TombstoneKind.ALBUMS to albumMarkers, TombstoneKind.ARTISTS to artistMarkers)
            } else emptyMap(),
            appVersion = "0.9.14",
            platform = "android",
            clearDerivedCaches = { cachesCleared++ },
        )

        fun track(id: String, title: String, inCollection: Boolean = true, duration: Long? = 245_000L) {
            driver.execute(
                null,
                "INSERT INTO tracks (id, title, artist, album, duration, addedAt, inCollection) " +
                    "VALUES ('$id', '$title', 'Artist', 'Album', ${duration ?: "NULL"}, 1700000000000, " +
                    "${if (inCollection) 1 else 0})",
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

        fun cell(table: String, column: String, id: String): String? = driver.executeQuery(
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

    // ── Round trip ──────────────────────────────────────────────────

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
        source.tombstoneStore.write(mapOf("spotify" to mapOf("sp-1" to Tombstone(1_700_000_000_000L))))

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

        val result = target.service.restore(bytes, "correct horse battery")

        // The database is the backup's, not a merge.
        assertEquals(2, target.count("tracks"))
        assertEquals("Song One", target.cell("tracks", "title", "t1"))
        assertEquals("Local File", target.cell("tracks", "title", "t2"))
        assertNull(target.cell("tracks", "title", "old-track"))
        assertEquals(1, target.count("playlists"))
        assertEquals("Road Trip", target.cell("playlists", "name", "local-1"))
        assertNull(target.cell("playlists", "name", "local-9"))
        assertEquals(2, result.tracks)
        assertEquals(1, result.playlists)
        assertTrue(!result.incomplete)

        // Settings are the backup's, and ones the file never carries are gone.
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

        // Tombstones came across, and the device's derived caches were dropped.
        assertEquals(1_700_000_000_000L, target.tombstoneStore.read()["spotify"]?.get("sp-1")?.removedAt)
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

    // ── Album and artist markers (#1037) ─────────────────────────────

    @Test
    fun aBackupCarriesTheAlbumAndArtistRemovalMarkers() = runBlocking {
        val source = Rig()
        source.albumMarkers.write(mapOf("applemusic" to mapOf("l.kida" to Tombstone(1_700_000_000_000L))))
        source.artistMarkers.write(mapOf("spotify" to mapOf("sp-art" to Tombstone(1_700_000_000_000L))))
        val bytes = source.service.export("passphrase-123")

        val target = Rig()
        target.service.restore(bytes, "passphrase-123")
        assertEquals<Set<String>?>(setOf("l.kida"), target.albumMarkers.read()["applemusic"]?.keys)
        assertEquals<Set<String>?>(setOf("sp-art"), target.artistMarkers.read()["spotify"]?.keys)
        assertEquals(emptyMap<String, Map<String, Tombstone>>(), target.tombstoneStore.read(), "songs' markers stay apart")
    }

    @Test
    fun aFileWithoutAlbumMarkersKeepsThisDevicesOwn() = runBlocking {
        val bytes = Rig(withKinds = false).service.export("passphrase-123")
        val target = Rig()
        target.albumMarkers.write(mapOf("applemusic" to mapOf("l.kept" to Tombstone(1_700_000_000_000L))))

        target.service.restore(bytes, "passphrase-123")
        assertEquals<Set<String>?>(setOf("l.kept"), target.albumMarkers.read()["applemusic"]?.keys)
    }

    @Test
    fun aBuildWithoutAlbumMarkersStillRestoresANewerFile() = runBlocking {
        val source = Rig()
        source.track("t1", "Song One")
        source.tombstoneStore.write(mapOf("spotify" to mapOf("sp-1" to Tombstone(1_700_000_000_000L))))
        source.albumMarkers.write(mapOf("applemusic" to mapOf("l.kida" to Tombstone(1_700_000_000_000L))))
        val bytes = source.service.export("passphrase-123")

        val target = Rig(withKinds = false)
        val result = target.service.restore(bytes, "passphrase-123")
        assertEquals(false, result.incomplete)
        assertEquals(1, target.count("tracks"))
        assertEquals<Set<String>?>(setOf("sp-1"), target.tombstoneStore.read()["spotify"]?.keys)
    }

    @Test
    fun theMarkerFilesAreNeverClearedAsCaches() {
        for (name in listOf("track_tombstones.json", "album_tombstones.json", "artist_tombstones.json")) {
            assertEquals(false, BackupRules.isDerivedCacheFile(name), name)
        }
    }

    @Test
    fun aFileWithNoSongsRestoresToAnEmptyLibrary() = runBlocking {
        val bytes = Rig().service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")

        target.service.restore(bytes, "passphrase-123")
        assertEquals(0, target.count("tracks"))
    }

    @Test
    fun aSettingsWriteThatFailsIsReportedAsIncompleteNotAsAFailedRestore() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        source.kv.values["theme_mode"] = KvValue.Text("dark")
        val bytes = source.service.export("passphrase-123")

        // A device whose settings store refuses writes: the database is already
        // replaced by then, so the restore says "incomplete" — not "failed", and
        // not a silent success.
        val target = Rig(failingSettings = true)
        target.track("keep", "Kept")

        val result = target.service.restore(bytes, "passphrase-123")
        assertTrue(result.incomplete)
        assertEquals(1, target.count("tracks"))
        assertEquals("One", target.cell("tracks", "title", "t1"))
        assertNull(target.kv.values["theme_mode"])
    }

    // ── Refusals ────────────────────────────────────────────────────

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
        assertEquals("Kept", target.cell("tracks", "title", "keep"))
        assertEquals(KvValue.Text("light"), target.kv.values["theme_mode"])
    }

    @Test
    fun aDroppedFrameIsRefusedRatherThanRestoringLess() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        source.playlist("local-1", "Mix")
        val healthy = source.service.export("passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")

        // Rebuild the file without one of its frames: every remaining tag still
        // verifies, so only the end frame's counts can catch it.
        val frames = readFrames(healthy, "passphrase-123")
        val dropped = frames.filterIndexed { index, _ -> index != frames.indexOfFirst { it.first.startsWith("db/") } }
        val forged = writeFrames(dropped, "passphrase-123")

        val failure = runCatching { target.service.restore(forged, "passphrase-123") }.exceptionOrNull()
        assertEquals(BackupFileException.Reason.TRUNCATED, (failure as? BackupFileException)?.reason)
        // Rolled back: the old library is still there.
        assertEquals(1, target.count("tracks"))
        assertEquals("Kept", target.cell("tracks", "title", "keep"))
    }

    @Test
    fun aTableThisBuildDoesNotHaveIsRefusedRatherThanDropped() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        val healthy = source.service.export("passphrase-123")
        val frames = readFrames(healthy, "passphrase-123").map { (name, plaintext) ->
            if (name.startsWith("db/")) BackupFrames.table("not_a_table_here") to plaintext else name to plaintext
        }
        val forged = writeFrames(frames, "passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")
        val failure = runCatching { target.service.restore(forged, "passphrase-123") }.exceptionOrNull()
        assertEquals(BackupFileException.Reason.UNKNOWN_TABLE, (failure as? BackupFileException)?.reason)
        assertEquals(1, target.count("tracks"))
    }

    @Test
    fun aBackupFromANewerVersionIsRefusedBeforeAnythingIsWritten() = runBlocking {
        val source = Rig()
        source.track("t1", "One")
        val healthy = source.service.export("passphrase-123")
        val frames = readFrames(healthy, "passphrase-123").map { (name, plaintext) ->
            if (name != BackupFrames.MANIFEST) {
                name to plaintext
            } else {
                val manifest = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .decodeFromString(BackupManifest.serializer(), plaintext.decodeToString())
                val newer = manifest.copy(schemaVersion = ParachordDb.Schema.version + 1)
                name to kotlinx.serialization.json.Json.encodeToString(BackupManifest.serializer(), newer)
                    .encodeToByteArray()
            }
        }
        val forged = writeFrames(frames, "passphrase-123")

        val target = Rig()
        target.track("keep", "Kept")
        val failure = runCatching { target.service.restore(forged, "passphrase-123") }.exceptionOrNull()
        assertEquals(BackupFileException.Reason.NEWER_SCHEMA, (failure as? BackupFileException)?.reason)
        assertEquals(1, target.count("tracks"))
    }

    // ── Forging files (this module can see the archive's internals) ──

    private fun readFrames(bytes: ByteArray, passphrase: String): List<Pair<String, ByteArray>> {
        val frames = mutableListOf<Pair<String, ByteArray>>()
        BackupArchiveReader(bytes, passphrase).readEach { name, plaintext ->
            frames.add(name to plaintext)
            true
        }
        return frames
    }

    private fun writeFrames(frames: List<Pair<String, ByteArray>>, passphrase: String): ByteArray {
        val writer = BackupArchiveWriter(passphrase)
        for ((name, plaintext) in frames) writer.frame(name, plaintext)
        return writer.toByteArray()
    }
}
