package com.parachord.shared.car

import com.parachord.shared.ai.tools.findRequestedTrack
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.FuzzyMatch
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.resolver.selectBestMatch
import com.parachord.shared.resolver.withoutRemasterLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Sort order hints extracted from Assistant / Siri metadata or spoken modifiers. */
enum class VoiceSortOrder { NONE, NEWEST, OLDEST, BEST, POPULAR, TRENDING, RECOMMENDED }

/** Context reference hints extracted from Assistant / Siri metadata or spoken modifiers. */
enum class VoiceReference { NONE, MY_LIBRARY, CURRENTLY_PLAYING }

/** Structured hints shared across Android Assistant / Gemini and iOS Siri voice requests. */
@Serializable
data class CarVoiceHints(
    val sortOrder: VoiceSortOrder = VoiceSortOrder.NONE,
    val reference: VoiceReference = VoiceReference.NONE,
    val releaseYearStart: Int? = null,
    val releaseYearEnd: Int? = null,
    val genre: String? = null,
    val mood: String? = null,
    val rawUtterance: String? = null,
)

/**
 * "Hey Google, play X on Parachord" (Android) and Siri's play intent (iOS):
 * what was asked for, and what it plays. Both platforms read their voice
 * request into a [CarVoiceRequest] and play [CarVoice.play]'s answer through
 * the same path as a browse tap.
 */
sealed interface CarVoiceRequest {
    /** "Play Parachord", with nothing named: carry on, or Collection Radio. */
    data object Resume : CarVoiceRequest

    data class Artist(
        val name: String,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest

    data class Album(
        val title: String,
        val artist: String?,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest

    /**
     * [query] is what was said, kept when "X by Y" was only guessed from it
     * ("Stand by Me"), so a miss can fall back to searching the words.
     * [explicitSong] prevents promoting an explicit "the song X by Y" to an album.
     */
    data class Track(
        val title: String,
        val artist: String?,
        val query: String? = null,
        val explicitSong: Boolean = false,
        val albumHint: String? = null,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest

    /** One of the user's own playlists, asked for as a playlist. */
    data class Playlist(
        val name: String,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest

    /** A genre or mood request (e.g. "play shoegaze", "play 90s jazz"). */
    data class Genre(
        val name: String,
        val query: String? = null,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest

    /** Anything else said: an artist, an album, a song or a playlist, found by searching. */
    data class Words(
        val query: String,
        val hints: CarVoiceHints = CarVoiceHints(),
    ) : CarVoiceRequest
}

// MediaStore.Audio.*.ENTRY_CONTENT_TYPE, the media-focus values a voice request carries.
const val CAR_VOICE_FOCUS_ARTIST = "vnd.android.cursor.item/artist"
const val CAR_VOICE_FOCUS_ALBUM = "vnd.android.cursor.item/album"
const val CAR_VOICE_FOCUS_AUDIO = "vnd.android.cursor.item/audio"
const val CAR_VOICE_FOCUS_PLAYLIST = "vnd.android.cursor.item/playlist"
const val CAR_VOICE_FOCUS_GENRE = "vnd.android.cursor.item/genre"
const val CAR_VOICE_FOCUS_WILDCARD = "vnd.android.cursor.item/*"
const val CAR_VOICE_EXTRA_PLAYLIST = "android.intent.extra.playlist"
const val CAR_VOICE_EXTRA_USER_QUERY = "android.intent.extra.user_query"

/** Recognizes a Media3 voice request item, including query-less structured extras. */
fun isCarVoiceMediaItem(mediaId: String, searchQuery: String?, hasVoiceExtras: Boolean): Boolean =
    mediaId.isBlank() && (searchQuery != null || hasVoiceExtras)

private val BY_SPLIT = Regex("""^(.+?)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)
private val INVOCATION_LEAD = Regex(
    """^(?:(?:hey|ok|okay)\s+google[\s,:-]*|(?:please\s+)?(?:start\s+playing|listen\s+to|put\s+on|play|shuffle|queue)[\s,:-]+)""",
    RegexOption.IGNORE_CASE,
)
private val LIBRARY_CLAUSE = Regex(
    """\s+(?:from|in)\s+my\s+(?:library|collection|saved\s+music)\s*$""",
    RegexOption.IGNORE_CASE,
)
private val LIBRARY_CUE = Regex(
    """\b(?:from|in)\s+my\s+(?:library|collection|saved\s+music)\b""",
    RegexOption.IGNORE_CASE,
)
private val CURRENTLY_PLAYING_CUE = Regex(
    """\b(?:this\s+(?:album|artist|song|track)|more\s+like\s+this|similar\s+to\s+this|like\s+this)\b""",
    RegexOption.IGNORE_CASE,
)
private val NEWEST_CUE = Regex(
    """\b(?:latest|newest|new|most\s+recent)\s+(?:album|record|lp|ep|release)\b|\b(?:latest|newest)\b""",
    RegexOption.IGNORE_CASE,
)
private val OLDEST_CUE = Regex(
    """\b(?:first|debut|oldest|earliest)\s+(?:album|record|lp|ep|release)\b|\b(?:oldest|debut)\b""",
    RegexOption.IGNORE_CASE,
)
private val BEST_CUE = Regex("""\bbest\s+of\b""", RegexOption.IGNORE_CASE)
private val DECADE_CUE = Regex("""\b(19[5-9]0|20[0-2]0|[5-9]0|[0-2]0)s\b""", RegexOption.IGNORE_CASE)
private val QUALIFIED_YEAR_CUE = Regex(
    """\b(19[0-9]{2}|20[0-9]{2})\s+(?:album|record|lp|ep|release|music|songs?|tracks?|hits?)\b""",
    RegexOption.IGNORE_CASE,
)

private val PLAYLIST_WORDS = Regex("""^(?:(?:my|the)\s+)?(.+?)\s+playlist$""", RegexOption.IGNORE_CASE)
private val PLAYLIST_PREFIX_WORDS = Regex("""^(?:(?:my|the)\s+)?playlist\s+(.+)$""", RegexOption.IGNORE_CASE)
private val PLAYLIST_LEAD = Regex("""^(?:my|the)\s+""", RegexOption.IGNORE_CASE)
private val PLAYLIST_TAIL = Regex("""\s+playlist$""", RegexOption.IGNORE_CASE)

private val SORT_ALBUM_BY = Regex(
    """^(?:the\s+)?(latest|newest|new|most\s+recent|first|debut|oldest|earliest)\s+(?:album|record|lp|ep|release)\s+(?:by|from)\s+(.+)$""",
    RegexOption.IGNORE_CASE,
)
private val POSSESSIVE_SORT_ALBUM = Regex(
    """^(.+?)(?:'s|\u2019s)\s+(latest|newest|new|most\s+recent|first|debut|oldest|earliest)\s+(?:album|record|lp|ep|release)$""",
    RegexOption.IGNORE_CASE,
)
private val YEAR_ALBUM_BY = Regex(
    """^(?:the\s+)?((?:19|20)[0-9]{2})\s+(?:album|record|lp|ep|release)\s+(?:by|from)\s+(.+)$""",
    RegexOption.IGNORE_CASE,
)
private val BARE_SORT_ALBUM = Regex(
    """^(?:the\s+)?(latest|newest|new|most\s+recent|first|debut|oldest|earliest)\s+(?:album|record|lp|ep|release)$""",
    RegexOption.IGNORE_CASE,
)
private val BARE_YEAR_ALBUM = Regex(
    """^(?:the\s+)?((?:19|20)[0-9]{2})\s+(?:album|record|lp|ep|release)$""",
    RegexOption.IGNORE_CASE,
)
private val ALBUM_PREFIX_BY = Regex("""^(?:the\s+)?album\s+(.+?)\s+(?:by|from)\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ALBUM_MIDDLE_BY = Regex("""^(.+?)\s+album\s+(?:by|from)\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ALBUM_SUFFIX_BY = Regex("""^(.+?)\s+(?:by|from)\s+(.+?)\s+album$""", RegexOption.IGNORE_CASE)
private val ALBUM_PREFIX = Regex("""^(?:the\s+)?album\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ALBUM_SUFFIX = Regex("""^(.+?)\s+album$""", RegexOption.IGNORE_CASE)
private val SONG_PREFIX_BY = Regex("""^(?:the\s+)?(?:song|track)\s+(.+?)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)
private val SONG_MIDDLE_BY = Regex("""^(.+?)\s+(?:song|track)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)
private val SONG_PREFIX = Regex("""^(?:the\s+)?(?:song|track)\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ARTIST_SONGS_BY = Regex("""^(?:songs|tracks|music)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)
private val ARTIST_PREFIX = Regex("""^(?:the\s+)?artist\s+(.+)$""", RegexOption.IGNORE_CASE)
private val GENERIC_ALBUM_PREFIXES = setOf("this", "the", "my", "a", "an", "new", "latest", "newest", "first", "debut", "oldest", "full")

/** Strips assistant invocation phrases ("hey google", "play", "shuffle", "on Parachord"). */
fun stripVoiceInvocation(raw: String, appName: String = "Parachord"): String {
    var s = raw.trim()
    while (true) {
        val next = INVOCATION_LEAD.replaceFirst(s, "").trim()
        if (next == s) break
        s = next
    }
    if (appName.isNotBlank()) {
        val tail = Regex("""\s+(?:on|in|with|using|from)\s+${Regex.escape(appName)}\s*$""", RegexOption.IGNORE_CASE)
        s = tail.replaceFirst(s, "").trim()
        if (normalizeStr(s) == normalizeStr(appName)) return ""
    }
    return s
}

private fun extractVoiceHints(text: String, base: CarVoiceHints = CarVoiceHints()): CarVoiceHints {
    if (text.isBlank()) return base
    val sortOrder = if (base.sortOrder != VoiceSortOrder.NONE) {
        base.sortOrder
    } else when {
        NEWEST_CUE.containsMatchIn(text) -> VoiceSortOrder.NEWEST
        OLDEST_CUE.containsMatchIn(text) -> VoiceSortOrder.OLDEST
        BEST_CUE.containsMatchIn(text) -> VoiceSortOrder.BEST
        else -> VoiceSortOrder.NONE
    }
    val reference = if (base.reference != VoiceReference.NONE) {
        base.reference
    } else when {
        LIBRARY_CUE.containsMatchIn(text) -> VoiceReference.MY_LIBRARY
        CURRENTLY_PLAYING_CUE.containsMatchIn(text) -> VoiceReference.CURRENTLY_PLAYING
        else -> VoiceReference.NONE
    }
    var yearStart = base.releaseYearStart
    var yearEnd = base.releaseYearEnd
    if (yearStart == null) {
        DECADE_CUE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { raw ->
            val d = when {
                raw >= 1000 -> raw
                raw >= 50 -> 1900 + raw
                else -> 2000 + raw
            }
            yearStart = d
            yearEnd = d + 9
        } ?: QUALIFIED_YEAR_CUE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { y ->
            yearStart = y
            yearEnd = y
        }
    }
    return base.copy(
        sortOrder = sortOrder,
        reference = reference,
        releaseYearStart = yearStart,
        releaseYearEnd = yearEnd,
    )
}

private fun sortFromCueWord(word: String): VoiceSortOrder = when (word.lowercase()) {
    "first", "debut", "oldest", "earliest" -> VoiceSortOrder.OLDEST
    else -> VoiceSortOrder.NEWEST
}

private fun looksLikeExplicitAlbumCue(text: String): Boolean {
    val clean = LIBRARY_CLAUSE.replace(text.trim(), "").trim()
    return ALBUM_PREFIX_BY.matches(clean) ||
        ALBUM_MIDDLE_BY.matches(clean) ||
        ALBUM_SUFFIX_BY.matches(clean) ||
        ALBUM_PREFIX.matches(clean) ||
        SORT_ALBUM_BY.matches(clean) ||
        POSSESSIVE_SORT_ALBUM.matches(clean) ||
        YEAR_ALBUM_BY.matches(clean) ||
        BARE_SORT_ALBUM.matches(clean) ||
        BARE_YEAR_ALBUM.matches(clean)
}

private fun parseExplicitSpokenRequest(raw: String, hints: CarVoiceHints): CarVoiceRequest? {
    val text = LIBRARY_CLAUSE.replace(raw.trim(), "").trim()
    if (text.isEmpty()) return null
    val h = extractVoiceHints(raw, hints)

    carVoicePlaylistName(text)?.let { return CarVoiceRequest.Playlist(it, h) }

    if (text.equals("this album", ignoreCase = true)) {
        return CarVoiceRequest.Album("", null, h.copy(reference = VoiceReference.CURRENTLY_PLAYING))
    }
    if (text.equals("this artist", ignoreCase = true)) {
        return CarVoiceRequest.Artist("", h.copy(reference = VoiceReference.CURRENTLY_PLAYING))
    }

    SORT_ALBUM_BY.matchEntire(text)?.let { m ->
        val sort = sortFromCueWord(m.groupValues[1])
        val artist = m.groupValues[2].trim()
        return CarVoiceRequest.Album("", artist, h.copy(sortOrder = sort))
    }
    POSSESSIVE_SORT_ALBUM.matchEntire(text)?.let { m ->
        val artist = m.groupValues[1].trim()
        val sort = sortFromCueWord(m.groupValues[2])
        return CarVoiceRequest.Album("", artist, h.copy(sortOrder = sort))
    }
    YEAR_ALBUM_BY.matchEntire(text)?.let { m ->
        val year = m.groupValues[1].toIntOrNull()
        val artist = m.groupValues[2].trim()
        return CarVoiceRequest.Album("", artist, h.copy(releaseYearStart = year, releaseYearEnd = year))
    }
    BARE_SORT_ALBUM.matchEntire(text)?.let { m ->
        val sort = sortFromCueWord(m.groupValues[1])
        return CarVoiceRequest.Album("", null, h.copy(sortOrder = sort))
    }
    BARE_YEAR_ALBUM.matchEntire(text)?.let { m ->
        val year = m.groupValues[1].toIntOrNull()
        return CarVoiceRequest.Album("", null, h.copy(releaseYearStart = year, releaseYearEnd = year))
    }

    ALBUM_PREFIX_BY.matchEntire(text)?.let { m ->
        val left = m.groupValues[1].trim()
        val right = m.groupValues[2].trim()
        if (isLikelyArtistBySplit(left, right)) {
            return CarVoiceRequest.Album(left, right, h)
        }
    }
    ALBUM_MIDDLE_BY.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Album(m.groupValues[1].trim(), m.groupValues[2].trim(), h)
    }
    ALBUM_SUFFIX_BY.matchEntire(text)?.let { m ->
        val left = m.groupValues[1].trim()
        val right = m.groupValues[2].trim()
        if (isLikelyArtistBySplit(left, right)) {
            return CarVoiceRequest.Album(left, right, h)
        }
    }
    ALBUM_PREFIX.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Album(m.groupValues[1].trim(), null, h)
    }
    ALBUM_SUFFIX.matchEntire(text)?.let { m ->
        val candidate = m.groupValues[1].trim()
        if (candidate.lowercase() !in GENERIC_ALBUM_PREFIXES) {
            return CarVoiceRequest.Album(candidate, null, h)
        }
    }

    SONG_PREFIX_BY.matchEntire(text)?.let { m ->
        val left = m.groupValues[1].trim()
        val right = m.groupValues[2].trim()
        if (isLikelyArtistBySplit(left, right)) {
            return CarVoiceRequest.Track(left, right, query = null, explicitSong = true, hints = h)
        }
    }
    SONG_MIDDLE_BY.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Track(m.groupValues[1].trim(), m.groupValues[2].trim(), query = null, explicitSong = true, hints = h)
    }
    SONG_PREFIX.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Track(m.groupValues[1].trim(), null, query = null, explicitSong = true, hints = h)
    }

    ARTIST_SONGS_BY.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Artist(m.groupValues[1].trim(), h)
    }
    ARTIST_PREFIX.matchEntire(text)?.let { m ->
        return CarVoiceRequest.Artist(m.groupValues[1].trim(), h)
    }
    return null
}

fun carVoiceRequest(
    query: String?,
    focus: String?,
    artist: String?,
    album: String?,
    title: String?,
    playlist: String? = null,
    genre: String? = null,
    userQuery: String? = null,
): CarVoiceRequest = buildCarVoiceRequest(
    query = query,
    focus = focus,
    artist = artist,
    album = album,
    title = title,
    playlist = playlist,
    genre = genre,
    userQuery = userQuery,
    baseHints = CarVoiceHints(),
)

private fun buildCarVoiceRequest(
    query: String?,
    focus: String?,
    artist: String?,
    album: String?,
    title: String?,
    playlist: String?,
    genre: String?,
    userQuery: String?,
    baseHints: CarVoiceHints,
    appName: String = "Parachord",
): CarVoiceRequest {
    val q = query?.trim().orEmpty()
    val a = artist?.trim()?.ifEmpty { null }
    val al = album?.trim()?.ifEmpty { null }
    val t = title?.trim()?.ifEmpty { null }
    val pl = playlist?.trim()?.ifEmpty { null }
    val g = genre?.trim()?.ifEmpty { null } ?: baseHints.genre
    val strippedUserQuery = userQuery?.let { stripVoiceInvocation(it, appName) }?.ifBlank { null }

    val hintSource = listOfNotNull(strippedUserQuery, q.ifEmpty { null }).joinToString(" ")
    val hints = extractVoiceHints(
        hintSource,
        baseHints.copy(
            genre = g,
            rawUtterance = strippedUserQuery ?: baseHints.rawUtterance,
        ),
    )

    // Step 1: explicit spoken cues beat ambiguous/mislabeled focus.
    if (strippedUserQuery != null) {
        parseExplicitSpokenRequest(strippedUserQuery, hints)?.let { parsed ->
            val keepStructuredPlaylist = focus == CAR_VOICE_FOCUS_PLAYLIST && parsed is CarVoiceRequest.Playlist && pl != null
            val keepStructuredAlbum = focus == CAR_VOICE_FOCUS_ALBUM && parsed is CarVoiceRequest.Album && parsed.title.isNotBlank() && al != null
            if (!keepStructuredPlaylist && !keepStructuredAlbum) return withArtistFallback(parsed, a)
        }
    } else if (q.isNotEmpty() && focus != CAR_VOICE_FOCUS_PLAYLIST && focus != CAR_VOICE_FOCUS_ALBUM) {
        parseExplicitSpokenRequest(q, hints)?.let { return withArtistFallback(it, a) }
    }

    // Step 2: exact focus.
    when (focus) {
        CAR_VOICE_FOCUS_ARTIST -> if (a != null || q.isNotEmpty()) return CarVoiceRequest.Artist(a ?: q, hints)
        CAR_VOICE_FOCUS_ALBUM -> if (al != null || q.isNotEmpty()) return CarVoiceRequest.Album(al ?: q, a, hints)
        CAR_VOICE_FOCUS_AUDIO -> if (t != null) {
            return CarVoiceRequest.Track(t, a, query = q.ifEmpty { null }, albumHint = al, explicitSong = false, hints = hints)
        }
        CAR_VOICE_FOCUS_PLAYLIST -> (pl ?: q.ifEmpty { null })?.let { return CarVoiceRequest.Playlist(it, hints) }
        CAR_VOICE_FOCUS_GENRE -> (g ?: q.ifEmpty { null })?.let {
            return CarVoiceRequest.Genre(it, query = strippedUserQuery ?: q.ifEmpty { null }, hints = hints)
        }
    }

    // Step 3: missing or wildcard focus with non-null structured extras.
    if (focus == null || focus == CAR_VOICE_FOCUS_WILDCARD || focus !in KNOWN_FOCUSES) {
        if (pl != null) return CarVoiceRequest.Playlist(pl, hints)
        if (al != null && t == null) return CarVoiceRequest.Album(al, a, hints)
        if (t != null) {
            return CarVoiceRequest.Track(t, a, query = q.ifEmpty { null }, albumHint = al, explicitSong = false, hints = hints)
        }
        if (a != null && (q.isEmpty() || normalizeStr(q) == normalizeStr(a))) {
            return CarVoiceRequest.Artist(a, hints)
        }
        if (g != null && focus != CAR_VOICE_FOCUS_GENRE) {
            val label = if (q.isNotEmpty() && normalizeStr(q) != normalizeStr(g)) q else g
            return CarVoiceRequest.Genre(label, query = strippedUserQuery ?: q.ifEmpty { null }, hints = hints)
        }
    }

    // Step 4: unstructured utterance.
    val effectiveQ = q.ifEmpty { strippedUserQuery.orEmpty() }
    if (effectiveQ.isEmpty()) {
        return if (hints.reference == VoiceReference.CURRENTLY_PLAYING || hints.reference == VoiceReference.MY_LIBRARY) {
            CarVoiceRequest.Words("", hints)
        } else {
            CarVoiceRequest.Resume
        }
    }
    if (appName.isNotBlank() &&
        (normalizeStr(effectiveQ) == normalizeStr(appName) ||
            stripVoiceInvocation(effectiveQ, appName).isEmpty()) &&
        hints.reference == VoiceReference.NONE
    ) {
        return CarVoiceRequest.Resume
    }
    val cleanedQ = LIBRARY_CLAUSE.replace(effectiveQ, "").trim().ifEmpty { effectiveQ }
    parseExplicitSpokenRequest(effectiveQ, hints)?.let { return it }
    BY_SPLIT.matchEntire(cleanedQ)?.let { m ->
        val left = m.groupValues[1].trim()
        val right = m.groupValues[2].trim()
        if (isLikelyArtistBySplit(left, right)) {
            return CarVoiceRequest.Track(left, right, effectiveQ, explicitSong = false, hints = hints)
        }
    }
    return CarVoiceRequest.Words(cleanedQ, hints)
}

/**
 * False for English pronoun/idiom objects after "by" ("Stand by Me", "Side by Side")
 * so titles containing "by" aren't split into false (title, artist) pairs.
 * Keeps "HIM" and "H.E.R." splittable and trims trailing sentence punctuation only.
 */
private fun isLikelyArtistBySplit(left: String, right: String): Boolean {
    val cleanRight = right.trim().trimEnd { it == '.' || it == '!' || it == '?' }.trim()
    if (cleanRight.isEmpty()) return false
    val lower = cleanRight.lowercase()
    if (lower in NON_ARTIST_BY_OBJECTS) return false
    if (normalizeStr(left) == normalizeStr(cleanRight) && lower in REDUPLICATIVE_BY_WORDS) return false
    return true
}

/** English pronouns and idioms after "by" ("Stand by Me") that aren't artist names. */
private val NON_ARTIST_BY_OBJECTS = setOf(
    "me", "you", "us", "them", "it",
    "myself", "yourself", "ourselves", "themselves",
    "now", "heart", "chance", "design", "mistake",
    "night", "day", "fire", "force", "hand", "sight",
)

/**
 * Reduplicative "X by X" English idioms ("Side by Side", "Step by Step") that
 * shouldn't split on "by", while preserving self-titled works ("Metallica by Metallica",
 * "Black Sabbath by Black Sabbath").
 */
private val REDUPLICATIVE_BY_WORDS = setOf(
    "side", "step", "piece", "one", "bit", "inch", "brick", "line",
    "word", "little", "drop", "stone", "two", "play", "blow", "frame",
    "case", "year", "time", "song",
)

private fun withArtistFallback(parsed: CarVoiceRequest, artist: String?): CarVoiceRequest {
    if (artist.isNullOrBlank()) return parsed
    return when (parsed) {
        is CarVoiceRequest.Album -> if (parsed.artist.isNullOrBlank()) parsed.copy(artist = artist) else parsed
        is CarVoiceRequest.Track -> if (parsed.artist.isNullOrBlank()) parsed.copy(artist = artist) else parsed
        else -> parsed
    }
}

private val KNOWN_FOCUSES = setOf(
    CAR_VOICE_FOCUS_ARTIST,
    CAR_VOICE_FOCUS_ALBUM,
    CAR_VOICE_FOCUS_AUDIO,
    CAR_VOICE_FOCUS_PLAYLIST,
    CAR_VOICE_FOCUS_GENRE,
)

/**
 * "my Road Trip playlist" or "playlist Road Trip" -> "Road Trip";
 * null when the words don't indicate a playlist or name nothing.
 */
fun carVoicePlaylistName(words: String): String? {
    val trimmed = words.trim()
    val raw = PLAYLIST_WORDS.matchEntire(trimmed)?.groupValues?.get(1)?.trim()
        ?: PLAYLIST_PREFIX_WORDS.matchEntire(trimmed)?.groupValues?.get(1)?.trim()
        ?: return null
    return raw.takeUnless { it.isEmpty() || it.lowercase() == "my" || it.lowercase() == "the" }
}

/** A playlist's name without the "my", "the" and "playlist" a request loses, so "My Jams" still answers to "jams". */
private fun playlistKey(name: String): String =
    normalizeStr(name.trim().replace(PLAYLIST_LEAD, "").replace(PLAYLIST_TAIL, "")).ifEmpty { normalizeStr(name) }

/** The kind of music Siri heard; [UNKNOWN] for most requests, even "play Radiohead". */
enum class SiriMediaKind { UNKNOWN, SONG, ALBUM, ARTIST, PLAYLIST, GENRE }

/**
 * Siri's fields as a request. Siri splits "Karma Police by Radiohead" itself, and
 * sends "play Parachord" as a search for [appName], which means "just play".
 */
fun siriVoiceRequest(
    name: String?,
    artist: String?,
    album: String?,
    kind: SiriMediaKind,
    appName: String,
    genre: String? = null,
    mood: String? = null,
    sortOrder: VoiceSortOrder = VoiceSortOrder.NONE,
    reference: VoiceReference = VoiceReference.NONE,
    releaseYearStart: Int? = null,
    releaseYearEnd: Int? = null,
): CarVoiceRequest {
    val n = name?.trim()?.ifEmpty { null }
    val a = artist?.trim()?.ifEmpty { null }
    val al = album?.trim()?.ifEmpty { null }
    val g = genre?.trim()?.ifEmpty { null }
    val m = mood?.trim()?.ifEmpty { null }
    val baseHints = CarVoiceHints(
        sortOrder = sortOrder,
        reference = reference,
        releaseYearStart = releaseYearStart,
        releaseYearEnd = releaseYearEnd,
        genre = g,
        mood = m,
    )
    val hints = if (n != null) extractVoiceHints(n, baseHints) else baseHints

    if (kind == SiriMediaKind.GENRE) {
        val label = g ?: m ?: n
        if (label != null) return CarVoiceRequest.Genre(label, query = n, hints = hints)
    }
    if (n == null) {
        if (g != null || m != null) return CarVoiceRequest.Genre(g ?: m!!, hints = hints)
        if (kind == SiriMediaKind.ALBUM && a != null) return CarVoiceRequest.Album("", a, hints)
        if (kind == SiriMediaKind.ALBUM && hints.reference == VoiceReference.CURRENTLY_PLAYING) {
            return CarVoiceRequest.Album("", null, hints)
        }
        if (kind == SiriMediaKind.ARTIST && hints.reference == VoiceReference.CURRENTLY_PLAYING) {
            return CarVoiceRequest.Artist("", hints)
        }
        return buildCarVoiceRequest(null, null, a, al, null, null, g, null, hints)
    }
    return when (kind) {
        SiriMediaKind.PLAYLIST -> CarVoiceRequest.Playlist(n, hints)
        SiriMediaKind.ARTIST -> CarVoiceRequest.Artist(a ?: n, hints)
        SiriMediaKind.ALBUM -> CarVoiceRequest.Album(n, a, hints)
        SiriMediaKind.SONG -> {
            if (looksLikeExplicitAlbumCue(n)) {
                parseExplicitSpokenRequest(n, hints)?.let { return withArtistFallback(it, a) }
            }
            CarVoiceRequest.Track(
                title = n,
                artist = a,
                query = if (a == null) n else null,
                explicitSong = a != null && !looksLikeExplicitAlbumCue(n),
                albumHint = al,
                hints = hints,
            )
        }
        SiriMediaKind.GENRE -> CarVoiceRequest.Genre(g ?: m ?: n, query = n, hints = hints)
        SiriMediaKind.UNKNOWN -> when {
            a != null -> {
                if (looksLikeExplicitAlbumCue(n)) {
                    parseExplicitSpokenRequest(n, hints)?.let { return withArtistFallback(it, a) }
                }
                CarVoiceRequest.Track(n, a, albumHint = al, explicitSong = false, hints = hints)
            }
            normalizeStr(n) == normalizeStr(appName) -> CarVoiceRequest.Resume
            else -> buildCarVoiceRequest(n, null, null, al, null, null, g, null, hints, appName = appName)
        }
    }
}

/** What a voice request turned out to mean. */
enum class CarVoiceKind { ARTIST, ALBUM, SONG, PLAYLIST, TRACKS, RESUME, COLLECTION_RADIO }

/** Lightweight track descriptor inside a multi-track [CarVoiceMatch]. */
@Serializable
data class CarVoiceTrackSeed(
    val title: String,
    val artist: String,
    val album: String? = null,
)

/**
 * What the words mean, with all [CarVoice.play] needs. Siri holds it between
 * finding and playing as [carVoiceMatchId], so a song carries its own details
 * rather than being searched for twice.
 */
@Serializable
data class CarVoiceMatch(
    val kind: CarVoiceKind,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val playlistId: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val spotifyId: String? = null,
    val recordingMbid: String? = null,
    /** Played when this has nothing to play: an artist's album, then the song. */
    val fallback: CarVoiceMatch? = null,
    /** Track seeds for [CarVoiceKind.TRACKS] vibe/genre queues from Shuffleupagus. */
    val tracks: List<CarVoiceTrackSeed> = emptyList(),
    /** When true, prefer tracks from the user's collection before streaming catalog. */
    val preferLibrary: Boolean = false,
)

private val matchJson = Json { ignoreUnknownKeys = true }

fun carVoiceMatchId(match: CarVoiceMatch): String = matchJson.encodeToString(CarVoiceMatch.serializer(), match)

/** The match an id holds, or null for anything unreadable. */
fun carVoiceMatchOrNull(id: String): CarVoiceMatch? = try {
    matchJson.decodeFromString(CarVoiceMatch.serializer(), id)
} catch (e: IllegalArgumentException) {
    null
}

/** What finding the music came to. */
sealed interface CarVoiceMatchAnswer {
    data class Found(val match: CarVoiceMatch) : CarVoiceMatchAnswer
    data object NotFound : CarVoiceMatchAnswer

    /** The app couldn't answer yet (offline, slow). */
    data object NotReady : CarVoiceMatchAnswer

    /** Shuffleupagus couldn't answer (error, timeout, or cooling down) and normal search missed. */
    data object AiUnavailable : CarVoiceMatchAnswer
}

/**
 * How long a voice request waits for the app to start (the playback controller
 * and the plug-in host): once, before the search clock begins.
 */
const val CAR_VOICE_START_WAIT_MS = 20_000L

/** How long the search itself may take; no answer is "not ready", not "not found". */
const val CAR_VOICE_SEARCH_WAIT_MS = 8_000L

/** One slow service is left out of a voice search, inside [CAR_VOICE_SEARCH_WAIT_MS]. */
const val CAR_VOICE_SOURCE_WAIT_MS = 6_500L

/** Album track-list load budget (matches `CatalogQueues.DISCOGRAPHY_BUDGET_MS`). */
const val CAR_VOICE_ALBUM_WAIT_MS = 7_000L

/**
 * The whole request, search to album/top-songs load: two searches (a guessed
 * "X by Y" that falls back to its words) and the album load. Past it, not ready.
 */
const val CAR_VOICE_ANSWER_WAIT_MS = CAR_VOICE_SEARCH_WAIT_MS * 2 + CAR_VOICE_ALBUM_WAIT_MS

/** What a voice request came to, for the car to act on or say. */
sealed interface CarVoiceAnswer {
    data class Play(val request: CarPlayRequest) : CarVoiceAnswer

    /** The search answered and the music isn't there: [CarMessages.NOTHING_FOUND_FOR_VOICE]. */
    data object NotFound : CarVoiceAnswer

    /** The app couldn't answer yet (starting, offline, slow): [CarMessages.VOICE_NOT_READY]. */
    data object NotReady : CarVoiceAnswer

    /** Shuffleupagus couldn't answer (failed or cooling down) and normal search missed: [CarMessages.VOICE_AI_UNAVAILABLE]. */
    data object AiUnavailable : CarVoiceAnswer
}

/** Shared car copy for a non-playing [CarVoiceAnswer], or null for [CarVoiceAnswer.Play]. */
fun CarVoiceAnswer.failureMessage(): String? = when (this) {
    is CarVoiceAnswer.Play -> null
    CarVoiceAnswer.NotFound -> CarMessages.NOTHING_FOUND_FOR_VOICE
    CarVoiceAnswer.NotReady -> CarMessages.VOICE_NOT_READY
    CarVoiceAnswer.AiUnavailable -> CarMessages.VOICE_AI_UNAVAILABLE
}

/** Shared car copy for a non-matching [CarVoiceMatchAnswer], or null for [CarVoiceMatchAnswer.Found]. */
fun CarVoiceMatchAnswer.failureMessage(): String? = when (this) {
    is CarVoiceMatchAnswer.Found -> null
    CarVoiceMatchAnswer.NotFound -> CarMessages.NOTHING_FOUND_FOR_VOICE
    CarVoiceMatchAnswer.NotReady -> CarMessages.VOICE_NOT_READY
    CarVoiceMatchAnswer.AiUnavailable -> CarMessages.VOICE_AI_UNAVAILABLE
}

/** What a service does with a voice request, decided before anything is handed to the media session. */
enum class CarVoicePlan {
    /** "Play Parachord" with something queued: Play carries on, the session's own play does it. */
    RESUME_CURRENT,

    /** "Play Parachord" with nothing queued: Collection Radio. */
    COLLECTION_RADIO,

    /** Something named: search for it with [CarVoice.play]. */
    SEARCH,
}

fun carVoicePlan(request: CarVoiceRequest, hasCurrentTrack: Boolean): CarVoicePlan = when {
    request == CarVoiceRequest.Resume -> if (hasCurrentTrack) CarVoicePlan.RESUME_CURRENT else CarVoicePlan.COLLECTION_RADIO
    request is CarVoiceRequest.Words &&
        request.query.isBlank() &&
        request.hints.reference == VoiceReference.MY_LIBRARY &&
        request.hints.sortOrder == VoiceSortOrder.NONE &&
        request.hints.genre == null &&
        request.hints.mood == null &&
        request.hints.releaseYearStart == null -> CarVoicePlan.COLLECTION_RADIO
    else -> CarVoicePlan.SEARCH
}

/** A search hit as a metadata-only track, which resolves when it plays. */
fun carVoiceTrack(r: TrackSearchResult): Track = Track(
    id = "voice:${r.title.lowercase()}|${r.artist.lowercase()}",
    title = r.title,
    artist = r.artist,
    album = r.album,
    duration = r.duration,
    artworkUrl = r.artworkUrl,
    spotifyId = r.spotifyId,
    recordingMbid = r.mbid,
)

private fun songMatch(r: TrackSearchResult) = CarVoiceMatch(
    kind = CarVoiceKind.SONG,
    title = r.title,
    artist = r.artist,
    album = r.album,
    durationMs = r.duration,
    artworkUrl = r.artworkUrl,
    spotifyId = r.spotifyId,
    recordingMbid = r.mbid,
)

private fun songTrack(m: CarVoiceMatch): Track = carVoiceTrack(
    TrackSearchResult(
        title = m.title,
        artist = m.artist.orEmpty(),
        album = m.album,
        duration = m.durationMs,
        artworkUrl = m.artworkUrl,
        spotifyId = m.spotifyId,
        mbid = m.recordingMbid,
    ),
)

/**
 * Finds what a voice request means ([match]), then plays it ([play]). Android runs
 * both at once ([answer]); Siri asks for each in turn.
 */
class CarVoice(
    private val search: suspend (String, Int) -> List<TrackSearchResult>,
    private val artistTopSongs: suspend (String) -> CatalogQueue?,
    private val album: suspend (String, String) -> CatalogQueue?,
    private val songs: suspend () -> List<Track>,
    /** The user's playlists, for "play my X playlist". */
    private val playlists: suspend () -> List<Playlist>,
    /** A playlist's tracks, by its id. */
    private val playlistPlay: suspend (String) -> CarPlayRequest?,
    private val searchWaitMs: Long = CAR_VOICE_SEARCH_WAIT_MS,
    private val topSongsWaitMs: Long = CAR_TOP_TRACKS_WAIT_MS,
    private val albumWaitMs: Long = CAR_VOICE_ALBUM_WAIT_MS,
    private val answerWaitMs: Long = CAR_VOICE_ANSWER_WAIT_MS,
    private val searchAlbums: suspend (String, Int) -> List<AlbumSearchResult> = { _, _ -> emptyList() },
    private val interpretIntent: (suspend (CarVoiceIntentInput) -> CarVoiceIntentOutcome)? = null,
    private val localFiles: suspend () -> List<Track> = { songs().filter { it.resolver == "localfiles" } },
) {
    private class NotReadyException : Exception()

    private data class AiAskOutcome(
        val match: CarVoiceMatch? = null,
        val unavailable: Boolean = false,
    )

    private data class FindOutcome(
        val match: CarVoiceMatch? = null,
        val aiUnavailable: Boolean = false,
        val fromUpFrontAi: Boolean = false,
        val activeRequest: CarVoiceRequest? = null,
    )

    private data class DualSearchResult(
        val tracks: List<TrackSearchResult>,
        val albums: List<AlbumSearchResult>,
    )

    private data class CollectionAlbum(val title: String, val artist: String, val year: Int? = null)

    /** Runs track and album search concurrently; throws [NotReadyException] only when no usable answer arrived. */
    private suspend fun searchBothBounded(query: String, limit: Int): DualSearchResult = coroutineScope {
        val tracksJob = async {
            try {
                withTimeoutOrNull(searchWaitMs) { search(query, limit) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val albumsJob = async {
            try {
                withTimeoutOrNull(searchWaitMs) { searchAlbums(query, limit) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val tracks = tracksJob.await()
        val albums = albumsJob.await()
        if (tracks == null && albums.isNullOrEmpty()) throw NotReadyException()
        DualSearchResult(tracks.orEmpty(), albums.orEmpty())
    }

    private suspend fun searchAlbumsBounded(query: String, limit: Int): List<AlbumSearchResult> {
        val found = try {
            withTimeoutOrNull(searchWaitMs) { searchAlbums(query, limit) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return found ?: emptyList()
    }

    private suspend fun collectionAlbums(): List<CollectionAlbum> {
        val all = boundedOrNull(topSongsWaitMs) { songs() }.orEmpty()
        val byKey = linkedMapOf<String, CollectionAlbum>()
        for (t in all) {
            val albumTitle = t.album?.takeIf { it.isNotBlank() } ?: continue
            if (t.artist.isBlank()) continue
            val key = normalizeStr(albumTitle) + "\u0000" + normalizeStr(t.artist)
            val existing = byKey[key]
            val trackYear = t.year?.takeIf { it > 0 }
            if (existing == null) {
                byKey[key] = CollectionAlbum(albumTitle, t.artist, trackYear)
            } else if (existing.year == null && trackYear != null) {
                byKey[key] = existing.copy(year = trackYear)
            }
        }
        return byKey.values.toList()
    }

    /** A hit, a miss, not ready, or AI unavailable. */
    @Throws(Throwable::class)
    suspend fun answer(request: CarVoiceRequest, currentTrack: Track? = null): CarVoiceAnswer = try {
        withTimeoutOrNull(answerWaitMs) {
            val outcome = findOutcome(request, currentTrack)
            val played = outcome.match?.let { play(it) }
            if (played != null) return@withTimeoutOrNull CarVoiceAnswer.Play(played)

            // Up-front AI returned a match whose tracks couldn't be found/played:
            // treat it as a miss and still give deterministic search a chance.
            if (outcome.fromUpFrontAi && outcome.activeRequest != null) {
                val fallbackPlayed = findDeterministic(outcome.activeRequest, currentTrack)?.let { play(it) }
                if (fallbackPlayed != null) return@withTimeoutOrNull CarVoiceAnswer.Play(fallbackPlayed)
            }

            if (outcome.aiUnavailable) CarVoiceAnswer.AiUnavailable else CarVoiceAnswer.NotFound
        } ?: CarVoiceAnswer.NotReady
    } catch (e: NotReadyException) {
        CarVoiceAnswer.NotReady
    }

    /** A lookup that may be slow or fail: no answer in time, or a throw, is null (cancellation still propagates). */
    private suspend fun <T> boundedOrNull(waitMs: Long, block: suspend () -> T?): T? = try {
        withTimeoutOrNull(waitMs) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** What [request] means, for a caller that plays it later. [CarVoiceRequest.Resume] is the caller's to answer. */
    @Throws(Throwable::class)
    suspend fun match(request: CarVoiceRequest, currentTrack: Track? = null): CarVoiceMatchAnswer = try {
        withTimeoutOrNull(answerWaitMs) {
            val outcome = findOutcome(request, currentTrack)
            when {
                outcome.match != null -> CarVoiceMatchAnswer.Found(outcome.match)
                outcome.aiUnavailable -> CarVoiceMatchAnswer.AiUnavailable
                else -> CarVoiceMatchAnswer.NotFound
            }
        } ?: CarVoiceMatchAnswer.NotReady
    } catch (e: NotReadyException) {
        CarVoiceMatchAnswer.NotReady
    }

    /** What to play, or null for [CarVoiceRequest.Resume] and when nothing was found. */
    @Throws(Throwable::class)
    suspend fun play(request: CarVoiceRequest, currentTrack: Track? = null): CarPlayRequest? {
        val outcome = findOutcome(request, currentTrack)
        val played = outcome.match?.let { play(it) }
        if (played != null) return played
        if (outcome.fromUpFrontAi && outcome.activeRequest != null) {
            return findDeterministic(outcome.activeRequest, currentTrack)?.let { play(it) }
        }
        return null
    }

    /** What a match plays, or null when it has nothing (and for the two kinds the caller plays itself). */
    @Throws(Throwable::class)
    suspend fun play(match: CarVoiceMatch): CarPlayRequest? {
        val own = when (match.kind) {
            CarVoiceKind.ARTIST -> artist(match.title, preferLibrary = match.preferLibrary)
            CarVoiceKind.ALBUM -> albumQueue(match.title, match.artist.orEmpty(), preferLibrary = match.preferLibrary)
            CarVoiceKind.SONG -> CarPlayRequest(listOf(songTrack(match)), 0, null)
            CarVoiceKind.PLAYLIST -> match.playlistId?.let { id -> boundedOrNull(topSongsWaitMs) { playlistPlay(id) } }
            CarVoiceKind.TRACKS -> resolveTrackSeeds(match.title, match.tracks)
            CarVoiceKind.RESUME, CarVoiceKind.COLLECTION_RADIO -> null
        }
        return own ?: match.fallback?.let { play(it) }
    }

    /**
     * Runs AI track seeds through [findRequestedTrack] (the chat's lookup), keeps the
     * AI's order, and drops tracks that aren't found or repeat. Returns null when none
     * are found so the caller treats it as a miss.
     */
    private suspend fun resolveTrackSeeds(
        title: String,
        seeds: List<CarVoiceTrackSeed>,
    ): CarPlayRequest? {
        val uniqueSeeds = mutableListOf<CarVoiceTrackSeed>()
        val seenSeedKeys = mutableSetOf<String>()
        for (seed in seeds) {
            val t = seed.title.trim()
            val a = seed.artist.trim()
            if (t.isEmpty() || a.isEmpty()) continue
            val key = trackDedupeKey(t, a)
            if (seenSeedKeys.add(key)) {
                uniqueSeeds += seed.copy(title = t, artist = a)
            }
        }
        if (uniqueSeeds.isEmpty()) return null

        val local = boundedOrNull(topSongsWaitMs) { localFiles() }.orEmpty()
        val semaphore = Semaphore(TRACK_SEED_CONCURRENCY)
        val resolved: List<TrackSearchResult?> = coroutineScope {
            uniqueSeeds.map { seed ->
                async {
                    semaphore.withPermit {
                        boundedOrNull(searchWaitMs) {
                            findRequestedTrack(
                                artist = seed.artist,
                                title = seed.title,
                                localFiles = { local },
                                search = search,
                            )
                        }
                    }
                }
            }.awaitAll()
        }

        val seenIds = mutableSetOf<String>()
        val seenKeys = mutableSetOf<String>()
        val tracks = mutableListOf<Track>()
        for (hit in resolved) {
            if (hit == null) continue
            val spId = hit.spotifyId?.takeIf { it.isNotBlank() }?.let { "sp:$it" }
            val mbId = hit.mbid?.takeIf { it.isNotBlank() }?.let { "mb:$it" }
            val nameKey = trackDedupeKey(hit.title, hit.artist)
            val duplicate = (spId != null && spId in seenIds) ||
                (mbId != null && mbId in seenIds) ||
                nameKey in seenKeys
            if (duplicate) continue
            spId?.let { seenIds += it }
            mbId?.let { seenIds += it }
            seenKeys += nameKey
            tracks += carVoiceTrack(hit)
        }
        return tracks.takeIf { it.isNotEmpty() }?.let {
            CarPlayRequest(it, 0, null, PlaybackContext(type = "voice", name = title))
        }
    }

    private fun trackDedupeKey(title: String, artist: String): String =
        normalizeStr(withoutRemasterLabel(title)) + "\u0000" + normalizeStr(artist)

    private suspend fun albumQueue(title: String, artist: String, preferLibrary: Boolean = false): CarPlayRequest? {
        if (preferLibrary) {
            collectionAlbumQueue(title, artist)?.let { return it }
            return queueOf(boundedOrNull(albumWaitMs) { album(title, artist) })
        }
        queueOf(boundedOrNull(albumWaitMs) { album(title, artist) })?.let { return it }
        // Offline / catalog miss fallback: build the album queue from matching collection songs.
        return collectionAlbumQueue(title, artist)
    }

    private suspend fun collectionAlbumQueue(title: String, artist: String): CarPlayRequest? {
        val all = boundedOrNull(topSongsWaitMs) { songs() }.orEmpty()
        val matching = all.filter { t ->
            val tAlbum = t.album ?: return@filter false
            voiceAlbumTitlesMatch(title, tAlbum) && (artist.isBlank() || voiceArtistsMatch(artist, t.artist))
        }.sortedWith(compareBy({ it.discNumber ?: 1 }, { it.trackNumber ?: Int.MAX_VALUE }, { it.title.lowercase() }))
        return matching.takeIf { it.isNotEmpty() }?.let {
            CarPlayRequest(it, 0, null, PlaybackContext(type = "album", name = title, id = artist.ifBlank { null }))
        }
    }

    private suspend fun findOutcome(request: CarVoiceRequest, currentTrack: Track?): FindOutcome {
        if (request == CarVoiceRequest.Resume) return FindOutcome()
        val resolved = resolveCurrentTrackReference(request, currentTrack)
        if (resolved == null && request.hintsOrNull()?.reference == VoiceReference.CURRENTLY_PLAYING) {
            return FindOutcome()
        }
        val activeRequest = resolved ?: request

        var aiTried = false
        var aiUnavailable = false
        if (interpretIntent != null && CarVoiceAiIntent.shouldAskUpFront(activeRequest)) {
            aiTried = true
            val ai = askAi(activeRequest, currentTrack)
            if (ai.match != null) {
                return FindOutcome(match = ai.match, fromUpFrontAi = true, activeRequest = activeRequest)
            }
            if (ai.unavailable) aiUnavailable = true
        }

        val deterministic = try {
            findDeterministic(activeRequest, currentTrack)
        } catch (e: NotReadyException) {
            if (!aiTried && interpretIntent != null) {
                val ai = askAi(activeRequest, currentTrack)
                if (ai.match != null) return FindOutcome(match = ai.match, activeRequest = activeRequest)
            }
            throw e
        }
        if (deterministic != null) {
            return FindOutcome(match = deterministic, aiUnavailable = aiUnavailable, activeRequest = activeRequest)
        }

        if (!aiTried && interpretIntent != null) {
            val ai = askAi(activeRequest, currentTrack)
            if (ai.match != null) return FindOutcome(match = ai.match, activeRequest = activeRequest)
            if (ai.unavailable) aiUnavailable = true
        }
        return FindOutcome(match = null, aiUnavailable = aiUnavailable, activeRequest = activeRequest)
    }

    private fun CarVoiceRequest.hintsOrNull(): CarVoiceHints? = when (this) {
        CarVoiceRequest.Resume -> null
        is CarVoiceRequest.Artist -> hints
        is CarVoiceRequest.Album -> hints
        is CarVoiceRequest.Track -> hints
        is CarVoiceRequest.Playlist -> hints
        is CarVoiceRequest.Genre -> hints
        is CarVoiceRequest.Words -> hints
    }

    private fun resolveCurrentTrackReference(request: CarVoiceRequest, currentTrack: Track?): CarVoiceRequest? {
        val hints = request.hintsOrNull() ?: return request
        if (hints.reference != VoiceReference.CURRENTLY_PLAYING) return request
        return when (request) {
            is CarVoiceRequest.Album -> if (request.title.isBlank() && request.artist.isNullOrBlank()) {
                val al = currentTrack?.album?.takeIf { it.isNotBlank() } ?: return null
                CarVoiceRequest.Album(al, currentTrack.artist.takeIf { it.isNotBlank() }, hints)
            } else request
            is CarVoiceRequest.Artist -> if (request.name.isBlank()) {
                val ar = currentTrack?.artist?.takeIf { it.isNotBlank() } ?: return null
                CarVoiceRequest.Artist(ar, hints)
            } else request
            is CarVoiceRequest.Words -> if (isBareCurrentTrackQuery(request.query) && currentTrack == null) {
                null
            } else request
            else -> request
        }
    }

    private suspend fun findDeterministic(request: CarVoiceRequest, currentTrack: Track?): CarVoiceMatch? = when (request) {
        CarVoiceRequest.Resume -> null
        is CarVoiceRequest.Artist -> findArtist(request.name, request.hints)
        is CarVoiceRequest.Album -> findAlbum(request.title, request.artist, request.hints)
        is CarVoiceRequest.Track -> findTrack(request.title, request.artist, request.query, request.explicitSong, request.albumHint, request.hints)
        is CarVoiceRequest.Playlist -> findPlaylist(request.name)
        is CarVoiceRequest.Genre -> findGenreFallback(request.name)
        is CarVoiceRequest.Words -> {
            if (request.hints.reference == VoiceReference.CURRENTLY_PLAYING && isBareCurrentTrackQuery(request.query)) {
                currentTrack?.artist?.takeIf { it.isNotBlank() }?.let { CarVoiceMatch(CarVoiceKind.ARTIST, it) }
            } else {
                findWords(request.query, allowFuzzyTail = true, hints = request.hints)
            }
        }
    }

    private suspend fun findArtist(name: String, hints: CarVoiceHints): CarVoiceMatch? {
        if (name.isBlank()) return null
        if (hints.sortOrder == VoiceSortOrder.NEWEST || hints.sortOrder == VoiceSortOrder.OLDEST || hints.releaseYearStart != null) {
            findAlbum("", name, hints)?.let { return it }
        }
        return CarVoiceMatch(CarVoiceKind.ARTIST, name, preferLibrary = hints.reference == VoiceReference.MY_LIBRARY)
    }

    private suspend fun findGenreFallback(name: String): CarVoiceMatch? {
        findPlaylist(name)?.let { return it }
        return findWords(name, allowFuzzyTail = true, hints = CarVoiceHints())
    }

    /**
     * The playlist of that name, ignoring case and punctuation, else the one whose
     * name differs only by [playlistKey]'s words. A failed read counts as none.
     */
    private suspend fun findPlaylist(name: String): CarVoiceMatch? {
        val all = boundedOrNull(topSongsWaitMs) { playlists() }.orEmpty()
        return matchPlaylistIn(name, all)
    }

    private fun matchPlaylistIn(name: String, all: List<Playlist>): CarVoiceMatch? {
        val key = normalizeStr(name).ifEmpty { return null }
        val loose = playlistKey(name)
        return (all.firstOrNull { normalizeStr(it.name) == key } ?: all.firstOrNull { playlistKey(it.name) == loose })
            ?.let { CarVoiceMatch(CarVoiceKind.PLAYLIST, it.name, playlistId = it.id) }
    }

    private fun queueOf(q: CatalogQueue?): CarPlayRequest? =
        q?.takeIf { it.tracks.isNotEmpty() }?.let { CarPlayRequest(it.tracks, 0, null, it.context) }

    private suspend fun artist(name: String, preferLibrary: Boolean = false): CarPlayRequest? {
        if (preferLibrary) {
            collectionArtistQueue(name)?.let { return it }
            return queueOf(boundedOrNull(topSongsWaitMs) { artistTopSongs(name) })
        }
        queueOf(boundedOrNull(topSongsWaitMs) { artistTopSongs(name) })?.let { return it }
        return collectionArtistQueue(name)
    }

    private suspend fun collectionArtistQueue(name: String): CarPlayRequest? {
        val all = boundedOrNull(topSongsWaitMs) { songs() }.orEmpty()
        val own = all.filter { voiceArtistsMatch(name, it.artist) }
        return own.takeIf { it.isNotEmpty() }?.let { CarPlayRequest(it, 0, null) }
    }

    private suspend fun findAlbum(title: String, artist: String?, hints: CarVoiceHints): CarVoiceMatch? {
        val preferLibrary = hints.reference == VoiceReference.MY_LIBRARY
        // "latest / debut / 1997 album by Deafheaven"
        if (title.isBlank() && !artist.isNullOrBlank()) {
            val needsYear = hints.sortOrder == VoiceSortOrder.NEWEST ||
                hints.sortOrder == VoiceSortOrder.OLDEST ||
                hints.releaseYearStart != null
            if (preferLibrary) {
                val localMatching = collectionAlbums().filter { voiceArtistsMatch(artist, it.artist) }
                if (localMatching.isNotEmpty()) {
                    val localAsResults = localMatching.map {
                        AlbumSearchResult(title = it.title, artist = it.artist, year = it.year)
                    }
                    val hasAnyYear = localMatching.any { it.year != null && it.year > 0 }
                    if (!needsYear || hasAnyYear) {
                        val localPicked = pickAlbumByHints(localAsResults, artist, hints)
                            ?: if (!needsYear) localAsResults.firstOrNull() else null
                        if (localPicked != null) {
                            return CarVoiceMatch(
                                CarVoiceKind.ALBUM,
                                localPicked.title,
                                artist = localPicked.artist,
                                preferLibrary = true,
                            )
                        }
                    }
                }
                val catalog = searchAlbumsBounded(artist, SEARCH_LIMIT)
                if (localMatching.isNotEmpty()) {
                    val localCatalog = catalog.filter { cat ->
                        localMatching.any { loc ->
                            voiceAlbumTitlesMatch(loc.title, cat.title) && voiceArtistsMatch(loc.artist, cat.artist)
                        }
                    }
                    pickAlbumByHints(localCatalog, artist, hints)?.let { picked ->
                        return CarVoiceMatch(CarVoiceKind.ALBUM, picked.title, artist = picked.artist, preferLibrary = true)
                    }
                }
                return pickAlbumByHints(catalog, artist, hints)?.let { picked ->
                    CarVoiceMatch(CarVoiceKind.ALBUM, picked.title, artist = picked.artist, preferLibrary = true)
                }
            }
            val catalog = searchAlbumsBounded(artist, SEARCH_LIMIT)
            return pickAlbumByHints(catalog, artist, hints)?.let { picked ->
                CarVoiceMatch(CarVoiceKind.ALBUM, picked.title, artist = picked.artist)
            }
        }
        if (title.isBlank()) return null

        val localAlbums = collectionAlbums()
        if (preferLibrary) {
            localAlbums.firstOrNull {
                voiceAlbumTitlesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
            }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = true) }
        }

        val query = listOfNotNull(artist, title).joinToString(" ")
        val searchResult = try {
            searchBothBounded(query, SEARCH_LIMIT)
        } catch (e: NotReadyException) {
            localAlbums.firstOrNull {
                voiceAlbumTitlesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
            }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = preferLibrary) }
            throw e
        }

        // Prefer matching album results (with year preference when given).
        val matchingAlbums = searchResult.albums.filter {
            voiceAlbumTitlesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
        }
        if (matchingAlbums.isNotEmpty()) {
            val chosen = if (hints.releaseYearStart != null) {
                pickAlbumByHints(matchingAlbums, artist, hints) ?: matchingAlbums.first()
            } else {
                matchingAlbums.first()
            }
            return CarVoiceMatch(CarVoiceKind.ALBUM, chosen.title, artist = chosen.artist, preferLibrary = preferLibrary)
        }

        // Check album fields on returned tracks.
        searchResult.tracks.firstOrNull {
            it.album != null &&
                voiceAlbumTitlesMatch(title, it.album) &&
                (artist == null || voiceArtistsMatch(artist, it.artist))
        }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.album!!, artist = it.artist, preferLibrary = preferLibrary) }

        // Check collection albums.
        localAlbums.firstOrNull {
            voiceAlbumTitlesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
        }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = preferLibrary) }

        // Caller gave both title and artist explicitly; keep canonical request as a fallback.
        if (artist != null) {
            return CarVoiceMatch(CarVoiceKind.ALBUM, title, artist = artist, preferLibrary = preferLibrary)
        }
        return null
    }

    private suspend fun findTrack(
        title: String,
        artist: String?,
        query: String?,
        explicitSong: Boolean,
        albumHint: String?,
        hints: CarVoiceHints,
    ): CarVoiceMatch? {
        // Step 1: "Songs by Dad playlist" reads as "X by Y", but names a playlist.
        query?.let { carVoicePlaylistName(it) }?.let { findPlaylist(it) }?.let { return it }

        if (hints.reference == VoiceReference.MY_LIBRARY) {
            val all = boundedOrNull(topSongsWaitMs) { songs() }.orEmpty()
            val localTrack = all.firstOrNull {
                voiceNamesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
            }
            if (localTrack != null) {
                return CarVoiceMatch(
                    kind = CarVoiceKind.SONG,
                    title = localTrack.title,
                    artist = localTrack.artist,
                    album = localTrack.album,
                    durationMs = localTrack.duration,
                    artworkUrl = localTrack.artworkUrl,
                    spotifyId = localTrack.spotifyId,
                    recordingMbid = localTrack.recordingMbid,
                )
            }
            if (!explicitSong && artist != null) {
                collectionAlbums().firstOrNull {
                    voiceAlbumTitlesMatch(title, it.title) && voiceArtistsMatch(artist, it.artist)
                }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = true) }
            }
        }

        // Step 2: parallel track + album search.
        val searchQuery = listOfNotNull(artist, title, albumHint).joinToString(" ")
        val result = searchBothBounded(searchQuery, SEARCH_LIMIT)

        // Step 3: exact song match (preferring albumHint when present).
        val exactSongs = result.tracks.filter {
            voiceNamesMatch(title, it.title) && (artist == null || voiceArtistsMatch(artist, it.artist))
        }
        if (exactSongs.isNotEmpty()) {
            val preferred = if (!albumHint.isNullOrBlank()) {
                exactSongs.firstOrNull { it.album != null && voiceAlbumTitlesMatch(albumHint, it.album) } ?: exactSongs.first()
            } else {
                exactSongs.first()
            }
            return songMatch(preferred)
        }

        // Step 4: album match (unless the user explicitly said "the song / track ...").
        if (!explicitSong && artist != null) {
            result.albums.firstOrNull {
                voiceAlbumTitlesMatch(title, it.title) && voiceArtistsMatch(artist, it.artist)
            }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist) }

            result.tracks.firstOrNull {
                it.album != null && voiceAlbumTitlesMatch(title, it.album) && voiceArtistsMatch(artist, it.artist)
            }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.album!!, artist = it.artist) }

            collectionAlbums().firstOrNull {
                voiceAlbumTitlesMatch(title, it.title) && voiceArtistsMatch(artist, it.artist)
            }?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist) }
        }

        // Step 5: relaxed song match guarded against short substring hijacks.
        selectBestMatch(result.tracks, title, artist.orEmpty(), titleOf = { it.title }, artistOf = { it.artist })
            ?.takeIf { isReasonableSubstringTrack(title, it.title) }
            ?.let { return songMatch(it) }

        // Step 6: never take the first result (#520). A guessed "X by Y" ("Stand by Me")
        // searches the raw words without a fuzzy tail so unmatched "Foo by Bar" misses cleanly.
        return query?.let { findWords(it, allowFuzzyTail = false, hints = hints) }
    }

    private suspend fun findWords(
        query: String,
        allowFuzzyTail: Boolean,
        hints: CarVoiceHints,
    ): CarVoiceMatch? {
        val playlistName = carVoicePlaylistName(query)
        playlistName?.let { findPlaylist(it) }?.let { return it }

        val preferLibrary = hints.reference == VoiceReference.MY_LIBRARY
        if (preferLibrary) {
            findPlaylist(query)?.let { return it }
            collectionAlbums().firstOrNull { voiceAlbumTitlesMatch(query, it.title) }
                ?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = true) }
            val all = boundedOrNull(topSongsWaitMs) { songs() }.orEmpty()
            all.firstOrNull { voiceArtistsMatch(query, it.artist) }
                ?.let { return CarVoiceMatch(CarVoiceKind.ARTIST, it.artist, preferLibrary = true) }
            all.firstOrNull { voiceNamesMatch(query, it.title) }
                ?.let {
                    return CarVoiceMatch(
                        kind = CarVoiceKind.SONG,
                        title = it.title,
                        artist = it.artist,
                        album = it.album,
                        durationMs = it.duration,
                        artworkUrl = it.artworkUrl,
                        spotifyId = it.spotifyId,
                        recordingMbid = it.recordingMbid,
                    )
                }
        }

        val result = try {
            searchBothBounded(query, SEARCH_LIMIT)
        } catch (e: NotReadyException) {
            return findPlaylist(query) ?: throw e
        }

        val key = normalizeStr(query)
        if (key.isNotEmpty()) {
            // Exact / fuzzy artist.
            val titled = result.tracks.firstOrNull { voiceNamesMatch(query, it.title) }?.let { songMatch(it) }
            val albumFromCatalog = result.albums.firstOrNull { voiceAlbumTitlesMatch(query, it.title) }
                ?.let { CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, fallback = titled, preferLibrary = preferLibrary) }
            val albumFromTracks = result.tracks.firstOrNull { it.album != null && voiceAlbumTitlesMatch(query, it.album) }
                ?.let { CarVoiceMatch(CarVoiceKind.ALBUM, it.album!!, artist = it.artist, fallback = titled, preferLibrary = preferLibrary) }
            val ofAlbum = albumFromCatalog ?: albumFromTracks

            result.tracks.firstOrNull { voiceArtistsMatch(query, it.artist) }
                ?.let { matchedTrack ->
                    return CarVoiceMatch(CarVoiceKind.ARTIST, matchedTrack.artist, fallback = ofAlbum ?: titled ?: songMatch(matchedTrack), preferLibrary = preferLibrary)
                }
            result.albums.firstOrNull { voiceArtistsMatch(query, it.artist) }
                ?.let { return CarVoiceMatch(CarVoiceKind.ARTIST, it.artist, fallback = ofAlbum ?: titled, preferLibrary = preferLibrary) }

            (ofAlbum ?: titled)?.let { return it }
        }

        findPlaylist(query)?.let { return it }
        // A playlist the user doesn't have is a miss, never some other song.
        if (playlistName != null) return null

        // Check collection albums before fuzzy tail.
        collectionAlbums().firstOrNull { voiceAlbumTitlesMatch(query, it.title) }
            ?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.title, artist = it.artist, preferLibrary = preferLibrary) }

        if (!allowFuzzyTail) return null

        // Relevance-gated fallback: never return an unrelated first result.
        val bestAlbum = result.albums
            .map { it to FuzzyMatch.albumScore(query, it.title, it.artist) }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= VOICE_RELEVANCE_FLOOR }
        val bestTrack = result.tracks
            .map { it to FuzzyMatch.trackScore(query, it.title, it.artist) }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= VOICE_RELEVANCE_FLOOR }

        return when {
            bestAlbum != null && (bestTrack == null || bestAlbum.second > bestTrack.second) ->
                CarVoiceMatch(CarVoiceKind.ALBUM, bestAlbum.first.title, artist = bestAlbum.first.artist, preferLibrary = preferLibrary)
            bestTrack != null -> songMatch(bestTrack.first)
            else -> null
        }
    }

    private suspend fun askAi(request: CarVoiceRequest, currentTrack: Track?): AiAskOutcome {
        val interpreter = interpretIntent ?: return AiAskOutcome()
        val utterance = requestUtterance(request) ?: return AiAskOutcome()
        val hints = request.hintsOrNull() ?: CarVoiceHints()
        val allPlaylists = boundedOrNull(topSongsWaitMs) { playlists() }.orEmpty()
        val playlistNames = allPlaylists.map { it.name }
        val outcome = boundedOrNull(answerWaitMs) {
            interpreter(
                CarVoiceIntentInput(
                    utterance = utterance,
                    hints = hints,
                    playlistNames = playlistNames,
                    currentTrackTitle = currentTrack?.title,
                    currentTrackArtist = currentTrack?.artist,
                    currentTrackAlbum = currentTrack?.album,
                ),
            )
        }
        val interpreted = when (outcome) {
            null, CarVoiceIntentOutcome.Unavailable -> return AiAskOutcome(unavailable = true)
            CarVoiceIntentOutcome.Skipped, CarVoiceIntentOutcome.NoMatch -> return AiAskOutcome()
            is CarVoiceIntentOutcome.Interpreted -> outcome.result
        }

        val match = when (interpreted.kind) {
            "album" -> {
                val t = interpreted.title?.takeIf { it.isNotBlank() }
                if (t != null) findAlbum(t, interpreted.artist?.takeIf { it.isNotBlank() }, hints) else null
            }
            "song" -> {
                val t = interpreted.title?.takeIf { it.isNotBlank() }
                if (t != null) {
                    findTrack(t, interpreted.artist?.takeIf { it.isNotBlank() }, query = null, explicitSong = true, albumHint = null, hints = hints)
                } else null
            }
            "artist" -> {
                val ar = (interpreted.artist ?: interpreted.title)?.takeIf { it.isNotBlank() }
                ar?.let { CarVoiceMatch(CarVoiceKind.ARTIST, it, preferLibrary = hints.reference == VoiceReference.MY_LIBRARY) }
            }
            "playlist" -> {
                val pl = (interpreted.playlist ?: interpreted.title)?.takeIf { it.isNotBlank() }
                if (pl != null) matchPlaylistIn(pl, allPlaylists) else null
            }
            "tracks" -> {
                val seeds = interpreted.tracks.filter { it.title.isNotBlank() && it.artist.isNotBlank() }
                if (seeds.isEmpty()) null
                else {
                    // Attach zero-network deterministic fallback so Siri's two-phase
                    // `match` -> `play(match)` falls back the same way Android does if
                    // every AI seed misses `findRequestedTrack`.
                    val fallback = when {
                        request is CarVoiceRequest.Genre -> matchPlaylistIn(request.name, allPlaylists)
                        request is CarVoiceRequest.Words &&
                            request.hints.reference == VoiceReference.CURRENTLY_PLAYING &&
                            isBareCurrentTrackQuery(request.query) ->
                            currentTrack?.artist?.takeIf { it.isNotBlank() }?.let { CarVoiceMatch(CarVoiceKind.ARTIST, it) }
                        else -> null
                    }
                    CarVoiceMatch(
                        kind = CarVoiceKind.TRACKS,
                        title = interpreted.title?.takeIf { it.isNotBlank() } ?: utterance,
                        tracks = seeds,
                        fallback = fallback,
                    )
                }
            }
            else -> null
        }
        return AiAskOutcome(match = match)
    }

    private fun requestUtterance(request: CarVoiceRequest): String? {
        val raw = request.hintsOrNull()?.rawUtterance?.takeIf { it.isNotBlank() }
        if (raw != null) return raw
        return when (request) {
            CarVoiceRequest.Resume -> null
            is CarVoiceRequest.Artist -> request.name.ifBlank { null }
            is CarVoiceRequest.Album -> listOfNotNull(request.title.ifBlank { null }, request.artist).joinToString(" by ").ifBlank { null }
            is CarVoiceRequest.Track -> request.query ?: listOfNotNull(request.title.ifBlank { null }, request.artist).joinToString(" by ").ifBlank { null }
            is CarVoiceRequest.Playlist -> request.name.ifBlank { null }
            is CarVoiceRequest.Genre -> request.query ?: request.name.ifBlank { null }
            is CarVoiceRequest.Words -> request.query.ifBlank { null }
        }
    }

    private fun isBareCurrentTrackQuery(query: String): Boolean {
        val norm = normalizeStr(query)
        return norm.isEmpty() || norm == "morelikethis" || norm == "similartothis" || norm == "likethis"
    }

    private companion object {
        const val SEARCH_LIMIT = 10
        const val TRACK_SEED_CONCURRENCY = 4
    }
}
