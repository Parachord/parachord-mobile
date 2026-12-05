package com.parachord.android.playback

import com.parachord.shared.recommendations.RecommendationCopy

/**
 * A context menu's "Play top songs" / "Play album" that came back empty, said out
 * loud. Ten screens and every album menu share this one wording (#937): an artist
 * with nothing playable is "Nothing by X to play", an album whose track list nobody
 * could supply is "Couldn’t load X" — never a tap that closes the menu and does
 * nothing at all.
 */
internal fun PlaybackController.showNoArtistTracks(artistName: String) {
    showNotice(PlaybackNotice(RecommendationCopy.artistNoTracks(artistName)))
}

internal fun PlaybackController.showAlbumNotLoadable(title: String) {
    showNotice(PlaybackNotice(RecommendationCopy.couldntLoad(title)))
}
