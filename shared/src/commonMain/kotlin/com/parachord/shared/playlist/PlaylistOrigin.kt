package com.parachord.shared.playlist

import com.parachord.shared.playback.resolverDisplayName
import com.parachord.shared.sync.impliedPlaylistProvider
import com.parachord.shared.sync.linkImportOrigin

/**
 * Where a playlist came from and where it syncs, for its page (desktop's
 * playlist page: "Source: X", then the sync line, #898).
 *
 * The source is the service it's pulled from (its sync source, else the
 * provider its id names), a service it was imported from by link, "A playlist
 * link" for a hosted XSPF, or "An imported file"; a playlist made in Parachord
 * has none. The badges are the services it pushes to: every mirror but the
 * one it's pulled from, so a pulled playlist doesn't name its source twice.
 * Desktop shows no badges at all on a pulled playlist; mobile shows its push
 * mirrors.
 */
object PlaylistOrigin {
    const val HOSTED_LABEL = "A playlist link"
    const val FILE_LABEL = "An imported file"

    /** The provider a playlist is pulled from: its sync source, else the one its id names. */
    fun pullProvider(playlistId: String, syncSourceProvider: String?): String? =
        syncSourceProvider ?: impliedPlaylistProvider(playlistId)

    /** What the source line names, or null for a playlist made in Parachord. */
    fun label(playlistId: String, sourceUrl: String?, pullProvider: String?): String? {
        pullProvider?.let { return resolverDisplayName(it) }
        linkImportOrigin(playlistId)?.let { return resolverDisplayName(it) }
        if (sourceUrl != null || playlistId.startsWith("hosted-xspf-")) return HOSTED_LABEL
        if (playlistId.startsWith("imported-xspf-")) return FILE_LABEL
        return null
    }

    /** The line under the playlist's title. */
    fun sourceLine(label: String): String = "Source: $label"

    /**
     * The "Source: X" line the playlist page shows, or null. A playlist pulled
     * from a service has none: the sync line (#898) starts with that service's
     * icon and says "From X", so the line only repeated it. A playlist link, an
     * imported file or a link import from a service still gets it, since the
     * sync line can't show where those came from.
     */
    fun pageLine(playlistId: String, sourceUrl: String?, pullProvider: String?): String? =
        if (pullProvider != null) null else label(playlistId, sourceUrl, null)?.let(::sourceLine)

    /** The services it pushes to: [mirrors] (provider -> remote id) without [pullProvider]. */
    fun pushMirrors(mirrors: Map<String, String>, pullProvider: String?): Map<String, String> =
        if (pullProvider == null) mirrors else mirrors - pullProvider
}
