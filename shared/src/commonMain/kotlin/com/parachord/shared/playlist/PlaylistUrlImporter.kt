package com.parachord.shared.playlist

import com.parachord.shared.deeplink.PlaylistUrlKind
import com.parachord.shared.deeplink.ProtocolTrack
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.deeplink.ResolvedProtocolPlay
import com.parachord.shared.deeplink.classifyPlaylistUrl
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.metadata.PlaylistMosaicPaths

/**
 * Imports a playlist from a link, on both apps (the import field and
 * `parachord://import?url=`). It goes through the same resolver as a
 * `parachord://play/playlist` link ([ProviderPlaylistResolver]): the native
 * Spotify and Apple Music lookups, then whichever plugin claims the URL and
 * implements `lookupPlaylist` (SoundCloud sets, any future service), so a new
 * service needs only its `.axe`. A link no service claims is a tracklist
 * document and imports as a hosted XSPF, which is polled for changes.
 *
 * Before this, Android's `PlaylistImportManager` and iOS's
 * `IosContainer.importPlaylistFromUrl` each chose by URL shape
 * (`open.spotify.com` / `music.apple.com`, else XSPF), so a SoundCloud set was
 * fetched as XSPF and failed, and Achordion links and Spotify's editorial
 * playlists, which play from a link, didn't import.
 *
 * A service playlist is saved with `source = "<providerId>-import"`
 * (`spotify-import`, `applemusic-import`, `soundcloud-import`), the id prefix
 * the old importers used, with its link as `sourceUrl` and the person's
 * choice as `autoUpdate` (#689, [PlaylistUpdateMode]): kept updated, it's
 * looked up again hourly ([PlaylistLinkUpdater]); a snapshot never is. The
 * XSPF pollers skip it ([isHostedXspf]). Its id is
 * keyed to the link ([linkImportKey]), so the same link is the same playlist,
 * as desktop's `hosted-<hash(url)>`: a re-import replaces its tracks only when
 * the link's tracklist changed since the last import (the signature kept in
 * `sourceContentHash`), and otherwise leaves it, edits included (#778).
 *
 * A save that must happen once (a recommended playlist's Save, which a later
 * visit can tap again) passes a `savedKey`: the playlist is then saved as
 * `<source>-<savedKey>`, and when a playlist with that id already exists
 * ([findPlaylist]) it is returned as it is and nothing new is saved, as
 * desktop's stable `<resolverId>-rec-<itemId>` id does. A link that falls back
 * to a hosted XSPF ignores the key (the XSPF service names its own rows).
 */
class PlaylistUrlImporter(
    private val providerPlaylists: ProviderPlaylistResolver,
    /** Imports an XSPF URL as a hosted playlist ([HostedXspfService.importHostedXspf]), kept updated or a snapshot. */
    private val importHostedXspf: suspend (url: String, autoUpdate: Boolean?) -> XspfImportResult,
    /** Saves a new playlist with its tracks (`LibraryRepository.createPlaylistWithTracks`). */
    private val createPlaylist: suspend (Playlist, List<Track>) -> Unit,
    /** A saved playlist by id (`PlaylistDao.getById`); checked only for a `savedKey` import. */
    private val findPlaylist: suspend (id: String) -> Playlist?,
    /**
     * The name of the plugin that claims a playlist link and can look it up
     * (`PluginManager.playlistLookupPluginName`), else null. Such a link whose
     * lookup fails is an error, never an XSPF document (desktop's "Could not
     * load playlist"; #778: Amazon answers a plain fetch of its page with 400).
     */
    private val playlistLookupPluginName: suspend (url: String) -> String? = { null },
    /**
     * Replaces a link import's tracks and stores the link's tracklist
     * signature (`LibraryRepository.replaceLinkImportTracks`), when the link's
     * tracklist changed since the last import.
     */
    private val replaceTracks: suspend (playlistId: String, tracks: List<Track>, signature: String) -> Unit = { _, _, _ -> },
    /**
     * The playlist imported from a link (`PlaylistDao.getLinkImport`): by its
     * stored link, or by the id key a service link was saved under.
     */
    private val findLinkImport: suspend (url: String, idKey: String) -> Playlist? = { _, _ -> null },
    /** Stores a link on a service import saved before links were (`PlaylistDao.setSourceUrlIfMissing`). */
    private val storeSourceUrl: suspend (playlistId: String, url: String) -> Unit = { _, _ -> },
) {
    /**
     * Import [rawUrl]. [autoUpdate] is the person's answer to the import
     * question (#689): true kept updated, false a snapshot, null not asked (a
     * link imported again, a recommended playlist's Save), which keeps what
     * the playlist did, or the old default for a new one.
     */
    suspend fun importFromUrl(
        rawUrl: String,
        savedKey: String? = null,
        autoUpdate: Boolean? = null,
        /** The cover a card showed, kept over the lookup's own (a recommended playlist's save, #865). */
        coverArt: String? = null,
    ): XspfImportResult {
        val url = normalizePlaylistUrl(rawUrl)
        Log.d(TAG, "Importing playlist from $url")
        // An Achordion playlist is an XSPF document at its own endpoint: import
        // that, so it's a hosted playlist that follows Achordion's changes.
        (classifyPlaylistUrl(url) as? PlaylistUrlKind.Achordion)?.let { return importHostedXspf(it.xspfUrl, autoUpdate) }
        val play = try {
            providerPlaylists.resolve(url)
        } catch (e: PlaylistSourceGoneException) {
            // A new import of a playlist the service no longer has: a failed import.
            throw PlaylistLookupFailedException(e.serviceName ?: playlistLookupPluginName(url) ?: "its service")
        }
        if (play == null) {
            playlistLookupPluginName(url)?.let { name ->
                Log.w(TAG, "$name claims $url but couldn't load it")
                throw PlaylistLookupFailedException(name)
            }
            return importHostedXspf(url, autoUpdate)
        }
        return save(play, url, savedKey?.takeIf { it.isNotBlank() }, autoUpdate, coverArt)
    }

    /**
     * Whether [rawUrl] is already imported, so the import question isn't asked
     * again (desktop's `isPlaylistLinkImported`): a playlist carries the link,
     * or a service import was saved under its key before links were stored.
     */
    suspend fun isImported(rawUrl: String): Boolean = findImported(rawUrl) != null

    /**
     * The playlist [rawUrl] was imported as: one carrying the link (as given or
     * cleaned), a service import keyed to the link, or, with [savedKey], one
     * saved under that key before links were stored (a recommended playlist).
     */
    suspend fun findImported(rawUrl: String, savedKey: String? = null): Playlist? {
        val url = normalizePlaylistUrl(rawUrl)
        val link = (classifyPlaylistUrl(url) as? PlaylistUrlKind.Achordion)?.xspfUrl ?: url
        val key = linkImportKey(url)
        return findLinkImport(link, key)
            ?: cleanPlaylistLink(link).takeIf { it != link }?.let { findLinkImport(it, key) }
            ?: savedKey?.takeIf { it.isNotBlank() }?.let { findLinkImport(link, it) }
    }

    /**
     * What to ask before importing [rawUrl] ([playlistImportQuestion]), or
     * null to import at once. [confirmsExternalLink] for a
     * `parachord://import` link, which is always confirmed.
     */
    suspend fun importQuestion(rawUrl: String, confirmsExternalLink: Boolean): PlaylistImportQuestion? {
        val url = normalizePlaylistUrl(rawUrl)
        val service = if (classifyPlaylistUrl(url) is PlaylistUrlKind.Achordion) null else playlistLookupPluginName(url)
        return playlistImportQuestion(url, isImported(url), confirmsExternalLink, service)
    }

    /**
     * Look a service-link playlist's link up again and, when its tracklist
     * changed since the last import, replace the tracks (edits included, as
     * desktop's refresh). Throws when the link couldn't be loaded. Returns
     * whether the tracks changed. Works on the playlist's own id, so a saved
     * recommendation (`<source>-rec-…`) is refreshed in place. Throws
     * [PlaylistSourceGoneException], with the plug-in's name, when the service
     * says the playlist is gone.
     */
    suspend fun refreshServiceLink(playlist: Playlist): Boolean {
        val url = playlist.sourceUrl ?: return false
        val play = try {
            providerPlaylists.resolve(url)
        } catch (e: PlaylistSourceGoneException) {
            throw if (e.serviceName != null) e else PlaylistSourceGoneException(playlistLookupPluginName(url))
        } ?: throw PlaylistLookupFailedException(playlistLookupPluginName(url) ?: "its service")
        val provider = play.providerId ?: "link"
        val tracks = play.tracks.mapIndexed { i, t -> protocolPlayTrack(t, provider, i) }
        if (tracks.isEmpty()) throw PlaylistLookupFailedException(playlistLookupPluginName(url) ?: "its service")
        val signature = linkTracklistSignature(tracks)
        if (playlist.sourceContentHash == signature) return false
        replaceTracks(playlist.id, tracks, signature)
        Log.d(TAG, "'${playlist.name}' refreshed from its link: ${tracks.size} tracks")
        return true
    }

    private suspend fun save(
        play: ResolvedProtocolPlay,
        url: String,
        savedKey: String?,
        autoUpdate: Boolean?,
        coverArt: String? = null,
    ): XspfImportResult {
        val provider = play.providerId ?: "link"
        val source = "$provider-import"
        val id = "$source-${savedKey ?: linkImportKey(url)}"
        val tracks = play.tracks.mapIndexed { i, t -> protocolPlayTrack(t, provider, i) }
        val signature = linkTracklistSignature(tracks)
        findPlaylist(id)?.let { existing ->
            // A service import from before links were stored gets its link,
            // so it can be switched to kept updated.
            if (existing.sourceUrl == null) storeSourceUrl(existing.id, cleanPlaylistLink(url))
            // A recommended playlist's Save opens the first copy as it is.
            if (savedKey != null || existing.sourceContentHash == signature) {
                Log.d(TAG, "'${existing.name}' is already saved (id=$id)")
                return XspfImportResult(existing.id, existing.name, existing.trackCount)
            }
            // The same link again, and its tracklist changed since the last
            // import: the copy follows it (desktop's re-import of a link).
            // Unchanged, the user's own edits stay.
            replaceTracks(id, tracks, signature)
            Log.d(TAG, "'${existing.name}' re-imported: ${tracks.size} tracks (id=$id)")
            return XspfImportResult(existing.id, existing.name, tracks.size)
        }
        createPlaylist(
            Playlist(
                id = id,
                name = play.displayName,
                artworkUrl = coverArt ?: play.albumArt ?: tracks.firstOrNull()?.artworkUrl,
                trackCount = tracks.size,
                sourceUrl = cleanPlaylistLink(url),
                sourceContentHash = signature,
                autoUpdate = autoUpdate,
            ),
            tracks,
        )
        Log.d(TAG, "Imported '${play.displayName}' (${tracks.size} tracks, id=$id)")
        return XspfImportResult(id, play.displayName, tracks.size)
    }

    private companion object {
        const val TAG = "PlaylistUrlImporter"
    }
}

/**
 * The key a link import is saved under, so the same link always maps to the same
 * playlist (desktop's `hosted-<hash(url)>`): the link without its fragment and
 * its share-tracking query parameters (`si`, `utm_*`), fingerprinted.
 */
fun linkImportKey(url: String): String =
    "link-" + PlaylistMosaicPaths.coverSignature(listOf(cleanPlaylistLink(url)))

/** A playlist link without its fragment and share-tracking parameters (`si`, `utm_*`): the link a service import keeps. */
fun cleanPlaylistLink(url: String): String {
    val base = normalizePlaylistUrl(url).substringBefore('#')
    val path = base.substringBefore('?')
    val query = base.substringAfter('?', "").split('&')
        .filter { it.isNotBlank() && !it.startsWith("si=") && !it.startsWith("utm_") }
    return if (query.isEmpty()) path.trimEnd('/') else path.trimEnd('/') + "?" + query.joinToString("&")
}

/** The link's tracklist (artist and title, in order) as a fingerprint, to tell a changed link from an unchanged one. */
fun linkTracklistSignature(tracks: List<Track>): String =
    PlaylistMosaicPaths.coverSignature(tracks.map { "${it.artist.lowercase()}\u0000${it.title.lowercase()}" })

/** A plugin claimed the playlist link and couldn't load it (#778). */
class PlaylistLookupFailedException(val serviceName: String) :
    Exception("Couldn’t load that playlist from $serviceName. Try again.")

/**
 * The service says the playlist is gone for good (#872): its plug-in's
 * `lookupPlaylist` threw with `reason: 'not-found'`. [serviceName] is the
 * plug-in's name when known. A kept-updated playlist becomes a snapshot on it
 * ([isSourceGone], [PlaylistLinkUpdater]); any other lookup failure retries.
 */
class PlaylistSourceGoneException(val serviceName: String?) :
    Exception(
        // Shown as it is where a play link fails (#872), so a finished sentence.
        if (serviceName != null) "That playlist is no longer on $serviceName." else "That playlist is no longer at its link.",
    )

/** `spotify:playlist:<id>` becomes its web link; anything else is trimmed. */
fun normalizePlaylistUrl(rawUrl: String): String {
    val url = rawUrl.trim()
    if (url.startsWith("spotify:playlist:")) {
        return "https://open.spotify.com/playlist/" + url.removePrefix("spotify:playlist:").substringBefore("?")
    }
    return url
}

/**
 * A playlist track as the old importers saved it: a Spotify or Apple Music id
 * becomes the track's id and resolver, so it plays without a search; a track
 * with neither (a plugin's playlist) is metadata only and resolves when it plays.
 */
fun protocolPlayTrack(t: ProtocolTrack, provider: String, index: Int): Track = when {
    t.spotifyId != null -> Track(
        id = "spotify:${t.spotifyId}", title = t.title, artist = t.artist, album = t.album,
        albumId = t.albumId, duration = t.durationMs, artworkUrl = t.artworkUrl, resolver = "spotify",
        spotifyId = t.spotifyId, spotifyUri = "spotify:track:${t.spotifyId}",
    )
    t.appleMusicId != null -> Track(
        id = "applemusic:${t.appleMusicId}", title = t.title, artist = t.artist, album = t.album,
        duration = t.durationMs, artworkUrl = t.artworkUrl, resolver = "applemusic", appleMusicId = t.appleMusicId,
    )
    else -> Track(
        id = "$provider-import:${t.artist}:${t.title}:$index", title = t.title, artist = t.artist,
        album = t.album, duration = t.durationMs, artworkUrl = t.artworkUrl,
    )
}
