package com.parachord.android.data.cache

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Reads and writes for the JSON cache files in `filesDir`, off the main thread.
 *
 * Writes are atomic: the text goes to `<name>.tmp`, which is then renamed over
 * the real file. A plain `writeText` truncates first, so a process killed
 * mid-write left a half-written file that failed to decode — and the whole
 * cache was refetched on the next launch. iOS already writes atomically.
 */
object CacheFiles {
    suspend fun read(file: File): String? = withContext(Dispatchers.IO) {
        try {
            if (file.exists()) file.readText() else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun write(file: File, text: String): Unit = withContext(Dispatchers.IO) {
        try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // rename(2) replaces the target on the same filesystem; fall back
                // to a direct write if a platform quirk refuses.
                file.writeText(text)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Best-effort cache: a failed write just means a refetch later.
        }
    }

    /**
     * Reads [file] through [decode] as a stream, for caches too big to hold as
     * one string. Null when there's no file or [decode] fails on its content;
     * throws when the file couldn't be read, so the caller can try again.
     */
    suspend fun <T> readStream(file: File, decode: (java.io.InputStream) -> T): T? = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext null
        file.inputStream().buffered().use { input ->
            try {
                decode(input)
            } catch (e: java.io.IOException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Writes [file] through [encode] as a stream, atomically (a temp file, then a rename). Best effort. */
    suspend fun writeStream(file: File, encode: (java.io.OutputStream) -> Unit): Unit = withContext(Dispatchers.IO) {
        try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().buffered().use { encode(it) }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Best-effort cache: a failed write just means a refetch later.
        }
    }
}
