package com.parachord.android.ui.screens.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.shared.backup.BackupContents
import com.parachord.shared.backup.BackupCopy
import com.parachord.shared.backup.BackupFormat
import com.parachord.shared.backup.BackupPassphraseException
import com.parachord.shared.backup.BackupProgress
import com.parachord.shared.backup.BackupRestoreResult
import com.parachord.shared.backup.BackupService
import com.parachord.shared.platform.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings › Backup. Holds the flow of both directions: making a file, and
 * replacing everything from one.
 *
 * The file itself is chosen through the system picker, so the view owns the
 * `Uri` and this holds only the bytes and the state between the steps —
 * passphrase, then a file, then (for a restore) the confirmation.
 */
class BackupViewModel(
    private val backupService: BackupService,
    /**
     * Called on the main thread before a restore replaces everything: the old
     * queue is in memory and `QueuePersistence` keeps saving it, so it would be
     * written back over the restored library and come back on the next launch.
     */
    private val beforeRestore: () -> Unit = {},
) : ViewModel() {

    data class UiState(
        /** A file is being written or read; the tab shows progress. */
        val busy: Boolean = false,
        val progress: String? = null,
        /** Something went wrong, in words the person can act on. */
        val error: String? = null,
        /** A one-off success line. */
        val message: String? = null,
        /** The export is built and waiting for the file picker. */
        val awaitingExportFile: Boolean = false,
        /** The restore landed; the app has to restart for it to take effect. */
        val restartNeeded: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** What the file holds, once the passphrase opened it — shown before anything is replaced. */
    private val _pendingRestore = MutableStateFlow<BackupContents?>(null)
    val pendingRestore: StateFlow<BackupContents?> = _pendingRestore.asStateFlow()

    /** True while the passphrase field should be up, for whichever direction. */
    private val _awaitingPassphrase = MutableStateFlow<PassphraseRequest?>(null)
    val awaitingPassphrase: StateFlow<PassphraseRequest?> = _awaitingPassphrase.asStateFlow()

    data class PassphraseRequest(
        val forRestore: Boolean,
        val restoreUri: Uri? = null,
        /** Why the last attempt was refused; shown in the sheet, or it's a silent retry. */
        val error: String? = null,
    )

    private var exportBytes: ByteArray? = null
    private var importBytes: ByteArray? = null
    private var importPassphrase: String? = null

    /** `parachord-backup-2026-01-15-1430.pcbackup` — the shared name. */
    fun suggestedFileName(): String = BackupCopy.suggestedFileName()

    // ── Backup ──────────────────────────────────────────────────────

    fun requestBackup() {
        _state.update { it.copy(error = null, message = null) }
        _awaitingPassphrase.value = PassphraseRequest(forRestore = false)
    }

    /** Builds the file's bytes; the view then asks where to put them. */
    fun buildBackup(passphrase: String) {
        _awaitingPassphrase.value = null
        if (!BackupCopy.canUsePassphrase(passphrase)) {
            _state.update { it.copy(error = BackupCopy.PASSPHRASE_TOO_SHORT) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null, message = null, progress = BackupCopy.BACKING_UP) }
            try {
                val bytes = backupService.export(passphrase) { progress ->
                    _state.update { it.copy(progress = BackupCopy.progressLabel(progress, restoring = false)) }
                }
                exportBytes = bytes
                _state.update { it.copy(busy = false, progress = null, awaitingExportFile = true) }
            } catch (e: Exception) {
                Log.e(TAG, "backup failed", e)
                _state.update { it.copy(busy = false, progress = null, error = BackupCopy.FILE_WRITE_FAILED) }
            }
        }
    }

    /** Writes the built backup to the file the person chose. */
    fun writeBackup(resolver: ContentResolver, uri: Uri) {
        val bytes = exportBytes
        _state.update { it.copy(awaitingExportFile = false) }
        if (bytes == null) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, progress = BackupCopy.BACKING_UP) }
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("no stream")
                }.isSuccess
            }
            exportBytes = null
            _state.update {
                if (written) it.copy(busy = false, progress = null, message = BackupCopy.BACKUP_SAVED)
                else it.copy(busy = false, progress = null, error = BackupCopy.FILE_WRITE_FAILED)
            }
        }
    }

    /** The picker was cancelled: drop the bytes we built for it. */
    fun cancelExportFile() {
        exportBytes = null
        _state.update { it.copy(awaitingExportFile = false) }
    }

    // ── Restore ─────────────────────────────────────────────────────

    fun requestRestore() {
        _state.update { it.copy(error = null, message = null) }
    }

    /** The file is chosen; the passphrase comes next (it's what opens it). */
    fun chooseRestoreFile(context: Context, uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, progress = BackupCopy.PASSPHRASE_OPEN_TITLE) }
            val bytes = withContext(Dispatchers.IO) { readBackupFile(context, uri) }
            if (bytes == null) {
                _state.update { it.copy(busy = false, progress = null, error = BackupCopy.FILE_READ_FAILED) }
                return@launch
            }
            importBytes = bytes
            _state.update { it.copy(busy = false, progress = null) }
            _awaitingPassphrase.value = PassphraseRequest(forRestore = true, restoreUri = uri)
        }
    }

    /**
     * Reads the picked file, refusing anything bigger than a backup can be, so
     * a mis-picked multi-gigabyte file can't ask for it in memory.
     */
    private fun readBackupFile(context: Context, uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val cap = BackupFormat.MAX_FILE_BYTES
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                buffer.write(chunk, 0, read)
                if (buffer.size() > cap) return@runCatching null
            }
            buffer.toByteArray()
        }
    }.getOrNull()

    /**
     * Opens the file with [passphrase]. Nothing is written yet — this only
     * proves the passphrase and reads what the file holds, so the
     * confirmation can say it.
     */
    fun openBackup(passphrase: String) {
        val bytes = importBytes
        _awaitingPassphrase.value = null
        if (bytes == null) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null, message = null, progress = BackupCopy.PASSPHRASE_OPEN_TITLE) }
            try {
                val contents = backupService.inspect(bytes, passphrase)
                importPassphrase = passphrase
                _pendingRestore.value = contents
                _state.update { it.copy(busy = false, progress = null) }
            } catch (e: BackupPassphraseException) {
                // Keep the file: the sheet reopens on it rather than making the
                // person pick it again — and carries the reason, since the sheet
                // covers the tab the error would otherwise show on.
                _state.update { it.copy(busy = false, progress = null) }
                _awaitingPassphrase.value = PassphraseRequest(
                    forRestore = true,
                    error = BackupCopy.WRONG_PASSPHRASE,
                )
            } catch (e: Exception) {
                Log.w(TAG, "opening the backup failed", e)
                importBytes = null
                _state.update { it.copy(busy = false, progress = null, error = BackupCopy.messageFor(e)) }
            }
        }
    }

    fun cancelPassphrase() {
        _awaitingPassphrase.value = null
        importBytes = null
    }

    /**
     * The person chose to restart later (or the restart couldn't be started).
     * The tab keeps saying what to do: this process holds the pre-restore
     * library, and its background work would write that back over the restore.
     */
    fun restartLater() = _state.update {
        it.copy(restartNeeded = false, message = BackupCopy.RESTART_UNAVAILABLE)
    }

    fun cancelRestore() {
        _pendingRestore.value = null
        importBytes = null
        importPassphrase = null
    }

    /** Replaces everything, now that the person has confirmed. */
    fun restore() {
        val bytes = importBytes
        val passphrase = importPassphrase
        if (bytes == null || passphrase == null) return
        _pendingRestore.value = null
        viewModelScope.launch {
            runCatching(beforeRestore)
            _state.update {
                it.copy(busy = true, error = null, message = null, progress = BackupCopy.RESTORING)
            }
            try {
                val result: BackupRestoreResult = backupService.restore(bytes, passphrase) { progress ->
                    _state.update { it.copy(progress = BackupCopy.progressLabel(progress, restoring = true)) }
                }
                importBytes = null
                importPassphrase = null
                _state.update {
                    it.copy(
                        busy = false,
                        progress = null,
                        message = if (result.incomplete) BackupCopy.RESTORE_INCOMPLETE
                        else "${BackupCopy.RESTORE_SUCCEEDED} ${BackupCopy.restoreSummary(result)}",
                        restartNeeded = true,
                    )
                }
            } catch (e: Exception) {
                // Before the database commit the restore rolled back, so the
                // library is untouched: say what was wrong with the file.
                Log.e(TAG, "restore failed", e)
                _state.update { it.copy(busy = false, progress = null, error = BackupCopy.messageFor(e)) }
            }
        }
    }

    private companion object {
        const val TAG = "BackupViewModel"
    }
}
