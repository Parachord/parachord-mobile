package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumCover
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import com.parachord.shared.repository.isScannedLocalFile
import com.parachord.shared.resolver.normalizeStr

/**
 * One library the Collection shows but never saves (#713, desktop's library
 * feeds, parachord#1691): local files today, a plug-in's library (#872) later.
 */
data class LibraryFeed(val id: String, val tracks: List<Track>)

/**
 * One card on the Albums tab.
 *
 * [album] is the record the card shows: a saved copy (its id, title, track count
 * and date, with a cover and year filled from another copy or the files), or,
 * for a local-only album, one built from the files with [CollectionLibrary.collectionAlbumId].
 * [key] is the album identity ([CollectionLibrary.albumIdentity]); null for a
 * saved album whose name folds to nothing. [savedIds] lists every saved copy the
 * card stands for (removing the card removes them all); empty for a local-only
 * album. [tracks] is set when the card merges copies or files: the union of
 * saved songs and files, one row per song, in disc and track order; null for a
 * plain saved album. [isLocal] is true only for a local-only album.
 */
data class CollectionAlbum(
    val album: Album,
    val key: String?,
    val savedIds: List<String>,
    val tracks: List<Track>?,
    val isLocal: Boolean,
) {
    val isSaved: Boolean get() = savedIds.isNotEmpty()
}

/**
 * One card on the Artists tab. [key] is the folded name. [trackCount] is the
 * number of local files under the artist (null when none). [isLocal] is true
 * only for an artist known from files alone, who shows unfollowed.
 */
data class CollectionArtist(
    val artist: Artist,
    val key: String,
    val trackCount: Int?,
    val isLocal: Boolean,
)

/**
 * What "Remove from Collection" does to an album card: [hideKey] is the local
 * album to hide (null when the album has no files), [unsaveIds] the saved copies
 * to remove the ordinary way (empty for a local-only album: nothing is written,
 * tombstoned or sent to a service).
 */
data class AlbumRemovalPlan(val hideKey: String?, val unsaveIds: List<String>)

/**
 * The Collection with the local library merged in (#713): a port of desktop's
 * `src/renderer/lib/local-albums.js` (parachord#1532 / #1691); its tests are the
 * vectors in `CollectionLibraryTest`. Pure: no I/O, nothing saved.
 *
 * - **The same song:** the same artist and title through [normalizeStr], and
 *   compatible albums (the same album without a store's " - Single" / " - EP",
 *   or a placeholder on either side; an exact album is preferred). A library row
 *   matches at most one saved row.
 * - **The same album:** the same album artist (else track artist) and title,
 *   folded the same way, so "X" and "X - EP" by one artist are one album.
 * - **The same artist:** the same folded name.
 * - **Showing is not saving.** Nothing here writes; a row, card or artist that
 *   is listed only because of files is never saved, hearted, followed or pushed.
 *
 * Mobile differences, each for a reason:
 * - `Track` has no `sources` map or `filePath`: a merged row is the saved
 *   record with the file's cover, length and file tags (album artist, disc,
 *   track, year) filling its gaps. Its source badges come from the resolver
 *   cache by title and artist. Desktop fills only cover and length; the tags
 *   are filled here because mobile's saved rows carry none, and without them a
 *   merged song would sort and group apart from its file's album.
 * - A hearted file is both a saved row and a library row (#705), which desktop
 *   never has. [mergeSongs] matches the saved rows that aren't files first,
 *   then folds each hearted file into the row already standing for it.
 * - Desktop memoises each row's keys in a global WeakMap. Here each call keys
 *   each row once, in local arrays; nothing is cached between calls.
 */
object CollectionLibrary {

    // Placeholders a tagger or player writes for a file with no album tag,
    // folded like names. "Untitled" and "None" stay: both are real titles.
    private val PLACEHOLDER_TITLES = setOf("Unknown Album", "Unknown", "No Album").map(::nameOf).toSet()

    // Artist names that stand for no one in particular: a compilation's album
    // artist, or what a scanner writes for a file with no artist tag.
    private val PLACEHOLDER_ARTISTS = setOf("Various Artists", "Various", "Unknown Artist", "Unknown").map(::nameOf).toSet()

    private val UNKNOWN_ALBUM = nameOf("Unknown Album")

    // A store's own suffix on an album title (Apple Music's "X - Single" / "X - EP").
    private val STORE_SUFFIX = Regex("""\s+-\s+(single|ep)\s*$""", RegexOption.IGNORE_CASE)

    /** The album card id saved albums use: `album-<title hash>-<artist hash>`. */
    fun collectionAlbumId(title: String, artist: String): String =
        "album-${title.hashCode()}-${artist.hashCode()}"

    // A local-only artist's id; saved artists' ids (`manual-<uuid>`) can't match it.
    private fun localArtistId(key: String): String = "local-artist-$key"

    /**
     * [normalizeStr], with a loop for plain-ASCII names (most tags), which need
     * neither the normalizer nor the regex. Both paths give the same answer
     * (`CollectionLibraryTest`).
     */
    internal fun nameOf(s: String?): String {
        if (s.isNullOrEmpty()) return ""
        for (c in s) if (c.code >= 128) return normalizeStr(s)
        val out = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                in 'a'..'z', in '0'..'9' -> out.append(c)
                in 'A'..'Z' -> out.append(c + 32)
                else -> Unit
            }
        }
        return out.toString()
    }

    /** [com.parachord.shared.sync.SyncTrackMatch.albumKey], with the regex only when a suffix could be there. */
    internal fun albumKey(album: String?): String {
        val t = album?.trim() ?: return ""
        val lower = t.takeLast(6).lowercase()
        val stripped = if (lower.endsWith("single") || lower.endsWith("ep")) t.replace(STORE_SUFFIX, "") else t
        return nameOf(stripped)
    }

    /**
     * An album's identity: `"<artist>:<title>"`, both folded (letters and digits
     * only, so ":" can't occur inside), the title without a store suffix. Null
     * when either side folds to nothing.
     */
    fun albumIdentity(artist: String?, title: String?): String? {
        val a = nameOf(artist)
        val t = albumKey(title)
        return if (a.isNotEmpty() && t.isNotEmpty()) "$a:$t" else null
    }

    /**
     * Whether a track's album is no album: none, blank, "Single", its own
     * source's name, or a tagger's "Unknown Album" / "Unknown" / "No Album".
     */
    fun isJunkAlbumTitle(track: Track): Boolean {
        val album = track.album
        if (album.isNullOrBlank()) return true
        if (AlbumCover.isPlaceholderAlbum(album, listOf(track.resolver))) return true
        return nameOf(album) in PLACEHOLDER_TITLES
    }

    /** The album a track belongs to, or null when its album is missing or a placeholder. */
    fun trackAlbumKey(track: Track): String? {
        if (isJunkAlbumTitle(track)) return null
        return albumIdentity(albumArtistOf(track), track.album)
    }

    // ── internals ────────────────────────────────────────────────────

    /** A track's album artist: its file's tag, else its track artist. */
    internal fun albumArtistOf(track: Track): String =
        track.fileAlbumArtist?.trim()?.takeIf { it.isNotEmpty() } ?: track.artist.trim()

    private fun isJunkArtistName(name: String?): Boolean {
        val n = nameOf(name)
        return n.isEmpty() || n in PLACEHOLDER_ARTISTS
    }

    /** The artist a track is listed under on the Artists tab: its album artist, else its track
     *  artist; null when neither names anyone. Shared with the car's Artists folder. */
    internal fun trackArtistNameOf(track: Track): String? {
        for (name in listOf(track.fileAlbumArtist, track.artist)) {
            if (name != null && !isJunkArtistName(name)) return name.trim()
        }
        return null
    }

    private fun songKey(track: Track): String? {
        val artist = nameOf(track.artist)
        val title = nameOf(track.title)
        return if (artist.isNotEmpty() && title.isNotEmpty()) "$artist\u0000$title" else null
    }

    // A placeholder album for matching: the shared rule, or "Unknown Album"
    // (SyncTrackMatch.isPlaceholderAlbum, with the album key already computed).
    private fun hasPlaceholderAlbum(track: Track, albumKey: String): Boolean =
        albumKey == UNKNOWN_ALBUM || AlbumCover.isPlaceholderAlbum(track.album, listOf(track.resolver))

    /** Album order: disc, then track number. Shared with the car's album and artist folders. */
    internal val byDiscAndTrack = compareBy<Track>({ it.discNumber?.takeIf { d -> d > 0 } ?: 1 }, { it.trackNumber ?: 0 })

    private fun earliest(current: Long, candidate: Long): Long =
        if (candidate > 0 && (current <= 0 || candidate < current)) candidate else current

    /**
     * [base] with [from]'s cover, length and file tags filling its gaps. The
     * same object when there's nothing to fill.
     */
    private fun fillGaps(base: Track, from: Track): Track {
        val art = base.artworkUrl?.takeIf { it.isNotBlank() } ?: from.artworkUrl?.takeIf { it.isNotBlank() } ?: base.artworkUrl
        val duration = base.duration?.takeIf { it > 0 } ?: from.duration?.takeIf { it > 0 } ?: base.duration
        val filled = base.copy(
            artworkUrl = art,
            duration = duration,
            fileAlbumArtist = base.fileAlbumArtist ?: from.fileAlbumArtist,
            discNumber = base.discNumber ?: from.discNumber,
            trackNumber = base.trackNumber ?: from.trackNumber,
            year = base.year ?: from.year,
        )
        return if (filled == base) base else filled
    }

    /**
     * Among [candidates] (indexes, none used), the one [track] matches: the
     * same album first, then any when [track]'s album is a placeholder, then one
     * whose album is a placeholder. -1 for none.
     */
    private inline fun pickCompatible(
        track: Track,
        candidates: List<Int>,
        albumKeyAt: (Int) -> String,
        placeholderAt: (Int) -> Boolean,
    ): Int {
        if (candidates.isEmpty()) return -1
        val ka = albumKey(track.album)
        if (ka.isNotEmpty()) candidates.firstOrNull { albumKeyAt(it) == ka }?.let { return it }
        if (hasPlaceholderAlbum(track, ka)) return candidates[0]
        return candidates.firstOrNull { placeholderAt(it) } ?: -1
    }

    // ── the merges ───────────────────────────────────────────────────

    /**
     * The libraries the Collection shows, as one list (desktop's
     * `mergeLibraryFeeds`). A song in two feeds is one row: the first feed's row
     * with the other's cover and length filling gaps (same song, same rules as
     * [mergeSongs]). Each row matches at most once, and rows within one feed
     * stay apart. A row with no match is the same object; with one feed the
     * result is that feed's own list.
     */
    fun mergeLibraryFeeds(feeds: List<LibraryFeed>): List<Track> {
        val lists = feeds.map { it.tracks }.filter { it.isNotEmpty() }
        if (lists.isEmpty()) return emptyList()
        if (lists.size == 1) return lists[0]
        val out = ArrayList<Track>()
        val outAlbumKeys = ArrayList<String>()
        val byName = HashMap<String, MutableList<Int>>()
        val matched = HashSet<Int>()
        for ((f, list) in lists.withIndex()) {
            val fromThisFeed = ArrayList<Pair<Track, String?>>()
            for (t in list) {
                val k = songKey(t)
                if (f > 0 && k != null) {
                    val candidates = byName[k].orEmpty().filter { it !in matched }
                    val at = pickCompatible(
                        t, candidates,
                        albumKeyAt = { outAlbumKeys[it] },
                        placeholderAt = { hasPlaceholderAlbum(out[it], outAlbumKeys[it]) },
                    )
                    if (at >= 0) {
                        out[at] = fillGaps(out[at], t)
                        matched += at
                        continue
                    }
                }
                fromThisFeed += t to k
            }
            // Rows that didn't merge join after this feed has been read, so a
            // feed never merges two of its own rows.
            for ((t, k) in fromThisFeed) {
                out += t
                outAlbumKeys += albumKey(t.album)
                if (k != null) byName.getOrPut(k) { mutableListOf() } += out.size - 1
            }
        }
        return out
    }

    /**
     * The Songs tab's rows before filter and sort (desktop's
     * `mergeCollectionSongs`): every saved track, and every library track that
     * isn't one of them. A saved track with a matching file is one row, the
     * saved record with the file's gaps filled ([fillGaps]), so its id and heart
     * stay the saved one. Library rows that matched nothing come first, then the
     * saved rows in their order; unmatched rows are the same objects.
     *
     * A hearted file (`inCollection`, #705) is in both lists. The saved rows
     * that aren't files are matched first, as on desktop; then each hearted file
     * is dropped from the saved side, since it's either folded into the saved
     * row that matched it or listed as its own library row. A saved file row
     * missing from [library] stays as a saved row.
     */
    fun mergeSongs(library: List<Track>, saved: List<Track>): List<Track> {
        if (saved.isEmpty()) return library
        if (library.isEmpty()) return saved
        val n = library.size
        val libAlbumKeys = arrayOfNulls<String>(n)
        fun albumKeyAt(i: Int): String = libAlbumKeys[i] ?: albumKey(library[i].album).also { libAlbumKeys[i] = it }
        val byName = HashMap<String, MutableList<Int>>()
        val libraryIds = HashSet<String>(n * 2)
        for ((i, t) in library.withIndex()) {
            songKey(t)?.let { byName.getOrPut(it) { mutableListOf() } += i }
            libraryIds += t.id
        }
        val used = BooleanArray(n)
        val rows = arrayOfNulls<Track>(saved.size)
        // Pass 1: the saved rows that aren't files.
        for ((j, s) in saved.withIndex()) {
            if (isScannedLocalFile(s)) continue
            val k = songKey(s)
            val candidates = if (k == null) emptyList() else byName[k].orEmpty().filter { !used[it] }
            val at = pickCompatible(
                s, candidates,
                albumKeyAt = ::albumKeyAt,
                placeholderAt = { hasPlaceholderAlbum(library[it], albumKeyAt(it)) },
            )
            if (at < 0) {
                rows[j] = s
            } else {
                used[at] = true
                rows[j] = fillGaps(s, library[at])
            }
        }
        // Pass 2: hearted files. In the library, they're already a row (their
        // own, or folded into the saved row that matched them).
        for ((j, s) in saved.withIndex()) {
            if (isScannedLocalFile(s) && s.id !in libraryIds) rows[j] = s
        }
        val out = ArrayList<Track>(n + saved.size)
        for (i in 0 until n) if (!used[i]) out += library[i]
        for (r in rows) if (r != null) out += r
        return out
    }

    /**
     * The file among [files] that is the same song as [track] ([mergeSongs]'
     * rule: the same artist and title, compatible albums, the same album
     * preferred), or null. Un-hearting a merged song uses it to find the hearted
     * file folded into it, which would otherwise keep the row hearted.
     */
    fun sameSongFile(track: Track, files: List<Track>): Track? {
        val k = songKey(track) ?: return null
        val candidates = files.indices.filter { files[it].id != track.id && songKey(files[it]) == k }
        val keys = candidates.associateWith { albumKey(files[it].album) }
        val at = pickCompatible(
            track, candidates,
            albumKeyAt = { keys.getValue(it) },
            placeholderAt = { hasPlaceholderAlbum(files[it], keys.getValue(it)) },
        )
        return if (at < 0) null else files[at]
    }

    /**
     * The library's albums (desktop's `deriveLocalAlbums`), one per album
     * identity, in the order each first appears. A card's artist is its first
     * file's album artist, else track artist; its tracks are the library rows
     * themselves in disc and track order; its cover and year come from the
     * first file that has one; its date is the earliest file's. Files with no
     * album or a placeholder one make no card.
     */
    fun deriveLocalAlbums(library: List<Track>): List<CollectionAlbum> {
        if (library.isEmpty()) return emptyList()
        class Group(val key: String, val title: String, val artist: String) {
            val tracks = ArrayList<Track>()
            var year: Int? = null
            var art: String? = null
            var addedAt: Long = 0L
        }
        val groups = LinkedHashMap<String, Group>()
        for (track in library) {
            val key = trackAlbumKey(track) ?: continue
            val group = groups.getOrPut(key) {
                Group(key, track.album!!.trim(), albumArtistOf(track).ifEmpty { "Unknown Artist" })
            }
            group.tracks += track
            if (group.year == null && track.year != null && track.year > 0) group.year = track.year
            if (group.art == null && !track.artworkUrl.isNullOrBlank()) group.art = track.artworkUrl
            group.addedAt = earliest(group.addedAt, track.addedAt)
        }
        return groups.values.map { g ->
            val tracks = g.tracks.sortedWith(byDiscAndTrack)
            CollectionAlbum(
                album = Album(
                    id = collectionAlbumId(g.title, g.artist),
                    title = g.title,
                    artist = g.artist,
                    artworkUrl = g.art,
                    year = g.year,
                    trackCount = tracks.size,
                    addedAt = g.addedAt,
                ),
                key = g.key,
                savedIds = emptyList(),
                tracks = tracks,
                isLocal = true,
            )
        }
    }

    // The copy a merged card shows when several saved copies are one album: the
    // one without a store suffix, else the earliest saved; ties keep list order.
    private fun pickCardCopy(copies: List<Album>): Album {
        fun suffixRank(a: Album) = if (STORE_SUFFIX.containsMatchIn(a.title)) 1 else 0
        fun dateRank(a: Album) = if (a.addedAt > 0) a.addedAt else Long.MAX_VALUE
        var best = copies[0]
        for (c in copies.drop(1)) {
            val (bs, bt) = suffixRank(best) to dateRank(best)
            val (cs, ct) = suffixRank(c) to dateRank(c)
            if (cs < bs || (cs == bs && ct < bt)) best = c
        }
        return best
    }

    /**
     * The Albums tab's list (desktop's `mergeCollectionAlbums`): one card per
     * album. Saved copies of one album are one card, and a local album that's
     * also saved joins it; each local album that isn't saved or in [hiddenKeys]
     * is a card of its own, after the saved ones. Display only: the saved
     * records aren't changed (a merged card's [CollectionAlbum.album] is a copy).
     *
     * A merged card is the copy [pickCardCopy] chooses, with a cover and year
     * from the first copy that has one, else the files. [songs] ([mergeSongs]'
     * rows) give it [CollectionAlbum.tracks]: the union of the copies' saved
     * songs and the files, in disc and track order. [hiddenKeys] hides local
     * albums only: a saved album always shows.
     */
    fun mergeAlbums(
        saved: List<Album>,
        local: List<CollectionAlbum>,
        hiddenKeys: Set<String>,
        songs: List<Track>,
    ): List<CollectionAlbum> {
        val localByKey = HashMap<String, CollectionAlbum>()
        for (a in local) a.key?.let { k -> localByKey.getOrPut(k) { a } }

        // Saved copies by album identity, in list order of each album's first copy.
        val groups = HashMap<String, MutableList<Album>>()
        val order = ArrayList<Any>() // an Album with no identity, or a key
        for (album in saved) {
            val key = albumIdentity(album.artist, album.title)
            if (key == null) {
                order += album
                continue
            }
            val copies = groups[key]
            if (copies == null) {
                groups[key] = mutableListOf(album)
                order += key
            } else {
                copies += album
            }
        }
        fun merges(key: String) = (groups[key]?.size ?: 0) > 1 || key in localByKey

        val tracksByKey = HashMap<String, MutableList<Track>>()
        if (localByKey.isNotEmpty() || groups.values.any { it.size > 1 }) {
            for (t in songs) {
                val k = trackAlbumKey(t) ?: continue
                if (!merges(k)) continue
                tracksByKey.getOrPut(k) { mutableListOf() } += t
            }
        }
        val sortedTracks = tracksByKey.mapValues { (_, list) -> list.sortedWith(byDiscAndTrack) }

        val out = ArrayList<CollectionAlbum>(saved.size + local.size)
        for (entry in order) {
            if (entry is Album) {
                out += CollectionAlbum(entry, null, listOf(entry.id), null, isLocal = false)
                continue
            }
            val key = entry as String
            val copies = groups.getValue(key)
            val match = localByKey[key]
            if (copies.size == 1 && match == null) {
                out += CollectionAlbum(copies[0], key, listOf(copies[0].id), null, isLocal = false)
                continue
            }
            val card = pickCardCopy(copies)
            val art = card.artworkUrl?.takeIf { it.isNotBlank() }
                ?: copies.firstNotNullOfOrNull { it.artworkUrl?.takeIf { a -> a.isNotBlank() } }
                ?: match?.album?.artworkUrl
            val year = card.year ?: copies.firstNotNullOfOrNull { it.year } ?: match?.album?.year
            out += CollectionAlbum(
                album = card.copy(artworkUrl = art, year = year),
                key = key,
                savedIds = copies.map { it.id },
                tracks = sortedTracks[key] ?: match?.tracks,
                isLocal = false,
            )
        }
        for (album in local) {
            val key = album.key ?: continue
            if (key in groups || key in hiddenKeys) continue
            out += album.copy(tracks = sortedTracks[key] ?: album.tracks)
        }
        return out
    }

    /**
     * The library's artists (desktop's `deriveLocalArtists`): one per folded
     * name, a file's album artist, else its track artist ("Various Artists",
     * "Unknown Artist" and the like are skipped for the next one). Each counts
     * its files and is dated by the earliest.
     */
    fun deriveLocalArtists(library: List<Track>): List<CollectionArtist> {
        if (library.isEmpty()) return emptyList()
        class Group(val key: String, val name: String) {
            var count = 0
            var addedAt = 0L
        }
        val groups = LinkedHashMap<String, Group>()
        for (track in library) {
            val name = trackArtistNameOf(track) ?: continue
            val key = nameOf(name)
            val group = groups.getOrPut(key) { Group(key, name) }
            group.count++
            group.addedAt = earliest(group.addedAt, track.addedAt)
        }
        return groups.values.map { g ->
            CollectionArtist(
                artist = Artist(id = localArtistId(g.key), name = g.name, addedAt = g.addedAt),
                key = g.key,
                trackCount = g.count,
                isLocal = true,
            )
        }
    }

    /**
     * The Artists tab's list (desktop's `mergeCollectionArtists`): every saved
     * artist, then each local artist who isn't saved (the same id or folded
     * name). A saved artist keeps their own record and gets the files' count. A
     * local-only artist stays [CollectionArtist.isLocal], so they show unfollowed.
     */
    fun mergeArtists(saved: List<Artist>, local: List<CollectionArtist>): List<CollectionArtist> {
        val localByKey = HashMap<String, CollectionArtist>()
        val localById = HashMap<String, CollectionArtist>()
        for (a in local) {
            localByKey.getOrPut(a.key) { a }
            localById.getOrPut(a.artist.id) { a }
        }
        val taken = HashSet<String>()
        val out = ArrayList<CollectionArtist>(saved.size + local.size)
        for (artist in saved) {
            val key = nameOf(artist.name)
            val match = localById[artist.id] ?: localByKey[key]
            if (match != null) taken += match.key
            out += CollectionArtist(artist, key, match?.trackCount, isLocal = false)
        }
        for (a in local) if (a.key !in taken) out += a
        return out
    }

    /**
     * The ids of the saved albums removing [album] removes (desktop's
     * `savedAlbumIdsFor`): the copy it names (its id, [savedIds], or
     * [collectionAlbumId] of its title and artist) and every other saved copy
     * with the same identity, since the Albums tab shows them as one card.
     */
    fun savedAlbumIdsFor(album: Album, saved: List<Album>, savedIds: List<String> = emptyList()): List<String> {
        val named = (listOf(album.id, collectionAlbumId(album.title, album.artist)) + savedIds)
            .filter { it.isNotEmpty() }.toSet()
        val key = albumIdentity(album.artist, album.title)
        return saved.filter { s -> s.id in named || (key != null && albumIdentity(s.artist, s.title) == key) }
            .map { it.id }
    }

    /**
     * Search's "Library albums" over the merged Albums tab: the cards whose
     * title or artist contains [query], ignoring case, in the tab's order. The
     * same match as the old SQL `LIKE` over the albums table, which only ever
     * saw saved albums (and, on Android, the scanner's rows).
     */
    fun searchAlbums(albums: List<CollectionAlbum>, query: String): List<Album> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return albums.filter { it.album.title.contains(q, ignoreCase = true) || it.album.artist.contains(q, ignoreCase = true) }
            .map { it.album }
    }

    /**
     * The saved record that already stands for [album], or null (desktop's
     * `findSavedAlbumCopy`): the same id, or the same identity ("X - EP" saved
     * for "X", and the reverse). Saving an album checks it, so a second copy of
     * an album already saved is a duplicate. Another edition isn't a copy.
     */
    fun findSavedAlbumCopy(album: Album, saved: List<Album>): Album? {
        val ids = savedAlbumIdsFor(album, saved).toSet()
        return saved.firstOrNull { it.id in ids }
    }

    /**
     * What an album card's Play and Queue play: the card's own tracks when it
     * merges copies or files (one row per song, disc and track order,
     * desktop's `album.tracks`), else the saved album's stored tracks.
     */
    suspend fun albumCardTracks(card: CollectionAlbum, storedTracks: suspend (albumId: String) -> List<Track>): List<Track> =
        card.tracks ?: storedTracks(card.album.id)

    /**
     * What "Remove from Collection" does to [album] (desktop's
     * `planAlbumRemoval`). A local-only album is hidden and nothing else. A
     * saved album that is also local is unsaved and hidden, or it would come
     * straight back as a local album. [localKeys] are the identities of the
     * local albums.
     */
    fun planAlbumRemoval(album: CollectionAlbum, localKeys: Set<String>, saved: List<Album>): AlbumRemovalPlan {
        val key = album.key ?: albumIdentity(album.album.artist, album.album.title)
        val hideKey = key?.takeIf { it in localKeys }
        return AlbumRemovalPlan(hideKey, savedAlbumIdsFor(album.album, saved, album.savedIds))
    }
}
