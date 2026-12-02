package com.parachord.shared.backup

import com.parachord.shared.format.countOf

import kotlinx.datetime.toLocalDateTime
/**
 * Every word the Backup tab says, on both apps. One place, so a phone and an
 * iPad can't drift apart, and so the confirmation can't accidentally soften
 * what a restore does.
 */
object BackupCopy {

    const val TAB_TITLE = "Backup"

    // ── The tab ─────────────────────────────────────────────────────

    const val SECTION_TITLE = "Backup & Restore"
    const val SECTION_DETAIL =
        "Save everything to one file, or put a file's contents back. Both stay on this device."
    const val BACKUP_BUTTON = "Back up to a file"
    const val RESTORE_BUTTON = "Restore from a file"
    const val BACKUP_DETAIL =
        "Your whole Parachord: the collection, playlists, friends, sync settings, plug-in settings, " +
            "sign-ins and downloaded plug-ins."
    const val RESTORE_DETAIL = "Replaces everything with what the file holds."
    const val PASSPHRASE_NOTE =
        "Backups are encrypted with a passphrase you choose. There's no way to recover it — " +
            "a forgotten passphrase means the file can't be opened."

    // ── Choosing a passphrase (backup) ──────────────────────────────

    const val PASSPHRASE_TITLE = "Choose a passphrase"
    const val PASSPHRASE_DETAIL =
        "This passphrase encrypts the file. You'll type it again to restore, so keep it somewhere safe."
    const val PASSPHRASE_FIELD = "Passphrase"
    const val PASSPHRASE_CONFIRM_FIELD = "Passphrase again"
    const val PASSPHRASE_TOO_SHORT =
        "Use at least ${BackupFormat.MIN_PASSPHRASE_LENGTH} characters."
    const val PASSPHRASE_MISMATCH = "The two passphrases don't match."
    const val PASSPHRASE_CONTINUE = "Continue"

    // ── Running ─────────────────────────────────────────────────────

    const val BACKING_UP = "Saving your backup…"
    const val RESTORING = "Restoring…"
    const val WORKING_DETAIL = "Keep Parachord open."
    const val CANCEL = "Cancel"
    const val DONE = "Done"

    fun progressLabel(progress: BackupProgress, restoring: Boolean): String {
        val verb = if (restoring) "Restoring" else "Saving"
        return when (progress.phase) {
            BackupProgress.Phase.PREPARING -> if (restoring) "Checking the file…" else "Collecting settings…"
            BackupProgress.Phase.TABLES -> {
                val what = progress.detail.ifBlank { "your library" }
                if (progress.total > 0) "$verb $what · ${progress.done} of ${progress.total}"
                else "$verb $what"
            }
            BackupProgress.Phase.SETTINGS -> "$verb settings"
            BackupProgress.Phase.SECRETS -> "$verb sign-ins"
            BackupProgress.Phase.PLUGINS -> "$verb plug-ins"
            BackupProgress.Phase.FINISHING -> if (restoring) "Finishing up…" else "Writing the file…"
        }
    }

    // ── Opening a file (restore) ────────────────────────────────────

    const val PASSPHRASE_OPEN_TITLE = "Open this backup"
    const val PASSPHRASE_OPEN_DETAIL = "Type the passphrase this backup was made with."
    const val PASSPHRASE_OPEN_BUTTON = "Open"
    const val WRONG_PASSPHRASE =
        "That passphrase didn't open the file. Check it and try again — or the file may be damaged."
    const val NOT_A_BACKUP = "That file isn't a Parachord backup."
    const val NEWER_FORMAT = "That backup was made by a newer version of Parachord. Update the app to restore it."
    const val NEWER_SCHEMA = "That backup needs a newer version of Parachord. Update the app to restore it."
    const val UNREADABLE = "That file couldn't be read."
    const val FILE_WRITE_FAILED = "Couldn't save the backup file. Try another location."
    const val FILE_READ_FAILED = "Couldn't read that file. Try another one."

    /**
     * The words for a failed open or restore. Both apps show this one line;
     * neither sniffs an exception's message.
     */
    fun messageFor(error: Throwable): String = when (error) {
        is BackupPassphraseException -> WRONG_PASSPHRASE
        is BackupFileException -> when (error.reason) {
            BackupFileException.Reason.NOT_A_BACKUP -> NOT_A_BACKUP
            BackupFileException.Reason.NEWER_FORMAT -> NEWER_FORMAT
            BackupFileException.Reason.NEWER_SCHEMA -> NEWER_SCHEMA
            BackupFileException.Reason.UNSUPPORTED_WORK_FACTOR -> NEWER_FORMAT
            BackupFileException.Reason.TRUNCATED,
            BackupFileException.Reason.BAD_FRAME,
            BackupFileException.Reason.NO_MANIFEST,
            BackupFileException.Reason.UNKNOWN_TABLE,
            -> UNREADABLE
            BackupFileException.Reason.UNAVAILABLE -> UNREADABLE
        }
        else -> UNREADABLE
    }

    /**
     * `parachord-backup-2026-01-15-1430.pcbackup` — one name for both apps.
     */
    fun suggestedFileName(nowMillis: Long = com.parachord.shared.platform.currentTimeMillis()): String {
        val now = try {
            kotlinx.datetime.Instant.fromEpochMilliseconds(nowMillis)
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
        } catch (e: Exception) {
            return "parachord-backup.${BackupFormat.FILE_EXTENSION}"
        }
        fun pad(value: Int) = if (value < 10) "0$value" else "$value"
        val stamp = "${now.year}-${pad(now.monthNumber)}-${pad(now.dayOfMonth)}-" +
            "${pad(now.hour)}${pad(now.minute)}"
        return "parachord-backup-$stamp.${BackupFormat.FILE_EXTENSION}"
    }

    /** True when [passphrase] may be used, by the one rule both apps apply. */
    fun canUsePassphrase(passphrase: String): Boolean =
        passphrase.length >= BackupFormat.MIN_PASSPHRASE_LENGTH

    // ── The confirmation ────────────────────────────────────────────

    const val CONFIRM_TITLE = "Replace everything with this backup?"

    /**
     * The full warning. Deliberately blunt and specific: what goes, what
     * arrives, and the two things that can't be undone.
     */
    fun confirmBody(contents: BackupContents, madeOn: String): String = buildString {
        append("This replaces all of your Parachord settings and data on this device with the ")
        append("contents of that backup. Everything here now is deleted: your collection, ")
        append("playlists, friends, plug-in settings, sign-ins, and sync state.\n\n")
        append("The backup holds ")
        append(summary(contents))
        if (madeOn.isNotBlank()) {
            append(", made ")
            append(madeOn)
        }
        append(".\n\n")
        append("This can't be undone. Sign-ins land signed in, but playlists and collection changes ")
        append("made here since that backup won't come back. Tracks that were local files will only play ")
        append("again once those files are on this device.")
    }

    fun summary(contents: BackupContents): String {
        val parts = BackupRules.summaryTables.mapNotNull { table ->
            val count = contents.rows(table.table)
            if (count <= 0) null else countOf(count.toInt(), table.singular, table.plural)
        }
        if (parts.isEmpty()) return "no songs or playlists"
        return parts.joinToString(", ")
    }

    const val CONFIRM_RESTORE = "Replace everything"
    const val KEEP_EVERYTHING = "Cancel"

    // ── Results ─────────────────────────────────────────────────────

    const val BACKUP_SAVED = "Backup saved."
    const val RESTORE_SUCCEEDED = "Restore complete."
    /** Android restarts by itself; iOS asks the person to reopen. */
    const val RESTORE_RESTARTING = "Parachord will restart to load it."
    /** The database was replaced but a later step failed; say so rather than "failed". */
    const val RESTORE_INCOMPLETE =
        "Your library was restored, but not all of the settings could be saved. Restore the file again to finish."
    const val RESTART_UNAVAILABLE = "Close Parachord from the app switcher and open it again."
    const val RESTORE_REOPEN = "Close and reopen Parachord to finish."

    fun restoreSummary(result: BackupRestoreResult): String =
        "${countOf(result.tracks.toInt(), "song")} and " +
            "${countOf(result.playlists.toInt(), "playlist")} restored."

    /** A backup's own date ("Jun 15, 2026"); empty when it carries none. */
    fun madeOn(createdAtMillis: Long): String {
        if (createdAtMillis <= 0L) return ""
        return try {
            val date = kotlinx.datetime.Instant.fromEpochMilliseconds(createdAtMillis)
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()).date
            com.parachord.shared.recommendations.weeklyDateLabel(date.toString())
        } catch (e: Exception) {
            ""
        }
    }
}
