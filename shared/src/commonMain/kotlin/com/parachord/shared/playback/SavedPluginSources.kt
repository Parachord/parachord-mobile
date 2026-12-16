package com.parachord.shared.playback

import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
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
