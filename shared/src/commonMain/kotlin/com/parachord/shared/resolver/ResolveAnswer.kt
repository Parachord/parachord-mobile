package com.parachord.shared.resolver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Which track, if any, a plug-in's `resolve` answer is (mobile #719, desktop
 * parachord#1258 step 1).
 *
 * A plug-in is moving from returning one track to returning its service's
 * results as an **unfiltered list**, and the app picks — an `.axe` function
 * can't import the shared scorer, so each plug-in carrying its own copy of the
 * matching rules is how those copies drift. Until every plug-in has switched,
 * both shapes arrive on this one call, so every `.axe` resolve goes through this
 * function and the pick lives in one place instead of being re-decided per
 * resolver runtime.
 *
 * - **One object** is a plug-in that picked itself, so it is used as it is. That
 *   keeps `capabilities.resolvePicks` working (SoundCloud's own upload rule,
 *   which beats the shared one: a podcast by "Ramones of the Day" matched a
 *   Ramones song through the shared matcher) and keeps a single-object answer
 *   backwards compatible. It is still checked downstream: the coordinator
 *   re-scores every source against the target ([scoreConfidence]) and the 0.60
 *   floor drops a wrong song, and the identity tier keeps a rip whose ISRC or
 *   recording MBID agrees with the target.
 * - **A list** is ranked with [selectBestMatch] — the one matcher every other
 *   app-side pick uses, so its tiers are the platform's gate, the album breaks a
 *   tie ([normalizeAlbumTitle]), and the plug-in's own order is the tie-break
 *   among hits the scorer cannot separate, so a service's relevance still counts.
 * - **An empty list** is a definite no match. An entry that isn't an object is
 *   skipped, never fatal. Anything that isn't JSON, or isn't a track shape, is a
 *   miss: a plug-in that failed must have thrown instead (see
 *   [com.parachord.shared.resolver.ResolverRuntime]).
 *
 * Returns the chosen candidate's own JSON, so the caller's id and URL extraction
 * (`pluginTrackId`, `pluginServiceUrl`, `pluginBandcampTrackId`, `validateIsrc`,
 * …) runs on it exactly as it runs on a single-object answer today. A chosen
 * candidate the caller can't turn into a source is a miss, as it is for a single
 * answer.
 *
 * A port of desktop's `sync-providers/resolve-answer.js`, with one deliberate
 * difference: desktop ranks a single object as a one-item list (so the matcher
 * gates it), while here it is left alone — see above. Mobile re-scores every
 * source centrally instead ([ResolverGating.rescore]), which drops a wrong song
 * below the 0.60 floor, and a plug-in's `resolvePicks` choice survives.
 */
fun pickResolveAnswer(
    answerJson: String?,
    targetTitle: String?,
    targetArtist: String?,
    /** The album asked for: it breaks a tie between recordings that share artist and title. */
    targetAlbum: String? = null,
    targetIsrc: String? = null,
    targetMbid: String? = null,
): String? {
    if (answerJson.isNullOrBlank()) return null
    val element = runCatching { Json.parseToJsonElement(answerJson) }.getOrNull() ?: return null
    return when (element) {
        is JsonArray -> pickFromList(element, targetTitle, targetArtist, targetAlbum, targetIsrc, targetMbid)
        // A plug-in that picked: its answer is the track, unchanged.
        is JsonObject -> answerJson
        else -> null
    }
}

private fun pickFromList(
    answer: JsonArray,
    targetTitle: String?,
    targetArtist: String?,
    targetAlbum: String?,
    targetIsrc: String?,
    targetMbid: String?,
): String? {
    if (targetTitle.isNullOrBlank() || targetArtist.isNullOrBlank()) return null
    // An entry that isn't an object is skipped, not fatal: one malformed row
    // must not lose the answer's right track.
    val candidates = answer.mapNotNull { it as? JsonObject }
    if (candidates.isEmpty()) return null
    val best = selectBestMatch(
        candidates,
        targetTitle,
        targetArtist,
        titleOf = { pluginString(it, "title") },
        artistOf = { pluginString(it, "artist") },
        targetMbid = targetMbid,
        targetIsrc = targetIsrc,
        // `mbid` first, then `recordingMbid` — desktop's precedence in the runtimes.
        mbidOf = { pluginString(it, "mbid") ?: pluginString(it, "recordingMbid") },
        // Validated, so a malformed ISRC can't pick a track that would then be
        // floored for it.
        isrcOf = { validateIsrc(pluginString(it, "isrc")) },
        targetAlbum = targetAlbum,
        albumOf = { pluginString(it, "album") },
    ) ?: return null
    return best.toString()
}

/** A string field of a plug-in's track, or null when it is absent, empty or not a string. */
private fun pluginString(obj: JsonObject, key: String): String? =
    (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
