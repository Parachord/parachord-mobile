package com.parachord.shared.playlist

import com.parachord.shared.model.Playlist
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Save a service's playlist (a recommended playlist, or one opened from there)
 * to the person's playlists without opening it (#865, desktop's
 * `save-service-playlist.js`, parachord#1659). ONE function behind both ways
 * in, on both apps: the card's long-press "Save to Playlists" and the opened
 * playlist's Save, so the two can never save different records.
 *
 * It's the link import ([PlaylistUrlImporter]): it fetches the list and saves
 * the record, resolving nothing. It's saved **kept updated** from its link
 * (`autoUpdate = true`, #689), without asking: a recommended playlist is one
 * the service keeps changing, so the saved copy follows it, looked up again
 * every hour ([PlaylistLinkUpdater]); its page's Stop updating turns it into a
 * snapshot. The cover the card showed rides along, so the saved playlist keeps
 * the image the person saw.
 *
 * Built over lambdas so it's tested without a database or network.
 */
class ServicePlaylistSaver(
    /** The saved playlist this link was imported as, if any ([PlaylistUrlImporter.findImported]). */
    private val findSaved: suspend (url: String) -> Playlist?,
    /**
     * Import the link kept updated, with [coverArt] over the lookup's own
     * cover, and return the saved playlist's id. Throws when it couldn't.
     */
    private val importKeptUpdated: suspend (url: String, coverArt: String?) -> String,
) {
    private val lock = Mutex()
    private val inFlight = mutableSetOf<String>()

    /**
     * Save [url] as [name]. Never throws. The result says what happened and,
     * for [ServicePlaylistSave.Outcome.SAVED] and [ServicePlaylistSave.Outcome.ALREADY],
     * which playlist the Open action opens.
     */
    suspend fun save(url: String?, name: String?, coverArt: String?): ServicePlaylistSave {
        if (url.isNullOrBlank()) return ServicePlaylistSave(ServicePlaylistSave.Outcome.NO_LINK)
        val label = name?.takeIf { it.isNotBlank() } ?: "Playlist"
        // Already saved: no fetch (a re-import would refresh it, the playlist
        // page's job), just a way to it.
        findSaved(url)?.let { saved ->
            return ServicePlaylistSave(ServicePlaylistSave.Outcome.ALREADY, SavePlaylistCopy.already(label), saved.id)
        }
        // A second tap while the first is still saving.
        if (!lock.withLock { inFlight.add(url) }) return ServicePlaylistSave(ServicePlaylistSave.Outcome.BUSY)
        return try {
            val id = importKeptUpdated(url, coverArt?.takeIf { it.isNotBlank() })
            ServicePlaylistSave(ServicePlaylistSave.Outcome.SAVED, SavePlaylistCopy.saved(label), id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Saving a service playlist failed: ${e.message}")
            ServicePlaylistSave(ServicePlaylistSave.Outcome.FAILED, SavePlaylistCopy.FAILED)
        } finally {
            lock.withLock { inFlight.remove(url) }
        }
    }

    private companion object {
        const val TAG = "ServicePlaylistSaver"
    }
}

/** What a save did: its words (null to say nothing) and the playlist Open opens. */
data class ServicePlaylistSave(
    val outcome: Outcome,
    val message: String? = null,
    val playlistId: String? = null,
) {
    enum class Outcome { SAVED, ALREADY, BUSY, FAILED, NO_LINK }

    /** The Open action's label, when there's a playlist to open. */
    val openLabel: String? get() = playlistId?.let { SavePlaylistCopy.OPEN }

    /** The link the Open action follows (`parachord://playlist/<id>`, both apps route it). */
    val openLink: String? get() = playlistId?.let { "parachord://playlist/$it" }
}

/** Desktop's words for saving a service playlist. */
object SavePlaylistCopy {
    const val SAVE_TO_PLAYLISTS = "Save to Playlists"
    const val OPEN = "Open"
    const val FAILED = "Couldn’t save the playlist. Try again."
    fun saved(name: String) = "Saved “$name” to your playlists"
    fun already(name: String) = "“$name” is already in your playlists"
}
