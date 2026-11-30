package com.parachord.shared.playlist

import com.parachord.shared.deeplink.PlaylistFetchException
import com.parachord.shared.model.Playlist
import com.parachord.shared.playback.resolverDisplayName
import com.parachord.shared.sync.isLinkImportedPlaylistId
import com.parachord.shared.sync.linkImportOrigin

/**
 * A playlist imported from a link is either kept updated from that link or a
 * snapshot of it, as the person picks when they import (#689, desktop's
 * `playlist-update-mode.js`, parachord#1422). The choice is
 * [Playlist.autoUpdate], local to each client: never synced or pushed.
 *
 * - Kept updated, a hosted XSPF: polled every 5 minutes (`HostedXspfService.pollAll`,
 *   Android's `HostedPlaylistPoller`).
 * - Kept updated, a service link (Spotify, Apple Music, any plugin's playlist):
 *   looked up again once an hour ([PlaylistLinkUpdater]). Never polled as an
 *   XSPF: a service's page isn't one.
 * - Snapshot: never fetched again; it's saved like any playlist.
 *
 * A playlist imported before the choice existed has no `autoUpdate` and keeps
 * what it did: a hosted XSPF updates, a service link is a snapshot.
 */
enum class PlaylistUpdateMode { AUTO, SNAPSHOT }

/** How often a kept-updated service link is looked up again (desktop's `SERVICE_REFRESH_MS`). */
const val SERVICE_LINK_REFRESH_MS: Long = 60L * 60L * 1000L

/**
 * A playlist imported from a service's playlist link (`<provider>-import-…`,
 * [com.parachord.shared.sync.isLinkImportedPlaylistId]) that carries its link.
 * Desktop's `isProviderImportedPlaylist`.
 */
fun isServiceLinkPlaylist(playlist: Playlist): Boolean =
    playlist.sourceUrl != null && isLinkImportedPlaylistId(playlist.id)

/** How [playlist] updates from its link, or null for one not imported from a link. */
fun playlistUpdateMode(playlist: Playlist): PlaylistUpdateMode? {
    if (playlist.sourceUrl == null) return null
    playlist.autoUpdate?.let { return if (it) PlaylistUpdateMode.AUTO else PlaylistUpdateMode.SNAPSHOT }
    return if (isServiceLinkPlaylist(playlist)) PlaylistUpdateMode.SNAPSHOT else PlaylistUpdateMode.AUTO
}

/**
 * A hosted XSPF kept updated from its link: polled every 5 minutes, its link
 * the playlist's truth, the "Hosted" chip shown. Desktop's `isHostedXspf`
 * (auto-pull.js) and `isPolledHostedXspf`: a snapshot XSPF and every service
 * link are not.
 */
fun isHostedXspf(playlist: Playlist): Boolean =
    !isServiceLinkPlaylist(playlist) && playlistUpdateMode(playlist) == PlaylistUpdateMode.AUTO

/**
 * A kept-updated service link due for its hourly lookup: an hour since it was
 * last checked ([lastCheckedAt], successful or not), else since it was created.
 */
fun serviceLinkRefreshDue(playlist: Playlist, lastCheckedAt: Long?, now: Long): Boolean {
    if (!isServiceLinkPlaylist(playlist) || playlistUpdateMode(playlist) != PlaylistUpdateMode.AUTO) return false
    val last = lastCheckedAt ?: playlist.createdAt
    return now - last >= SERVICE_LINK_REFRESH_MS
}

/**
 * The source of a link import is gone for good (#872, desktop's
 * `isSourceGone`): a plug-in's `lookupPlaylist` threw with `reason: 'not-found'`
 * ([PlaylistSourceGoneException]), or a hosted document's server answered 404
 * or 410. Anything else (offline, signed out, a 500) is a failure that retries.
 */
fun isSourceGone(error: Throwable?): Boolean = when (error) {
    is PlaylistSourceGoneException -> true
    is PlaylistFetchException -> hostedStatusIsGone(error.status)
    else -> false
}

/** A hosted document's HTTP status that means it's gone (desktop's `hostedStatusIsGone`). */
fun hostedStatusIsGone(status: Int?): Boolean = status == 404 || status == 410

/**
 * What the person is told when a kept-updated playlist's source is gone and it
 * became a snapshot (desktop's `goneSnapshotMessage`). [serviceName] null for a
 * tracklist document.
 */
fun goneSnapshotMessage(title: String, serviceName: String?): String {
    val where = if (serviceName != null) "on $serviceName" else "at its link"
    return "“$title” is no longer $where, so it’s now a snapshot. Its tracks are kept."
}

/** What the playlist page offers for a link import (desktop's playlist header buttons). */
enum class PlaylistLinkAction(val label: String) {
    CHECK_NOW(PlaylistUpdateCopy.CHECK_NOW),
    STOP_UPDATING(PlaylistUpdateCopy.STOP_UPDATING),
    KEEP_UPDATED(PlaylistUpdateCopy.KEEP_UPDATED),
}

/** The playlist page's line and buttons for a playlist imported from a link. */
data class PlaylistLinkPage(
    val mode: PlaylistUpdateMode,
    val line: String,
    val actions: List<PlaylistLinkAction>,
)

/** The service a link import came from, in words ("Spotify"), or null for a tracklist document. */
fun linkPlaylistServiceName(playlist: Playlist): String? =
    if (isServiceLinkPlaylist(playlist)) linkImportOrigin(playlist.id)?.takeIf { it != "link" }?.let(::resolverDisplayName) else null

/**
 * What the playlist page shows for [playlist], or null when it wasn't imported
 * from a link: kept updated offers Check now and Stop updating, a snapshot
 * Keep updated (desktop: a snapshot has no refresh, since it never changes).
 */
fun playlistLinkPage(playlist: Playlist): PlaylistLinkPage? {
    val mode = playlistUpdateMode(playlist) ?: return null
    val service = linkPlaylistServiceName(playlist)
    val actions = when (mode) {
        PlaylistUpdateMode.AUTO -> listOf(PlaylistLinkAction.CHECK_NOW, PlaylistLinkAction.STOP_UPDATING)
        PlaylistUpdateMode.SNAPSHOT -> listOf(PlaylistLinkAction.KEEP_UPDATED)
    }
    return PlaylistLinkPage(mode, PlaylistUpdateCopy.pageLine(mode, service ?: if (isServiceLinkPlaylist(playlist)) "its service" else null), actions)
}

/** One choice in the import question. */
data class PlaylistUpdateOption(val mode: PlaylistUpdateMode, val label: String, val hint: String)

/**
 * What to ask before importing a playlist link. [options] empty means a plain
 * confirmation (an external link to a playlist already imported).
 */
data class PlaylistImportQuestion(
    val title: String,
    val description: String,
    val options: List<PlaylistUpdateOption>,
    val confirmLabel: String = PlaylistUpdateCopy.IMPORT,
    val cancelLabel: String = PlaylistUpdateCopy.CANCEL,
)

/**
 * The question to ask before importing [url], or null to import without
 * asking. A link already imported isn't asked again: importing it refreshes
 * it. A `parachord://import` link ([confirmsExternalLink]) is always confirmed,
 * since something outside the app asked for it, and for a new link the
 * question is that confirmation (desktop's `case 'import'`).
 *
 * [serviceName] is the plugin that claims the link as a playlist
 * (`PluginManager.playlistLookupPluginName`), null for a tracklist document.
 */
fun playlistImportQuestion(
    url: String,
    alreadyImported: Boolean,
    confirmsExternalLink: Boolean,
    serviceName: String?,
): PlaylistImportQuestion? {
    val description = if (confirmsExternalLink) PlaylistUpdateCopy.externalLinkDescription(url) else PlaylistUpdateCopy.DESCRIPTION
    return when {
        !alreadyImported -> PlaylistImportQuestion(
            title = PlaylistUpdateCopy.TITLE,
            description = description,
            options = PlaylistUpdateCopy.options(serviceName),
        )
        confirmsExternalLink -> PlaylistImportQuestion(PlaylistUpdateCopy.TITLE, description, options = emptyList())
        else -> null
    }
}

/** The words for the import question and the playlist page (desktop's `playlist-update-dialog.js`). */
object PlaylistUpdateCopy {
    const val TITLE = "Import playlist"
    const val DESCRIPTION = "Keep it updated from its link, or import it as it is today?"
    const val IMPORT = "Import"
    const val CANCEL = "Cancel"
    const val KEEP_IT_UPDATED = "Keep it updated"
    const val SNAPSHOT = "Snapshot"
    const val SNAPSHOT_HINT = "Imports the playlist as it is today. It never changes."

    const val CHECK_NOW = "Check now"
    const val STOP_UPDATING = "Stop updating"
    const val KEEP_UPDATED = "Keep updated"
    const val MODE_CHANGE_FAILED = "Couldn’t change how this playlist updates. Try again."
    const val IMPORT_FAILED = "Couldn’t import the playlist. Check the link and try again."

    /** The two choices; a service link is looked up hourly, an XSPF checked every 5 minutes. */
    fun options(serviceName: String?): List<PlaylistUpdateOption> {
        val where = serviceName ?: "the link"
        val often = if (serviceName != null) "every hour" else "every 5 minutes"
        return listOf(
            PlaylistUpdateOption(
                PlaylistUpdateMode.AUTO,
                KEEP_IT_UPDATED,
                "Checks $where $often. Changes there replace this copy, including edits you make here.",
            ),
            PlaylistUpdateOption(PlaylistUpdateMode.SNAPSHOT, SNAPSHOT, SNAPSHOT_HINT),
        )
    }

    /** Desktop's `parachord://import` confirmation: the link's host and path. */
    fun externalLinkDescription(url: String): String {
        val rest = url.substringAfter("://", url).substringBefore('?').substringBefore('#')
        return "An external link wants to import a playlist from:\n\n$rest"
    }

    /** The playlist page's line under its header for a link import. */
    fun pageLine(mode: PlaylistUpdateMode, serviceName: String?): String = when (mode) {
        PlaylistUpdateMode.AUTO ->
            if (serviceName != null) "Kept updated from $serviceName, checked every hour."
            else "Kept updated from its link, checked every 5 minutes."
        PlaylistUpdateMode.SNAPSHOT -> "A snapshot of its link. It never changes."
    }

    fun updated(name: String) = "Updated “$name”"
    fun nowSnapshot(name: String) = "“$name” is now a snapshot"
    fun checkFailed(name: String) = "Couldn’t check “$name”. Try again."

    /** An import failure in words: a plugin's own lookup failure, else desktop's generic line. Never a raw error. */
    fun importFailed(error: Throwable): String =
        (error as? PlaylistLookupFailedException)?.message ?: IMPORT_FAILED
}
