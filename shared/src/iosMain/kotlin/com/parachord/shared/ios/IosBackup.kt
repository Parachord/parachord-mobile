package com.parachord.shared.ios

import com.parachord.shared.backup.BackupCopy
import com.parachord.shared.backup.BackupPassphraseException
import com.parachord.shared.backup.BackupService
import com.parachord.shared.backup.BackupFormat
import com.parachord.shared.platform.Log
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Settings › Backup, from Swift's side.
 *
 * The whole flow lives in shared code ([BackupService]); this only carries
 * bytes between it and the file the person picked, and answers flat DTOs so
 * Swift never has to catch a Kotlin exception or format a message of its own.
 *
 * The file is written to — and read from — the app's temporary directory:
 * Swift exports that path through the Files picker and copies a picked file in
 * before handing the path over, which keeps security-scoped access entirely on
 * the Swift side.
 */
class IosBackup(private val service: BackupService) {

    /** The progress line while a backup or restore runs; empty when idle. */
    private val _progress = MutableStateFlow("")
    val progress: StateFlow<String> = _progress.asStateFlow()

    /**
     * Set once a restore has landed: this process holds the *old* library in
     * memory and its background work (friend refresh, sync, hosted polling)
     * would write that back over the restored rows. The shell blocks its UI and
     * asks for a reopen; a new launch starts with the flag clear.
     */
    private val _restartPending = MutableStateFlow(false)
    val restartPending: StateFlow<Boolean> = _restartPending.asStateFlow()

    fun isRestartPending(): Boolean = _restartPending.value

    private var pendingImport: ByteArray? = null
    private var pendingPassphrase: String? = null

    fun isAvailable(): Boolean = service.isAvailable

    /** `parachord-backup-2026-01-15-1430.pcbackup` — the shared name. */
    fun suggestedFileName(): String = BackupCopy.suggestedFileName()

    /** Writes the backup to a new file in the temporary directory; returns its path. */
    @Throws(Throwable::class)
    suspend fun export(passphrase: String): IosBackupExport {
        if (!BackupCopy.canUsePassphrase(passphrase)) {
            return IosBackupExport(ok = false, error = BackupCopy.PASSPHRASE_TOO_SHORT)
        }
        return try {
            _progress.value = BackupCopy.BACKING_UP
            val bytes = service.export(passphrase) { progress ->
                _progress.value = BackupCopy.progressLabel(progress, restoring = false)
            }
            val path = "${IosBackupCaches.temporaryDirectory()}/${suggestedFileName()}"
            val written = withContext(Dispatchers.Default) { writeFileBytes(path, bytes) }
            _progress.value = ""
            if (written) IosBackupExport(ok = true, path = path)
            else IosBackupExport(ok = false, error = BackupCopy.FILE_WRITE_FAILED)
        } catch (e: Exception) {
            Log.e(TAG, "backup failed", e)
            _progress.value = ""
            IosBackupExport(ok = false, error = BackupCopy.FILE_WRITE_FAILED)
        }
    }

    /**
     * Opens the file at [path] with [passphrase] and says what it holds. Keeps
     * the bytes for the restore that may follow; nothing is written until
     * [restore] runs.
     */
    @Throws(Throwable::class)
    suspend fun open(path: String, passphrase: String): IosBackupSummary {
        return try {
            _progress.value = BackupCopy.PASSPHRASE_OPEN_TITLE
            val bytes = withContext(Dispatchers.Default) { readBackupFile(path) }
            if (bytes == null) {
                _progress.value = ""
                return IosBackupSummary(ok = false, error = BackupCopy.FILE_READ_FAILED)
            }
            val contents = service.inspect(bytes, passphrase)
            pendingImport = bytes
            pendingPassphrase = passphrase
            _progress.value = ""
            IosBackupSummary(
                ok = true,
                summary = BackupCopy.summary(contents),
                body = BackupCopy.confirmBody(contents, madeOn = BackupCopy.madeOn(contents.manifest.createdAt)),
            )
        } catch (e: BackupPassphraseException) {
            // Keep the file: the sheet reopens on it instead of making the
            // person pick it again.
            _progress.value = ""
            IosBackupSummary(ok = false, error = BackupCopy.WRONG_PASSPHRASE, retryPassphrase = true)
        } catch (e: Exception) {
            Log.w(TAG, "opening the backup failed", e)
            pendingImport = null
            pendingPassphrase = null
            _progress.value = ""
            IosBackupSummary(ok = false, error = BackupCopy.messageFor(e))
        }
    }

    /** Replaces everything with the opened file's contents. */
    @Throws(Throwable::class)
    suspend fun restore(): IosBackupResult {
        val bytes = pendingImport
        val passphrase = pendingPassphrase
        if (bytes == null || passphrase == null) {
            return IosBackupResult(ok = false, error = BackupCopy.UNREADABLE)
        }
        return try {
            _progress.value = BackupCopy.RESTORING
            val result = service.restore(bytes, passphrase) { progress ->
                _progress.value = BackupCopy.progressLabel(progress, restoring = true)
            }
            pendingImport = null
            pendingPassphrase = null
            _progress.value = ""
            _restartPending.value = true
            IosBackupResult(
                ok = true,
                message = if (result.incomplete) BackupCopy.RESTORE_INCOMPLETE + " " + BackupCopy.RESTORE_REOPEN
                else "${BackupCopy.RESTORE_SUCCEEDED} ${BackupCopy.restoreSummary(result)} " +
                    BackupCopy.RESTORE_REOPEN,
            )
        } catch (e: Exception) {
            Log.e(TAG, "restore failed", e)
            _progress.value = ""
            IosBackupResult(ok = false, error = BackupCopy.messageFor(e))
        }
    }

    fun discardPending() {
        pendingImport = null
        pendingPassphrase = null
        _progress.value = ""
    }

    /**
     * Reads the picked file, refusing anything bigger than a backup can be, so
     * a mis-picked multi-gigabyte file can't ask for it in memory.
     */
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    private fun readBackupFile(path: String): ByteArray? {
        val size = (platform.Foundation.NSFileManager.defaultManager
            .attributesOfItemAtPath(path, error = null)
            ?.get(platform.Foundation.NSFileSize) as? NSNumber)?.longLongValue
        // No size to check (an iCloud file that isn't local yet) is a refusal,
        // not a licence to read it all.
        if (size == null || size > BackupFormat.MAX_FILE_BYTES) return null
        return readFileBytes(path)
    }

    private companion object {
        const val TAG = "IosBackup"
    }
}

/** A backup written to [path] (empty on failure, with [error] saying why). */
data class IosBackupExport(val ok: Boolean, val path: String = "", val error: String = "")

/** What a file holds: the one-line [summary] and the confirmation's [body]. */
data class IosBackupSummary(
    val ok: Boolean,
    val summary: String = "",
    val body: String = "",
    val error: String = "",
    /** True when only the passphrase was wrong: the picked file is still open. */
    val retryPassphrase: Boolean = false,
)

/** How a restore went. */
data class IosBackupResult(val ok: Boolean, val message: String = "", val error: String = "")
