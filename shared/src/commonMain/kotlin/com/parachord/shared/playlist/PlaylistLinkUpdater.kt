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
 * - [checkNow]: the Auto-update menu's Refresh now, either kind.
 * - [setMode]: the menu's "Keep updated from its link" switch. Turning it on checks at once.
 * - A source that's gone (#872, desktop's `snapshotGoneSource`): when a
 *   kept-updated playlist's check says its source is gone for good
 *   ([isSourceGone]: a plug-in's `not-found`, a hosted document's 404 or 410),
 *   it becomes a snapshot, keeps its tracks, and the person is told once
 *   ([notify], [goneSnapshotMessage]); Refresh now says it as its answer instead.
 *   Told once needs no flag: a snapshot is never checked again. Any other
 *   failure keeps it kept updated. The hosted pollers use [markGone] for the
 *   same rule.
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
    /** Shows a message in the app's notice (Android's snackbar, iOS's coordinator notice). */
    private val notify: (String) -> Unit = {},
) {
    private val running = Mutex()

    /**
     * Look the playlist's link up now. Returns whether its tracks changed;
     * throws when the link couldn't be loaded, so the page can say so.
     */
    suspend fun checkNow(playlistId: String): Boolean = checkNow(playlistId, notifyGone = true)

    private suspend fun checkNow(playlistId: String, notifyGone: Boolean): Boolean {
        val playlist = findPlaylist(playlistId) ?: return false
        return check(playlist, notifyGone)
    }

    /**
     * A kept-updated [playlist]'s source is gone: make it a snapshot, keeping
     * its tracks, and tell the person (desktop's `snapshotGoneSource`). Does
     * nothing for a playlist that isn't kept updated. Returns whether it did.
     */
    suspend fun markGone(playlist: Playlist, serviceName: String?): Boolean =
        markGone(playlist, serviceName, notifyGone = true)

    private suspend fun markGone(playlist: Playlist, serviceName: String?, notifyGone: Boolean): Boolean {
        if (playlistUpdateMode(playlist) != PlaylistUpdateMode.AUTO) return false
        saveAutoUpdate(playlist.id, false)
        Log.w(TAG, "'${playlist.name}' is gone from its source; now a snapshot")
        if (notifyGone) notify(goneSnapshotMessage(playlist.name, serviceName))
        return true
    }

    /** Switch a link import between kept updated and a snapshot. Kept updated is checked at once (throws as [checkNow]). */
    suspend fun setMode(playlistId: String, mode: PlaylistUpdateMode) {
        saveAutoUpdate(playlistId, mode == PlaylistUpdateMode.AUTO)
        if (mode == PlaylistUpdateMode.AUTO) checkNow(playlistId)
    }

    /**
     * Do what the playlist page's Auto-update menu asks (its switch or Refresh
     * now) and say how it went, in words both apps show as they are. Never throws.
     */
    suspend fun perform(playlistId: String, action: PlaylistLinkAction): String {
        val name = findPlaylist(playlistId)?.name ?: ""
        return when (action) {
            PlaylistLinkAction.CHECK_NOW -> try {
                checkNow(playlistId, notifyGone = false)
                PlaylistUpdateCopy.updated(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GoneSnapshot) {
                goneSnapshotMessage(name, e.serviceName)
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
                    check(p, notifyGone = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GoneSnapshot) {
                    // Now a snapshot; the person was told.
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't check '${p.name}' from its link: ${e.message}")
                }
            }
            return due.size
        } finally {
            running.unlock()
        }
    }

    /**
     * Check [playlist] from its link. A source that's gone turns a kept-updated
     * playlist into a snapshot ([markGone]) and throws [GoneSnapshot]; any other
     * failure is rethrown as it is.
     */
    private suspend fun check(playlist: Playlist, notifyGone: Boolean): Boolean {
        if (playlist.sourceUrl == null) return false
        val service = isServiceLinkPlaylist(playlist)
        return try {
            if (service) {
                // Stamped first: a lookup that fails waits an hour like one that worked.
                setLastCheckedAt(playlist.id, now())
                refreshServiceLink(playlist)
            } else {
                checkHostedXspf(playlist)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isSourceGone(e)) throw e
            val serviceName = if (!service) null
                else (e as? PlaylistSourceGoneException)?.serviceName ?: linkPlaylistServiceName(playlist)
            if (!markGone(playlist, serviceName, notifyGone)) throw e
            throw GoneSnapshot(serviceName)
        }
    }

    /** A check found the source gone and the playlist is now a snapshot. */
    private class GoneSnapshot(val serviceName: String?) : Exception("Now a snapshot: its source is gone")

    private companion object {
        const val TAG = "PlaylistLinkUpdater"
    }
}
