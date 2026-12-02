package com.parachord.shared.repository

import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.model.HistoryAlbum
import com.parachord.shared.model.HistoryTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map

/**
 * The artwork fallback the history and friend lists share: items that came
 * back without a cover get one looked up through [MetadataService], at most
 * [limit] distinct lookups per list. Items sharing a key (the same song
 * listened to twice) share one lookup. Items that already have art, and
 * lookups that find nothing or fail, are left as they are.
 */
internal suspend fun <T> fillMissingArtwork(
    items: List<T>,
    artworkOf: (T) -> String?,
    keyOf: (T) -> String,
    lookup: suspend (T) -> String?,
    withArtwork: (T, String) -> T,
    limit: Int = ARTWORK_LOOKUP_LIMIT,
): List<T> = coroutineScope {
    val needed = items.filter { artworkOf(it) == null }
        .distinctBy(keyOf)
        .take(limit)
    if (needed.isEmpty()) return@coroutineScope items
    // Decoration: the lookups use the background lane, behind taps (#480).
    val found = needed.map { item ->
        async(com.parachord.shared.api.BackgroundRequests) {
            val url = try {
                lookup(item)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            url?.let { keyOf(item) to it }
        }
    }.awaitAll().filterNotNull().toMap()
    items.map { item ->
        if (artworkOf(item) != null) item
        else found[keyOf(item)]?.let { withArtwork(item, it) } ?: item
    }
}

internal const val ARTWORK_LOOKUP_LIMIT = 15

internal fun artworkKey(artist: String, title: String) = "${artist.lowercase()}|${title.lowercase()}"

internal suspend fun MetadataService.fillTrackArtwork(tracks: List<HistoryTrack>): List<HistoryTrack> =
    fillMissingArtwork(
        tracks, { it.artworkUrl }, { artworkKey(it.artist, it.title) },
        { trackArtwork(it.artist, it.title) }, { t, url -> t.copy(artworkUrl = url) },
    )

internal suspend fun MetadataService.fillAlbumArtwork(albums: List<HistoryAlbum>): List<HistoryAlbum> =
    fillMissingArtwork(
        albums, { it.artworkUrl }, { artworkKey(it.artist, it.name) },
        { albumArtwork(it.artist, it.name) }, { a, url -> a.copy(artworkUrl = url) },
    )

/**
 * Track cover via the metadata cascade's track search: only the cover of a result that is this
 * song (title and artist match), never another song's first result. It answers with the first
 * provider whose results give one (Spotify and Last.fm answer in a few hundred ms); it waits for
 * every provider, MusicBrainz's 1 req/s queue included, only when none has. Waiting for the
 * whole search made every lookup queue behind MusicBrainz, so a car page's 2 s wait got none.
 */
suspend fun MetadataService.trackArtwork(artist: String, title: String): String? =
    searchTracksProgressively("$artist $title", limit = 5)
        .map { pickTrackArtwork(it, artist, title) }
        .firstOrNull { it != null }

/** The cover of the best result that is this song and has one; another song's is never taken. */
internal fun pickTrackArtwork(results: List<com.parachord.shared.metadata.TrackSearchResult>, artist: String, title: String): String? {
    val withArt = results.filter { !it.artworkUrl.isNullOrBlank() }
    val best = com.parachord.shared.resolver.selectBestMatch(withArt, title, artist, { it.title }, { it.artist }) ?: return null
    return best.artworkUrl
}

/** Album cover via the metadata cascade's album search, preferring an exact title + artist match. */
internal suspend fun MetadataService.albumArtwork(artist: String, album: String): String? {
    val results = searchAlbums("$artist $album", limit = 3)
    val match = results.firstOrNull { it.title.equals(album, ignoreCase = true) && it.artist.equals(artist, ignoreCase = true) }
        ?: results.firstOrNull { it.title.equals(album, ignoreCase = true) }
        ?: results.firstOrNull()
    return match?.artworkUrl
}
