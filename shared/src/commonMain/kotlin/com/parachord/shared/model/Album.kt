package com.parachord.shared.model

data class Album(
    val id: String,
    val title: String,
    val artist: String,
    val artworkUrl: String? = null,
    val year: Int? = null,
    val trackCount: Int? = null,
    val addedAt: Long = 0L,
    val spotifyId: String? = null,
    /** MusicBrainz release-group id, when the save knew it ([com.parachord.shared.library.SavedRowFields]). */
    val releaseGroupMbid: String? = null,
)
