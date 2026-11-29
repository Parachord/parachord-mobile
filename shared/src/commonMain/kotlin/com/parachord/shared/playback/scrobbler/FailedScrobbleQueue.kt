package com.parachord.shared.playback.scrobbler

import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * One listen a scrobbler didn't take, kept for a later retry (#718). Only the
 * track's identity, never the whole track (desktop's `_queuedTrackFor`).
 * [timestamp] is the listen's start in the unit the scrobblers get (seconds).
 */
@Serializable
data class QueuedScrobble(
    val scrobblerId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val recordingMbid: String? = null,
    val releaseMbid: String? = null,
    val artistMbids: List<String> = emptyList(),
    val isrc: String? = null,
    val timestamp: Long,
    val error: String? = null,
    val attempts: Int = 1,
    val queuedAt: Long,
)

/**
 * The failed-scrobble queue every scrobbler shares (#718), a port of desktop's
 * `scrobbler-loader.js` (`_queueFailedScrobble` / `_retryFailedScrobbles`):
 * - at most [MAX_ITEMS] items, the oldest dropped;
 * - an item queued [MAX_AGE_MS] ago or more is dropped without sending;
 * - an item is dropped once it has failed [MAX_ATTEMPTS] times (the failure that
 *   queued it counts as the first);
 * - a [ScrobbleSubmitException] with `holds = true` (a rejected sign-in, a refused
 *   key) keeps the item without counting an attempt and stops that scrobbler's
 *   pass;
 * - a scrobbler that isn't enabled, or isn't known, keeps its items.
 *
 * Every read-change-write runs under one [Mutex], so an add can't write over a
 * retry and two retries can't send one listen twice. A retry calls
 * [Scrobbler.submitScrobble] directly, so its own successes never start another
 * pass. Stored as a JSON list through [load] / [save] (KvStore key [KV_KEY] on
 * both apps); a stored value that doesn't parse is an empty queue.
 */
class FailedScrobbleQueue(
    private val load: suspend () -> String?,
    private val save: suspend (String) -> Unit,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    companion object {
        const val KV_KEY = "scrobble_failed_queue"
        const val MAX_ITEMS = 500
        const val MAX_ATTEMPTS = 10
        const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
        private const val TAG = "FailedScrobbleQueue"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val serializer = ListSerializer(QueuedScrobble.serializer())
    }

    private val mutex = Mutex()

    private suspend fun read(): List<QueuedScrobble> {
        val raw = try { load() } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        } ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString(serializer, raw)
        } catch (e: Exception) {
            Log.w(TAG, "Stored queue didn't parse; starting empty")
            emptyList()
        }
    }

    private suspend fun write(items: List<QueuedScrobble>) {
        save(json.encodeToString(serializer, items))
    }

    /** Queue [track]'s listen for [scrobblerId]. */
    suspend fun add(scrobblerId: String, track: Track, timestamp: Long, durationMs: Long?, error: String?) {
        mutex.withLock {
            val item = QueuedScrobble(
                scrobblerId = scrobblerId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = durationMs,
                recordingMbid = track.recordingMbid,
                releaseMbid = track.releaseMbid,
                artistMbids = listOfNotNull(track.artistMbid?.takeIf { it.isNotBlank() }),
                isrc = track.isrc,
                timestamp = timestamp,
                error = error,
                attempts = 1,
                queuedAt = nowMs(),
            )
            val queue = read() + item
            write(if (queue.size > MAX_ITEMS) queue.takeLast(MAX_ITEMS) else queue)
            Log.d(TAG, "Queued a failed scrobble for $scrobblerId")
        }
    }

    /** How many items are queued, for [scrobblerId] or for every scrobbler. */
    suspend fun count(scrobblerId: String? = null): Int = mutex.withLock {
        val queue = read()
        if (scrobblerId == null) queue.size else queue.count { it.scrobblerId == scrobblerId }
    }

    /**
     * Send the queued items, oldest first, for [only] or every scrobbler. Returns
     * how many were sent. Another scrobbler's items, on a pass for [only], are
     * left as they are (an expired one is still dropped, as on desktop).
     */
    suspend fun retry(scrobblers: Map<String, Scrobbler>, only: String? = null): Int = mutex.withLock {
        val queue = read()
        if (queue.isEmpty()) return@withLock 0
        if (only != null && queue.none { it.scrobblerId == only }) return@withLock 0

        val enabled = mutableMapOf<String, Boolean>()
        for (item in queue) {
            if (only != null && item.scrobblerId != only) continue
            if (item.scrobblerId in enabled) continue
            val scrobbler = scrobblers[item.scrobblerId]
            enabled[item.scrobblerId] = scrobbler != null && try {
                scrobbler.isEnabled()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            }
        }

        val now = nowMs()
        val remaining = mutableListOf<QueuedScrobble>()
        val held = mutableSetOf<String>()
        var sent = 0
        for (item in queue) {
            if (now - item.queuedAt >= MAX_AGE_MS) continue
            if (only != null && item.scrobblerId != only) { remaining += item; continue }
            val scrobbler = scrobblers[item.scrobblerId]
            if (scrobbler == null || enabled[item.scrobblerId] != true || item.scrobblerId in held) {
                remaining += item
                continue
            }
            try {
                scrobbler.submitScrobble(item.toTrack(), item.timestamp, item.durationMs)
                sent++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ScrobbleSubmitException && e.holds) {
                    held += item.scrobblerId
                    remaining += item
                    continue
                }
                val tried = item.copy(attempts = item.attempts + 1, error = e.message)
                if (tried.attempts < MAX_ATTEMPTS) remaining += tried
            }
        }
        write(remaining)
        if (sent > 0) Log.d(TAG, "Sent $sent queued scrobble(s)${only?.let { " for $it" } ?: ""}")
        sent
    }
}

/** A minimal track for re-sending a queued listen. */
internal fun QueuedScrobble.toTrack(): Track = Track(
    id = "queued-scrobble:$title|$artist",
    title = title,
    artist = artist,
    album = album,
    duration = durationMs,
    recordingMbid = recordingMbid,
    releaseMbid = releaseMbid,
    artistMbid = artistMbids.firstOrNull(),
    isrc = isrc,
)
