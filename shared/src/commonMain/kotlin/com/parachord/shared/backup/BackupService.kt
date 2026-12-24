package com.parachord.shared.backup

import app.cash.sqldelight.db.SqlDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.platform.Log
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.parachord.shared.sync.Tombstone
import com.parachord.shared.sync.TombstoneKind
import com.parachord.shared.sync.TombstoneStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import com.parachord.shared.platform.currentTimeMillis

/**
 * Backup and restore of everything the app stores.
 *
 * **What a backup holds:** every database table (the collection, playlists
 * and their tracks, friends, sync state, AI chats, searches), every setting,
 * every sign-in and API key, the track-removal tombstones, and the downloaded
 * plug-in updates. The playback queue is left out on purpose — it names files
 * and streams this device may not have (see [BackupRules]).
 *
 * **What a restore does:** replaces all of it, behind the platform's
 * confirmation. The database is written inside one transaction and the rest is
 * applied only once that commits, so a failure part-way through a restore
 * leaves the app as it was. Settings a restore must not touch — one-time
 * repair markers, the sync engine's mode, this device's Spotify id, a
 * rate-limit cooldown — are listed in [BackupRules.keptKeys].
 *
 * Caches (resolver results, cover art, chart and recommendation answers) are
 * *not* in the backup: they're derived from the data above, and
 * [clearDerivedCaches] drops the device's own so nothing from the replaced
 * library survives. Both apps restart after a restore to load the new state.
 *
 * Both apps construct one of these over their own driver, stores and plug-in
 * files; nothing in here is platform-specific.
 */
class BackupService(
    private val driver: SqlDriver,
    private val kv: KvStore,
    private val secrets: SecureTokenStore,
    private val plugins: BackupPluginFiles,
    private val tombstones: TombstoneStore,
    /** The album and artist markers' stores (#1037); a kind left out isn't backed up. */
    private val kindTombstones: Map<TombstoneKind, TombstoneStore> = emptyMap(),
    private val appVersion: String,
    private val platform: String,
    /** Drops this device's derived on-disk caches (resolution, artwork, charts, …). */
    private val clearDerivedCaches: () -> Unit,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    },
) {

    /** False when the settings store was built without a snapshotter (a test store). */
    val isAvailable: Boolean get() = kv.canSnapshot

    // ── Export ──────────────────────────────────────────────────────

    /**
     * Writes a backup of everything to one encrypted, compressed file's bytes.
     * Runs on a background dispatcher; [progress] is called between phases and
     * per table.
     */
    suspend fun export(
        passphrase: String,
        progress: (BackupProgress) -> Unit = {},
    ): ByteArray = withContext(Dispatchers.Default) {
        requireAvailable()
        progress(BackupProgress(BackupProgress.Phase.PREPARING))

        val tables = BackupDatabase.tables(driver)
        val rowCounts = tables.associateWith { BackupDatabase.rowCount(driver, it) }
        val settings = kv.snapshot().filterKeys(BackupRules::isBackedUp)
        val secretsSnapshot = secrets.keys()
            .mapNotNull { key -> secrets.get(key)?.let { key to it } }
            .toMap()
        val pluginFiles = plugins.list().sorted().map { name ->
            BackupPluginFile(name, plugins.read(name))
        }

        val manifest = BackupManifest(
            createdAt = currentTimeMillis(),
            appVersion = appVersion,
            platform = platform,
            schemaVersion = ParachordDb.Schema.version,
            tableRows = rowCounts,
            settingsCount = settings.size,
            secretsCount = secretsSnapshot.size,
            pluginCount = pluginFiles.size,
        )

        val writer = BackupArchiveWriter(passphrase)
        writer.frame(BackupFrames.MANIFEST, encodeManifest(manifest))

        progress(BackupProgress(BackupProgress.Phase.SETTINGS, settings.size.toLong(), settings.size.toLong()))
        writer.frame(BackupFrames.SETTINGS, KvSnapshotJson.encode(settings, json))

        progress(BackupProgress(BackupProgress.Phase.SECRETS))
        writer.frame(BackupFrames.SECRETS, encodeSecrets(secretsSnapshot))

        writer.frame(BackupFrames.TOMBSTONES, encodeTombstones())
        for ((kind, store) in kindTombstones.entries.sortedBy { it.key.ordinal }) {
            writer.frame(BackupFrames.tombstones(kind), encodeTombstones(store))
        }

        progress(BackupProgress(BackupProgress.Phase.PLUGINS, 0, pluginFiles.size.toLong()))
        writer.frame(BackupFrames.PLUGINS, encodePlugins(pluginFiles))

        val totalRows = rowCounts.values.sum()
        var rowsWritten = 0L
        for (table in tables) {
            val columns = BackupDatabase.columns(driver, table)
            if (columns.isEmpty()) continue
            rowsWritten = dumpTable(writer, table, columns, rowsWritten, totalRows, progress)
        }

        progress(BackupProgress(BackupProgress.Phase.FINISHING))
        writer.frame(
            BackupFrames.END,
            json.encodeToString(
                BackupEnd.serializer(),
                BackupEnd(frames = writer.frames + 1, rows = rowsWritten),
            ).encodeToByteArray(),
        )
        Log.i(TAG, "backup written: ${tables.size} tables, $rowsWritten rows, ${pluginFiles.size} plug-ins")
        writer.toByteArray()
    }

    private fun dumpTable(
        writer: BackupArchiveWriter,
        table: String,
        columns: List<DbColumn>,
        rowsWrittenBefore: Long,
        totalRows: Long,
        progress: (BackupProgress) -> Unit,
    ): Long {
        var rowsInTable = 0L
        BackupDatabase.dump(driver, table, columns) { page ->
            writer.frame(BackupFrames.table(table), DbPageJson.encode(page, json))
            rowsInTable += page.rows.size
            progress(
                BackupProgress(
                    phase = BackupProgress.Phase.TABLES,
                    done = rowsWrittenBefore + rowsInTable,
                    total = totalRows,
                    detail = BackupRules.tableLabel(table),
                ),
            )
        }
        return rowsWrittenBefore + rowsInTable
    }

    // ── Inspect ─────────────────────────────────────────────────────

    /**
     * Opens a backup file far enough to say what's in it: verifies the
     * passphrase (the manifest frame won't decrypt without it) and reads the
     * manifest. Writes nothing.
     */
    suspend fun inspect(bytes: ByteArray, passphrase: String): BackupContents =
        withContext(Dispatchers.Default) {
            requireAvailable()
            val reader = BackupArchiveReader(bytes, passphrase)
            var manifest: BackupManifest? = null
            reader.readEach { name, plaintext ->
                if (name != BackupFrames.MANIFEST) return@readEach true
                manifest = decodeManifest(plaintext)
                false
            }
            val found = manifest ?: throw BackupFileException(BackupFileException.Reason.NO_MANIFEST)
            validate(found)
            BackupContents(found)
        }

    // ── Restore ─────────────────────────────────────────────────────

    /**
     * Replaces this device's data with the backup's. The archive is read once;
     * everything the database holds is written in one transaction, and the
     * settings, sign-ins, tombstones and plug-ins are applied only after it
     * commits.
     */
    suspend fun restore(
        bytes: ByteArray,
        passphrase: String,
        progress: (BackupProgress) -> Unit = {},
    ): BackupRestoreResult = withContext(Dispatchers.Default) {
        requireAvailable()
        progress(BackupProgress(BackupProgress.Phase.PREPARING))

        val reader = BackupArchiveReader(bytes, passphrase)
        // Everything the walk finds, kept here so the transaction's own scope
        // stays free of the platform callbacks.
        val found = WalkResult()
        val tables = BackupDatabase.tables(driver)

        // The database half runs inside one SQLDelight transaction: a throw
        // (a wrong passphrase, a truncated file, a table this build lacks) rolls
        // the whole thing back, so a failed restore leaves the old library
        // intact. The driver's own transaction machinery is used rather than a
        // raw BEGIN, so it can't collide with a transaction another thread
        // holds on the same connection.
        ParachordDb(driver).transactionWithResult {
            reader.readEach { name, plaintext ->
                when {
                    name == BackupFrames.MANIFEST -> {
                        // Read again here: restore validates the same manifest
                        // `inspect` showed, so a file can't change between the
                        // confirmation and the write.
                        val parsed = decodeManifest(plaintext)
                        validate(parsed)
                        found.manifest = parsed
                        found.totalRows = parsed.tableRows.values.sum()
                        // Empty every table this app has before the first row
                        // arrives — a full replace, including a backup that
                        // holds no rows at all (an empty profile's file), which
                        // carries no table frames to trigger this later.
                        for (existing in tables) BackupDatabase.clear(driver, existing)
                    }

                    name == BackupFrames.SETTINGS ->
                        found.settings = KvSnapshotJson.decode(plaintext, json)

                    name == BackupFrames.SECRETS ->
                        found.secrets = decodeSecrets(plaintext)

                    name == BackupFrames.TOMBSTONES ->
                        found.tombstones = decodeTombstones(plaintext)

                    name.startsWith(BackupFrames.TOMBSTONES + "/") -> {
                        val kind = kindTombstones.keys.firstOrNull { BackupFrames.tombstones(it) == name }
                        if (kind != null) found.kindTombstones[kind] = decodeTombstones(plaintext)
                    }

                    name == BackupFrames.PLUGINS ->
                        found.plugins = decodePlugins(plaintext)

                    name == BackupFrames.END -> {
                        // The end frame's counts are what catch a frame that was
                        // dropped or duplicated: every remaining tag would still
                        // verify, but the totals wouldn't line up.
                        val end = json.decodeFromString(BackupEnd.serializer(), plaintext.decodeToString())
                        if (end.frames != found.framesSeen + 1 || end.rows != found.rowsWritten) {
                            throw BackupFileException(BackupFileException.Reason.TRUNCATED)
                        }
                        found.sawEnd = true
                    }

                    name.startsWith("db/") -> {
                        if (found.manifest == null) {
                            // A file whose manifest came after its rows: refuse
                            // rather than write into a database it hasn't been
                            // checked against.
                            throw BackupFileException(BackupFileException.Reason.NO_MANIFEST)
                        }
                        val table = name.removePrefix("db/")
                        val targetColumns = BackupDatabase.columns(driver, table)
                        if (targetColumns.isEmpty()) {
                            // A table this build doesn't have: its rows would be
                            // dropped without a word, so the whole file is
                            // refused instead of restoring a partial library.
                            throw BackupFileException(BackupFileException.Reason.UNKNOWN_TABLE)
                        }
                        val page = DbPageJson.decode(table, plaintext, json)
                        BackupDatabase.insertPage(driver, table, targetColumns, page)
                        found.rowsWritten += page.rows.size
                        found.tablesSeen.add(table)
                        progress(
                            BackupProgress(
                                phase = BackupProgress.Phase.TABLES,
                                done = found.rowsWritten,
                                total = maxOf(found.totalRows, found.rowsWritten),
                                detail = BackupRules.tableLabel(table),
                            ),
                        )
                    }
                }
                found.framesSeen++
                true
            }
            if (found.manifest == null) throw BackupFileException(BackupFileException.Reason.NO_MANIFEST)
            if (!found.sawEnd) throw BackupFileException(BackupFileException.Reason.TRUNCATED)
        }

        // The database is committed, so this is no longer all-or-nothing: each
        // step is applied best-effort and a failure is reported as an
        // incomplete restore, never as "nothing happened" — the library has
        // already been replaced by the time we get here.
        progress(BackupProgress(BackupProgress.Phase.SETTINGS, found.settings.size.toLong(), found.settings.size.toLong()))
        val complete = applyAfterCommit(
            settings = found.settings,
            secretsSnapshot = found.secrets,
            tombstoneBlob = found.tombstones,
            kindTombstoneBlobs = found.kindTombstones,
            pluginFiles = found.plugins,
            progress = progress,
        )

        Log.i(
            TAG,
            "restore applied: ${found.tablesSeen.size} tables, ${found.rowsWritten} rows, " +
                "${found.settings.size} settings, ${found.secrets.size} secrets, " +
                "${found.plugins.size} plug-ins, complete=$complete",
        )
        BackupRestoreResult(
            tracks = countIn(found.tablesSeen, "tracks"),
            playlists = countIn(found.tablesSeen, "playlists"),
            settings = found.settings.size,
            secrets = found.secrets.size,
            plugins = found.plugins.size,
            incomplete = !complete,
        )
    }

    /** Everything after the database commit. Returns false if any step failed (each is tried). */
    private suspend fun applyAfterCommit(
        settings: Map<String, com.parachord.shared.store.KvValue>,
        secretsSnapshot: Map<String, String>,
        tombstoneBlob: Map<String, Map<String, Tombstone>>,
        kindTombstoneBlobs: Map<TombstoneKind, Map<String, Map<String, Tombstone>>>,
        pluginFiles: List<BackupPluginFile>,
        progress: (BackupProgress) -> Unit,
    ): Boolean {
        var complete = true
        try {
            kv.replaceAll(settings) { key -> BackupRules.keepAsIs(key) }
        } catch (e: Exception) {
            complete = false
            Log.e(TAG, "restore: settings could not be written", e)
        }

        progress(BackupProgress(BackupProgress.Phase.SECRETS))
        try {
            for (key in secrets.keys()) {
                if (key !in secretsSnapshot) secrets.remove(key)
            }
            for ((key, value) in secretsSnapshot) secrets.set(key, value)
        } catch (e: Exception) {
            complete = false
            Log.e(TAG, "restore: sign-ins could not be written", e)
        }

        try {
            tombstones.write(tombstoneBlob)
        } catch (e: Exception) {
            complete = false
            Log.e(TAG, "restore: tombstones could not be written", e)
        }
        // Only the kinds the file carries: an older file has no album or artist
        // frames, and restoring it keeps this device's markers.
        for ((kind, blob) in kindTombstoneBlobs) {
            try {
                kindTombstones[kind]?.write(blob)
            } catch (e: Exception) {
                complete = false
                Log.e(TAG, "restore: ${kind.name.lowercase()} tombstones could not be written", e)
            }
        }

        progress(BackupProgress(BackupProgress.Phase.PLUGINS, 0, pluginFiles.size.toLong()))
        try {
            restorePlugins(pluginFiles)
        } catch (e: Exception) {
            complete = false
            Log.e(TAG, "restore: plug-in files could not be written", e)
        }

        progress(BackupProgress(BackupProgress.Phase.FINISHING))
        try {
            clearDerivedCaches()
        } catch (e: Exception) {
            complete = false
            Log.e(TAG, "restore: caches could not be cleared", e)
        }
        return complete
    }

    private fun countIn(tablesSeen: Set<String>, table: String): Long =
        if (table in tablesSeen) BackupDatabase.rowCount(driver, table) else 0L

    private fun restorePlugins(files: List<BackupPluginFile>) {
        val backedUp = files.associateBy { it.name }
        for (existing in plugins.list()) {
            if (existing !in backedUp) plugins.delete(existing)
        }
        for (file in files) plugins.write(file.name, file.content)
    }

    // ── Frames ──────────────────────────────────────────────────────

    private fun encodeManifest(manifest: BackupManifest): ByteArray =
        json.encodeToString(BackupManifest.serializer(), manifest).encodeToByteArray()

    private fun decodeManifest(bytes: ByteArray): BackupManifest =
        json.decodeFromString(BackupManifest.serializer(), bytes.decodeToString())

    private fun encodeSecrets(values: Map<String, String>): ByteArray =
        json.encodeToString(MapSerializer(String.serializer(), String.serializer()), values).encodeToByteArray()

    private fun decodeSecrets(bytes: ByteArray): Map<String, String> =
        json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), bytes.decodeToString())

    private fun encodeTombstones(store: TombstoneStore = tombstones): ByteArray {
        val value = store.read()
        return json.encodeToString(TombstonesSerializer, value).encodeToByteArray()
    }

    private fun decodeTombstones(bytes: ByteArray): Map<String, Map<String, Tombstone>> {
        if (bytes.isEmpty()) return emptyMap()
        return json.decodeFromString(TombstonesSerializer, bytes.decodeToString())
    }

    private fun encodePlugins(files: List<BackupPluginFile>): ByteArray =
        json.encodeToString(BackupPluginFileList.serializer(), BackupPluginFileList(files)).encodeToByteArray()

    private fun decodePlugins(bytes: ByteArray): List<BackupPluginFile> {
        if (bytes.isEmpty()) return emptyList()
        return json.decodeFromString(BackupPluginFileList.serializer(), bytes.decodeToString()).files
    }

    // ── Validation ──────────────────────────────────────────────────

    private fun validate(manifest: BackupManifest) {
        if (manifest.format != BackupFormat.NAME) {
            throw BackupFileException(BackupFileException.Reason.NOT_A_BACKUP)
        }
        if (manifest.formatVersion > BackupFormat.VERSION) {
            throw BackupFileException(BackupFileException.Reason.NEWER_FORMAT)
        }
        // A database from a newer build can carry columns and meanings this
        // build doesn't know; restoring it would be a guess. An older one is
        // fine — the app's own migrations fill in what's missing.
        if (manifest.schemaVersion > ParachordDb.Schema.version) {
            throw BackupFileException(BackupFileException.Reason.NEWER_SCHEMA)
        }
    }

    private fun requireAvailable() {
        if (!isAvailable) throw BackupFileException(BackupFileException.Reason.UNAVAILABLE)
    }

    private companion object {
        const val TAG = "Backup"
        val TombstonesSerializer = MapSerializer(
            String.serializer(),
            MapSerializer(String.serializer(), Tombstone.serializer()),
        )
    }
}

/** What one pass over a backup file found, filled in by [BackupService.restore]. */
private class WalkResult {
    var manifest: BackupManifest? = null
    var settings: Map<String, com.parachord.shared.store.KvValue> = emptyMap()
    var secrets: Map<String, String> = emptyMap()
    var tombstones: Map<String, Map<String, Tombstone>> = emptyMap()
    val kindTombstones: MutableMap<TombstoneKind, Map<String, Map<String, Tombstone>>> = mutableMapOf()
    var plugins: List<BackupPluginFile> = emptyList()
    var sawEnd = false
    var framesSeen = 0
    var rowsWritten = 0L
    var totalRows = 0L
    val tablesSeen = mutableSetOf<String>()
}

@kotlinx.serialization.Serializable
internal data class BackupPluginFile(val name: String, val content: String)

@kotlinx.serialization.Serializable
internal data class BackupPluginFileList(val files: List<BackupPluginFile> = emptyList())
