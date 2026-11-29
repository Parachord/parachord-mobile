package com.parachord.shared.library

import com.parachord.shared.store.KvStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The local albums the user removed from the Collection (#713, desktop's
 * `hiddenLocalAlbumKeys`): album identities ([CollectionLibrary.albumIdentity])
 * kept as a JSON array under desktop's key, `collection_hidden_local_albums`.
 * Hiding writes no row and calls no service; the files stay. Saving the album
 * again ([com.parachord.shared.repository.LibraryRepository.addAlbumToCollection])
 * takes its key off.
 */
object HiddenLocalAlbums {
    const val KEY = "collection_hidden_local_albums"

    private val serializer = ListSerializer(String.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    // One lock for every writer (the Collection's remove and the album save),
    // so two read-modify-writes can't drop each other's key.
    private val lock = Mutex()

    /** The hidden keys in [raw]; a blank or unreadable value is none. */
    fun parse(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return try {
            json.decodeFromString(serializer, raw).filter { it.isNotBlank() }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun read(kv: KvStore): Set<String> = parse(kv.getStringOrNull(KEY))

    fun observe(kv: KvStore): Flow<Set<String>> =
        kv.observeStringOrNull(KEY).map(::parse).distinctUntilChanged()

    /** Adds [key]; nothing when it's already hidden. */
    suspend fun hide(kv: KvStore, key: String) = lock.withLock {
        val current = read(kv)
        if (key.isBlank() || key in current) return@withLock
        kv.setString(KEY, json.encodeToString(serializer, (current + key).toList()))
    }

    /** Removes [key]; nothing when it isn't hidden. */
    suspend fun unhide(kv: KvStore, key: String) = lock.withLock {
        val current = read(kv)
        if (key !in current) return@withLock
        kv.setString(KEY, json.encodeToString(serializer, (current - key).toList()))
    }
}

/**
 * Android's `MediaScanner` used to write a `local-album-<MediaStore id>` album
 * row for every scanned album, so local albums looked saved (#713). It stopped;
 * this deletes the rows it wrote, once. A user's own save always uses
 * [CollectionLibrary.collectionAlbumId] (`album-…`), so every `local-album-` row
 * is a scanner row. iOS never wrote them.
 */
object LocalAlbumRowsMigration {
    const val FLAG = "local_album_rows_dropped_713"
    const val DELETE_SCANNER_ALBUM_ROWS = "DELETE FROM albums WHERE id LIKE 'local-album-%'"

    /**
     * Runs the delete through [execute] unless it has run; true when it ran now.
     * A delete that throws leaves the flag unset, so the next launch tries again.
     */
    suspend fun runOnce(kv: KvStore, execute: (String) -> Unit): Boolean {
        if (kv.getBoolean(FLAG)) return false
        try {
            execute(DELETE_SCANNER_ALBUM_ROWS)
        } catch (_: Exception) {
            return false
        }
        kv.setBoolean(FLAG, true)
        return true
    }
}
