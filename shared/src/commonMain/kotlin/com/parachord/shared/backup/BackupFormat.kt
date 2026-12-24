package com.parachord.shared.backup

import kotlinx.serialization.Serializable

/**
 * The on-disk shape of a Parachord backup: one encrypted, compressed file
 * holding everything this app stores (see [BackupService]).
 *
 * The file is a short header followed by frames, each compressed with zlib and
 * then encrypted with AES-256-CTR and authenticated with HMAC-SHA256 under a
 * key derived from the user's passphrase (PBKDF2-HMAC-SHA256). A frame that
 * doesn't authenticate is refused before anything is read out of it, so a
 * wrong passphrase or a truncated file fails on the first frame instead of
 * half-way through a restore.
 *
 * ```
 * header  "PCBK" | version (1) | PBKDF2 iterations (4, LE) | salt (16)
 * frame   name length (4) | name (UTF-8) | plaintext length (4) |
 *         nonce (16) | ciphertext length (4) | ciphertext | HMAC (32)
 * ```
 *
 * Layout is plain and fixed so a future desktop client can write and read the
 * same file (`docs/plans/2026-06-28-legacy-to-nway-sync-migration.md`).
 */
object BackupFormat {
    /** The four bytes that start every Parachord backup file. */
    const val MAGIC = "PCBK"

    /** What [BackupFormat.MAGIC] plus [VERSION] must say for this client to read a file. */
    const val VERSION: Byte = 1

    /** `format` inside [BackupManifest]; tells a backup apart from any other JSON. */
    const val NAME = "parachord-backup"

    /** File extension, so a person can recognise their own backups. */
    const val FILE_EXTENSION = "pcbackup"

    /** MIME type for a file picker (no platform knows our extension). */
    const val MIME_TYPE = "application/octet-stream"

    /** PBKDF2-HMAC-SHA256 work factor for new backups. The file records its own. */
    const val DEFAULT_ITERATIONS = 600_000

    /**
     * The most work a file may ask for. A file's work factor is read before any
     * key exists, so no tag can police it — a corrupted header yielding a huge
     * number would hang the open for hours with no way to cancel.
     */
    const val MAX_ITERATIONS = DEFAULT_ITERATIONS * 10

    const val MIN_PASSPHRASE_LENGTH = 8

    /**
     * The largest file either app will read as a backup. A real one is a few MB
     * even with a six-figure library; the cap is there so picking the wrong
     * file on the picker screen can't ask for gigabytes of memory.
     */
    const val MAX_FILE_BYTES = 256 * 1024 * 1024

    const val SALT_BYTES = 16
    const val NONCE_BYTES = 16

    /** 32 bytes of AES key, then 32 bytes of HMAC key, from one PBKDF2 output. */
    const val KEY_BYTES = 64
    const val CIPHER_KEY_BYTES = 32
    const val MAC_KEY_BYTES = 32
    const val MAC_BYTES = 32

    /** Rows per database frame. Small enough that one frame's JSON stays a few MB. */
    const val PAGE_ROWS = 500

    const val HEADER_BYTES = 4 + 1 + 4 + SALT_BYTES
}

/** Frame names. Each frame's name is authenticated with it, so frames can't be reordered or renamed. */
object BackupFrames {
    const val MANIFEST = "manifest"
    const val SETTINGS = "settings"
    const val SECRETS = "secrets"
    const val TOMBSTONES = "tombstones"

    /**
     * The album and artist removal markers (#1037), one frame per kind. A
     * build that predates them reads past frames it doesn't know, and a file
     * without them leaves this device's markers as they are.
     */
    fun tombstones(kind: com.parachord.shared.sync.TombstoneKind): String = "$TOMBSTONES/${kind.name.lowercase()}"
    const val PLUGINS = "plugins"
    const val END = "end"

    fun table(name: String): String = "db/$name"
}

/**
 * The first frame: what this file is, which build wrote it, and how much it
 * holds. Read before anything else, so the confirm dialog can say what a
 * restore would bring.
 */
@Serializable
data class BackupManifest(
    val format: String = BackupFormat.NAME,
    val formatVersion: Int = BackupFormat.VERSION.toInt(),
    /** Epoch millis, from the device that made the backup. */
    val createdAt: Long = 0L,
    val appVersion: String = "",
    val platform: String = "",
    /** `ParachordDb.Schema.version` of the device that made it. */
    val schemaVersion: Long = 0L,
    /** Rows per database table. Drives the summary a restore shows. */
    val tableRows: Map<String, Long> = emptyMap(),
    val settingsCount: Int = 0,
    val secretsCount: Int = 0,
    val pluginCount: Int = 0,
)

/** The last frame: proves the file wasn't truncated. */
@Serializable
data class BackupEnd(
    val frames: Int = 0,
    val rows: Long = 0L,
)

/** What a backup holds, for the "are you sure" screen. */
data class BackupContents(val manifest: BackupManifest) {
    fun rows(table: String): Long = manifest.tableRows[table] ?: 0L

    /** Collection songs: loves plus library-only local files. */
    val tracks: Long get() = rows("tracks")
    val albums: Long get() = rows("albums")
    val artists: Long get() = rows("artists")
    val playlists: Long get() = rows("playlists")
    val friends: Long get() = rows("friends")
    val chatMessages: Long get() = rows("chat_messages")

    /** True when the file holds nothing to restore (an empty profile's backup). */
    val isEmpty: Boolean get() = manifest.tableRows.values.all { it == 0L }
}

/** Where an export or restore has got to, for a progress line. */
data class BackupProgress(
    val phase: Phase,
    val done: Long = 0L,
    val total: Long = 0L,
    /** The table being written, during [Phase.TABLES]. */
    val detail: String = "",
) {
    enum class Phase {
        PREPARING,
        TABLES,
        SETTINGS,
        SECRETS,
        PLUGINS,
        FINISHING,
    }
}

/** What a finished restore applied. */
data class BackupRestoreResult(
    val tracks: Long = 0L,
    val playlists: Long = 0L,
    val settings: Int = 0,
    val secrets: Int = 0,
    val plugins: Int = 0,
    /**
     * False when a step after the database commit failed. The library has been
     * replaced by then, so this is a warning to show, not a failed restore.
     */
    val incomplete: Boolean = false,
)

/** A backup file this client won't read. [reason] picks the words to show; the message is for logs. */
class BackupFileException(
    val reason: Reason,
    cause: Throwable? = null,
) : Exception(reason.name.lowercase().replace('_', ' '), cause) {
    enum class Reason {
        NOT_A_BACKUP,
        NEWER_FORMAT,
        NEWER_SCHEMA,
        UNSUPPORTED_WORK_FACTOR,
        NO_MANIFEST,
        TRUNCATED,
        UNKNOWN_TABLE,
        BAD_FRAME,
        UNAVAILABLE,
    }
}

/** The passphrase didn't decrypt the file: a wrong passphrase, or a damaged file. */
class BackupPassphraseException : Exception("wrong passphrase")
