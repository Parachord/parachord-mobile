package com.parachord.shared.car

import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.format.countOf
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.home.COLLECTION_CONTEXT
import com.parachord.shared.home.HomeCopy
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.PlaybackContext
import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.repository.RecommendationPageState
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** "Playing from" types the car's own queues use (`PlaybackContext.type`). */
const val ALBUM_CONTEXT = "album"
const val ARTIST_CONTEXT = "artist"

/** Max loved songs shown in a car's "Loved Songs" folder. */
const val CAR_LOVED_CAP = 100

/** Max tracks listed when one playlist is opened in a car. The playlists list itself is uncapped. */
const val CAR_PLAYLIST_CAP = 500

/** Max albums in the car's "Albums" folder. */
const val CAR_ALBUMS_CAP = 200

/** The Collection's Tracks folder: how many songs it lists. Playing one plays the whole list. */
const val CAR_TRACKS_CAP = 500

/** Max tiles the car's "For You" tab shows. */
const val CAR_FOR_YOU_CAP = 20

/**
 * How For You spends those tiles: albums and artists first (a cover grid's job),
 * then playlists, and only a couple of songs last. The page lists its whole
 * Tracks row (18 items for one account) before any album, so a flat page-order
 * cap spent every tile on songs and showed no album covers at all.
 */
const val CAR_FOR_YOU_ALBUM_TILES = 10
const val CAR_FOR_YOU_ARTIST_TILES = 4
const val CAR_FOR_YOU_PLAYLIST_TILES = 4
const val CAR_FOR_YOU_SONG_TILES = 0

/** Max artists in the car's "Artists" folder. */
const val CAR_ARTISTS_CAP = 200

/** Max tracks listed when one album is opened in a car. */
const val CAR_ALBUM_TRACKS_CAP = 200

/** Max tracks listed when one artist is opened in a car. */
const val CAR_ARTIST_TRACKS_CAP = 200

/**
 * How long an artist page waits for their top tracks before it shows the
 * library's tracks instead. The car's browse can't sit on a slow network.
 */
const val CAR_TOP_TRACKS_WAIT_MS = 4_000L

/** How many artist photos one browse looks up, and how long it waits for them. */
const val CAR_ARTIST_PHOTOS = 40
const val CAR_ARTIST_PHOTO_WAIT_MS = 2_000L

/** Group titles inside a folder (Android's group-title hint, CarPlay's sections). */
object CarGroups {
    const val ALBUMS = "Albums"
    const val FRESH_DROPS = "Fresh Drops"
    const val CRITICAL_DARLINGS = "Critical Darlings"
    const val TRACKS = "Tracks"
    const val EPS = "EPs"
    const val SINGLES = "Singles"
    const val ON_AIR = "On air now"
    const val ARTISTS = "Artists"
    const val IN_YOUR_LIBRARY = "In your library"
    const val TOP_TRACKS = "Top tracks"
}

/**
 * How long a friend's page waits for their recent or top tracks before it shows what it has.
 * Last.fm's gate (two requests at a time, 150 ms apart) is shared with the friends' activity
 * refresh, which queues one request per friend, so a page's own request can wait seconds
 * behind it: 4 s dropped "Play recent listens" for a friend whose answer was merely queued.
 */
const val CAR_FRIEND_TRACKS_WAIT_MS = 8_000L

/** Once one of a friend's recent and top lists has answered, the other gets this much longer. */
const val CAR_FRIEND_SECOND_SOURCE_WAIT_MS = 2_000L

/**
 * Tells a car which parent ids to read again ([CarBrowse]'s `onChildrenChanged`). Android's
 * playback service collects [changes] and notifies its media session.
 */
class CarChildrenChanges {
    private val flow = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 32)
    val changes: kotlinx.coroutines.flow.SharedFlow<String> get() = flow
    fun notify(parentId: String) {
        flow.tryEmit(parentId)
    }
}

/** How long a friend's recent or top list is reused before it is asked for again. */
const val FRIEND_LIST_TTL_MS = 5 * 60_000L

/** Rows of a friend's page that get a cover lookup (the phone's `ARTWORK_LOOKUP_LIMIT`). */
const val CAR_FRIEND_TRACK_COVERS = 15

/**
 * How long a friend-track cover lookup may keep running after its page stopped waiting
 * ([CAR_ARTIST_PHOTO_WAIT_MS]). One that lands tells the car; one that runs out keeps nothing
 * and is asked again on the next visit.
 */
const val CAR_TRACK_COVER_LATE_MS = 30_000L

/**
 * A friend page's top-tracks section, naming the period the list covers
 * (`FriendsRepository.listenerTopTracksWithPeriod`): "Top tracks · This week" for `7day`,
 * "Top tracks · This month" for `1month`, else plain "Top tracks".
 */
fun carTopTracksTitle(period: String): String = when (period) {
    "7day" -> "${CarGroups.TOP_TRACKS} · This week"
    "1month" -> "${CarGroups.TOP_TRACKS} · This month"
    else -> CarGroups.TOP_TRACKS
}

/**
 * Ids of the car browse tree. Shared by the AAOS Media Center, Android Auto and
 * CarPlay: one tree, drawn by the car's own media UI.
 */
object CarIds {
    const val ROOT = "parachord_root"
    const val HOME = "browse:home"
    const val RECOMMENDATIONS = "browse:recommendations"
    const val COLLECTION = "browse:collection"

    /** The old first tab: Home's rows and the recommendations together. Still resolves, for a car's cached id. */
    const val FOR_YOU = "browse:for-you"
    const val ALBUMS = "browse:albums"
    const val ARTISTS = "browse:artists"
    const val PLAYLISTS = "browse:playlists"
    const val LOVED = "browse:loved"
    const val TRACKS = "browse:tracks"
    const val FRIENDS = "browse:friends"
    const val TRACKS_SHUFFLE = "action:tracks-shuffle"
    private const val TRACK_PREFIX = "track:"
    const val COLLECTION_RADIO = "action:collection-radio"

    private const val FOR_YOU_ITEM_PREFIX = "for-you:"
    private const val TILE_PLAY_PREFIX = "tile-play:"
    private const val TILE_SHUFFLE_PREFIX = "tile-shuffle:"
    private const val TILE_TRACK_PREFIX = "tile-track:"
    private const val SEE_ALL_PREFIX = "see-all:"
    private const val JUMP_PREFIX = "jump:"
    private const val MIX_PREFIX = "mix:"
    private const val HOME_ALBUM_PREFIX = "home-album:"
    private const val HOME_PLAYLIST_PREFIX = "home-playlist:"
    private const val LISTEN_ALONG_PREFIX = "listen-along:"
    private const val FRIEND_PREFIX = "friend:"
    private const val FRIEND_RECENT_PREFIX = "friend-recent:"
    private const val FRIEND_TRACK_PREFIX = "friend-track:"
    const val HOME_LOVES = "home:recent-loves"
    private const val ALBUM_PREFIX = "album:"
    private const val ALBUM_SHUFFLE_PREFIX = "album-shuffle:"
    private const val ALBUM_PLAY_PREFIX = "album-play:"
    private const val ALBUM_TRACK_PREFIX = "album-track:"
    private const val ARTIST_PREFIX = "artist:"
    private const val ARTIST_NAMED_PREFIX = "artist-named:"
    private const val ARTIST_SHUFFLE_PREFIX = "artist-shuffle:"
    private const val ARTIST_TOP_PREFIX = "artist-top:"
    private const val ARTIST_TRACK_PREFIX = "artist-track:"
    private const val PLAYLIST_PREFIX = "playlist:"
    private const val PLAYLIST_SHUFFLE_PREFIX = "playlist-shuffle:"
    private const val PLAYLIST_PLAY_PREFIX = "playlist-play:"
    private const val PLAYLIST_TRACK_PREFIX = "playlist-track:"
    private const val LOVED_TRACK_PREFIX = "loved-track:"

    /** [key] is [CollectionLibrary.trackAlbumKey], so a car album is the phone's album card. */
    fun album(key: String) = "$ALBUM_PREFIX$key"
    fun albumShuffle(key: String) = "$ALBUM_SHUFFLE_PREFIX$key"

    /** The album page's Play row: the album from its first track. */
    fun albumPlay(key: String) = "$ALBUM_PLAY_PREFIX$key"

    /**
     * A tile in the car's For You tab, keyed by **what it is** — its type and the
     * page's own item id — never by its position. The page reloads behind a
     * rendered grid (the car's first browse asks for one), so a positional id
     * played whatever had moved into that slot: tapping "Doberman" played the
     * album that was now first.
     */
    fun forYouItem(type: String, itemId: String) = "$FOR_YOU_ITEM_PREFIX$type:$itemId"

    /**
     * A category's full list: `see-all:<CarSectionKeys>`. Browsable, so opening it
     * is the car's "expand" — Media Center has no horizontal rows, but a folder
     * child is a folder child.
     */
    fun seeAll(sectionKey: String) = "$SEE_ALL_PREFIX$sectionKey"
    internal fun seeAllKeyOrNull(id: String) =
        id.takeIf { it.startsWith(SEE_ALL_PREFIX) }?.removePrefix(SEE_ALL_PREFIX)?.takeIf { it.isNotEmpty() }

    /** A Jump back in tile, keyed by Home's own [com.parachord.shared.home.jumpTileKey]. */
    fun jump(key: String) = "$JUMP_PREFIX$key"
    internal fun jumpKeyOrNull(id: String) = id.takeIf { it.startsWith(JUMP_PREFIX) }?.removePrefix(JUMP_PREFIX)

    /**
     * A Fresh Drops or Critical Darlings card, by its album and artist (the
     * escaped artist first, so an album title holding ':' still parses).
     */
    fun homeAlbum(title: String, artist: String) = "$HOME_ALBUM_PREFIX${escapeIdPart(artist)}:${escapeIdPart(title)}"

    /** (title, artist) from [homeAlbum]. */
    fun parseHomeAlbum(id: String): Pair<String, String>? {
        if (!id.startsWith(HOME_ALBUM_PREFIX)) return null
        val rest = id.removePrefix(HOME_ALBUM_PREFIX)
        val artist = rest.substringBefore(':', missingDelimiterValue = "").ifEmpty { return null }
        val title = rest.substringAfter(':', missingDelimiterValue = "").ifEmpty { return null }
        return unescapeIdPart(title) to unescapeIdPart(artist)
    }

    /** An on-air friend in For You: a tap starts listening along. */
    fun listenAlong(friendId: String) = "$LISTEN_ALONG_PREFIX$friendId"
    fun listenAlongFriendIdOrNull(id: String) =
        id.takeIf { it.startsWith(LISTEN_ALONG_PREFIX) }?.removePrefix(LISTEN_ALONG_PREFIX)?.takeIf { it.isNotEmpty() }

    /** A saved friend's page in Collection › Friends. */
    fun friend(id: String) = "$FRIEND_PREFIX$id"
    fun friendIdOrNull(id: String) =
        id.takeIf { it.startsWith(FRIEND_PREFIX) }?.removePrefix(FRIEND_PREFIX)?.takeIf { it.isNotEmpty() }

    /** The friend page's Play recent listens row. */
    fun friendRecent(id: String) = "$FRIEND_RECENT_PREFIX$id"
    internal fun friendRecentIdOrNull(id: String) =
        id.takeIf { it.startsWith(FRIEND_RECENT_PREFIX) }?.removePrefix(FRIEND_RECENT_PREFIX)?.takeIf { it.isNotEmpty() }

    /**
     * A top track on a friend's page: the friend's id then [trackKey]
     * (`normalizeStr(artist)|normalizeStr(title)`), escaped like [albumTrack].
     */
    fun friendTrack(friendId: String, trackKey: String) =
        "$FRIEND_TRACK_PREFIX${escapeIdPart(friendId)}:${escapeIdPart(trackKey)}"

    /** (friend id, track key) from [friendTrack], or null for any other id. */
    fun parseFriendTrack(id: String): Pair<String, String>? = parseScopedTrack(id, FRIEND_TRACK_PREFIX)

    /** A history mix in Made from your listening, keyed by the mix's id. */
    fun mix(mixId: String) = "$MIX_PREFIX$mixId"

    /**
     * A playlist on Home's Your playlists row: a tap plays it, or opens it when
     * Settings → Auto says Home tiles open their page ([CarHomeTileTap]). The
     * Playlists tab's [playlist] always opens it, so the two need their own ids.
     */
    fun homePlaylist(playlistId: String) = "$HOME_PLAYLIST_PREFIX$playlistId"
    internal fun homePlaylistIdOrNull(id: String) =
        id.takeIf { it.startsWith(HOME_PLAYLIST_PREFIX) }?.removePrefix(HOME_PLAYLIST_PREFIX)
    internal fun mixIdOrNull(id: String) = id.takeIf { it.startsWith(MIX_PREFIX) }?.removePrefix(MIX_PREFIX)

    /** (type token, item id) from [forYouItem]; the item id may itself contain ':'. */
    internal fun forYouItemKeyOrNull(id: String): Pair<String, String>? {
        if (!id.startsWith(FOR_YOU_ITEM_PREFIX)) return null
        val rest = id.removePrefix(FOR_YOU_ITEM_PREFIX)
        val type = rest.substringBefore(':', missingDelimiterValue = "").ifEmpty { return null }
        val itemId = rest.substringAfter(':', missingDelimiterValue = "").ifEmpty { return null }
        return type to itemId
    }

    /**
     * The rows of a tile's track list (Settings → Auto: Opens its page): Play, Shuffle
     * and a track, each carrying the tile id it belongs to — a Recommendations tile, a
     * Fresh Drops or Critical Darlings album, or a Jump back in album. A track is its
     * index in the tile's queue, which [CarBrowse] keeps for a while after the page is
     * built, so the row and the tap read the same queue.
     */
    fun tilePlay(tileId: String) = "$TILE_PLAY_PREFIX$tileId"
    fun tileShuffle(tileId: String) = "$TILE_SHUFFLE_PREFIX$tileId"
    fun tileTrack(tileId: String, index: Int) = "$TILE_TRACK_PREFIX$index:$tileId"

    /** A tile that can have a track list: a recommendation, a Home album or a Jump back in tile. */
    private fun isQueueTile(id: String) =
        forYouItemKeyOrNull(id) != null || parseHomeAlbum(id) != null || jumpKeyOrNull(id) != null

    internal fun tilePlayTileOrNull(id: String) =
        id.takeIf { it.startsWith(TILE_PLAY_PREFIX) }?.removePrefix(TILE_PLAY_PREFIX)?.takeIf(::isQueueTile)
    internal fun tileShuffleTileOrNull(id: String) =
        id.takeIf { it.startsWith(TILE_SHUFFLE_PREFIX) }?.removePrefix(TILE_SHUFFLE_PREFIX)?.takeIf(::isQueueTile)

    /** (tile id, index) from [tileTrack]. */
    internal fun parseTileTrack(id: String): Pair<String, Int>? {
        if (!id.startsWith(TILE_TRACK_PREFIX)) return null
        val rest = id.removePrefix(TILE_TRACK_PREFIX)
        val index = rest.substringBefore(':', missingDelimiterValue = "").toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val tile = rest.substringAfter(':', missingDelimiterValue = "").takeIf(::isQueueTile) ?: return null
        return tile to index
    }

    /**
     * A row inside an album's track list: the album's key then the track's own id,
     * so a tap plays that album from that track. Never an index — the grouping is
     * rebuilt on every read and any library change (a synced row, a rescan,
     * un-hearting a track) shifts every later one.
     */
    fun albumTrack(key: String, trackId: String) = "$ALBUM_TRACK_PREFIX${escapeIdPart(key)}:${escapeIdPart(trackId)}"

    /**
     * An artist's page by their name as written, for an artist who may not be
     * in the library: Now Playing's artist line links here ([carArtistLink]).
     */
    fun artistNamed(name: String) = "$ARTIST_NAMED_PREFIX$name"
    internal fun artistNamedOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_NAMED_PREFIX) }?.removePrefix(ARTIST_NAMED_PREFIX)?.takeIf { it.isNotBlank() }

    /** [key] is the artist's folded name ([CollectionLibrary.nameOf]). */
    fun artist(key: String) = "$ARTIST_PREFIX$key"
    fun artistShuffle(key: String) = "$ARTIST_SHUFFLE_PREFIX$key"

    /** The artist page's Play top 10 row. */
    fun artistTop(key: String) = "$ARTIST_TOP_PREFIX$key"


    /** A row inside an artist's track list; see [albumTrack]. */
    fun artistTrack(key: String, trackId: String) = "$ARTIST_TRACK_PREFIX${escapeIdPart(key)}:${escapeIdPart(trackId)}"

    fun playlist(id: String) = "$PLAYLIST_PREFIX$id"
    fun playlistShuffle(id: String) = "$PLAYLIST_SHUFFLE_PREFIX$id"
    /** A playlist page's Play row: the whole playlist in order, from the top. */
    fun playlistPlay(id: String) = "$PLAYLIST_PLAY_PREFIX$id"

    /** Position first, so a playlist id containing ':' still parses. */
    fun playlistTrack(playlistId: String, position: Int) = "$PLAYLIST_TRACK_PREFIX$position:$playlistId"
    fun lovedTrack(id: String) = "$LOVED_TRACK_PREFIX$id"

    /** A row in the Collection's Tracks folder. */
    fun track(id: String) = "$TRACK_PREFIX$id"
    internal fun trackIdOrNull(id: String) =
        id.takeIf { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.takeIf { it.isNotEmpty() }

    /** (playlistId, position) from [playlistTrack], or null for any other id. */
    fun parsePlaylistTrack(id: String): Pair<String, Int>? {
        if (!id.startsWith(PLAYLIST_TRACK_PREFIX)) return null
        val rest = id.removePrefix(PLAYLIST_TRACK_PREFIX)
        val position = rest.substringBefore(':').toIntOrNull() ?: return null
        val playlistId = rest.substringAfter(':', missingDelimiterValue = "").ifEmpty { return null }
        return playlistId to position
    }

    /**
     * Whether a browser should page [id]'s children: the folders that can hold
     * hundreds of rows (a playlist's, album's or artist's tracks). The small
     * folders are returned whole.
     */
    fun isPaged(id: String): Boolean =
        id == TRACKS ||
            seeAllKeyOrNull(id) != null ||
            albumKeyOrNull(id) != null ||
            artistKeyOrNull(id) != null ||
            playlistIdOrNull(id) != null

    internal fun albumKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ALBUM_PREFIX) }?.removePrefix(ALBUM_PREFIX)
    internal fun albumShuffleKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ALBUM_SHUFFLE_PREFIX) }?.removePrefix(ALBUM_SHUFFLE_PREFIX)

    /** (album key, track id) from [albumTrack], or null for any other id. */
    fun parseAlbumTrack(id: String): Pair<String, String>? = parseScopedTrack(id, ALBUM_TRACK_PREFIX)

    /** (artist key, track id) from [artistTrack], or null for any other id. */
    fun parseArtistTrack(id: String): Pair<String, String>? = parseScopedTrack(id, ARTIST_TRACK_PREFIX)

    /**
     * A folder key then a track id, split at the ':' between them. Both parts are
     * escaped first ([escapeIdPart]) because an album key is `<artist>:<title>`
     * and a track id can carry a ':' of its own (`subsonic:track:123`).
     */
    private fun parseScopedTrack(id: String, prefix: String): Pair<String, String>? {
        if (!id.startsWith(prefix)) return null
        val rest = id.removePrefix(prefix)
        val key = rest.substringBefore(':', missingDelimiterValue = "").ifEmpty { return null }
        val trackId = rest.substringAfter(':', missingDelimiterValue = "").ifEmpty { return null }
        return unescapeIdPart(key) to unescapeIdPart(trackId)
    }

    /** '%' and ':' are the only characters an id part can't carry raw. */
    private fun escapeIdPart(part: String) = part.replace("%", "%25").replace(":", "%3A")

    private fun unescapeIdPart(part: String) = part.replace("%3A", ":").replace("%25", "%")

    internal fun artistKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_PREFIX) }?.removePrefix(ARTIST_PREFIX)
    internal fun artistShuffleKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_SHUFFLE_PREFIX) }?.removePrefix(ARTIST_SHUFFLE_PREFIX)
    internal fun artistTopKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_TOP_PREFIX) }?.removePrefix(ARTIST_TOP_PREFIX)
    internal fun albumPlayKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ALBUM_PLAY_PREFIX) }?.removePrefix(ALBUM_PLAY_PREFIX)
    internal fun playlistIdOrNull(id: String) = id.takeIf { it.startsWith(PLAYLIST_PREFIX) }?.removePrefix(PLAYLIST_PREFIX)
    internal fun playlistShuffleIdOrNull(id: String) =
        id.takeIf { it.startsWith(PLAYLIST_SHUFFLE_PREFIX) }?.removePrefix(PLAYLIST_SHUFFLE_PREFIX)
    internal fun playlistPlayIdOrNull(id: String) =
        id.takeIf { it.startsWith(PLAYLIST_PLAY_PREFIX) }?.removePrefix(PLAYLIST_PLAY_PREFIX)
    internal fun lovedTrackIdOrNull(id: String) = id.takeIf { it.startsWith(LOVED_TRACK_PREFIX) }?.removePrefix(LOVED_TRACK_PREFIX)
}

/**
 * How a browser should lay out an item's children. The standard Android media
 * browse hints (`android.media.browse.CONTENT_STYLE_BROWSABLE_HINT`) express the
 * same three, and AAOS's Media Center draws grids from them: a folder of album
 * cards is a [GRID], a folder of artists an [ICON_GRID].
 */
enum class CarItemLayout { LIST, GRID, ICON_GRID }

enum class CarItemKind {
    /** A folder with no art of its own (the root, Playlists, Loved Songs). */
    FOLDER,
    /** An album card: browsable, with the album's own cover. */
    ALBUM,
    /** An artist card: browsable, with the artist's first cover as its art. */
    ARTIST,
    /** A For You tile: a playable album, artist, playlist or song card. */
    RECOMMENDATION,
    PLAYLIST,
    TRACK,
    ACTION,
}

/** One tile in the car browse tree. */
data class CarItem(
    val id: String,
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
    val album: String?,
    val isBrowsable: Boolean,
    val isPlayable: Boolean,
    val kind: CarItemKind,
    /** How this item's own children should be drawn; [CarItemLayout.LIST] by default. */
    val layout: CarItemLayout = CarItemLayout.LIST,
    /**
     * The section this item sits under inside its folder ("Top 10", "Albums"):
     * Android's group-title hint, a CarPlay list section. Null keeps it in the
     * folder's unnamed first section.
     */
    val group: String? = null,
    /**
     * How this one item is drawn in its folder, overriding the folder's
     * [layout]: an artist page lists its tracks but shows its albums as covers.
     */
    val itemLayout: CarItemLayout? = null,
    /**
     * A third line under [subtitle], where the car draws one (an on-air
     * friend's artist, under their track). CarPlay joins it onto the detail line.
     * Not named `description`: Swift would read NSObject's description (the
     * data class's toString) in its place.
     */
    val detailLine: String? = null,
)

/**
 * Whether a row of this kind shows its own picture (a cover, a photo, a friend's
 * avatar, a recommendation's cover) rather than only its placeholder. A Play or
 * Shuffle row ([CarItemKind.ACTION]) is drawn as a button. Android's mapping and
 * CarPlay's rows both ask this.
 */
fun carRowShowsOwnArtwork(kind: CarItemKind): Boolean = kind != CarItemKind.ACTION

/**
 * What tapping an item plays. [shuffle] null keeps the current shuffle setting.
 * [context] is the queue's "Playing from" (`PlaybackContext`), so the phone's Now
 * Playing names the list a car tap started.
 */
data class CarPlayRequest(
    val tracks: List<Track>,
    val startIndex: Int,
    val shuffle: Boolean?,
    val context: com.parachord.shared.playback.PlaybackContext? = null,
)

/** The library reads the car browse tree needs. */
interface CarLibrarySource {
    suspend fun playlists(): List<Playlist>
    suspend fun playlist(id: String): Playlist?
    suspend fun playlistTracks(playlistId: String): List<PlaylistTrack>

    /** The collection, most recently added first. */
    suspend fun collectionTracks(): List<Track>

    /**
     * The library's songs, merged: the Collection's saved rows with their local
     * files folded in (#713,
     * [com.parachord.shared.library.CollectionRepository.songs]), one track per
     * song, in the merge's own order (each album's or artist's folder re-sorts
     * its rows by disc and track). The car's Albums, Artists and Play Collection
     * Radio are built from it.
     */
    suspend fun songs(): List<Track>

    /**
     * What Collection Radio plays: the merged Collection (#713,
     * [com.parachord.shared.library.CollectionRepository.songs]), one track per
     * song, local files included.
     */
    suspend fun collectionRadioTracks(): List<Track>

    /**
     * Fast non-blocking check for whether Collection Radio has any tracks to
     * show. Browse tabs use this instead of [collectionRadioTracks] so cold
     * starts never wait [COLLECTION_RADIO_WAIT_MS] for the first merge.
     */
    suspend fun hasCollectionTracks(): Boolean = collectionTracks().isNotEmpty()

    /**
     * The Collection's album cards, the phone's Albums tab
     * ([com.parachord.shared.library.CollectionRepository.albums]): saved albums
     * and your files' albums, hidden ones left out. Null builds albums from the
     * songs instead.
     */
    suspend fun albums(): List<com.parachord.shared.library.CollectionAlbum>? = null

    /** The Collection's artist cards, the phone's Artists tab; null builds them from the songs. */
    suspend fun artists(): List<com.parachord.shared.library.CollectionArtist>? = null
    fun toTrack(row: PlaylistTrack): Track
}

/**
 * How long a car read waits for the first merged Collection (#713) before it
 * uses every track row instead. A car tap on a cold start comes before the
 * first rebuild; a rebuild that keeps failing would otherwise hang the tap.
 */
const val COLLECTION_RADIO_WAIT_MS = 3_000L

/** [merged] if it answers within [waitMs], else [everyRow]. */
internal suspend fun mergedOrEveryRow(
    merged: suspend () -> List<Track>,
    everyRow: suspend () -> List<Track>,
    waitMs: Long = COLLECTION_RADIO_WAIT_MS,
): List<Track> = kotlinx.coroutines.withTimeoutOrNull(waitMs) { merged() } ?: everyRow()

fun daoCarLibrarySource(
    trackDao: TrackDao,
    playlistDao: PlaylistDao,
    playlistTrackDao: PlaylistTrackDao,
    libraryRepository: LibraryRepository,
    collectionRepository: com.parachord.shared.library.CollectionRepository,
): CarLibrarySource = object : CarLibrarySource {
    override suspend fun playlists() = playlistDao.getAllSync()
    override suspend fun playlist(id: String) = playlistDao.getById(id)
    override suspend fun playlistTracks(playlistId: String) = playlistTrackDao.getByPlaylistIdSync(playlistId)
    override suspend fun collectionTracks() = trackDao.getAll().first()
    override suspend fun songs() = collectionRadioTracks()
    override suspend fun collectionRadioTracks() =
        mergedOrEveryRow(merged = { collectionRepository.awaitSongs() }, everyRow = { trackDao.getAll().first() })
    override suspend fun hasCollectionTracks(): Boolean =
        collectionRepository.songs.value.isNotEmpty() || trackDao.hasAny()
    override suspend fun albums() =
        kotlinx.coroutines.withTimeoutOrNull(COLLECTION_RADIO_WAIT_MS) { collectionRepository.awaitAlbums() }
    override suspend fun artists() =
        kotlinx.coroutines.withTimeoutOrNull(COLLECTION_RADIO_WAIT_MS) { collectionRepository.awaitArtists() }
    override fun toTrack(row: PlaylistTrack) = libraryRepository.playlistTrackToTrackEntity(row)
}

/**
 * One album the car's Albums folder lists, built from the library's songs.
 * [key] is [CollectionLibrary.trackAlbumKey] — the same album the phone's
 * Collection tab shows, so "X" and "X - EP" stay one card.
 */
internal data class CarAlbumGroup(
    val key: String,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val tracks: List<Track>,
    /** When the newest of its songs joined the library: the Albums tab's order. */
    val addedAt: Long = tracks.maxOfOrNull { it.addedAt } ?: 0L,
    /** The album's year, from the first of its songs that carries one. */
    val year: Int? = tracks.firstNotNullOfOrNull { it.year },
)

/**
 * An artist page's albums: newest first by year, an album with no year last,
 * then by when it was added.
 */
internal fun newestReleasesFirst(groups: List<CarAlbumGroup>): List<CarAlbumGroup> =
    groups.sortedWith(
        compareBy<CarAlbumGroup> { it.year == null }
            .thenByDescending { it.year ?: 0 }
            .thenByDescending { it.addedAt },
    )

/** One artist the car's Artists folder lists. [key] is the folded name. */
internal data class CarArtistGroup(
    val key: String,
    val name: String,
    val artworkUrl: String?,
    val tracks: List<Track>,
)

/**
 * The library's songs as albums, keyed by [CollectionLibrary.albumIdentity] and
 * ordered by title. A song whose album is a placeholder ("Single", its source's
 * name, "Unknown Album") belongs to no album card, as on the phone. The album
 * artist is [CollectionLibrary.albumArtistOf] (a file's album-artist tag, else
 * its track artist), and each card's tracks are kept in album order.
 */
internal fun carAlbumGroups(songs: List<Track>): List<CarAlbumGroup> {
    val groups = LinkedHashMap<String, MutableList<Track>>()
    val titles = HashMap<String, String>()
    val artists = HashMap<String, String>()
    for (track in songs) {
        val key = CollectionLibrary.trackAlbumKey(track) ?: continue
        groups.getOrPut(key) { mutableListOf() } += track
        titles.getOrPut(key) { track.album.orEmpty().trim() }
        artists.getOrPut(key) { CollectionLibrary.albumArtistOf(track) }
    }
    return groups.map { (key, tracks) ->
        CarAlbumGroup(
            key = key,
            title = titles.getValue(key),
            artist = artists.getValue(key),
            artworkUrl = tracks.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) },
            tracks = tracks.sortedWith(CollectionLibrary.byDiscAndTrack),
        )
    }.sortedWith(compareBy({ it.title.lowercase() }, { it.artist.lowercase() }))
}

/**
 * The library's songs as artists, keyed by the folded name, ordered by name.
 * A placeholder credit ("Various Artists", "Unknown Artist") has no artist
 * page, so it gets no card ([hasArtistPage]).
 */
internal fun carArtistGroups(songs: List<Track>): List<CarArtistGroup> {
    val groups = LinkedHashMap<String, MutableList<Track>>()
    val names = HashMap<String, String>()
    for (track in songs) {
        val name = CollectionLibrary.trackArtistNameOf(track) ?: continue
        val key = CollectionLibrary.nameOf(name)
        if (key.isEmpty()) continue
        groups.getOrPut(key) { mutableListOf() } += track
        names.getOrPut(key) { name }
    }
    return groups.map { (key, tracks) ->
        CarArtistGroup(
            key = key,
            name = names.getValue(key),
            artworkUrl = tracks.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) },
            tracks = tracks.sortedWith(compareBy({ it.album.orEmpty().lowercase() }, { it.discNumber ?: 1 }, { it.trackNumber ?: 0 })),
        )
    }.sortedBy { it.name.lowercase() }
}

/**
 * What a tap on a browse row does. `Say` is the reason there is nothing to play,
 * so the car UI can say it instead of leaving the tap unanswered.
 */
sealed class CarTap {
    data class Play(val request: CarPlayRequest) : CarTap()
    data class Say(val text: String) : CarTap()
}

/** How long a "nothing to play" answer stands for a second ask for the same row. */
private const val SAY_REUSE_MS = 5_000L

/** How long a tile's queue is kept, so its track list's rows play what the page listed. */
private const val TILE_QUEUE_KEEP_MS = 10 * 60_000L

/** One tile of the car's For You tab: an item and the row it came from. */
data class CarForYouEntry(val row: RecommendationRow, val item: RecommendationItem)

/**
 * What the car's For You tab reads and plays. Both apps wire this to the same
 * repository and the same shared `recommendationItemPlay`, so the car follows
 * the phone Recommendations page's per-type play rules instead of its own.
 */
interface CarRecommendationSource {
    /** The page as it stands now — a cached snapshot, never a network wait. */
    suspend fun page(): RecommendationPageState?

    /**
     * Plays [item] of [row] (whose items are [rowItems]). The answer keeps the
     * service's own words when it can't: dropping them is what made a failed tap
     * silent on the car.
     */
    suspend fun playItem(
        row: RecommendationRow,
        item: RecommendationItem,
        rowItems: List<RecommendationItem>,
    ): com.parachord.shared.recommendations.RecommendationPlay

    /**
     * A tile's cover: the item's own image, else one already looked up for it.
     * Never starts a lookup — [cardShown] does that — so a browse can't wait on one.
     */
    suspend fun imageFor(item: RecommendationItem): String? = item.imageUrl

    /**
     * A tile came on screen: look its cover or photo up, the way the phone's page
     * does for a card. Fire-and-forget — the browse never waits for a lookup — and
     * the page carries the art the next time the car reads it. Album and artist
     * recommendations from most providers arrive with none.
     */
    fun cardShown(item: RecommendationItem) = Unit

    /** Fires with a playlist id when an async weekly mosaic cover load lands. */
    val weeklyCoverUpdates: kotlinx.coroutines.flow.Flow<String>
        get() = kotlinx.coroutines.flow.emptyFlow()
}

/**
 * The For You tiles for [page], one per `type:id`, in a budgeted order rather
 * than page order: albums ([CAR_FOR_YOU_ALBUM_TILES]), then artists, then
 * playlists, then the last couple of songs — the Listeners row is never tiles
 * (people aren't covers), and the whole list is capped at [cap].
 *
 * Within one type, page order is kept, so the best-ranked album is the first tile.
 */
fun carForYouTiles(
    page: RecommendationPageState?,
    cap: Int = CAR_FOR_YOU_CAP,
    /** False lists what the page holds per type; true applies the tab's per-type budget. */
    budgeted: Boolean = true,
): List<CarForYouEntry> {
    if (page == null) return emptyList()
    val seen = HashSet<String>()
    val byType = LinkedHashMap<RecommendationType, MutableList<CarForYouEntry>>()
    for (section in page.sections) {
        for (row in section.rows) {
            if (row.listeners.isNotEmpty()) continue
            for (item in row.items) {
                if (!seen.add("${item.type}:${item.id}")) continue
                byType.getOrPut(item.type) { mutableListOf() } += CarForYouEntry(row, item)
            }
        }
    }
    val budget = mapOf(
        RecommendationType.ALBUM to CAR_FOR_YOU_ALBUM_TILES,
        RecommendationType.ARTIST to CAR_FOR_YOU_ARTIST_TILES,
        RecommendationType.PLAYLIST to CAR_FOR_YOU_PLAYLIST_TILES,
        RecommendationType.SONG to CAR_FOR_YOU_SONG_TILES,
    )
    val entries = ArrayList<CarForYouEntry>(cap)
    for (type in listOf(
        RecommendationType.ALBUM, RecommendationType.ARTIST,
        RecommendationType.PLAYLIST, RecommendationType.SONG,
    )) {
        val wanted = if (budgeted) budget[type] ?: 0 else cap
        val taken = byType[type].orEmpty().take(wanted)
        for (entry in taken) {
            // Budgeted: the whole list is one page, so the cap is global. Unbudgeted:
            // each type is its own pool (the car's categories), capped per type — a page
            // with 200 albums must not leave Artists and Playlists with nothing.
            if (budgeted && entries.size >= cap) return entries
            entries += entry
        }
    }
    return entries
}

/** The browse tree and tap rules for car screens, over a [CarLibrarySource]. */
class CarBrowse(
    private val source: CarLibrarySource,
    private val recommendations: CarRecommendationSource? = null,
    /**
     * An artist's **top songs** (shared `CatalogQueues.artistTopSongs`, the phone's
     * artist menu): the artist page offers "Play top 10 tracks" only when this answers,
     * so the row can't promise top songs and play their whole collection. A *tap* on
     * an artist tile uses the longer `CatalogQueues.artistPlay` instead.
     * Null, or no answer in [CAR_TOP_TRACKS_WAIT_MS], shows the library's tracks.
     */
    private val artistTopSongs: (suspend (String) -> CatalogQueue?)? = null,
    /** Home's Jump back in and Made from your listening, shown at the top of For You. */
    private val home: CarHomeSource? = null,
    /**
     * An artist's photo (the phone's artist-photo chain, `MetadataService.getArtistImage`,
     * which keeps its own cache). A browse waits at most [CAR_ARTIST_PHOTO_WAIT_MS]
     * for them; an artist with none in time shows their first cover.
     */
    private val artistImage: (suspend (String) -> String?)? = null,
    /**
     * An artist's discography (the phone's artist page, `MetadataService.getArtistAlbums`).
     * The artist page lists it newest first, waiting at most [CAR_TOP_TRACKS_WAIT_MS];
     * with no answer it lists their albums in the library.
     */
    private val artistAlbums: (suspend (String) -> List<com.parachord.shared.metadata.AlbumSearchResult>)? = null,
    /** The saved friends (their cached now-playing): For You's "On air now" row. */
    private val friends: (suspend () -> List<com.parachord.shared.model.Friend>)? = null,
    /** A friend's recent listens as tracks (the phone's friend page, Recent tab); the page waits at most [CAR_FRIEND_TRACKS_WAIT_MS]. */
    private val friendRecentTracks: (suspend (com.parachord.shared.model.Friend) -> List<Track>)? = null,
    /** A friend's top tracks (the Listeners row's, `FriendsRepository.listenerTopTracks`). */
    private val friendTopTracks: (suspend (com.parachord.shared.model.Friend) -> com.parachord.shared.repository.ListenerTopTracks)? = null,
    /**
     * A track's cover (the phone's friend page fill, `MetadataService.trackArtwork`) for a
     * friend's track that came without one. A page waits at most [CAR_ARTIST_PHOTO_WAIT_MS]
     * for the first [CAR_ARTIST_PHOTOS] together; a track with none in time keeps its placeholder.
     */
    private val trackCover: (suspend (Track) -> String?)? = null,
    private val nowMs: () -> Long = { com.parachord.shared.platform.currentTimeMillis() },
    /** The rotation seed for a read; tests pass a fixed one. */
    private val rotationSeed: (Long) -> Long = { now -> carRotationSeed(kotlinx.datetime.Instant.fromEpochMilliseconds(now)) },
    /**
     * Called with a parent id (`CarIds.friend(id)`) when a list that arrived after its page was
     * built has landed, so the car can ask for that page again.
     */
    private val onChildrenChanged: (parentId: String) -> Unit = {},
    /** Where a friend's lists keep loading after their page was built. */
    private val backgroundScope: kotlinx.coroutines.CoroutineScope =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default),
    /**
     * Settings → Auto (CarPlay on iOS): whether a Home or Recommendations tile plays
     * or opens its page ([CarHomeTileTap]). Read each time a tab is built, so a change
     * shows on the next read of the tab.
     */
    private val homeTileTap: suspend () -> CarHomeTileTap = { CarHomeTileTap.DEFAULT },
) {

    /** Fires when async recommendation cover art loads after tiles were served (e.g., weekly mosaics). */
    val recommendationCoverUpdates: kotlinx.coroutines.flow.Flow<String>
        get() = recommendations?.weeklyCoverUpdates ?: kotlinx.coroutines.flow.emptyFlow()

    /** Fires when async Jump back in tile art loads after tiles were served. */
    val homeTileArtUpdates: kotlinx.coroutines.flow.Flow<Unit>
        get() = home?.tileArtUpdates ?: kotlinx.coroutines.flow.emptyFlow()

    suspend fun children(parentId: String): List<CarItem> {
        CarIds.seeAllKeyOrNull(parentId)?.let { return seeAllChildren(it) }
        // A Home tile opened as a page (Settings → Auto: Opens its page) lists that page.
        homeTilePage(parentId)?.let { page ->
            // The tile itself: an album you don't have lists the tracks it would play.
            return if (page == parentId) tileQueuePage(parentId, homeTileAlbumArtist(parentId)) else children(page)
        }
        // …and so does a Recommendations tile.
        if (CarIds.forYouItemKeyOrNull(parentId) != null) return forYouChildren(parentId)
        CarIds.playlistIdOrNull(parentId)?.let { return playlistChildren(it) }
        CarIds.albumKeyOrNull(parentId)?.let { return albumChildren(it) }
        CarIds.artistKeyOrNull(parentId)?.let { return artistChildren(it) }
        CarIds.artistNamedOrNull(parentId)?.let { return artistChildren(CollectionLibrary.nameOf(it), it) }
        CarIds.friendIdOrNull(parentId)?.let { return friendChildren(it) }
        return when (parentId) {
            CarIds.ROOT -> listOfNotNull(
                homeFolder(),
                recommendations?.let { recommendationsFolder() },
                collectionFolder(),
                playlistsFolder(),
            )
            CarIds.HOME, CarIds.FOR_YOU -> homeChildren()
            CarIds.RECOMMENDATIONS -> recommendationChildren()
            CarIds.COLLECTION -> buildList {
                if (source.hasCollectionTracks()) add(collectionRadio())
                add(artistsFolder())
                add(albumsFolder())
                add(tracksFolder())
                add(friendsFolder())
            }
            CarIds.TRACKS -> tracksList().let { songs ->
                if (songs.isEmpty()) emptyList()
                else listOf(shuffleRow(CarIds.TRACKS_SHUFFLE, countOf(songs.size, "track"))) +
                    songs.map { songItem(it, CarIds.track(it.id)) }
            }
            CarIds.FRIENDS -> friendItems()
            CarIds.ALBUMS -> albumGroups().take(CAR_ALBUMS_CAP).map { albumItem(it) }
            CarIds.ARTISTS -> withArtistPhotos(artistGroups().take(CAR_ARTISTS_CAP).map { artistItem(it) })
            CarIds.PLAYLISTS -> buildList {
                add(lovedFolder())
                // Freshest first, as Home's playlist row: when the tracks last changed.
                source.playlists().sortedByDescending { com.parachord.shared.home.playlistFreshness(it) }
                    .forEach { add(playlistItem(it)) }
            }
            CarIds.LOVED -> lovedSongs(source.collectionTracks()).map { lovedItem(it) }
            else -> emptyList()
        }
    }

    suspend fun item(id: String): CarItem? {
        CarIds.seeAllKeyOrNull(id)?.let { return seeAllFolder(it) }
        when (id) {
            CarIds.ROOT -> return CarItem(CarIds.ROOT, "Parachord", null, null, null, true, false, CarItemKind.FOLDER)
            CarIds.HOME -> return homeFolder()
            CarIds.RECOMMENDATIONS -> return recommendationsFolder()
            CarIds.COLLECTION -> return collectionFolder()
            CarIds.FOR_YOU -> return homeFolder()
            CarIds.ALBUMS -> return albumsFolder()
            CarIds.ARTISTS -> return artistsFolder()
            CarIds.PLAYLISTS -> return playlistsFolder()
            CarIds.LOVED -> return lovedFolder()
            CarIds.TRACKS -> return tracksFolder()
            CarIds.FRIENDS -> return friendsFolder()
            CarIds.COLLECTION_RADIO -> return collectionRadio()
        }
        CarIds.friendIdOrNull(id)?.let { friendId ->
            return friendItems().firstOrNull { it.id == id }
                ?: savedFriends().firstOrNull { it.id == friendId }?.let { friendItem(it) }
        }
        CarIds.forYouItemKeyOrNull(id)?.let {
            val opens = homeTileTap() == CarHomeTileTap.OPEN
            return forYouEntry(id)?.let { entry -> forYouTile(entry, id, opens = opens) }
        }
        CarIds.albumKeyOrNull(id)?.let { key ->
            return albumGroups().firstOrNull { it.key == key }?.let { albumItem(it) }
        }
        CarIds.artistKeyOrNull(id)?.let { key ->
            return artistGroups().firstOrNull { it.key == key }?.let { artistItem(it) }
        }
        CarIds.artistNamedOrNull(id)?.let { name ->
            val group = artistGroups().firstOrNull { it.key == CollectionLibrary.nameOf(name) }
            return withArtistPhotos(listOf(CarItem(
                id = id, title = group?.name ?: name, subtitle = null, artworkUrl = group?.artworkUrl, album = null,
                isBrowsable = true, isPlayable = false, kind = CarItemKind.ARTIST,
            ))).single()
        }
        CarIds.lovedTrackIdOrNull(id)?.let { trackId ->
            return source.collectionTracks().firstOrNull { it.id == trackId }?.let { lovedItem(it) }
        }
        CarIds.playlistIdOrNull(id)?.let { playlistId ->
            return source.playlist(playlistId)?.let { playlistItem(it) }
        }
        CarIds.homePlaylistIdOrNull(id)?.let { playlistId ->
            val item = source.playlist(playlistId)?.let { homePlaylistItem(it) } ?: return null
            return if (homeTileTap() == CarHomeTileTap.OPEN) item.copy(isBrowsable = true, isPlayable = false) else item
        }
        CarIds.jumpKeyOrNull(id)?.let { key ->
            val rows = homeRows() ?: return null
            val tile = rows.jump.firstOrNull { com.parachord.shared.home.jumpTileKey(it) == key } ?: return null
            val art = com.parachord.shared.home.jumpTilesArt(
                listOf(tile), rows.loves, home?.tileArtFound().orEmpty(),
            )[key] ?: com.parachord.shared.home.JumpTileArt()
            val item = homeItem(tile, art)
            return if (homeTileTap() == CarHomeTileTap.OPEN && homeTilePage(id, rows) != null) {
                item.copy(isBrowsable = true, isPlayable = false)
            } else {
                item
            }
        }
        return null
    }

    /**
     * What a tap on [id] does: play something, or say why there is nothing to play.
     * Both car UIs call this, so a tap can never come to nothing in silence;
     * [playRequest] is the play-only form for callers that want a queue or nothing
     * (Home's Collection Radio tile).
     *
     * Null means "not a play id at all" — the car has nothing to do with it.
     */
    suspend fun tap(id: String): CarTap? {
        // A recommendation knows why it has nothing, in its service's own words.
        val home = homeTapFor(id)
        val answer = if (home != null) {
            home
        } else if (CarIds.forYouItemKeyOrNull(id) != null) {
            forYouTap(id)
        } else if (CarIds.tilePlayTileOrNull(id) != null) {
            tileRowTap(CarIds.tilePlayTileOrNull(id)!!, startIndex = 0, shuffle = null)
        } else if (CarIds.tileShuffleTileOrNull(id) != null) {
            tileRowTap(CarIds.tileShuffleTileOrNull(id)!!, startIndex = 0, shuffle = true)
        } else if (CarIds.parseTileTrack(id) != null) {
            val (tile, index) = CarIds.parseTileTrack(id)!!
            tileRowTap(tile, startIndex = index, shuffle = null)
        } else {
            val request = playRequestOrNull(id)
            when {
                request != null -> CarTap.Play(request)
                isBrowseTreeId(id) -> CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                else -> null
            }
        }
        when (answer) {
            is CarTap.Say -> rememberSay(id, answer.text)
            is CarTap.Play -> forgetSay(id)
            null -> Unit
        }
        return answer
    }

    /** The playable form of [tap], for a caller that only wants a queue. */
    suspend fun playRequest(id: String): CarPlayRequest? = (tap(id) as? CarTap.Play)?.request

    /**
     * The last "nothing to play" answer (id, text, when), so the second half of one
     * tap is free: CarPlay asks `playRequest` and then why. One slot, not a map — only
     * the tap that just ran can be described — and guarded, since an ObjC-exported
     * suspend call resumes on whatever thread finished it.
     */
    private var lastSay: Triple<String, String, Long>? = null
    private val sayLock = Mutex()

    private suspend fun rememberSay(id: String, text: String) = sayLock.withLock {
        lastSay = Triple(id, text, nowMs())
    }

    private suspend fun forgetSay(id: String) = sayLock.withLock {
        if (lastSay?.first == id) lastSay = null
    }

    /**
     * Why [id] had nothing to play, when [tap] just said so, or null. iOS asks twice
     * — `carPlayRequest`, then this — and this answers from the tap that already ran
     * ([SAY_REUSE_MS]) instead of resolving the whole rule (a catalog lookup, the
     * collection, MusicBrainz) a second time.
     */
    suspend fun recentlySaid(id: String): String? = sayLock.withLock {
        lastSay?.takeIf { (said, _, at) -> said == id && nowMs() - at <= SAY_REUSE_MS }?.second
    }

    private suspend fun playRequestOrNull(id: String): CarPlayRequest? {
        if (id == CarIds.COLLECTION_RADIO) {
            val all = source.collectionRadioTracks()
            return if (all.isEmpty()) null else CarPlayRequest(
                all, com.parachord.shared.playback.PLAY_ALL_START, true,
                PlaybackContext(type = COLLECTION_CONTEXT, name = HomeCopy.PLAY_COLLECTION_RADIO),
            )
        }
        if (id == CarIds.TRACKS_SHUFFLE) return tracksRequest(null, true)
        CarIds.friendRecentIdOrNull(id)?.let { return friendRecentRequest(it) }
        CarIds.parseFriendTrack(id)?.let { (friendId, key) -> return friendTopRequest(friendId, key) }
        CarIds.trackIdOrNull(id)?.let { return tracksRequest(it, null) }

        CarIds.albumKeyOrNull(id)?.let { key -> return albumRequest(key, null) }
        CarIds.albumShuffleKeyOrNull(id)?.let { key -> return albumRequest(key, true) }
        CarIds.albumPlayKeyOrNull(id)?.let { key -> return albumRequest(key, false) }
        CarIds.parseAlbumTrack(id)?.let { (key, trackId) -> return albumRequest(key, null, fromTrackId = trackId) }
        CarIds.artistKeyOrNull(id)?.let { key -> return artistRequest(key, null) }
        CarIds.artistShuffleKeyOrNull(id)?.let { key -> return artistRequest(key, true) }
        CarIds.artistTopKeyOrNull(id)?.let { key -> return artistTopRequest(key, 0) }
        CarIds.parseArtistTrack(id)?.let { (key, trackId) -> return artistRequest(key, null, fromTrackId = trackId) }
        CarIds.lovedTrackIdOrNull(id)?.let { trackId ->
            // The same capped, ordered list the folder shows.
            val loved = lovedSongs(source.collectionTracks())
            val idx = loved.indexOfFirst { it.id == trackId }
            return if (idx < 0) null else CarPlayRequest(
                loved, idx, null, PlaybackContext(type = COLLECTION_CONTEXT, name = "Loved Songs"),
            )
        }
        CarIds.playlistIdOrNull(id)?.let { return playlistRequest(it, null, false) }
        CarIds.playlistShuffleIdOrNull(id)?.let { return playlistRequest(it, null, true) }
        CarIds.playlistPlayIdOrNull(id)?.let { return playlistRequest(it, null, false) }
        CarIds.parsePlaylistTrack(id)?.let { (playlistId, position) ->
            return playlistRequest(playlistId, position, false)
        }
        return null
    }

    fun isBrowseTreeId(id: String): Boolean =
        id == CarIds.COLLECTION_RADIO ||
            id == CarIds.TRACKS_SHUFFLE ||
            CarIds.trackIdOrNull(id) != null ||
            CarIds.forYouItemKeyOrNull(id) != null ||
            CarIds.tilePlayTileOrNull(id) != null ||
            CarIds.tileShuffleTileOrNull(id) != null ||
            CarIds.parseTileTrack(id) != null ||
            CarIds.seeAllKeyOrNull(id) != null ||
            id == CarIds.HOME_LOVES ||
            CarIds.jumpKeyOrNull(id) != null ||
            CarIds.mixIdOrNull(id) != null ||
            CarIds.parseHomeAlbum(id) != null ||
            CarIds.homePlaylistIdOrNull(id) != null ||
            CarIds.listenAlongFriendIdOrNull(id) != null ||
            CarIds.friendIdOrNull(id) != null ||
            CarIds.friendRecentIdOrNull(id) != null ||
            CarIds.parseFriendTrack(id) != null ||
            CarIds.albumKeyOrNull(id) != null ||
            CarIds.albumShuffleKeyOrNull(id) != null ||
            CarIds.albumPlayKeyOrNull(id) != null ||
            CarIds.artistTopKeyOrNull(id) != null ||
            CarIds.parseAlbumTrack(id) != null ||
            CarIds.artistKeyOrNull(id) != null ||
            CarIds.artistNamedOrNull(id) != null ||
            CarIds.artistShuffleKeyOrNull(id) != null ||
            CarIds.parseArtistTrack(id) != null ||
            CarIds.playlistIdOrNull(id) != null ||
            CarIds.playlistShuffleIdOrNull(id) != null ||
            CarIds.playlistPlayIdOrNull(id) != null ||
            CarIds.parsePlaylistTrack(id) != null ||
            CarIds.lovedTrackIdOrNull(id) != null

    /**
     * Home's children: the shuffle-all tile first (it needs no network, so the
     * tab always has something to play on a cold car), then Home's rows in the
     * phone's order: Jump back in, Made from your listening, Your playlists,
     * Fresh Drops, Critical Darlings, On air now.
     */
    private suspend fun homeChildren(): List<CarItem> {
        val sections = homeSections()
        val seed = carRotationSeedFor()
        val used = HashSet<String>()
        return buildList {
            sections.forEach { addAll(carSectionItems(it, seed, used)) }
        }.distinctBy { it.id }
    }

    /**
     * Home's categories, each with everything it could show — the tab samples six
     * of them, a See all folder lists the pool. One builder for both, so the
     * expansion can't drift from what the row showed.
     */
    private suspend fun homeSections(): List<CarSection> {
        val rows = homeRows()
        val sections = homeSectionsAsPlayed(rows)
        if (homeTileTap() != CarHomeTileTap.OPEN) return sections
        val albums = HomeTileAlbums()
        suspend fun opened(item: CarItem) =
            if (homeTilePage(item.id, rows, albums) != null) item.copy(isBrowsable = true, isPlayable = false) else item
        return sections.map { section ->
            section.copy(items = section.items.map { opened(it) }, pinned = section.pinned.map { opened(it) })
        }
    }

    /**
     * The Collection's albums by [CollectionLibrary.albumIdentity], read once and only
     * when a tile asks: an album tile opens its page only when you have the album.
     */
    private inner class HomeTileAlbums {
        private var byIdentity: Map<String, String>? = null
        suspend fun keyOf(title: String, artist: String): String? {
            val identity = CollectionLibrary.albumIdentity(artist, title) ?: return null
            val map = byIdentity ?: albumGroups().mapNotNull { g ->
                CollectionLibrary.albumIdentity(g.artist, g.title)?.let { it to g.key }
            }.toMap().also { byIdentity = it }
            return map[identity]
        }
    }

    /**
     * The page a Home tile opens under [CarHomeTileTap.OPEN]: a playlist's, Loved Songs
     * for Recent Loves, an album's when it's in the Collection, and for an album you
     * don't have the tile's own id, whose page is the tracks it would play
     * ([tileQueuePage]). Null for any other id, and for a mix, which plays.
     */
    private suspend fun homeTilePage(
        id: String,
        rows: CarHomeRows? = null,
        albums: HomeTileAlbums = HomeTileAlbums(),
    ): String? {
        if (id == CarIds.HOME_LOVES) return CarIds.LOVED
        CarIds.homePlaylistIdOrNull(id)?.let { playlistId ->
            return source.playlist(playlistId)?.let { CarIds.playlist(it.id) }
        }
        CarIds.parseHomeAlbum(id)?.let { (title, artist) ->
            return albums.keyOf(title, artist)?.let { CarIds.album(it) } ?: id.takeIf { home != null }
        }
        CarIds.jumpKeyOrNull(id)?.let { key ->
            val tile = (rows ?: homeRows())?.jump?.firstOrNull { com.parachord.shared.home.jumpTileKey(it) == key }
                ?: return null
            return when (tile) {
                is com.parachord.shared.home.JumpTile.Playlist -> source.playlist(tile.playlist.id)?.let { CarIds.playlist(it.id) }
                is com.parachord.shared.home.JumpTile.Loves -> CarIds.LOVED
                is com.parachord.shared.home.JumpTile.Album ->
                    albums.keyOf(tile.album.album, tile.album.artist)?.let { CarIds.album(it) } ?: id.takeIf { home != null }
                is com.parachord.shared.home.JumpTile.Mix -> null
                is com.parachord.shared.home.JumpTile.UnsavedPlaylist -> null
            }
        }
        return null
    }

    /** Home's categories with every tile playing on tap; [homeSections] opens some under [CarHomeTileTap.OPEN]. */
    private suspend fun homeSectionsAsPlayed(rows: CarHomeRows?): List<CarSection> {
        // Collection Radio leads Jump back in when the library has tracks; an empty
        // library hides it instead of offering a playable tile that always fails.
        val hasRadio = source.hasCollectionTracks()
        val radioItems = rows?.let { homeItems(it) }.orEmpty()
        val radioPinned = if (hasRadio) listOf(collectionRadio().copy(title = HomeCopy.COLLECTION_RADIO)) else emptyList()
        return buildList {
            if (radioPinned.isNotEmpty() || radioItems.isNotEmpty()) {
                add(
                    CarSection(
                        key = CarSectionKeys.HOME_JUMP,
                        title = HomeCopy.JUMP_BACK_IN,
                        items = radioItems,
                        pinned = radioPinned,
                        group = if (rows != null) HomeCopy.JUMP_BACK_IN else null,
                        // Home's own order: the playlist, the loves, an album, a mix.
                        rotation = CarRotation.NONE,
                    ),
                )
            }
            if (rows != null) {
                add(
                    CarSection(
                        key = CarSectionKeys.HOME_MIXES,
                        title = HomeCopy.MIXES_TITLE,
                        items = carMixItems(rows),
                        pinned = recentLovesItems(rows),
                        group = HomeCopy.MIXES_TITLE,
                        // The provider round-robin order is Home's, not noise.
                        rotation = CarRotation.NONE,
                    ),
                )
                add(
                    CarSection(
                        key = CarSectionKeys.HOME_PLAYLISTS,
                        title = HomeCopy.PLAYLISTS_TITLE,
                        items = com.parachord.shared.home.freshestPlaylists(
                            source.playlists(), limit = CAR_SEE_ALL_CAP,
                        ).map { homePlaylistItem(it) },
                        group = HomeCopy.PLAYLISTS_TITLE,
                        // Freshest first is what the category means.
                        rotation = CarRotation.NONE,
                    ),
                )
                add(
                    CarSection(
                        key = CarSectionKeys.HOME_FRESH_DROPS,
                        title = CarGroups.FRESH_DROPS,
                        items = homeAlbumItems(rows.freshDrops),
                        group = CarGroups.FRESH_DROPS,
                        // New releases: rotate among the newest few, never past them.
                        rotation = CarRotation.HEAD,
                    ),
                )
                add(
                    CarSection(
                        key = CarSectionKeys.HOME_CRITICAL_DARLINGS,
                        title = CarGroups.CRITICAL_DARLINGS,
                        items = homeAlbumItems(rows.criticalDarlings),
                        group = CarGroups.CRITICAL_DARLINGS,
                    ),
                )
            }
            val onAir = CarSection(
                key = CarSectionKeys.HOME_ON_AIR,
                title = CarGroups.ON_AIR,
                layout = CarItemLayout.ICON_GRID,
                items = onAirFriendItems(cap = CAR_SEE_ALL_CAP),
                group = CarGroups.ON_AIR,
            )
            if (onAir.items.isNotEmpty()) add(onAir)
        }
    }

    /**
     * A category's full list, in the pool's own order (never rotated — the point of
     * See all is that you can find something you half-remembered).
     */
    private suspend fun seeAllChildren(key: String): List<CarItem> {
        val sections = when {
            key.startsWith("home:") -> homeSections()
            key.startsWith("rec:") -> recommendationSections()
            else -> emptyList()
        }
        val section = sections.firstOrNull { it.key == key } ?: return emptyList()
        // The folder is one category, headed by its own name: no group of the same
        // text inside it, and exactly the pool its tile counted.
        val rows = seeAllRows(section)
        // Its rows are on screen now, so they are what may ask for their covers.
        askShownArt(rows)
        return rows
    }

    /** The See all folder itself: titled with the category, which is the page header a car draws. */
    private suspend fun seeAllFolder(key: String): CarItem? {
        val sections = when {
            key.startsWith("home:") -> homeSections()
            key.startsWith("rec:") -> recommendationSections()
            else -> emptyList()
        }
        val section = sections.firstOrNull { it.key == key } ?: return null
        val total = seeAllRows(section).size
        return CarItem(
            id = CarIds.seeAll(key),
            title = section.title,
            subtitle = com.parachord.shared.format.countOf(total, "item"),
            artworkUrl = null, album = null,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.FOLDER,
            layout = section.layout,
        )
    }

    /** The rotation seed for this read, from the car's own clock. */
    private fun carRotationSeedFor(): Long =
        try {
            rotationSeed(nowMs())
        } catch (e: Exception) {
            com.parachord.shared.platform.Log.w("CarBrowse", "rotation seed failed: ${e.message}")
            0L
        }

    /** The recommendation tiles only, sampled per type, each type a category. */
    private suspend fun recommendationChildren(): List<CarItem> {
        val sections = recommendationSections()
        val seed = carRotationSeedFor()
        val used = HashSet<String>()
        val shown = buildList {
            sections.forEach { addAll(carSectionItems(it, seed, used, count = CAR_SECTION_TILES)) }
        }.distinctBy { it.id }
        askShownArt(shown)
        return shown
    }

    /**
     * The page's items per type, each carrying its section title. Covers come from
     * the repository's lookup map (the page's own items are never rewritten with
     * found art), a tile that already has art sorts first inside its type, and
     * rotation only picks among the covered ones, so a sample never shows a blank
     * square while covered tiles are waiting.
     *
     * The pool here is everything the page holds (See all lists it), so nobody asks
     * for art yet: [askShownArt] does, for the tiles a screen is actually given — a
     * cover lookup costs a MusicBrainz request, gated at 1 req/s.
     */
    private suspend fun recommendationSections(): List<CarSection> {
        val page = recommendations?.page() ?: return emptyList()
        // Unbudgeted: the tab samples six per type itself, and See all lists what the
        // page actually holds (the phone's per-type budget is what the old flat list needed).
        val entries = carForYouTiles(page, cap = CAR_SEE_ALL_CAP, budgeted = false)
        if (entries.isEmpty()) return emptyList()
        // Settings → Auto: every recommendation has a page, so every tile opens it.
        val opens = homeTileTap() == CarHomeTileTap.OPEN
        val arts = entries.map { entry ->
            val found = try {
                recommendations?.imageFor(entry.item)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            found?.takeIf(String::isNotBlank) ?: entry.item.imageUrl?.takeIf(String::isNotBlank)
        }
        // No SONG section: a wall of single-track tiles is what the per-type budget
        // existed to prevent (CAR_FOR_YOU_SONG_TILES = 0), and each type is its own
        // category here anyway.
        return listOf(
            RecommendationType.ALBUM, RecommendationType.ARTIST, RecommendationType.PLAYLIST,
        ).mapNotNull { type ->
            val indices = entries.indices
                .filter { entries[it].item.type == type }
                .sortedBy { arts[it] == null } // covers first, page order kept (stable sort)
            if (indices.isEmpty()) return@mapNotNull null
            CarSection(
                key = when (type) {
                    RecommendationType.ALBUM -> CarSectionKeys.REC_ALBUM
                    RecommendationType.ARTIST -> CarSectionKeys.REC_ARTIST
                    RecommendationType.PLAYLIST -> CarSectionKeys.REC_PLAYLIST
                    RecommendationType.SONG -> CarSectionKeys.REC_SONG
                },
                title = carForYouGroup(type),
                items = indices.map { index ->
                    forYouTile(
                        entries[index],
                        CarIds.forYouItem(type.name, entries[index].item.id),
                        arts[index],
                        opens,
                    )
                },
                group = carForYouGroup(type),
                layout = if (type == RecommendationType.ARTIST) CarItemLayout.ICON_GRID else CarItemLayout.GRID,
                // Head-window = the tiles that already have art: rotation stays inside
                // them, and only a category with fewer than a full sample of covers
                // reaches into the rest.
                rotation = CarRotation.HEAD,
                headWindow = indices.count { arts[it] != null },
            )
        }
    }

    /**
     * The repository's art lookups, for the tiles a screen is given: the tab's
     * sample, or a See all folder's rows. Never for a whole pool — the phone page
     * asks only for what it draws (docs/agents/plugins-axe.md, Recommendations → covers and photos).
     */
    private suspend fun askShownArt(shown: List<CarItem>) {
        val source = recommendations ?: return
        val ids = shown.mapNotNull { CarIds.forYouItemKeyOrNull(it.id) }.toSet()
        if (ids.isEmpty()) return
        val entries = carForYouTiles(
            page = try {
                source.page()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            },
            cap = CAR_SEE_ALL_CAP,
            budgeted = false,
        )
        entries.filter { (it.item.type.name to it.item.id) in ids }.forEach { entry ->
            try {
                source.cardShown(entry.item)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // A cover that can't be asked for leaves the tile as it is.
            }
        }
    }

    private suspend fun homeRows(): CarHomeRows? {
        val source = home ?: return null
        return try {
            source.rows()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun homeItem(
        tile: com.parachord.shared.home.JumpTile,
        art: com.parachord.shared.home.JumpTileArt,
        notifyShown: Boolean = false,
    ): CarItem {
        if (notifyShown && art.isEmpty) home?.tileShown(tile, art)
        val kind = when (tile) {
            is com.parachord.shared.home.JumpTile.Playlist,
            is com.parachord.shared.home.JumpTile.UnsavedPlaylist -> CarItemKind.PLAYLIST
            is com.parachord.shared.home.JumpTile.Album,
            is com.parachord.shared.home.JumpTile.Loves,
            is com.parachord.shared.home.JumpTile.Mix -> CarItemKind.RECOMMENDATION
        }
        return CarItem(
            id = CarIds.jump(com.parachord.shared.home.jumpTileKey(tile)),
            title = com.parachord.shared.home.jumpTileTitle(tile),
            subtitle = tile.subtitle,
            artworkUrl = art.imageUrl ?: art.mosaic.firstOrNull(),
            album = (tile as? com.parachord.shared.home.JumpTile.Album)?.album?.album,
            isBrowsable = false, isPlayable = true, kind = kind,
        )
    }

    /** Home's Jump back in tiles (the section's pinned radio tile is added by [homeSections]). */
    private fun homeItems(rows: CarHomeRows): List<CarItem> {
        val artByKey = com.parachord.shared.home.jumpTilesArt(
            rows.jump, rows.loves, home?.tileArtFound().orEmpty(),
        )
        return rows.jump.map { tile ->
            val key = com.parachord.shared.home.jumpTileKey(tile)
            homeItem(tile, artByKey[key] ?: com.parachord.shared.home.JumpTileArt(), notifyShown = true)
        }
    }

    /** Made from your listening: every mix, in Home's own order. */
    private fun carMixItems(rows: CarHomeRows): List<CarItem> =
        rows.mixes.map { mix ->
            CarItem(
                id = CarIds.mix(mix.id),
                title = mix.title,
                subtitle = mix.resolverName,
                artworkUrl = mix.imageUrl ?: mix.mosaic.firstOrNull(),
                album = null, isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION,
            )
        }

    /** The Recent Loves tile, pinned ahead of the mixes (never rotated). */
    private fun recentLovesItems(rows: CarHomeRows): List<CarItem> {
        if (rows.loves.isEmpty()) return emptyList()
        val art = com.parachord.shared.home.jumpTileArt(com.parachord.shared.home.JumpTile.Loves(rows.loves), rows.loves)
        return listOf(
            CarItem(
                id = CarIds.HOME_LOVES,
                title = com.parachord.shared.home.HomeCopy.RECENT_LOVES,
                subtitle = com.parachord.shared.home.HomeCopy.lovesSubtitle(rows.loves.size),
                artworkUrl = art.imageUrl ?: art.mosaic.firstOrNull(),
                album = null, isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION,
            ),
        )
    }

    private suspend fun onAirFriends(cap: Int = CAR_ON_AIR_CAP): List<com.parachord.shared.model.Friend> {
        val read = friends ?: return emptyList()
        return try {
            carOnAirFriends(read(), cap = cap)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** On air now: each friend with what they're playing; a tap listens along. */
    private suspend fun onAirFriendItems(cap: Int = CAR_ON_AIR_CAP): List<CarItem> =
        onAirFriends(cap = cap).map { f ->
        CarItem(
            id = CarIds.listenAlong(f.id),
            title = f.displayName,
            // A car's grid tile draws two lines: their name, then the track and its artist.
            subtitle = carFriendSubtitle(f),
            // Their avatar, else the avatar placeholder (carPlaceholderArt): the tile is the person.
            artworkUrl = f.avatarUrl?.takeIf { it.isNotBlank() },
            album = null, isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION,
        )
    }

    private suspend fun savedFriends(): List<com.parachord.shared.model.Friend> {
        val read = friends ?: return emptyList()
        return try {
            read()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Collection › Friends: the phone's "Recently Active" friends (`CollectionSort`'s `ACTIVE`:
     * played something in the last 14 days, newest first), plus any on air; an on-air one says
     * what they're playing. A quieter friend's page still opens by its id.
     */
    private suspend fun friendItems(): List<CarItem> {
        val saved = savedFriends()
        val active = com.parachord.shared.library.CollectionSort.friends(
            saved, com.parachord.shared.library.FriendSort.ACTIVE, "", nowMs(),
        )
        val onAirMissing = saved.filter { it.isOnAir && active.none { a -> a.id == it.id } }
        val shown = onAirMissing + active
        // Two rows with one name (one person's two profiles) say whose is whose.
        val shared = shown.groupBy { it.displayName.trim().lowercase() }.filterValues { it.size > 1 }.keys
        return shown.map { friendItem(it, withUsername = it.displayName.trim().lowercase() in shared) }
    }

    private fun friendItem(f: com.parachord.shared.model.Friend, withUsername: Boolean = false) = CarItem(
        id = CarIds.friend(f.id), title = f.displayName,
        subtitle = carFriendListSubtitle(f, withUsername),
        artworkUrl = f.avatarUrl?.takeIf { it.isNotBlank() },
        album = null, isBrowsable = true, isPlayable = false, kind = CarItemKind.FOLDER,
    )

    /** A friend's list and, for top tracks, the period it covers. */
    private class FriendTracks(val tracks: List<Track>, val period: String? = null)

    private class FriendList(val at: Long, val list: FriendTracks)

    private val friendLists = HashMap<String, FriendList>()
    private val friendInflight = HashMap<String, kotlinx.coroutines.Deferred<FriendTracks>>()

    private val recentLookup: (suspend (com.parachord.shared.model.Friend) -> FriendTracks)? =
        friendRecentTracks?.let { r -> { f -> FriendTracks(r(f)) } }
    private val topLookup: (suspend (com.parachord.shared.model.Friend) -> FriendTracks)? =
        friendTopTracks?.let { t -> { f -> t(f).let { FriendTracks(it.tracks, it.period) } } }
    private val friendListsLock = kotlinx.coroutines.sync.Mutex()

    /** Requests whose page has stopped waiting: only their landing tells the car. */
    private val friendPageDone = HashSet<String>()

    /**
     * A friend's list from [lookup]: the answer kept for [FRIEND_LIST_TTL_MS], else one shared
     * request that keeps running in [backgroundScope] for up to [CAR_FRIEND_TRACKS_WAIT_MS]
     * whoever stopped waiting for it. An answer that lands after a page was built tells the car
     * the friend's page changed. A failed or slow request keeps nothing and is asked again.
     */
    private suspend fun friendSource(
        f: com.parachord.shared.model.Friend,
        kind: String,
        lookup: (suspend (com.parachord.shared.model.Friend) -> FriendTracks)?,
    ): kotlinx.coroutines.Deferred<FriendTracks> {
        if (lookup == null) return kotlinx.coroutines.CompletableDeferred(FriendTracks(emptyList()))
        val key = "$kind:${f.id}"
        return friendListsLock.withLock {
            friendLists[key]?.takeIf { nowMs() - it.at < FRIEND_LIST_TTL_MS }
                ?.let { return@withLock kotlinx.coroutines.CompletableDeferred(it.list) }
            friendInflight[key] ?: run { friendPageDone.remove(key); null } ?: backgroundScope.async {
                var answer: FriendTracks? = null
                var pageGone = false
                try {
                    answer = try {
                        kotlinx.coroutines.withTimeoutOrNull(CAR_FRIEND_TRACKS_WAIT_MS) { lookup(f) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Our own scope going away ends this; anyone else's cancellation is no answer.
                        if (!currentCoroutineContext().isActive) throw e
                        null
                    } catch (_: Exception) {
                        null
                    }
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        friendListsLock.withLock {
                            friendInflight.remove(key)
                            if (answer != null) friendLists[key] = FriendList(nowMs(), answer)
                            pageGone = friendPageDone.remove(key)
                        }
                    }
                }
                if (pageGone && !answer?.tracks.isNullOrEmpty()) onChildrenChanged(CarIds.friend(f.id))
                answer ?: FriendTracks(emptyList())
            }.also { friendInflight[key] = it }
        }
    }

    /** [d]'s list, or none when it was cancelled; only our own cancellation propagates. */
    private suspend fun settled(d: kotlinx.coroutines.Deferred<FriendTracks>): FriendTracks =
        try {
            d.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            FriendTracks(emptyList())
        }

    /** A friend's tracks from [lookup], or none when there's no source, it fails or is slow. */
    private suspend fun friendTracks(
        f: com.parachord.shared.model.Friend,
        lookup: (suspend (com.parachord.shared.model.Friend) -> FriendTracks)?,
        kind: String,
    ): List<Track> = settled(friendSource(f, kind, lookup)).tracks

    private fun friendTrackKey(t: Track) = "${normalizeStr(t.artist)}|${normalizeStr(t.title)}"

    private suspend fun friendChildren(friendId: String): List<CarItem> {
        val f = savedFriends().firstOrNull { it.id == friendId } ?: return emptyList()
        val (recent, top) = friendRecentAndTop(f)
        return buildList {
            if (carIsOnAir(f)) add(playRow(CarIds.listenAlong(f.id), "Listen Along", carFriendSubtitle(f) ?: f.displayName))
            if (recent.tracks.isNotEmpty()) add(playRow(CarIds.friendRecent(f.id), "Play recent listens", countOf(recent.tracks.size, "track")))
            val topGroup = carTopTracksTitle(top.period.orEmpty())
            withTrackCovers(top.tracks.distinctBy { friendTrackKey(it) }, CarIds.friend(f.id)).forEach { t ->
                add(songItem(t, CarIds.friendTrack(f.id, friendTrackKey(t))).copy(group = topGroup))
            }
        }
    }

    /**
     * A friend's recent and top lists, asked at once. Once one has answered the other gets
     * [CAR_FRIEND_SECOND_SOURCE_WAIT_MS] more, all within [CAR_FRIEND_TRACKS_WAIT_MS]; a list
     * that answers later is absent from this page.
     */
    private suspend fun friendRecentAndTop(
        f: com.parachord.shared.model.Friend,
    ): Pair<FriendTracks, FriendTracks> {
        val r = friendSource(f, "recent", recentLookup)
        val t = friendSource(f, "top", topLookup)
        kotlinx.coroutines.withTimeoutOrNull(CAR_FRIEND_TRACKS_WAIT_MS) {
            kotlinx.coroutines.selects.select<Unit> {
                r.onJoin { }
                t.onJoin { }
            }
            kotlinx.coroutines.withTimeoutOrNull(CAR_FRIEND_SECOND_SOURCE_WAIT_MS) {
                r.join()
                t.join()
            }
        }
        // Decided from the stored state under the lock, the same lock a landing list takes: a list
        // stored before this point is on the page, one still in flight tells the car when it lands.
        return friendListsLock.withLock {
            heldList("recent", f, r) to heldList("top", f, t)
        }
    }

    private suspend fun heldList(
        kind: String,
        f: com.parachord.shared.model.Friend,
        d: kotlinx.coroutines.Deferred<FriendTracks>,
    ): FriendTracks {
        val key = "$kind:${f.id}"
        if (key in friendInflight) {
            friendPageDone.add(key)
            return FriendTracks(emptyList())
        }
        friendLists[key]?.let { return it.list }
        return if (d.isCompleted && !d.isCancelled) d.await() else FriendTracks(emptyList())
    }

    /** Covers looked up this session by [friendTrackKey]; null is a lookup that answered with none. */
    private val trackCoverCache = HashMap<String, String?>()
    private val trackCoverInflight = HashMap<String, kotlinx.coroutines.Deferred<Unit>>()
    /** Pages (parent ids) built while these covers were still being looked up. */
    private val trackCoverWaiting = HashMap<String, Set<String>>()
    private val trackCoverLock = kotlinx.coroutines.sync.Mutex()
    /** At most four cover lookups run at once; the rest wait their turn (their timeout runs meanwhile). */
    private val trackCoverSlots = kotlinx.coroutines.sync.Semaphore(4)

    /** The pages (parent ids) still waiting to be told a cover landed. */
    internal suspend fun pagesWaitingOnCovers(): Set<String> = trackCoverLock.withLock { trackCoverWaiting.keys.toSet() }

    /** One shared lookup per track, running in [backgroundScope] up to [CAR_TRACK_COVER_LATE_MS]. */
    private fun coverLookupLocked(t: Track, lookup: suspend (Track) -> String?): kotlinx.coroutines.Deferred<Unit> {
        val key = friendTrackKey(t)
        trackCoverInflight[key]?.let { return it }
        return backgroundScope.async {
            var answered = false
            var url: String? = null
            try {
                val got = kotlinx.coroutines.withTimeoutOrNull(CAR_TRACK_COVER_LATE_MS) {
                    try {
                        Result.success(trackCoverSlots.withPermit { lookup(t) }?.takeIf { it.isNotBlank() })
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Our own scope or the timeout ends this; anyone else's cancellation is no answer.
                        if (!currentCoroutineContext().isActive) throw e
                        null
                    } catch (_: Exception) {
                        null
                    }
                }
                if (got != null) { answered = true; url = got.getOrNull() }
            } finally {
                val tell = withContext(kotlinx.coroutines.NonCancellable) {
                    trackCoverLock.withLock {
                        trackCoverInflight.remove(key)
                        if (answered) trackCoverCache[key] = url
                        val pages = trackCoverWaiting.filterValues { key in it }.keys.toList()
                        if (url != null) {
                            // The page reloads with this cover and registers what's still running.
                            pages.forEach { trackCoverWaiting.remove(it) }
                            pages
                        } else {
                            // No cover: the page stops waiting on this one, and on nothing once all are done.
                            pages.forEach { page ->
                                val left = trackCoverWaiting.getValue(page) - key
                                if (left.isEmpty()) trackCoverWaiting.remove(page) else trackCoverWaiting[page] = left
                            }
                            emptyList()
                        }
                    }
                }
                tell.forEach { onChildrenChanged(it) }
            }
        }.also { trackCoverInflight[key] = it }
    }

    /**
     * [tracks] with covers for the first [CAR_FRIEND_TRACK_COVERS] that have none, looked up at
     * once and waited for together at most [CAR_ARTIST_PHOTO_WAIT_MS]; the rest keep their
     * placeholder. A lookup still running then keeps going in [backgroundScope] (up to
     * [CAR_TRACK_COVER_LATE_MS]) and, when it finds a cover, tells the car [parentId] changed,
     * once per page build. Hits and misses are kept for the session, so reopening a page asks
     * nothing again; a lookup that threw or ran out of time isn't kept and is asked again.
     */
    internal suspend fun withTrackCovers(tracks: List<Track>, parentId: String? = null): List<Track> {
        val lookup = trackCover ?: return tracks
        val wanted = tracks.take(CAR_FRIEND_TRACK_COVERS)
            .filter { it.artworkUrl.isNullOrBlank() }
            .distinctBy { friendTrackKey(it) }
        val running = trackCoverLock.withLock {
            wanted.filter { friendTrackKey(it) !in trackCoverCache }.map { coverLookupLocked(it, lookup) }
        }
        if (running.isNotEmpty()) {
            kotlinx.coroutines.withTimeoutOrNull(CAR_ARTIST_PHOTO_WAIT_MS) { running.forEach { it.join() } }
        }
        // Decided under the lock a landing cover takes: one cached now is on this page, one still
        // in flight tells the car when it lands.
        val known = trackCoverLock.withLock {
            if (parentId != null) {
                val pending = wanted.map { friendTrackKey(it) }.filter { it in trackCoverInflight }.toSet()
                if (pending.isEmpty()) trackCoverWaiting.remove(parentId) else trackCoverWaiting[parentId] = pending
            }
            HashMap(trackCoverCache)
        }
        return tracks.map { t ->
            if (!t.artworkUrl.isNullOrBlank()) t else known[friendTrackKey(t)]?.let { t.copy(artworkUrl = it) } ?: t
        }
    }

    private fun friendContext(f: com.parachord.shared.model.Friend) =
        PlaybackContext(type = "friend", name = f.displayName, id = "${f.service}:${f.username}")

    private suspend fun friendRecentRequest(friendId: String): CarPlayRequest? {
        val f = savedFriends().firstOrNull { it.id == friendId } ?: return null
        return groupRequest(friendTracks(f, recentLookup, "recent"), null, 0, friendContext(f))
    }

    private suspend fun friendTopRequest(friendId: String, key: String): CarPlayRequest? {
        val f = savedFriends().firstOrNull { it.id == friendId } ?: return null
        val top = friendTracks(f, topLookup, "top").distinctBy { friendTrackKey(it) }
        val start = top.indexOfFirst { friendTrackKey(it) == key }.takeIf { it >= 0 } ?: return null
        return groupRequest(top, null, start, friendContext(f))
    }

    /**
     * The friend a For You tile listens along with, or null for any other id or
     * a friend no longer saved. The platform starts its own Listen Along with
     * them ([playRequest] has nothing to play for it).
     */
    suspend fun listenAlongFriend(id: String): com.parachord.shared.model.Friend? {
        val friendId = CarIds.listenAlongFriendIdOrNull(id) ?: return null
        val read = friends ?: return null
        // Any saved friend by that id, not only one still on air: the tile was on
        // screen a while, and Listen Along itself says when they've stopped.
        return try {
            read().firstOrNull { it.id == friendId }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun homeAlbumItems(cards: List<CarAlbumCard>): List<CarItem> = cards.map { card ->
        CarItem(
            id = CarIds.homeAlbum(card.title, card.artist), title = card.title, subtitle = card.subtitle,
            artworkUrl = card.artworkUrl, album = card.title,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION,
        )
    }

    /**
     * Home's tiles: the loves, a Jump back in tile, a feed album, a mix. Null when [id]
     * isn't one of them; otherwise a play or the reason there is none.
     */
    private suspend fun homeTapFor(id: String): CarTap? {
        val source = home
        if (id == CarIds.HOME_LOVES) return source?.let { homeTap { it.playLoves() } }
        CarIds.jumpKeyOrNull(id)?.let { key ->
            val tile = homeRows()?.jump?.firstOrNull { com.parachord.shared.home.jumpTileKey(it) == key }
            return when {
                source == null -> null
                tile == null -> CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                else -> homeTap { source.playTile(tile) }
            }
        }
        CarIds.parseHomeAlbum(id)?.let { (title, artist) ->
            return source?.let { homeTap { it.playAlbum(title, artist) } }
                ?: CarTap.Say(CarMessages.NOTHING_TO_PLAY)
        }
        CarIds.homePlaylistIdOrNull(id)?.let { playlistId ->
            val playlist = this.source.playlist(playlistId)
            return when {
                playlist == null -> CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                source != null -> homeTap { source.playPlaylist(playlist.id, playlist.name) }
                else -> playlistRequest(playlist.id, null, false)?.let { CarTap.Play(it) }
                    ?: CarTap.Say(CarMessages.NOTHING_TO_PLAY)
            }
        }
        CarIds.mixIdOrNull(id)?.let { mixId ->
            val mix = homeRows()?.mixes?.firstOrNull { it.id == mixId }
            return when {
                source == null -> null
                mix == null -> CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                else -> homeTap { source.playMix(mix) }
            }
        }
        return null
    }

    /**
     * A Home tap's queue as a car play. A failure keeps its own words ("Could not load
     * Daily Jams", the phone's Home notice), an empty one is "nothing to play" — a
     * lookup that failed must not be reported as a row with no music.
     */
    private suspend fun homeTap(queue: suspend () -> com.parachord.shared.home.HomeQueue): CarTap =
        when (val q = try { queue() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }) {
            is com.parachord.shared.home.HomeQueue.Play ->
                if (q.tracks.isEmpty()) CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                else CarTap.Play(CarPlayRequest(q.tracks, q.startIndex, q.shuffle, q.context))
            is com.parachord.shared.home.HomeQueue.Failed -> CarTap.Say(q.message)
            else -> CarTap.Say(CarMessages.NOTHING_TO_PLAY)
        }

    /** The tile with this id, found in the page as it stands now. */
    private suspend fun forYouEntry(id: String): CarForYouEntry? {
        val (type, itemId) = CarIds.forYouItemKeyOrNull(id) ?: return null
        // Same pool the tiles were built from, or a shown tile resolves to nothing.
        return carForYouTiles(recommendations?.page(), cap = CAR_SEE_ALL_CAP, budgeted = false)
            .firstOrNull { it.item.type.name == type && it.item.id == itemId }
    }

    /** A For You tile: its queue, or the service's reason there is none. */
    private suspend fun forYouTap(id: String): CarTap {
        val entry = forYouEntry(id) ?: return CarTap.Say(CarMessages.NOTHING_TO_PLAY)
        val source = recommendations ?: return CarTap.Say(CarMessages.NOTHING_TO_PLAY)
        val answer = try {
            source.playItem(entry.row, entry.item, entry.row.items)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return CarTap.Say(com.parachord.shared.recommendations.RecommendationCopy.couldntLoad(entry.item.displayName))
        }
        return when (answer) {
            is com.parachord.shared.recommendations.RecommendationPlay.Play ->
                if (answer.queue.tracks.isEmpty()) CarTap.Say(CarMessages.NOTHING_TO_PLAY)
                else CarTap.Play(CarPlayRequest(answer.queue.tracks, 0, null, answer.queue.context))
            is com.parachord.shared.recommendations.RecommendationPlay.Message -> CarTap.Say(answer.text)
        }
    }

    /**
     * What the tile [id] plays — a recommendation by the shared per-type rules, a Home
     * tile by Home's — for its track list ([tileQueuePage]) and that list's rows. The last
     * queue is kept for [TILE_QUEUE_KEEP_MS], so a row's index means the track the page
     * listed and a page and its taps cost one lookup.
     */
    private suspend fun tileAnswer(id: String): CarTap {
        tileQueueLock.withLock {
            tileQueue?.takeIf { (kept, _, at) -> kept == id && nowMs() - at <= TILE_QUEUE_KEEP_MS }
                ?.let { return it.second }
        }
        val answer = if (CarIds.forYouItemKeyOrNull(id) != null) forYouTap(id)
        else homeTapFor(id) ?: CarTap.Say(CarMessages.NOTHING_TO_PLAY)
        if (answer is CarTap.Play) tileQueueLock.withLock { tileQueue = Triple(id, answer, nowMs()) }
        return answer
    }

    private var tileQueue: Triple<String, CarTap, Long>? = null
    private val tileQueueLock = Mutex()

    /** A row of a tile's track list: the tile's queue from [startIndex], or shuffled. */
    private suspend fun tileRowTap(id: String, startIndex: Int, shuffle: Boolean?): CarTap =
        when (val answer = tileAnswer(id)) {
            is CarTap.Play -> {
                val tracks = answer.request.tracks
                CarTap.Play(
                    answer.request.copy(
                        startIndex = if (shuffle == true) com.parachord.shared.playback.PLAY_ALL_START
                        else startIndex.takeIf { it in tracks.indices } ?: 0,
                        shuffle = shuffle,
                    ),
                )
            }
            else -> answer
        }

    /**
     * A tile's track list (Settings → Auto: Opens its page): Go to the artist (an album,
     * when they have a page), Play, Shuffle, then each track the tile would play. With
     * nothing to play it is one Play row that says why when tapped.
     */
    private suspend fun tileQueuePage(id: String, albumArtist: String?): List<CarItem> {
        val answer = tileAnswer(id)
        val tracks = (answer as? CarTap.Play)?.request?.tracks.orEmpty()
        if (tracks.isEmpty()) {
            val why = (answer as? CarTap.Say)?.text ?: CarMessages.NOTHING_TO_PLAY
            return listOf(playRow(CarIds.tilePlay(id), "Play", why))
        }
        val artist = albumArtist?.takeIf(String::isNotBlank)
        val goToArtist = artist?.let { name ->
            CollectionLibrary.nameOf(name).takeIf {
                it.isNotEmpty() && com.parachord.shared.metadata.hasArtistPage(name, null)
            }?.let { artistLinkItem(it, name) }
        }
        val count = countOf(tracks.size, "track")
        return buildList {
            goToArtist?.let { add(it) }
            add(playRow(CarIds.tilePlay(id), "Play", count))
            add(shuffleRow(CarIds.tileShuffle(id), count))
            tracks.take(CAR_PLAYLIST_CAP).forEachIndexed { index, track ->
                add(songItem(track, CarIds.tileTrack(id, index)))
            }
        }
    }

    /** The artist of a Home album tile (a feed album or a Jump back in album), for its page's Go to row. */
    private suspend fun homeTileAlbumArtist(id: String): String? {
        CarIds.parseHomeAlbum(id)?.let { return it.second }
        val key = CarIds.jumpKeyOrNull(id) ?: return null
        val tile = homeRows()?.jump?.firstOrNull { com.parachord.shared.home.jumpTileKey(it) == key }
        return (tile as? com.parachord.shared.home.JumpTile.Album)?.album?.artist
    }

    /**
     * A Recommendations tile's page (Settings → Auto: Opens its page). An artist opens
     * their artist page and an album in the Collection its album page. Any other album,
     * and a playlist, lists the tracks the tile would play ([tileQueuePage]).
     */
    private suspend fun forYouChildren(id: String): List<CarItem> {
        val entry = forYouEntry(id) ?: return emptyList()
        val item = entry.item
        if (item.type == RecommendationType.ARTIST) return children(CarIds.artistNamed(item.name))
        if (item.type == RecommendationType.ALBUM) {
            HomeTileAlbums().keyOf(item.name, item.artist.orEmpty())?.let { return children(CarIds.album(it)) }
        }
        return tileQueuePage(id, item.artist.takeIf { item.type == RecommendationType.ALBUM })
    }

    private suspend fun songs(): List<Track> = source.songs()

    /**
     * The artists the car lists: the Collection's cards when the source has
     * them (the phone's Artists tab), each with their songs in the library for
     * the page's fallback list; else built from the songs.
     */
    private suspend fun artistGroups(): List<CarArtistGroup> {
        val cards = source.artists() ?: return carArtistGroups(songs())
        val bySongs = carArtistGroups(songs()).associateBy { it.key }
        return cards.map { card ->
            val fromSongs = bySongs[card.key]
            CarArtistGroup(
                key = card.key,
                name = card.artist.name,
                artworkUrl = card.artist.imageUrl?.takeIf(String::isNotBlank) ?: fromSongs?.artworkUrl,
                tracks = fromSongs?.tracks.orEmpty(),
            )
        }.sortedBy { it.name.lowercase() }
    }

    /**
     * The albums the car lists: the Collection's cards when the source has them
     * (the phone's Albums tab, so the two show the same albums), else built from
     * the songs. A card's tracks are its own, in disc and track order.
     */
    private suspend fun albumGroups(): List<CarAlbumGroup> {
        val cards = source.albums() ?: return carAlbumGroups(songs())
        return cards.mapNotNull { card ->
            val key = card.key ?: CollectionLibrary.albumIdentity(card.album.artist, card.album.title) ?: return@mapNotNull null
            CarAlbumGroup(
                key = key,
                title = card.album.title,
                artist = card.album.artist,
                artworkUrl = card.album.artworkUrl?.takeIf(String::isNotBlank)
                    ?: card.tracks?.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) },
                tracks = card.tracks.orEmpty().sortedWith(CollectionLibrary.byDiscAndTrack),
                addedAt = card.album.addedAt,
                year = card.album.year ?: card.tracks?.firstNotNullOfOrNull { it.year },
            )
        }.sortedWith(compareBy({ it.title.lowercase() }, { it.artist.lowercase() }))
    }

    private suspend fun albumTracks(key: String): List<Track> =
        albumGroups().firstOrNull { it.key == key }?.tracks.orEmpty()

    /** An album's queue, naming the album in "Playing from". */
    private suspend fun albumRequest(key: String, shuffle: Boolean?, fromTrackId: String? = null): CarPlayRequest? {
        val album = albumGroups().firstOrNull { it.key == key } ?: return null
        val start = fromTrackId?.let { id -> album.tracks.indexOfFirst { it.id == id } } ?: 0
        return groupRequest(
            album.tracks, shuffle, start,
            PlaybackContext(type = ALBUM_CONTEXT, name = album.title, id = album.title),
        )
    }

    /** An artist's queue, naming the artist in "Playing from". */
    private suspend fun artistRequest(key: String, shuffle: Boolean?, fromTrackId: String? = null): CarPlayRequest? {
        val artist = artistGroups().firstOrNull { it.key == key } ?: return null
        val start = fromTrackId?.let { id -> artist.tracks.indexOfFirst { it.id == id } } ?: 0
        return groupRequest(
            artist.tracks, shuffle, start,
            PlaybackContext(type = ARTIST_CONTEXT, name = artist.name, id = null),
        )
    }

    private suspend fun artistTracks(key: String): List<Track> =
        artistGroups().firstOrNull { it.key == key }?.tracks.orEmpty()

    /**
     * The album page: Go to the artist (when they have a page, with their photo),
     * Play, Shuffle, then the tracks in album order.
     */
    private suspend fun albumChildren(key: String): List<CarItem> {
        val album = albumGroups().firstOrNull { it.key == key } ?: return emptyList()
        val rows = trackChildren(CarIds.album(key), album.tracks, CAR_ALBUM_TRACKS_CAP)
        if (rows.isEmpty()) return rows
        val artistKey = CollectionLibrary.nameOf(album.artist)
        val goToArtist = artistKey.takeIf {
            it.isNotEmpty() && com.parachord.shared.metadata.hasArtistPage(album.artist, null)
        }?.let { artistLinkItem(it, album.artist) }
        return buildList {
            goToArtist?.let { add(it) }
            add(playRow(CarIds.albumPlay(key), "Play", countOf(album.tracks.size, "track")))
            add(rows.first())
            addAll(rows.drop(1))
        }
    }

    /**
     * The artist page: Play top 10 tracks (the catalog's, as the phone's artist
     * menu plays), then their albums in the library, newest first. With no top
     * tracks in time it lists their library tracks instead, after a Shuffle row.
     */
    private suspend fun artistChildren(key: String, nameAsWritten: String? = null): List<CarItem> {
        val group = artistGroups().firstOrNull { it.key == key }
        // An artist not in the library (Now Playing's link) still has their top tracks.
        val artist = group ?: nameAsWritten?.let { CarArtistGroup(key, it, null, emptyList()) } ?: return emptyList()
        val (top, discography) = kotlinx.coroutines.coroutineScope {
            val t = async { topTracks(artist.name) }
            val d = async { discography(artist.name) }
            t.await() to d.await()
        }
        val libraryAlbums = newestReleasesFirst(
            albumGroups().filter { CollectionLibrary.nameOf(it.artist) == key },
        )
        return buildList {
            if (top.isNotEmpty()) {
                add(playRow(CarIds.artistTop(nameAsWritten ?: key), "Play top 10 tracks", "Their most played, in order"))
            } else {
                trackChildren(CarIds.artist(key), artist.tracks, CAR_ARTIST_TRACKS_CAP).forEach { row ->
                    add(if (row.kind == CarItemKind.TRACK) row.copy(group = CarGroups.IN_YOUR_LIBRARY) else row)
                }
            }
            carArtistPageAlbums(discography, libraryAlbums).forEach { album ->
                add(album.copy(itemLayout = CarItemLayout.GRID))
            }
        }
    }

    /** The artist's discography, or none when there's no catalog or it didn't answer in time. */
    private suspend fun discography(name: String): List<com.parachord.shared.metadata.AlbumSearchResult> {
        val lookup = artistAlbums ?: return emptyList()
        return try {
            kotlinx.coroutines.withTimeoutOrNull(CAR_TOP_TRACKS_WAIT_MS) { lookup(name) }.orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The artist's top tracks, or none when there's no catalog or it didn't answer in time. */
    private suspend fun topTracks(name: String): List<Track> {
        val lookup = artistTopSongs ?: return emptyList()
        return try {
            kotlinx.coroutines.withTimeoutOrNull(CAR_TOP_TRACKS_WAIT_MS) { lookup(name) }?.tracks.orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The top 10 from [index] (0 for Play top 10 tracks), named as the phone's artist menu names it. */
    private suspend fun artistTopRequest(key: String, index: Int): CarPlayRequest? {
        // A page opened by *name* (`artist-named:`, Now Playing's link, search) is keyed
        // as written, while `artistGroups` is keyed by the collection's fold: look the
        // group up by the folded key, or its library songs would be missed.
        val folded = CollectionLibrary.nameOf(key)
        val group = artistGroups().firstOrNull { it.key == key || it.key == folded }
        val name = group?.name ?: key
        val queue = try {
            artistTopSongs?.invoke(name)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        // The row only appears when the page's own look answered, but this is a second
        // look: a cooldown (Last.fm's gate) can refuse it, and saying "Nothing to play"
        // would be false for an artist whose songs are right there in the library.
        // A row that says "Play top 10 tracks" plays the top songs, or at most ten of
        // theirs from the library — never the whole collection, which is what the
        // uncapped fallback used to hand a 25-track artist.
        return groupRequest(
            (queue?.tracks ?: (group?.tracks.orEmpty())).take(com.parachord.shared.playback.CatalogQueues.TOP_SONGS),
            false,
            index,
            queue?.context ?: com.parachord.shared.playback.CatalogQueues.artistContext(name),
        )
    }

    /**
     * An album's or artist's tracks in album order (disc, then track), preceded
     * by a Shuffle row when there are any. Each row's id is scoped to the folder,
     * so a tap plays this list from that row rather than the whole library.
     */
    private fun trackChildren(parentId: String, tracks: List<Track>, cap: Int): List<CarItem> {
        if (tracks.isEmpty()) return emptyList()
        val ordered = tracks.sortedWith(CollectionLibrary.byDiscAndTrack)
        val albumKey = CarIds.albumKeyOrNull(parentId)
        val artistKey = CarIds.artistKeyOrNull(parentId)
        val shuffleId = when {
            albumKey != null -> CarIds.albumShuffle(albumKey)
            artistKey != null -> CarIds.artistShuffle(artistKey)
            else -> null
        }
        val subtitle = countOf(ordered.size, "track")
        return buildList {
            if (shuffleId != null) add(shuffleRow(shuffleId, subtitle))
            ordered.take(cap).forEach { track ->
                val id = if (albumKey != null) CarIds.albumTrack(albumKey, track.id)
                else CarIds.artistTrack(artistKey.orEmpty(), track.id)
                add(songItem(track, id))
            }
        }
    }

    private suspend fun playlistChildren(playlistId: String): List<CarItem> {
        val playlist = source.playlist(playlistId)
        val rows = source.playlistTracks(playlistId).take(CAR_PLAYLIST_CAP)
        return buildList {
            if (rows.isNotEmpty()) {
                val subtitle = playlist?.name ?: "${rows.size} tracks"
                add(playRow(CarIds.playlistPlay(playlistId), "Play", subtitle))
                add(shuffleRow(CarIds.playlistShuffle(playlistId), subtitle))
            }
            rows.forEach { add(playlistTrackItem(it)) }
        }
    }

    /** Every row plays, not just the capped list shown. A start position no longer there plays from 0. */
    private suspend fun playlistRequest(playlistId: String, startPosition: Int?, shuffle: Boolean): CarPlayRequest? {
        val rows = source.playlistTracks(playlistId)
        if (rows.isEmpty()) return null
        val startIndex = startPosition?.let { p -> rows.indexOfFirst { it.position == p } }?.takeIf { it >= 0 }
            ?: if (shuffle) com.parachord.shared.playback.PLAY_ALL_START else 0
        val name = source.playlist(playlistId)?.name ?: "Playlist"
        return CarPlayRequest(
            rows.map { source.toTrack(it) }, startIndex, shuffle,
            PlaybackContext(type = "playlist", name = name, id = playlistId),
        )
    }

    private fun groupRequest(
        tracks: List<Track>,
        shuffle: Boolean?,
        startIndex: Int = 0,
        context: PlaybackContext? = null,
    ): CarPlayRequest? =
        if (tracks.isEmpty()) null
        else CarPlayRequest(
            tracks,
            // A Shuffle row picks no track: the queue starts it anywhere (PLAY_ALL_START).
            if (shuffle == true) com.parachord.shared.playback.PLAY_ALL_START
            else startIndex.takeIf { it in tracks.indices } ?: 0,
            shuffle, context,
        )

    // Loves only: local files the user never hearted aren't loved songs (#705).
    private fun lovedSongs(tracks: List<Track>): List<Track> =
        com.parachord.shared.repository.lovedTracks(tracks).take(CAR_LOVED_CAP)

    private fun shuffleRow(id: String, subtitle: String) =
        CarItem(
            id = id, title = "Shuffle", subtitle = subtitle, artworkUrl = null, album = null,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.ACTION,
        )

    private fun playRow(id: String, title: String, subtitle: String) =
        CarItem(
            id = id, title = title, subtitle = subtitle, artworkUrl = null, album = null,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.ACTION,
        )

    /** "Go to <artist>": opens the artist page. */
    private suspend fun artistLinkItem(key: String, name: String): CarItem? {
        // An artist not on the Artists tab (not followed, no files) still has a page.
        val row = artistGroups().firstOrNull { it.key == key }?.let { artistItem(it) }
            ?: CarItem(
                id = CarIds.artistNamed(name), title = name, subtitle = null, artworkUrl = null, album = null,
                isBrowsable = true, isPlayable = false, kind = CarItemKind.ARTIST,
            )
        // Titled by the artist: a car heads the page it opens with the row's title.
        return withArtistPhotos(listOf(row)).single().copy(title = name, subtitle = "Artist")
    }

    /**
     * [items]' artist rows with their photos, the first [CAR_ARTIST_PHOTOS] looked
     * up at once and waited for together at most [CAR_ARTIST_PHOTO_WAIT_MS]; the
     * rest (and any that didn't answer) keep their cover. The lookup's own cache
     * fills the rest in for the next browse.
     */
    internal suspend fun withArtistPhotos(items: List<CarItem>): List<CarItem> {
        val lookup = artistImage ?: return items
        val names = items.filter { it.kind == CarItemKind.ARTIST }.take(CAR_ARTIST_PHOTOS).map { it.title }.distinct()
        if (names.isEmpty()) return items
        // Each lookup answers its own value (no map written from concurrent coroutines);
        // what has answered when the wait ends is used, the rest are cancelled.
        val found: Map<String, String> = kotlinx.coroutines.coroutineScope {
            val lookups = names.map { name ->
                async {
                    val url = try {
                        lookup(name)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    url?.takeIf { it.isNotBlank() }?.let { name to it }
                }
            }
            kotlinx.coroutines.withTimeoutOrNull(CAR_ARTIST_PHOTO_WAIT_MS) { lookups.awaitAll() }
            val done = lookups.filter { it.isCompleted && !it.isCancelled }.mapNotNull { it.await() }.toMap()
            lookups.forEach { it.cancel() }
            done
        }
        return items.map { item ->
            if (item.kind != CarItemKind.ARTIST) item
            else found[item.title]?.let { item.copy(artworkUrl = it) } ?: item
        }
    }

    private fun homeFolder() =
        CarItem(
            CarIds.HOME, "Home", null, null, null, true, false, CarItemKind.FOLDER,
            layout = CarItemLayout.GRID,
        )

    private fun recommendationsFolder() =
        CarItem(
            CarIds.RECOMMENDATIONS, "Recommendations", null, null, null, true, false, CarItemKind.FOLDER,
            layout = CarItemLayout.GRID,
        )

    private fun collectionFolder() =
        CarItem(CarIds.COLLECTION, "Collection", null, null, null, true, false, CarItemKind.FOLDER)

    /** One For You tile carrying the service's cover: it plays, or opens its page when [opens] (Settings → Auto). */
    private fun forYouTile(entry: CarForYouEntry, id: String, art: String? = null, opens: Boolean = false): CarItem {
        val item = entry.item
        return CarItem(
            id = id,
            title = item.displayName,
            subtitle = carForYouSubtitle(item),
            artworkUrl = art ?: item.imageUrl,
            album = if (item.type == RecommendationType.ALBUM) item.name else null,
            isBrowsable = opens,
            isPlayable = !opens,
            kind = CarItemKind.RECOMMENDATION,
        )
    }

    private fun albumsFolder() =
        CarItem(
            CarIds.ALBUMS, "Albums", null, null, null, true, false, CarItemKind.FOLDER,
            layout = CarItemLayout.GRID,
        )

    private fun artistsFolder() =
        CarItem(
            CarIds.ARTISTS, "Artists", null, null, null, true, false, CarItemKind.FOLDER,
            layout = CarItemLayout.ICON_GRID,
        )

    private fun tracksFolder() =
        CarItem(CarIds.TRACKS, "Tracks", null, null, null, true, false, CarItemKind.FOLDER)

    private fun friendsFolder() =
        CarItem(CarIds.FRIENDS, "Friends", null, null, null, true, false, CarItemKind.FOLDER)

    /** The Collection's songs A-Z by title: what the Tracks folder lists, and what a tap plays. */
    private suspend fun tracksList(): List<Track> =
        songs().sortedBy { it.title.lowercase() }.take(CAR_TRACKS_CAP)

    private suspend fun tracksRequest(fromTrackId: String?, shuffle: Boolean?): CarPlayRequest? {
        val list = tracksList()
        val start = fromTrackId?.let { id -> list.indexOfFirst { it.id == id }.also { if (it < 0) return null } } ?: 0
        return groupRequest(list, shuffle, start, PlaybackContext(type = COLLECTION_CONTEXT, name = "Tracks"))
    }

    private fun playlistsFolder() =
        CarItem(CarIds.PLAYLISTS, "Playlists", null, null, null, true, false, CarItemKind.FOLDER)

    private fun lovedFolder() =
        CarItem(CarIds.LOVED, "Loved Songs", null, null, null, true, false, CarItemKind.FOLDER)

    /**
     * Play Collection Radio — desktop's name for it. It has no cover of its own:
     * it's an action, drawn as desktop's purple radio tile ([carPlaceholderArt]
     * gives [CarArt.RADIO]), so it reads as the button it is.
     */
    private fun collectionRadio() =
        CarItem(
            CarIds.COLLECTION_RADIO,
            com.parachord.shared.home.HomeCopy.PLAY_COLLECTION_RADIO,
            "Shuffle everything in your library",
            null, null,
            false, true, CarItemKind.ACTION,
        )

    /** An album card: opens its page, or, for a saved album with no tracks here, plays the catalog's. */
    private fun albumItem(a: CarAlbumGroup) =
        if (a.tracks.isEmpty() && home != null) CarItem(
            id = CarIds.homeAlbum(a.title, a.artist), title = a.title, subtitle = a.artist,
            artworkUrl = a.artworkUrl, album = a.title,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.ALBUM,
        ) else CarItem(
            id = CarIds.album(a.key), title = a.title, subtitle = a.artist,
            artworkUrl = a.artworkUrl, album = a.title,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.ALBUM,
        )

    private fun artistItem(a: CarArtistGroup) =
        CarItem(
            id = CarIds.artist(a.key), title = a.name, subtitle = null,
            artworkUrl = a.artworkUrl, album = null,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.ARTIST,
        )

    private fun playlistItem(p: Playlist) =
        CarItem(
            id = CarIds.playlist(p.id), title = p.name, subtitle = carPlaylistSubtitle(p, nowMs()),
            artworkUrl = p.artworkUrl, album = null,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.PLAYLIST,
        )

    /** Home's playlist card: played by a tap, as Home's other cards are. */
    private fun homePlaylistItem(p: Playlist) =
        playlistItem(p).copy(id = CarIds.homePlaylist(p.id), isBrowsable = false, isPlayable = true)

    private fun songItem(t: Track, id: String) =
        CarItem(
            id = id, title = t.title, subtitle = t.artist,
            artworkUrl = t.artworkUrl, album = t.album,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.TRACK,
        )

    private fun playlistTrackItem(t: PlaylistTrack) =
        CarItem(
            id = CarIds.playlistTrack(t.playlistId, t.position), title = t.trackTitle, subtitle = t.trackArtist,
            artworkUrl = t.trackArtworkUrl, album = t.trackAlbum,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.TRACK,
        )

    private fun lovedItem(t: Track) =
        CarItem(
            id = CarIds.lovedTrack(t.id), title = t.title, subtitle = t.artist,
            artworkUrl = t.artworkUrl, album = t.album,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.TRACK,
        )
}

/**
 * A playlist row's line in the car: the Δ badge for a recent change that added
 * tracks, then "Refreshed 2h ago" — Home's playlist card, as one line.
 */
fun carPlaylistSubtitle(p: Playlist, nowMs: Long): String? {
    // A playlist whose tracks never changed says who made it.
    val refreshed = com.parachord.shared.home.playlistSubtitle(p, nowMs).refreshed ?: return p.ownerName
    val badge = com.parachord.shared.home.changeBadge(p, nowMs)
    return if (badge != null) "$badge · $refreshed" else refreshed
}

/** The section a For You recommendation sits under, by what it is. */
fun carForYouGroup(type: RecommendationType): String = when (type) {
    RecommendationType.ALBUM -> com.parachord.shared.home.HomeCopy.ALBUMS_TITLE
    RecommendationType.ARTIST -> "Artists you might like"
    RecommendationType.PLAYLIST -> "Playlists for you"
    RecommendationType.SONG -> "Tracks for you"
}

/**
 * The art a car draws for an item that has no cover of its own, so nothing is
 * a blank square, and so a Play or Shuffle row reads as a button. Android draws
 * desktop's icon on a square (`ic_car_art_*`, served through
 * `MediaArtworkProvider`); CarPlay uses the matching symbol.
 */
enum class CarArt { MUSIC, ARTIST, PLAYLIST, PLAY, SHUFFLE, RADIO, LOVED }

/**
 * [CarArt] for [item]: a Shuffle row (and Collection Radio) shuffles, any other
 * action plays, a person (an artist, an on-air friend) is the avatar. Null for a folder.
 */
fun carPlaceholderArt(item: CarItem): CarArt? = if (item.id == CarIds.LOVED) CarArt.LOVED
else if (CarIds.listenAlongFriendIdOrNull(item.id) != null || CarIds.friendIdOrNull(item.id) != null) CarArt.ARTIST else when (item.kind) {
    // A See all tile opens more of the category it sits in: give it the category's
    // icon rather than the empty square a plain folder has in a cover grid.
    CarItemKind.FOLDER -> if (CarIds.seeAllKeyOrNull(item.id) != null) CarArt.MUSIC else null
    CarItemKind.ACTION ->
        when {
            item.id == CarIds.COLLECTION_RADIO -> CarArt.RADIO
            item.id.contains("-shuffle:") || item.id == CarIds.TRACKS_SHUFFLE -> CarArt.SHUFFLE
            else -> CarArt.PLAY
        }
    CarItemKind.ARTIST -> CarArt.ARTIST
    CarItemKind.PLAYLIST -> CarArt.PLAYLIST
    CarItemKind.ALBUM, CarItemKind.TRACK, CarItemKind.RECOMMENDATION -> CarArt.MUSIC
}

/**
 * Where Now Playing's artist line links in the car (Android Auto's subtitle
 * link, CarPlay's album/artist button): the playing track's artist page, by the
 * name as written. Null for a credit with no page ("Various Artists", blank).
 */
fun carArtistLink(artist: String?): String? {
    val name = artist?.trim().orEmpty()
    if (!com.parachord.shared.metadata.hasArtistPage(name, null)) return null
    return CarIds.artistNamed(name)
}

/** How many of each kind a car search lists after its tracks. */
const val CAR_SEARCH_ALBUMS = 6
const val CAR_SEARCH_ARTISTS = 6

/**
 * A car search's albums and artists, after its tracks: an album plays (the
 * catalog's tracks, as a Fresh Drops card does, [CarIds.homeAlbum]), an artist
 * opens their car page ([CarIds.artistNamed]), each under its section. A credit
 * with no artist page ("Various Artists") is left out.
 */
fun carSearchExtras(
    albums: List<com.parachord.shared.metadata.AlbumSearchResult>,
    artists: List<com.parachord.shared.metadata.ArtistInfo>,
): List<CarItem> = buildList {
    albums.take(CAR_SEARCH_ALBUMS).forEach { a ->
        add(
            CarItem(
                id = CarIds.homeAlbum(a.title, a.artist), title = a.title, subtitle = a.artist,
                artworkUrl = a.artworkUrl, album = a.title,
                isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION,
                group = CarGroups.ALBUMS,
            ),
        )
    }
    artists.filter { com.parachord.shared.metadata.hasArtistPage(it.name, null) }.take(CAR_SEARCH_ARTISTS).forEach { a ->
        add(
            CarItem(
                id = CarIds.artistNamed(a.name), title = a.name, subtitle = null,
                artworkUrl = a.imageUrl, album = null,
                isBrowsable = true, isPlayable = false, kind = CarItemKind.ARTIST,
                group = CarGroups.ARTISTS,
            ),
        )
    }
}

/** Most albums an artist page lists. */
const val CAR_ARTIST_ALBUMS_CAP = 40

/**
 * The section a release sits under on an artist page, by its type
 * (MusicBrainz's or the service's, `releaseType`): EPs, Singles, else Albums
 * (a compilation, a type nobody gave, an album of theirs only the library has).
 */
fun carReleaseGroup(releaseType: String?): String = when (releaseType?.trim()?.lowercase()) {
    "ep" -> CarGroups.EPS
    "single" -> CarGroups.SINGLES
    else -> CarGroups.ALBUMS
}

/**
 * An artist page's releases, in three sections: Albums, then EPs, then Singles
 * ([carReleaseGroup]), each newest first (no year last). One card per release
 * ([CollectionLibrary.albumKey], so "X" and "X - EP" are one); an album of
 * theirs in the library the discography didn't list goes under Albums. A
 * release in the library opens its page; any other plays (the catalog's
 * tracks, [CarIds.homeAlbum]). The subtitle is the year.
 */
internal fun carArtistPageAlbums(
    discography: List<com.parachord.shared.metadata.AlbumSearchResult>,
    library: List<CarAlbumGroup>,
): List<CarItem> {
    val libraryByTitle = library.associateBy { CollectionLibrary.albumKey(it.title) }
    val seen = HashSet<String>()
    val dated = ArrayList<Pair<Int?, CarItem>>()
    for (a in discography) {
        val k = CollectionLibrary.albumKey(a.title)
        if (k.isEmpty() || !seen.add(k)) continue
        val owned = libraryByTitle[k]
        val group = carReleaseGroup(a.releaseType)
        val year = a.year ?: owned?.year
        dated += year to if (owned != null) {
            CarItem(
                id = CarIds.album(owned.key), title = owned.title, subtitle = year?.toString() ?: owned.artist,
                artworkUrl = owned.artworkUrl ?: a.artworkUrl, album = owned.title,
                isBrowsable = true, isPlayable = false, kind = CarItemKind.ALBUM, group = group,
            )
        } else {
            CarItem(
                id = CarIds.homeAlbum(a.title, a.artist), title = a.title, subtitle = year?.toString() ?: a.artist,
                artworkUrl = a.artworkUrl, album = a.title,
                isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION, group = group,
            )
        }
    }
    for (g in library) {
        if (!seen.add(CollectionLibrary.albumKey(g.title))) continue
        dated += g.year to CarItem(
            id = CarIds.album(g.key), title = g.title, subtitle = g.year?.toString() ?: g.artist,
            artworkUrl = g.artworkUrl, album = g.title,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.ALBUM, group = CarGroups.ALBUMS,
        )
    }
    val sectionOrder = listOf(CarGroups.ALBUMS, CarGroups.EPS, CarGroups.SINGLES)
    return dated.sortedWith(
        compareBy<Pair<Int?, CarItem>> { sectionOrder.indexOf(it.second.group) }
            .thenBy { it.first == null }
            .thenByDescending { it.first ?: 0 },
    ).map { it.second }.take(CAR_ARTIST_ALBUMS_CAP)
}

/** Whether [f] counts as on air in the car: playing now, not hiding it, with a track to show. */
fun carIsOnAir(f: com.parachord.shared.model.Friend): Boolean =
    f.isOnAir && !f.hidesListening && !f.cachedTrackName.isNullOrBlank()

/** "track · artist" for a friend's cached now-playing, or null with none. */
fun carFriendSubtitle(f: com.parachord.shared.model.Friend): String? =
    listOfNotNull(f.cachedTrackName, f.cachedTrackArtist).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { null }

/**
 * A friend's line on Collection › Friends: their service ("Last.fm", "ListenBrainz"),
 * then, while they're on air, what they're playing ("Last.fm · Fruits Of My Labor · Lucinda Williams").
 * [withUsername] (two rows share a display name) puts their username after the service:
 * "Last.fm · adamreyer", or "Last.fm · adamreyer · <track> · <artist>" on air.
 * For You's On air now row keeps [carFriendSubtitle] (the track alone).
 */
fun carFriendListSubtitle(f: com.parachord.shared.model.Friend, withUsername: Boolean = false): String {
    val service = com.parachord.shared.playback.resolverDisplayName(f.service)
    val username = f.username.takeIf { withUsername && it.isNotBlank() }
    val playing = if (carIsOnAir(f)) carFriendSubtitle(f) else null
    return listOfNotNull(service, username, playing).joinToString(" · ")
}

/** Most on-air friends For You lists. */
const val CAR_ON_AIR_CAP = 10

/**
 * The friends For You lists as on air: on air now ([com.parachord.shared.model.Friend.isOnAir]),
 * not hiding their listening, with a track to show; most recent first.
 */
fun carOnAirFriends(
    friends: List<com.parachord.shared.model.Friend>,
    cap: Int = CAR_ON_AIR_CAP,
): List<com.parachord.shared.model.Friend> =
    friends.filter { carIsOnAir(it) }
        .sortedByDescending { it.cachedTrackTimestamp }
        .take(cap)

private val CAA_SMALL_FRONT = Regex("""(coverartarchive\.org/(?:release|release-group)/[0-9a-fA-F-]+/front)-(?:250|500)(\.jpg)?$""")

/**
 * A cover at the size a car shows it: a Cover Art Archive front cover asked for
 * at 250 px (how the metadata stores them) is asked for at 500 px, so a car
 * screen's tile isn't upscaled from a thumbnail. Any other URL is as given.
 */
fun carCoverUrl(url: String): String =
    CAA_SMALL_FRONT.find(url)?.let { url.replaceRange(it.range, "${it.groupValues[1]}-500") } ?: url

/**
 * A For You tile's line: a playlist's service ("Apple Music", "ListenBrainz"),
 * else the artist, else the provider's reason.
 */
fun carForYouSubtitle(item: RecommendationItem): String? {
    if (item.type == RecommendationType.PLAYLIST) {
        val service = item.resolverName?.takeIf { it.isNotBlank() }
            ?: (item.resolverId ?: item.sourceIds.firstOrNull())?.takeIf { it.isNotBlank() }
                ?.let { com.parachord.shared.playback.resolverDisplayName(it) }
        if (service != null) return service
    }
    return item.artist?.takeIf { it.isNotBlank() } ?: item.reason
}

/** A root tab's icon in a car that draws the root as tabs (Android Auto, Media Center). */
enum class CarTabIcon { HOME, RECOMMENDATIONS, COLLECTION, PLAYLISTS }

/**
 * The icon for a root tab, by desktop's icons: Home the house, Recommendations
 * the radar, Collection the library, Playlists the playlist icon. Null for any
 * other item.
 */
fun carTabIcon(id: String): CarTabIcon? = when (id) {
    CarIds.HOME -> CarTabIcon.HOME
    CarIds.RECOMMENDATIONS -> CarTabIcon.RECOMMENDATIONS
    CarIds.COLLECTION -> CarTabIcon.COLLECTION
    CarIds.PLAYLISTS -> CarTabIcon.PLAYLISTS
    else -> null
}

/** The shared desktop icon a tab draws. */
fun carTabAppIcon(tab: CarTabIcon): com.parachord.shared.ui.icons.AppIcon = when (tab) {
    CarTabIcon.HOME -> com.parachord.shared.ui.icons.AppIcon.Home
    CarTabIcon.RECOMMENDATIONS -> com.parachord.shared.ui.icons.AppIcon.Radar
    CarTabIcon.COLLECTION -> com.parachord.shared.ui.icons.AppIcon.Library
    CarTabIcon.PLAYLISTS -> com.parachord.shared.ui.icons.AppIcon.ListMusic
}

/** How long car browse tree refresh signals coalesce bursts before notifying the host. */
const val CAR_REFRESH_DEBOUNCE_MS = 2_000L

internal fun <T> kotlinx.coroutines.flow.Flow<List<T>>.dropInitialEmpty(): kotlinx.coroutines.flow.Flow<Unit> =
    kotlinx.coroutines.flow.flow {
        var index = 0
        collect { list ->
            if (!(index == 0 && list.isEmpty())) emit(Unit)
            index++
        }
    }

@OptIn(kotlinx.coroutines.FlowPreview::class)
internal fun <T> kotlinx.coroutines.flow.Flow<T>.debounceCarSignals(
    debounceMs: Long = CAR_REFRESH_DEBOUNCE_MS,
): kotlinx.coroutines.flow.Flow<T> =
    if (debounceMs > 0L) debounce(debounceMs) else this
