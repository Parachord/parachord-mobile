package com.parachord.shared.library

import com.parachord.shared.model.Track
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.resolver.validateIsrc
import com.parachord.shared.sync.SyncTrackMatch
import kotlin.math.abs

/** Services round the same recording a second or two apart (desktop's `LENGTH_TOLERANCE_S`). */
private const val LENGTH_TOLERANCE_MS = 3_000L

/** Whether two lengths in milliseconds are one recording's, or null when either is unknown. */
fun lengthsFit(aMs: Long?, bMs: Long?): Boolean? {
    val a = aMs?.takeIf { it > 0 } ?: return null
    val b = bMs?.takeIf { it > 0 } ?: return null
    return abs(a - b) <= LENGTH_TOLERANCE_MS
}

/**
 * Is this song saved, whatever release it was saved from (#1013)? A port of
 * desktop's `same-recording.js` and the song lookups in `collection-ids.js`
 * (parachord#1240). The album and single versions of a song are one saved song
 * when they're the same recording. A radio edit, a live cut or an early EP's
 * shorter take shares the name and is another song.
 *
 * Library sync keeps its own rule ([SyncTrackMatch]): two real albums are two
 * rows there.
 */
object SavedSongs {

    // A title that only says which release it's from. Live, remix, edit and
    // remaster name another recording, so they stay in the title.
    private val VERSION_LABEL = Regex(
        """\s*(?:[(\[]\s*(?:single|album)\s+version\s*[)\]]|\s[-–—]\s*(?:single|album)\s+version)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private fun titleKey(title: String): String {
        // This runs over the whole collection, so the regex only when a label could be there.
        if (!title.contains("version", ignoreCase = true)) return CollectionLibrary.nameOf(title)
        return CollectionLibrary.nameOf(title.replace(VERSION_LABEL, "")).ifEmpty { CollectionLibrary.nameOf(title) }
    }

    /** The same artist and title, "(Single Version)" and "(Album Version)" aside. */
    private fun sameSongName(a: Track, b: Track): Boolean {
        val title = titleKey(a.title)
        if (title.isEmpty() || title != titleKey(b.title)) return false
        val artist = CollectionLibrary.nameOf(a.artist)
        return artist.isNotEmpty() && artist == CollectionLibrary.nameOf(b.artist)
    }

    /**
     * Whether two tracks are one recording: the same names, then the same ISRC
     * when both have one, else lengths within 3 seconds. No evidence is no.
     *
     * A row's ISRC may have come from a source that was another version (the
     * 6:47 album cut's code on the 3:35 one), and nothing on the row says so.
     * So an equal ISRC doesn't count when both lengths are known and disagree.
     */
    fun sameRecording(a: Track, b: Track): Boolean {
        if (!sameSongName(a, b)) return false
        val fit = lengthsFit(a.duration, b.duration)
        val isrcA = validateIsrc(a.isrc)
        val isrcB = validateIsrc(b.isrc)
        if (isrcA != null && isrcB != null) return isrcA == isrcB && fit != false
        return fit == true
    }

    // The same title on the same release. Desktop's ids are built from artist,
    // title and album, so its id lookup already covers this; mobile's aren't.
    private fun sameRelease(a: Track, b: Track): Boolean {
        val album = normalizeStr(a.album)
        return album.isNotEmpty() && album == normalizeStr(b.album) &&
            CollectionLibrary.nameOf(a.title) == CollectionLibrary.nameOf(b.title) &&
            CollectionLibrary.nameOf(a.artist).let { it.isNotEmpty() && it == CollectionLibrary.nameOf(b.artist) } &&
            !SyncTrackMatch.isPlaceholderAlbum(a) && !SyncTrackMatch.isPlaceholderAlbum(b)
    }

    private fun sameName(a: String, b: String): Boolean =
        a.isNotBlank() && a.trim().lowercase() == b.trim().lowercase()

    /**
     * The saved row for [track] among [saved], or null: its own row, the same
     * title on the same release, the same recording, then the same names when
     * either side has no real album.
     */
    fun find(saved: List<Track>, track: Track): Track? {
        saved.firstOrNull { it.id == track.id }?.let { return it }
        saved.firstOrNull { sameRelease(it, track) }?.let { return it }
        saved.firstOrNull { sameRecording(it, track) }?.let { return it }
        val named = saved.filter { sameName(it.artist, track.artist) && sameName(it.title, track.title) }
        if (SyncTrackMatch.isPlaceholderAlbum(track)) return named.firstOrNull()
        return named.firstOrNull { SyncTrackMatch.isPlaceholderAlbum(it) }
    }

    /**
     * Every saved row of that song: what unloving it clears. A collection can
     * hold both versions, and clearing one would leave the heart on.
     */
    fun copies(saved: List<Track>, track: Track): List<Track> {
        val found = find(saved, track) ?: return emptyList()
        return saved.filter { row ->
            row.id == found.id || sameRecording(row, track) || sameRecording(row, found) ||
                sameRelease(row, track) || sameRelease(row, found)
        }
    }

    /** Changes when the answer for [track] could: what a heart watches to ask again. */
    fun heartKey(track: Track): String =
        listOf(track.id, track.title, track.artist, track.album, track.duration, track.isrc, track.resolver)
            .joinToString("\u0001")
}
