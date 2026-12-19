package com.parachord.shared.resolver

import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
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
 * - **One object** is a one-item list: it goes through the same tiers, so a
 *   plug-in that picked does not thereby get its answer trusted — `resolvePicks`
 *   means "choose among your own results" (SoundCloud skipping a podcast,
 *   Bandcamp skipping a buy-only row), never "whatever you return plays". A fan
 *   upload credited to "some_uploader" does not play as the artist's track. Its
 *   order decides nothing, since there is nothing to order. (Desktop's rule,
 *   settled on parachord#1730; gating it here rather than downstream keeps a
 *   single answer and a one-item list picking identically.)
 * - **A list** is ranked with [selectBestMatch] — the one matcher every other
 *   app-side pick uses, so its tiers are the platform's gate (a joint credit
 *   counts as the same artist, [sameArtistCredit]), the album breaks a tie
 *   ([normalizeAlbumTitle]), and the plug-in's own order is the tie-break among
 *   hits the scorer cannot separate, so a service's relevance still counts.
 * - **An empty list** is a definite no match. An entry that isn't an object is
 *   skipped, never fatal. Anything that isn't JSON, or isn't a track shape, is a
 *   miss: a plug-in that failed must have thrown instead (see
 *   [com.parachord.shared.resolver.ResolverRuntime]).
 *
 * Returns the chosen candidate's own JSON, so the caller's id and URL extraction
 * (`pluginTrackId`, `pluginServiceUrl`, `pluginBandcampTrackId`, `validateIsrc`,
 * …) runs on it. A chosen candidate the caller can't turn into a source is a
 * miss, as it always was.
 *
 * Desktop's `sync-providers/resolve-answer.js`, byte for byte in behaviour: it is
 * the reference both hosts are written against.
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
        is JsonArray -> pickFromAnswer(element, targetTitle, targetArtist, targetAlbum, targetIsrc, targetMbid)
        is JsonObject -> pickFromAnswer(
            JsonArray(listOf(element)), targetTitle, targetArtist, targetAlbum, targetIsrc, targetMbid,
        )
        else -> null
    }
}

/**
 * The tiers over the answer's candidates, which is [selectBestMatch]'s order —
 * identity, the exact names (a joint credit is the same artist), containment,
 * the album breaking ties, then the answer's own order. A one-object answer is a
 * one-item list here, so it gets exactly the same check.
 */
private fun pickFromAnswer(
    answer: JsonArray,
    targetTitle: String?,
    targetArtist: String?,
    targetAlbum: String?,
    targetIsrc: String?,
    targetMbid: String?,
): String? {
    // Without both names there is nothing to rank by, and an answer the app
    // can't check is not a track.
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

/** A resolve that took longer than this isn't followed by a [confirmPick] (desktop's `CONFIRM_START_BY_MS`). */
const val CONFIRM_START_BY_MS = 5_000L

/** How long a plug-in's `confirmSources` may take (desktop's `CONFIRM_BUDGET_MS`). */
const val CONFIRM_BUDGET_MS = 3_000L

/**
 * [pickJson], the one candidate [pickResolveAnswer] chose, after its plug-in had
 * a chance to check it (#1007, desktop parachord#1740). A service's search can't
 * always say what its track page does (Bandcamp's doesn't say a track is
 * buy-only), and checking every result would be a request each, so the app picks
 * first and the plug-in confirms that one.
 *
 * [ask] is the plug-in's optional `confirmSources(tracks, config)`, handed a list
 * holding only the pick, as JSON; null when the plug-in has none. The answer's
 * first entry is laid over the pick (`{ ...pick, ...answer[0] }`), so it adds or
 * corrects fields and loses none. It never chooses another candidate.
 *
 * **A check that fails changes nothing.** No `confirmSources`, a throw, no answer
 * in [CONFIRM_BUDGET_MS], an answer that isn't a list, is empty or doesn't start
 * with an object, or one that leaves the track unreadable ([readable]): the pick
 * stands as it was. It is never a miss, and never a resolver that couldn't
 * answer (#566). Not started when the resolve took over [CONFIRM_START_BY_MS].
 */
suspend fun confirmPick(
    pickJson: String,
    resolveTookMs: Long,
    readable: (String) -> Boolean = { true },
    ask: suspend (tracksJson: String) -> String?,
): String {
    if (resolveTookMs > CONFIRM_START_BY_MS) return pickJson
    return try {
        val answer = withTimeoutOrNull(CONFIRM_BUDGET_MS) { ask("[$pickJson]") }
        mergeConfirmedPick(pickJson, answer).takeIf { it == pickJson || readable(it) } ?: pickJson
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The type only: a plug-in's message can carry a URL.
        Log.w("ResolveAnswer", "confirmSources failed, keeping the pick: ${e::class.simpleName}")
        pickJson
    }
}

/** [pickJson] with the first entry of a `confirmSources` [answerJson] laid over it; [pickJson] itself when there is none. */
internal fun mergeConfirmedPick(pickJson: String, answerJson: String?): String {
    if (answerJson.isNullOrBlank()) return pickJson
    val pick = parseOrNull(pickJson) as? JsonObject ?: return pickJson
    val confirmed = (parseOrNull(answerJson) as? JsonArray)?.firstOrNull() as? JsonObject ?: return pickJson
    return JsonObject(pick + confirmed).toString()
}

private fun parseOrNull(text: String) = runCatching { Json.parseToJsonElement(text) }.getOrNull()

/** A string field of a plug-in's track, or null when it is absent, empty or not a string. */
private fun pluginString(obj: JsonObject, key: String): String? =
    (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
