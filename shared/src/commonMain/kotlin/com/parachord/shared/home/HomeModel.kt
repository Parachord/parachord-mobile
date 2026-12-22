package com.parachord.shared.home

import com.parachord.shared.format.TimeAgo
import com.parachord.shared.metadata.AlbumCatalog
import com.parachord.shared.model.Playlist as PlaylistModel
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.playback.SERVICE_PLAYLIST_CONTEXT

/** Port of desktop's `home-model.js`: jump back in, sections, the Ask prompt and the recommendations throttle. */

/** Playback context types Home plays and checks (desktop's `home-model.js`). */
const val PLAYLIST_CONTEXT = "playlist"
const val LOVES_CONTEXT = "loves"
const val MIX_CONTEXT = "mix"
const val ALBUM_CONTEXT = "album"
/** The collection (Collection Radio, the car's Loved Songs, Collection's own Play). */
const val COLLECTION_CONTEXT = "collection"

/** What is playing and what is queued, by playback context. */
data class ActiveContexts(val playing: PlaybackContext? = null, val queued: PlaybackContext? = null)

sealed class JumpCandidate {
    data class Playlist(val id: String?, val title: String?) : JumpCandidate()
    data class Mix(val url: String?) : JumpCandidate()
    object Loves : JumpCandidate()
    data class Album(val album: String?, val artist: String?, val mbid: String? = null) : JumpCandidate()
    /** An unsaved playlist, by its [RecentContexts.contextKey]: active when a context has that key. */
    data class Keyed(val key: String) : JumpCandidate()
}

/**
 * Is this candidate what's playing or queued? Compared by playback context only.
 * Album contexts on mobile are `type = "album"`, `name` = title, `id` = artist
 * (the form `CatalogQueues.album` uses) and carry no mbid, so an album matches
 * by normalized name + artist.
 */
fun isActiveContext(c: JumpCandidate, active: ActiveContexts): Boolean =
    listOfNotNull(active.playing, active.queued).any { ctx ->
        when (c) {
            is JumpCandidate.Playlist -> {
                if (ctx.type != PLAYLIST_CONTEXT) false
                else if (ctx.id != null) c.id != null && ctx.id == c.id
                else !c.title.isNullOrEmpty() && ctx.name == c.title
            }
            is JumpCandidate.Mix -> ctx.type == MIX_CONTEXT && c.url != null && ctx.id == c.url
            JumpCandidate.Loves -> ctx.type == LOVES_CONTEXT
            is JumpCandidate.Keyed -> RecentContexts.contextKey(ctx) == c.key
            is JumpCandidate.Album -> {
                if (ctx.type != ALBUM_CONTEXT) false
                else {
                    val album = AlbumCatalog.normalizeAlbumTitle(c.album)
                    val artist = AlbumCatalog.normalizeArtistName(c.artist)
                    album.isNotEmpty() &&
                        AlbumCatalog.normalizeAlbumTitle(ctx.name) == album &&
                        AlbumCatalog.normalizeArtistName(ctx.id) == artist
                }
            }
        }
    }

data class LoveAlbum(val album: String, val artist: String, val trackTitle: String, val mbid: String?)

/** The album behind the newest love that isn't playing or queued; loves without an album are skipped. */
fun latestLoveAlbum(loves: List<Track>, active: ActiveContexts): LoveAlbum? {
    for (t in loves) {
        val album = t.album
        if (album.isNullOrEmpty()) continue
        val mbid = t.releaseMbid?.takeIf { it.isNotEmpty() }
        if (isActiveContext(JumpCandidate.Album(album, t.artist, mbid), active)) continue
        return LoveAlbum(album, t.artist, t.title, mbid)
    }
    return null
}

/**
 * A Jump back in tile. [resume] is the unfinished entry ([RecentContext]) a
 * playlist, album or mix tile was picked from, so Play picks up where you
 * stopped; null for today's fallbacks.
 */
sealed class JumpTile {
    abstract val subtitle: String
    data class Playlist(
        val playlist: PlaylistModel,
        override val subtitle: String,
        val resume: RecentContext? = null,
    ) : JumpTile()
    data class Loves(val tracks: List<Track>, override val subtitle: String = HomeCopy.LOVES_TILE_SUBTITLE) : JumpTile()
    data class Album(val album: LoveAlbum, val resume: RecentContext? = null) : JumpTile() {
        override val subtitle: String
            get() = resume?.let { HomeCopy.playedOf(HomeCopy.ALBUM_PREFIX, it.played.size, it.total) }
                ?: HomeCopy.albumBehindLove(album.trackTitle)
    }
    data class Mix(
        val mix: HistoryMix,
        override val subtitle: String = HomeCopy.MIXES_TITLE,
        val resume: RecentContext? = null,
    ) : JumpTile()
    /**
     * An unsaved weekly or service playlist you played lately; [context] is the one it was
     * played under (a ListenBrainz weekly playlist by its id, a service playlist by its link)
     * and [entry] its record. [resumes] when you started it and didn't finish: Play picks up
     * at [resume]. The playlist you last played, finished or not, plays from the top.
     */
    data class UnsavedPlaylist(
        val context: PlaybackContext,
        val entry: RecentContext,
        override val subtitle: String,
        val resumes: Boolean = true,
    ) : JumpTile() {
        val resume: RecentContext? get() = entry.takeIf { resumes }
    }
}

/**
 * The title a tile prints (desktop: "Recent Loves", the album, else the item's title).
 * A ListenBrainz weekly playlist goes by its label, "Weekly Jams" or "Weekly Exploration",
 * as desktop's tile does (its playlist ref's title), not by the queue's "This Week's
 * Weekly Jams", which a tile cuts off after the week (#1030).
 */
fun jumpTileTitle(tile: JumpTile): String = when (tile) {
    is JumpTile.Playlist -> tile.playlist.name
    is JumpTile.Loves -> HomeCopy.RECENT_LOVES
    is JumpTile.Album -> tile.album.album
    is JumpTile.Mix -> tile.mix.title
    is JumpTile.UnsavedPlaylist -> when (tile.context.type) {
        WEEKLY_JAM_CONTEXT, WEEKLY_EXPLORATION_CONTEXT ->
            com.parachord.shared.recommendations.weeklyQueueLabel(tile.context.type)
        else -> tile.context.name
    }
}

/** The candidate a tile stands for, for [isActiveContext]. */
fun jumpCandidate(tile: JumpTile): JumpCandidate = when (tile) {
    is JumpTile.Playlist -> JumpCandidate.Playlist(tile.playlist.id, tile.playlist.name)
    is JumpTile.Loves -> JumpCandidate.Loves
    is JumpTile.Album -> JumpCandidate.Album(tile.album.album, tile.album.artist, tile.album.mbid)
    is JumpTile.Mix -> JumpCandidate.Mix(tile.mix.url)
    is JumpTile.UnsavedPlaylist -> JumpCandidate.Keyed(tile.entry.key)
}

/**
 * The playback context a Jump back in tile plays under, so [isActiveContext]
 * recognises it afterwards: a playlist by id, Recent Loves, an album in
 * `CatalogQueues.album`'s form (name = title, id = artist), a mix by its link
 * (the id "Playing from" opens the mix's service-playlist view with).
 */
fun jumpTileContext(tile: JumpTile): PlaybackContext = when (tile) {
    is JumpTile.Playlist -> PlaybackContext(PLAYLIST_CONTEXT, tile.playlist.name, tile.playlist.id)
    is JumpTile.Loves -> PlaybackContext(LOVES_CONTEXT, HomeCopy.RECENT_LOVES)
    is JumpTile.Album -> com.parachord.shared.playback.CatalogQueues.albumContext(tile.album.album, tile.album.artist)
    is JumpTile.Mix -> PlaybackContext(MIX_CONTEXT, tile.mix.title, tile.mix.url)
    is JumpTile.UnsavedPlaylist -> tile.context
}

/**
 * The unsaved playlist an unfinished entry names: a ListenBrainz weekly playlist by
 * its id, or a service playlist by its link (desktop's `playlistForEntry` for a
 * context carrying a reference). Its key exists only with that id or link.
 */
private fun isUnsavedPlaylistEntry(entry: RecentContext): Boolean = when (entry.context.type) {
    WEEKLY_JAM_CONTEXT, WEEKLY_EXPLORATION_CONTEXT, SERVICE_PLAYLIST_CONTEXT -> !entry.context.id.isNullOrEmpty()
    else -> false
}

/**
 * The saved playlist an unfinished `playlist` entry names: by id for a
 * `playlist:<id>` key, else by title (trimmed, case ignored) for a
 * `playlist-name:` key. Null when it's gone.
 */
private fun savedPlaylistForEntry(playlists: List<PlaylistModel>, entry: RecentContext): PlaylistModel? {
    if (entry.context.type != PLAYLIST_CONTEXT) return null
    val id = entry.context.id?.takeIf { it.isNotEmpty() }
    if (id != null) return playlists.firstOrNull { it.id == id }
    if (!entry.key.startsWith("playlist-name:")) return null
    val title = entry.context.name.trim().lowercase()
    return playlists.firstOrNull { it.name.trim().lowercase() == title }
}

/**
 * The Home mix an unfinished entry is: the mix whose play context has the entry's key, so
 * a mix card and the same playlist's own page find one mix (desktop's `mixFor`, #1772);
 * else, for a `mix:<id>` key, by link or by the mix's own id (`mixForContext`).
 */
private fun mixForEntry(mixes: List<HistoryMix>, entry: RecentContext): HistoryMix? {
    mixes.firstOrNull { RecentContexts.contextKey(PlaybackContext(MIX_CONTEXT, it.title, it.url)) == entry.key }
        ?.let { return it }
    if (entry.context.type != MIX_CONTEXT) return null
    val id = entry.context.id ?: return null
    return mixes.firstOrNull { it.url == id } ?: mixes.firstOrNull { it.id == id }
}

/**
 * Up to four tiles in the order playlist, loves, album, mix (desktop's
 * `jumpBackInTiles`). Each kind takes its first candidate that isn't playing or
 * queued. The playlist, album and mix tiles first take the newest entry of
 * [recent] you started and didn't finish ([RecentContexts.unfinishedContexts]),
 * with `resume` set and a "n of m played" line. The playlist tile otherwise takes the
 * playlist you last played, finished or not, within the 14 days [recent] keeps
 * ("Playlist · played 3h ago", no resume), never one you haven't played: a playlist that
 * refreshes itself (a hosted feed) is not something to jump back into. The album tile
 * falls back to the album behind your latest love, the mix tile to the first mix.
 *
 * An entry is skipped while its key is what's playing or queued, or its tile's
 * candidate is active. An unsaved weekly or service playlist can be the playlist
 * tile ([JumpTile.UnsavedPlaylist]). An entry that is one of [mixes] belongs to
 * the mix tile only, and only while that mix is in [mixes].
 */
fun jumpBackInTiles(
    playlists: List<PlaylistModel>,
    loves: List<Track>,
    mixes: List<HistoryMix>,
    active: ActiveContexts,
    nowMs: Long,
    recent: List<RecentContext> = emptyList(),
): List<JumpTile> {
    val tiles = mutableListOf<JumpTile>()
    val unfinished = RecentContexts.unfinishedContexts(recent, nowMs)
    val activeKeys = listOfNotNull(active.playing, active.queued).mapNotNull { RecentContexts.contextKey(it) }.toSet()
    fun <T : Any> firstOf(entries: List<RecentContext>, find: (RecentContext) -> T?): Pair<RecentContext, T>? {
        for (entry in entries) {
            if (entry.key in activeKeys) continue
            val found = find(entry) ?: continue
            return entry to found
        }
        return null
    }
    fun <T : Any> resumed(find: (RecentContext) -> T?): Pair<RecentContext, T>? = firstOf(unfinished, find)

    // The playlist tile an entry would be: resuming it, or (not) as the one you last played.
    fun playlistTile(entry: RecentContext, resumes: Boolean): JumpTile? {
        if (mixForEntry(mixes, entry) != null) return null
        val subtitle = if (resumes) HomeCopy.playedOf(HomeCopy.PLAYLIST_PREFIX, entry.played.size, entry.total)
        else HomeCopy.lastPlayed(HomeCopy.PLAYLIST_PREFIX, TimeAgo.ago(entry.lastPlayedAt, nowMs))
        if (isUnsavedPlaylistEntry(entry)) {
            val tile = JumpTile.UnsavedPlaylist(entry.context, entry, subtitle, resumes)
            return tile.takeUnless { isActiveContext(jumpCandidate(it), active) }
        }
        val p = savedPlaylistForEntry(playlists, entry) ?: return null
        if (isActiveContext(JumpCandidate.Playlist(p.id, p.name), active)) return null
        return JumpTile.Playlist(p, subtitle, entry.takeIf { resumes })
    }

    val playlistTile = resumed { playlistTile(it, resumes = true) }
        ?: firstOf(RecentContexts.pruneRecentContexts(recent, nowMs)) { playlistTile(it, resumes = false) }
    if (playlistTile != null) tiles += playlistTile.second

    if (loves.isNotEmpty() && !isActiveContext(JumpCandidate.Loves, active)) tiles += JumpTile.Loves(loves)

    val startedAlbum = resumed { entry ->
        if (entry.context.type != ALBUM_CONTEXT) return@resumed null
        val name = entry.context.name.takeIf { it.isNotEmpty() } ?: return@resumed null
        val artist = entry.context.id.orEmpty()
        if (isActiveContext(JumpCandidate.Album(name, artist), active)) null
        else JumpTile.Album(LoveAlbum(album = name, artist = artist, trackTitle = "", mbid = null), entry)
    }
    if (startedAlbum != null) tiles += startedAlbum.second
    else latestLoveAlbum(loves, active)?.let { tiles += JumpTile.Album(it) }

    val startedMix = resumed { entry ->
        val m = mixForEntry(mixes, entry) ?: return@resumed null
        if (isActiveContext(JumpCandidate.Mix(m.url), active)) null
        else JumpTile.Mix(m, HomeCopy.playedOf(HomeCopy.MIXES_TITLE, entry.played.size, entry.total), entry)
    }
    if (startedMix != null) tiles += startedMix.second
    else mixes.firstOrNull { !isActiveContext(JumpCandidate.Mix(it.url), active) }?.let { tiles += JumpTile.Mix(it) }

    return tiles.take(4)
}

data class HomeSections(
    val banner: Boolean,
    val jump: Boolean,
    val importCard: Boolean,
    val mixes: Boolean,
    val playlists: Boolean,
    val albums: Boolean,
    val fresh: Boolean,
    val critical: Boolean,
    val concerts: Boolean,
    val ask: Boolean,
)

/** Which sections Home shows. The import card is for a new user only: no collection and no playlists. */
fun homeSections(
    bannerItems: List<*>? = null,
    tiles: List<*>? = null,
    mixes: List<*>? = null,
    loves: List<*>? = null,
    playlists: List<*>? = null,
    albums: List<*>? = null,
    fresh: List<*>? = null,
    critical: List<*>? = null,
    concerts: List<*>? = null,
    concertsLocation: String? = null,
    hasCollection: Boolean = false,
): HomeSections {
    fun has(l: List<*>?) = !l.isNullOrEmpty()
    return HomeSections(
        banner = has(bannerItems),
        jump = has(tiles),
        importCard = !hasCollection && !has(playlists),
        mixes = has(mixes) || has(loves),
        playlists = has(playlists),
        albums = has(albums),
        fresh = has(fresh),
        critical = has(critical),
        concerts = has(concerts) && !concertsLocation.isNullOrEmpty(),
        ask = true,
    )
}

// ── Ask ─────────────────────────────────────────────────────────────────────

private val PHRASINGS: List<(String) -> String> = listOf(
    { a -> "A rainy Sunday playlist built around $a" },
    { a -> "A late night mix with $a" },
    { a -> "Songs that sound like $a" },
    { a -> "A road trip playlist starting with $a" },
)

private const val NAME_CAP = 40

/** Desktop's UNSAFE_CHARS, by code point range (no regex Unicode classes: Kotlin/Native rejects some). */
private fun isUnsafeChar(c: Char): Boolean {
    val n = c.code
    return n in 0x00..0x1F || n in 0x7F..0x9F || n == 0x061C || n in 0x200B..0x200F ||
        n in 0x202A..0x202E || n in 0x2066..0x2069
}

/** JavaScript's regex `\s` set, which differs from Kotlin's `isWhitespace` (U+FEFF in, U+001C-001F out). */
private fun isJsWhitespace(c: Char): Boolean {
    val n = c.code
    return n in 0x09..0x0D || n == 0x20 || n == 0xA0 || n == 0x1680 || n in 0x2000..0x200A ||
        n == 0x2028 || n == 0x2029 || n == 0x202F || n == 0x205F || n == 0x3000 || n == 0xFEFF
}

/**
 * An artist name as it may appear in the prompt: control, bidi and zero-width
 * characters removed, whitespace collapsed, capped at 40 code points (never
 * half a surrogate pair). Ask skips its confirmation, so a name can't reorder
 * or hide text.
 */
fun promptName(name: String?): String {
    if (name == null) return ""
    val sb = StringBuilder()
    var lastSpace = false
    for (c in name) {
        if (isJsWhitespace(c)) {
            if (!lastSpace) sb.append(' ')
            lastSpace = true
            continue
        }
        if (isUnsafeChar(c)) continue
        sb.append(c)
        lastSpace = false
    }
    val clean = sb.toString().trim()
    var count = 0
    var end = 0
    while (end < clean.length && count < NAME_CAP) {
        end += if (clean[end].isHighSurrogate() && end + 1 < clean.length && clean[end + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return clean.substring(0, end).trim()
}

private fun joinNames(names: List<String>): String =
    if (names.size <= 1) names.firstOrNull().orEmpty()
    else "${names.dropLast(1).joinToString(", ")} and ${names.last()}"

fun exampleShufflePrompt(artists: List<String>, seed: Int): String {
    val names = artists.map(::promptName).filter { it.isNotEmpty() }.take(3)
    if (names.isEmpty()) return "Make me a playlist for right now"
    val i = ((seed % 4) + 4) % 4
    return PHRASINGS[i](joinNames(names))
}

/** The most frequent artists among the loves, ties by recency; blank or over-80-character names dropped. */
fun homeTopArtists(loves: List<Track>, limit: Int = 3): List<String> {
    val counts = LinkedHashMap<String, IntArray>() // name -> [count, firstIndex]
    loves.forEachIndexed { i, t ->
        val name = t.artist.trim()
        if (name.isEmpty() || name.length > 80) return@forEachIndexed
        val c = counts[name]
        if (c != null) c[0] += 1 else counts[name] = intArrayOf(1, i)
    }
    return counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, IntArray>> { it.value[0] }.thenBy { it.value[1] })
        .take(limit)
        .map { it.key }
}

// ── Recommendation items ────────────────────────────────────────────────────

fun <T> filterBySource(
    items: List<T>,
    sourceId: String,
    resolverId: (T) -> String?,
    sourceIds: (T) -> List<String>,
): List<T> =
    if (sourceId == "All") items
    else items.filter { resolverId(it) == sourceId || sourceId in sourceIds(it) }

/**
 * Albums Home asks a cover for: the first [perSource] of the whole list and of
 * each source's own list, so picking a chip never shows cards without covers.
 * Order kept, no repeats.
 */
fun <T> albumsNeedingArt(
    albums: List<T>,
    perSource: Int = 6,
    resolverId: (T) -> String?,
    sourceIds: (T) -> List<String>,
): List<T> {
    val ids = mutableListOf<String>()
    for (a in albums) {
        for (id in listOf(resolverId(a)) + sourceIds(a)) {
            if (!id.isNullOrEmpty() && id !in ids) ids += id
        }
    }
    val want = HashSet<Int>() // indices, so equal items stay distinct
    albums.indices.take(perSource).forEach { want += it }
    for (id in ids) {
        albums.indices
            .filter { resolverId(albums[it]) == id || id in sourceIds(albums[it]) }
            .take(perSource)
            .forEach { want += it }
    }
    return albums.filterIndexed { i, _ -> i in want }
}

// ── Recommendations load throttle ───────────────────────────────────────────

/** A full load that finished within this long ago keeps Home from asking again. */
const val HOME_RECOMMENDATIONS_THROTTLE_MS = 600_000L

fun shouldLoadHomeRecommendations(loading: Boolean, loadStarted: Boolean, lastFullLoadAt: Long?, nowMs: Long): Boolean {
    if (loading && loadStarted) return false
    if (lastFullLoadAt != null && lastFullLoadAt > 0 && nowMs - lastFullLoadAt < HOME_RECOMMENDATIONS_THROTTLE_MS) return false
    return true
}

/** Whether a finished full load counts for the throttle: not when every provider asked failed, nor with no section to show. */
fun shouldStampHomeRecommendationsLoad(fetched: Int, failed: Int, sectionCount: Int): Boolean {
    if (failed > 0 && failed == fetched) return false
    return sectionCount > 0
}

// ── Recent Loves mosaic ─────────────────────────────────────────────────────

data class LovesMosaicAlbum(val artist: String, val album: String, val albumArt: String?)

/** The newest distinct albums among the loves (artist and album), with the track's own cover when it has one. */
fun lovesMosaicAlbums(loves: List<Track>, n: Int = 4): List<LovesMosaicAlbum> {
    val out = mutableListOf<LovesMosaicAlbum>()
    val seen = HashSet<String>()
    for (t in loves) {
        val album = t.album
        if (album.isNullOrEmpty() || t.artist.isEmpty()) continue
        if (!seen.add("${t.artist}\u0000$album".lowercase())) continue
        out += LovesMosaicAlbum(t.artist, album, t.artworkUrl?.takeIf { it.isNotEmpty() })
        if (out.size >= n) break
    }
    return out
}

// ── Jump back in art ────────────────────────────────────────────────────────

/** A Jump back in tile's art: one cover, or a 2x2 of covers ([mosaic] holds four). */
data class JumpTileArt(val imageUrl: String? = null, val mosaic: List<String> = emptyList()) {
    val isEmpty: Boolean get() = imageUrl == null && mosaic.isEmpty()
}

/** A stable key per tile: the same playlist, album or mix keeps it across rebuilds. */
fun jumpTileKey(tile: JumpTile): String = when (tile) {
    is JumpTile.Playlist -> "playlist:${tile.playlist.id}"
    is JumpTile.Loves -> "loves"
    is JumpTile.Album -> "album:${tile.album.artist.trim().lowercase()}\u0000${tile.album.album.trim().lowercase()}"
    is JumpTile.Mix -> "mix:${tile.mix.id}"
    is JumpTile.UnsavedPlaylist -> "unsaved:${tile.entry.key}"
}

/**
 * The art a tile shows from what Home already holds, with no lookup (desktop's
 * `JumpTile` art): a playlist's own cover; Recent Loves' 2x2 of the newest
 * four loved albums when all four have covers ([lovesMosaicAlbums]), else the
 * newest love's cover; the album behind the latest love from a love on that
 * album ([loves] are the newest first); a mix's image, else its mosaic; an
 * unsaved playlist has none here. An empty answer for an album or an unsaved
 * playlist is looked up as the tile shows ([JumpTileArtLookup]); otherwise the
 * platform draws its placeholder.
 */
fun jumpTileArt(tile: JumpTile, loves: List<Track>): JumpTileArt {
    fun clean(u: String?) = u?.trim()?.takeIf { it.isNotEmpty() }
    return when (tile) {
        is JumpTile.Playlist -> JumpTileArt(imageUrl = clean(tile.playlist.artworkUrl))
        is JumpTile.Loves -> {
            val covers = lovesMosaicAlbums(tile.tracks).mapNotNull { clean(it.albumArt) }
            if (covers.size >= 4) JumpTileArt(mosaic = covers.take(4))
            else JumpTileArt(imageUrl = tile.tracks.firstNotNullOfOrNull { clean(it.artworkUrl) })
        }
        is JumpTile.Album -> {
            val album = tile.album.album.trim().lowercase()
            val artist = tile.album.artist.trim().lowercase()
            val cover = loves.firstNotNullOfOrNull { t ->
                if (t.album?.trim()?.lowercase() == album && t.artist.trim().lowercase() == artist) clean(t.artworkUrl) else null
            }
            JumpTileArt(imageUrl = cover)
        }
        is JumpTile.Mix -> {
            val image = clean(tile.mix.imageUrl)
            if (image != null) JumpTileArt(imageUrl = image)
            else JumpTileArt(mosaic = tile.mix.mosaic.mapNotNull { clean(it) }.take(4))
        }
        is JumpTile.UnsavedPlaylist -> JumpTileArt()
    }
}
