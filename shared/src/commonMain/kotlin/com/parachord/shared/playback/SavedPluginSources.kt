package com.parachord.shared.playback

import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Track
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackIdOf
import com.parachord.shared.resolver.pluginTrackUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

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

/**
 * The track a recovered source is saved for: its resolver-cache [key], and the
 * [title], [artist] and [album] a resolver is asked with (Android's cache asks
 * its other resolvers for a track it had no sources for yet).
 */
data class RecoveredTrack(val key: String, val title: String, val artist: String, val album: String?)

/**
 * Saves a recovered plug-in source everywhere the app keeps it (#980), the
 * same on both apps: the platform's resolver cache ([replaceCached]), then, when
 * the old and new plug-in ids are both known and differ, the saved rows
 * ([replaceRows], [SavedPluginSources.replace]) and, on [mainContext], the
 * shared queue ([queueManager]) and the platform's current track
 * ([healCurrentTrack], given the [withPluginTrackReplaced] heal).
 *
 * The cache goes first: it's what the next play reads, and it changes even
 * when an id is unknown. This is [StaleStreamRecovery]'s `saveRecovered`.
 */
class RecoveredSourceSaver(
    private val replaceCached: suspend (track: RecoveredTrack, fresh: ResolvedSource) -> Unit,
    private val replaceRows: suspend (pluginId: String, oldId: String, newId: String) -> Unit,
    private val queueManager: () -> QueueManager?,
    private val healCurrentTrack: (heal: (Track) -> Track) -> Unit,
    private val mainContext: CoroutineContext = Dispatchers.Main,
) {
    suspend fun save(track: RecoveredTrack, failed: ResolvedSource?, fresh: ResolvedSource) {
        replaceCached(track, fresh)
        val pluginId = fresh.resolver
        val oldId = pluginTrackIdOf(failed, pluginId) ?: return
        val newId = pluginTrackIdOf(fresh, pluginId) ?: return
        if (oldId == newId) return
        replaceRows(pluginId, oldId, newId)
        val heal = { t: Track -> withPluginTrackReplaced(t, pluginId, oldId, newId) }
        withContext(mainContext) {
            queueManager()?.replaceTracks(heal)
            healCurrentTrack(heal)
        }
    }
}
