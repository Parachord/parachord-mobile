package com.parachord.shared.playback

/**
 * Shared rules, presets, cache-key normalization, and UI copy for ExoPlayer
 * stream caching (Android).
 *
 * Stream caching is opt-in (disabled by default) and currently supported only
 * for Subsonic (`subsonic`) and Amazon Music (`amazonmusic`). Local files,
 * external players, and direct streams are excluded.
 */
enum class PlaybackCacheLimitPreset(val bytes: Long, val label: String) {
    MB_100(100L * BYTES_PER_MIB, "100 MB"),
    MB_250(250L * BYTES_PER_MIB, "250 MB"),
    MB_500(500L * BYTES_PER_MIB, "500 MB"),
    GB_1(1024L * BYTES_PER_MIB, "1 GB"),
    GB_2(2048L * BYTES_PER_MIB, "2 GB");

    companion object {
        val DEFAULT: PlaybackCacheLimitPreset = MB_250
        val ORDERED: List<PlaybackCacheLimitPreset> = listOf(MB_100, MB_250, MB_500, GB_1, GB_2)

        /** Maps any stored byte value to the matching preset, defaulting to [DEFAULT]. */
        fun fromBytes(bytes: Long?): PlaybackCacheLimitPreset {
            if (bytes == null || bytes <= 0L) return DEFAULT
            return ORDERED.firstOrNull { it.bytes == bytes }
                ?: ORDERED.minBy { preset -> kotlin.math.abs(preset.bytes - bytes) }
        }

        fun normalizeBytes(bytes: Long?): Long = fromBytes(bytes).bytes
    }
}

private const val BYTES_PER_KIB = 1024L
private const val BYTES_PER_MIB = 1024L * 1024L
private const val BYTES_PER_GIB = 1024L * 1024L * 1024L

data class PlaybackCacheSettings(
    val enabled: Boolean = DEFAULT_EXOPLAYER_CACHE_ENABLED,
    val maxBytes: Long = PlaybackCacheLimitPreset.DEFAULT.bytes,
)

const val DEFAULT_EXOPLAYER_CACHE_ENABLED: Boolean = false

/**
 * Pure cacheability and stable cache-key rules for supported stream resolvers.
 *
 * Subsonic stream URLs include a per-call random salt (`s`) and MD5 token (`t`),
 * and Amazon Music CDN / S3 URLs include ephemeral signing parameters
 * (`Expires`, `Signature`, `Key-Pair-Id`, `X-Amz-*`, etc.). Stripping auth and
 * signature query parameters keeps cache keys stable across plays without
 * writing credentials into the cache index.
 */
object PlaybackCacheRules {
    const val SUBSONIC_RESOLVER_ID = "subsonic"
    const val AMAZON_RESOLVER_ID = "amazonmusic"

    val SUPPORTED_RESOLVERS: Set<String> = setOf(SUBSONIC_RESOLVER_ID, AMAZON_RESOLVER_ID)

    const val SUBSONIC_KEY_PREFIX = "pcache:subsonic:"
    const val AMAZON_STREAM_KEY_PREFIX = "pcache:amazonmusic:stream:"
    const val AMAZON_DASH_KEY_PREFIX = "pcache:amazonmusic:dash:"

    private val SUBSONIC_AUTH_PARAMS: Set<String> = setOf(
        "u", "t", "s", "p", "v", "c", "token", "apikey", "api_key", "password",
    )

    private val AMAZON_EPHEMERAL_PARAMS: Set<String> = setOf(
        "expires", "signature", "key-pair-id", "policy", "token", "sig",
        "hdnts", "auth", "st", "e", "ts", "awsaccesskeyid", "access_token",
        "r",
    )

    fun isResolverSupported(resolverId: String?): Boolean =
        resolverId?.lowercase() in SUPPORTED_RESOLVERS

    fun isSupportedCacheKey(cacheKey: String?): Boolean {
        if (cacheKey.isNullOrBlank()) return false
        return cacheKey.startsWith(SUBSONIC_KEY_PREFIX) ||
            cacheKey.startsWith(AMAZON_STREAM_KEY_PREFIX) ||
            cacheKey.startsWith(AMAZON_DASH_KEY_PREFIX)
    }

    /**
     * Dispatches to the appropriate resolver-specific key normalizer, or returns
     * `null` for unsupported resolvers so they are never written to cache.
     */
    fun buildStreamCacheKey(resolverId: String?, url: String, trackId: String? = null): String? =
        when (resolverId?.lowercase()) {
            SUBSONIC_RESOLVER_ID -> buildSubsonicCacheKey(url, trackId)
            AMAZON_RESOLVER_ID -> buildAmazonStreamCacheKey(url)
            else -> null
        }

    /**
     * Stable cache key for a Subsonic `getStreamUrl` response, omitting user/salt/token
     * credentials while preserving server host/path, track id, and bitrate/format params.
     */
    fun buildSubsonicCacheKey(url: String, trackId: String? = null): String {
        val cleanTrackId = trackId?.trim()?.takeIf { it.isNotEmpty() }
        val normalized = normalizeUrl(url) { key -> key !in SUBSONIC_AUTH_PARAMS }
        val withTrackId = if (cleanTrackId != null && !hasQueryParam(normalized, "id")) {
            val separator = if ('?' in normalized) '&' else '?'
            "$normalized${separator}id=$cleanTrackId"
        } else {
            normalized
        }
        return "$SUBSONIC_KEY_PREFIX$withTrackId"
    }

    /** Stable cache key for an Amazon Music plain stream (`getStreamUrl` purchase fallback). */
    fun buildAmazonStreamCacheKey(url: String): String {
        val normalized = normalizeUrl(url) { key -> !isAmazonEphemeralParam(key) }
        return "$AMAZON_STREAM_KEY_PREFIX$normalized"
    }

    /** Stable cache key for an Amazon Music DASH segment / resource URL. */
    fun buildAmazonDashSegmentCacheKey(url: String): String {
        val normalized = normalizeUrl(url) { key -> !isAmazonEphemeralParam(key) }
        return "$AMAZON_DASH_KEY_PREFIX$normalized"
    }

    /** Defensive fallback sanitizer if a [DataSpec] ever reaches cache without `customCacheKey`. */
    fun sanitizeFallbackKey(url: String): String =
        normalizeUrl(url) { key -> key !in SUBSONIC_AUTH_PARAMS && !isAmazonEphemeralParam(key) }

    private fun isAmazonEphemeralParam(lowerKey: String): Boolean =
        lowerKey in AMAZON_EPHEMERAL_PARAMS || lowerKey.startsWith("x-amz-")

    private fun hasQueryParam(url: String, paramName: String): Boolean {
        val query = url.substringAfter('?', missingDelimiterValue = "")
        if (query.isEmpty()) return false
        return query.split('&').any { part ->
            part.substringBefore('=').equals(paramName, ignoreCase = true)
        }
    }

    private fun normalizeUrl(url: String, keepParam: (String) -> Boolean): String {
        val withoutFragment = url.substringBefore('#').trim()
        val queryStart = withoutFragment.indexOf('?')
        val baseRaw = if (queryStart >= 0) withoutFragment.substring(0, queryStart) else withoutFragment
        val queryRaw = if (queryStart >= 0) withoutFragment.substring(queryStart + 1) else ""

        val base = normalizeBaseUrl(baseRaw)
        if (queryRaw.isEmpty()) return base

        val kept = queryRaw.split('&')
            .filter { it.isNotEmpty() }
            .filter { part ->
                val key = part.substringBefore('=').lowercase()
                key.isNotEmpty() && keepParam(key)
            }
            .sorted()

        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    private fun normalizeBaseUrl(base: String): String {
        val schemeEnd = base.indexOf("://")
        if (schemeEnd <= 0) return base
        val authorityStart = schemeEnd + 3
        val pathStart = base.indexOf('/', startIndex = authorityStart)
        val scheme = base.substring(0, authorityStart).lowercase()
        val authority = if (pathStart >= 0) {
            base.substring(authorityStart, pathStart)
        } else {
            base.substring(authorityStart)
        }
        // Never include inline HTTP Basic credentials (user:pass@host) in cache keys.
        val hostPort = authority.substringAfterLast('@').lowercase()
        val path = if (pathStart >= 0) base.substring(pathStart) else ""
        return scheme + hostPort + path
    }
}

/** User-facing copy for Settings -> General -> Stream Cache (DESIGN_SYSTEM-compliant). */
object PlaybackCacheCopy {
    const val SECTION_TITLE = "Stream Cache"
    const val DESCRIPTION =
        "Store streamed tracks on this device so replays and seeks use less data. " +
            "Not supported for all services \u2014 currently only Subsonic and Amazon Music are cached."
    const val ENABLE_LABEL = "Enable stream cache"
    const val ENABLE_HINT = "Cache audio in temporary app storage"
    const val SIZE_LIMIT_TITLE = "Maximum cache size"
    const val USAGE_TITLE = "Cache usage"
    const val CLEAR_ACTION = "Clear"
    const val CLEARED_TOAST = "Stream cache cleared"

    fun usageSummary(usedBytes: Long, maxBytes: Long): String =
        "${formatBytes(usedBytes)} of ${PlaybackCacheLimitPreset.fromBytes(maxBytes).label}"

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        if (bytes < BYTES_PER_MIB) {
            val kb = (bytes / BYTES_PER_KIB).coerceAtLeast(1L)
            return "$kb KB"
        }
        if (bytes < BYTES_PER_GIB) {
            val tenths = (bytes * 10L) / BYTES_PER_MIB
            val whole = tenths / 10L
            val frac = tenths % 10L
            return if (frac == 0L) "$whole MB" else "$whole.$frac MB"
        }
        val hundredths = (bytes * 100L) / BYTES_PER_GIB
        val whole = hundredths / 100L
        val frac = hundredths % 100L
        return if (frac == 0L) {
            "$whole GB"
        } else {
            val padded = if (frac < 10L) "0$frac" else "$frac"
            val trimmed = padded.trimEnd('0')
            "$whole.$trimmed GB"
        }
    }
}
