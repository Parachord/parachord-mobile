package com.parachord.shared.library

import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Covers and photos for the Collection's cards that came without one (#713),
 * the same on both apps. A card is asked about once it's on screen
 * ([albumShown] / [artistShown]); each album or artist is looked up once a
 * session, and a lookup that threw is asked again next time.
 *
 * What's found is kept in memory only ([looked]): a local-only album or artist
 * has no row to write it to, and nothing derived from files is ever stored.
 * The lookups themselves may update a saved row's art (Android's and iOS's
 * `enrichAlbumArt` / `enrichArtistImage` only update rows that exist).
 */
class CollectionArtLookup(
    private val albumArt: suspend (title: String, artist: String) -> String?,
    private val artistImage: suspend (name: String) -> String?,
    private val scope: CoroutineScope,
) {
    companion object {
        /** [looked]'s key for an album. */
        fun albumArtKey(title: String, artist: String): String =
            "album|${title.trim().lowercase()}|${artist.trim().lowercase()}"

        /** [looked]'s key for an artist. */
        fun artistArtKey(name: String): String = "artist|${name.trim().lowercase()}"

        /** The card's own cover, else the one looked up for it. */
        fun albumCover(card: CollectionAlbum, looked: Map<String, String>): String? =
            card.album.artworkUrl?.takeIf { it.isNotBlank() }
                ?: looked[albumArtKey(card.album.title, card.album.artist)]

        /** The card's own photo, else the one looked up for it. */
        fun artistPhoto(card: CollectionArtist, looked: Map<String, String>): String? =
            card.artist.imageUrl?.takeIf { it.isNotBlank() }
                ?: looked[artistArtKey(card.artist.name)]
    }

    private val _looked = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Covers and photos found this session, by [albumArtKey] / [artistArtKey]. */
    val looked: StateFlow<Map<String, String>> = _looked.asStateFlow()

    private val asked = MutableStateFlow<Set<String>>(emptySet())

    /** An album card came on screen: look its cover up if it has none. */
    fun albumShown(card: CollectionAlbum) {
        if (albumCover(card, _looked.value) != null) return
        val title = card.album.title
        val artist = card.album.artist
        ask(albumArtKey(title, artist)) { albumArt(title, artist) }
    }

    /** An artist card came on screen: look the photo up if it has none. */
    fun artistShown(card: CollectionArtist) {
        if (artistPhoto(card, _looked.value) != null) return
        val name = card.artist.name
        ask(artistArtKey(name)) { artistImage(name) }
    }

    private fun claim(key: String): Boolean {
        var claimed = false
        asked.update { if (key in it) { claimed = false; it } else { claimed = true; it + key } }
        return claimed
    }

    private fun ask(key: String, lookup: suspend () -> String?) {
        if (!claim(key)) return
        scope.launch {
            try {
                val url = lookup()?.takeIf { it.isNotBlank() } ?: return@launch
                _looked.update { it + (key to url) }
            } catch (e: CancellationException) {
                asked.update { it - key }
                throw e
            } catch (e: Exception) {
                Log.w("CollectionArtLookup", "lookup failed for $key: ${e.message}")
                asked.update { it - key }
            }
        }
    }
}
