package com.parachord.shared.model

data class PlaylistTrack(
    val playlistId: String,
    val position: Int,
    val trackTitle: String,
    val trackArtist: String,
    val trackAlbum: String? = null,
    /** Track length in **milliseconds**; becomes [Track.duration] at play time (#349). */
    val trackDuration: Long? = null,
    val trackArtworkUrl: String? = null,
    val trackSourceUrl: String? = null,
    val trackResolver: String? = null,
    val trackSpotifyUri: String? = null,
    val trackSoundcloudId: String? = null,
    val trackSpotifyId: String? = null,
    val trackAppleMusicId: String? = null,
    val trackRecordingMbid: String? = null,
    val addedAt: Long = 0L,
    // Transient (in-memory) ISRC carried from a provider fetch (e.g. Spotify
    // external_ids.isrc) so cross-provider hydration can resolve a recording
    // MBID via MusicBrainz `/isrc/` when the LB mapper is down. NOT a DB column —
    // mirrors the resolver/scrobbler "ISRC lives only on the live track" rule;
    // re-fetched each pass, dropped on any DB round-trip.
    val trackIsrc: String? = null,
)
