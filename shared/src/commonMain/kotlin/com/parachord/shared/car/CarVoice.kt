package com.parachord.shared.car

import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.resolver.selectBestMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Hey Google, play X on Parachord" (Android) and Siri's play intent (iOS):
 * what was asked for, and what it plays. Both platforms read their voice
 * request into [carVoiceRequest] and play [CarVoice.play]'s answer through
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

    /** Anything else said: an artist, an album or a song, found by searching. */
    data class Words(val query: String) : CarVoiceRequest
}

// MediaStore.Audio.*.ENTRY_CONTENT_TYPE, the media-focus values a voice request carries.
const val CAR_VOICE_FOCUS_ARTIST = "vnd.android.cursor.item/artist"
const val CAR_VOICE_FOCUS_ALBUM = "vnd.android.cursor.item/album"
const val CAR_VOICE_FOCUS_AUDIO = "vnd.android.cursor.item/audio"

private val BY_SPLIT = Regex("""^(.+?)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)

fun carVoiceRequest(
    query: String?,
    focus: String?,
    artist: String?,
    album: String?,
    title: String?,
): CarVoiceRequest {
    val q = query?.trim().orEmpty()
    val a = artist?.trim()?.ifEmpty { null }
    val al = album?.trim()?.ifEmpty { null }
    val t = title?.trim()?.ifEmpty { null }
    when (focus) {
        CAR_VOICE_FOCUS_ARTIST -> if (a != null) return CarVoiceRequest.Artist(a)
        CAR_VOICE_FOCUS_ALBUM -> if (al != null) return CarVoiceRequest.Album(al, a)
        CAR_VOICE_FOCUS_AUDIO -> if (t != null) return CarVoiceRequest.Track(t, a)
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

/**
 * How long a voice request waits for the app to start (the playback controller
 * and the plug-in host): once, before the search clock begins.
 */
const val CAR_VOICE_START_WAIT_MS = 20_000L

/** How long the search itself may take; no answer is "not ready", not "not found". */
const val CAR_VOICE_SEARCH_WAIT_MS = 8_000L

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

class CarVoice(
    private val search: suspend (String, Int) -> List<TrackSearchResult>,
    private val artistTopSongs: suspend (String) -> CatalogQueue?,
    private val album: suspend (String, String) -> CatalogQueue?,
    private val songs: suspend () -> List<Track>,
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

    /** What to play, or null for [CarVoiceRequest.Resume] and when nothing was found. */
    @Throws(Throwable::class)
    suspend fun play(request: CarVoiceRequest): CarPlayRequest? = when (request) {
        CarVoiceRequest.Resume -> null
        is CarVoiceRequest.Artist -> artist(request.name)
        is CarVoiceRequest.Album -> albumPlay(request.title, request.artist)
        is CarVoiceRequest.Track -> track(request.title, request.artist, request.query)
        is CarVoiceRequest.Words -> words(request.query)
    }

    private fun queueOf(q: CatalogQueue?): CarPlayRequest? =
        q?.takeIf { it.tracks.isNotEmpty() }?.let { CarPlayRequest(it.tracks, 0, null, it.context) }

    private suspend fun artist(name: String): CarPlayRequest? {
        queueOf(boundedOrNull(topSongsWaitMs) { artistTopSongs(name) })?.let { return it }
        val key = normalizeStr(name)
        val own = songs().filter { normalizeStr(it.artist) == key }
        return own.takeIf { it.isNotEmpty() }?.let { CarPlayRequest(it, 0, null) }
    }

    private suspend fun albumPlay(title: String, artist: String?): CarPlayRequest? {
        val owner = artist ?: searchBounded(title, SEARCH_LIMIT)
            .firstOrNull { it.album != null && normalizeStr(it.album) == normalizeStr(title) }?.artist
            ?: return null
        return queueOf(boundedOrNull(topSongsWaitMs) { album(title, owner) })
    }

    private suspend fun track(title: String, artist: String?, query: String?): CarPlayRequest? {
        val results = searchBounded(listOfNotNull(artist, title).joinToString(" "), SEARCH_LIMIT)
        val best = selectBestMatch(results, title, artist.orEmpty(), titleOf = { it.title }, artistOf = { it.artist })
            // Never the first result (#520). A guessed "X by Y" ("Stand by Me") is
            // searched as the words said.
            ?: return query?.let { words(it) }
        return CarPlayRequest(listOf(carVoiceTrack(best)), 0, null)
    }

    private suspend fun words(query: String): CarPlayRequest? {
        val results = searchBounded(query, SEARCH_LIMIT)
        if (results.isEmpty()) return null
        val key = normalizeStr(query)
        if (key.isNotEmpty()) {
            results.firstOrNull { normalizeStr(it.artist) == key }?.let { hit ->
                artist(hit.artist)?.let { return it }
            }
            results.firstOrNull { it.album != null && normalizeStr(it.album) == key }?.let { hit ->
                queueOf(boundedOrNull(topSongsWaitMs) { album(hit.album!!, hit.artist) })?.let { return it }
            }
        }
        // A song whose title is the words, before the search's own first result.
        val track = results.firstOrNull { key.isNotEmpty() && normalizeStr(it.title) == key } ?: results.first()
        return CarPlayRequest(listOf(carVoiceTrack(track)), 0, null)
    }

    private companion object {
        const val SEARCH_LIMIT = 10
    }
}
