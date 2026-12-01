package com.parachord.shared.car

import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.format.countOf
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import kotlinx.coroutines.flow.first

/** Max loved songs shown in a car's "Loved Songs" folder. */
const val CAR_LOVED_CAP = 100

/** Max tracks listed when one playlist is opened in a car. The playlists list itself is uncapped. */
const val CAR_PLAYLIST_CAP = 500

/** Max songs in the car's "Songs" folder. */
const val CAR_SONGS_CAP = 500

/** Max albums in the car's "Albums" folder. */
const val CAR_ALBUMS_CAP = 200

/** Max artists in the car's "Artists" folder. */
const val CAR_ARTISTS_CAP = 200

/** Max tracks listed when one album is opened in a car. */
const val CAR_ALBUM_TRACKS_CAP = 200

/** Max tracks listed when one artist is opened in a car. */
const val CAR_ARTIST_TRACKS_CAP = 200

/**
 * Ids of the car browse tree. Shared by the AAOS Media Center, Android Auto and
 * CarPlay: one tree, drawn by the car's own media UI.
 */
object CarIds {
    const val ROOT = "parachord_root"
    const val SONGS = "browse:songs"
    const val ALBUMS = "browse:albums"
    const val ARTISTS = "browse:artists"
    const val PLAYLISTS = "browse:playlists"
    const val LOVED = "browse:loved"
    const val COLLECTION_RADIO = "action:collection-radio"

    private const val SONG_PREFIX = "song:"
    private const val ALBUM_PREFIX = "album:"
    private const val ALBUM_SHUFFLE_PREFIX = "album-shuffle:"
    private const val ALBUM_TRACK_PREFIX = "album-track:"
    private const val ARTIST_PREFIX = "artist:"
    private const val ARTIST_SHUFFLE_PREFIX = "artist-shuffle:"
    private const val ARTIST_TRACK_PREFIX = "artist-track:"
    private const val PLAYLIST_PREFIX = "playlist:"
    private const val PLAYLIST_SHUFFLE_PREFIX = "playlist-shuffle:"
    private const val PLAYLIST_TRACK_PREFIX = "playlist-track:"
    private const val LOVED_TRACK_PREFIX = "loved-track:"

    fun song(id: String) = "$SONG_PREFIX$id"

    /** [key] is [CollectionLibrary.trackAlbumKey], so a car album is the phone's album card. */
    fun album(key: String) = "$ALBUM_PREFIX$key"
    fun albumShuffle(key: String) = "$ALBUM_SHUFFLE_PREFIX$key"

    /**
     * A row inside an album's track list. Index first (like [playlistTrack]) so a
     * key containing ':' still parses, and scoped to the album so a tap plays
     * that album from that row, not the whole library.
     */
    fun albumTrack(key: String, index: Int) = "$ALBUM_TRACK_PREFIX$index:$key"

    /** [key] is the artist's folded name ([CollectionLibrary.nameOf]). */
    fun artist(key: String) = "$ARTIST_PREFIX$key"
    fun artistShuffle(key: String) = "$ARTIST_SHUFFLE_PREFIX$key"

    /** A row inside an artist's track list; see [albumTrack]. */
    fun artistTrack(key: String, index: Int) = "$ARTIST_TRACK_PREFIX$index:$key"

    fun playlist(id: String) = "$PLAYLIST_PREFIX$id"
    fun playlistShuffle(id: String) = "$PLAYLIST_SHUFFLE_PREFIX$id"

    /** Position first, so a playlist id containing ':' still parses. */
    fun playlistTrack(playlistId: String, position: Int) = "$PLAYLIST_TRACK_PREFIX$position:$playlistId"
    fun lovedTrack(id: String) = "$LOVED_TRACK_PREFIX$id"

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
     * hundreds of rows (a playlist's, album's or artist's tracks, and all
     * songs). The small folders are returned whole.
     */
    fun isPaged(id: String): Boolean =
        id == SONGS ||
            albumKeyOrNull(id) != null ||
            artistKeyOrNull(id) != null ||
            playlistIdOrNull(id) != null

    internal fun albumKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ALBUM_PREFIX) }?.removePrefix(ALBUM_PREFIX)
    internal fun albumShuffleKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ALBUM_SHUFFLE_PREFIX) }?.removePrefix(ALBUM_SHUFFLE_PREFIX)

    /** (key, index) from [albumTrack], or null for any other id. */
    fun parseAlbumTrack(id: String): Pair<String, Int>? = parseIndexed(id, ALBUM_TRACK_PREFIX)

    /** (key, index) from [artistTrack], or null for any other id. */
    fun parseArtistTrack(id: String): Pair<String, Int>? = parseIndexed(id, ARTIST_TRACK_PREFIX)

    private fun parseIndexed(id: String, prefix: String): Pair<String, Int>? {
        if (!id.startsWith(prefix)) return null
        val rest = id.removePrefix(prefix)
        val index = rest.substringBefore(':').toIntOrNull() ?: return null
        val key = rest.substringAfter(':', missingDelimiterValue = "").ifEmpty { return null }
        return key to index
    }

    internal fun artistKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_PREFIX) }?.removePrefix(ARTIST_PREFIX)
    internal fun artistShuffleKeyOrNull(id: String) =
        id.takeIf { it.startsWith(ARTIST_SHUFFLE_PREFIX) }?.removePrefix(ARTIST_SHUFFLE_PREFIX)
    internal fun songIdOrNull(id: String) = id.takeIf { it.startsWith(SONG_PREFIX) }?.removePrefix(SONG_PREFIX)
    internal fun playlistIdOrNull(id: String) = id.takeIf { it.startsWith(PLAYLIST_PREFIX) }?.removePrefix(PLAYLIST_PREFIX)
    internal fun playlistShuffleIdOrNull(id: String) =
        id.takeIf { it.startsWith(PLAYLIST_SHUFFLE_PREFIX) }?.removePrefix(PLAYLIST_SHUFFLE_PREFIX)
    internal fun lovedTrackIdOrNull(id: String) = id.takeIf { it.startsWith(LOVED_TRACK_PREFIX) }?.removePrefix(LOVED_TRACK_PREFIX)
}

enum class CarItemKind {
    /** A folder with no art of its own (the root, Songs, Playlists, Loved Songs). */
    FOLDER,
    /** An album card: browsable, with the album's own cover. */
    ALBUM,
    /** An artist card: browsable, with the artist's first cover as its art. */
    ARTIST,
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
)

/** What tapping an item plays. [shuffle] null keeps the current shuffle setting. */
data class CarPlayRequest(val tracks: List<Track>, val startIndex: Int, val shuffle: Boolean?)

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
     * its rows by disc and track). The car's Songs, Albums and Artists folders
     * are built from it.
     */
    suspend fun songs(): List<Track>

    /**
     * What Collection Radio plays: the merged Collection (#713,
     * [com.parachord.shared.library.CollectionRepository.songs]), one track per
     * song, local files included.
     */
    suspend fun collectionRadioTracks(): List<Track>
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

/** The browse tree and tap rules for car screens, over a [CarLibrarySource]. */
class CarBrowse(private val source: CarLibrarySource) {

    suspend fun children(parentId: String): List<CarItem> {
        CarIds.playlistIdOrNull(parentId)?.let { return playlistChildren(it) }
        CarIds.albumKeyOrNull(parentId)?.let { return trackChildren(parentId, albumTracks(it), CAR_ALBUM_TRACKS_CAP) }
        CarIds.artistKeyOrNull(parentId)?.let { return trackChildren(parentId, artistTracks(it), CAR_ARTIST_TRACKS_CAP) }
        return when (parentId) {
            CarIds.ROOT -> listOf(
                songsFolder(), albumsFolder(), artistsFolder(), playlistsFolder(), lovedFolder(), collectionRadio(),
            )
            CarIds.SONGS -> songs().take(CAR_SONGS_CAP).map { songItem(it) }
            CarIds.ALBUMS -> carAlbumGroups(songs()).take(CAR_ALBUMS_CAP).map { albumItem(it) }
            CarIds.ARTISTS -> carArtistGroups(songs()).take(CAR_ARTISTS_CAP).map { artistItem(it) }
            CarIds.PLAYLISTS -> source.playlists()
                .sortedByDescending { it.updatedAt }
                .map { playlistItem(it) }
            CarIds.LOVED -> lovedSongs(source.collectionTracks()).map { lovedItem(it) }
            else -> emptyList()
        }
    }

    suspend fun item(id: String): CarItem? {
        when (id) {
            CarIds.ROOT -> return CarItem(CarIds.ROOT, "Parachord", null, null, null, true, false, CarItemKind.FOLDER)
            CarIds.SONGS -> return songsFolder()
            CarIds.ALBUMS -> return albumsFolder()
            CarIds.ARTISTS -> return artistsFolder()
            CarIds.PLAYLISTS -> return playlistsFolder()
            CarIds.LOVED -> return lovedFolder()
            CarIds.COLLECTION_RADIO -> return collectionRadio()
        }
        CarIds.songIdOrNull(id)?.let { trackId ->
            return songs().firstOrNull { it.id == trackId }?.let { songItem(it) }
        }
        CarIds.albumKeyOrNull(id)?.let { key ->
            return carAlbumGroups(songs()).firstOrNull { it.key == key }?.let { albumItem(it) }
        }
        CarIds.artistKeyOrNull(id)?.let { key ->
            return carArtistGroups(songs()).firstOrNull { it.key == key }?.let { artistItem(it) }
        }
        CarIds.lovedTrackIdOrNull(id)?.let { trackId ->
            return source.collectionTracks().firstOrNull { it.id == trackId }?.let { lovedItem(it) }
        }
        CarIds.playlistIdOrNull(id)?.let { playlistId ->
            return source.playlist(playlistId)?.let { playlistItem(it) }
        }
        return null
    }

    suspend fun playRequest(id: String): CarPlayRequest? {
        if (id == CarIds.COLLECTION_RADIO) {
            val all = source.collectionRadioTracks()
            return if (all.isEmpty()) null else CarPlayRequest(all, 0, true)
        }
        CarIds.songIdOrNull(id)?.let { trackId ->
            // The same capped, ordered list the folder shows.
            val songs = songs()
            val idx = songs.take(CAR_SONGS_CAP).indexOfFirst { it.id == trackId }
            val tracks = songs.take(CAR_SONGS_CAP)
            return if (idx < 0 || tracks.isEmpty()) null else CarPlayRequest(tracks, idx, null)
        }
        CarIds.albumKeyOrNull(id)?.let { key -> return groupRequest(albumTracks(key), null) }
        CarIds.albumShuffleKeyOrNull(id)?.let { key -> return groupRequest(albumTracks(key), true) }
        CarIds.parseAlbumTrack(id)?.let { (key, index) -> return groupRequest(albumTracks(key), null, index) }
        CarIds.artistKeyOrNull(id)?.let { key -> return groupRequest(artistTracks(key), null) }
        CarIds.artistShuffleKeyOrNull(id)?.let { key -> return groupRequest(artistTracks(key), true) }
        CarIds.parseArtistTrack(id)?.let { (key, index) -> return groupRequest(artistTracks(key), null, index) }
        CarIds.lovedTrackIdOrNull(id)?.let { trackId ->
            // The same capped, ordered list the folder shows.
            val loved = lovedSongs(source.collectionTracks())
            val idx = loved.indexOfFirst { it.id == trackId }
            return if (idx < 0) null else CarPlayRequest(loved, idx, null)
        }
        CarIds.playlistIdOrNull(id)?.let { return playlistRequest(it, null, false) }
        CarIds.playlistShuffleIdOrNull(id)?.let { return playlistRequest(it, null, true) }
        CarIds.parsePlaylistTrack(id)?.let { (playlistId, position) ->
            return playlistRequest(playlistId, position, false)
        }
        return null
    }

    fun isBrowseTreeId(id: String): Boolean =
        id == CarIds.COLLECTION_RADIO ||
            CarIds.songIdOrNull(id) != null ||
            CarIds.albumKeyOrNull(id) != null ||
            CarIds.albumShuffleKeyOrNull(id) != null ||
            CarIds.parseAlbumTrack(id) != null ||
            CarIds.artistKeyOrNull(id) != null ||
            CarIds.artistShuffleKeyOrNull(id) != null ||
            CarIds.parseArtistTrack(id) != null ||
            CarIds.playlistIdOrNull(id) != null ||
            CarIds.playlistShuffleIdOrNull(id) != null ||
            CarIds.parsePlaylistTrack(id) != null ||
            CarIds.lovedTrackIdOrNull(id) != null

    private suspend fun songs(): List<Track> = source.songs()

    private suspend fun albumTracks(key: String): List<Track> =
        carAlbumGroups(songs()).firstOrNull { it.key == key }?.tracks.orEmpty()

    private suspend fun artistTracks(key: String): List<Track> =
        carArtistGroups(songs()).firstOrNull { it.key == key }?.tracks.orEmpty()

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
            ordered.take(cap).forEachIndexed { index, track ->
                val id = when {
                    albumKey != null -> CarIds.albumTrack(albumKey, index)
                    artistKey != null -> CarIds.artistTrack(artistKey, index)
                    else -> CarIds.song(track.id)
                }
                add(songItem(track, id = id))
            }
        }
    }

    private suspend fun playlistChildren(playlistId: String): List<CarItem> {
        val playlist = source.playlist(playlistId)
        val rows = source.playlistTracks(playlistId).take(CAR_PLAYLIST_CAP)
        return buildList {
            if (rows.isNotEmpty()) {
                add(shuffleRow(CarIds.playlistShuffle(playlistId), playlist?.name ?: "${rows.size} tracks"))
            }
            rows.forEach { add(playlistTrackItem(it)) }
        }
    }

    /** Every row plays, not just the capped list shown. A start position no longer there plays from 0. */
    private suspend fun playlistRequest(playlistId: String, startPosition: Int?, shuffle: Boolean): CarPlayRequest? {
        val rows = source.playlistTracks(playlistId)
        if (rows.isEmpty()) return null
        val startIndex = startPosition?.let { p -> rows.indexOfFirst { it.position == p } }?.takeIf { it >= 0 } ?: 0
        return CarPlayRequest(rows.map { source.toTrack(it) }, startIndex, shuffle)
    }

    private fun groupRequest(tracks: List<Track>, shuffle: Boolean?, startIndex: Int = 0): CarPlayRequest? =
        if (tracks.isEmpty() || startIndex !in tracks.indices) null else CarPlayRequest(tracks, startIndex, shuffle)

    // Loves only: local files the user never hearted aren't loved songs (#705).
    private fun lovedSongs(tracks: List<Track>): List<Track> =
        com.parachord.shared.repository.lovedTracks(tracks).take(CAR_LOVED_CAP)

    private fun shuffleRow(id: String, subtitle: String) =
        CarItem(
            id = id, title = "Shuffle", subtitle = subtitle, artworkUrl = null, album = null,
            isBrowsable = false, isPlayable = true, kind = CarItemKind.ACTION,
        )

    private fun songsFolder() =
        CarItem(CarIds.SONGS, "Songs", null, null, null, true, false, CarItemKind.FOLDER)

    private fun albumsFolder() =
        CarItem(CarIds.ALBUMS, "Albums", null, null, null, true, false, CarItemKind.FOLDER)

    private fun artistsFolder() =
        CarItem(CarIds.ARTISTS, "Artists", null, null, null, true, false, CarItemKind.FOLDER)

    private fun playlistsFolder() =
        CarItem(CarIds.PLAYLISTS, "Playlists", null, null, null, true, false, CarItemKind.FOLDER)

    private fun lovedFolder() =
        CarItem(CarIds.LOVED, "Loved Songs", null, null, null, true, false, CarItemKind.FOLDER)

    private fun collectionRadio() =
        CarItem(
            CarIds.COLLECTION_RADIO, "Collection Radio", "Shuffle all loved tracks", null, null,
            false, true, CarItemKind.ACTION,
        )

    private fun albumItem(a: CarAlbumGroup) =
        CarItem(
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
            id = CarIds.playlist(p.id), title = p.name, subtitle = p.ownerName ?: "Parachord",
            artworkUrl = p.artworkUrl, album = null,
            isBrowsable = true, isPlayable = false, kind = CarItemKind.PLAYLIST,
        )

    private fun songItem(t: Track, id: String = CarIds.song(t.id)) =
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
