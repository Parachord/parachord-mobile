package com.parachord.shared.car

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.resolver.selectBestMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * "Hey Google, play X on Parachord" (Android) and Siri's play intent (iOS):
 * what was asked for, and what it plays. Both platforms read their voice
 * request into a [CarVoiceRequest] and play [CarVoice.play]'s answer through
 * the same path as a browse tap.
 */
sealed interface CarVoiceRequest {
    /** "Play Parachord", with nothing named: carry on, or Collection Radio. */
    data object Resume : CarVoiceRequest
    data class Artist(val name: String) : CarVoiceRequest
    data class Album(val title: String, val artist: String?) : CarVoiceRequest
    /**
     * [query] is what was said, kept when "X by Y" was only guessed from it
     * ("Stand by Me"), so a miss can fall back to searching the words.
     */
    data class Track(val title: String, val artist: String?, val query: String? = null) : CarVoiceRequest

    /** One of the user's own playlists, asked for as a playlist. */
    data class Playlist(val name: String) : CarVoiceRequest

    /** Anything else said: an artist, an album, a song or a playlist, found by searching. */
    data class Words(val query: String) : CarVoiceRequest
}

// MediaStore.Audio.*.ENTRY_CONTENT_TYPE, the media-focus values a voice request carries.
const val CAR_VOICE_FOCUS_ARTIST = "vnd.android.cursor.item/artist"
const val CAR_VOICE_FOCUS_ALBUM = "vnd.android.cursor.item/album"
const val CAR_VOICE_FOCUS_AUDIO = "vnd.android.cursor.item/audio"
const val CAR_VOICE_FOCUS_PLAYLIST = "vnd.android.cursor.item/playlist"

private val BY_SPLIT = Regex("""^(.+?)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)

fun carVoiceRequest(
    query: String?,
    focus: String?,
    artist: String?,
    album: String?,
    title: String?,
    playlist: String? = null,
): CarVoiceRequest {
    val q = query?.trim().orEmpty()
    val a = artist?.trim()?.ifEmpty { null }
    val al = album?.trim()?.ifEmpty { null }
    val t = title?.trim()?.ifEmpty { null }
    when (focus) {
        CAR_VOICE_FOCUS_ARTIST -> if (a != null) return CarVoiceRequest.Artist(a)
        CAR_VOICE_FOCUS_ALBUM -> if (al != null) return CarVoiceRequest.Album(al, a)
        CAR_VOICE_FOCUS_AUDIO -> if (t != null) return CarVoiceRequest.Track(t, a)
        CAR_VOICE_FOCUS_PLAYLIST -> (playlist?.trim()?.ifEmpty { null } ?: q.ifEmpty { null })
            ?.let { return CarVoiceRequest.Playlist(it) }
    }
    if (q.isEmpty()) {
        return when {
            t != null -> CarVoiceRequest.Track(t, a)
            al != null -> CarVoiceRequest.Album(al, a)
            a != null -> CarVoiceRequest.Artist(a)
            else -> CarVoiceRequest.Resume
        }
    }
    BY_SPLIT.matchEntire(q)?.let { m ->
        return CarVoiceRequest.Track(m.groupValues[1].trim(), m.groupValues[2].trim(), q)
    }
    return CarVoiceRequest.Words(q)
}

private val PLAYLIST_WORDS = Regex("""^(?:(?:my|the)\s+)?(.+?)\s+playlist$""", RegexOption.IGNORE_CASE)

/** "my Road Trip playlist" → "Road Trip"; null when the words don't end in "playlist" or name nothing. */
fun carVoicePlaylistName(words: String): String? =
    PLAYLIST_WORDS.matchEntire(words.trim())?.groupValues?.get(1)?.trim()
        ?.takeUnless { it.lowercase() == "my" || it.lowercase() == "the" }

private val PLAYLIST_LEAD = Regex("""^(?:my|the)\s+""", RegexOption.IGNORE_CASE)
private val PLAYLIST_TAIL = Regex("""\s+playlist$""", RegexOption.IGNORE_CASE)

/** A playlist's name without the "my", "the" and "playlist" a request loses, so "My Jams" still answers to "jams". */
private fun playlistKey(name: String): String =
    normalizeStr(name.trim().replace(PLAYLIST_LEAD, "").replace(PLAYLIST_TAIL, "")).ifEmpty { normalizeStr(name) }

/** The kind of music Siri heard; [UNKNOWN] for most requests, even "play Radiohead". */
enum class SiriMediaKind { UNKNOWN, SONG, ALBUM, ARTIST, PLAYLIST }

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
): CarVoiceRequest {
    val n = name?.trim()?.ifEmpty { null }
    val a = artist?.trim()?.ifEmpty { null }
    val al = album?.trim()?.ifEmpty { null }
    if (n == null) return carVoiceRequest(null, null, a, al, null)
    return when (kind) {
        SiriMediaKind.PLAYLIST -> CarVoiceRequest.Playlist(n)
        SiriMediaKind.ARTIST -> CarVoiceRequest.Artist(a ?: n)
        SiriMediaKind.ALBUM -> CarVoiceRequest.Album(n, a)
        SiriMediaKind.SONG -> CarVoiceRequest.Track(n, a, if (a == null) n else null)
        SiriMediaKind.UNKNOWN -> when {
            a != null -> CarVoiceRequest.Track(n, a)
            normalizeStr(n) == normalizeStr(appName) -> CarVoiceRequest.Resume
            else -> carVoiceRequest(n, null, null, null, null)
        }
    }
}

/** What a voice request turned out to mean. */
enum class CarVoiceKind { ARTIST, ALBUM, SONG, PLAYLIST, RESUME, COLLECTION_RADIO }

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

/**
 * The whole request, search to top songs: two searches (a guessed "X by Y" that
 * falls back to its words) and the top-songs lookup. Past it, not ready.
 */
const val CAR_VOICE_ANSWER_WAIT_MS = CAR_VOICE_SEARCH_WAIT_MS * 2 + CAR_TOP_TRACKS_WAIT_MS

/** What a voice request came to, for the car to act on or say. */
sealed interface CarVoiceAnswer {
    data class Play(val request: CarPlayRequest) : CarVoiceAnswer

    /** The search answered and the music isn't there: [CarMessages.NOTHING_FOUND_FOR_VOICE]. */
    data object NotFound : CarVoiceAnswer

    /** The app couldn't answer yet (starting, offline, slow): [CarMessages.VOICE_NOT_READY]. */
    data object NotReady : CarVoiceAnswer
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
    request != CarVoiceRequest.Resume -> CarVoicePlan.SEARCH
    hasCurrentTrack -> CarVoicePlan.RESUME_CURRENT
    else -> CarVoicePlan.COLLECTION_RADIO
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
    private val answerWaitMs: Long = CAR_VOICE_ANSWER_WAIT_MS,
) {
    private class NotReadyException : Exception()

    /** The search, bounded: no answer in time, or a failed one, is [CarVoiceAnswer.NotReady]. */
    private suspend fun searchBounded(query: String, limit: Int): List<TrackSearchResult> {
        val found = try {
            withTimeoutOrNull(searchWaitMs) { search(query, limit) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return found ?: throw NotReadyException()
    }

    /** A hit, a miss, or not ready. */
    @Throws(Throwable::class)
    suspend fun answer(request: CarVoiceRequest): CarVoiceAnswer = try {
        withTimeoutOrNull(answerWaitMs) {
            play(request)?.let { CarVoiceAnswer.Play(it) } ?: CarVoiceAnswer.NotFound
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
    suspend fun match(request: CarVoiceRequest): CarVoiceMatchAnswer = try {
        withTimeoutOrNull(answerWaitMs) {
            find(request)?.let { CarVoiceMatchAnswer.Found(it) } ?: CarVoiceMatchAnswer.NotFound
        } ?: CarVoiceMatchAnswer.NotReady
    } catch (e: NotReadyException) {
        CarVoiceMatchAnswer.NotReady
    }

    /** What to play, or null for [CarVoiceRequest.Resume] and when nothing was found. */
    @Throws(Throwable::class)
    suspend fun play(request: CarVoiceRequest): CarPlayRequest? = find(request)?.let { play(it) }

    /** What a match plays, or null when it has nothing (and for the two kinds the caller plays itself). */
    @Throws(Throwable::class)
    suspend fun play(match: CarVoiceMatch): CarPlayRequest? {
        val own = when (match.kind) {
            CarVoiceKind.ARTIST -> artist(match.title)
            CarVoiceKind.ALBUM -> queueOf(boundedOrNull(topSongsWaitMs) { album(match.title, match.artist.orEmpty()) })
            CarVoiceKind.SONG -> CarPlayRequest(listOf(songTrack(match)), 0, null)
            CarVoiceKind.PLAYLIST -> match.playlistId?.let { id -> boundedOrNull(topSongsWaitMs) { playlistPlay(id) } }
            CarVoiceKind.RESUME, CarVoiceKind.COLLECTION_RADIO -> null
        }
        return own ?: match.fallback?.let { play(it) }
    }

    private suspend fun find(request: CarVoiceRequest): CarVoiceMatch? = when (request) {
        CarVoiceRequest.Resume -> null
        is CarVoiceRequest.Artist -> CarVoiceMatch(CarVoiceKind.ARTIST, request.name)
        is CarVoiceRequest.Album -> findAlbum(request.title, request.artist)
        is CarVoiceRequest.Track -> findTrack(request.title, request.artist, request.query)
        is CarVoiceRequest.Playlist -> findPlaylist(request.name)
        is CarVoiceRequest.Words -> findWords(request.query)
    }

    /**
     * The playlist of that name, ignoring case and punctuation, else the one whose
     * name differs only by [playlistKey]'s words. A failed read counts as none.
     */
    private suspend fun findPlaylist(name: String): CarVoiceMatch? {
        val key = normalizeStr(name).ifEmpty { return null }
        val all = boundedOrNull(topSongsWaitMs) { playlists() }.orEmpty()
        val loose = playlistKey(name)
        return (all.firstOrNull { normalizeStr(it.name) == key } ?: all.firstOrNull { playlistKey(it.name) == loose })
            ?.let { CarVoiceMatch(CarVoiceKind.PLAYLIST, it.name, playlistId = it.id) }
    }

    private fun queueOf(q: CatalogQueue?): CarPlayRequest? =
        q?.takeIf { it.tracks.isNotEmpty() }?.let { CarPlayRequest(it.tracks, 0, null, it.context) }

    private suspend fun artist(name: String): CarPlayRequest? {
        queueOf(boundedOrNull(topSongsWaitMs) { artistTopSongs(name) })?.let { return it }
        val key = normalizeStr(name)
        val own = songs().filter { normalizeStr(it.artist) == key }
        return own.takeIf { it.isNotEmpty() }?.let { CarPlayRequest(it, 0, null) }
    }

    private suspend fun findAlbum(title: String, artist: String?): CarVoiceMatch? {
        val owner = artist ?: searchBounded(title, SEARCH_LIMIT)
            .firstOrNull { it.album != null && normalizeStr(it.album) == normalizeStr(title) }?.artist
            ?: return null
        return CarVoiceMatch(CarVoiceKind.ALBUM, title, artist = owner)
    }

    private suspend fun findTrack(title: String, artist: String?, query: String?): CarVoiceMatch? {
        // "Songs by Dad playlist" reads as "X by Y", but names a playlist.
        query?.let { carVoicePlaylistName(it) }?.let { findPlaylist(it) }?.let { return it }
        val results = searchBounded(listOfNotNull(artist, title).joinToString(" "), SEARCH_LIMIT)
        selectBestMatch(results, title, artist.orEmpty(), titleOf = { it.title }, artistOf = { it.artist })
            ?.let { return songMatch(it) }
        // "OK Computer by Radiohead": no such song, but an album of theirs.
        if (artist != null) {
            results.firstOrNull { it.album != null && normalizeStr(it.album) == normalizeStr(title) && normalizeStr(it.artist) == normalizeStr(artist) }
                ?.let { return CarVoiceMatch(CarVoiceKind.ALBUM, it.album!!, artist = it.artist) }
        }
        // Never the first result (#520). A guessed "X by Y" ("Stand by Me") is
        // searched as the words said.
        return query?.let { findWords(it) }
    }

    private suspend fun findWords(query: String): CarVoiceMatch? {
        val playlistName = carVoicePlaylistName(query)
        playlistName?.let { findPlaylist(it) }?.let { return it }
        val results = try {
            searchBounded(query, SEARCH_LIMIT)
        } catch (e: NotReadyException) {
            return findPlaylist(query) ?: throw e
        }
        val key = normalizeStr(query)
        if (key.isNotEmpty()) {
            // A song whose title is the words, before the search's own first result.
            val titled = results.firstOrNull { normalizeStr(it.title) == key }?.let { songMatch(it) }
            val song = titled ?: results.firstOrNull()?.let { songMatch(it) }
            val ofAlbum = results.firstOrNull { it.album != null && normalizeStr(it.album) == key }
                ?.let { CarVoiceMatch(CarVoiceKind.ALBUM, it.album!!, artist = it.artist, fallback = song) }
            results.firstOrNull { normalizeStr(it.artist) == key }
                ?.let { return CarVoiceMatch(CarVoiceKind.ARTIST, it.artist, fallback = ofAlbum ?: song) }
            (ofAlbum ?: titled)?.let { return it }
        }
        findPlaylist(query)?.let { return it }
        // A playlist the user doesn't have is a miss, never some other song.
        return if (playlistName != null) null else results.firstOrNull()?.let { songMatch(it) }
    }

    private companion object {
        const val SEARCH_LIMIT = 10
    }
}
