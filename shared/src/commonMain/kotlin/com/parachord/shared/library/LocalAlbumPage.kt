package com.parachord.shared.library

import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.playback.resolverDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The album and artist pages from the user's files (#713, spec goals 7 and 8).
 *
 * Desktop opens these through its local-files plug-in's catalog, which races
 * the providers like any catalog: its list shows while they have none, and a
 * provider's list for the same album replaces it. Mobile has no such plug-in,
 * so it reads the merged library ([CollectionRepository]) directly, with the
 * same order. Nothing here asks a service or saves anything.
 */

/** The "Track list from …" source an album page from files shows. */
val LOCAL_FILES_SOURCE: String = resolverDisplayName("localfiles")

/**
 * Whether a provider's answer is the album the page asked for, when the album
 * has files: the same title once a store's " - Single" / " - EP" comes off and
 * the name folds ([CollectionLibrary.albumKey]). Without this a search that
 * found another of the artist's albums ("Test Band Live" for "Local Album One")
 * replaced the files' track list.
 */
fun providerAlbumAccepted(requestedTitle: String, providerTitle: String?): Boolean {
    if (providerTitle == null) return false
    val wanted = CollectionLibrary.albumKey(requestedTitle)
    return wanted.isNotEmpty() && wanted == CollectionLibrary.albumKey(providerTitle)
}

private val byDiscAndTrack = compareBy<Track>({ it.discNumber?.takeIf { d -> d > 0 } ?: 1 }, { it.trackNumber ?: 0 })

/**
 * An album page built from [album]'s tracks: disc and track order, the files'
 * cover and year, labelled with [LOCAL_FILES_SOURCE]. The tracks are the
 * merged songs, so a song that's saved and on file is one row. Never saved.
 */
fun localAlbumDetail(album: CollectionAlbum): AlbumDetail {
    val tracks = (album.tracks ?: emptyList()).sortedWith(byDiscAndTrack)
    return AlbumDetail(
        title = album.album.title,
        artist = album.album.artist,
        artworkUrl = album.album.artworkUrl?.takeIf { it.isNotBlank() }
            ?: tracks.firstNotNullOfOrNull { t -> t.artworkUrl?.takeIf { it.isNotBlank() } },
        year = album.album.year ?: tracks.firstNotNullOfOrNull { t -> t.year?.takeIf { it > 0 } },
        tracks = tracks.map { t ->
            TrackSearchResult(
                title = t.title,
                artist = t.artist,
                album = album.album.title,
                duration = t.duration,
                artworkUrl = t.artworkUrl,
                spotifyId = t.spotifyId,
                mbid = t.recordingMbid,
                provider = "localfiles",
                artistMbid = t.artistMbid,
                appleMusicId = t.appleMusicId,
            )
        },
        provider = "localfiles",
        catalogSource = LOCAL_FILES_SOURCE,
    )
}

/**
 * The page album for an album's files: the Collection's merged card with the
 * same identity when it has a track list (so saved songs and files show as one
 * list), else [local] itself (a hidden album has no card). Null without files.
 */
fun pageAlbum(local: CollectionAlbum?, cards: List<CollectionAlbum>): CollectionAlbum? {
    val key = local?.key ?: return local
    return cards.firstOrNull { it.key == key && !it.tracks.isNullOrEmpty() } ?: local
}

/** [albums] by [artist], matched by folded name ([CollectionLibrary.nameOf]). */
fun localArtistAlbums(artist: String, albums: List<CollectionAlbum>): List<CollectionAlbum> {
    val name = CollectionLibrary.nameOf(artist)
    if (name.isEmpty()) return emptyList()
    return albums.filter { CollectionLibrary.nameOf(it.album.artist) == name }
}

/**
 * The album page's answers when [local] (the album's files) exists: the files
 * at once, then each provider answer that has tracks and is this album
 * ([providerAlbumAccepted]). A provider failure leaves the files on the page.
 * With no files the providers' answers pass unchanged.
 */
fun withLocalAlbumFallback(answers: Flow<AlbumDetail>, requestedTitle: String, local: CollectionAlbum?): Flow<AlbumDetail> =
    withLocalAlbumFallback(answers, requestedTitle) { local }

/**
 * The same, with the files looked up beside the providers (#713 review 1): the
 * providers are asked at once, never after the lookup, so an album with no
 * files loads as it did before the merge, and a slow or failed first rebuild
 * delays nothing. While the lookup runs every answer shows. When files turn up
 * and no answer for this album has shown yet, they replace what's there, and
 * from then on only an accepted answer with tracks replaces them. A provider
 * failure shows the files once they're known, and stays a failure without them.
 * A lookup that throws counts as no files.
 */
fun withLocalAlbumFallback(
    answers: Flow<AlbumDetail>,
    requestedTitle: String,
    local: suspend () -> CollectionAlbum?,
): Flow<AlbumDetail> = channelFlow {
    val lock = Mutex()
    var acceptedShown = false
    val files = async(start = CoroutineStart.UNDISPATCHED) { lookUpFiles(local)?.takeIf { !it.tracks.isNullOrEmpty() } }
    launch(start = CoroutineStart.UNDISPATCHED) {
        val f = files.await() ?: return@launch
        lock.withLock { if (!acceptedShown) send(localAlbumDetail(f)) }
    }
    try {
        answers.collect { d ->
            lock.withLock {
                val accepted = d.tracks.isNotEmpty() && providerAlbumAccepted(requestedTitle, d.title)
                val known = files.isCompleted
                val f = if (known) files.await() else null
                when {
                    !known || f == null -> {
                        send(d)
                        if (accepted) acceptedShown = true
                    }
                    accepted -> {
                        send(d)
                        acceptedShown = true
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (files.await() == null) throw e
        Log.w("LocalAlbumPage", "providers failed for '$requestedTitle'; the files stay: ${e.message}")
    }
}

private suspend fun <T> lookUpFiles(local: suspend () -> T?): T? =
    try {
        local()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("LocalAlbumPage", "the files lookup failed: ${e.message}")
        null
    }

/** A discography row for one of the user's albums (opens the album page by title and artist). */
fun localAlbumSearchResult(album: CollectionAlbum): AlbumSearchResult =
    AlbumSearchResult(
        title = album.album.title,
        artist = album.album.artist,
        artworkUrl = album.album.artworkUrl?.takeIf { it.isNotBlank() },
        year = album.album.year,
        trackCount = album.album.trackCount ?: album.tracks?.size,
        // The discography's filters read a missing type as an album; say so.
        releaseType = "album",
        provider = "localfiles",
    )

/**
 * The artist page's discography when the artist has [local] albums: the
 * providers' lists as they come, and, when they found nothing or failed with
 * nothing shown, the local albums instead of an empty or failed discography.
 * With no local albums the providers' lists (and failures) pass unchanged.
 */
fun withLocalDiscography(answers: Flow<List<AlbumSearchResult>>, local: List<CollectionAlbum>): Flow<List<AlbumSearchResult>> =
    withLocalDiscography(answers) { local }

/**
 * The same, with the local albums looked up beside the providers (#713 review
 * 1): the providers are asked at once, and the lookup is awaited only when they
 * found nothing or failed. A lookup that throws counts as none.
 */
fun withLocalDiscography(
    answers: Flow<List<AlbumSearchResult>>,
    local: suspend () -> List<CollectionAlbum>,
): Flow<List<AlbumSearchResult>> = flow {
    coroutineScope {
        val albums = async(start = CoroutineStart.UNDISPATCHED) { lookUpFiles(local).orEmpty() }
        var found = false
        try {
            answers.collect { list ->
                if (list.isNotEmpty() && !found) {
                    found = true
                    albums.cancel()
                }
                emit(list)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (found || albums.await().isEmpty()) throw e
            Log.w("LocalAlbumPage", "discography failed; showing the local albums: ${e.message}")
        }
        if (!found) {
            val shown = albums.await()
            if (shown.isNotEmpty()) emit(shown.map(::localAlbumSearchResult))
        }
    }
}

/**
 * Saves [album] (user intent) and answers what to say ([CollectionCopy.afterAlbumSave]),
 * the one album save both apps call.
 */
suspend fun com.parachord.shared.repository.LibraryRepository.saveAlbumMessage(album: com.parachord.shared.model.Album): String? =
    CollectionCopy.afterAlbumSave(album.title, addAlbumToCollection(album))

/** What the Collection says about saving. */
object CollectionCopy {
    /** Saving an album a copy of which is already saved ("X" while "X - EP" is). */
    fun albumAlreadySaved(title: String): String = "“$title” is already in your collection"

    /**
     * What to say after saving the album [title] ([LibraryRepository.addAlbumToCollection]'s
     * answer [saved]): nothing when it was written, [albumAlreadySaved] when a
     * copy was already there and nothing was. Both apps show this.
     */
    fun afterAlbumSave(title: String, saved: Boolean): String? = if (saved) null else albumAlreadySaved(title)
}
