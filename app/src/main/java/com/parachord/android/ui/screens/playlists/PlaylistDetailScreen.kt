package com.parachord.android.ui.screens.playlists

import com.parachord.android.ui.components.playlistMosaicFallback
import com.parachord.shared.playlist.PlaylistOrigin
import com.parachord.android.ui.theme.FillAccent
import com.parachord.android.ui.theme.PurpleDark
import com.parachord.android.ui.theme.TextWarning
import com.parachord.android.ui.components.rememberPlayFromSource
import com.parachord.android.ui.components.ResolveWhileVisible
import com.parachord.shared.format.RelativeTime
import com.parachord.android.ui.components.ParachordIcon
import com.parachord.shared.ui.icons.AppIcon
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.parachord.shared.playlist.SyncLineAction
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import com.parachord.android.ui.components.HostedBadge
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import org.koin.androidx.compose.koinViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parachord.android.ui.components.AlbumArtCard
import com.parachord.android.ui.components.ContextMenuItem
import com.parachord.android.ui.components.ModalBg
import com.parachord.android.ui.components.ModalBgDarker
import com.parachord.android.ui.components.ModalDivider
import com.parachord.android.ui.components.ModalTextActive
import com.parachord.android.ui.components.ModalTextPrimary
import com.parachord.android.ui.components.TrackContextInfo
import com.parachord.android.ui.components.TrackContextMenuHost
import com.parachord.android.ui.components.TrackRow
import com.parachord.android.ui.components.rememberTrackContextMenuState
import com.parachord.shared.resolver.knownIds

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailScreen(
    onBack: () -> Unit,
    onNavigateToArtist: (String) -> Unit = {},
    onNavigateToAlbum: (albumTitle: String, artistName: String) -> Unit = { _, _ -> },
    onNavigateToEdit: () -> Unit = {},
    onOpenPluginSettings: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: PlaylistDetailViewModel = koinViewModel(),
    syncViewModel: com.parachord.android.ui.screens.sync.PlaylistSyncChannelsViewModel = koinViewModel(),
) {
    val playlist by viewModel.playlist.collectAsStateWithLifecycle()
    val mirrors by viewModel.mirrors.collectAsStateWithLifecycle()
    val pullProvider by viewModel.pullProvider.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val allPlaylists by viewModel.allPlaylists.collectAsStateWithLifecycle()
    val nowPlayingTitle by viewModel.nowPlayingTitle.collectAsStateWithLifecycle()
    val trackResolvers by viewModel.trackResolvers.collectAsStateWithLifecycle()
    val trackResolverConfidences by viewModel.trackResolverConfidences.collectAsStateWithLifecycle()
    val offlineProgress by viewModel.offlineProgress.collectAsStateWithLifecycle()

    // Re-check for remote updates every time the screen is displayed,
    // not just on ViewModel init (which doesn't re-run on back navigation).
    LaunchedEffect(Unit) {
        viewModel.checkForRemoteUpdate()
    }

    // Phase 6.5 — Decision D8: surface a toast when a sync-aware
    // delete returns Unsupported from a provider (e.g. Apple Music's
    // 401 on DELETE means the AM mirror persists; the user has to
    // remove it manually in the Music app).
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.toastEvents.collect { msg ->
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    val hasRemoteUpdate by viewModel.hasRemoteUpdate.collectAsStateWithLifecycle()
    val isPulling by viewModel.isPulling.collectAsStateWithLifecycle()
    val contextMenuState = rememberTrackContextMenuState()
    val sharePlaylist = com.parachord.android.share.rememberSharePlaylist()
    var showPlaylistMenu by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val duplicateCount by viewModel.duplicateCount.collectAsStateWithLifecycle()
    var showRemoveDuplicatesConfirm by remember { mutableStateOf(false) }
    var showSyncSheet by remember { mutableStateOf(false) }

    // Context menu host with Remove from Playlist support
    TrackContextMenuHost(
        state = contextMenuState,
        playlists = allPlaylists,
        onPlayNext = { viewModel.playNext(it) },
        onAddToQueue = { viewModel.addToQueue(it) },
        onAddToPlaylist = { targetPlaylist, track -> viewModel.addToPlaylist(targetPlaylist, track) },
        onNavigateToArtist = onNavigateToArtist,
        onNavigateToAlbum = onNavigateToAlbum,
        onToggleCollection = { track, isInCollection ->
            if (!isInCollection) viewModel.addToCollection(track)
        },
        onRemoveFromPlaylist = { _, position -> viewModel.removeFromPlaylist(position) },
    )

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    text = playlist?.name?.uppercase() ?: "PLAYLIST",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Light,
                        letterSpacing = 0.2.em,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            windowInsets = WindowInsets(0),
        )

        // Remote update banner — matches desktop's "Updated on Spotify" banner
        AnimatedVisibility(
            visible = hasRemoteUpdate || isPulling,
            enter = expandVertically(expandFrom = Alignment.Top),
            exit = shrinkVertically(shrinkTowards = Alignment.Top),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            listOf(FillAccent.copy(alpha = 0.15f), FillAccent.copy(alpha = 0.08f))
                        )
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    if (isPulling) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = FillAccent,
                        )
                    } else {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = null,
                            tint = FillAccent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = if (isPulling) "Updating…" else "Updated on Spotify",
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                if (!isPulling) {
                    Row {
                        Text(
                            text = "Pull",
                            color = FillAccent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable { viewModel.pullRemoteChanges() }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Dismiss",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .clickable { viewModel.dismissRemoteUpdate() },
                        )
                    }
                }
            }
        }

        // Duplicates banner: shows while the playlist holds later copies of a song
        // (shared PlaylistDuplicates). The action asks first, then keeps the first copies.
        AnimatedVisibility(
            visible = duplicateCount > 0,
            enter = expandVertically(expandFrom = Alignment.Top),
            exit = shrinkVertically(shrinkTowards = Alignment.Top),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FillAccent.copy(alpha = 0.10f))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = com.parachord.shared.playlist.PlaylistDuplicateCopy.banner(duplicateCount),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = com.parachord.shared.playlist.PlaylistDuplicateCopy.REMOVE,
                    color = FillAccent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable { showRemoveDuplicatesConfirm = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        if (showRemoveDuplicatesConfirm) {
            val count = duplicateCount
            AlertDialog(
                onDismissRequest = { showRemoveDuplicatesConfirm = false },
                title = { Text(com.parachord.shared.playlist.PlaylistDuplicateCopy.confirmTitle(count)) },
                text = {
                    Text(com.parachord.shared.playlist.PlaylistDuplicateCopy.confirmBody(playlist?.name ?: ""))
                },
                confirmButton = {
                    TextButton(onClick = {
                        showRemoveDuplicatesConfirm = false
                        viewModel.removeDuplicates()
                    }) { Text(com.parachord.shared.playlist.PlaylistDuplicateCopy.REMOVE) }
                },
                dismissButton = {
                    TextButton(onClick = { showRemoveDuplicatesConfirm = false }) {
                        Text(com.parachord.shared.playlist.PlaylistDuplicateCopy.CANCEL)
                    }
                },
            )
        }

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            // Header with artwork + play all button
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box {
                        if (!playlist?.artworkUrl.isNullOrBlank()) {
                            AlbumArtCard(
                                artworkUrl = playlist?.artworkUrl,
                                size = 160.dp,
                                cornerRadius = 8.dp,
                                elevation = 4.dp,
                                fallbackUrl = playlist?.id?.let { playlistMosaicFallback(it) },
                            )
                        } else {
                            PlaylistMosaic(
                                trackArtworkUrls = tracks.mapNotNull { it.trackArtworkUrl },
                                size = 160.dp,
                            )
                        }
                        // Hosted chip overlays the artwork's bottom-left corner
                        // so it's discoverable at a glance — matches how
                        // streaming apps tag "Live", "Mix", etc. on cover art.
                        if (playlist?.let { com.parachord.shared.playlist.isHostedXspf(it) } == true) {
                            HostedBadge(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(6.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = playlist?.name ?: "",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )

                    // Author and track count, then where it came from and
                    // where it syncs (shared PlaylistOrigin, desktop's page).
                    val metaParts = buildList {
                        playlist?.ownerName?.let { add("by $it") }
                        add("${tracks.size} tracks")
                    }
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PlaylistOrigin.pageLine(playlistId = playlist?.id.orEmpty(), sourceUrl = playlist?.sourceUrl, pullProvider = pullProvider)?.let { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // A link import: how it updates, and desktop's Auto-update menu
                    // (#898, shared playlistLinkPage): its switch, and Refresh now while on.
                    val linkPage by viewModel.linkPage.collectAsStateWithLifecycle()
                    val linkBusy by viewModel.linkBusy.collectAsStateWithLifecycle()
                    linkPage?.let { page ->
                        Text(
                            text = page.line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        var autoUpdateMenu by remember { mutableStateOf(false) }
                        Box {
                            // Secondary button (design system: outlined pill, primary text).
                            androidx.compose.material3.OutlinedButton(
                                onClick = { autoUpdateMenu = true },
                                shape = RoundedCornerShape(24.dp),
                                modifier = Modifier.semantics { stateDescription = page.description },
                            ) {
                                Text(page.buttonLabel(linkBusy), color = MaterialTheme.colorScheme.onSurface)
                                Spacer(modifier = Modifier.width(4.dp))
                                ParachordIcon(
                                    AppIcon.ChevronDown,
                                    contentDescription = null,
                                    size = 16.dp,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        // A bottom sheet, as the sync line's menus are (#898).
                        if (autoUpdateMenu) {
                            com.parachord.android.ui.components.MenuSheet(
                                heading = page.menuHeading,
                                onDismiss = { autoUpdateMenu = false },
                            ) {
                                page.menu(linkBusy).forEach { item ->
                                    com.parachord.android.ui.components.MenuSheetRow(
                                        label = item.label,
                                        enabled = item.enabled,
                                        onClick = {
                                            autoUpdateMenu = false
                                            viewModel.performLinkAction(item.action)
                                        },
                                        trailing = item.switchOn?.let { on ->
                                            {
                                                androidx.compose.material3.Switch(
                                                    checked = on,
                                                    onCheckedChange = null,
                                                    enabled = item.enabled,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Where it syncs (#898, desktop's sync line): the source, then its
                    // mirrors, joined by arrows; a menu for each service and for the row
                    // (stop syncing, sync to another, keep local only). It replaced the
                    // badges. Reloaded whenever the playlist or its mirrors change.
                    val syncLine by syncViewModel.syncLine.collectAsStateWithLifecycle()
                    val lineCtx = LocalContext.current
                    LaunchedEffect(playlist?.id, mirrors, pullProvider, playlist?.localOnly) {
                        playlist?.id?.let { syncViewModel.load(it) }
                    }
                    LaunchedEffect(Unit) {
                        syncViewModel.notices.collect { msg ->
                            android.widget.Toast.makeText(lineCtx, msg, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                    syncLine?.let { line ->
                        Spacer(modifier = Modifier.height(8.dp))
                        com.parachord.android.ui.components.PlaylistSyncLineRow(
                            model = line,
                            nameOf = { com.parachord.shared.playback.resolverDisplayName(it) },
                            onSelect = { item ->
                                when (item.action) {
                                    SyncLineAction.OPEN_PLUGIN -> item.providerId?.let(onOpenPluginSettings)
                                    SyncLineAction.STOP -> item.providerId?.let(syncViewModel::requestStop)
                                    SyncLineAction.START -> item.providerId?.let(syncViewModel::startSync)
                                    SyncLineAction.TOGGLE_LOCAL_ONLY -> syncViewModel.setLocalOnly(!line.paused)
                                    SyncLineAction.OPEN_PAGE -> item.url?.let { u ->
                                        runCatching { lineCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) }
                                    }
                                    SyncLineAction.NONE -> Unit
                                }
                            },
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }

                    // "Last updated" line. Uses `lastModified` (set on every
                    // content change — hosted-XSPF refresh, manual edit, or
                    // Spotify pull) rather than `updatedAt` (which tracks
                    // any row write including metadata-only touches).
                    playlist?.lastModified?.takeIf { it > 0 }?.let { ts ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Last updated: ${RelativeTime.ago(ts)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    if (tracks.isNotEmpty() || offlineProgress.enabled) {
                        // Button is centered horizontally on the screen; the
                        // offline toggle sits at the start and the overflow menu
                        // floats to the right edge so Play All stays centered.
                        Box(modifier = Modifier.fillMaxWidth()) {
                            IconButton(
                                onClick = { viewModel.setAvailableOffline(!offlineProgress.enabled) },
                                modifier = Modifier.align(Alignment.CenterStart),
                            ) {
                                if (offlineProgress.isSyncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    ParachordIcon(
                                        AppIcon.Download,
                                        contentDescription = if (offlineProgress.enabled) {
                                            com.parachord.shared.offline.OfflineCopy.REMOVE_OFFLINE
                                        } else {
                                            com.parachord.shared.offline.OfflineCopy.MAKE_AVAILABLE_OFFLINE
                                        },
                                        size = 20.dp,
                                        tint = if (offlineProgress.enabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                            Button(
                                onClick = { viewModel.playAll() },
                                enabled = tracks.isNotEmpty(),
                                shape = RoundedCornerShape(24.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FillAccent,
                                    contentColor = Color.White,
                                ),
                                modifier = Modifier.align(Alignment.Center),
                            ) {
                                Icon(
                                    Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Play All")
                            }
                            IconButton(
                                onClick = { showPlaylistMenu = true },
                                modifier = Modifier.align(Alignment.CenterEnd),
                            ) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = "More options",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (offlineProgress.enabled) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            ParachordIcon(
                                AppIcon.Download,
                                contentDescription = null,
                                size = 14.dp,
                                tint = if (offlineProgress.hasIssues) TextWarning else MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = com.parachord.shared.offline.OfflineCopy.playlistStatusLine(offlineProgress),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (offlineProgress.hasIssues) TextWarning else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (offlineProgress.hasIssues) {
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = com.parachord.shared.offline.OfflineCopy.RETRY_DOWNLOADS,
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .clickable { viewModel.retryOfflineDownloads() }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            // Track list
            itemsIndexed(tracks, key = { index, _ -> index }) { index, track ->
                ResolveWhileVisible("${track.playlistId}|${track.position}|${track.trackTitle}|${track.trackArtist}") {
                    viewModel.resolveVisible(track)
                }
                TrackRow(
                    title = track.trackTitle,
                    artist = track.trackArtist,
                    artworkUrl = track.trackArtworkUrl,
                    album = track.trackAlbum,
                    resolvers = trackResolvers["${track.trackTitle.lowercase().trim()}|${track.trackArtist.lowercase().trim()}"],
                    known = track.knownIds,
                    resolverConfidences = trackResolverConfidences["${track.trackTitle.lowercase().trim()}|${track.trackArtist.lowercase().trim()}"],
                    duration = track.trackDuration,
                    trackNumber = index + 1,
                    isPlaying = nowPlayingTitle == track.trackTitle,
                    onClick = { viewModel.playTrack(index) },
                    onPlaySource = rememberPlayFromSource()(track.trackTitle, track.trackArtist) { viewModel.playTrack(index) },
                    onLongClick = {
                        val entity = viewModel.trackEntityAt(index)
                        if (entity != null) {
                            contextMenuState.show(
                                TrackContextInfo(
                                    title = track.trackTitle,
                                    artist = track.trackArtist,
                                    album = track.trackAlbum,
                                    artworkUrl = track.trackArtworkUrl,
                                    duration = track.trackDuration,
                                    playlistId = track.playlistId,
                                    playlistPosition = track.position,
                                ),
                                entity,
                            )
                        }
                    },
                )
            }
        }

        if (showPlaylistMenu) {
            val pl = playlist
            if (pl != null) {
                PlaylistOptionsSheet(
                    playlistName = pl.name,
                    artworkUrl = pl.artworkUrl,
                    trackCount = tracks.size,
                    onDismiss = { showPlaylistMenu = false },
                    onEditPlaylist = {
                        showPlaylistMenu = false
                        onNavigateToEdit()
                    },
                    onQueuePlaylist = {
                        showPlaylistMenu = false
                        viewModel.queueAll()
                    },
                    onDeletePlaylist = {
                        showPlaylistMenu = false
                        showDeleteConfirm = true
                    },
                    // Detail screen has the full tracklist already in scope
                    // → use the rich smart-link variant (per-track service URLs)
                    // rather than the lite deeplink fallback.
                    onShare = { sharePlaylist(pl, tracks) },
                    onOpenSync = {
                        showPlaylistMenu = false
                        showSyncSheet = true
                    },
                    isOffline = offlineProgress.enabled,
                    onToggleOffline = {
                        showPlaylistMenu = false
                        viewModel.setAvailableOffline(!offlineProgress.enabled)
                    },
                )
            }
        }

        if (showSyncSheet) {
            val pl = playlist
            if (pl != null) {
                com.parachord.android.ui.components.PlaylistSyncChannelsSheet(
                    playlistId = pl.id,
                    playlistName = pl.name,
                    onDismiss = { showSyncSheet = false },
                )
            }
        }
        // The sync line's Stop syncing asks here; the sheet shows its own while it's open.
        if (!showSyncSheet) {
            playlist?.let { pl ->
                com.parachord.android.ui.components.StopSyncingDialogs(viewModel = syncViewModel, playlistName = pl.name)
            }
        }

        if (showDeleteConfirm) {
            playlist?.let { pl ->
                com.parachord.android.ui.components.DeletePlaylistDialog(
                    playlistId = pl.id,
                    playlistName = pl.name,
                    loadMirrors = viewModel::getDeletableMirrors,
                    onConfirm = { fromProviders ->
                        showDeleteConfirm = false
                        viewModel.deletePlaylist(fromProviders)
                        onBack()
                    },
                    onDismiss = { showDeleteConfirm = false },
                )
            }
        }
    }
}

@Composable
private fun PlaylistMosaic(
    trackArtworkUrls: List<String>,
    size: Dp,
) {
    val uniqueUrls = trackArtworkUrls.distinct().take(4)
    val halfSize = size / 2

    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(8.dp)),
    ) {
        if (uniqueUrls.size >= 4) {
            Column {
                Row {
                    AsyncImage(model = uniqueUrls[0], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(halfSize))
                    AsyncImage(model = uniqueUrls[1], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(halfSize))
                }
                Row {
                    AsyncImage(model = uniqueUrls[2], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(halfSize))
                    AsyncImage(model = uniqueUrls[3], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(halfSize))
                }
            }
        } else if (uniqueUrls.isNotEmpty()) {
            // Less than 4 unique artworks — just show the first one full size
            AsyncImage(model = uniqueUrls[0], contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            // No artwork at all — gray placeholder
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xFF2D2D2D)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.QueueMusic,
                    contentDescription = null,
                    tint = Color(0xFF6B7280),
                    modifier = Modifier.size(48.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistOptionsSheet(
    playlistName: String,
    artworkUrl: String?,
    trackCount: Int,
    onDismiss: () -> Unit,
    onEditPlaylist: () -> Unit,
    onQueuePlaylist: () -> Unit,
    onDeletePlaylist: () -> Unit,
    onShare: (() -> Unit)? = null,
    onOpenSync: (() -> Unit)? = null,
    isOffline: Boolean = false,
    onToggleOffline: (() -> Unit)? = null,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AlbumArtCard(
                    artworkUrl = artworkUrl,
                    size = 48.dp,
                    cornerRadius = 4.dp,
                    elevation = 1.dp,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = playlistName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = ModalTextActive,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$trackCount tracks",
                        fontSize = 13.sp,
                        color = ModalTextPrimary,
                    )
                }
            }

            HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 8.dp))

            ContextMenuItem(
                icon = Icons.Filled.Edit,
                label = "Edit Playlist",
                onClick = onEditPlaylist,
            )

            HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))

            ContextMenuItem(
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                label = "Queue Playlist",
                onClick = onQueuePlaylist,
            )

            if (onShare != null) {
                HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))
                ContextMenuItem(
                    icon = Icons.Filled.Share,
                    label = "Share",
                    onClick = { onShare(); onDismiss() },
                )
            }

            if (onToggleOffline != null) {
                HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleOffline() }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ParachordIcon(
                        AppIcon.Download,
                        contentDescription = null,
                        size = 22.dp,
                        tint = if (isOffline) PurpleDark else ModalTextPrimary,
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = if (isOffline) {
                            com.parachord.shared.offline.OfflineCopy.REMOVE_OFFLINE
                        } else {
                            com.parachord.shared.offline.OfflineCopy.MAKE_AVAILABLE_OFFLINE
                        },
                        fontSize = 15.sp,
                        color = ModalTextActive,
                    )
                }
            }

            if (onOpenSync != null) {
                HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))
                ContextMenuItem(
                    icon = Icons.Filled.Sync,
                    label = "Sync…",
                    onClick = { onOpenSync(); onDismiss() },
                )
            }

            HorizontalDivider(color = ModalDivider, modifier = Modifier.padding(vertical = 4.dp))

            ContextMenuItem(
                icon = Icons.Filled.Delete,
                label = "Delete Playlist",
                onClick = onDeletePlaylist,
            )
        }
    }
}

/**
 * "X ago" style relative-time formatter for the playlist detail header.
 * Mirrors the settings screen's sync-status formatter but kept local
 * to avoid dragging the helper across modules.
 */



