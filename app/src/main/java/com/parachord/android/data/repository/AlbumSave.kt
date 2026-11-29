package com.parachord.android.data.repository

import com.parachord.android.data.db.entity.AlbumEntity
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackNotice
import com.parachord.shared.library.saveAlbumMessage

/**
 * Saves [album] to the Collection, and says so when a copy of it (the same
 * identity: "X" while "X - EP" is saved) is already there and nothing was
 * written (#713, spec goal 6). Every album save on Android goes through this.
 */
suspend fun LibraryRepository.saveAlbumOrSayAlreadySaved(album: AlbumEntity, playbackController: PlaybackController) {
    saveAlbumMessage(album)?.let { playbackController.showNotice(PlaybackNotice(message = it)) }
}
