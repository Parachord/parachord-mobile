package com.parachord.shared.home

import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Each Jump back in tile's art by [jumpTileKey]: the shared [jumpTileArt],
 * else the art [found] by [JumpTileArtLookup] for a tile that had none.
 */
fun jumpTilesArt(tiles: List<JumpTile>, loves: List<Track>, found: Map<String, JumpTileArt>): Map<String, JumpTileArt> =
    tiles.associate { tile ->
        val key = jumpTileKey(tile)
        val art = jumpTileArt(tile, loves)
        key to if (art.isEmpty) found[key] ?: art else art
    }

/**
 * Art asked for as something comes on screen. Each key is asked once per
 * session, and an answer of null is final; a lookup that threw is asked again
 * the next time it shows.
 */
private class ShownLookup<T : Any>(private val scope: CoroutineScope) {
    private val _found = MutableStateFlow<Map<String, T>>(emptyMap())
    val found: StateFlow<Map<String, T>> = _found.asStateFlow()

    private val mutex = Mutex()
    private val asked = mutableSetOf<String>()

    /** [what] names the thing in the log. */
    fun shown(key: String, what: String, lookup: suspend () -> T?) {
        if (key in _found.value) return
        scope.launch {
            if (!mutex.withLock { asked.add(key) }) return@launch
            try {
                lookup()?.let { art -> _found.update { it + (key to art) } }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { mutex.withLock { asked.remove(key) } }
                throw e
            } catch (e: Exception) {
                mutex.withLock { asked.remove(key) }
                Log.w(TAG, "Art for '$what' failed: ${e.message}")
            }
        }
    }

    private companion object {
        const val TAG = "ShownLookup"
    }
}

/**
 * Looks up the cover of an album that came on screen without one, as the
 * Recommendations album cards do. Jump back in's album tiles follow desktop
 * Home's `requestArt`; the halves' cards are a mobile addition (desktop leaves
 * them to their feeds), asked only once a feed has finished without a cover
 * (`halfCardNeedsArt`), so they don't compete with the feed's own lookups on
 * the MusicBrainz queue. Each key is
 * asked once per session; a lookup that threw is asked again the next time it
 * shows. [lookup] is the platform's album-art search
 * (`ImageEnrichmentService.lookupAlbumArt`).
 */
class ShownAlbumArtLookup(
    scope: CoroutineScope,
    private val lookup: suspend (album: String, artist: String) -> String?,
) {
    private val lookups = ShownLookup<String>(scope)

    /** Covers found so far, by the key each was shown under. */
    val found: StateFlow<Map<String, String>> = lookups.found

    /** An album with no cover came on screen under [key]. Blank names ask nothing. */
    fun shown(key: String, album: String, artist: String) {
        if (album.isBlank() || artist.isBlank()) return
        lookups.shown(key, album) { lookup(album, artist)?.trim()?.ifEmpty { null } }
    }
}

/**
 * Looks up the art of a Jump back in tile that came on screen without any: an
 * album's cover ([lookup], the platform's album-art search), or an unsaved
 * playlist's cover or mosaic ([unsavedArt], the platform's [unsavedPlaylistArt]).
 * Each tile is asked once per session, by [jumpTileKey]; a lookup that threw is
 * asked again the next time it shows.
 */
class JumpTileArtLookup(
    scope: CoroutineScope,
    private val unsavedArt: suspend (PlaybackContext) -> JumpTileArt,
    private val lookup: suspend (album: String, artist: String) -> String?,
) {
    private val lookups = ShownLookup<JumpTileArt>(scope)

    /** Art found so far, by [jumpTileKey]. */
    val found: StateFlow<Map<String, JumpTileArt>> = lookups.found

    /** A tile came on screen showing [art]. Only an album or unsaved playlist tile with no art asks. */
    fun shown(tile: JumpTile, art: JumpTileArt) {
        if (!art.isEmpty) return
        when (tile) {
            is JumpTile.Album -> {
                val (album, artist) = tile.album.album to tile.album.artist
                if (album.isBlank() || artist.isBlank()) return
                lookups.shown(jumpTileKey(tile), album) {
                    lookup(album, artist)?.trim()?.ifEmpty { null }?.let { JumpTileArt(imageUrl = it) }
                }
            }
            is JumpTile.UnsavedPlaylist ->
                lookups.shown(jumpTileKey(tile), tile.context.name) { unsavedArt(tile.context).takeUnless { it.isEmpty } }
            is JumpTile.Playlist, is JumpTile.Loves, is JumpTile.Mix -> Unit
        }
    }
}
