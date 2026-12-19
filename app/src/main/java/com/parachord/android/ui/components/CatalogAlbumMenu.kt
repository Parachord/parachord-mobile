package com.parachord.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.android.data.db.entity.AlbumEntity
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.data.repository.saveAlbumOrSayAlreadySaved
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.showAlbumNotLoadable
import com.parachord.android.share.rememberShareAlbumLite
import com.parachord.shared.library.CollectionRepository
import com.parachord.shared.metadata.hasArtistPage
import com.parachord.shared.platform.Log
import com.parachord.shared.playback.CatalogQueue
import com.parachord.shared.playback.CatalogQueues
import com.parachord.shared.playback.PLAY_ALL_START
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

/** The album a [CatalogAlbumMenu] is open for. */
data class AlbumMenuTarget(val title: String, val artist: String, val artworkUrl: String?)

/**
 * The [AlbumContextMenu] for an album known only by its names (a critic's pick,
 * a new release), with everything it does wired up, as iOS's
 * `pcAlbumContextMenu` is. A screen keeps which album is open and says where
 * its two links go.
 */
@Composable
fun CatalogAlbumMenu(
    target: AlbumMenuTarget?,
    onDismiss: () -> Unit,
    onNavigateToAlbum: (albumTitle: String, artistName: String) -> Unit,
    onNavigateToArtist: (String) -> Unit,
    viewModel: CatalogAlbumMenuViewModel = koinViewModel(),
) {
    val shareAlbum = rememberShareAlbumLite()
    if (target == null) return
    val (title, artist, artworkUrl) = target
    val inCollection by remember(title, artist) { viewModel.isInCollection(title, artist) }.collectAsState(false)
    AlbumContextMenu(
        albumTitle = title,
        artistName = artist,
        artworkUrl = artworkUrl,
        isInCollection = inCollection,
        onDismiss = onDismiss,
        onPlayAlbum = { onDismiss(); viewModel.play(title, artist) },
        onQueueAlbum = { onDismiss(); viewModel.queue(title, artist) },
        onGoToAlbum = { onDismiss(); onNavigateToAlbum(title, artist) },
        onGoToArtist = if (hasArtistPage(artist)) {
            { onDismiss(); onNavigateToArtist(artist) }
        } else null,
        onToggleCollection = { onDismiss(); viewModel.toggleCollection(target, inCollection) },
        onShare = { onDismiss(); shareAlbum(title, artist, artworkUrl) },
    )
}

/** What [CatalogAlbumMenu] does. Its scope is the screen's, so an action outlives the sheet. */
class CatalogAlbumMenuViewModel(
    private val catalogQueues: CatalogQueues,
    private val playbackController: PlaybackController,
    private val libraryRepository: LibraryRepository,
    private val collectionRepository: CollectionRepository,
) : ViewModel() {

    fun isInCollection(title: String, artist: String): Flow<Boolean> =
        libraryRepository.isAlbumInCollection(title, artist)

    fun play(title: String, artist: String) = withQueue(title, artist) { queue ->
        playbackController.playQueue(queue.tracks, startIndex = PLAY_ALL_START, context = queue.context)
    }

    fun queue(title: String, artist: String) = withQueue(title, artist) { queue ->
        playbackController.addToQueue(queue.tracks)
    }

    fun toggleCollection(album: AlbumMenuTarget, isInCollection: Boolean) {
        viewModelScope.launch {
            if (isInCollection) {
                // Every saved copy (sync-aware) and its files' album hidden (#713).
                collectionRepository.removeAlbumNamed(album.title, album.artist)
            } else {
                libraryRepository.saveAlbumOrSayAlreadySaved(
                    AlbumEntity(
                        id = "album-${album.title.hashCode()}-${album.artist.hashCode()}",
                        title = album.title,
                        artist = album.artist,
                        artworkUrl = album.artworkUrl,
                    ),
                    playbackController,
                )
            }
        }
    }

    private fun withQueue(title: String, artist: String, use: (CatalogQueue) -> Unit) {
        viewModelScope.launch {
            try {
                val queue = catalogQueues.album(title, artist)
                if (queue == null) playbackController.showAlbumNotLoadable(title) else use(queue)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CatalogAlbumMenu", "Failed to load album '$title'", e)
            }
        }
    }
}
