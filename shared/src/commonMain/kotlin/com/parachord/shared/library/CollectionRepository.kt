package com.parachord.shared.library

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.repository.isScannedLocalFile
import com.parachord.shared.store.KvStore
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.parachord.shared.metadata.hasArtistPage
import com.parachord.shared.search.LibraryTrackSearch

/**
 * The Collection both apps draw (#713): the saved songs, albums and artists
 * with the local library merged in by [CollectionLibrary], rebuilt off the main
 * thread on every change (debounced [DEBOUNCE_MS]). **Showing is not saving:**
 * nothing here writes a merged row, and every list item is either a stored
 * record or one built in memory. Heart, save and remove act on the stored
 * records (a merged song is the saved record; a merged album card names every
 * saved copy in [CollectionAlbum.savedIds]).
 *
 * Inputs: [tracks] is every `tracks` row. The library feed is the scanned-file
 * rows themselves ([isScannedLocalFile], whatever their `inCollection`, so a
 * hearted file is one row, not two); the saved songs are the `inCollection`
 * rows. [albums] is the `albums` table without scanner rows (`local-album-`,
 * which [LocalAlbumRowsMigration] deletes), [artists] the `artists` table, and
 * the hidden local albums are [HiddenLocalAlbums] in [kv].
 */
@OptIn(FlowPreview::class)
class CollectionRepository(
    tracks: Flow<List<Track>>,
    albums: Flow<List<Album>>,
    artists: Flow<List<Artist>>,
    private val kv: KvStore,
    private val deleteSavedAlbum: suspend (Album) -> Unit,
    scope: CoroutineScope,
    libraryFeeds: Flow<List<LibraryFeed>> = flowOf(emptyList()),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** The production wiring: a removed album's saved copies go through [LibraryRepository.deleteAlbumWithSync]. */
    constructor(
        tracks: Flow<List<Track>>,
        albums: Flow<List<Album>>,
        artists: Flow<List<Artist>>,
        kv: KvStore,
        libraryRepository: LibraryRepository,
        scope: CoroutineScope,
        libraryFeeds: Flow<List<LibraryFeed>> = flowOf(emptyList()),
    ) : this(tracks, albums, artists, kv, { libraryRepository.deleteAlbumWithSync(it) }, scope, libraryFeeds = libraryFeeds)

    /** One rebuild's output. [localAlbums] are every local album, hidden ones too. */
    internal class Snapshot(
        val songs: List<Track>,
        val albums: List<CollectionAlbum>,
        val artists: List<CollectionArtist>,
        val savedAlbums: List<Album>,
        val localAlbums: List<CollectionAlbum>,
    ) {
        val localKeys: Set<String> = localAlbums.mapNotNullTo(HashSet()) { it.key }
        val localByKey: Map<String, CollectionAlbum> = localAlbums.filter { it.key != null }.associateBy { it.key!! }
    }

    // The stored rows, read at a call that mustn't wait for a rebuild ([removeAlbumNamed]).
    private val trackRows: Flow<List<Track>> = tracks
    private val albumRows: Flow<List<Album>> = albums

    private val snapshot = MutableStateFlow<Snapshot?>(null)

    private val _songs = MutableStateFlow<List<Track>>(emptyList())
    private val _albums = MutableStateFlow<List<CollectionAlbum>>(emptyList())
    private val _artists = MutableStateFlow<List<CollectionArtist>>(emptyList())

    /** The Songs tab's rows before filter and sort: one per song. */
    val songs: StateFlow<List<Track>> = _songs.asStateFlow()

    /** The Albums tab's cards: one per album, hidden local albums left out. */
    val albums: StateFlow<List<CollectionAlbum>> = _albums.asStateFlow()

    /** The Artists tab: the saved artists, then the local-only ones (unfollowed). */
    val artists: StateFlow<List<CollectionArtist>> = _artists.asStateFlow()

    init {
        scope.launch(dispatcher) {
            combine(tracks, albums, artists, HiddenLocalAlbums.observe(kv), libraryFeeds) { t, al, ar, hidden, feeds ->
                Inputs(t, al, ar, hidden, feeds)
            }
                .debounce(DEBOUNCE_MS)
                .collect { inputs ->
                    // A rebuild that throws is logged and leaves the last good
                    // lists; the next change rebuilds again. Without the catch the
                    // collector ended for the process and awaitSongs never returned.
                    val snap = try {
                        rebuild(inputs.tracks, inputs.albums, inputs.artists, inputs.hidden, inputs.feeds)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Collection rebuild failed: ${e.message}", e)
                        return@collect
                    }
                    _songs.value = snap.songs
                    _albums.value = snap.albums
                    _artists.value = snap.artists
                    snapshot.value = snap
                }
        }
    }

    /** The rebuild; tests swap it to make one throw. */
    internal var rebuild: (List<Track>, List<Album>, List<Artist>, Set<String>, List<LibraryFeed>) -> Snapshot = ::build

    private class Inputs(val tracks: List<Track>, val albums: List<Album>, val artists: List<Artist>, val hidden: Set<String>, val feeds: List<LibraryFeed>)

    private suspend fun current(): Snapshot = snapshot.filterNotNull().first()

    /** The merged songs once the first rebuild is done (Collection Radio on a cold start). */
    suspend fun awaitSongs(): List<Track> = current().songs

    /** The Collection's album cards once the first rebuild is done (the car's Albums tab). */
    suspend fun awaitAlbums(): List<CollectionAlbum> = current().albums

    /** The Collection's artist cards once the first rebuild is done (the car's Artists tab). */
    suspend fun awaitArtists(): List<CollectionArtist> = current().artists

    /**
     * Search's Library rows over the merged songs ([LibraryTrackSearch]'s match
     * and order), so a song saved and on file is one row. Follows the lists.
     */
    fun searchSongs(query: String): Flow<List<Track>> =
        songs.map { LibraryTrackSearch.search(it, query) }.distinctUntilChanged().flowOn(dispatcher)

    /** Search's Library albums over the merged cards ([CollectionLibrary.searchAlbums]); hidden albums stay out. */
    fun searchAlbums(query: String): Flow<List<Album>> =
        albums.map { CollectionLibrary.searchAlbums(it, query) }.distinctUntilChanged().flowOn(dispatcher)

    /**
     * "Remove from Collection" on an album card ([CollectionLibrary.planAlbumRemoval]):
     * the local album is hidden first, then each saved copy is removed the
     * ordinary way. A local-only album is only hidden: nothing is written,
     * tombstoned or sent to a service.
     */
    suspend fun removeAlbum(album: CollectionAlbum) {
        val snap = current()
        val plan = CollectionLibrary.planAlbumRemoval(album, snap.localKeys, snap.savedAlbums)
        plan.hideKey?.let { hideLocalAlbum(it) }
        val byId = snap.savedAlbums.associateBy { it.id }
        for (id in plan.unsaveIds) byId[id]?.let { deleteSavedAlbum(it) }
    }

    /**
     * Remove from an album page or a menu outside the Collection: the same as
     * [removeAlbum] on the album's card (every saved copy goes, "X - EP" with
     * "X", and its files' album is hidden), by [title] and [artist]'s identity.
     * The saved albums and the files are read from the database at the call,
     * not from the last rebuild, which lags each write and stops following
     * them while rebuilds fail: an album saved moments before is still found.
     */
    suspend fun removeAlbumNamed(title: String, artist: String) {
        val key = CollectionLibrary.albumIdentity(artist, title)
        val saved = albumRows.first().filterNot { it.id.startsWith(SCANNER_ALBUM_PREFIX) }
        val hasFiles = key != null && trackRows.first().any { isScannedLocalFile(it) && CollectionLibrary.trackAlbumKey(it) == key }
        val card = CollectionAlbum(
            Album(id = CollectionLibrary.collectionAlbumId(title, artist), title = title, artist = artist),
            key, emptyList(), null, false,
        )
        val plan = CollectionLibrary.planAlbumRemoval(card, if (hasFiles) setOf(key!!) else emptySet(), saved)
        plan.hideKey?.let { hideLocalAlbum(it) }
        val byId = saved.associateBy { it.id }
        for (id in plan.unsaveIds) byId[id]?.let { deleteSavedAlbum(it) }
    }

    /**
     * What [album] (a Collection card's album, as Search's "Library albums"
     * hands it) plays: its card's tracks ([CollectionLibrary.albumCardTracks]),
     * found by id, else by identity; else [storedTracks] for its id. A
     * local-only card's id names no stored tracks, so a lookup by id alone
     * played nothing (#713 review 3).
     */
    suspend fun albumTracks(album: Album, storedTracks: suspend (albumId: String) -> List<Track>): List<Track> {
        val snap = snapshot.value ?: withTimeoutOrNull(PAGE_WAIT_MS) { current() }
        val key = CollectionLibrary.albumIdentity(album.artist, album.title)
        val card = snap?.albums?.let { cards ->
            cards.firstOrNull { it.album.id == album.id } ?: cards.firstOrNull { key != null && it.key == key }
        } ?: return storedTracks(album.id)
        return CollectionLibrary.albumCardTracks(card, storedTracks)
    }

    suspend fun hideLocalAlbum(key: String) = HiddenLocalAlbums.hide(kv, key)

    suspend fun unhideLocalAlbum(key: String) = HiddenLocalAlbums.unhide(kv, key)

    /**
     * The local album with [title] by [artist]'s identity, hidden or not (the
     * album page opens a hidden album's files too), or null. Reads the last
     * rebuild; null before the first.
     */
    fun localAlbumFor(title: String, artist: String): CollectionAlbum? {
        val key = CollectionLibrary.albumIdentity(artist, title) ?: return null
        return snapshot.value?.localByKey?.get(key)
    }

    /**
     * The files the album page opens from when the services can't (#713): the
     * merged card for [title] by [artist] when it has a track list, else the
     * local album itself (hidden albums too), or null when the album has no
     * files. Waits for the first rebuild at most [PAGE_WAIT_MS]; callers look
     * it up beside the providers ([withLocalAlbumFallback]'s lambda form), so
     * the wait never holds the providers back.
     */
    suspend fun albumPageFiles(title: String, artist: String): CollectionAlbum? {
        val key = CollectionLibrary.albumIdentity(artist, title) ?: return null
        val snap = withTimeoutOrNull(PAGE_WAIT_MS) { current() } ?: return null
        return pageAlbum(snap.localByKey[key], snap.albums)
    }

    /**
     * The artist page's albums from files, for an artist no service knows: the
     * Collection's album cards by [name] that have files (hidden ones left out).
     * Empty for a name with no artist page ([hasArtistPage]: "Various Artists").
     */
    suspend fun artistPageAlbums(name: String, mbid: String? = null): List<CollectionAlbum> {
        if (!hasArtistPage(name, mbid)) return emptyList()
        val snap = withTimeoutOrNull(PAGE_WAIT_MS) { current() } ?: return emptyList()
        return localArtistAlbums(name, snap.albums.filter { it.key != null && it.key in snap.localKeys })
    }

    companion object {
        const val DEBOUNCE_MS = 100L

        /** How long a page's files lookup waits for the first rebuild (a cold start) before it counts as no files. */
        const val PAGE_WAIT_MS = 3_000L
        private const val TAG = "CollectionRepository"

        // A scanner row from before the migration ran (Android's MediaScanner).
        private const val SCANNER_ALBUM_PREFIX = "local-album-"

        /** One rebuild, pure. Each row's keys are computed once inside [CollectionLibrary]. */
        internal fun build(
            tracks: List<Track>,
            albums: List<Album>,
            artists: List<Artist>,
            hidden: Set<String>,
            feeds: List<LibraryFeed> = emptyList(),
        ): Snapshot {
            val libraryRows = ArrayList<Track>()
            val saved = ArrayList<Track>()
            for (t in tracks) {
                if (isScannedLocalFile(t)) libraryRows += t
                if (t.inCollection) saved += t
            }
            val library = CollectionLibrary.mergeLibraryFeeds(listOf(LibraryFeed(LOCAL_FILES_FEED, libraryRows)) + feeds)
            val songs = CollectionLibrary.mergeSongs(library, saved)
            val savedAlbums = albums.filterNot { it.id.startsWith(SCANNER_ALBUM_PREFIX) }
            val localAlbums = CollectionLibrary.deriveLocalAlbums(library)
            val mergedAlbums = CollectionLibrary.mergeAlbums(savedAlbums, localAlbums, hidden, songs)
            val mergedArtists = CollectionLibrary.mergeArtists(artists, CollectionLibrary.deriveLocalArtists(library))
            return Snapshot(songs, mergedAlbums, mergedArtists, savedAlbums, localAlbums)
        }

        /** The scanned files' feed; a plug-in's library (#872) is another, passed to [build]. */
        const val LOCAL_FILES_FEED = "localfiles"
    }
}
