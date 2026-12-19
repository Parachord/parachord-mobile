package com.parachord.shared.home

import com.parachord.shared.deeplink.ResolvedProtocolPlay
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT
import com.parachord.shared.recommendations.servicePlaylistTracks

/**
 * The art of a Jump back in tile for the unsaved playlist played under
 * [context]: its own cover, else a mosaic of its tracks' covers (desktop's
 * order for a playlist tile: `coverArt`, then the 2x2). A service playlist is
 * looked up by its link ([resolve]), a ListenBrainz weekly playlist, which has
 * no cover of its own, by its id ([weeklyTracks]): the loads its Play uses.
 *
 * Desktop's tile only shows the cover the playlist was opened with; the context
 * here carries none, so the lookup's is used, and the mosaic is built as Home
 * builds a history mix's ([playlistCoversOrThrow]).
 *
 * It throws, so [JumpTileArtLookup] asks again, when the playlist didn't load
 * (both loads answer a failed request with nothing) or when no cover came back
 * because a cover lookup failed.
 */
suspend fun unsavedPlaylistArt(
    context: PlaybackContext,
    albumArt: suspend (album: String, artist: String) -> String?,
    artistImage: suspend (artist: String) -> String?,
    weeklyTracks: suspend (listenBrainzId: String) -> List<Track>,
    resolve: suspend (url: String) -> ResolvedProtocolPlay?,
): JumpTileArt {
    val id = context.id.orEmpty()
    val tracks = when (context.type) {
        SERVICE_PLAYLIST_CONTEXT -> {
            val play = resolve(id)
            play?.albumArt?.trim()?.ifEmpty { null }?.let { return JumpTileArt(imageUrl = it) }
            play?.let { servicePlaylistTracks(it) }.orEmpty()
        }
        else -> weeklyTracks(id)
    }
    if (tracks.isEmpty()) throw IllegalStateException("No tracks found for unsaved playlist '${context.name}'")
    return JumpTileArt(mosaic = playlistCoversOrThrow("unsaved playlist '${context.name}'", tracks, albumArt, artistImage))
}
