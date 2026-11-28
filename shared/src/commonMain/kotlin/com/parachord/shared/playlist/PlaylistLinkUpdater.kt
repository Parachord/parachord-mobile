package com.parachord.shared.playlist

import com.parachord.shared.model.Playlist
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/**
 * Keeps link-imported playlists up to date, on both apps (#689, desktop's
 * service-link poller and `setPlaylistUpdateMode`):
 *
 * - [refreshDueServiceLinks]: every kept-updated service link an hour after it
 *   was last checked ([serviceLinkRefreshDue]). A failed lookup (signed out,
 *   offline) counts as checked, so it waits an hour too. Hosted XSPFs aren't
 *   here: their own 5-minute poller checks them.
 * - [checkNow]: the playlist page's Check now, either kind.
 * - [setMode]: Stop updating / Keep updated. Keeping it updated checks it at once.
 *
 * Built over lambdas so the rules are tested without a database or network;
 * each app wires them to `PlaylistDao`, [PlaylistUrlImporter.refreshServiceLink],
 * [HostedXspfService.check] and `SettingsStore`'s check times.
 */
class PlaylistLinkUpdater(
    private val findPlaylist: suspend (id: String) -> Playlist?,
    /** Every playlist that carries a link (`PlaylistDao.getHosted`). */
    private val linkPlaylists: suspend () -> List<Playlist>,
    private val saveAutoUpdate: suspend (id: String, autoUpdate: Boolean) -> Unit,
    private val refreshServiceLink: suspend (Playlist) -> Boolean,
    private val checkHostedXspf: suspend (Playlist) -> Boolean,
    private val lastCheckedAt: (id: String) -> Long?,
    private val setLastCheckedAt: suspend (id: String, at: Long) -> Unit,
    private val now: () -> Long = ::currentTimeMillis,
) {
    private val running = Mutex()

    /**
     * Look the playlist's link up now. Returns whether its tracks changed;
     * throws when the link couldn't be loaded, so the page can say so.
     */
    suspend fun checkNow(playlistId: String): Boolean {
        val playlist = findPlaylist(playlistId) ?: return false
        return check(playlist)
    }

    /** Switch a link import between kept updated and a snapshot. Kept updated is checked at once (throws as [checkNow]). */
    suspend fun setMode(playlistId: String, mode: PlaylistUpdateMode) {
        saveAutoUpdate(playlistId, mode == PlaylistUpdateMode.AUTO)
        if (mode == PlaylistUpdateMode.AUTO) checkNow(playlistId)
    }

    /**
     * Do what a playlist page button asks and say how it went, in words both
     * apps show as they are. Never throws.
     */
    suspend fun perform(playlistId: String, action: PlaylistLinkAction): String {
        val name = findPlaylist(playlistId)?.name ?: ""
        return when (action) {
            PlaylistLinkAction.CHECK_NOW -> try {
                checkNow(playlistId)
                PlaylistUpdateCopy.updated(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Check now failed for '$name': ${e.message}")
                PlaylistUpdateCopy.checkFailed(name)
            }
            PlaylistLinkAction.STOP_UPDATING -> try {
                setMode(playlistId, PlaylistUpdateMode.SNAPSHOT)
                PlaylistUpdateCopy.nowSnapshot(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PlaylistUpdateCopy.MODE_CHANGE_FAILED
            }
            PlaylistLinkAction.KEEP_UPDATED -> {
                try {
                    saveAutoUpdate(playlistId, true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return PlaylistUpdateCopy.MODE_CHANGE_FAILED
                }
                perform(playlistId, PlaylistLinkAction.CHECK_NOW)
            }
        }
    }

    /** The hourly lookup of kept-updated service links. Returns how many were checked. Never throws. */
    suspend fun refreshDueServiceLinks(): Int {
        if (!running.tryLock()) return 0
        try {
            val at = now()
            val due = linkPlaylists().filter { serviceLinkRefreshDue(it, lastCheckedAt(it.id), at) }
            for (p in due) {
                try {
                    check(p)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't check '${p.name}' from its link: ${e.message}")
                }
            }
            return due.size
        } finally {
            running.unlock()
        }
    }

    private suspend fun check(playlist: Playlist): Boolean {
        if (playlist.sourceUrl == null) return false
        return if (isServiceLinkPlaylist(playlist)) {
            // Stamped first: a lookup that fails waits an hour like one that worked.
            setLastCheckedAt(playlist.id, now())
            refreshServiceLink(playlist)
        } else {
            checkHostedXspf(playlist)
        }
    }

    private companion object {
        const val TAG = "PlaylistLinkUpdater"
    }
}
