package com.parachord.shared.car

import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.FuzzyMatch
import com.parachord.shared.resolver.creditedRawNames
import com.parachord.shared.resolver.normalizeAlbumTitle
import com.parachord.shared.resolver.normalizeStr

/** Minimum fuzzy score required for the unstructured [CarVoiceRequest.Words] fallback. */
internal const val VOICE_RELEVANCE_FLOOR = 0.72

/**
 * Bounded STT-tolerant comparison for normalized names:
 * - length <= 4: exact only (avoids short-word collisions like "Muse" vs "Fuse")
 * - length 5..7: Levenshtein distance <= 1
 * - length >= 8: Levenshtein distance <= 2 and similarity >= 0.80
 */
internal fun voiceNamesMatch(spoken: String, candidate: String): Boolean {
    val a = normalizeStr(spoken)
    val b = normalizeStr(candidate)
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true
    val maxLen = maxOf(a.length, b.length)
    val minLen = minOf(a.length, b.length)
    if (maxLen <= 4 || minLen <= 3) return false
    val dist = FuzzyMatch.levenshtein(a, b)
    return when {
        maxLen <= 7 -> dist <= 1
        else -> dist <= 2 && (1.0 - dist.toDouble() / maxLen) >= 0.80
    }
}

/**
 * Compares album titles after stripping deluxe/remaster/edition suffixes via
 * [normalizeAlbumTitle], falling back to bounded Levenshtein tolerance.
 */
internal fun voiceAlbumTitlesMatch(spoken: String, candidate: String): Boolean {
    val a = normalizeAlbumTitle(spoken)
    val b = normalizeAlbumTitle(candidate)
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true
    val maxLen = maxOf(a.length, b.length)
    val minLen = minOf(a.length, b.length)
    if (maxLen <= 4 || minLen <= 3) return false
    val dist = FuzzyMatch.levenshtein(a, b)
    return when {
        maxLen <= 7 -> dist <= 1
        else -> dist <= 2 && (1.0 - dist.toDouble() / maxLen) >= 0.80
    }
}

private val LEADING_THE = Regex("""^the\s+""", RegexOption.IGNORE_CASE)

private fun stripLeadingThe(name: String): String {
    val trimmed = name.trim()
    val stripped = trimmed.replace(LEADING_THE, "").trim()
    return if (stripped.isEmpty() || stripped.equals("the", ignoreCase = true)) trimmed else stripped
}

private fun voiceArtistSegmentMatch(spoken: String, candidate: String): Boolean =
    voiceNamesMatch(spoken, candidate) ||
        voiceNamesMatch(stripLeadingThe(spoken), stripLeadingThe(candidate))

/**
 * True when [spoken] matches [candidate] as a whole normalized name (with STT
 * tolerance and optional leading "The " article) or matches credited artist
 * segments via [creditedRawNames]. Avoids bare substring containment so short
 * words ("Me") don't match "Me'Kayla" and "Metallica" doesn't match cover-band
 * suffixes like "Metallica (First to Eleven Stems)".
 */
internal fun voiceArtistsMatch(spoken: String, candidate: String): Boolean {
    if (spoken.isBlank() || candidate.isBlank()) return false
    if (voiceArtistSegmentMatch(spoken, candidate)) return true
    val candSegments = creditedRawNames(candidate)
    if (candSegments.any { voiceArtistSegmentMatch(spoken, it) }) return true
    val spokenSegments = creditedRawNames(spoken)
    return spokenSegments.size > 1 && candSegments.isNotEmpty() &&
        spokenSegments.all { sp -> candSegments.any { cand -> voiceArtistSegmentMatch(sp, cand) } }
}

/**
 * Prevents a short track title (e.g. "Lonely") from matching a much longer spoken
 * phrase (e.g. "lonely people with power") during relaxed track selection.
 */
internal fun isReasonableSubstringTrack(targetTitle: String, candidateTitle: String): Boolean {
    val target = normalizeStr(targetTitle)
    val candidate = normalizeStr(candidateTitle)
    if (target.isEmpty() || candidate.isEmpty()) return false
    if (target == candidate) return true
    if (voiceNamesMatch(targetTitle, candidateTitle)) return true
    if (target.contains(candidate) && candidate.length.toDouble() / target.length < 0.75) return false
    return true
}

private val NON_STUDIO_TYPES = setOf("live", "compilation", "soundtrack", "remix", "dj-mix", "mixtape/street", "demo", "interview", "spokenword")

/**
 * Title markers used by catalogs (notably iTunes Search, which sets
 * `collectionType = "Album"` on all releases) for EPs, singles, and live albums.
 * Allows optional trailing bracketed edition tags (e.g. `- EP (Explicit)`, `(Live) [Deluxe]`).
 */
private val NON_STUDIO_TITLE = Regex(
    """(?:(?:\s*[-–—]\s*(?:ep|single|live(?:\s+(?:at|in|from|on)\b[^(\[]*)?)|\s*[(\[]\s*(?:ep|single|live(?:\b[^)\]]*)?)\s*[)\]])(?:\s*[(\[][^)\]]*[)\]])*$|^live\s+(?:at|in|from|on)\b)""",
    RegexOption.IGNORE_CASE,
)

/**
 * Picks an album for [hints] (`NEWEST`, `OLDEST`, or `releaseYearStart..releaseYearEnd`)
 * among [albums] filtered by [artist] (when non-null). Prefers studio albums
 * (non-live/non-compilation [AlbumSearchResult.secondaryTypes] and without
 * EP/Single/Live title markers) with a valid year.
 */
internal fun pickAlbumByHints(
    albums: List<AlbumSearchResult>,
    artist: String?,
    hints: CarVoiceHints,
): AlbumSearchResult? {
    val byArtist = if (artist.isNullOrBlank()) {
        albums
    } else {
        albums.filter { voiceArtistsMatch(artist, it.artist) }
    }
    if (byArtist.isEmpty()) return null

    val yearStart = hints.releaseYearStart
    val yearEnd = hints.releaseYearEnd ?: yearStart
    val yearFiltered = if (yearStart != null && yearEnd != null) {
        byArtist.filter { it.year != null && it.year in yearStart..yearEnd }
    } else {
        byArtist
    }
    if (yearStart != null && yearFiltered.isEmpty()) return null

    val studio = yearFiltered.filter { album ->
        val primaryOk = album.releaseType == null || album.releaseType.equals("album", ignoreCase = true)
        val secondaryOk = album.secondaryTypes.none { it.lowercase() in NON_STUDIO_TYPES }
        val titleOk = !NON_STUDIO_TITLE.containsMatchIn(album.title.trim())
        primaryOk && secondaryOk && titleOk
    }
    val pool = studio.ifEmpty { yearFiltered }
    val dated = pool.filter { it.year != null && it.year > 0 }
    if (dated.isEmpty()) {
        return if (yearStart != null) pool.firstOrNull() else null
    }
    return when (hints.sortOrder) {
        VoiceSortOrder.OLDEST -> dated.minByOrNull { it.year!! }
        VoiceSortOrder.NEWEST -> dated.maxByOrNull { it.year!! }
        else -> dated.maxByOrNull { it.score ?: 0 }
    }
}
