package com.parachord.shared.playback

import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Track
import com.parachord.shared.resolver.pluginTrackUrl

/**
 * Heals saved rows after a plug-in names a new id for a track (#980): every
 * Collection track and playlist row still carrying the old
 * `<plugin>:track:<oldId>` placeholder takes the new one. Only the source URL
 * column changes, so sync state and every other column are left alone.
 */
class SavedPluginSources(
    private val trackDao: TrackDao,
    private val playlistTrackDao: PlaylistTrackDao,
) {
    suspend fun replace(pluginId: String, oldId: String, newId: String) {
        if (pluginId.isBlank() || oldId.isBlank() || newId.isBlank() || oldId == newId) return
        val oldUrl = pluginTrackUrl(pluginId, oldId)
        val newUrl = pluginTrackUrl(pluginId, newId)
        trackDao.replacePluginSourceUrl(pluginId, oldUrl, newUrl)
        playlistTrackDao.replacePluginTrackSourceUrl(pluginId, oldUrl, newUrl)
    }
}

/**
 * [track] with [pluginId]'s placeholder for [oldId] swapped for [newId]'s, the
 * rule [SavedPluginSources.replace] applies to saved rows, for an in-memory
 * copy (the queue, the current track). Any other track is returned as is.
 */
fun withPluginTrackReplaced(track: Track, pluginId: String, oldId: String, newId: String): Track {
    if (oldId == newId || track.resolver != pluginId) return track
    if (track.sourceUrl != pluginTrackUrl(pluginId, oldId)) return track
    return track.copy(sourceUrl = pluginTrackUrl(pluginId, newId))
}
