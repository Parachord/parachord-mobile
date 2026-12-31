package com.parachord.shared.resolver

import com.parachord.shared.library.lengthsFit
import kotlinx.serialization.Serializable

@Serializable
data class ResolverInfo(
    val id: String,
    val name: String,
    val version: String? = null,
    val enabled: Boolean = true,
)

@Serializable
data class ResolvedSource(
    val url: String,
    val sourceType: String,
    val resolver: String,
    val quality: Int? = null,
    val headers: Map<String, String>? = null,
    val spotifyUri: String? = null,
    val spotifyId: String? = null,
    val soundcloudId: String? = null,
    val soundcloudUrl: String? = null,
    val appleMusicId: String? = null,
    /**
     * Bandcamp's numeric track id, what its embed plays (#513). `bandcamp.axe`
     * search results carry it. Null on sources saved before this field, and on
     * `lookupUrl` results; then [com.parachord.shared.playback.BandcampEmbedResolver]
     * looks it up from the track's page.
     */
    val bandcampTrackId: String? = null,
    /**
     * A plugin resolver's own track id, by the `<resolverId>Id` convention of
     * the plugin track shape (`subsonicId`; plan PR parachord-mobile#664), the
     * way [pluginServiceUrl] reads `<resolverId>Url`. An `html5Stream` plugin's
     * result carries no URL at all — the stream URL is built at play time with
     * the saved config, because it bakes the server's auth token into the query —
     * so [com.parachord.android.resolver.AndroidResolverRuntime] keeps the result
     * by giving it the non-secret placeholder [pluginTrackUrl] and this id, and
     * the `html5Stream` engine hands both back to the plugin's `getStreamUrl`.
     * Never persisted anywhere with a credentialed URL attached.
     */
    val pluginTrackId: String? = null,
    /**
     * ISRC of the matched recording, when the resolver's response carries one
     * (Spotify `external_ids.isrc`, Apple Music catalog `attributes.isrc`, or an
     * `.axe` result's `isrc`). The service-agnostic supply side of the ISRC →
     * recording-MBID fallback: [com.parachord.shared.metadata.MbidEnrichmentService]
     * consumes this (via [com.parachord.shared.model.Track.isrc]) when the
     * ListenBrainz mapper is unavailable, looking it up through
     * MusicBrainz `/ws/2/isrc/{isrc}`. Resolvers without an ISRC leave it null.
     */
    val isrc: String? = null,
    /**
     * MusicBrainz recording MBID of the matched recording, when the resolver
     * knows it (a scanned local file's row, or an `.axe` result's `mbid` /
     * `recordingMbid`). Feeds the identity tier of [scoreConfidence] (#402):
     * the same recording MBID as the target is the same recording whatever the
     * title/artist strings say. Null when the resolver doesn't surface one.
     */
    val recordingMbid: String? = null,
    /** Match confidence from the resolver (0.0–1.0). Desktop defaults to 0.9 for successful resolves. */
    val confidence: Double? = null,
    /** Whether the resolver explicitly couldn't match this track. */
    val noMatch: Boolean = false,
    /**
     * Whether the service will play this track: false when the plug-in said it
     * can't be streamed (a buy-only Bandcamp track, #727, desktop
     * parachord#1740). Null when the plug-in didn't say, which plays. A buy-only
     * source is still a *found* one: kept in the cache, never a miss, never a
     * reason to ask its plug-in again. Read [purchaseOnly], not this.
     */
    val streamable: Boolean? = null,
    /** The title returned by the resolver's search result (for confidence scoring). */
    val matchedTitle: String? = null,
    /** The artist returned by the resolver's search result (for confidence scoring). */
    val matchedArtist: String? = null,
    /** Duration in ms from the resolver's result (for confidence scoring). */
    val matchedDurationMs: Long? = null,
    /**
     * Album/track artwork URL surfaced by the resolver, when available.
     *
     * Apple Music (via MusicKit JS or iTunes Search), Spotify, and Last.fm
     * all return artwork URLs alongside their track-search results. Without
     * this field, that data was discarded at the resolver boundary, forcing
     * [com.parachord.shared.metadata.ImageEnrichmentService.enrichPlaylistArt]
     * to RE-ASK metadata providers for art the resolver had moments earlier
     * — wasteful and a problem when those providers rate-limit (the
     * primary symptom is a hosted-XSPF playlist whose tracks resolve via
     * AM but whose mosaic still says "no art" because the cascade
     * fell through).
     *
     * Persisted onto `playlist_tracks.trackArtworkUrl` /
     * `tracks.artworkUrl` by [com.parachord.android.resolver.TrackResolverCache.backfillResolverIds]
     * when set, so the next render of the row displays it without any
     * additional network traffic.
     */
    val artworkUrl: String? = null,
    /**
     * A `capabilities.widevine` plugin's own result fields (string and number
     * values only, e.g. Amazon's `amazonAsin`), so the Widevine engine can hand
     * the plugin back the source record it gave, as desktop's `sources[id]` is
     * the plugin's result: the plugin digs its own identifier out of the track
     * (`getPlaybackManifest`). Non-secret by contract (a search result).
     * Null for every other resolver.
     */
    val pluginFields: Map<String, String>? = null,
    /**
     * True for a source made from a music-server plug-in's library listing
     * (#872, desktop's `fromLibrary`): shown in the Collection, never searched
     * for. The enrichment gate treats it like a local file, so a 50k-track
     * server never fires a search per track on every service.
     */
    val fromLibrary: Boolean = false,
) {
    /** The plug-in said this can't be streamed, only bought (#727): found, but never played from. */
    val purchaseOnly: Boolean get() = streamable == false
}

// ── Confidence Scoring ──────────────────────────────────────────────

/**
 * Unicode letters + numbers as a regex class body — desktop's `\p{L}\p{N}`.
 *
 * **`\p{N}` is spelled out as `\p{Nd}\p{Nl}\p{No}` because Kotlin/Native's regex
 * engine rejects `\p{N}`** ("PatternSyntaxException: No such character class";
 * the JVM accepts it). N is by definition the union of Nd ∪ Nl ∪ No, so the match
 * set is identical. Worse than a bad match: [NOT_LETTER_OR_DIGIT] is a top-level
 * val, and on Native a top-level initializer that throws poisons the WHOLE FILE
 * (`FileFailedToInitializeException`, a Kotlin `Error`), so every function here —
 * `scoreConfidence`, `validateIsrc`, … — would fail on iOS while every JVM test
 * stayed green. Use this constant anywhere you'd write `\p{N}` in shared code.
 */
internal const val LETTER_OR_NUMBER_CLASS = "\\p{L}\\p{Nd}\\p{Nl}\\p{No}"

private val COMBINING_MARKS = Regex("\\p{M}")
private val NOT_LETTER_OR_DIGIT = Regex("[^$LETTER_OR_NUMBER_CLASS]")

/**
 * Normalize a string for comparison. **Byte-aligned with desktop's
 * `normalizeStr`** (`sync-providers/confidence-scoring.js`, parachord#943):
 *
 *     lowercase → NFKD → strip combining marks (\p{M}) → keep only \p{L}\p{N}
 *
 * Keep that ORDER — it's what makes the output identical to desktop's. (Desktop's
 * track-slug helper lowercases after NFKD instead; that's a different function.)
 *
 * Unicode-aware on purpose (#404). The old `[^a-z0-9]` version deleted every
 * non-ASCII character, so a Cyrillic / CJK / Arabic title normalized to `""`,
 * [stringsMatch] rejected it, and [scoreConfidence] scored every search-resolved
 * non-Latin track 0.50 — below the 0.60 floor, so it could never resolve by
 * search. It also lost accented letters instead of folding them
 * ("Beyoncé" → "beyonc", now "beyonce").
 */
fun normalizeStr(s: String?): String = foldStr(s).replace(NOT_LETTER_OR_DIGIT, "")

/** The folding half of [normalizeStr], with punctuation and spaces still in place. */
internal fun foldStr(s: String?): String {
    if (s.isNullOrEmpty()) return ""
    return com.parachord.shared.platform.nfkd(s.lowercase()).replace(COMBINING_MARKS, "")
}

/**
 * Check if two normalized strings match via containment (either direction).
 * Matches the desktop's validateResolvedTrack() logic.
 */
private fun stringsMatch(a: String, b: String): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    return a.contains(b) || b.contains(a)
}

/**
 * What services join a multi-artist credit with. Runs on [foldStr] output, where
 * NFKD has already made a full-width "＆" or no-break space plain, so the literal
 * spaces hold (no `\s` or `\b`: JS and the JVM disagree on them outside ASCII).
 * The words need a space on both sides, so "Little Feat", "Malcolm X" and
 * "And One" stay whole. Byte-aligned with desktop's `ARTIST_CREDIT_JOIN`
 * (`sync-providers/confidence-scoring.js`, parachord#1253). `+`, `/`, `vs`, `with`
 * and `×` are deliberately not joins; change that on desktop first.
 */
private val ARTIST_CREDIT_JOIN = Regex(",|&| (?:and|x) | [(\\[]?(?:feat\\.?|ft\\.?|featuring) ")

/**
 * A credit in brackets at the very end of a title: "Song (feat. A)". Brackets are
 * required, since a bare "ft" can be part of the title. Runs on [foldStr] output.
 * Byte-aligned with desktop's `TRAILING_TITLE_CREDIT`.
 */
private val TRAILING_TITLE_CREDIT = Regex(" *[(\\[] *(?:feat|ft|featuring)[. ][^)\\]]*[)\\]] *$")

internal fun creditedRawNames(artist: String?): List<String> =
    foldStr(artist).split(ARTIST_CREDIT_JOIN).map { it.trim() }.filter { it.isNotEmpty() }

internal fun creditedNames(artist: String?): Set<String> =
    creditedRawNames(artist).map { normalizeStr(it) }.filter { it.isNotEmpty() }.toSet()

/**
 * Is this the same artist credit? Containment, or every credited name on one side
 * is credited on the other, in any order. Names compare whole, so "Simon &
 * Schuster" isn't "Simon & Garfunkel" and "Paul Simon" isn't either. Port of
 * desktop's `_artistsMatch`.
 */
internal fun artistsMatch(a: String?, b: String?): Boolean {
    if (stringsMatch(normalizeStr(a), normalizeStr(b))) return true
    val namesA = creditedNames(a)
    val namesB = creditedNames(b)
    return (namesA.isNotEmpty() && namesB.containsAll(namesA)) ||
        (namesB.isNotEmpty() && namesA.containsAll(namesB))
}

/**
 * Is this the *same* credit, however the joiner spells it? Both sides list the
 * same names: "Erykah Badu and The Alchemist" is "Erykah Badu, The Alchemist",
 * while "Erykah Badu" alone is not (it shares a name, which is containment's
 * business, not identity's). [selectBestMatch]'s exact tier uses this where it
 * would otherwise compare normalized strings, so a credit joined differently is
 * still the same artist's track and beats a solo or partial credit ranked above
 * it. Port of desktop's `sameArtistCredit` (`sync-providers/confidence-scoring.js`,
 * exported there for the same reason — parachord#1258 step 1 review).
 */
fun sameArtistCredit(a: String?, b: String?): Boolean {
    val namesA = creditedNames(a)
    val namesB = creditedNames(b)
    return namesA.isNotEmpty() && namesB.isNotEmpty() &&
        namesA.containsAll(namesB) && namesB.containsAll(namesA)
}

/**
 * Containment, or the same title once a trailing credit comes off both sides. The
 * second check is equality on purpose: containment would let "Hello (feat. A)"
 * reach "Hello Goodbye". Port of desktop's `_titlesMatch`.
 */
internal fun titlesMatch(a: String?, b: String?): Boolean {
    if (stringsMatch(normalizeStr(a), normalizeStr(b))) return true
    val bareA = normalizeStr(foldStr(a).replace(TRAILING_TITLE_CREDIT, ""))
    val bareB = normalizeStr(foldStr(b).replace(TRAILING_TITLE_CREDIT, ""))
    return bareA.isNotEmpty() && bareA == bareB
}

/**
 * [selectBestMatch]'s exact name tier: the same normalized title (a trailing remaster label on the
 * result ignored unless the request names one, [REMASTER_LABEL]) and the same artist *credit*,
 * however the joiner spells it ("Erykah Badu and The Alchemist" is the joint row, not the solo
 * "Erykah Badu" row containment would accept). Not another version, not a looser name match.
 */
fun isExactNameMatch(title: String?, artist: String?, targetTitle: String, targetArtist: String): Boolean {
    val nt = normalizeStr(targetTitle)
    val na = normalizeStr(targetArtist)
    if (nt.isEmpty() || na.isEmpty()) return false
    val shown = if (hasRemasterLabel(targetTitle)) title else withoutRemasterLabel(title)
    return normalizeStr(shown) == nt && (normalizeStr(artist) == na || sameArtistCredit(artist, targetArtist))
}

/**
 * Pick the best-matching result for a target track, in desktop `findBestMatch`'s
 * order: exact recording MBID, exact ISRC, exact normalized title + artist (a
 * trailing remaster label on the result ignored, [REMASTER_LABEL]), a name
 * match that isn't another version ([isOtherVersion]), then any name match.
 * Name matches use the SAME [titlesMatch] + [artistsMatch] gate [scoreConfidence]
 * uses, so a selected candidate is guaranteed to score 0.95
 * rather than 0.50. Returns null when nothing matches; callers decide whether
 * to fall back to the raw first result.
 *
 * **The album breaks a tie, never a gate** ([targetAlbum], desktop parachord#1258
 * step 1 / mobile #719). Two recordings of one song can share artist AND title
 * exactly — a studio cut and a live album's copy of it, neither tagged "(Live)"
 * — and both score 0.95, so the floor can't catch it and the plug-in's order
 * decided: Katatonia's "Leaders" played live from *Live Consternation* while
 * *The Great Cold Distance* sat on the same server. So every name tier ranks a
 * hit by its album ([albumOf], folded with [normalizeAlbumTitle]): the album
 * asked for first, a hit naming no album second (a plug-in that omits it
 * neither wins nor loses), one naming another album last — **never refused**, so
 * a library that tags "Great Cold Distance" for "The Great Cold Distance"
 * still resolves. Identity (MBID, ISRC) is untouched: identity beats album.
 *
 * Mirrors the desktop's `applemusic.axe` `matchFromResults`, but uses the
 * bidirectional validate gate (not desktop's one-directional `includes`) so a
 * target carrying extra words (e.g. "THE Tallest Man on Earth" vs the catalog's
 * "Tallest Man on Earth") still matches instead of falling through to a weaker
 * first result. Generic over the result type via field selectors so every
 * resolver tier (MusicKit, iTunes, AM catalog JSON, an `.axe` answer's list) can
 * share one matcher.
 */
fun <T> selectBestMatch(
    results: List<T>,
    targetTitle: String,
    targetArtist: String,
    titleOf: (T) -> String?,
    artistOf: (T) -> String?,
    /**
     * Identity tiers (#402 / #279), checked BEFORE any name comparison, in
     * desktop `findBestMatch`'s order (parachord#1056): an exact recording MBID,
     * then an exact ISRC. Both are definitive recording identity, immune to
     * title/artist formatting. Omitted (the defaults) = name matching only.
     */
    targetMbid: String? = null,
    targetIsrc: String? = null,
    mbidOf: (T) -> String? = { null },
    isrcOf: (T) -> String? = { null },
    /**
     * The album asked for, which breaks a tie between hits whose names match
     * exactly (see the KDoc above), and how to read a hit's own album. **Pass
     * both**: either alone is no tie-break — no target album, or no album to
     * read — so the results' own order stands.
     */
    targetAlbum: String? = null,
    albumOf: (T) -> String? = { null },
): T? {
    // Tier 1: exact recording MBID, trimmed + lower-cased on both sides, as
    // desktop's `pickTrackMatch` compares it: a service that upper-cases its tag
    // (or a caller that does) is still the same recording. An empty value on
    // either side is no id. [scoreConfidence] compares case-insensitively but
    // does NOT trim — desktop has the same asymmetry, so a padded MBID is picked
    // here and then scored by name; trim on both sides there first if that
    // matters.
    if (!targetMbid.isNullOrEmpty()) {
        val wanted = targetMbid.trim().lowercase()
        results.firstOrNull {
            val found = mbidOf(it)?.trim()?.lowercase()
            !found.isNullOrEmpty() && found == wanted
        }?.let { return it }
    }
    // Tier 2: exact ISRC, trimmed + upper-cased on both sides (desktop has no
    // shape check here; a value only ever equals another real ISRC anyway).
    if (!targetIsrc.isNullOrEmpty()) {
        val ti = targetIsrc.trim().uppercase()
        results.firstOrNull { isrcOf(it)?.trim()?.uppercase() == ti }?.let { return it }
    }
    val nt = normalizeStr(targetTitle)
    val na = normalizeStr(targetArtist)
    if (nt.isEmpty() || na.isEmpty()) return null
    val targetAlbumKey = targetAlbum?.let { normalizeAlbumTitle(it) }.orEmpty()
    // The album ranking, in the order a hit is preferred: agreeing, no album
    // named, another album. Each tier below walks that order, so the album only
    // ever decides between hits the names already tied, and the results' own
    // order breaks what is left. Folded once per hit, since every tier reads it.
    val ranked = results.map { it to albumRank(it, targetAlbumKey, albumOf) }
    // Tier 3: exact normalized title and artist. A trailing remaster label on
    // the result ("- 2016 Remaster", "(Remastered 2009)") doesn't count
    // against it unless the request names one too: services label remastered
    // studio tracks, while a live album or an outtakes set often carries the
    // bare title, so a raw comparison picked those editions.
    fun exactName(result: T): Boolean = isExactNameMatch(titleOf(result), artistOf(result), targetTitle, targetArtist)
    for (rank in ALBUM_RANK_ORDER) {
        ranked.firstOrNull { (r, k) -> k == rank && exactName(r) }?.let { return it.first }
    }
    // Tier 4: a name match that isn't another version (a live cut, remix or
    // cover the target doesn't name). Tier 5: any name match, so
    // "Song - Remastered"-style catalog titles and variant-only results still
    // resolve (desktop parachord#1115). The album breaks a tie in both, in the
    // same order as tier 3.
    fun namesMatch(result: T): Boolean =
        titlesMatch(targetTitle, titleOf(result)) && artistsMatch(targetArtist, artistOf(result))
    for (rank in ALBUM_RANK_ORDER) {
        ranked.firstOrNull { (r, k) ->
            k == rank && namesMatch(r) && !isOtherVersion(titleOf(r), artistOf(r), targetTitle, targetArtist)
        }?.let { return it.first }
    }
    for (rank in ALBUM_RANK_ORDER) {
        ranked.firstOrNull { (r, k) -> k == rank && namesMatch(r) }?.let { return it.first }
    }
    return null
}

/** [albumRank]'s three ranks, from a hit and the target's already-folded album. */
private fun <T> albumRank(result: T, normalizedTargetAlbum: String, albumOf: (T) -> String?): Int {
    if (normalizedTargetAlbum.isEmpty()) return NO_ALBUM_OPINION
    val found = normalizeAlbumTitle(albumOf(result))
    return when {
        // A hit that names no album has no opinion, like a request that names none.
        found.isEmpty() -> NO_ALBUM_OPINION
        // A near-equal album ranks WITH the equal one: a library tags "Great Cold
        // Distance" where the request says "The Great Cold Distance", and without
        // this the correctly tagged copy would rank below an UNTAGGED copy of the
        // same recording — the one case a bare "no album" must not win.
        withoutArticle(found) == withoutArticle(normalizedTargetAlbum) -> ALBUM_AGREES
        else -> ALBUM_DISAGREES
    }
}

/** An already-folded album title without a leading "the", desktop's `withoutArticle`. */
private fun withoutArticle(foldedTitle: String): String = foldedTitle.removePrefix("the")

/** A hit naming the album asked for (folded): preferred over every other tier of album agreement. */
private const val ALBUM_AGREES = 0

/** A hit naming no album, or a request naming none: neither wins nor loses. */
private const val NO_ALBUM_OPINION = 1

/** A hit naming another album: still playable, just after the ones that agree. */
private const val ALBUM_DISAGREES = 2

private val ALBUM_RANK_ORDER = ALBUM_AGREES..ALBUM_DISAGREES

/**
 * A trailing remaster label on a title: "- 2016 Remaster", "- Remastered 2009",
 * "- 2003 Digital Remaster", "(Remastered)", "[2011 Remaster]", "- Remastered
 * Version". It labels an edition of the same studio recording. Only at the end,
 * after a dash or in brackets, so "Remaster Me" keeps its name.
 */
private val REMASTER_LABEL = Regex(
    " *(?:- *$REMASTER_WORDS|[(\\[] *$REMASTER_WORDS *[)\\]]) *$",
)
private const val REMASTER_WORDS =
    "(?:\\d{4} )?(?:digital(?:ly)? )?remaster(?:ed)?(?: \\d{4})?(?: version| edition)?"

private fun hasRemasterLabel(title: String?): Boolean = REMASTER_LABEL.containsMatchIn(foldStr(title))

/** [title] folded, without a trailing [REMASTER_LABEL]. */
internal fun withoutRemasterLabel(title: String?): String = foldStr(title).replace(REMASTER_LABEL, "")

/**
 * The track a resolve is for, so a resolver that gets several search results
 * can pick the right one with [selectBestMatch]. Null fields mean "unknown".
 */
data class MatchTarget(
    val title: String? = null,
    val artist: String? = null,
    val isrc: String? = null,
    val mbid: String? = null,
    /**
     * The album asked for, which breaks a tie between recordings that share
     * artist and title exactly (desktop parachord#1258 step 1, mobile #719).
     */
    val album: String? = null,
)

/**
 * Version words: a result carrying one the requested name lacks is another
 * version of the track (a live cut, remix, cover, karaoke…). Byte-aligned with
 * desktop's `VARIANT_WORDS` (`src/renderer/lib/track-variants.js`), which the
 * Bandcamp plugin also copies; keep the lists the same.
 */
private val VARIANT_WORDS = Regex(
    "\\b(live|medley|remix(es|ed)?|rmx|cover(s|ed)?|covering|tribute|karaoke|instrumental|acoustic|demo|unplugged|rework|bootleg|mashup|reprise|edit|jam track|sped up|slowed|in the style of)\\b",
    RegexOption.IGNORE_CASE,
)

private fun hasVariantWord(name: String?, target: String?): Boolean {
    if (name.isNullOrEmpty()) return false
    val t = target.orEmpty().lowercase()
    return VARIANT_WORDS.findAll(name).any { !t.contains(it.value.lowercase()) }
}

private val W_SLASH = Regex("\\bw/\\s*")
private val SONG_JOIN = Regex("[^\\s\\d]\\s*/\\s*[^\\s\\d]")

/**
 * A title that joins several songs with a slash ("You Never Give Me Your
 * Money/Sun King/.../Her Majesty") is a medley, which containment accepts for
 * any song it lists (#582, desktop parachord#1306). Not when the requested
 * title has a slash itself, a slash between digits ("24/7"), "w/" ("Song (w/
 * Guest)"), or one inside the requested artist's name ("AC/DC - Back in
 * Black"). "Song b/w Other" counts: it is two songs. Port of desktop's
 * `joinsSongs` (`sync-providers/track-variants.js`).
 */
fun joinsSongs(title: String?, targetTitle: String?, targetArtist: String?): Boolean {
    if (targetTitle.orEmpty().contains('/')) return false
    var s = title.orEmpty().lowercase()
    val artist = targetArtist.orEmpty().lowercase()
    if (artist.contains('/')) s = s.split(artist).joinToString(" ")
    s = s.replace(W_SLASH, " ")
    return SONG_JOIN.containsMatchIn(s)
}

/**
 * Is a search result another version of the requested track? A version word
 * counts only when the requested name lacks it, so "Live Forever" and
 * "Take Me Out (Live)" still match themselves; a title joining songs with a
 * slash ([joinsSongs]) counts too. Port of desktop's `isOtherVersion`
 * (parachord#1115, #1306).
 */
fun isOtherVersion(
    resultTitle: String?,
    resultArtist: String?,
    targetTitle: String?,
    targetArtist: String?,
): Boolean = hasVariantWord(resultTitle, targetTitle) || hasVariantWord(resultArtist, targetArtist) ||
    joinsSongs(resultTitle, targetTitle, targetArtist)

/**
 * Calculate match confidence by comparing the resolver's result against the
 * target track.
 *
 * Models the desktop's two-stage gate: validation first
 * (`validateResolvedTrack` — requires BOTH [titlesMatch] AND [artistsMatch]),
 * then confidence within validated sources (`calculateConfidence`). On
 * desktop, a result that fails `validateResolvedTrack` is not added to
 * `track.sources` at all, so it never reaches the priority sort. We
 * mirror that here by collapsing single-axis matches to 0.50 (a "no match"
 * sentinel that the [ResolverScoring.MIN_CONFIDENCE_THRESHOLD] = 0.60 floor
 * then filters out before priority-based selection runs).
 *
 * - Title + artist match → 0.95   (validated; enters the priority sort)
 * - Title match only     → 0.50   (artist mismatch — wrong-song candidate, dropped)
 * - Artist match only    → 0.50   (wrong song by the right artist, dropped)
 * - No match             → 0.50
 *
 * **Why this matters:** without the both-axes gate, Apple Music returning
 * a different artist's "Mariana" (title-only match → 0.85) was outranking
 * the correct local file (both-axes match → 0.95), because applemusic sits
 * above localfiles in the priority order and confidence is only a tiebreaker
 * within the same priority tier. Tightening the gate filters wrong-song
 * matches before they enter the sort, restoring desktop parity.
 *
 * Direct ID matches (spotifyId, appleMusicId, soundcloudId) bypass this and
 * keep their 0.95 confidence since the ID is authoritative.
 *
 * **Identity tier (#402, desktop parachord#1056 `calculateConfidence`).** Before
 * any name comparison, the same recording on both sides scores **1.0** outright:
 *
 * 1. both ISRCs present and equal after [validateIsrc] (trim + upper-case +
 *    shape check), or
 * 2. both recording MBIDs present and equal case-insensitively.
 *
 * A missing, malformed or different id falls through to the name gate
 * unchanged, so this only ever upgrades. ISRC is checked before MBID, as on
 * desktop. Desktop picks the target ISRC from the track then its sources; mobile
 * callers pass [targetIsrc] already picked (e.g. via [pickTrackIsrc]).
 * "Various Artists / Track 1" on a rip still scores 1.0 when its ISRC matches.
 */
fun scoreConfidence(
    targetTitle: String,
    targetArtist: String,
    matchedTitle: String?,
    matchedArtist: String?,
    targetIsrc: String? = null,
    targetMbid: String? = null,
    matchedIsrc: String? = null,
    matchedMbid: String? = null,
): Double {
    val ti = validateIsrc(targetIsrc)
    val mi = validateIsrc(matchedIsrc)
    if (ti != null && mi != null && ti == mi) return 1.0
    // Desktop: `targetMbid && foundMbid && lower(a) === lower(b)` — JS truthiness,
    // so only null/empty count as absent (no trim).
    if (!targetMbid.isNullOrEmpty() && !matchedMbid.isNullOrEmpty() &&
        targetMbid.lowercase() == matchedMbid.lowercase()
    ) return 1.0

    // Desktop's validateResolvedTrack: both must match.
    return if (titlesMatch(targetTitle, matchedTitle) && artistsMatch(targetArtist, matchedArtist)) 0.95 else 0.50
}

// ── Apple Music ids (#265) ─────────────────────────────────────────────────

/**
 * Is [id] an Apple Music CATALOG id (all digits, e.g. `1440857781`)? Library ids
 * (`i.…` songs, `l.…` older items, `p.…` playlists) are not, and the catalog
 * rejects them — a library id used as a play/lookup hint makes iOS's
 * MusicCatalogResourceRequest return nothing. Hint paths drop non-catalog ids so
 * stale data falls back to a normal search instead of a guaranteed miss.
 */
fun isAppleMusicCatalogId(id: String?): Boolean =
    !id.isNullOrBlank() && id.all { it.isDigit() }

// ── ISRC capture / walk (desktop parity, parachord#894 / mobile #217) ────────

/**
 * Canonical ISRC shape: 2-letter country, 3-char alphanumeric registrant,
 * 7 digits (2-digit year + 5-digit designation). Matches desktop's
 * `/^[A-Z]{2}[A-Z0-9]{3}\d{7}$/`.
 */
private val ISRC_REGEX = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")

/**
 * Normalize + validate a raw ISRC: trim, uppercase, then require the canonical
 * shape. Returns null for malformed/blank input. Every resolver that captures
 * an ISRC into a [ResolvedSource] runs the raw value through this so a malformed
 * ISRC never poisons a source record (desktop drops rather than stores) — and so
 * the value handed to MusicBrainz `/ws/2/isrc/{isrc}` is always well-formed.
 */
fun validateIsrc(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { ISRC_REGEX.matches(it) }

/**
 * Pick the best ISRC for a track, mirroring desktop's `window.pickTrackIsrc`:
 * the track's own (carried) ISRC first, then walk the resolved sources in order,
 * skipping `noMatch` and anything below the confidence floor. Every candidate is [validateIsrc]-normalized, so the result
 * is always canonical or null. Byte-equivalent precedence with desktop so the
 * same track yields the same ISRC→MBID fallback result on either client.
 *
 * Mobile has no `track.sources` map (sources live in the resolver cache as a
 * `List<ResolvedSource>`), so this takes the carried top-level ISRC + that list
 * rather than a single track object.
 *
 * [trackDurationMs] keeps another version's code off the track (#1013): when a
 * service lacks the exact version it answers the nearest one, and a saved row
 * would carry that one's ISRC for good. A source whose length is known not to
 * fit the track's lends none; an unknown length still does.
 */
fun pickTrackIsrc(topLevelIsrc: String?, sources: List<ResolvedSource>, trackDurationMs: Long? = null): String? {
    validateIsrc(topLevelIsrc)?.let { return it }
    for (source in sources) {
        // A match below the floor is another song, kept only so the resolver
        // isn't asked again (desktop never holds one): its ISRC would make that
        // song the track's identity, and the next resolve would accept it at 1.0.
        if (source.noMatch || (source.confidence ?: 1.0) < ResolverScoring.MIN_CONFIDENCE_THRESHOLD) continue
        if (lengthsFit(trackDurationMs, source.matchedDurationMs) == false) continue
        validateIsrc(source.isrc)?.let { return it }
    }
    return null
}

/**
 * `streamable` from a plugin result (#727). Only a literal true or false counts;
 * anything else is as if the plug-in hadn't said, and never fails the result.
 */
fun pluginStreamable(resultJson: String): Boolean? = try {
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(resultJson) as? kotlinx.serialization.json.JsonObject
    when ((obj?.get("streamable") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
} catch (_: Exception) {
    null
}

/**
 * `bandcampTrackId` from a plugin result, a number or a numeric string. Read
 * here rather than in each runtime's result type because the JSON can be either.
 */
fun pluginBandcampTrackId(resultJson: String): String? = try {
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(resultJson) as? kotlinx.serialization.json.JsonObject
    (obj?.get("bandcampTrackId") as? kotlinx.serialization.json.JsonPrimitive)
        ?.content?.takeIf { id -> id.isNotEmpty() && id.all { it in '0'..'9' } }
} catch (_: Exception) {
    null
}

/**
 * A resolver plugin's link to the track on its own service, by the
 * `<resolverId>Url` convention of the plugin track shape (`bandcampUrl`,
 * `appleMusicUrl`, `soundcloudUrl`…). Plugins that open in the browser, like
 * Bandcamp, return only this and no top-level `url`, so a host that required
 * `url` dropped every match they found. Null when absent or unreadable.
 */
fun pluginServiceUrl(resultJson: String, resolverId: String): String? = try {
    val key = resolverId.replace(Regex("[^A-Za-z0-9]"), "") + "Url"
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(resultJson) as? kotlinx.serialization.json.JsonObject
    (obj?.get(key) as? kotlinx.serialization.json.JsonPrimitive)
        ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
} catch (_: Exception) {
    null
}

/**
 * A plugin resolver's own track id, by the `<resolverId>Id` convention
 * (`subsonicId`), the way [pluginServiceUrl] reads `<resolverId>Url`. A number
 * or a string in the JSON, like `bandcampTrackId`. Null when absent or
 * unreadable.
 */
fun pluginTrackId(resultJson: String, resolverId: String): String? = try {
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(resultJson) as? kotlinx.serialization.json.JsonObject
    val primitive = (obj?.get(pluginTrackIdKey(resolverId)) as? kotlinx.serialization.json.JsonPrimitive)
    // A number or a string — a boolean or a null is not an id.
    if (primitive != null && (primitive.isString || primitive.content.toLongOrNull() != null)) {
        primitive.content.takeIf { it.isNotBlank() }
    } else {
        null
    }
} catch (_: Exception) {
    null
}

/**
 * A plugin result's top-level string and number fields, as
 * [ResolvedSource.pluginFields] keeps them (objects, arrays, booleans and
 * nulls are dropped; at most [MAX_PLUGIN_FIELDS] fields of up to 512 chars).
 * Null when the result isn't an object or has none.
 */
fun pluginResultFields(resultJson: String): Map<String, String>? = try {
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(resultJson) as? kotlinx.serialization.json.JsonObject
    obj?.entries
        ?.mapNotNull { (k, v) ->
            val p = v as? kotlinx.serialization.json.JsonPrimitive ?: return@mapNotNull null
            if (p is kotlinx.serialization.json.JsonNull) return@mapNotNull null
            // A number or a string; never a boolean.
            if (!p.isString && p.content.toDoubleOrNull() == null) return@mapNotNull null
            if (p.content.isEmpty() || p.content.length > 512) return@mapNotNull null
            k to p.content
        }
        ?.take(MAX_PLUGIN_FIELDS)
        ?.toMap()
        ?.takeIf { it.isNotEmpty() }
} catch (_: Exception) {
    null
}

/** How many fields [pluginResultFields] keeps. */
const val MAX_PLUGIN_FIELDS: Int = 32

/** The JSON key a plugin's own track id rides on: `<resolverId>Id` (`subsonicId`). */
fun pluginTrackIdKey(resolverId: String): String =
    resolverId.replace(Regex("[^A-Za-z0-9]"), "") + "Id"

/**
 * The non-secret placeholder URL an `html5Stream` plugin's result carries in
 * [com.parachord.shared.resolver.ResolvedSource.url] (`subsonic:track:mf3…`):
 * the plugin's results carry NO URL, because the real stream URL bakes the
 * server's auth token into its query and a token+salt pair replays until the
 * password changes. The placeholder only names the track for the engine; it
 * is never playable on its own, so it's safe in the resolver cache, the saved
 * queue and sync.
 */
fun pluginTrackUrl(resolverId: String, trackId: String): String = "$resolverId:track:$trackId"

/** The resolver id and track id a [pluginTrackUrl] placeholder names, or null. */
fun parsePluginTrackUrl(url: String): Pair<String, String>? {
    val idx = url.indexOf(":track:")
    if (idx <= 0) return null
    val resolver = url.substring(0, idx)
    val trackId = url.substring(idx + ":track:".length)
    if (resolver.isBlank() || trackId.isBlank()) return null
    return resolver to trackId
}
