package com.parachord.android.ui.screens.library

import com.parachord.android.ui.components.EmptyState
import com.parachord.android.ui.components.StateAction
import com.parachord.shared.ui.icons.AppIcon
import com.parachord.shared.ui.DesignTokens
import com.parachord.android.ui.components.PageHero
import com.parachord.android.ui.components.adaptiveGridCells
import com.parachord.android.ui.components.rememberPlayFromSource
import com.parachord.android.ui.components.ResolveWhileVisible
import com.parachord.shared.format.RelativeTime
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import com.parachord.android.ui.components.hapticClickable
import com.parachord.android.ui.components.hapticCombinedClickable
import com.parachord.android.ui.theme.ParachordTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.ui.text.withStyle
import com.parachord.android.ui.theme.current
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import com.parachord.android.ui.theme.FillAccent
import com.parachord.android.ui.theme.serviceColor
import org.koin.androidx.compose.koinViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import com.parachord.android.data.db.entity.FriendEntity
import com.parachord.android.ui.components.AlbumArtCard
import com.parachord.android.ui.components.ContextMenuItem
import com.parachord.android.ui.components.ModalBg
import com.parachord.android.ui.components.ModalBgDarker
import com.parachord.android.ui.components.ModalDivider
import com.parachord.android.ui.components.ModalTextPrimary
import com.parachord.android.ui.components.ModalTextActive
import com.parachord.android.ui.components.ModalScrim
import com.parachord.android.ui.components.SwipeableTabLayout
import com.parachord.android.ui.components.TrackContextInfo
import com.parachord.android.ui.components.TrackContextMenuHost
import com.parachord.android.ui.components.TrackRow
import com.parachord.android.ui.components.rememberTrackContextMenuState
import com.parachord.android.ui.screens.friends.FriendsViewModel
import com.parachord.android.ui.screens.sync.ProviderSyncConfigSheet
import com.parachord.android.ui.screens.sync.SyncViewModel
import com.parachord.android.ui.screens.sync.providerDisplayNameFor
import com.parachord.shared.sync.CollectionSyncChoice
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Switch
import com.parachord.shared.sync.CollectionSyncCopy

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CollectionScreen(
    onOpenDrawer: () -> Unit = {},
    onNavigateToFriend: (String) -> Unit = {},
    onNavigateToArtist: (String) -> Unit = {},
    onNavigateToAlbum: (albumTitle: String, artistName: String) -> Unit = { _, _ -> },
    /** Settings on its Sync tab: the picker's way out when no service is connected. */
    onOpenSyncSettings: () -> Unit = {},
    /** A plug-in's settings sheet: a loves row in the Sync picker opens it (#861). */
    onOpenPluginSettings: (String) -> Unit = {},
    initialTab: Int = 0,
    modifier: Modifier = Modifier,
    viewModel: LibraryViewModel = koinViewModel(),
    friendsViewModel: FriendsViewModel = koinViewModel(),
) {
    val shareAlbumLite = com.parachord.android.share.rememberShareAlbumLite()
    val shareArtist = com.parachord.android.share.rememberShareArtist()
    val sortedArtists by viewModel.sortedArtists.collectAsStateWithLifecycle()
    val sortedAlbums by viewModel.sortedAlbums.collectAsStateWithLifecycle()
    val sortedTracks by viewModel.sortedTracks.collectAsStateWithLifecycle()
    val rawArtists by viewModel.artists.collectAsStateWithLifecycle()
    val rawTracks by viewModel.tracks.collectAsStateWithLifecycle()
    val rawAlbums by viewModel.albums.collectAsStateWithLifecycle()
    val lookedUpArt by viewModel.lookedUpArt.collectAsStateWithLifecycle()
    val friends by friendsViewModel.friends.collectAsState()
    val friendsContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        friendsViewModel.messages.collect { android.widget.Toast.makeText(friendsContext, it, android.widget.Toast.LENGTH_SHORT).show() }
    }

    val artistSort by viewModel.artistSort.collectAsStateWithLifecycle()
    val albumSort by viewModel.albumSort.collectAsStateWithLifecycle()
    val trackSort by viewModel.trackSort.collectAsStateWithLifecycle()
    val friendSort by viewModel.friendSort.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()

    /** The Sync picker (header icon, empty tabs' "Sync now"): which service. */
    var showSyncProviderPicker by remember { mutableStateOf(false) }
    /** The service whose "Configure what syncs" sheet is open, the one Settings › Sync uses. */
    var configSyncProviderId by remember { mutableStateOf<String?>(null) }
    /** True when that sheet opened for a service that doesn't sync yet: Done turns it on. */
    var configEnables by remember { mutableStateOf(false) }
    val syncViewModel: SyncViewModel = koinViewModel()
    val syncChoices by syncViewModel.collectionSyncChoices.collectAsStateWithLifecycle()
    val loveSyncRows by syncViewModel.loveSyncRows.collectAsStateWithLifecycle()
    val contextMenuState = rememberTrackContextMenuState()
    val allPlaylists by viewModel.playlists.collectAsStateWithLifecycle()
    val resolverOrder by viewModel.resolverOrder.collectAsStateWithLifecycle()
    val trackResolvers by viewModel.trackResolvers.collectAsStateWithLifecycle()
    val trackResolverConfidences by viewModel.trackResolverConfidences.collectAsStateWithLifecycle()
    val resolvingKeys by viewModel.resolvingKeys.collectAsStateWithLifecycle()
    val listenBrainzConnected by viewModel.listenBrainzConnected.collectAsStateWithLifecycle()

    if (showSyncProviderPicker) {
        SyncProviderPickerSheet(
            choices = syncChoices.orEmpty(),
            loveRows = com.parachord.shared.loves.loveSyncMenuRows(loveSyncRows),
            onLoveToggle = { row, on ->
                if (row.signedIn) syncViewModel.setLovePush(row.id, on)
                else { showSyncProviderPicker = false; onOpenPluginSettings(row.id) }
            },
            onLoveOpen = { row -> showSyncProviderPicker = false; onOpenPluginSettings(row.id) },
            onDismiss = { showSyncProviderPicker = false },
            onOpenSettings = {
                showSyncProviderPicker = false
                onOpenSyncSettings()
            },
            onPick = { choice ->
                showSyncProviderPicker = false
                configEnables = !choice.syncing
                configSyncProviderId = choice.providerId
            },
        )
    }

    configSyncProviderId?.let { pid ->
        val syncContext = androidx.compose.ui.platform.LocalContext.current
        ProviderSyncConfigSheet(
            providerId = pid,
            onDone = if (configEnables) {
                {
                    syncViewModel.enableProviderFromConfig(pid)
                    android.widget.Toast.makeText(
                        syncContext,
                        CollectionSyncCopy.startedSyncing(providerDisplayNameFor(pid)),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            } else null,
            onDismiss = {
                configSyncProviderId = null
                configEnables = false
            },
            viewModel = syncViewModel,
        )
    }

    // Track context menu host
    TrackContextMenuHost(
        state = contextMenuState,
        playlists = allPlaylists,
        onPlayNext = { viewModel.playNext(it) },
        onAddToQueue = { viewModel.addToQueue(it) },
        onAddToPlaylist = { playlist, track -> viewModel.addToPlaylist(playlist, track) },
        onNavigateToArtist = onNavigateToArtist,
        onNavigateToAlbum = onNavigateToAlbum,
        onToggleCollection = { track, isInCollection ->
            if (isInCollection) viewModel.removeTrackFromCollection(track)
            else viewModel.addTrackToCollection(track)
        },
    )

    Column(modifier = modifier.fillMaxSize()) {
        PageHero(
            page = DesignTokens.Page.COLLECTION,
            navigation = {
                IconButton(onClick = onOpenDrawer) {
                    Icon(Icons.Filled.Menu, contentDescription = "Menu", tint = Color.White)
                }
            },
            actions = {
                IconButton(onClick = { showSyncProviderPicker = true }) {
                    Icon(Icons.Default.Sync, contentDescription = "Sync", tint = Color.White)
                }
            },
        )
        SwipeableTabLayout(
            tabs = listOf("Artists", "Albums", "Songs", "Friends"),
            page = DesignTokens.Page.COLLECTION,
            counts = listOf(rawArtists.size, rawAlbums.size, rawTracks.size, friends.size),
            initialPage = initialTab,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            when (page) {
                0 -> {
                    val artistGridState = rememberLazyGridState()
                    val artistScope = rememberCoroutineScope()

                    // Scroll to top when sort or search changes
                    LaunchedEffect(artistSort, searchQuery) {
                        artistGridState.scrollToItem(0)
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        CollectionFilterBar(
                            sortLabel = artistSort.label,
                            sortOptions = ArtistSort.entries.map { sort ->
                                sort.label to {
                                    viewModel.setArtistSort(sort)
                                    artistScope.launch { artistGridState.scrollToItem(0) }
                                }
                            },
                            selectedSortLabel = artistSort.label,
                            searchQuery = searchQuery,
                            onSearchQueryChange = { viewModel.setSearchQuery(it) },
                            onClearSearch = { viewModel.setSearchQuery("") },
                        )
                        if (sortedArtists.isEmpty()) {
                            EmptyState("No artists yet", icon = AppIcon.User, actions = listOf(StateAction("Sync now") { showSyncProviderPicker = true }))
                        } else {
                            LazyVerticalGrid(
                                state = artistGridState,
                                columns = adaptiveGridCells(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(sortedArtists, key = { it.artist.id }) { card ->
                                    val artist = card.artist
                                    val imageUrl = com.parachord.shared.library.CollectionArtLookup.artistPhoto(card, lookedUpArt)
                                    // Look the photo up for a card that came without one
                                    if (imageUrl == null) {
                                        LaunchedEffect(artist.id) { viewModel.artistShown(card) }
                                    }

                                    var showMenu by remember { mutableStateOf(false) }

                                    com.parachord.android.ui.components.ParachordArtistCard(
                                        name = artist.name,
                                        imageUrl = imageUrl,
                                        width = null,
                                        onOpen = { onNavigateToArtist(artist.name) },
                                        onLongPress = { showMenu = true },
                                    )

                                    if (showMenu) {
                                        com.parachord.android.ui.components.ArtistContextMenu(
                                            artistName = artist.name,
                                            imageUrl = imageUrl,
                                            // An artist known only from files shows unfollowed (#713).
                                            isInCollection = !card.isLocal,
                                            onDismiss = { showMenu = false },
                                            onPlayTopSongs = {
                                                viewModel.playArtistTopSongs(artist.name)
                                            },
                                            onQueueTopSongs = {
                                                viewModel.queueArtistTopSongs(artist.name)
                                            },
                                            onGoToArtist = {
                                                onNavigateToArtist(artist.name)
                                            },
                                            onToggleCollection = {
                                                viewModel.toggleArtistCollection(card)
                                            },
                                            onShare = { shareArtist(artist.name, imageUrl) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                1 -> {
                    val albumGridState = rememberLazyGridState()
                    val albumScope = rememberCoroutineScope()

                    LaunchedEffect(albumSort, searchQuery) {
                        albumGridState.scrollToItem(0)
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        CollectionFilterBar(
                            sortLabel = albumSort.label,
                            sortOptions = AlbumSort.entries.map { sort ->
                                sort.label to {
                                    viewModel.setAlbumSort(sort)
                                    albumScope.launch { albumGridState.scrollToItem(0) }
                                }
                            },
                            selectedSortLabel = albumSort.label,
                            searchQuery = searchQuery,
                            onSearchQueryChange = { viewModel.setSearchQuery(it) },
                            onClearSearch = { viewModel.setSearchQuery("") },
                        )
                        if (sortedAlbums.isEmpty()) {
                            EmptyState("No albums yet", icon = AppIcon.Music, actions = listOf(StateAction("Sync now") { showSyncProviderPicker = true }))
                        } else {
                            LazyVerticalGrid(
                                state = albumGridState,
                                columns = adaptiveGridCells(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(sortedAlbums, key = { "${it.key}|${it.album.id}" }) { card ->
                                    val album = card.album
                                    val artworkUrl = com.parachord.shared.library.CollectionArtLookup.albumCover(card, lookedUpArt)
                                    // Look the cover up for a card that came without one
                                    if (artworkUrl == null) {
                                        LaunchedEffect(album.id) { viewModel.albumShown(card) }
                                    }

                                    var showMenu by remember { mutableStateOf(false) }

                                    com.parachord.android.ui.components.ParachordAlbumCard(
                                        title = album.title,
                                        artist = album.artist,
                                        artworkUrl = artworkUrl,
                                        width = null,
                                        onOpen = { onNavigateToAlbum(album.title, album.artist) },
                                        onLongPress = { showMenu = true },
                                    )

                                    if (showMenu) {
                                        com.parachord.android.ui.components.AlbumContextMenu(
                                            albumTitle = album.title,
                                            artistName = album.artist,
                                            artworkUrl = artworkUrl,
                                            // The Collection's album menu always offers Remove
                                            // (desktop's collection-album menu): on a local-only
                                            // card it hides the album; nothing is saved (#713).
                                            isInCollection = true,
                                            onDismiss = { showMenu = false },
                                            onPlayAlbum = {
                                                showMenu = false
                                                viewModel.playAlbum(card)
                                            },
                                            onQueueAlbum = {
                                                showMenu = false
                                                viewModel.queueAlbum(card)
                                            },
                                            onGoToAlbum = {
                                                showMenu = false
                                                onNavigateToAlbum(album.title, album.artist)
                                            },
                                            onGoToArtist = {
                                                showMenu = false
                                                onNavigateToArtist(album.artist)
                                            },
                                            onToggleCollection = {
                                                showMenu = false
                                                viewModel.removeAlbumFromCollection(card)
                                            },
                                            onShare = { shareAlbumLite(album.title, album.artist, artworkUrl) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                2 -> {
                    val trackListState = rememberLazyListState()
                    val trackScope = rememberCoroutineScope()

                    LaunchedEffect(trackSort, searchQuery) {
                        trackListState.scrollToItem(0)
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        CollectionFilterBar(
                            sortLabel = trackSort.label,
                            sortOptions = TrackSort.entries.map { sort ->
                                sort.label to {
                                    viewModel.setTrackSort(sort)
                                    trackScope.launch { trackListState.scrollToItem(0) }
                                }
                            },
                            selectedSortLabel = trackSort.label,
                            searchQuery = searchQuery,
                            onSearchQueryChange = { viewModel.setSearchQuery(it) },
                            onClearSearch = { viewModel.setSearchQuery("") },
                        )
                        if (sortedTracks.isEmpty()) {
                            EmptyState("No songs yet", icon = AppIcon.Music, actions = listOf(StateAction("Sync now") { showSyncProviderPicker = true }))
                        } else {
                            LazyColumn(state = trackListState, modifier = Modifier.fillMaxSize()) {
                                items(sortedTracks, key = { it.id }) { track ->
                                    ResolveWhileVisible(track.id) { viewModel.resolveVisible(track) }
                                    TrackRow(
                                        title = track.title,
                                        artist = track.artist,
                                        artworkUrl = track.artworkUrl,
                                        album = track.album,
                                        resolvers = trackResolvers["${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"]
                                            ?: track.availableResolvers(resolverOrder),
                                        resolverConfidences = trackResolverConfidences["${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"],
                                        resolving = resolvingKeys.contains("${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"),
                                        duration = track.duration,
                                        onClick = { viewModel.playTrack(track) },
                                        onPlaySource = rememberPlayFromSource()(track.title, track.artist) { viewModel.playTrack(track) },
                                        onLongClick = {
                                            contextMenuState.show(
                                                TrackContextInfo(
                                                    title = track.title,
                                                    artist = track.artist,
                                                    album = track.album,
                                                    artworkUrl = track.artworkUrl,
                                                    duration = track.duration,
                                                    // A scanned local file is listed but not loved (#705).
                                                    isInCollection = track.inCollection,
                                                ),
                                                track,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                3 -> {
                    FriendsTab(
                        friends = friends,
                        friendSort = friendSort,
                        searchQuery = searchQuery,
                        onSortChange = { viewModel.setFriendSort(it) },
                        onSearchQueryChange = { viewModel.setSearchQuery(it) },
                        onClearSearch = { viewModel.setSearchQuery("") },
                        onNavigateToFriend = onNavigateToFriend,
                        onRemoveFriend = { friendsViewModel.removeFriend(it) },
                        onPinFriend = { friendsViewModel.pinFriend(it) },
                        onListenAlong = { /* TODO: wire up listen-along */ },
                        onPlayFriend = { friendsViewModel.playTopTracks(it) },
                    )
                }
            }
        }
    }
}

private val OnAirGreen = Color(0xFF22C55E)
private val LastFmRed = Color(0xFFD51007)
private val MiniPlaybarBgLight = Color(0xF21F2937)
private val MiniPlaybarBgDark = Color(0xF2262626)

// Uses ModalBg, ModalBgDarker, ModalDivider from TrackContextMenu.kt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun FriendsTab(
    friends: List<FriendEntity>,
    friendSort: FriendSort,
    searchQuery: String,
    onSortChange: (FriendSort) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onNavigateToFriend: (String) -> Unit,
    onRemoveFriend: (String) -> Unit,
    onPinFriend: (String) -> Unit,
    onListenAlong: (FriendEntity) -> Unit,
    onPlayFriend: (FriendEntity) -> Unit,
) {
    val sortedFriends = remember(friends, friendSort, searchQuery) {
        com.parachord.shared.library.CollectionSort.friends(friends, friendSort, searchQuery)
    }

    val friendListState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val friendScope = rememberCoroutineScope()

    LaunchedEffect(friendSort, searchQuery) {
        friendListState.scrollToItem(0)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        CollectionFilterBar(
            sortLabel = friendSort.label,
            sortOptions = FriendSort.entries.map { sort ->
                sort.label to {
                    onSortChange(sort)
                    friendScope.launch { friendListState.scrollToItem(0) }
                }
            },
            selectedSortLabel = friendSort.label,
            searchQuery = searchQuery,
            onSearchQueryChange = onSearchQueryChange,
            onClearSearch = onClearSearch,
        )
        var pendingDeleteFriend by remember { mutableStateOf<FriendEntity?>(null) }

        pendingDeleteFriend?.let { f ->
            AlertDialog(
                onDismissRequest = { pendingDeleteFriend = null },
                containerColor = ModalBg,
                titleContentColor = ModalTextActive,
                textContentColor = ModalTextPrimary,
                title = { Text("Remove Friend") },
                text = { Text("Are you sure you want to remove ${f.displayName}?") },
                confirmButton = {
                    TextButton(onClick = {
                        onRemoveFriend(f.id)
                        pendingDeleteFriend = null
                    }) {
                        Text("Remove", color = Color(0xFFEF4444))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteFriend = null }) {
                        Text("Cancel", color = ModalTextPrimary)
                    }
                },
            )
        }

        if (sortedFriends.isEmpty()) {
            EmptyState("No friends yet", icon = AppIcon.Users)
        } else {
            // Desktop's Friends tab: a grid of listener cards (`collection-page.js`).
            LazyVerticalGrid(
                state = friendListState,
                columns = adaptiveGridCells(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(sortedFriends, key = { it.id }) { friend ->
                    var showMenu by remember { mutableStateOf(false) }

                    Box {
                        com.parachord.android.ui.components.ListenerCard(
                            name = friend.displayName,
                            avatarUrl = friend.avatarUrl,
                            onOpen = { onNavigateToFriend(friend.id) },
                            onPlay = { onPlayFriend(friend) },
                            onLongPress = { showMenu = true },
                            onAir = friend.isOnAir,
                            pinned = com.parachord.shared.ui.FriendCard.pinned(friend),
                        ) {
                            Spacer(Modifier.height(4.dp))
                            com.parachord.android.ui.components.ParachordBadge(
                                com.parachord.shared.ui.FriendCard.serviceLabel(friend.service),
                            )
                            // One line always, empty when there's nothing to say, so every card in a row is one height.
                            Spacer(Modifier.height(6.dp))
                            val nowPlaying = com.parachord.shared.ui.FriendCard.nowPlaying(friend)
                            val hidden = com.parachord.shared.ui.FriendCard.showsHidden(friend)
                            Text(
                                text = androidx.compose.ui.text.buildAnnotatedString {
                                    when {
                                        nowPlaying != null -> {
                                            withStyle(androidx.compose.ui.text.SpanStyle(color = com.parachord.shared.ui.DesignTokens.textSuccess.current())) {
                                                append(com.parachord.shared.ui.FriendCard.NOW_PLAYING_MARK)
                                            }
                                            append(nowPlaying)
                                        }
                                        hidden -> append(com.parachord.shared.ui.FriendCard.LISTENING_HIDDEN)
                                        else -> append(" ")
                                    }
                                },
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = if (hidden) com.parachord.shared.ui.DesignTokens.textTertiary.current()
                                    else com.parachord.shared.ui.DesignTokens.textSecondary.current(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // Always-dark context menu bottom sheet
                        if (showMenu) {
                            ModalBottomSheet(
                                onDismissRequest = { showMenu = false },
                                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                                containerColor = ModalBg,
                                scrimColor = Color.Black.copy(alpha = 0.4f),
                                dragHandle = {
                                    Box(
                                        modifier = Modifier
                                            .padding(vertical = 10.dp)
                                            .size(width = 32.dp, height = 4.dp)
                                            .background(
                                                color = Color.White.copy(alpha = 0.2f),
                                                shape = RoundedCornerShape(2.dp),
                                            ),
                                    )
                                },
                            ) {
                                Column(
                                    modifier = Modifier
                                        .background(Brush.verticalGradient(listOf(ModalBg, ModalBgDarker)))
                                        .padding(bottom = 32.dp),
                                ) {
                                    ContextMenuItem(
                                        icon = Icons.Filled.Person,
                                        label = "View Profile",
                                        onClick = {
                                            showMenu = false
                                            onNavigateToFriend(friend.id)
                                        },
                                    )
                                    if (friend.isOnAir && friend.cachedTrackName != null) {
                                        ContextMenuItem(
                                            icon = Icons.Filled.Headphones,
                                            label = "Listen Along",
                                            onClick = {
                                                showMenu = false
                                                onListenAlong(friend)
                                            },
                                        )
                                    }
                                    if (!friend.pinnedToSidebar) {
                                        ContextMenuItem(
                                            icon = Icons.Filled.PushPin,
                                            label = "Pin to Sidebar",
                                            onClick = {
                                                showMenu = false
                                                onPinFriend(friend.id)
                                            },
                                        )
                                    }
                                    HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))
                                    ContextMenuItem(
                                        icon = Icons.Filled.PersonRemove,
                                        label = "Remove Friend",
                                        onClick = {
                                            showMenu = false
                                            pendingDeleteFriend = friend
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Mini playbar pill for on-air friends — only shown when friend is currently playing. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FriendListMiniPlaybar(
    trackName: String,
    artistName: String?,
    artworkUrl: String?,
) {
    val isDark = ParachordTheme.isDark
    val pillBg = if (isDark) MiniPlaybarBgDark else MiniPlaybarBgLight
    val pillShape = RoundedCornerShape(4.dp)
    val artistTextColor = Color(0xFFD1D5DB)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(24.dp)
            .clip(pillShape)
            .background(pillBg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Mini album art
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (!artworkUrl.isNullOrBlank()) {
                SubcomposeAsyncImage(
                    model = artworkUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(24.dp),
                    loading = { FriendMiniArtFallback() },
                    error = { FriendMiniArtFallback() },
                )
            } else {
                FriendMiniArtFallback()
            }
        }

        // Track info — marquee scroll matching sidebar & homepage
        Text(
            text = buildString {
                append(trackName)
                artistName?.let { append("  ·  $it") }
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 24.sp,
            color = artistTextColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
                .basicMarquee(
                    iterations = Int.MAX_VALUE,
                    initialDelayMillis = 1000,
                    velocity = 30.dp,
                ),
        )

        // On-air green dot
        Box(
            modifier = Modifier
                .padding(end = 6.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(OnAirGreen),
        )
    }
}

@Composable
private fun FriendMiniArtFallback() {
    Box(
        modifier = Modifier
            .size(24.dp)
            .background(Color(0xFF4B5563)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.MusicNote,
            contentDescription = null,
            tint = Color(0xFF9CA3AF),
            modifier = Modifier.size(12.dp),
        )
    }
}

@Composable
private fun FriendHexFallback(name: String) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .background(
                brush = androidx.compose.ui.graphics.Brush.linearGradient(
                    colors = listOf(Color(0xFFA78BFA), Color(0xFFF472B6)),
                    start = Offset.Zero,
                    end = Offset(48f, 48f),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.take(1).uppercase(),
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
        )
    }
}


/**
 * The Collection's Sync picker (header icon, empty tabs' "Sync now"): one row
 * per connected sync service (shared [com.parachord.shared.sync.collectionSyncChoices]),
 * each opening that service's "Configure what syncs" sheet. With nothing
 * connected it points to Settings › Sync.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SyncProviderPickerSheet(
    choices: List<CollectionSyncChoice>,
    loveRows: List<com.parachord.shared.loves.LoveSyncRow>,
    onLoveToggle: (com.parachord.shared.loves.LoveSyncRow, Boolean) -> Unit,
    onLoveOpen: (com.parachord.shared.loves.LoveSyncRow) -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onPick: (CollectionSyncChoice) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Text(
                CollectionSyncCopy.TITLE,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (choices.isEmpty()) CollectionSyncCopy.NONE_CONNECTED else CollectionSyncCopy.MESSAGE,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            if (choices.isEmpty()) {
                Button(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FillAccent, contentColor = Color.White),
                ) { Text(CollectionSyncCopy.OPEN_SETTINGS) }
            } else {
                choices.forEach { choice ->
                    ProviderPickerRow(choice = choice, onClick = { onPick(choice) })
                }
            }
            // Loves-only rows (#861 step 3, desktop's Sync menu): each love provider with
            // no library sync, its switch the plug-in's "Push loves to X"; the row opens
            // its settings. Signed out or not set up, it reads off and opens them instead.
            if (loveRows.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                loveRows.forEach { row -> LoveSyncPickerRow(row, onToggle = { onLoveToggle(row, it) }, onOpen = { onLoveOpen(row) }) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun LoveSyncPickerRow(
    row: com.parachord.shared.loves.LoveSyncRow,
    onToggle: (Boolean) -> Unit,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .hapticClickable(onClick = onOpen)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(serviceColor(row.id)),
        )
        Spacer(Modifier.width(12.dp))
        Text(row.menuLabel, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        row.trailing?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
        }
        Switch(
            checked = row.checked,
            onCheckedChange = onToggle,
            modifier = Modifier.semantics { contentDescription = row.toggleLabel },
        )
    }
}

@Composable
private fun ProviderPickerRow(
    choice: CollectionSyncChoice,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .hapticClickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(serviceColor(choice.providerId)),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(choice.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                choice.hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// Artist context menu is now the shared ArtistContextMenu from ui.components
// Album context menu is now the shared AlbumContextMenu from ui.components
