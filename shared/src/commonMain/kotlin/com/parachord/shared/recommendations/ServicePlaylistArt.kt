package com.parachord.shared.recommendations

import com.parachord.shared.home.CoverTrack
import com.parachord.shared.home.HistoryMix
import com.parachord.shared.home.lookupPlaylistCoversReport
import com.parachord.shared.model.Track
import com.parachord.shared.playlist.normalizePlaylistUrl

/*
 * The header of an unsaved service playlist's page (Android's
 * ServicePlaylistScreen, iOS's ServicePlaylistView) when the card had no
 * cover of its own: a 2x2 mosaic, built as Home builds a history mix's tile
 * (desktop opens a mix with the tile's image too).
 */

/** The mosaic Home's tile shows for the mix at [url], or empty: the page opens showing it. */
fun mixMosaicFor(mixes: List<HistoryMix>, url: String): List<String> {
    fun key(u: String) = normalizePlaylistUrl(u).trimEnd('/')
    val wanted = key(url)
    return mixes.firstOrNull { key(it.url) == wanted }?.mosaic.orEmpty().take(4)
}

/**
 * Up to four covers for the page's mosaic once its [tracks] loaded: Home's
 * rule ([lookupPlaylistCoversReport]): a track's own cover, else its album's,
 * else its artist's photo. Never fewer covers than [shown] (the tile's
 * mosaic), so lookups that fail can't empty a header that had covers.
 */
suspend fun servicePlaylistMosaic(
    tracks: List<Track>,
    shown: List<String>,
    albumArt: suspend (album: String, artist: String) -> String?,
    artistImage: suspend (artist: String) -> String?,
): List<String> {
    val found = lookupPlaylistCoversReport(
        tracks.map { CoverTrack(it.artist, it.album, it.artworkUrl) }, albumArt, artistImage,
    ).covers.take(4)
    return if (found.size >= shown.size) found else shown
}
