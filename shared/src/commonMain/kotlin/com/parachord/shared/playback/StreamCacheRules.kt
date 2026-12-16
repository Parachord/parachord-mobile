package com.parachord.shared.playback

/** How a play of a new stream is cached, from the probe's answer. */
enum class StreamCacheProbeKind {
    /** A 206 from 0 with a total: each request fetches its own byte range. */
    RANGED,

    /** A whole body with a Content-Length: one download from 0, served as it arrives. */
    SEQUENTIAL,

    /** No length (typically a server-side transcode): play the real URL, cache nothing. */
    DIRECT,
}

/** The probe's decision. [length] is the resource's total (RANGED) or body length (SEQUENTIAL); -1 for DIRECT. */
data class StreamCacheProbe(val kind: StreamCacheProbeKind, val length: Long)

/**
 * What to do with a piece fetch's response, asked at [requested]: drop [skip] bytes first,
 * write it to the cache only when [write], and when [refetchWhole] the response starts past
 * the request and can't serve it: fetch the piece again without a Range header.
 */
data class StreamCacheRangeCheck(val skip: Long, val write: Boolean, val refetchWhole: Boolean)

/**
 * The stream cache's pure HTTP decisions (#974). The platform loader (iOS
 * `StreamCacheLoader`) moves bytes; these rules decide what the server's answer means.
 */
object StreamCacheRules {

    /** Delays before the 1st, 2nd and 3rd retry of a fetch that hit a transient network error (~10 s in all). */
    private val RETRY_DELAYS_MS = longArrayOf(1_000L, 3_000L, 6_000L)

    /**
     * The probe (`GET` with `Range: bytes=0-`) decides the play's mode. [contentLength] is
     * the response's Content-Length, -1 when unknown.
     */
    fun probe(status: Int, contentRange: String?, contentLength: Long): StreamCacheProbe {
        if (status == 206) {
            val start = contentRangeStart(contentRange)
            val total = contentRangeTotal(contentRange)
            // A partial answer that doesn't start at 0 (or can't be read) can't be the file's start.
            if (start != 0L) return StreamCacheProbe(StreamCacheProbeKind.DIRECT, -1L)
            if (total != null) return StreamCacheProbe(StreamCacheProbeKind.RANGED, total)
        }
        if (status in 200..299 && contentLength > 0L) {
            return StreamCacheProbe(StreamCacheProbeKind.SEQUENTIAL, contentLength)
        }
        return StreamCacheProbe(StreamCacheProbeKind.DIRECT, -1L)
    }

    /** The first byte of a `Content-Range: bytes a-b/total` header, or null for `*`, a missing header or garbage. */
    fun contentRangeStart(header: String?): Long? {
        val range = rangePart(header) ?: return null
        val dash = range.indexOf('-')
        if (dash <= 0) return null
        val start = range.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = range.substring(dash + 1).trim().toLongOrNull() ?: return null
        return if (start >= 0L && end >= start) start else null
    }

    /** The total of a `Content-Range` header, or null for `*`, a missing total or garbage. */
    fun contentRangeTotal(header: String?): Long? {
        val h = header?.trim() ?: return null
        val slash = h.lastIndexOf('/')
        if (slash < 0) return null
        val total = h.substring(slash + 1).trim().toLongOrNull() ?: return null
        return if (total > 0L) total else null
    }

    /** A whole-file body is complete only when exactly the declared length arrived. */
    fun isComplete(arrived: Long, declared: Long): Boolean = declared > 0L && arrived == declared

    /**
     * Checks a piece fetch's response against the offset it asked for. A 2xx that isn't 206
     * (the server ignored Range) is the whole body from 0: skip to the offset, then write.
     * A 206 that starts at the offset is written; one that starts before it is skipped to the
     * offset but not written; one that starts after it can't serve the request. A 206 whose
     * start can't be read is served as if aligned, but not written.
     */
    fun checkRange(status: Int, contentRange: String?, requested: Long): StreamCacheRangeCheck {
        if (status != 206) return StreamCacheRangeCheck(skip = requested, write = true, refetchWhole = false)
        val start = contentRangeStart(contentRange)
            ?: return StreamCacheRangeCheck(skip = 0L, write = false, refetchWhole = false)
        return when {
            start == requested -> StreamCacheRangeCheck(0L, write = true, refetchWhole = false)
            start < requested -> StreamCacheRangeCheck(requested - start, write = false, refetchWhole = false)
            else -> StreamCacheRangeCheck(0L, write = false, refetchWhole = true)
        }
    }

    /** The wait before retry number [attempt] (0-based) after a transient network error, or -1 to give up. */
    fun retryDelayMs(attempt: Int): Long = RETRY_DELAYS_MS.getOrNull(attempt) ?: -1L

    private fun rangePart(header: String?): String? {
        val h = header?.trim() ?: return null
        val unit = h.indexOf(' ')
        val body = if (unit >= 0) h.substring(unit + 1) else h
        val slash = body.indexOf('/')
        return (if (slash >= 0) body.substring(0, slash) else body).trim().ifEmpty { null }
    }
}
