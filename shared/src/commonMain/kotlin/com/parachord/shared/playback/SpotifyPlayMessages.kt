package com.parachord.shared.playback

/**
 * What the person sees when a Spotify source doesn't start, on both platforms
 * (Android `SpotifyPlaybackHandler`, iOS `IosSpotifyConnect`). The fallback
 * session shows one only when no other source plays the track
 * ([SourceFallbackSession.recordSpotifyFailed]).
 */
object SpotifyPlayMessages {
    const val PREMIUM_REQUIRED = "Spotify Premium is required for playback"
    const val NOT_ON_PHONE = "Couldn't find Spotify on this phone. Open Spotify and try again."
    const val NO_DEVICE = "Couldn't find a Spotify device. Open Spotify and try again."
}
