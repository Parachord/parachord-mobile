package com.parachord.shared.playback

import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.metadata.trackAlbumArtist
import com.parachord.shared.model.Track
import com.parachord.shared.resolver.normalizeStr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Tracks to play or queue, and where they came from. */
data class CatalogQueue(val tracks: List<Track>, val context: PlaybackContext)

/**
 * "Play / Queue album" and "Play / Queue top songs" from a context menu, a
 * chart, a friend's page or the DJ chat (#588): the album's or artist's tracks
 * as a queue. One rule for both apps.
 *
 * - **The tracks stay metadata-only** (title, artist, album, length, cover, the
 *   Spotify id and recording MBID the provider gave) and resolve when they
 *   play, as every other metadata-only track does: the next few resolve
 *   ahead ([NextTrackPreparation]), and the play itself resolves a track
 *   nothing has resolved yet. Android used to resolve every track first, one
 *   after another, and drop the ones that missed.
 * - **The context** links back to the page: an album's name is its title and
 *   its id the artist (the album page's own form); an artist's name and id are
 *   the artist.
 */
class CatalogQueues(
    private val metadataService: MetadataService,
    /**
     * The person's own collection (the merged library, `CollectionRepository.songs`):
     * the second answer to "play this artist", and the fastest, since it costs no
     * request. Empty by default, so a caller that has no library still works.
     */
    private val collectionSongs: suspend () -> List<Track> = { emptyList() },
) {

    /** The album's tracks, or null when no provider has a track list. */
    suspend fun album(title: String, artist: String): CatalogQueue? =
        metadataService.loadAlbumTrackList(title, artist)?.let { albumQueue(it, title, artist) }

    /**
     * Something by [name] to play, in the order that costs least and can't be
     * refused for want of a sign-in:
     *
     * 1. their **top songs**, from the services that have them — Last.fm (which
     *    needs a working API key, and drops out entirely while its key is refused)
     *    and Spotify (which needs a connected account);
     * 2. their tracks **already in the collection** — instant, no request;
     * 3. **an album of theirs** from their discography (MusicBrainz, which needs no
     *    key): its track list, in album order.
     *
     * With none of the three there is nothing to play, and the caller says so. A
     * tap that did nothing and said nothing is what this order exists to prevent:
     * a recommended artist used to play only if Last.fm or Spotify answered, so
     * without either the car's tile and the phone's "Play top songs" were silent.
     */
    /**
     * The artist's top [TOP_SONGS] tracks, and nothing else: what a row labelled
     * "Play top 10 tracks" or "Play top songs" promises, and what the car's artist
     * page asks to decide whether it can offer that row at all. Answers null when no
     * service has them — callers that must play *something* use [artistPlay].
     */
    suspend fun artistTopSongs(name: String): CatalogQueue? =
        withTimeoutOrNull(CATALOG_STEP_BUDGET_MS) { topSongs(name) }

    suspend fun artistPlay(name: String): CatalogQueue? =
        // Each network step has its own slice, so a slow or queued catalog lookup
        // can't spend the whole budget and starve the collection answer, which costs
        // nothing and is the one most likely to exist.
        artistTopSongs(name)
            ?: withTimeoutOrNull(COLLECTION_WAIT_MS) { collectionQueue(name) }
            ?: withTimeoutOrNull(DISCOGRAPHY_BUDGET_MS) { discographyQueue(name) }

    /** The artist's top [TOP_SONGS] tracks, or null when no service has them. */
    private suspend fun topSongs(name: String): CatalogQueue? = guarded {
        artistQueue(name, metadataService.getArtistTopTracks(name, TOP_SONGS))
    }

    /**
     * Their tracks in the collection, in album order.
     *
     * The collection is every song the person has (tens of thousands), so a plain
     * case-insensitive substring pass runs first and only its candidates get the
     * full `normalizeStr` comparison. That keeps this on the caller's thread: no
     * dispatcher hop, and nothing like the whole collection normalised on the
     * thread drawing a car's browse tree.
     */
    private suspend fun collectionQueue(name: String): CatalogQueue? = guarded {
        val key = normalizeStr(name)
        if (key.isEmpty()) return@guarded null
        val loose = name.trim().lowercase()
        val mine = collectionSongs().filter { track ->
            val artist = track.artist
            val albumArtist = track.albumArtist
            val candidate = artist.lowercase().contains(loose) ||
                albumArtist?.lowercase()?.contains(loose) == true
            candidate &&
                (normalizeStr(artist) == key ||
                    (albumArtist?.takeIf(String::isNotBlank)?.let { normalizeStr(it) == key } == true))
        }
            // Album, then disc and track: by track number alone two albums of one
            // artist interleave (A1, B1, A2, …).
            .sortedWith(
                compareBy(
                    { it.album.orEmpty().lowercase() },
                    { it.discNumber?.takeIf { d -> d > 0 } ?: 1 },
                    { it.trackNumber ?: 0 },
                ),
            )
        mine.takeIf { it.isNotEmpty() }?.let { CatalogQueue(it, artistContext(name)) }
    }

    /**
     * The first album of theirs that has a track list, as an artist queue. The
     * discography is newest first, so it's their latest release; [DISCOGRAPHY_ALBUM_PROBES]
     * albums are tried before giving up, since MusicBrainz is one request a second.
     */
    private suspend fun discographyQueue(name: String): CatalogQueue? = guarded {
        val albums = metadataService.getArtistAlbums(name, limit = DISCOGRAPHY_ALBUM_PROBES)
        for (album in albums.take(DISCOGRAPHY_ALBUM_PROBES)) {
            val detail = metadataService.loadAlbumTrackList(album.title, album.artist) ?: continue
            val queue = albumQueue(detail, album.title, album.artist) ?: continue
            return@guarded CatalogQueue(queue.tracks, artistContext(name))
        }
        null
    }

    /** A step that throws (offline, a refused key, MusicBrainz rate-limited) is a step with no answer. */
    private suspend fun <T> guarded(step: suspend () -> T?): T? = try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** How many top songs "Play top songs" plays. */
        const val TOP_SONGS = 10

        /** How long one catalog step may take before the next answer is tried. */
        const val CATALOG_STEP_BUDGET_MS = 4_000L

        /** Albums of theirs to ask MusicBrainz for before giving up. */
        const val DISCOGRAPHY_ALBUM_PROBES = 2

        /**
         * The discography step's own slice: three MusicBrainz requests behind a
         * 1 req/s gate (artist search, release-group browse, the album's releases)
         * plus cover enrichment take about 4.3 s, so a 4 s slice could never answer.
         */
        const val DISCOGRAPHY_BUDGET_MS = 7_000L

        /**
         * How long the collection step waits for its snapshot. Both apps already
         * have it in hand; this only stops a rebuild that never lands from leaving a
         * tap suspended with no answer at all.
         */
        const val COLLECTION_WAIT_MS = 1_500L

        fun albumContext(title: String, artist: String) = PlaybackContext(type = "album", name = title, id = artist)

        fun artistContext(name: String) = PlaybackContext(type = "artist", name = name, id = name)

        /** [detail]'s tracks as a queue; null when it has none. [title] and [artist] are what was asked for. */
        fun albumQueue(detail: AlbumDetail, title: String, artist: String): CatalogQueue? {
            val tracks = detail.tracks.map {
                catalogTrack(it, album = it.album ?: title, artworkUrl = detail.artworkUrl)
                    .copy(albumArtist = trackAlbumArtist(it.artist, detail.artist))
            }
            return tracks.takeIf { it.isNotEmpty() }?.let { CatalogQueue(it, albumContext(title, artist)) }
        }

        /** [top] as a queue; null when it's empty. */
        fun artistQueue(name: String, top: List<TrackSearchResult>): CatalogQueue? {
            val tracks = top.map { catalogTrack(it, album = it.album, artworkUrl = null) }
            return tracks.takeIf { it.isNotEmpty() }?.let { CatalogQueue(it, artistContext(name)) }
        }

        /**
         * A metadata-only track for [result]. Its id is the same for the same
         * song wherever it's queued from.
         */
        fun catalogTrack(result: TrackSearchResult, album: String?, artworkUrl: String?): Track = Track(
            id = "catalog:${result.title.lowercase()}|${result.artist.lowercase()}",
            title = result.title,
            artist = result.artist,
            album = album,
            duration = result.duration,
            artworkUrl = result.artworkUrl ?: artworkUrl,
            spotifyId = result.spotifyId,
            recordingMbid = result.mbid,
        )
    }
}
