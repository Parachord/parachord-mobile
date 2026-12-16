package com.parachord.shared.playback

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** How a server delivers a stream: honors byte ranges, or only whole-file. */
enum class StreamCacheMode { RANGED, SEQUENTIAL }

/** Half-open byte span [start, end). */
@Serializable
data class ByteSpan(val start: Long, val end: Long)

@Serializable
data class StreamCacheEntry(
    val totalLength: Long? = null,
    val contentType: String? = null,
    val mode: StreamCacheMode? = null,
    /** SEQUENTIAL only: true once the whole body arrived. */
    val complete: Boolean = false,
    /** Sorted and merged. */
    val spans: List<ByteSpan> = emptyList(),
    val lastUsed: Long = 0L,
)

/** One piece of a requested range: on disk or to fetch. */
data class StreamCachePiece(val start: Long, val end: Long, val onDisk: Boolean)

/**
 * Bookkeeping for the iOS stream cache: which byte spans of each cached track
 * are on disk, how a request splits into on-disk and to-fetch pieces, and which
 * entries to evict. Pure and not thread-safe; the owning store serializes access.
 */
class StreamCacheIndex(entries: Map<String, StreamCacheEntry> = emptyMap()) {
    private val map: MutableMap<String, StreamCacheEntry> = entries.toMutableMap()

    fun entry(key: String): StreamCacheEntry? = map[key]

    fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece> {
        if (length <= 0L) return emptyList()
        val e = map[key]
        var end = offset + length
        e?.totalLength?.let { end = minOf(end, it) }
        if (offset >= end) return emptyList()
        if (e == null || !isServable(key)) return listOf(StreamCachePiece(offset, end, false))

        val out = mutableListOf<StreamCachePiece>()
        var pos = offset
        for (s in e.spans) {
            if (s.end <= pos) continue
            if (s.start >= end) break
            if (s.start > pos) out += StreamCachePiece(pos, s.start, false)
            val to = minOf(s.end, end)
            out += StreamCachePiece(maxOf(s.start, pos), to, true)
            pos = to
            if (pos >= end) break
        }
        if (pos < end) out += StreamCachePiece(pos, end, false)
        return out
    }

    fun recordWritten(key: String, start: Long, end: Long) {
        if (end <= start) return
        val e = map[key] ?: StreamCacheEntry()
        map[key] = e.copy(spans = merge(e.spans, ByteSpan(start, end)))
    }

    fun setInfo(key: String, totalLength: Long?, contentType: String?, mode: StreamCacheMode) {
        val e = map[key] ?: StreamCacheEntry()
        map[key] = e.copy(
            totalLength = totalLength ?: e.totalLength,
            contentType = contentType ?: e.contentType,
            mode = mode,
        )
    }

    fun recordComplete(key: String, totalLength: Long, contentType: String?) {
        val e = map[key] ?: StreamCacheEntry()
        map[key] = e.copy(
            totalLength = totalLength,
            contentType = contentType ?: e.contentType,
            complete = true,
            spans = if (totalLength > 0L) merge(e.spans, ByteSpan(0, totalLength)) else e.spans,
        )
    }

    /** A SEQUENTIAL entry serves only once complete; any other needs at least one span. */
    fun isServable(key: String): Boolean {
        val e = map[key] ?: return false
        return if (e.mode == StreamCacheMode.SEQUENTIAL) e.complete else e.spans.isNotEmpty()
    }

    fun touch(key: String, now: Long) {
        val e = map[key] ?: return
        map[key] = e.copy(lastUsed = now)
    }

    /**
     * Keys to remove (oldest [StreamCacheEntry.lastUsed] first, skipping [active])
     * so [totalBytes] drops to [limitBytes] or less. Does not remove them.
     */
    fun evictionsFor(limitBytes: Long, active: Set<String>): List<String> {
        var total = totalBytes()
        if (total <= limitBytes) return emptyList()
        val out = mutableListOf<String>()
        for ((k, e) in map.entries.filter { it.key !in active }.sortedBy { it.value.lastUsed }) {
            if (total <= limitBytes) break
            out += k
            total -= size(e)
        }
        return out
    }

    fun remove(key: String) {
        map.remove(key)
    }

    fun clear() {
        map.clear()
    }

    fun totalBytes(): Long = map.values.sumOf { size(it) }

    fun keys(): Set<String> = map.keys.toSet()

    fun encode(): String = json.encodeToString(serializer, map)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val serializer = MapSerializer(String.serializer(), StreamCacheEntry.serializer())

        /** null or corrupt input gives an empty index. */
        fun decode(json: String?): StreamCacheIndex {
            if (json.isNullOrBlank()) return StreamCacheIndex()
            return try {
                StreamCacheIndex(this.json.decodeFromString(serializer, json))
            } catch (e: Exception) {
                StreamCacheIndex()
            }
        }

        private fun size(e: StreamCacheEntry): Long = e.spans.sumOf { it.end - it.start }

        private fun merge(spans: List<ByteSpan>, add: ByteSpan): List<ByteSpan> {
            val out = mutableListOf<ByteSpan>()
            var cur = add
            var placed = false
            for (s in spans) {
                when {
                    s.end < cur.start -> out += s
                    s.start > cur.end -> {
                        if (!placed) { out += cur; placed = true }
                        out += s
                    }
                    else -> cur = ByteSpan(minOf(s.start, cur.start), maxOf(s.end, cur.end))
                }
            }
            if (!placed) out += cur
            return out
        }
    }
}
