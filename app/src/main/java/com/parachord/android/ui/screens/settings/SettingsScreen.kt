package com.parachord.android.ui.screens.settings

import com.parachord.android.ui.theme.FillAccent
import com.parachord.android.ui.theme.serviceColor
import com.parachord.shared.api.auth.SoundCloudLoopback
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import com.parachord.android.ui.components.hapticClickable
import com.parachord.android.ui.components.rememberDragHaptics
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import org.koin.androidx.compose.koinViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parachord.android.BuildConfig
import com.parachord.android.diagnostics.DiagnosticLogExporter
import kotlinx.coroutines.launch
import com.parachord.android.data.scanner.ScanProgress
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.ui.components.ResolverIconSquare
import com.parachord.android.ui.components.ModalBg
import com.parachord.android.ui.components.ModalBgDarker
import com.parachord.android.ui.components.ModalTextActive
import com.parachord.android.ui.components.ModalTextPrimary
import com.parachord.android.ui.components.ModalScrim
import androidx.compose.material3.Slider
import com.parachord.android.ui.components.SettingsGroupLabel
import androidx.compose.ui.draw.alpha
import com.parachord.shared.playback.ResolverVolume
import com.parachord.shared.playback.drm.badgeIconName
import com.parachord.shared.playback.drm.settingsDescription
import com.parachord.shared.playback.drm.title
import com.parachord.android.ui.components.QualityLabelWithBadge
import com.parachord.android.ui.components.SwipeableTabLayout
import com.parachord.android.ui.screens.sync.ProviderSyncConfigSheet
import com.parachord.android.ui.screens.sync.SyncViewModel
import com.parachord.android.ui.theme.ParachordTheme
import com.parachord.android.ui.theme.Success
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// ── Plugin Data Model ──────────────────────────────────────────────

private data class PluginInfo(
    val id: String,
    val name: String,
    val resolverId: String, // its logo and colour come from the shared ServiceLogos / ServiceColors
    val bgColor: Color,
    val category: PluginCategory,
    val capabilities: List<String>,
    val description: String,
    /** The plugin's `settings.configurable` fields, in manifest order (Subsonic; plan parachord-mobile#664). */
    val configFields: List<com.parachord.shared.plugin.PluginManager.PluginConfigField> = emptyList(),
    /** The plugin needs its config set before it can answer. */
    val requiresAuth: Boolean = false,
    /** The loaded plugin behind this tile (capabilities, `signIn` / `signOut`); null before plugins load. */
    val shared: com.parachord.shared.plugin.PluginManager.PluginInfo? = null,
) {
    /** The shared plugin, or a stand-in from this tile's category before the plugins load. */
    val sharedInfo: com.parachord.shared.plugin.PluginManager.PluginInfo
        get() = shared ?: com.parachord.shared.plugin.PluginManager.PluginInfo(
            id = id, name = name, version = "",
            type = if (category == PluginCategory.RESOLVER) "" else "meta-service",
            capabilities = if (category == PluginCategory.RESOLVER) mapOf("resolve" to true) else emptyMap(),
        )
}

private enum class PluginCategory(val label: String) {
    RESOLVER("Content Resolvers"),
    META_SERVICE("Meta Services"),
    CONCERT_SERVICE("Concerts & Events"),
}

/**
 * Convert .axe plugin data from [PluginManager] into the UI's [PluginInfo].
 * Falls back to a hardcoded plugin list when the plugin system hasn't loaded yet.
 */
private fun buildPluginList(
    axePlugins: List<com.parachord.shared.plugin.PluginManager.PluginInfo>
): List<PluginInfo> {
    if (axePlugins.isEmpty()) return builtInPluginsFallback

    return axePlugins.map { axe ->
        val category = when {
            axe.capabilities["resolve"] == true -> PluginCategory.RESOLVER
            axe.capabilities["concerts"] == true -> PluginCategory.CONCERT_SERVICE
            else -> PluginCategory.META_SERVICE
        }
        val caps = axe.capabilities.filter { it.value }.keys.map { key ->
            key.replaceFirstChar { it.uppercase() }
        }
        PluginInfo(
            id = axe.id,
            name = axe.name,
            resolverId = axe.id,
            bgColor = parseColor(axe.color),
            category = category,
            capabilities = caps,
            description = "v${axe.version}",
            configFields = axe.configFields,
            requiresAuth = axe.requiresAuth,
            shared = axe,
        )
    }
}

/** Parse a hex color string from the .axe manifest (e.g., "#1DB954"). */
private fun parseColor(hex: String): Color =
    com.parachord.android.ui.theme.tokenColor(
        com.parachord.shared.ui.ServiceColors.parseHex(hex) ?: com.parachord.shared.ui.ServiceColors.DEFAULT,
    )

/** Hardcoded fallback used before the .axe plugin system initializes. */
private val builtInPluginsFallback = listOf(
    PluginInfo("spotify", "Spotify", "spotify", serviceColor("spotify"), PluginCategory.RESOLVER, listOf("Resolve", "Search", "Stream"), "Stream music from Spotify via Connect"),
    PluginInfo("soundcloud", "SoundCloud", "soundcloud", serviceColor("soundcloud"), PluginCategory.RESOLVER, listOf("Resolve", "Search", "Stream"), "Search and stream tracks from SoundCloud"),
    PluginInfo("applemusic", "Apple Music", "applemusic", serviceColor("applemusic"), PluginCategory.RESOLVER, listOf("Resolve", "Search", "Stream"), "Search and stream from Apple Music via MusicKit"),
    PluginInfo("localfiles", "Local Files", "localfiles", serviceColor("localfiles"), PluginCategory.RESOLVER, listOf("Resolve", "Browse", "Stream"), "Play music stored on your device"),
    PluginInfo("lastfm", "Last.fm", "lastfm", serviceColor("lastfm"), PluginCategory.META_SERVICE, listOf("Metadata", "Scrobble"), "Scrobbling, artist info, and recommendations"),
    PluginInfo("listenbrainz", "ListenBrainz", "listenbrainz", serviceColor("listenbrainz"), PluginCategory.META_SERVICE, listOf("Scrobble", "Stats"), "Open-source listening history and statistics"),
    PluginInfo("librefm", "Libre.fm", "librefm", serviceColor("librefm"), PluginCategory.META_SERVICE, listOf("Scrobble"), "Free and open music scrobbling service"),
    PluginInfo("discogs", "Discogs", "discogs", serviceColor("discogs"), PluginCategory.META_SERVICE, listOf("Metadata", "Bios"), "Artist bios and images from Discogs"),
    PluginInfo("wikipedia", "Wikipedia", "wikipedia", serviceColor("wikipedia"), PluginCategory.META_SERVICE, listOf("Metadata", "Bios"), "Encyclopedia-style artist bios via Wikidata"),
    PluginInfo("chatgpt", "ChatGPT", "chatgpt", serviceColor("chatgpt"), PluginCategory.META_SERVICE, listOf("AI DJ", "Chat"), "Generate playlists and chat with AI DJ using ChatGPT"),
    PluginInfo("claude", "Claude", "claude", serviceColor("claude"), PluginCategory.META_SERVICE, listOf("AI DJ", "Chat"), "Anthropic's Claude AI assistant"),
    PluginInfo("gemini", "Google Gemini", "gemini", serviceColor("gemini"), PluginCategory.META_SERVICE, listOf("AI DJ", "Chat"), "Generate playlists and chat with Google Gemini"),
    PluginInfo("ticketmaster", "Ticketmaster", "ticketmaster", serviceColor("ticketmaster"), PluginCategory.CONCERT_SERVICE, listOf("Concerts", "Events"), "Discover concerts and buy tickets"),
    PluginInfo("seatgeek", "SeatGeek", "seatgeek", serviceColor("seatgeek"), PluginCategory.CONCERT_SERVICE, listOf("Concerts", "Events"), "Find live events and tickets"),
)

// ── Settings Screen ────────────────────────────────────────────────

/** The page for a [com.parachord.shared.settings.SettingsTab] name; Plug-Ins for none or an unknown one. */
internal fun settingsTabIndex(tab: String?): Int = when (tab) {
    com.parachord.shared.settings.SettingsTab.SYNC -> 1
    com.parachord.shared.settings.SettingsTab.GENERAL -> 2
    com.parachord.shared.settings.SettingsTab.ABOUT -> 3
    com.parachord.shared.settings.SettingsTab.BACKUP -> 4
    else -> 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    /** A plugin to open the sheet for on arrival (`settings?plugin=<id>`), once. */
    initialPluginId: String? = null,
    /** A tab to open on arrival (`settings?tab=<name>`, a [com.parachord.shared.settings.SettingsTab] name). */
    initialTab: String? = null,
    /** One-shot request to open a plugin's sheet while Settings is already mounted (e.g. AAOS). */
    requestedPluginId: String? = null,
    onRequestedPluginHandled: () -> Unit = {},
    /** One-shot request to switch tabs while Settings is already mounted (e.g. AAOS). */
    requestedTab: Int? = null,
    onRequestedTabHandled: () -> Unit = {},
    /** Optional Back action in the TopAppBar (used on AAOS to return to Media Center). */
    onBack: (() -> Unit)? = null,
    viewModel: SettingsViewModel = koinViewModel(),
) {
    // Cleared once its sheet opens, so swiping back to Plug-Ins doesn't reopen it.
    var pendingPluginId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialPluginId) }
    // A plug-in sheet's quality line opens General's Playback Quality, and external
    // requests (AAOS snackbar actions / Apple Music sign-in) can jump tabs too.
    var tabRequest by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(requestedPluginId) {
        val id = requestedPluginId ?: return@LaunchedEffect
        pendingPluginId = id
        tabRequest = 0
        onRequestedPluginHandled()
    }
    LaunchedEffect(requestedTab) {
        val tab = requestedTab ?: return@LaunchedEffect
        tabRequest = tab
        onRequestedTabHandled()
    }
    // Surface one-shot Settings messages (e.g. a failed Apple Music connect).
    // Without this, a failed Connect leaves the user staring at an unchanged
    // screen with no idea anything happened.
    val toastContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.toastEvents.collect { message ->
            android.widget.Toast
                .makeText(toastContext, message, android.widget.Toast.LENGTH_SHORT)
                .show()
        }
    }

    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val scrobbling by viewModel.scrobblingEnabled.collectAsStateWithLifecycle()
    val spotifyConnected by viewModel.spotifyConnected.collectAsStateWithLifecycle()
    val hasPreferredSpotifyDevice by viewModel.hasPreferredSpotifyDevice.collectAsStateWithLifecycle()
    val lastFmConnected by viewModel.lastFmConnected.collectAsStateWithLifecycle()
    val listenBrainzConnected by viewModel.listenBrainzConnected.collectAsStateWithLifecycle()
    val libreFmConnected by viewModel.libreFmConnected.collectAsStateWithLifecycle()
    val soundCloudConnected by viewModel.soundCloudConnected.collectAsStateWithLifecycle()
    val soundCloudCredentialsSaved by viewModel.soundCloudCredentialsSaved.collectAsStateWithLifecycle()
    val appleMusicDeveloperToken by viewModel.appleMusicDeveloperToken.collectAsStateWithLifecycle()
    val appleMusicConfigured by viewModel.appleMusicConfigured.collectAsStateWithLifecycle()
    val appleMusicAuthorized by viewModel.appleMusicAuthorized.collectAsStateWithLifecycle()
    val appleMusicSyncEnabled by viewModel.appleMusicSyncEnabled.collectAsStateWithLifecycle()
    val listenBrainzSyncEnabled by viewModel.listenBrainzSyncEnabled.collectAsStateWithLifecycle()
    val appleMusicConnecting by viewModel.appleMusicConnecting.collectAsStateWithLifecycle()
    val persistQueue by viewModel.persistQueue.collectAsStateWithLifecycle()
    val carHomeTileTap by viewModel.carHomeTileTap.collectAsStateWithLifecycle()
    val carVoiceAiIntent by viewModel.carVoiceAiIntent.collectAsStateWithLifecycle()
    val playbackQuality by viewModel.playbackQuality.collectAsStateWithLifecycle()
    val playbackAbr by viewModel.playbackAbr.collectAsStateWithLifecycle()
    val playbackSpatial by viewModel.playbackSpatial.collectAsStateWithLifecycle()
    val playbackQualityCopy by viewModel.playbackQualityCopy.collectAsStateWithLifecycle()
    val selectedStorageLocation by viewModel.selectedStorageLocation.collectAsStateWithLifecycle()
    val internalStorageVolume by viewModel.internalStorageVolume.collectAsStateWithLifecycle()
    val sdCardStorageVolume by viewModel.sdCardStorageVolume.collectAsStateWithLifecycle()
    val storageMigrationState by viewModel.storageMigrationState.collectAsStateWithLifecycle()
    val pendingStorageSwitch by viewModel.pendingStorageSwitch.collectAsStateWithLifecycle()
    LaunchedEffect(storageMigrationState) {
        val message = viewModel.consumeStorageMigrationFeedback(storageMigrationState)
        if (message != null) {
            android.widget.Toast
                .makeText(toastContext, message, android.widget.Toast.LENGTH_SHORT)
                .show()
        }
    }
    val streamCacheEnabled by viewModel.streamCacheEnabled.collectAsStateWithLifecycle()
    val streamCacheMaxBytes by viewModel.streamCacheMaxBytes.collectAsStateWithLifecycle()
    val streamCacheUsageBytes by viewModel.streamCacheUsageBytes.collectAsStateWithLifecycle()
    val offlineWifiOnly by viewModel.offlineWifiOnly.collectAsStateWithLifecycle()
    val preferDownloadedOverPriority by viewModel.preferDownloadedOverPriority.collectAsStateWithLifecycle()
    val offlineStorageBytes by viewModel.offlineStorageBytes.collectAsStateWithLifecycle()
    val offlineDownloadedTrackCount by viewModel.offlineDownloadedTrackCount.collectAsStateWithLifecycle()
    val offlinePlaylistCount by viewModel.offlinePlaylistCount.collectAsStateWithLifecycle()
    val libreFmAuthError by viewModel.libreFmAuthError.collectAsStateWithLifecycle()
    val listenBrainzAuthError by viewModel.listenBrainzAuthError.collectAsStateWithLifecycle()
    val lastFmStatusLine by viewModel.lastFmStatusLine.collectAsStateWithLifecycle()
    val lastFmOffersSignIn by viewModel.lastFmOffersSignIn.collectAsStateWithLifecycle()
    val listenBrainzStatusLine by viewModel.listenBrainzStatusLine.collectAsStateWithLifecycle()
    val disabledMetaProviders by viewModel.disabledMetaProviders.collectAsStateWithLifecycle()
    val resolverOrder by viewModel.resolverOrder.collectAsStateWithLifecycle()
    val resolverVolumeOffsets by viewModel.resolverVolumeOffsets.collectAsStateWithLifecycle()
    val chatGptConnected by viewModel.chatGptConnected.collectAsStateWithLifecycle()
    val claudeConnected by viewModel.claudeConnected.collectAsStateWithLifecycle()
    val geminiConnected by viewModel.geminiConnected.collectAsStateWithLifecycle()
    val sendListeningHistory by viewModel.sendListeningHistory.collectAsStateWithLifecycle()
    val scanProgress by viewModel.scanProgress.collectAsStateWithLifecycle()
    val ticketmasterConnected by viewModel.ticketmasterConnected.collectAsStateWithLifecycle()
    val seatGeekConnected by viewModel.seatGeekConnected.collectAsStateWithLifecycle()

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    text = "SETTINGS",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Light,
                        letterSpacing = 0.2.em,
                    ),
                )
            },
            navigationIcon = {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                }
            },
            windowInsets = WindowInsets(0),
        )

        // Volume Normalization rows (General tab): enabled, connected resolver
        // plug-ins in the user's resolver order, as the Plug-Ins tab's priority list.
        val axePluginsForVolume by viewModel.loadedPlugins.collectAsStateWithLifecycle()
        val disabledPluginsForVolume by viewModel.disabledPlugins.collectAsStateWithLifecycle()
        val activeResolversForVolume by viewModel.activeResolvers.collectAsStateWithLifecycle()
        val notPlayingForVolume by viewModel.notPlayingResolvers.collectAsStateWithLifecycle()
        val spotifyClientIdForVolume by viewModel.spotifyClientId.collectAsStateWithLifecycle()
        val volumeRows = remember(
            axePluginsForVolume, disabledPluginsForVolume, activeResolversForVolume, notPlayingForVolume,
            resolverOrder, spotifyConnected, spotifyClientIdForVolume, soundCloudConnected,
            appleMusicConfigured, appleMusicAuthorized,
        ) {
            val resolvers = buildPluginList(axePluginsForVolume).filter { it.category == PluginCategory.RESOLVER }
            fun connected(p: PluginInfo): Boolean = p.id !in disabledPluginsForVolume && when (p.id) {
                "spotify" -> spotifyConnected && spotifyClientIdForVolume.isNotBlank()
                "soundcloud" -> soundCloudConnected
                "applemusic" -> appleMusicConfigured && appleMusicAuthorized
                "local-files", "localfiles", "bandcamp" -> true
                else -> axePluginsForVolume.any { it.id == p.id }
            }
            val on = resolvers.filter {
                connected(it) && (activeResolversForVolume.isEmpty() || it.resolverId in activeResolversForVolume) &&
                    it.resolverId !in notPlayingForVolume
            }
            val rank = { id: String -> resolverOrder.indexOf(id).let { i -> if (i < 0) Int.MAX_VALUE else i } }
            on.sortedBy { rank(it.resolverId) }.map { VolumeRow(it.resolverId, it.name, it.shared?.capabilities) }
        }

        SwipeableTabLayout(
            tabs = listOf("Plug-Ins", "Sync", "General", "About", "Backup"),
            initialPage = settingsTabIndex(initialTab),
            requestedPage = tabRequest,
            onPageRequestHandled = { tabRequest = null },
        ) { page ->
            when (page) {
                0 -> PlugInsTab(
                    onOpenPlaybackQuality = { tabRequest = settingsTabIndex(com.parachord.shared.settings.SettingsTab.GENERAL) },
                    initialPluginId = pendingPluginId,
                    onInitialPluginOpened = { pendingPluginId = null },
                    spotifyConnected = spotifyConnected,
                    hasPreferredSpotifyDevice = hasPreferredSpotifyDevice,
                    onClearPreferredSpotifyDevice = { viewModel.clearPreferredSpotifyDevice() },
                    lastFmConnected = lastFmConnected,
                    listenBrainzConnected = listenBrainzConnected,
                    libreFmConnected = libreFmConnected,
                    soundCloudConnected = soundCloudConnected,
                    resolverOrder = resolverOrder,
                    onResolverOrderChanged = { viewModel.setResolverOrder(it) },
                    onSpotifyToggle = {
                        if (spotifyConnected) viewModel.disconnectSpotify()
                        else viewModel.connectSpotify()
                    },
                    onLastFmToggle = {
                        if (lastFmConnected) viewModel.disconnectLastFm()
                        else viewModel.connectLastFm(BuildConfig.LASTFM_API_KEY)
                    },
                    soundCloudCredentialsSaved = soundCloudCredentialsSaved,
                    onSoundCloudSaveCredentials = { id, secret -> viewModel.saveSoundCloudCredentials(id, secret) },
                    onSoundCloudConnect = { viewModel.connectSoundCloud() },
                    onSoundCloudDisconnect = { viewModel.disconnectSoundCloud() },
                    onSoundCloudClearCredentials = { viewModel.clearSoundCloudCredentials() },
                    appleMusicHasToken = appleMusicDeveloperToken != null,
                    appleMusicConfigured = appleMusicConfigured,
                    appleMusicAuthorized = appleMusicAuthorized,
                    appleMusicConnecting = appleMusicConnecting,
                    onAppleMusicSaveToken = { viewModel.setAppleMusicDeveloperToken(it) },
                    onAppleMusicSaveStorefront = { viewModel.setAppleMusicStorefront(it) },
                    onAppleMusicAuthorize = { viewModel.connectAppleMusic() },
                    onAppleMusicDisconnect = { viewModel.disconnectAppleMusic() },
                    onListenBrainzTokenSubmit = { viewModel.setListenBrainzToken(it) },
                    onListenBrainzDisconnect = { viewModel.disconnectListenBrainz() },
                    listenBrainzAuthError = listenBrainzAuthError,
                    lastFmStatusLine = lastFmStatusLine,
                    lastFmOffersSignIn = lastFmOffersSignIn,
                    onLastFmSignInAgain = { viewModel.connectLastFm(BuildConfig.LASTFM_API_KEY) },
                    listenBrainzStatusLine = listenBrainzStatusLine,
                    onLibreFmConnect = { user, pass -> viewModel.connectLibreFm(user, pass) },
                    onLibreFmDisconnect = { viewModel.disconnectLibreFm() },
                    libreFmAuthError = libreFmAuthError,
                    scrobbling = scrobbling,
                    onScrobblingChanged = { viewModel.setScrobbling(it) },
                    disabledMetaProviders = disabledMetaProviders,
                    onMetaProviderToggle = { name, enabled ->
                        viewModel.setMetaProviderEnabled(name, enabled)
                    },
                    chatGptConnected = chatGptConnected,
                    claudeConnected = claudeConnected,
                    geminiConnected = geminiConnected,
                    onSaveAiConfig = { providerId, apiKey, model ->
                        viewModel.saveAiProviderConfig(providerId, apiKey, model)
                    },
                    onSaveAiModel = { providerId, model ->
                        viewModel.saveAiModel(providerId, model)
                    },
                    getAiModel = { viewModel.getAiModel(it) },
                    onClearAiProvider = { viewModel.clearAiProvider(it) },
                    scanProgress = scanProgress,
                    onScanLocalFiles = { viewModel.scanLocalFiles() },
                    ticketmasterConnected = ticketmasterConnected,
                    seatGeekConnected = seatGeekConnected,
                    onTicketmasterApiKeySubmit = { viewModel.setTicketmasterApiKey(it) },
                    onTicketmasterDisconnect = { viewModel.clearTicketmasterApiKey() },
                    onSeatGeekClientIdSubmit = { viewModel.setSeatGeekClientId(it) },
                    onSeatGeekDisconnect = { viewModel.clearSeatGeekClientId() },
                )
                1 -> SyncTab(
                    spotifyConnected = spotifyConnected,
                    appleMusicAuthorized = appleMusicAuthorized,
                    appleMusicSyncEnabled = appleMusicSyncEnabled,
                    onSetAppleMusicSyncEnabled = { viewModel.setAppleMusicSyncEnabled(it) },
                    listenBrainzConnected = listenBrainzConnected,
                    listenBrainzSyncEnabled = listenBrainzSyncEnabled,
                    onSetListenBrainzSyncEnabled = { viewModel.setListenBrainzSyncEnabled(it) },
                )
                2 -> GeneralTab(
                    themeMode = themeMode,
                    onThemeModeChanged = { viewModel.setThemeMode(it) },
                    persistQueue = persistQueue,
                    onPersistQueueChanged = { viewModel.setPersistQueue(it) },
                    playbackQuality = playbackQuality,
                    onPlaybackQualityChanged = { viewModel.setPlaybackQuality(it) },
                    playbackAbr = playbackAbr,
                    onPlaybackAbrChanged = { viewModel.setPlaybackAbr(it) },
                    playbackSpatial = playbackSpatial,
                    onPlaybackSpatialChanged = { viewModel.setPlaybackSpatial(it) },
                    playbackQualityCopy = playbackQualityCopy,
                    audioCapabilities = viewModel.audioCapabilities,
                    selectedStorageLocation = selectedStorageLocation,
                    internalStorageVolume = internalStorageVolume,
                    sdCardStorageVolume = sdCardStorageVolume,
                    storageMigrationState = storageMigrationState,
                    pendingStorageSwitch = pendingStorageSwitch,
                    onRefreshStorageVolumes = { viewModel.refreshStorageVolumes() },
                    onSelectStorageLocation = { viewModel.requestStorageLocationSwitch(it) },
                    onConfirmStorageLocationSwitch = { viewModel.confirmStorageLocationSwitch(it) },
                    onDismissStorageSwitchPrompt = { viewModel.dismissStorageSwitchPrompt() },
                    streamCacheEnabled = streamCacheEnabled,
                    onStreamCacheEnabledChanged = { viewModel.setStreamCacheEnabled(it) },
                    streamCacheMaxBytes = streamCacheMaxBytes,
                    onStreamCacheMaxBytesChanged = { viewModel.setStreamCacheMaxBytes(it) },
                    streamCacheUsageBytes = streamCacheUsageBytes,
                    onClearStreamCache = { viewModel.clearStreamCache() },
                    onRefreshStreamCacheUsage = { viewModel.refreshStreamCacheUsage() },
                    offlineWifiOnly = offlineWifiOnly,
                    onOfflineWifiOnlyChanged = { viewModel.setOfflineWifiOnly(it) },
                    preferDownloadedOverPriority = preferDownloadedOverPriority,
                    onPreferDownloadedOverPriorityChanged = { viewModel.setPreferDownloadedOverPriority(it) },
                    offlineStorageBytes = offlineStorageBytes,
                    offlineDownloadedTrackCount = offlineDownloadedTrackCount,
                    offlinePlaylistCount = offlinePlaylistCount,
                    onClearAllOfflineDownloads = { viewModel.clearAllOfflineDownloads() },
                    volumeRows = volumeRows,
                    resolverVolumeOffsets = resolverVolumeOffsets,
                    onResolverVolumeOffsetChanged = viewModel::setResolverVolumeOffset,
                    carHomeTileTap = carHomeTileTap,
                    onCarHomeTileTapChanged = { viewModel.setCarHomeTileTap(it) },
                    carVoiceAiIntent = carVoiceAiIntent,
                    onCarVoiceAiIntentChanged = { viewModel.setCarVoiceAiIntent(it) },
                )
                3 -> AboutTab()
                4 -> BackupTab()
            }
        }
    }
}

/** One Volume Normalization row: the plug-in and what it declares (decides if its slider works). */
private data class VolumeRow(val id: String, val name: String, val capabilities: Map<String, Boolean>?)

// ── Plug-Ins Tab ───────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PlugInsTab(
    onOpenPlaybackQuality: () -> Unit = {},
    initialPluginId: String? = null,
    onInitialPluginOpened: () -> Unit = {},
    spotifyConnected: Boolean,
    hasPreferredSpotifyDevice: Boolean = false,
    onClearPreferredSpotifyDevice: () -> Unit = {},
    lastFmConnected: Boolean,
    listenBrainzConnected: Boolean,
    libreFmConnected: Boolean,
    soundCloudConnected: Boolean,
    onSpotifyToggle: () -> Unit,
    onLastFmToggle: () -> Unit,
    resolverOrder: List<String> = emptyList(),
    onResolverOrderChanged: (List<String>) -> Unit = {},
    soundCloudCredentialsSaved: Boolean = false,
    onSoundCloudSaveCredentials: (String, String) -> Unit = { _, _ -> },
    onSoundCloudConnect: () -> Unit = {},
    onSoundCloudDisconnect: () -> Unit = {},
    onSoundCloudClearCredentials: () -> Unit = {},
    appleMusicHasToken: Boolean = false,
    appleMusicConfigured: Boolean = false,
    appleMusicAuthorized: Boolean = false,
    appleMusicConnecting: Boolean = false,
    onAppleMusicSaveToken: (String) -> Unit = {},
    onAppleMusicSaveStorefront: (String) -> Unit = {},
    onAppleMusicAuthorize: () -> Unit = {},
    onAppleMusicDisconnect: () -> Unit = {},
    onListenBrainzTokenSubmit: (String) -> Unit,
    onListenBrainzDisconnect: () -> Unit,
    listenBrainzAuthError: String?,
    lastFmStatusLine: String?,
    lastFmOffersSignIn: Boolean,
    onLastFmSignInAgain: () -> Unit,
    listenBrainzStatusLine: String?,
    onLibreFmConnect: (String, String) -> Unit,
    onLibreFmDisconnect: () -> Unit,
    libreFmAuthError: String?,
    scrobbling: Boolean,
    onScrobblingChanged: (Boolean) -> Unit,
    disabledMetaProviders: Set<String> = emptySet(),
    onMetaProviderToggle: (String, Boolean) -> Unit = { _, _ -> },
    chatGptConnected: Boolean = false,
    claudeConnected: Boolean = false,
    geminiConnected: Boolean = false,
    onSaveAiConfig: (String, String, String) -> Unit = { _, _, _ -> },
    onSaveAiModel: (String, String) -> Unit = { _, _ -> },
    getAiModel: (String) -> StateFlow<String> = { MutableStateFlow("") },
    onClearAiProvider: (String) -> Unit = {},
    scanProgress: ScanProgress = ScanProgress(),
    onScanLocalFiles: () -> Unit = {},
    ticketmasterConnected: Boolean = false,
    seatGeekConnected: Boolean = false,
    onTicketmasterApiKeySubmit: (String) -> Unit = {},
    onTicketmasterDisconnect: () -> Unit = {},
    onSeatGeekClientIdSubmit: (String) -> Unit = {},
    onSeatGeekDisconnect: () -> Unit = {},
    onBandsintownApiKeySubmit: (String) -> Unit = {},
    onBandsintownDisconnect: () -> Unit = {},
    onSongkickApiKeySubmit: (String) -> Unit = {},
    onSongkickDisconnect: () -> Unit = {},
) {
    var selectedPlugin by remember { mutableStateOf<PluginInfo?>(null) }

    // Build plugin list from .axe plugins (dynamic) with hardcoded fallback
    val settingsViewModel: SettingsViewModel = koinViewModel()
    val axePlugins by settingsViewModel.loadedPlugins.collectAsStateWithLifecycle()
    val disabledPlugins by settingsViewModel.disabledPlugins.collectAsStateWithLifecycle()
    // #213: per-resolver enable/disable (independent of connection). Empty = all on.
    val activeResolvers by settingsViewModel.activeResolvers.collectAsStateWithLifecycle()
    // Plugin configurable fields (Subsonic; plan parachord-mobile#664): values
    // for the open sheet, its configured state, and Test connection results.
    val pluginConfigValues by settingsViewModel.pluginConfigValues.collectAsStateWithLifecycle()
    val pluginConfigured by settingsViewModel.pluginConfigured.collectAsStateWithLifecycle()
    val pluginConnectionTests by settingsViewModel.pluginConnectionTests.collectAsStateWithLifecycle()
    val pluginSwitchRows by settingsViewModel.pluginSwitchRows.collectAsStateWithLifecycle()
    LaunchedEffect(selectedPlugin?.id) {
        selectedPlugin?.id?.takeIf { it.isNotEmpty() }?.let {
            settingsViewModel.loadPluginConfig(it)
            // #398: a chat/generate meta-service's own on switch. Its model list
            // is asked for by the field editor, which is the only thing that shows one.
            settingsViewModel.loadPluginAiEnabled(it)
        }
    }
    val pluginAiEnabled by settingsViewModel.pluginAiEnabled.collectAsStateWithLifecycle()
    val pluginModels by settingsViewModel.pluginModels.collectAsStateWithLifecycle()
    // The "Set up" tile state needs the configured answers before any sheet opens.
    LaunchedEffect(axePlugins) {
        settingsViewModel.refreshPluginConfiguredStates()
    }
    // BYO Spotify Client ID + its Connect error, sourced from the local VM
    // reference (like lovePushEnabled below) — no prop threading needed.
    val spotifyClientId by settingsViewModel.spotifyClientId.collectAsStateWithLifecycle()
    val spotifyError by settingsViewModel.spotifyError.collectAsStateWithLifecycle()
    val soundCloudError by settingsViewModel.soundCloudSignInError.collectAsStateWithLifecycle()
    fun isResolverEnabled(id: String): Boolean = activeResolvers.isEmpty() || id in activeResolvers
    val allPlugins = remember(axePlugins) { buildPluginList(axePlugins) }

    // The plug-in switches and the status-capable plugins' replies (#707).
    val playbackOff by settingsViewModel.playbackOffResolvers.collectAsStateWithLifecycle()
    val metadataOff by settingsViewModel.metadataOffResolvers.collectAsStateWithLifecycle()
    val recommendationsOff by settingsViewModel.recommendationsOffResolvers.collectAsStateWithLifecycle()
    val libraryOff by settingsViewModel.libraryOffResolvers.collectAsStateWithLifecycle()
    val offlineOff by settingsViewModel.offlineOffResolvers.collectAsStateWithLifecycle()
    val pluginStatuses by settingsViewModel.pluginStatuses.collectAsStateWithLifecycle()
    val pluginAccounts by settingsViewModel.pluginAccounts.collectAsStateWithLifecycle()
    val playbackLimits by settingsViewModel.playbackLimits.collectAsStateWithLifecycle()
    val notPlaying by settingsViewModel.notPlayingResolvers.collectAsStateWithLifecycle()
    val pluginSessionBusy by settingsViewModel.pluginSessionBusy.collectAsStateWithLifecycle()
    val playbackQualitySettings by settingsViewModel.playbackQualitySettings.collectAsStateWithLifecycle()
    val sessionContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        settingsViewModel.refreshPluginStatus()
        settingsViewModel.pluginSessionMessages.collect { message ->
            android.widget.Toast.makeText(sessionContext, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(selectedPlugin?.id) {
        val open = selectedPlugin ?: return@LaunchedEffect
        if (open.shared?.capabilities?.get("status") == true) settingsViewModel.refreshPluginStatus(open.id)
    }

    val resolverPlugins = allPlugins.filter { it.category == PluginCategory.RESOLVER }
    val metaServices = allPlugins.filter { it.category == PluginCategory.META_SERVICE }
    val concertServices = allPlugins.filter { it.category == PluginCategory.CONCERT_SERVICE }

    // Lookup can be by id or resolverId
    fun findPlugin(key: String): PluginInfo? =
        allPlugins.find { it.id == key || it.resolverId == key }

    // Open the plugin a link asked for, once it's in the list.
    LaunchedEffect(initialPluginId, allPlugins) {
        val id = initialPluginId ?: return@LaunchedEffect
        findPlugin(id)?.let {
            selectedPlugin = it
            onInitialPluginOpened()
        }
    }

    fun isConnected(key: String): Boolean {
        val plugin = findPlugin(key)
        val id = plugin?.id ?: key

        // Check user-disabled plugins first — overrides everything
        if (id in disabledPlugins) return false

        return when (id) {
            // A stale token alone isn't a usable connection without the BYO
            // Client ID — both are required (mirrors iOS isConnected).
            "spotify" -> spotifyConnected && spotifyClientId.isNotBlank()
            "soundcloud" -> soundCloudConnected
            "applemusic" -> appleMusicConfigured && appleMusicAuthorized
            "lastfm" -> lastFmConnected
            "listenbrainz" -> listenBrainzConnected
            "librefm" -> libreFmConnected
            "local-files", "localfiles" -> true
            "discogs" -> id !in disabledMetaProviders
            "wikipedia" -> id !in disabledMetaProviders
            "chatgpt" -> chatGptConnected
            "claude" -> claudeConnected
            "gemini" -> geminiConnected
            "ticketmaster" -> ticketmasterConnected
            "seatgeek" -> seatGeekConnected
            // .axe plugins without auth — enabled by default
            "bandcamp" -> true
            // .axe plugins that need config — disabled until configured
            // Bandsintown/Songkick — connected when API key is stored
            "bandsintown", "songkick" -> {
                val hasKey = settingsViewModel.hasPluginApiKey(id)
                hasKey
            }
            // YouTube and Ollama are filtered out by PluginManager (mobile: false)
            else -> {
                // Unknown .axe plugin — default to enabled if we know about it
                axePlugins.any { it.id == id }
            }
        }
    }

    // Split resolvers three ways (#213):
    //  • enabled     — connected AND user-enabled → draggable priority list
    //  • off         — connected but user-DISABLED → "Disabled" section (toggle back on)
    //  • unconnected — no credentials yet → "Not connected" section
    // resolverOrder uses resolverId values (e.g. "localfiles", "spotify").
    // A connected resolver the saved order doesn't know (a plugin added after
    // the order was last written — subsonic) must not fall through both the
    // enabled list and the not-connected one: append it (plan #664).
    // On but signed out (#782, desktop parachord#1615): the tile reads as off,
    // says "Sign in", sits with the unnumbered ones and isn't draggable. It
    // stays in the active list (display only); no verdict never counts.
    fun signedOut(id: String): Boolean {
        val pluginId = findPlugin(id)?.id ?: id
        return pluginId !in disabledPlugins &&
            com.parachord.shared.plugin.pluginSignedOut(pluginId, isResolverEnabled(id), pluginAccounts)
    }
    fun onTile(id: String): Boolean = (isConnected(id) || signedOut(id)) && isResolverEnabled(id)
    val savedOrderMissing = resolverPlugins
        .filter { it.resolverId !in resolverOrder && onTile(it.resolverId) }
        .map { it.resolverId }
    val onResolverIds = (resolverOrder + savedOrderMissing).filter { id ->
        val plugin = findPlugin(id)
        plugin != null && plugin.category == PluginCategory.RESOLVER && onTile(id)
    }
    // A plug-in that's on but doesn't play (a plan limit, or "Play from" off;
    // #707) or is signed out sits with the unnumbered tiles, keeping its saved
    // slot; the playing ones number 1, 2, … with no gap (shared pluginTileOrder).
    val tileOrder = com.parachord.shared.plugin.pluginTileOrder(
        onResolverIds,
        notPlaying,
        // Keyed by the tiles' own ids (resolver ids), as the order is.
        onResolverIds.filter { signedOut(it) }.associateWith { false },
    )
    val enabledResolverIds = tileOrder.numbered
    val notPlayingResolverPlugins = tileOrder.unnumbered.mapNotNull { findPlugin(it) }
    // Connected but turned off by the user — distinct from "not connected".
    val offResolverPlugins = resolverPlugins.filter {
        isConnected(it.resolverId) && !isResolverEnabled(it.resolverId)
    }
    // Easiest-to-set-up first (Spotify), in the canonical resolver order (#400).
    val disabledResolverPlugins = resolverPlugins.filter { !isConnected(it.resolverId) && !onTile(it.resolverId) }
        .sortedBy { p ->
            com.parachord.shared.resolver.ResolverScoring.CANONICAL_RESOLVER_ORDER.indexOf(p.resolverId).let { if (it < 0) Int.MAX_VALUE else it }
        }

    // Mutable state for drag-to-reorder (synced from persisted order)
    val orderedEnabled = remember(enabledResolverIds) {
        mutableStateListOf(*enabledResolverIds.toTypedArray())
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        // Content Resolvers section — enabled (draggable)
        item { SettingsGroupLabel("Content Resolvers") }
        if (orderedEnabled.isNotEmpty()) {
            item {
                Text(
                    text = "Drag to reorder playback priority",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            item {
                DraggableResolverRow(
                    resolverOrder = orderedEnabled,
                    findPlugin = ::findPlugin,
                    isConnected = ::isConnected,
                    onReorder = { from, to ->
                        val item = orderedEnabled.removeAt(from)
                        orderedEnabled.add(to, item)
                        // Persist: the others keep their places beside the
                        // ones they followed (desktop's rememberOrder), not
                        // appended to the end.
                        settingsViewModel.reorderResolvers(orderedEnabled.toList())
                    },
                    onPluginClick = { id -> findPlugin(id)?.let { selectedPlugin = it } },
                    statusLabelFor = { id -> com.parachord.shared.plugin.tileStatus(playbackLimits, id, playbackOff).statusLabel },
                )
            }
        }

        // On but not playing (#707): unnumbered, full colour, with the plan's
        // label or "Search and links only" (desktop's tileStatus).
        if (notPlayingResolverPlugins.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(12.dp))
                androidx.compose.foundation.layout.FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    notPlayingResolverPlugins.forEach { plugin ->
                        // Signed out: greyed, no Enabled check, "Sign in" in the
                        // warning colour; it still opens its sheet.
                        val signInNeeded = signedOut(plugin.resolverId)
                        val status = com.parachord.shared.plugin.tileStatus(playbackLimits, plugin.id, playbackOff)
                        PluginTile(
                            plugin = plugin,
                            isConnected = !signInNeeded,
                            priorityNumber = null,
                            onClick = { selectedPlugin = plugin },
                            modifier = Modifier.width(100.dp),
                            grayed = signInNeeded,
                            statusLabel = if (signInNeeded) com.parachord.shared.plugin.SIGN_IN_TILE_LABEL else status.statusLabel,
                            statusLabelColor = SetupRequiredAmber,
                        )
                    }
                }
            }
        }

        // Disabled resolvers — connected but turned off by the user (#213).
        // Tap to open the config sheet and flip "Enabled" back on.
        if (offResolverPlugins.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Disabled",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            item {
                androidx.compose.foundation.layout.FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    offResolverPlugins.forEach { plugin ->
                        PluginTile(
                            plugin = plugin,
                            isConnected = false,
                            priorityNumber = null,
                            onClick = { selectedPlugin = plugin },
                            modifier = Modifier.width(100.dp),
                            grayed = true,
                        )
                    }
                }
            }
        }

        // Disabled resolvers — grayed out, not draggable
        if (disabledResolverPlugins.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Not connected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
                )
                // #400: grayed tiles read as "broken" without this. Say they need
                // setup and that a tap opens it.
                Text(
                    text = "These need your own account before they can play. Tap one to set it up.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            item {
                androidx.compose.foundation.layout.FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    disabledResolverPlugins.forEach { plugin ->
                        // Desktop's label for an unconfigured resolver is an amber
                        // "Setup required" under the name (settings-cards.js). A plugin
                        // the user switched off entirely isn't a setup problem, so it
                        // gets a neutral label instead.
                        val userDisabled = plugin.id in disabledPlugins
                        PluginTile(
                            plugin = plugin,
                            isConnected = false,
                            priorityNumber = null,
                            onClick = { selectedPlugin = plugin },
                            modifier = Modifier.width(100.dp),
                            grayed = true,
                            statusLabel = if (userDisabled) "Turned off" else "Setup required",
                            statusLabelColor = if (userDisabled) {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            } else {
                                SetupRequiredAmber
                            },
                        )
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(24.dp)) }

        // Meta Services section
        item { SettingsGroupLabel("Meta Services") }
        item {
            Text(
                text = "Services for recommendations, metadata, and AI features",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        // Meta Services tiles: wrap to multiple rows
        item {
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                metaServices.forEach { plugin ->
                    val connected = isConnected(plugin.id)
                    PluginTile(
                        plugin = plugin,
                        isConnected = connected,
                        priorityNumber = null,
                        onClick = { selectedPlugin = plugin },
                        modifier = Modifier.width(100.dp),
                        grayed = !connected,
                    )
                }
            }
        }

        // Concerts & Events section
        item { SettingsGroupLabel("Concerts & Events") }
        item {
            Text(
                text = "Concert discovery and ticket providers",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        // Concerts & Events tiles: wrap to multiple rows at fixed tile width
        item {
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                concertServices.forEach { plugin ->
                    val connected = isConnected(plugin.id)
                    // A plugin whose own config isn't complete (Subsonic without
                    // its server URL) shows "Set up" (plan parachord-mobile#664).
                    val needsSetup = plugin.requiresAuth && plugin.configFields.isNotEmpty() &&
                        com.parachord.shared.plugin.PluginUserConfig.usesGenericSettings(plugin.id) &&
                        pluginConfigured[plugin.id] == false
                    PluginTile(
                        plugin = plugin,
                        isConnected = connected,
                        priorityNumber = null,
                        onClick = { selectedPlugin = plugin },
                        modifier = Modifier.width(100.dp),
                        grayed = !connected,
                        statusLabel = if (needsSetup) "Set up" else null,
                    )
                }
            }
        }

        // Plugin updates section
        item {
            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Plugin Updates",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${allPlugins.size} plugins loaded",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val syncStatus by settingsViewModel.pluginSyncStatus.collectAsState()
                TextButton(
                    onClick = { settingsViewModel.syncPlugins() },
                    enabled = syncStatus !is SettingsViewModel.PluginSyncStatus.Syncing,
                ) {
                    when (val status = syncStatus) {
                        is SettingsViewModel.PluginSyncStatus.Syncing -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Checking…")
                        }
                        is SettingsViewModel.PluginSyncStatus.Done -> {
                            val label = when {
                                status.added > 0 || status.updated > 0 ->
                                    "✓ ${status.added + status.updated} updated"
                                status.failed > 0 -> "⚠ ${status.failed} failed"
                                else -> "✓ Up to date"
                            }
                            Text(label)
                        }
                        is SettingsViewModel.PluginSyncStatus.Error -> Text("⚠ Failed")
                        else -> Text("Check for updates")
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(32.dp)) }
    }

    // ── Loved-tracks push state (issue #125) ─────────────────────────
    // Sourced from the local SettingsViewModel reference (line above) —
    // no need to plumb props all the way down from SettingsScreen.
    val loveRows by settingsViewModel.loveRows.collectAsStateWithLifecycle()
    val loveImportQuestion by settingsViewModel.loveImportQuestion.collectAsStateWithLifecycle()
    loveImportQuestion?.let { (_, question) ->
        AlertDialog(
            onDismissRequest = { settingsViewModel.answerLoveImport(false) },
            title = { Text(question.title) },
            text = { Text(question.message) },
            confirmButton = {
                TextButton(onClick = { settingsViewModel.answerLoveImport(true) }) { Text(question.button) }
            },
            dismissButton = {
                TextButton(onClick = { settingsViewModel.answerLoveImport(false) }) { Text("Cancel") }
            },
        )
    }

    // A server's playlists (#872): read per sheet; Import goes through the
    // app's link import on the activity's MainViewModel, whose question
    // dialog (keep it updated or a snapshot) sits at the app's root.
    val pluginPlaylists by settingsViewModel.pluginPlaylists.collectAsStateWithLifecycle()
    val activity = LocalContext.current.findComponentActivity()
    val mainViewModel: com.parachord.android.ui.MainViewModel? =
        activity?.let { koinViewModel(viewModelStoreOwner = it) }
    val importAsk by (mainViewModel?.pendingImportAsk ?: MutableStateFlow(null)).collectAsStateWithLifecycle()
    val importLoading by (mainViewModel?.importLoading ?: MutableStateFlow(false)).collectAsStateWithLifecycle()
    var importingPlaylistUrl by remember { mutableStateOf<String?>(null) }
    // The row's progress lasts while its question is open or its import runs.
    LaunchedEffect(importAsk, importLoading) {
        if (importAsk == null && !importLoading) importingPlaylistUrl = null
    }

    // Config bottom sheet
    selectedPlugin?.let { plugin ->
        PluginConfigSheet(
            plugin = plugin,
            isConnected = isConnected(plugin.id),
            onDismiss = { selectedPlugin = null },
            isResolver = plugin.category == PluginCategory.RESOLVER,
            resolverEnabled = isResolverEnabled(plugin.resolverId),
            onResolverEnabledChange = { enabled ->
                settingsViewModel.setResolverEnabled(plugin.resolverId, enabled)
            },
            // "Enable X": in the active list, and not killed by the old
            // second switch (`disabled_plugins`), which turning it on clears.
            resolverOn = isResolverEnabled(plugin.resolverId) && plugin.id !in disabledPlugins,
            playbackOff = plugin.id in playbackOff,
            metadataOff = plugin.id in metadataOff,
            recommendationsOff = plugin.id in recommendationsOff,
            libraryOff = plugin.id in libraryOff,
            offlineOff = plugin.id in offlineOff,
            playbackLimit = playbackLimits[plugin.id],
            qualityLine = com.parachord.shared.playback.drm.PlaybackQualityLine.forPlugin(
                plugin.sharedInfo,
                com.parachord.shared.playback.drm.PlaybackPlatform.ANDROID,
                playbackQualitySettings,
                settingsViewModel.audioCapabilities,
            ),
            onOpenPlaybackQuality = {
                selectedPlugin = null
                onOpenPlaybackQuality()
            },
            onPlaybackOn = { settingsViewModel.setPlaybackOn(plugin.id, it) },
            onMetadataOn = { settingsViewModel.setMetadataOn(plugin.id, it) },
            onRecommendationsOn = { settingsViewModel.setRecommendationsOn(plugin.id, it) },
            onLibraryOn = { settingsViewModel.setLibraryOn(plugin.id, it) },
            onOfflineOn = { settingsViewModel.setOfflineOn(plugin.id, it) },
            pluginStatus = pluginStatuses[plugin.id],
            pluginAccount = pluginAccounts[plugin.id],
            sessionBusy = pluginSessionBusy == plugin.id,
            onSignIn = { settingsViewModel.pluginSession(plugin.id, plugin.name, signIn = true) },
            onSignOut = { settingsViewModel.pluginSession(plugin.id, plugin.name, signIn = false) },
            onToggleConnection = {
                when (plugin.id) {
                    "spotify" -> onSpotifyToggle()
                    "soundcloud" -> if (soundCloudConnected) onSoundCloudDisconnect() else onSoundCloudConnect()
                    "applemusic" -> if (appleMusicConfigured && appleMusicAuthorized) onAppleMusicDisconnect() else onAppleMusicAuthorize()
                    "lastfm" -> onLastFmToggle()
                    "discogs" -> onMetaProviderToggle("discogs", !isConnected("discogs"))
                    "wikipedia" -> onMetaProviderToggle("wikipedia", !isConnected("wikipedia"))
                    // .axe plugins without native auth — toggle via disabled plugins set
                    else -> settingsViewModel.setPluginEnabled(plugin.id, !isConnected(plugin.id))
                }
            },
            scrobbling = scrobbling,
            onScrobblingChanged = onScrobblingChanged,
            soundCloudCredentialsSaved = soundCloudCredentialsSaved,
            onSoundCloudSaveCredentials = onSoundCloudSaveCredentials,
            onSoundCloudConnect = onSoundCloudConnect,
            onSoundCloudDisconnect = onSoundCloudDisconnect,
            onSoundCloudClearCredentials = onSoundCloudClearCredentials,
            appleMusicHasToken = appleMusicHasToken,
            appleMusicConfigured = appleMusicConfigured,
            appleMusicAuthorized = appleMusicAuthorized,
            appleMusicConnecting = appleMusicConnecting,
            onAppleMusicSaveToken = onAppleMusicSaveToken,
            onAppleMusicSaveStorefront = onAppleMusicSaveStorefront,
            onAppleMusicAuthorize = onAppleMusicAuthorize,
            onAppleMusicDisconnect = onAppleMusicDisconnect,
            onListenBrainzTokenSubmit = onListenBrainzTokenSubmit,
            onListenBrainzDisconnect = onListenBrainzDisconnect,
            listenBrainzAuthError = listenBrainzAuthError,
            lastFmStatusLine = lastFmStatusLine,
            lastFmOffersSignIn = lastFmOffersSignIn,
            onLastFmSignInAgain = onLastFmSignInAgain,
            listenBrainzStatusLine = listenBrainzStatusLine,
            onLibreFmConnect = onLibreFmConnect,
            onLibreFmDisconnect = onLibreFmDisconnect,
            libreFmAuthError = libreFmAuthError,
            onSaveAiConfig = onSaveAiConfig,
            onSaveAiModel = onSaveAiModel,
            getAiModel = getAiModel,
            onClearAiProvider = onClearAiProvider,
            hasPreferredSpotifyDevice = hasPreferredSpotifyDevice,
            onClearPreferredSpotifyDevice = onClearPreferredSpotifyDevice,
            spotifyClientId = spotifyClientId,
            onSaveSpotifyClientId = { settingsViewModel.setSpotifyClientId(it) },
            onClearSpotifyClientId = { settingsViewModel.setSpotifyClientId("") },
            spotifyError = spotifyError,
            soundCloudError = soundCloudError,
            scanProgress = scanProgress,
            onScanLocalFiles = onScanLocalFiles,
            onTicketmasterApiKeySubmit = onTicketmasterApiKeySubmit,
            onTicketmasterDisconnect = onTicketmasterDisconnect,
            onSeatGeekClientIdSubmit = onSeatGeekClientIdSubmit,
            onSeatGeekDisconnect = onSeatGeekDisconnect,
            onBandsintownApiKeySubmit = { settingsViewModel.savePluginApiKey("bandsintown", it) },
            onBandsintownDisconnect = { settingsViewModel.clearPluginApiKey("bandsintown") },
            onSongkickApiKeySubmit = { settingsViewModel.savePluginApiKey("songkick", it) },
            onSongkickDisconnect = { settingsViewModel.clearPluginApiKey("songkick") },
            loveRows = loveRows,
            onLovePushToggle = { service, enabled -> settingsViewModel.setLovePushEnabled(service, enabled) },
            onLoveSend = { service -> settingsViewModel.sendLoves(service) },
            onLoveImport = { service -> settingsViewModel.importLoves(service) },
            pluginConfigValues = pluginConfigValues,
            pluginConfigured = pluginConfigured,
            pluginConnectionTests = pluginConnectionTests,
            onSavePluginConfig = { pluginId, values -> settingsViewModel.savePluginConfig(pluginId, values) },
            pluginSwitchRows = pluginSwitchRows[plugin.id].orEmpty(),
            onPluginSwitch = { key, on -> settingsViewModel.setPluginSwitch(plugin.id, key, on) },
            onTestPluginConnection = { pluginId -> settingsViewModel.testPluginConnection(pluginId) },
            pluginPlaylists = pluginPlaylists[plugin.id],
            onLoadPluginPlaylists = { settingsViewModel.loadPluginPlaylists(plugin.id) },
            onImportPluginPlaylist = { url ->
                mainViewModel?.let { vm ->
                    importingPlaylistUrl = url
                    vm.importPlaylistLink(url, confirmsExternalLink = false) {
                        settingsViewModel.refreshPluginPlaylistMarks(plugin.id)
                    }
                }
            },
            importingPlaylistUrl = importingPlaylistUrl,
            pluginAiEnabled = pluginAiEnabled[plugin.id],
            pluginAiEnabledKnown = pluginAiEnabled.containsKey(plugin.id),
            onPluginAiEnabled = { settingsViewModel.setPluginAiEnabled(plugin.id, it) },
            pluginModels = pluginModels[plugin.id],
            onLoadPluginModels = { values -> settingsViewModel.loadPluginModels(plugin.id, values) },
        )
    }
}

/** The activity hosting this composition (the sheet's context can be a wrapper). */
private fun android.content.Context.findComponentActivity(): androidx.activity.ComponentActivity? {
    var c: android.content.Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is androidx.activity.ComponentActivity) return c
        c = c.baseContext
    }
    return null
}

// ── Draggable Resolver Row ────────────────────────────────────────

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun DraggableResolverRow(
    resolverOrder: List<String>,
    findPlugin: (String) -> PluginInfo?,
    isConnected: (String) -> Boolean,
    onReorder: (from: Int, to: Int) -> Unit,
    onPluginClick: (String) -> Unit,
    /** A playing tile's plan line (`tileStatus`): "Prime: purchases only" (#1494), else null. */
    statusLabelFor: (String) -> String? = { null },
) {
    val density = LocalDensity.current
    var draggingIndex by remember { mutableIntStateOf(-1) }
    var dragOffsetX by remember { mutableStateOf(0f) }
    val dragHaptics = rememberDragHaptics()

    // Calculate tile width based on available space
    // Each tile is ~1/3 of the row width with spacing
    val tileWidthDp = 100.dp // approximate, will use weight in practice

    // Compute drop target index during drag
    val dropTargetIndex = if (draggingIndex >= 0) {
        val tileWidthApprox = with(density) { 100.dp.toPx() + 12.dp.toPx() }
        val shift = (dragOffsetX / tileWidthApprox).roundToInt()
        (draggingIndex + shift).coerceIn(0, resolverOrder.size - 1)
    } else -1

    // Horizontal scrollable row for drag-to-reorder. FlowRow breaks
    // drag because you can't drag across rows. Fixed 100dp tile width
    // prevents tiles from being too small with many resolvers.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        resolverOrder.forEachIndexed { index, pluginId ->
            val plugin = findPlugin(pluginId) ?: return@forEachIndexed
            val isDragging = draggingIndex == index
            val isDropTarget = dropTargetIndex == index && !isDragging
            val elevation by animateDpAsState(
                targetValue = if (isDragging) 8.dp else 0.dp,
                label = "dragElevation",
            )

            Box(
                modifier = Modifier
                    .width(100.dp)
                    .zIndex(if (isDragging) 1f else 0f)
                    .then(
                        if (isDragging) {
                            Modifier.offset { IntOffset(dragOffsetX.roundToInt(), 0) }
                        } else {
                            Modifier
                        },
                    )
                    .then(
                        if (isDragging) {
                            Modifier.shadow(elevation, RoundedCornerShape(16.dp))
                        } else if (isDropTarget) {
                            Modifier.border(
                                width = 2.dp,
                                color = FillAccent,
                                shape = RoundedCornerShape(16.dp),
                            )
                        } else {
                            Modifier
                        },
                    )
                    .pointerInput(index, resolverOrder.size) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                draggingIndex = index
                                dragOffsetX = 0f
                                dragHaptics.onDragStart()
                            },
                            onDragEnd = {
                                // Calculate target index based on drag offset
                                val tileWidth = size.width.toFloat() + with(density) { 12.dp.toPx() }
                                val indexShift = (dragOffsetX / tileWidth).roundToInt()
                                val targetIndex = (index + indexShift).coerceIn(0, resolverOrder.size - 1)
                                if (targetIndex != index) {
                                    onReorder(index, targetIndex)
                                    dragHaptics.onDragMove()
                                }
                                draggingIndex = -1
                                dragOffsetX = 0f
                            },
                            onDragCancel = {
                                draggingIndex = -1
                                dragOffsetX = 0f
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragOffsetX += dragAmount.x
                            },
                        )
                    },
            ) {
                PluginTile(
                    plugin = plugin,
                    isConnected = isConnected(pluginId),
                    priorityNumber = index + 1,
                    onClick = { onPluginClick(pluginId) },
                    statusLabel = statusLabelFor(pluginId),
                    statusLabelColor = SetupRequiredAmber,
                )
            }
        }
        // Fill remaining space if fewer than 3
        repeat(3 - resolverOrder.size) {
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

// ── Plugin Tile ────────────────────────────────────────────────────

@Composable
private fun PluginTile(
    plugin: PluginInfo,
    isConnected: Boolean,
    priorityNumber: Int? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    grayed: Boolean = false,
    /** Small line under the name, e.g. "Setup required" (#400). Null = none. */
    statusLabel: String? = null,
    statusLabelColor: Color = Color.Unspecified,
) {
    val tileAlpha = if (grayed) 0.35f else 1f

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(plugin.bgColor.copy(alpha = tileAlpha))
                .hapticClickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            // Service logo SVG icon (white, centered)
            ResolverIconSquare(
                resolver = plugin.resolverId,
                size = 56.dp,
                showBackground = false,
            )

            // Connected status badge (top-right)
            if (isConnected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Success),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = "Enabled",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            // Priority number badge (top-left, resolvers only)
            if (priorityNumber != null && isConnected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.White),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "$priorityNumber",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF111827),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = plugin.name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (grayed) {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )

        if (statusLabel != null) {
            Text(
                text = statusLabel,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = statusLabelColor,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** Desktop's "Setup required" amber (`#d97706`, settings-cards.js). Not brand purple: it's a warning. */
private val SetupRequiredAmber = Color(0xFFD97706)

// ── Plugin Config Bottom Sheet ─────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PluginConfigSheet(
    plugin: PluginInfo,
    isConnected: Boolean,
    onDismiss: () -> Unit,
    onToggleConnection: () -> Unit,
    // #213: per-resolver enable/disable (independent of connection). Only
    // meaningful for resolver-category plugins; shown when connected/usable.
    isResolver: Boolean = false,
    resolverEnabled: Boolean = true,
    onResolverEnabledChange: (Boolean) -> Unit = {},
    // #707: "Enable X" and its nested switches, and the account row.
    resolverOn: Boolean = resolverEnabled,
    playbackOff: Boolean = false,
    metadataOff: Boolean = false,
    recommendationsOff: Boolean = false,
    /** "Show my library in the Collection" off (#872). */
    libraryOff: Boolean = false,
    /** "Allow offline downloads" off (`offline_off_resolvers`). */
    offlineOff: Boolean = false,
    playbackLimit: com.parachord.shared.home.PlaybackLimit? = null,
    /** The sheet's Playback quality line (shared rule); null for a plug-in with none. */
    qualityLine: com.parachord.shared.playback.drm.PlaybackQualityLine? = null,
    onOpenPlaybackQuality: () -> Unit = {},
    onPlaybackOn: (Boolean) -> Unit = {},
    onMetadataOn: (Boolean) -> Unit = {},
    onRecommendationsOn: (Boolean) -> Unit = {},
    onLibraryOn: (Boolean) -> Unit = {},
    onOfflineOn: (Boolean) -> Unit = {},
    pluginStatus: com.parachord.shared.plugin.PluginStatusEntry? = null,
    /** Shared `signedInMap`'s verdict for this plug-in; null = none. */
    pluginAccount: Boolean? = null,
    sessionBusy: Boolean = false,
    onSignIn: () -> Unit = {},
    onSignOut: () -> Unit = {},
    scrobbling: Boolean,
    onScrobblingChanged: (Boolean) -> Unit,
    soundCloudCredentialsSaved: Boolean = false,
    onSoundCloudSaveCredentials: (String, String) -> Unit = { _, _ -> },
    onSoundCloudConnect: () -> Unit = {},
    onSoundCloudDisconnect: () -> Unit = {},
    onSoundCloudClearCredentials: () -> Unit = {},
    appleMusicHasToken: Boolean = false,
    appleMusicConfigured: Boolean = false,
    appleMusicAuthorized: Boolean = false,
    appleMusicConnecting: Boolean = false,
    onAppleMusicSaveToken: (String) -> Unit = {},
    onAppleMusicSaveStorefront: (String) -> Unit = {},
    onAppleMusicAuthorize: () -> Unit = {},
    onAppleMusicDisconnect: () -> Unit = {},
    onListenBrainzTokenSubmit: (String) -> Unit = {},
    onListenBrainzDisconnect: () -> Unit = {},
    listenBrainzAuthError: String? = null,
    lastFmStatusLine: String? = null,
    lastFmOffersSignIn: Boolean = false,
    onLastFmSignInAgain: () -> Unit = {},
    listenBrainzStatusLine: String? = null,
    onLibreFmConnect: (String, String) -> Unit = { _, _ -> },
    onLibreFmDisconnect: () -> Unit = {},
    libreFmAuthError: String? = null,
    onSaveAiConfig: (String, String, String) -> Unit = { _, _, _ -> },
    onSaveAiModel: (String, String) -> Unit = { _, _ -> },
    getAiModel: (String) -> StateFlow<String> = { MutableStateFlow("") },
    onClearAiProvider: (String) -> Unit = {},
    hasPreferredSpotifyDevice: Boolean = false,
    onClearPreferredSpotifyDevice: () -> Unit = {},
    spotifyClientId: String = "",
    onSaveSpotifyClientId: (String) -> Unit = {},
    onClearSpotifyClientId: () -> Unit = {},
    spotifyError: String? = null,
    soundCloudError: String? = null,
    scanProgress: ScanProgress = ScanProgress(),
    onScanLocalFiles: () -> Unit = {},
    onTicketmasterApiKeySubmit: (String) -> Unit = {},
    onTicketmasterDisconnect: () -> Unit = {},
    onSeatGeekClientIdSubmit: (String) -> Unit = {},
    onSeatGeekDisconnect: () -> Unit = {},
    onBandsintownApiKeySubmit: (String) -> Unit = {},
    onBandsintownDisconnect: () -> Unit = {},
    onSongkickApiKeySubmit: (String) -> Unit = {},
    onSongkickDisconnect: () -> Unit = {},
    loveRows: Map<String, com.parachord.shared.loves.LoveRowsView> = emptyMap(),
    onLovePushToggle: (service: String, enabled: Boolean) -> Unit = { _, _ -> },
    onLoveSend: (service: String) -> Unit = {},
    onLoveImport: (service: String) -> Unit = {},
    // Plugin configurable fields (Subsonic; plan parachord-mobile#664)
    pluginConfigValues: Map<String, Map<String, String>> = emptyMap(),
    pluginConfigured: Map<String, Boolean> = emptyMap(),
    pluginConnectionTests: Map<String, SettingsViewModel.PluginConnectionTest> = emptyMap(),
    onSavePluginConfig: (pluginId: String, values: Map<String, String>) -> Unit = { _, _ -> },
    /** The plug-in's own switches (`settings.switches`, #992). */
    pluginSwitchRows: List<com.parachord.shared.plugin.PluginSwitchRowState> = emptyList(),
    onPluginSwitch: (key: String, on: Boolean) -> Unit = { _, _ -> },
    onTestPluginConnection: (pluginId: String) -> Unit = {},
    /** A server's playlists (#872): the section's state, null before the first read. */
    pluginPlaylists: com.parachord.shared.playlist.PluginPlaylistsState? = null,
    /** Read the playlists (Try again, the section showing). */
    onLoadPluginPlaylists: () -> Unit = {},
    /** Import one playlist's link through the app's import flow (the keep-updated question first). */
    onImportPluginPlaylist: (url: String) -> Unit = {},
    /** The link whose import is running, so its row shows progress. */
    importingPlaylistUrl: String? = null,
    /** A chat/generate meta-service's own on switch (#398, its `config.enabled`); null until read. */
    pluginAiEnabled: Boolean? = null,
    /** Whether that value was read: the switch waits for it rather than showing a false "off". */
    pluginAiEnabledKnown: Boolean = false,
    onPluginAiEnabled: (Boolean) -> Unit = {},
    /** Its fetched `dynamic-select` models (#398). */
    pluginModels: SettingsViewModel.PluginModels? = null,
    onLoadPluginModels: (Map<String, String>) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            // Header with colored background and service logo
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(plugin.bgColor)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    ResolverIconSquare(
                        resolver = plugin.resolverId,
                        size = 56.dp,
                        showBackground = false,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = plugin.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        text = plugin.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.8f),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Capabilities
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                plugin.capabilities.forEach { cap ->
                    Text(
                        text = cap,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            val info = plugin.sharedInfo
            // What the app knows about its sign-in (#782, desktop parachord#1615
            // pluginAccounts): signed out, Enable and the switches under it
            // read off and locked, "Sign in to X first". Display only.
            val signedIn = pluginAccount
            val enableState = com.parachord.shared.plugin.enableSwitchState(info, resolverOn, signedIn)
            // The plug-in's own on/off options (settings.switches, #992:
            // Subsonic's "Report plays to your server" and "Send the password
            // itself"), while it's on: nested under its account and keys, as
            // on desktop (PluginSwitches). The words are the manifest's.
            val ownSwitches: @Composable () -> Unit = {
                if (if (isResolver) enableState.checked else isConnected) {
                    for (row in pluginSwitchRows) {
                        PluginSwitchRow(
                            label = row.label,
                            hint = row.hint,
                            checked = row.on,
                            nested = true,
                            onCheckedChange = { onPluginSwitch(row.key, it) },
                        )
                    }
                }
            }
            val enableSection: @Composable () -> Unit = {
                // "Enable X" (#707, desktop parachord#1505): a music plug-in's one
                // on switch (`active_resolvers`), and under it, while it's on,
                // "Play from X", "Use metadata from X" and "Use recommendations
                // from X". A meta-service keeps its own on/off below; it gets the
                // recommendations switch when it offers them.
                if (isResolver) {
                    Spacer(modifier = Modifier.height(16.dp))
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.enableSwitchLabel(plugin.name),
                        hint = enableState.hint,
                        checked = enableState.checked,
                        enabled = !enableState.disabled,
                        onCheckedChange = onResolverEnabledChange,
                    )
                }
                val playState = com.parachord.shared.plugin.playbackSwitchState(info, isResolver && enableState.checked, playbackOff, playbackLimit, signedIn = signedIn)
                if (playState.shown) {
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.playbackSwitchLabel(plugin.name),
                        hint = playState.hint,
                        checked = playState.checked,
                        enabled = !playState.disabled,
                        nested = true,
                        onCheckedChange = onPlaybackOn,
                    )
                }
                val metaState = com.parachord.shared.plugin.metadataSwitchState(info, isResolver && enableState.checked, metadataOff, signedIn = signedIn)
                if (metaState.shown) {
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.metadataSwitchLabel(plugin.name),
                        hint = metaState.hint,
                        checked = metaState.checked,
                        enabled = !metaState.disabled,
                        nested = true,
                        onCheckedChange = onMetadataOn,
                    )
                }
                val recState = com.parachord.shared.plugin.recommendationsSwitchState(
                    info, if (isResolver) enableState.checked else isConnected, recommendationsOff, signedIn = signedIn,
                )
                if (recState.shown) {
                    if (!isResolver) Spacer(modifier = Modifier.height(16.dp))
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.recommendationsSwitchLabel(plugin.name),
                        hint = recState.hint,
                        checked = recState.checked,
                        enabled = !recState.disabled,
                        nested = isResolver,
                        onCheckedChange = onRecommendationsOn,
                    )
                }
                // "Show my library in the Collection" (#872): a music server's
                // songs, albums and artists, shown but never saved.
                val libraryState = com.parachord.shared.plugin.librarySwitchState(
                    info, isResolver && enableState.checked, libraryOff, signedIn = signedIn,
                )
                if (libraryState.shown) {
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.librarySwitchLabel,
                        hint = libraryState.hint,
                        checked = libraryState.checked,
                        enabled = !libraryState.disabled,
                        nested = isResolver,
                        onCheckedChange = onLibraryOn,
                    )
                }
                // "Allow offline downloads": shown for any music plug-in declaring
                // `capabilities.offline`. Default ON (`offline_off_resolvers`).
                val offlineState = com.parachord.shared.plugin.offlineSwitchState(
                    info,
                    active = isResolver && enableState.checked,
                    offlineOff = offlineOff,
                    playbackOff = playbackOff,
                    limit = playbackLimit,
                    signedIn = signedIn,
                )
                if (offlineState.shown) {
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.offlineSwitchLabel,
                        hint = offlineState.hint,
                        checked = offlineState.checked,
                        enabled = !offlineState.disabled,
                        nested = true,
                        onCheckedChange = onOfflineOn,
                    )
                }
                // "Playback quality": whether this plug-in follows Settings ›
                // General › Playback Quality, or who sets its quality instead.
                if (isResolver && enableState.checked && qualityLine != null) {
                    PlaybackQualityLineRow(qualityLine, onOpenPlaybackQuality)
                }

            }
            val accountSection: @Composable () -> Unit = {
                // The account row for a status-capable plugin (desktop's AccountRow,
                // capabilities.status): its own status line, and Sign in / Sign out
                // when it implements them.
                if (info.capabilities["status"] == true) {
                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(16.dp))
                    PluginAccountRow(
                        name = plugin.name,
                        color = plugin.bgColor,
                        status = pluginStatus,
                        canSignIn = info.hasSignIn,
                        canSignOut = info.hasSignOut,
                        busy = sessionBusy,
                        onSignIn = onSignIn,
                        onSignOut = onSignOut,
                    )
                }

                // A chat/generate meta-service with fields of its own (#398):
                // desktop turns it on only by its config's `enabled`, so a saved
                // base URL or key doesn't offer it to the DJ chat on its own.
                // Above its fields, which the hint points at.
                if (com.parachord.shared.plugin.PluginFields.usesAiSwitch(plugin.sharedInfo) &&
                    pluginAiEnabledKnown
                ) {
                    val aiState = com.parachord.shared.plugin.PluginFields.aiServiceSwitchState(
                        plugin.sharedInfo,
                        // Its saved fields decide whether a needed key is there;
                        // the switch itself is the config's `enabled`.
                        configJson = com.parachord.shared.plugin.PluginFields.configJsonOf(
                            pluginConfigValues[plugin.id].orEmpty(),
                        ),
                        enabled = pluginAiEnabled,
                    )
                    PluginSwitchRow(
                        label = com.parachord.shared.plugin.enableSwitchLabel(plugin.name),
                        hint = aiState.hint,
                        checked = aiState.checked,
                        enabled = !aiState.disabled,
                        onCheckedChange = onPluginAiEnabled,
                    )
                }

                // Plugin-specific config. A plugin with `settings.configurable`
                // fields and no settings of the app's own (Subsonic's server URL /
                // username / password) gets the generic field editor; the plugins
                // the app sets up itself keep their own UI (`usesGenericSettings`).
                if (plugin.configFields.isNotEmpty() &&
                    com.parachord.shared.plugin.PluginUserConfig.usesGenericSettings(plugin.id)
                ) {
                    PluginFieldsConfig(
                        plugin = plugin,
                        savedValues = pluginConfigValues[plugin.id] ?: emptyMap(),
                        configured = pluginConfigured[plugin.id] ?: !plugin.requiresAuth,
                        connectionTest = pluginConnectionTests[plugin.id],
                        models = pluginModels,
                        onRefreshModels = onLoadPluginModels,
                        onSave = { values -> onSavePluginConfig(plugin.id, values) },
                        onTestConnection = { onTestPluginConnection(plugin.id) },
                    )
                } else when (plugin.id) {
                    "spotify" -> SpotifyConfig(
                        isConnected = isConnected,
                        onToggle = onToggleConnection,
                        clientId = spotifyClientId,
                        onSaveClientId = onSaveSpotifyClientId,
                        onClearClientId = onClearSpotifyClientId,
                        error = spotifyError,
                        hasPreferredDevice = hasPreferredSpotifyDevice,
                        onClearPreferredDevice = onClearPreferredSpotifyDevice,
                    )

                    "soundcloud" -> SoundCloudConfig(
                        isConnected = isConnected,
                        credentialsSaved = soundCloudCredentialsSaved,
                        error = soundCloudError,
                        onSaveCredentials = onSoundCloudSaveCredentials,
                        onConnect = onSoundCloudConnect,
                        onDisconnect = onSoundCloudDisconnect,
                        onClearCredentials = onSoundCloudClearCredentials,
                    )
                    "applemusic" -> AppleMusicConfig(
                        hasToken = appleMusicHasToken,
                        configured = appleMusicConfigured,
                        authorized = appleMusicAuthorized,
                        connecting = appleMusicConnecting,
                        onSaveToken = onAppleMusicSaveToken,
                        onSaveStorefront = onAppleMusicSaveStorefront,
                        onConnect = onAppleMusicAuthorize,
                        onDisconnect = onAppleMusicDisconnect,
                    )
                    "local-files", "localfiles" -> LocalFilesConfig(
                        scanProgress = scanProgress,
                        onScanLocalFiles = onScanLocalFiles,
                    )
                    "lastfm" -> LastFmConfig(
                        statusLine = lastFmStatusLine,
                        offersSignIn = lastFmOffersSignIn,
                        onSignInAgain = onLastFmSignInAgain,
                        isConnected = isConnected,
                        onToggle = onToggleConnection,
                        scrobbling = scrobbling,
                        onScrobblingChanged = onScrobblingChanged,
                        loveRows = loveRows,
                        onLovePushToggle = onLovePushToggle,
                        onLoveSend = onLoveSend,
                        onLoveImport = onLoveImport,
                    )
                    "listenbrainz" -> ListenBrainzConfig(
                        statusLine = listenBrainzStatusLine,
                        isConnected = isConnected,
                        onTokenSubmit = onListenBrainzTokenSubmit,
                        onDisconnect = onListenBrainzDisconnect,
                        authError = listenBrainzAuthError,
                        scrobbling = scrobbling,
                        onScrobblingChanged = onScrobblingChanged,
                        loveRows = loveRows,
                        onLovePushToggle = onLovePushToggle,
                        onLoveSend = onLoveSend,
                        onLoveImport = onLoveImport,
                    )
                    "librefm" -> LibreFmConfig(
                        isConnected = isConnected,
                        onConnect = onLibreFmConnect,
                        onDisconnect = onLibreFmDisconnect,
                        authError = libreFmAuthError,
                        scrobbling = scrobbling,
                        onScrobblingChanged = onScrobblingChanged,
                    )
                    "discogs" -> ToggleableMetaConfig(
                        isEnabled = isConnected,
                        title = com.parachord.shared.plugin.enableSwitchLabel(plugin.name),
                        onToggle = onToggleConnection,
                        enabledText = "Discogs metadata provider is active",
                        disabledText = "Enable Discogs to get artist bios and images from the Discogs community database.",
                    )
                    "wikipedia" -> ToggleableMetaConfig(
                        isEnabled = isConnected,
                        title = com.parachord.shared.plugin.enableSwitchLabel(plugin.name),
                        onToggle = onToggleConnection,
                        enabledText = "Wikipedia metadata provider is active",
                        disabledText = "Enable Wikipedia to get encyclopedia-style artist bios and images via Wikidata.",
                    )
                    "chatgpt", "claude", "gemini" -> {
                        val currentModel by getAiModel(plugin.id).collectAsStateWithLifecycle()
                        AiProviderConfig(
                            providerId = plugin.id,
                            isConnected = isConnected,
                            onSaveConfig = onSaveAiConfig,
                            onSaveModel = onSaveAiModel,
                            onClear = onClearAiProvider,
                            currentModel = currentModel,
                        )
                    }
                    "ticketmaster" -> ConcertProviderConfig(
                        isConnected = isConnected,
                        keyLabel = "API Key",
                        keyHint = "Enter your Ticketmaster API key",
                        devPortalLabel = "developer-acct.ticketmaster.com",
                        devPortalUrl = "https://developer-acct.ticketmaster.com/",
                        onSubmitKey = onTicketmasterApiKeySubmit,
                        onDisconnect = onTicketmasterDisconnect,
                    )
                    "seatgeek" -> ConcertProviderConfig(
                        isConnected = isConnected,
                        keyLabel = "Client ID",
                        keyHint = "Enter your SeatGeek Client ID",
                        devPortalLabel = "seatgeek.com/account/develop",
                        devPortalUrl = "https://seatgeek.com/account/develop",
                        onSubmitKey = onSeatGeekClientIdSubmit,
                        onDisconnect = onSeatGeekDisconnect,
                    )
                    "bandsintown" -> ConcertProviderConfig(
                        isConnected = isConnected,
                        keyLabel = "App ID",
                        keyHint = "Enter your Bandsintown App ID",
                        devPortalLabel = "artists.bandsintown.com",
                        devPortalUrl = "https://artists.bandsintown.com/support/api-installation",
                        onSubmitKey = onBandsintownApiKeySubmit,
                        onDisconnect = onBandsintownDisconnect,
                    )
                    "songkick" -> ConcertProviderConfig(
                        isConnected = isConnected,
                        keyLabel = "API Key",
                        keyHint = "Enter your Songkick API key",
                        devPortalLabel = "songkick.com/developer",
                        devPortalUrl = "https://www.songkick.com/developer",
                        onSubmitKey = onSongkickApiKeySubmit,
                        onDisconnect = onSongkickDisconnect,
                    )
                    // Generic .axe plugin: a music plug-in's "Enable X" is above
                    // (#707: it used to get a second "Enabled" switch here); a
                    // meta-service keeps this one as its "Enable X".
                    else -> if (!isResolver) ToggleableMetaConfig(
                        isEnabled = isConnected,
                        onToggle = onToggleConnection,
                        title = com.parachord.shared.plugin.enableSwitchLabel(plugin.name),
                        enabledText = com.parachord.shared.plugin.enableSwitchHint(plugin.sharedInfo).ifEmpty { "${plugin.name} is enabled" },
                        disabledText = com.parachord.shared.plugin.enableSwitchHint(plugin.sharedInfo).ifEmpty { "Enable ${plugin.name}" },
                    )
                }
                // The plug-in's own switches: after its account and keys,
                // before its loves (a sign-in-first plug-in draws them after
                // Enable instead, below).
                if (!com.parachord.shared.plugin.accountFirst(info)) ownSwitches()
                // A plug-in's own loves (#861: Subsonic's stars, Apple Music's
                // favourites, Plex's likes): the same rows as Last.fm's and
                // ListenBrainz's, which draw theirs inside their own sections. For
                // every love provider, with or without settings fields: Plex signs
                // in with its own PIN flow and declares none (iOS's sheet draws
                // them the same way, for any id in its love rows).
                if (plugin.id != "lastfm" && plugin.id != "listenbrainz") {
                    LovedTrackRows(
                        serviceId = plugin.id,
                        rows = loveRows[plugin.id],
                        onPushToggle = onLovePushToggle,
                        onSend = onLoveSend,
                        onImport = onLoveImport,
                    )
                }
            }
            // A plug-in that needs a sign-in (Spotify, SoundCloud, Apple Music,
            // a status plug-in) shows its account and keys first, then Enable;
            // always, so nothing moves after signing in. The rest keep Enable
            // first (shared accountFirst).
            if (com.parachord.shared.plugin.accountFirst(info)) {
                accountSection()
                enableSection()
                ownSwitches()
            } else {
                enableSection()
                accountSection()
            }
            // A server's playlists (#872, desktop's PluginPlaylists): while the
            // plug-in is on and set up (shared `showsPluginPlaylists`).
            if (com.parachord.shared.playlist.showsPluginPlaylists(
                    declaresPlaylists = info.capabilities["playlists"] == true,
                    enabled = isResolver && enableState.checked,
                    configured = pluginConfigured[plugin.id] == true,
                )
            ) {
                PluginPlaylistsSection(
                    name = plugin.name,
                    state = pluginPlaylists,
                    importingUrl = importingPlaylistUrl,
                    onLoad = onLoadPluginPlaylists,
                    onImport = onImportPluginPlaylist,
                )
            }
        }
    }
}

/**
 * A server's playlists (#872, desktop's `PluginPlaylists`): read when the
 * section shows, a failure says so with Try again (never an empty list), and
 * each row's Import runs the app's link import, which asks whether it's kept
 * updated. A row reads Imported once a playlist carries its link.
 */
@Composable
private fun PluginPlaylistsSection(
    name: String,
    state: com.parachord.shared.playlist.PluginPlaylistsState?,
    importingUrl: String?,
    onLoad: () -> Unit,
    onImport: (String) -> Unit,
) {
    val copy = com.parachord.shared.playlist.PluginPlaylistsCopy
    LaunchedEffect(Unit) { onLoad() }
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))
    Text(text = copy.SECTION, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Spacer(modifier = Modifier.height(2.dp))
    Text(
        text = copy.hint(name),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    when (state) {
        null, com.parachord.shared.playlist.PluginPlaylistsState.Loading -> repeat(3) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).clearAndSetSemantics {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth(0.4f).height(13.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
                    Box(Modifier.fillMaxWidth(0.2f).height(12.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
                }
                Box(Modifier.width(64.dp).height(28.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
            }
        }
        com.parachord.shared.playlist.PluginPlaylistsState.Failed -> Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = copy.failedTitle(name), style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = copy.failedHint(name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(onClick = onLoad, shape = RoundedCornerShape(8.dp)) { Text(copy.TRY_AGAIN) }
        }
        is com.parachord.shared.playlist.PluginPlaylistsState.Ready -> if (state.items.isEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = copy.empty(name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            for (row in state.items) {
                val p = row.playlist
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = p.title, style = MaterialTheme.typography.bodyMedium)
                        row.hint?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    if (importingUrl == p.url) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        val label = if (row.imported) copy.importedLabel(p.title) else copy.importLabel(p.title)
                        OutlinedButton(
                            onClick = { onImport(p.url) },
                            enabled = !row.imported && importingUrl == null,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.semantics { contentDescription = label },
                        ) {
                            Text(if (row.imported) copy.IMPORTED else copy.IMPORT)
                        }
                    }
                }
            }
        }
    }
}

// ── Spotify Config ─────────────────────────────────────────────────

@Composable
private fun SpotifyConfig(
    isConnected: Boolean,
    onToggle: () -> Unit,
    clientId: String = "",
    onSaveClientId: (String) -> Unit = {},
    onClearClientId: () -> Unit = {},
    error: String? = null,
    hasPreferredDevice: Boolean = false,
    onClearPreferredDevice: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    // Cleared on Save so the soft keyboard stops covering the Connect button
    // below (part of why the Client-ID flow felt broken — #363).
    val focusManager = LocalFocusManager.current

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    // ── Spotify Developer Client ID (BYO) ──────────────────────────────
    Text(
        text = "Spotify Developer Client ID",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    var clientIdDraft by remember(clientId) { mutableStateOf(clientId) }
    // Masked by default so a saved Client ID isn't left in plaintext on the
    // screen (matches iOS's SecureField); the eye toggle reveals it to verify a
    // paste. A Spotify Client ID isn't a true secret, but leaving it visible is
    // still poor form for a shoulder-surf / screenshot.
    var revealClientId by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = clientIdDraft,
        onValueChange = { clientIdDraft = it },
        label = { Text("Client ID") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
        ),
        visualTransformation = if (revealClientId) VisualTransformation.None
        else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { revealClientId = !revealClientId }) {
                Icon(
                    imageVector = if (revealClientId) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (revealClientId) "Hide Client ID" else "Show Client ID",
                )
            }
        },
    )
    Spacer(modifier = Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = {
                focusManager.clearFocus()
                onSaveClientId(clientIdDraft.trim())
            },
            enabled = clientIdDraft.trim().isNotEmpty() && clientIdDraft.trim() != clientId,
        ) {
            Text("Save Client ID")
        }
        if (clientId.isNotBlank()) {
            TextButton(onClick = {
                clientIdDraft = ""
                onClearClientId()
            }) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    Text(
        text = "Get a Client ID — developer.spotify.com →",
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.hapticClickable {
            uriHandler.openUri("https://developer.spotify.com/dashboard")
        },
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "Parachord ships no Spotify key. Create a free app at " +
            "developer.spotify.com/dashboard, add the redirect URI " +
            "parachord://auth/callback/spotify, then paste the Client ID. " +
            // Since February 2026 Spotify runs a Development Mode app only while its
            // owner has Premium (desktop parachord#1222, #506).
            "The Spotify account that creates the app needs Spotify Premium, " +
            "and the app stops working if that Premium lapses.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Spotify Premium connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onToggle) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }

        // Preferred Device setting (matches desktop's "Preferred Device" row)
        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "Preferred Device",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (hasPreferredDevice) {
            Text(
                text = "A preferred device is saved. It will be used automatically for playback.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = onClearPreferredDevice) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        } else {
            Text(
                text = "No preferred device set. You\u2019ll be prompted to choose when multiple devices are available.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        Text(
            text = "Connect your Spotify Premium account to stream music.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(
            onClick = onToggle,
            enabled = clientId.isNotBlank(),
        ) {
            Text(
                "Connect Spotify",
                color = if (clientId.isNotBlank()) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (clientId.isBlank()) {
            Text(
                text = "Save your Client ID above to enable Connect.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (error != null) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// ── SoundCloud Config ──────────────────────────────────────────────

@Composable
private fun SoundCloudConfig(
    isConnected: Boolean,
    credentialsSaved: Boolean,
    error: String?,
    onSaveCredentials: (String, String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onClearCredentials: () -> Unit,
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    // Connection status
    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "SoundCloud connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onDisconnect) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }
    } else {
        // Parachord's built-in SoundCloud app signs in without any setup
        // (through the loopback listener); the person's own app is optional.
        Text(
            text = if (credentialsSaved) "Tap Connect to sign in to SoundCloud with your own app. Playing tracks needs no sign-in."
            else "Sign in to SoundCloud to let Parachord find SoundCloud tracks. Playing them needs no sign-in.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onConnect) {
            Text("Connect SoundCloud", color = MaterialTheme.colorScheme.primary)
        }
    }
    if (error != null && !isConnected) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(12.dp))

    // Advanced — Client ID & Secret
    var advancedOpen by remember { mutableStateOf(false) }
    TextButton(onClick = { advancedOpen = !advancedOpen }) {
        Text(
            text = if (advancedOpen) "▾ Advanced" else "▸ Advanced",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }

    if (advancedOpen) {
        val uriHandler = LocalUriHandler.current
        Text(
            text = "Optional: use your own SoundCloud app instead of Parachord's. Create one to get a Client ID and Secret:",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "soundcloud.com/you/apps →",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.hapticClickable {
                uriHandler.openUri("https://soundcloud.com/you/apps")
            },
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Set the Redirect URI to:",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        SelectionContainer {
            Text(
                text = SoundCloudLoopback.REDIRECT_URI,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "The same as Parachord on desktop, so one app works on desktop, Android and iOS. " +
                "During sign-in Parachord receives it on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))

        var clientId by remember { mutableStateOf("") }
        var clientSecret by remember { mutableStateOf("") }

        OutlinedTextField(
            value = clientId,
            onValueChange = { clientId = it },
            label = { Text("Client ID") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = clientSecret,
            onValueChange = { clientSecret = it },
            label = { Text("Client Secret") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Spacer(modifier = Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = {
                    if (clientId.isNotBlank() && clientSecret.isNotBlank()) {
                        onSaveCredentials(clientId.trim(), clientSecret.trim())
                        clientId = ""
                        clientSecret = ""
                    }
                },
                enabled = clientId.isNotBlank() && clientSecret.isNotBlank(),
            ) {
                Text("Save Credentials", color = MaterialTheme.colorScheme.primary)
            }
            if (credentialsSaved) {
                TextButton(onClick = onClearCredentials) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        if (credentialsSaved) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Success,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Client credentials saved",
                    style = MaterialTheme.typography.bodySmall,
                    color = Success,
                )
            }
        }
    }
}

// ── Apple Music Config ─────────────────────────────────────────────

@Composable
private fun AppleMusicConfig(
    hasToken: Boolean,
    configured: Boolean,
    authorized: Boolean,
    connecting: Boolean = false,
    onSaveToken: (String) -> Unit,
    onSaveStorefront: (String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val hasBuiltInToken = BuildConfig.APPLE_MUSIC_DEVELOPER_TOKEN.isNotBlank()

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    // Connection status
    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (configured && authorized) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Apple Music connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onDisconnect) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }
    } else if (hasToken) {
        Text(
            text = "Sign in with your Apple ID to stream from Apple Music.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        if (connecting) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Connecting…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            TextButton(onClick = onConnect) {
                Text("Connect Apple Music", color = MaterialTheme.colorScheme.primary)
            }
        }
    } else {
        Text(
            text = "Add your MusicKit developer token below, then connect.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(12.dp))

    // Advanced — Developer Token & Storefront
    var advancedOpen by remember { mutableStateOf(!hasToken && !hasBuiltInToken) }
    TextButton(onClick = { advancedOpen = !advancedOpen }) {
        Text(
            text = if (advancedOpen) "▾ Advanced" else "▸ Advanced",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }

    if (advancedOpen) {
        if (hasBuiltInToken && !hasToken) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Success,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Using built-in developer token",
                    style = MaterialTheme.typography.bodySmall,
                    color = Success,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "You can override by entering a custom token below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = "A MusicKit developer token is required to access the Apple Music catalog.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))

        var tokenInput by remember { mutableStateOf("") }

        OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it },
            label = { Text("Developer Token") },
            placeholder = { Text("eyJhbGciOiJFUzI1NiIs…") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(12.dp))

        TextButton(
            onClick = {
                if (tokenInput.isNotBlank()) {
                    onSaveToken(tokenInput.trim())
                    tokenInput = ""
                }
            },
            enabled = tokenInput.isNotBlank(),
        ) {
            Text(
                "Save Token",
                color = if (tokenInput.isNotBlank()) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (hasToken) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Success,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Custom developer token saved",
                    style = MaterialTheme.typography.bodySmall,
                    color = Success,
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Storefront
        var storefrontInput by remember { mutableStateOf("") }

        OutlinedTextField(
            value = storefrontInput,
            onValueChange = { storefrontInput = it },
            label = { Text("Storefront") },
            placeholder = { Text("us") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Country code for the Apple Music catalog (default: us)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        )
        Spacer(modifier = Modifier.height(12.dp))

        TextButton(
            onClick = {
                val value = storefrontInput.trim().ifBlank { "us" }
                onSaveStorefront(value)
                storefrontInput = ""
            },
        ) {
            Text("Save Storefront", color = MaterialTheme.colorScheme.primary)
        }
    }
}

// ── Local Files Config ─────────────────────────────────────────────

@Composable
private fun LocalFilesConfig(
    scanProgress: ScanProgress = ScanProgress(),
    onScanLocalFiles: () -> Unit = {},
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Library",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.FolderOpen,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "Device storage",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = "Local files are automatically scanned from your device's music directories.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
    )

    Spacer(modifier = Modifier.height(16.dp))

    if (scanProgress.isScanning) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "Scanning\u2026 ${scanProgress.tracksFound} tracks, ${scanProgress.albumsFound} albums",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        OutlinedButton(
            onClick = onScanLocalFiles,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (scanProgress.tracksFound > 0)
                    "Rescan (${scanProgress.tracksFound} tracks found)"
                else
                    "Scan local files",
            )
        }
    }
}

// ── Concert Provider Config ────────────────────────────────────────


@Composable
private fun ConcertProviderConfig(
    isConnected: Boolean,
    keyLabel: String,
    keyHint: String,
    devPortalLabel: String,
    devPortalUrl: String,
    onSubmitKey: (String) -> Unit,
    onDisconnect: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    var apiKeyInput by remember { mutableStateOf("") }

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    // API Key section
    Text(
        text = keyLabel,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isConnected) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Check,
                contentDescription = null,
                tint = Color(0xFF10B981),
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "$keyLabel saved",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDisconnect) {
                Text("Remove", color = MaterialTheme.colorScheme.error)
            }
        }
    } else {
        Text(
            text = "Get your $keyLabel at:",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "$devPortalLabel \u2192",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.hapticClickable {
                uriHandler.openUri(devPortalUrl)
            },
        )
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedTextField(
            value = apiKeyInput,
            onValueChange = { apiKeyInput = it },
            label = { Text(keyHint) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = {
                if (apiKeyInput.isNotBlank()) {
                    onSubmitKey(apiKeyInput.trim())
                    apiKeyInput = ""
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = apiKeyInput.isNotBlank(),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text("Save")
        }
    }

}

// ── Plugin configurable fields (Subsonic; plan parachord-mobile#664) ──

/**
 * One `select` / closed `dynamic-select` field (#398): the listed choices, read
 * as a picker because the value has to be one of them (desktop's Select). While
 * a model list reads, the field says so; a saved id the list no longer offers
 * stays shown rather than silently changing the person's choice.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginChoiceField(
    label: String,
    description: String?,
    value: String,
    options: List<com.parachord.shared.plugin.PluginManager.PluginConfigOption>,
    loading: Boolean = false,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val shown = when {
        loading -> "Loading\u2026"
        options.isNotEmpty() -> com.parachord.shared.plugin.PluginFields.labelOf(options, value)
        else -> value
    }
    Column {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { if (options.isNotEmpty()) expanded = it },
        ) {
            OutlinedTextField(
                value = shown,
                onValueChange = {},
                readOnly = true,
                enabled = options.isNotEmpty() || loading,
                label = { Text(label) },
                supportingText = description?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in options) {
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = { onSelect(option.value); expanded = false },
                    )
                }
            }
        }
    }
}

/**
 * The model list's refresh (#398): the plugin answers with the models its
 * endpoint serves; one that answers nothing keeps its own `fallbackOptions` and
 * can be asked again.
 */
@Composable
private fun PluginRefreshModelsRow(loading: Boolean, found: Boolean, onRefresh: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = when {
                loading -> "Reading the model list\u2026"
                found -> "Models from the plugin"
                else -> "No model list from the plugin"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRefresh, enabled = !loading) {
            Text(if (loading) "Refreshing\u2026" else "Refresh models", color = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * The generic editor for a plugin's `settings.configurable` fields, by the
 * manifest's field type (desktop's rendering, parachord#1003 / #398): a text
 * field, a password (secure store), a `select`'s choices, a `dynamic-select`'s
 * model list — refreshed on demand, falling back to the plugin's own
 * `fallbackOptions` — or, with `allowCustom`, a free-text model id whose
 * suggestions are that list. A Save button, and the plugin's own search as a
 * Test connection. Nothing here names a service.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginFieldsConfig(
    plugin: PluginInfo,
    savedValues: Map<String, String>,
    configured: Boolean,
    connectionTest: SettingsViewModel.PluginConnectionTest?,
    /** The plugin's fetched `dynamic-select` models (#398); null before it answers. */
    models: SettingsViewModel.PluginModels? = null,
    /** Ask for the model list again, with the form's values (a base URL typed but not saved). */
    onRefreshModels: (Map<String, String>) -> Unit = {},
    onSave: (Map<String, String>) -> Unit,
    onTestConnection: () -> Unit,
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    if (plugin.requiresAuth && !configured) {
        Text(
            text = "Set up ${plugin.name} to use it: every field below is needed before it can resolve or play.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
    }

    val fields = plugin.configFields
    // Seed each field with its saved value, else the manifest's `default`, else a
    // `select`'s first choice (shared `PluginFields.effectiveValue`), so an
    // untouched form shows what the plugin falls back to anyway — and saving it
    // writes it, as desktop's on-change save does.
    fun seeded(): Map<String, String> =
        fields.associate { it.key to com.parachord.shared.plugin.PluginFields.effectiveValue(savedValues[it.key] ?: "", it) }
    var editValues by remember(plugin.id) { mutableStateOf(seeded()) }
    // Re-seed when the saved values change under us (a save, a reload).
    val savedFingerprint = savedValues.entries.joinToString("|") { "${it.key}=${it.value}" }
    LaunchedEffect(plugin.id, savedFingerprint) { editValues = seeded() }

    // The model field's choices: the plugin's live answer, else its own
    // fallbackOptions (desktop's precedence).
    val modelField = com.parachord.shared.plugin.PluginFields.modelField(fields)
    val modelOptions = modelField?.let { com.parachord.shared.plugin.PluginFields.options(it, models?.options.orEmpty()) }.orEmpty()
    // Ask for the list once the sheet shows a dynamic model field.
    LaunchedEffect(plugin.id, modelField?.key) { if (modelField != null) onRefreshModels(editValues) }

    for (field in fields) {
        val isModel = field.key == modelField?.key
        val choices = if (isModel) modelOptions else field.options
        val value = editValues[field.key] ?: ""
        val onValue: (String) -> Unit = { editValues = editValues + (field.key to it) }

        // The control is the manifest's call, decided once in shared
        // `PluginFields.control`: a closed list reads as a picker, a model id
        // that may be typed as free text with its list as suggestions.
        if (com.parachord.shared.plugin.PluginFields.control(field) ==
            com.parachord.shared.plugin.PluginFields.Control.CHOICE
        ) {
            PluginChoiceField(
                label = field.label,
                description = field.description,
                value = value,
                options = choices,
                loading = isModel && models?.loading == true,
                onSelect = onValue,
            )
        } else {
            var showPassword by remember(field.key) { mutableStateOf(false) }
            val control = com.parachord.shared.plugin.PluginFields.control(field)
            val isPassword = control == com.parachord.shared.plugin.PluginFields.Control.PASSWORD
            OutlinedTextField(
                value = value,
                onValueChange = onValue,
                label = { Text(field.label) },
                placeholder = field.placeholder?.let { { Text(it) } },
                supportingText = field.description?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = if (control == com.parachord.shared.plugin.PluginFields.Control.NUMBER) {
                        androidx.compose.ui.text.input.KeyboardType.Number
                    } else {
                        androidx.compose.ui.text.input.KeyboardType.Text
                    },
                ),
                visualTransformation = if (isPassword && !showPassword) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                trailingIcon = when {
                    isPassword -> {
                        {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password",
                                )
                            }
                        }
                    }
                    // A free-text model id whose endpoint lists models: the list
                    // as suggestions, an id it doesn't list still saves.
                    isModel && choices.isNotEmpty() -> {
                        {
                            var open by remember(field.key) { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { open = true }, enabled = !(models?.loading == true)) {
                                    Icon(Icons.Filled.ArrowDropDown, contentDescription = "Suggested models")
                                }
                                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                                    for (option in choices) {
                                        DropdownMenuItem(
                                            text = { Text(option.label) },
                                            onClick = { onValue(option.value); open = false },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    else -> null
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Its list is the plugin's to give: ask again (desktop's Refresh models).
        if (isModel) {
            PluginRefreshModelsRow(
                loading = models?.loading == true,
                found = choices.isNotEmpty(),
                onRefresh = { onRefreshModels(editValues) },
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
    }

    // Save's feedback (desktop's "Credentials saved"): shown once the
    // plug-in's own `isConfigured` says it's set up.
    if (configured) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics(mergeDescendants = true) {},
        ) {
            com.parachord.android.ui.components.ParachordIcon(
                com.parachord.shared.ui.icons.AppIcon.Check,
                contentDescription = null,
                size = 14.dp,
                tint = com.parachord.android.ui.theme.Success,
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = com.parachord.shared.plugin.CREDENTIALS_SAVED,
                fontSize = 12.sp,
                color = com.parachord.android.ui.theme.TextSuccess,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
    }

    Button(
        onClick = { onSave(editValues) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
    ) {
        Text("Save")
    }

    Spacer(modifier = Modifier.height(8.dp))

    OutlinedButton(
        onClick = onTestConnection,
        modifier = Modifier.fillMaxWidth(),
        enabled = configured,
        shape = RoundedCornerShape(8.dp),
    ) {
        Text("Test connection")
    }

    when (connectionTest) {
        is SettingsViewModel.PluginConnectionTest.Running -> {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Testing…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        is SettingsViewModel.PluginConnectionTest.Ok -> {
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = Color(0xFF10B981),
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = com.parachord.shared.plugin.connectionTestOkMessage(connectionTest.resultCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF10B981),
                )
            }
        }
        is SettingsViewModel.PluginConnectionTest.Failed -> {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = connectionTest.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        null -> {}
    }
}

// ── Last.fm Config ─────────────────────────────────────────────────

@Composable
private fun LastFmConfig(
    statusLine: String?,
    offersSignIn: Boolean,
    onSignInAgain: () -> Unit,
    isConnected: Boolean,
    onToggle: () -> Unit,
    scrobbling: Boolean,
    onScrobblingChanged: (Boolean) -> Unit,
    loveRows: Map<String, com.parachord.shared.loves.LoveRowsView>,
    onLovePushToggle: (service: String, enabled: Boolean) -> Unit,
    onLoveSend: (service: String) -> Unit,
    onLoveImport: (service: String) -> Unit,
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))
    ScrobblerStatusLine(statusLine)

    if (isConnected) {
        // While Last.fm has signed the user out (#718), "connected" would be wrong: offer Sign in again.
        if (!offersSignIn) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Success,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Last.fm connected",
                    style = MaterialTheme.typography.bodySmall,
                    color = Success,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        } else {
            TextButton(onClick = onSignInAgain) {
                Text(com.parachord.shared.api.LastFmCopy.SIGN_IN_AGAIN, color = MaterialTheme.colorScheme.primary)
            }
        }
        TextButton(onClick = onToggle) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }
    } else {
        Text(
            text = "Connect your Last.fm account for scrobbling and recommendations.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onToggle) {
            Text("Connect Last.fm", color = MaterialTheme.colorScheme.primary)
        }
    }

    // Scrobbling toggle
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Scrobbling",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Send listening history to Last.fm",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = scrobbling,
            onCheckedChange = onScrobblingChanged,
            enabled = isConnected,
        )
    }

    LovedTrackRows(
        serviceId = "lastfm",
        rows = loveRows["lastfm"],
        onPushToggle = onLovePushToggle,
        onSend = onLoveSend,
        onImport = onLoveImport,
    )
}

/** A service's "unavailable" or "signed you out" line, in the warning text colour (#718); nothing while it works. */
@Composable
private fun ScrobblerStatusLine(text: String?) {
    if (text == null) return
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = com.parachord.android.ui.theme.TextWarning,
    )
    Spacer(modifier = Modifier.height(8.dp))
}

// ── ListenBrainz Config ────────────────────────────────────────────

@Composable
private fun ListenBrainzConfig(
    statusLine: String?,
    isConnected: Boolean,
    onTokenSubmit: (String) -> Unit,
    onDisconnect: () -> Unit,
    authError: String? = null,
    scrobbling: Boolean,
    onScrobblingChanged: (Boolean) -> Unit,
    loveRows: Map<String, com.parachord.shared.loves.LoveRowsView>,
    onLovePushToggle: (service: String, enabled: Boolean) -> Unit,
    onLoveSend: (service: String) -> Unit,
    onLoveImport: (service: String) -> Unit,
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))
    ScrobblerStatusLine(statusLine)

    if (isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "ListenBrainz connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onDisconnect) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }
    } else {
        val uriHandler = LocalUriHandler.current
        val linkColor = MaterialTheme.colorScheme.primary
        val textColor = MaterialTheme.colorScheme.onSurfaceVariant
        val annotatedText = remember(linkColor, textColor) {
            buildAnnotatedString {
                withStyle(SpanStyle(color = textColor)) {
                    append("Enter your ListenBrainz user token to enable scrobbling. Find it at ")
                }
                pushLink(LinkAnnotation.Clickable("lb-settings") {
                    uriHandler.openUri("https://listenbrainz.org/settings/")
                })
                withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                    append("listenbrainz.org/settings/")
                }
                pop()
                withStyle(SpanStyle(color = textColor)) {
                    append(".")
                }
            }
        }
        Text(
            text = annotatedText,
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(modifier = Modifier.height(12.dp))

        var token by remember { mutableStateOf("") }
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("User Token") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        TextButton(
            onClick = {
                if (token.isNotBlank()) {
                    onTokenSubmit(token.trim())
                    token = ""
                }
            },
            enabled = token.isNotBlank(),
        ) {
            Text("Save Token", color = MaterialTheme.colorScheme.primary)
        }

        if (authError != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = authError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }

    // Scrobbling toggle
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Scrobbling",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Send listening history to ListenBrainz",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = scrobbling,
            onCheckedChange = onScrobblingChanged,
            enabled = isConnected,
        )
    }

    LovedTrackRows(
        serviceId = "listenbrainz",
        rows = loveRows["listenbrainz"],
        onPushToggle = onLovePushToggle,
        onSend = onLoveSend,
        onImport = onLoveImport,
    )
}

// ── Loved tracks (#861) ─────────────────────────────────────────────

/**
 * A love provider's rows (shared `loveRowsView`, desktop's `LovedTracks`): Import
 * (when the service can list loves; it needs a username, not a sign-in), "Push loves
 * to X" (off and locked until signed in) and "Send N loved tracks to X" (signed in,
 * with something unsent). Runs keep going when Settings closes; their results arrive
 * as notices.
 */
@Composable
private fun LovedTrackRows(
    serviceId: String,
    rows: com.parachord.shared.loves.LoveRowsView?,
    onPushToggle: (service: String, enabled: Boolean) -> Unit,
    onSend: (service: String) -> Unit,
    onImport: (service: String) -> Unit,
) {
    if (rows == null) return
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (rows.importShown) {
            LovedTrackRow(rows.importLabel, rows.importHint) {
                TextButton(onClick = { onImport(serviceId) }, enabled = rows.importEnabled) {
                    if (rows.importBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(rows.importButton)
                    }
                }
            }
        }
        LovedTrackRow(rows.pushLabel, rows.pushHint) {
            Switch(
                checked = rows.pushChecked,
                onCheckedChange = { onPushToggle(serviceId, it) },
                enabled = rows.pushEnabled,
            )
        }
        if (rows.sendShown) {
            LovedTrackRow(rows.sendLabel, rows.sendHint) {
                TextButton(onClick = { onSend(serviceId) }, enabled = !rows.sendBusy) {
                    if (rows.sendBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(com.parachord.shared.loves.LoveCopy.SEND_BUTTON)
                    }
                }
            }
        }
    }
}

@Composable
private fun LovedTrackRow(label: String, hint: String, control: @Composable () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(text = hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        control()
    }
}

// ── Libre.fm Config ───────────────────────────────────────────────

@Composable
private fun LibreFmConfig(
    isConnected: Boolean,
    onConnect: (String, String) -> Unit,
    onDisconnect: () -> Unit,
    authError: String?,
    scrobbling: Boolean,
    onScrobblingChanged: (Boolean) -> Unit,
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Libre.fm connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onDisconnect) {
            Text("Disconnect", color = MaterialTheme.colorScheme.error)
        }
    } else {
        Text(
            text = "Sign in with your Libre.fm account to enable scrobbling.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))

        var username by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }

        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
        )

        if (authError != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = authError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        TextButton(
            onClick = {
                if (username.isNotBlank() && password.isNotBlank()) {
                    onConnect(username.trim(), password)
                }
            },
            enabled = username.isNotBlank() && password.isNotBlank(),
        ) {
            Text("Sign In", color = MaterialTheme.colorScheme.primary)
        }
    }

    // Scrobbling toggle
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Scrobbling",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Send listening history to Libre.fm",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = scrobbling,
            onCheckedChange = onScrobblingChanged,
            enabled = isConnected,
        )
    }
}

// ── Plug-in switch rows and the account row (#707) ────────────────

/** One of the sheet's switches; [nested] ones sit indented under "Enable X". */
@Composable
private fun PluginSwitchRow(
    label: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    nested: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (nested) 16.dp else 0.dp, top = if (nested) 8.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = if (nested) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            if (hint.isNotEmpty()) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            // A disabled switch never writes its list (a plan limit, signed out).
            onCheckedChange = { if (enabled) onCheckedChange(it) },
            enabled = enabled,
            modifier = if (nested) Modifier.scale(0.85f) else Modifier,
        )
    }
}

/** A music plug-in sheet's "Playback quality" line, nested under its switches. */
@Composable
private fun PlaybackQualityLineRow(
    line: com.parachord.shared.playback.drm.PlaybackQualityLine,
    onOpenPlaybackQuality: () -> Unit,
) {
    val follows = line as? com.parachord.shared.playback.drm.PlaybackQualityLine.Follows
    val external = line as? com.parachord.shared.playback.drm.PlaybackQualityLine.ExternalControl
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (follows != null) Modifier.clickable(onClick = onOpenPlaybackQuality) else Modifier)
            .padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Playback quality",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = follows?.summary ?: external?.title.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            external?.detail?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (follows != null) {
            com.parachord.android.ui.components.ParachordIcon(
                com.parachord.shared.ui.icons.AppIcon.ChevronRight,
                contentDescription = "Open Playback Quality",
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * A status-capable plugin's account (desktop's `account-row.js`): "X account",
 * the reply's status line (`pluginStatusRow`), and Sign in (filled with the
 * service's colour) or Sign out.
 */
@Composable
private fun PluginAccountRow(
    name: String,
    color: Color,
    status: com.parachord.shared.plugin.PluginStatusEntry?,
    canSignIn: Boolean,
    canSignOut: Boolean,
    busy: Boolean,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
) {
    val row = com.parachord.shared.plugin.pluginStatusRow(status)
    val signedIn = status?.signedIn == true
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$name account",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = row.line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        when {
            busy -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            signedIn && canSignOut -> OutlinedButton(onClick = onSignOut) { Text("Sign out") }
            !signedIn && canSignIn -> {
                val textColor = if (color.luminance() > 0.5f) Color(0xFF111827) else Color.White
                androidx.compose.material3.Button(
                    onClick = onSignIn,
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = color, contentColor = textColor),
                ) { Text("Sign in") }
            }
        }
    }
}

// ── Toggleable Meta Provider Config (Discogs, Wikipedia) ──────────

@Composable
private fun ToggleableMetaConfig(
    isEnabled: Boolean,
    onToggle: () -> Unit,
    enabledText: String,
    disabledText: String,
    title: String = "Enabled",
) {
    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = if (isEnabled) enabledText else disabledText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = isEnabled,
            onCheckedChange = { onToggle() },
        )
    }
}

// ── AI Provider Config ─────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AiProviderConfig(
    providerId: String,
    isConnected: Boolean,
    onSaveConfig: (String, String, String) -> Unit,
    onSaveModel: (String, String) -> Unit = { _, _ -> },
    onClear: (String) -> Unit,
    currentModel: String = "",
) {
    val uriHandler = LocalUriHandler.current

    val (linkText, linkUrl) = when (providerId) {
        "chatgpt" -> "platform.openai.com \u2192" to "https://platform.openai.com/api-keys"
        "claude" -> "console.anthropic.com \u2192" to "https://console.anthropic.com/settings/keys"
        "gemini" -> "ai.google.dev \u2192" to "https://aistudio.google.com/apikey"
        else -> "" to ""
    }

    Spacer(modifier = Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = "Connection",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Success,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Connected",
                style = MaterialTheme.typography.bodySmall,
                color = Success,
            )
        }
    } else {
        Text(
            text = "Add your API key below",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = linkText,
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.hapticClickable { uriHandler.openUri(linkUrl) },
    )

    Spacer(modifier = Modifier.height(12.dp))

    var apiKey by remember(providerId) { mutableStateOf("") }
    var savedMessage by remember(providerId) { mutableStateOf<String?>(null) }

    // Dynamic model lists from .axe plugins — keyed per provider so one
    // provider's models never bleed into another, and loaded even before an
    // API key is saved so manifest fallbackOptions appear immediately.
    val settingsViewModel: SettingsViewModel = koinViewModel()
    val aiProviderModels by settingsViewModel.aiProviderModels.collectAsStateWithLifecycle()
    val loadedPlugins by settingsViewModel.loadedPlugins.collectAsStateWithLifecycle()
    val providerModelsState = aiProviderModels[providerId]
    val modelsLoading = providerModelsState?.loading == true
    val hasDynamicModels = remember(loadedPlugins, providerId) {
        com.parachord.shared.plugin.PluginFields.hasDynamicModel(loadedPlugins, providerId)
    }

    val options = com.parachord.shared.plugin.PluginFields.aiModelOptions(
        providerId = providerId,
        fetched = providerModelsState?.options.orEmpty(),
    )
    val pluginDefault = remember(loadedPlugins, providerId) {
        settingsViewModel.aiModelDefault(providerId)
    }

    // Fetch dynamic models when this provider opens or its connection changes.
    LaunchedEffect(providerId, isConnected) {
        settingsViewModel.loadModelsForProvider(providerId)
    }

    // Keep the user's in-progress choice until the store catches up, and never
    // reset a saved or selected model when the live model list finishes loading.
    var pendingModel by remember(providerId) { mutableStateOf<String?>(null) }
    LaunchedEffect(currentModel) {
        if (pendingModel == currentModel) pendingModel = null
    }
    val selectedModel = com.parachord.shared.plugin.PluginFields.effectiveAiModel(
        savedModel = pendingModel ?: currentModel,
        pluginDefault = pluginDefault,
        options = options,
    )
    val selectedLabel = com.parachord.shared.plugin.PluginFields.labelOf(options, selectedModel)
    var modelDropdownExpanded by remember(providerId) { mutableStateOf(false) }

    val sendListeningHistory by settingsViewModel.sendListeningHistory.collectAsStateWithLifecycle()

    Spacer(modifier = Modifier.height(12.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(12.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Include listening history",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Send your listening data to improve recommendations",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = sendListeningHistory,
            onCheckedChange = { settingsViewModel.setSendListeningHistory(it) },
        )
    }

    Spacer(modifier = Modifier.height(12.dp))
    HorizontalDivider()
    Spacer(modifier = Modifier.height(12.dp))

    OutlinedTextField(
        value = apiKey,
        onValueChange = {
            apiKey = it
            savedMessage = null
        },
        label = { Text("API Key") },
        placeholder = {
            if (isConnected && apiKey.isEmpty()) {
                Text("••••••••••••••••", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
            }
        },
        supportingText = if (savedMessage != null) {
            { Text(savedMessage!!, color = com.parachord.android.ui.theme.TextSuccess) }
        } else if (isConnected && apiKey.isEmpty()) {
            { Text("Key saved — enter a new key to replace it", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else null,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )

    Spacer(modifier = Modifier.height(8.dp))

    // Model dropdown
    ExposedDropdownMenuBox(
        expanded = modelDropdownExpanded,
        onExpandedChange = { if (options.isNotEmpty()) modelDropdownExpanded = it },
    ) {
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            enabled = options.isNotEmpty() || modelsLoading,
            label = { Text("Model") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelDropdownExpanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
            singleLine = true,
        )
        ExposedDropdownMenu(
            expanded = modelDropdownExpanded,
            onDismissRequest = { modelDropdownExpanded = false },
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label, style = MaterialTheme.typography.bodyMedium) },
                    onClick = {
                        pendingModel = option.value
                        modelDropdownExpanded = false
                        // Always save model choice immediately (even before an API key is saved)
                        // so closing the sheet preserves the selected model.
                        onSaveModel(providerId, option.value)
                        savedMessage = "Model saved"
                    },
                )
            }
        }
    }

    if (hasDynamicModels) {
        PluginRefreshModelsRow(
            loading = modelsLoading,
            found = providerModelsState?.options?.isNotEmpty() == true,
            onRefresh = {
                settingsViewModel.loadModelsForProvider(
                    providerId,
                    apiKeyOverride = apiKey.trim().ifBlank { null },
                )
            },
        )
    }

    Spacer(modifier = Modifier.height(12.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = {
                if (apiKey.isNotBlank()) {
                    onSaveConfig(providerId, apiKey.trim(), selectedModel)
                    apiKey = ""
                    savedMessage = "Settings saved"
                } else if (selectedModel.isNotBlank()) {
                    onSaveModel(providerId, selectedModel)
                    savedMessage = "Model saved"
                }
            },
            enabled = com.parachord.shared.plugin.PluginFields.canSaveAiProvider(
                apiKeyInput = apiKey,
                selectedModel = selectedModel,
            ),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = FillAccent,
                contentColor = Color.White,
            ),
            modifier = Modifier.weight(1f),
        ) {
            Text("Save")
        }
        if (isConnected) {
            TextButton(onClick = {
                apiKey = ""
                savedMessage = null
                pendingModel = null
                onClear(providerId)
            }) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

// ── General Tab ────────────────────────────────────────────────────

@Composable
private fun GeneralTab(
    themeMode: String,
    onThemeModeChanged: (String) -> Unit,
    persistQueue: Boolean,
    onPersistQueueChanged: (Boolean) -> Unit,
    playbackQuality: com.parachord.shared.playback.drm.PlaybackQualityTier,
    onPlaybackQualityChanged: (com.parachord.shared.playback.drm.PlaybackQualityTier) -> Unit,
    playbackAbr: Boolean,
    onPlaybackAbrChanged: (Boolean) -> Unit,
    playbackSpatial: Boolean,
    onPlaybackSpatialChanged: (Boolean) -> Unit,
    playbackQualityCopy: com.parachord.shared.playback.drm.PlaybackQualityCopy,
    audioCapabilities: com.parachord.shared.playback.drm.DeviceAudioCapabilities,
    selectedStorageLocation: com.parachord.shared.storage.StorageLocation,
    internalStorageVolume: com.parachord.shared.storage.StorageVolumeStatus,
    sdCardStorageVolume: com.parachord.shared.storage.StorageVolumeStatus,
    storageMigrationState: com.parachord.shared.storage.StorageMigrationState,
    pendingStorageSwitch: SettingsViewModel.StorageSwitchPrompt?,
    onRefreshStorageVolumes: () -> Unit,
    onSelectStorageLocation: (com.parachord.shared.storage.StorageLocation) -> Unit,
    onConfirmStorageLocationSwitch: (com.parachord.shared.storage.StorageLocation) -> Unit,
    onDismissStorageSwitchPrompt: () -> Unit,
    streamCacheEnabled: Boolean,
    onStreamCacheEnabledChanged: (Boolean) -> Unit,
    streamCacheMaxBytes: Long,
    onStreamCacheMaxBytesChanged: (Long) -> Unit,
    streamCacheUsageBytes: Long,
    onClearStreamCache: () -> Unit,
    onRefreshStreamCacheUsage: () -> Unit,
    offlineWifiOnly: Boolean,
    onOfflineWifiOnlyChanged: (Boolean) -> Unit,
    preferDownloadedOverPriority: Boolean,
    onPreferDownloadedOverPriorityChanged: (Boolean) -> Unit,
    offlineStorageBytes: Long,
    offlineDownloadedTrackCount: Int,
    offlinePlaylistCount: Int,
    onClearAllOfflineDownloads: () -> Unit,
    volumeRows: List<VolumeRow>,
    resolverVolumeOffsets: Map<String, Int>,
    onResolverVolumeOffsetChanged: (String, Int) -> Unit,
    carHomeTileTap: com.parachord.shared.car.CarHomeTileTap,
    onCarHomeTileTapChanged: (com.parachord.shared.car.CarHomeTileTap) -> Unit,
    carVoiceAiIntent: Boolean,
    onCarVoiceAiIntentChanged: (Boolean) -> Unit,
) {
    LaunchedEffect(Unit) {
        onRefreshStorageVolumes()
        onRefreshStreamCacheUsage()
    }
    val isStorageMigrating = storageMigrationState is com.parachord.shared.storage.StorageMigrationState.Migrating
    when (val prompt = pendingStorageSwitch) {
        is SettingsViewModel.StorageSwitchPrompt.Confirm -> {
            val hasDownloads = prompt.decision.bytesToMove > 0L
            AlertDialog(
                onDismissRequest = onDismissStorageSwitchPrompt,
                title = {
                    Text(
                        com.parachord.shared.storage.StorageLocationCopy.confirmTitle(
                            target = prompt.target,
                            hasDownloadsToMove = hasDownloads,
                        ),
                    )
                },
                text = {
                    Text(
                        com.parachord.shared.storage.StorageLocationCopy.confirmBody(
                            target = prompt.target,
                            decision = prompt.decision,
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = { onConfirmStorageLocationSwitch(prompt.target) }) {
                        Text(
                            if (hasDownloads) {
                                com.parachord.shared.storage.StorageLocationCopy.CONFIRM_MOVE_BUTTON
                            } else {
                                com.parachord.shared.storage.StorageLocationCopy.CONFIRM_SWITCH_BUTTON
                            },
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissStorageSwitchPrompt) {
                        Text(com.parachord.shared.storage.StorageLocationCopy.CANCEL)
                    }
                },
            )
        }
        is SettingsViewModel.StorageSwitchPrompt.InsufficientSpace -> {
            AlertDialog(
                onDismissRequest = onDismissStorageSwitchPrompt,
                title = { Text(com.parachord.shared.storage.StorageLocationCopy.INSUFFICIENT_SPACE_TITLE) },
                text = {
                    Text(
                        com.parachord.shared.storage.StorageLocationCopy.insufficientSpaceMessage(
                            requiredBytes = prompt.requiredBytes,
                            availableBytes = prompt.availableBytes,
                            target = prompt.target,
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = onDismissStorageSwitchPrompt) {
                        Text(com.parachord.shared.storage.StorageLocationCopy.OK)
                    }
                },
            )
        }
        null -> Unit
    }
    var showClearOfflineConfirm by remember { mutableStateOf(false) }
    if (showClearOfflineConfirm) {
        AlertDialog(
            onDismissRequest = { showClearOfflineConfirm = false },
            title = { Text(com.parachord.shared.offline.OfflineCopy.CLEAR_ALL_CONFIRM_TITLE) },
            text = { Text(com.parachord.shared.offline.OfflineCopy.CLEAR_ALL_CONFIRM_BODY) },
            confirmButton = {
                TextButton(onClick = {
                    showClearOfflineConfirm = false
                    onClearAllOfflineDownloads()
                }) {
                    Text(
                        com.parachord.shared.offline.OfflineCopy.CLEAR_ALL_CONFIRM_BUTTON,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearOfflineConfirm = false }) {
                    Text(com.parachord.shared.offline.OfflineCopy.CANCEL)
                }
            },
        )
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item { SettingsGroupLabel("Appearance") }
        item {
            ListItem(
                headlineContent = { Text("Dark Mode") },
                supportingContent = {
                    Text(
                        when (themeMode) {
                            "light" -> "Always light"
                            "dark" -> "Always dark"
                            else -> "Follow system"
                        },
                    )
                },
                trailingContent = {
                    ThemeModeSelector(
                        currentMode = themeMode,
                        onModeChanged = onThemeModeChanged,
                    )
                },
            )
        }
        item { SettingsGroupLabel("Playback") }
        item {
            ListItem(
                headlineContent = { Text("Remember queue") },
                supportingContent = { Text("Restore your queue when the app restarts") },
                trailingContent = {
                    Switch(
                        checked = persistQueue,
                        onCheckedChange = onPersistQueueChanged,
                    )
                },
            )
        }
        // Desktop's Settings → General → Playback Quality (desktop's keys).
        // Which services follow it comes from the same shared rule as each
        // plug-in sheet's Playback quality line (`PlaybackQualityCopy`).
        item { SettingsGroupLabel("Playback Quality") }
        item {
            Text(
                playbackQualityCopy.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        items(com.parachord.shared.playback.drm.PlaybackQualityTier.ORDERED.size) { i ->
            val tier = com.parachord.shared.playback.drm.PlaybackQualityTier.ORDERED[i]
            ListItem(
                headlineContent = {
                    QualityLabelWithBadge(
                        label = tier.title,
                        iconName = tier.badgeIconName,
                        tint = MaterialTheme.colorScheme.onSurface,
                        badgeTint = MaterialTheme.colorScheme.onSurfaceVariant,
                        textStyle = MaterialTheme.typography.bodyLarge,
                        badgeHeight = 18.dp,
                    )
                },
                supportingContent = {
                    Text(tier.settingsDescription.replaceFirstChar { it.uppercase() })
                },
                trailingContent = {
                    androidx.compose.material3.RadioButton(
                        selected = playbackQuality == tier,
                        onClick = { onPlaybackQualityChanged(tier) },
                    )
                },
                modifier = Modifier.clickable { onPlaybackQualityChanged(tier) },
            )
        }
        item {
            ListItem(
                headlineContent = { Text("Adjust to your connection") },
                supportingContent = { Text(playbackQualityCopy.adjustHint) },
                trailingContent = { Switch(checked = playbackAbr, onCheckedChange = onPlaybackAbrChanged) },
            )
        }
        item {
            // Shown on every phone, so it can be turned on before connecting to a car
            // or speaker that plays Atmos; each play asks for Atmos only when something
            // can play it then (forDevice), and the hint says so when nothing can now.
            ListItem(
                headlineContent = { Text("Prefer Dolby Atmos mixes") },
                supportingContent = {
                    Text(
                        com.parachord.shared.playback.drm.PlaybackQualityCopy.atmosHintFor(
                            playbackQualityCopy.atmosHint,
                            audioCapabilities,
                        ),
                    )
                },
                trailingContent = { Switch(checked = playbackSpatial, onCheckedChange = onPlaybackSpatialChanged) },
            )
        }
        // Storage location (Internal storage vs removable SD card) for both
        // Stream Cache and Offline Playback.
        item { SettingsGroupLabel(com.parachord.shared.storage.StorageLocationCopy.SECTION_TITLE) }
        item {
            Text(
                text = com.parachord.shared.storage.StorageLocationCopy.SUMMARY,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (com.parachord.shared.storage.StorageLocationRules.isSelectedUnavailable(
                selected = selectedStorageLocation,
                internalStatus = internalStorageVolume,
                sdCardStatus = sdCardStorageVolume,
            )
        ) {
            item {
                Text(
                    text = com.parachord.shared.storage.StorageLocationCopy.unavailableNotice(selectedStorageLocation),
                    style = MaterialTheme.typography.bodySmall,
                    color = com.parachord.android.ui.theme.TextWarning,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
        item {
            val internalSelected = selectedStorageLocation == com.parachord.shared.storage.StorageLocation.INTERNAL
            val internalEnabled = !isStorageMigrating && internalStorageVolume.available
            ListItem(
                headlineContent = { Text(com.parachord.shared.storage.StorageLocationCopy.INTERNAL_LABEL) },
                supportingContent = {
                    Text(com.parachord.shared.storage.StorageLocationCopy.volumeSubtitle(internalStorageVolume))
                },
                trailingContent = {
                    androidx.compose.material3.RadioButton(
                        selected = internalSelected,
                        onClick = {
                            if (!internalSelected) {
                                onSelectStorageLocation(com.parachord.shared.storage.StorageLocation.INTERNAL)
                            }
                        },
                        enabled = internalEnabled,
                    )
                },
                modifier = Modifier
                    .alpha(if (internalEnabled) 1f else 0.5f)
                    .then(
                        if (internalEnabled && !internalSelected) {
                            Modifier.clickable {
                                onSelectStorageLocation(com.parachord.shared.storage.StorageLocation.INTERNAL)
                            }
                        } else {
                            Modifier
                        },
                    ),
            )
        }
        item {
            val sdSelected = selectedStorageLocation == com.parachord.shared.storage.StorageLocation.SD_CARD
            val sdEnabled = !isStorageMigrating && sdCardStorageVolume.available
            ListItem(
                headlineContent = { Text(com.parachord.shared.storage.StorageLocationCopy.SD_CARD_LABEL) },
                supportingContent = {
                    Text(com.parachord.shared.storage.StorageLocationCopy.volumeSubtitle(sdCardStorageVolume))
                },
                trailingContent = {
                    androidx.compose.material3.RadioButton(
                        selected = sdSelected,
                        onClick = {
                            if (!sdSelected) {
                                onSelectStorageLocation(com.parachord.shared.storage.StorageLocation.SD_CARD)
                            }
                        },
                        enabled = sdEnabled,
                    )
                },
                modifier = Modifier
                    .alpha(if (sdEnabled) 1f else 0.5f)
                    .then(
                        if (sdEnabled && !sdSelected) {
                            Modifier.clickable {
                                onSelectStorageLocation(com.parachord.shared.storage.StorageLocation.SD_CARD)
                            }
                        } else {
                            Modifier
                        },
                    ),
            )
        }
        if (storageMigrationState is com.parachord.shared.storage.StorageMigrationState.Migrating) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = com.parachord.shared.storage.StorageLocationCopy.migratingLabel(storageMigrationState),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (storageMigrationState.totalFiles > 0) {
                        val fraction = (storageMigrationState.filesMoved.toFloat() / storageMigrationState.totalFiles.toFloat())
                            .coerceIn(0f, 1f)
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
        // Stream cache (shared settings and copy; Subsonic and Amazon Music only).
        item { SettingsGroupLabel(com.parachord.shared.playback.PlaybackCacheCopy.SECTION_TITLE) }
        item {
            Text(
                text = com.parachord.shared.playback.PlaybackCacheCopy.DESCRIPTION,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        item {
            ListItem(
                headlineContent = { Text(com.parachord.shared.playback.PlaybackCacheCopy.ENABLE_LABEL) },
                supportingContent = { Text(com.parachord.shared.playback.PlaybackCacheCopy.ENABLE_HINT) },
                trailingContent = {
                    Switch(
                        checked = streamCacheEnabled,
                        onCheckedChange = onStreamCacheEnabledChanged,
                    )
                },
            )
        }
        item {
            Text(
                text = com.parachord.shared.playback.PlaybackCacheCopy.SIZE_LIMIT_TITLE,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .alpha(if (streamCacheEnabled) 1f else 0.5f),
            )
        }
        items(com.parachord.shared.playback.PlaybackCacheLimitPreset.ORDERED.size) { i ->
            val preset = com.parachord.shared.playback.PlaybackCacheLimitPreset.ORDERED[i]
            val selected = com.parachord.shared.playback.PlaybackCacheLimitPreset.fromBytes(streamCacheMaxBytes) == preset
            ListItem(
                headlineContent = { Text(preset.label) },
                trailingContent = {
                    androidx.compose.material3.RadioButton(
                        selected = selected,
                        onClick = { onStreamCacheMaxBytesChanged(preset.bytes) },
                        enabled = streamCacheEnabled,
                    )
                },
                modifier = Modifier
                    .alpha(if (streamCacheEnabled) 1f else 0.5f)
                    .then(
                        if (streamCacheEnabled) {
                            Modifier.clickable { onStreamCacheMaxBytesChanged(preset.bytes) }
                        } else {
                            Modifier
                        },
                    ),
            )
        }
        item {
            ListItem(
                headlineContent = { Text(com.parachord.shared.playback.PlaybackCacheCopy.USAGE_TITLE) },
                supportingContent = {
                    Text(
                        com.parachord.shared.playback.PlaybackCacheCopy.usageSummary(
                            usedBytes = streamCacheUsageBytes,
                            maxBytes = streamCacheMaxBytes,
                        ),
                    )
                },
                trailingContent = {
                    val canClearCache = streamCacheUsageBytes > 0L && !isStorageMigrating
                    TextButton(
                        onClick = onClearStreamCache,
                        enabled = canClearCache,
                    ) {
                        Text(
                            com.parachord.shared.playback.PlaybackCacheCopy.CLEAR_ACTION,
                            color = if (canClearCache) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            },
                        )
                    }
                },
            )
        }
        // Offline Playback (shared settings and copy).
        item { SettingsGroupLabel(com.parachord.shared.offline.OfflineCopy.SETTINGS_SECTION_TITLE) }
        item {
            Text(
                text = com.parachord.shared.offline.OfflineCopy.SETTINGS_DESCRIPTION,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        item {
            ListItem(
                headlineContent = { Text(com.parachord.shared.offline.OfflineCopy.WIFI_ONLY_LABEL) },
                supportingContent = { Text(com.parachord.shared.offline.OfflineCopy.WIFI_ONLY_HINT) },
                trailingContent = {
                    Switch(
                        checked = offlineWifiOnly,
                        onCheckedChange = onOfflineWifiOnlyChanged,
                    )
                },
            )
        }
        item {
            ListItem(
                headlineContent = { Text(com.parachord.shared.offline.OfflineCopy.PREFER_DOWNLOADED_LABEL) },
                supportingContent = { Text(com.parachord.shared.offline.OfflineCopy.PREFER_DOWNLOADED_HINT) },
                trailingContent = {
                    Switch(
                        checked = preferDownloadedOverPriority,
                        onCheckedChange = onPreferDownloadedOverPriorityChanged,
                    )
                },
            )
        }
        item {
            val hasOfflineData = offlineStorageBytes > 0L || offlineDownloadedTrackCount > 0 || offlinePlaylistCount > 0
            ListItem(
                headlineContent = { Text(com.parachord.shared.offline.OfflineCopy.STORAGE_TITLE) },
                supportingContent = {
                    Text(
                        com.parachord.shared.offline.OfflineCopy.storageSummary(
                            totalBytes = offlineStorageBytes,
                            downloadedTrackCount = offlineDownloadedTrackCount,
                            offlinePlaylistCount = offlinePlaylistCount,
                        ),
                    )
                },
                trailingContent = {
                    val canClearOffline = hasOfflineData && !isStorageMigrating
                    TextButton(
                        onClick = { showClearOfflineConfirm = true },
                        enabled = canClearOffline,
                    ) {
                        Text(
                            com.parachord.shared.offline.OfflineCopy.CLEAR_ALL_ACTION,
                            color = if (canClearOffline) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            },
                        )
                    }
                },
            )
        }
        // Volume Normalization (desktop's General tab, after Playback Quality):
        // per-plug-in loudness trim.
        if (volumeRows.isNotEmpty()) {
            item { SettingsGroupLabel("Volume Normalization") }
            item {
                Text(
                    text = "Balance loudness between different sources",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Text(
                    text = "Adjust each plug-in\u2019s volume to balance loudness. Negative values reduce volume for louder sources.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            items(volumeRows, key = { "vol-${it.id}" }) { (id, name, capabilities) ->
                // Android's Apple Music plays in a web page whose <audio>
                // element takes a volume (MusicKit's own `music.volume`
                // doesn't), so its row works here. Spotify plays at the
                // phone's volume, so its row reads "Phone volume".
                val control = ResolverVolume.controllability(
                    capabilities,
                    embedVolumeApplies = true,
                    webPlayerVolumeApplies = true,
                    playsAtPhoneVolume = ResolverVolume.playsAtPhoneVolume(id),
                )
                val controllable = control.controllable
                val reason = control.reason
                val offset = resolverVolumeOffsets[id] ?: 0
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .alpha(if (controllable) 1f else 0.5f),
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.width(96.dp),
                    )
                    Slider(
                        value = offset.toFloat(),
                        onValueChange = { onResolverVolumeOffsetChanged(id, it.roundToInt()) },
                        valueRange = ResolverVolume.MIN_OFFSET_DB.toFloat()..ResolverVolume.MAX_OFFSET_DB.toFloat(),
                        steps = (ResolverVolume.MAX_OFFSET_DB - ResolverVolume.MIN_OFFSET_DB) - 1,
                        enabled = controllable,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (controllable) "$offset dB" else (reason ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(72.dp),
                        textAlign = TextAlign.End,
                    )
                }
                // Why a device's row is off: nothing in the app can change it.
                if (control.tipKind == ResolverVolume.TipKind.DEVICE) {
                    Text(
                        text = control.tip(name) ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    )
                }
            }
        }
        // Android Auto and Android Automotive: what a tile on the car's Home does.
        item { SettingsGroupLabel(com.parachord.shared.car.CarSettingsCopy.SECTION_ANDROID) }
        item {
            Text(
                com.parachord.shared.car.CarSettingsCopy.HOME_TILES_TITLE,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        items(com.parachord.shared.car.CarHomeTileTap.entries.size) { i ->
            val tap = com.parachord.shared.car.CarHomeTileTap.entries[i]
            ListItem(
                headlineContent = { Text(com.parachord.shared.car.CarSettingsCopy.label(tap)) },
                supportingContent = { Text(com.parachord.shared.car.CarSettingsCopy.detail(tap)) },
                trailingContent = {
                    androidx.compose.material3.RadioButton(
                        selected = carHomeTileTap == tap,
                        onClick = { onCarHomeTileTapChanged(tap) },
                    )
                },
                modifier = Modifier.clickable { onCarHomeTileTapChanged(tap) },
            )
        }
        item {
            Text(
                com.parachord.shared.car.CarSettingsCopy.HOME_TILES_HINT,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        item {
            ListItem(
                headlineContent = { Text(com.parachord.shared.car.CarSettingsCopy.VOICE_AI_TITLE) },
                supportingContent = { Text(com.parachord.shared.car.CarSettingsCopy.VOICE_AI_HINT) },
                trailingContent = {
                    Switch(
                        checked = carVoiceAiIntent,
                        onCheckedChange = onCarVoiceAiIntentChanged,
                    )
                },
                modifier = Modifier.clickable { onCarVoiceAiIntentChanged(!carVoiceAiIntent) },
            )
        }
    }
}


// ── Sync Tab ───────────────────────────────────────────────────────

@Composable
private fun SyncTab(
    spotifyConnected: Boolean,
    appleMusicAuthorized: Boolean,
    appleMusicSyncEnabled: Boolean,
    onSetAppleMusicSyncEnabled: (Boolean) -> Unit,
    listenBrainzConnected: Boolean,
    listenBrainzSyncEnabled: Boolean,
    onSetListenBrainzSyncEnabled: (Boolean) -> Unit,
) {
    val syncViewModel: SyncViewModel = koinViewModel()
    val syncEnabled by syncViewModel.syncEnabled.collectAsStateWithLifecycle()
    val lastSyncAt by syncViewModel.lastSyncAt.collectAsStateWithLifecycle()
    val isSyncing by syncViewModel.isSyncing.collectAsStateWithLifecycle()
    val syncProgress by syncViewModel.syncProgress.collectAsStateWithLifecycle()
    val syncedSummaries by syncViewModel.syncedSummaries.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { syncViewModel.loadSyncedSummaries() }
    // N-way multimaster (dev) — toggle + shadow report. Same VM instance as the
    // screen (koinViewModel is nav-entry-scoped).
    val settingsViewModel: SettingsViewModel = koinViewModel()
    val nwayEnabled by settingsViewModel.nwayEnabled.collectAsStateWithLifecycle()
    val nwayShadowLog by settingsViewModel.nwayShadowLog.collectAsStateWithLifecycle()
    val shadowScanning by settingsViewModel.shadowScanning.collectAsStateWithLifecycle()
    val nwayPropagateEnabled by settingsViewModel.nwayPropagateEnabled.collectAsStateWithLifecycle()
    val nwayPropagationLog by settingsViewModel.nwayPropagationLog.collectAsStateWithLifecycle()
    val propagating by settingsViewModel.propagating.collectAsStateWithLifecycle()
    val migrationPreview by settingsViewModel.migrationPreview.collectAsStateWithLifecycle()
    val migrationReport by settingsViewModel.migrationReport.collectAsStateWithLifecycle()
    /** The provider whose "Stop syncing" keep-or-remove prompt is up, or null. */
    var stopSyncProviderId by remember { mutableStateOf<String?>(null) }
    /** When non-null, the per-provider "Configure what syncs" sheet (#266) is
     *  open for this provider (pull picker for Spotify/AM, push picker for LB). */
    var configSyncProviderId by remember { mutableStateOf<String?>(null) }
    /** When non-null, the config sheet is open as a first-time ENABLE gate for
     *  this provider — sync isn't actually turned on until the user taps Done
     *  (cleared without enabling if they cancel). Drives the optimistic toggle. */
    var pendingEnableProviderId by remember { mutableStateOf<String?>(null) }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        // Sync status + global "Sync now" (#303) — one action that syncs every
        // enabled service; disabled while a sync runs (no more "already syncing").
        if (spotifyConnected || appleMusicAuthorized || listenBrainzConnected) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        if (isSyncing) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    run {
                                        // Show WHAT is syncing (the phase/message), not
                                        // just bare counters. Prefer the engine's
                                        // descriptive message; fall back to the phase.
                                        val title = syncProgress.message.ifBlank {
                                            when (syncProgress.phase.name) {
                                                "TRACKS" -> "Syncing tracks"
                                                "ALBUMS" -> "Syncing albums"
                                                "ARTISTS" -> "Syncing artists"
                                                "PLAYLISTS" -> "Syncing playlists"
                                                else -> "Syncing…"
                                            }
                                        }
                                        if (syncProgress.total > 0) "$title (${syncProgress.current}/${syncProgress.total})"
                                        else title
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Text(
                                "Last synced: ${formatRelativeTime(lastSyncAt)}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { syncViewModel.syncNow() },
                            // Disabled when no service is actually enabled to sync.
                            enabled = !isSyncing &&
                                (syncEnabled || appleMusicSyncEnabled || listenBrainzSyncEnabled),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(if (isSyncing) "Syncing…" else "Sync now")
                        }
                    }
                }
            }
        }

        // Spotify Sync section — only shown when Spotify is connected
        if (spotifyConnected) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item { SettingsGroupLabel("Spotify Sync") }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        // Sync enable/disable toggle
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (syncEnabled) "Syncing enabled" else "Syncing disabled",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    if (syncEnabled && syncedSummaries["spotify"].orEmpty().isNotEmpty())
                                        "Syncing: ${syncedSummaries["spotify"]}"
                                    else "Sync your saved tracks, albums, artists, and playlists.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                // Optimistically ON while confirming in the config
                                // sheet; reverts if the user cancels.
                                checked = syncEnabled || pendingEnableProviderId == "spotify",
                                onCheckedChange = { enabled ->
                                    if (enabled) {
                                        // Gate: open the config sheet first; sync
                                        // only enables when they tap Done.
                                        pendingEnableProviderId = "spotify"
                                        configSyncProviderId = "spotify"
                                    } else {
                                        stopSyncProviderId = "spotify"
                                    }
                                },
                            )
                        }

                        // Last synced timestamp
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            "Last synced: ${formatRelativeTime(lastSyncAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        if (syncEnabled) {
                            Spacer(modifier = Modifier.height(16.dp))
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Spacer(modifier = Modifier.height(16.dp))

                            // Configure what syncs — per-provider picker (#266).
                            // Choose which of your Spotify playlists to import.
                            OutlinedButton(
                                onClick = { configSyncProviderId = "spotify" },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text("Configure what syncs")
                            }
                        }
                    }
                }
            }
        }

        // ── Apple Music Sync section (Phase 6) ───────────────────────
        // Mirrors the Spotify Sync section above. Only shown when
        // Apple Music is authorized (MUT present); the toggle writes
        // to enabled_sync_providers, which the multi-provider sync
        // engine from Phases 4.5 + 5 reads on every cycle.
        //
        // Per Decision D1, Phase 6 ships a single global enable/disable
        // toggle for AM — per-playlist selection is deferred to a
        // follow-up. Enabling AM here means "sync every AM library
        // playlist + push every locally-eligible playlist with AM
        // track IDs to AM."
        if (appleMusicAuthorized) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item { SettingsGroupLabel("Apple Music Sync") }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (appleMusicSyncEnabled) "Syncing enabled" else "Syncing disabled",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    if (appleMusicSyncEnabled && syncedSummaries["applemusic"].orEmpty().isNotEmpty())
                                        "Syncing: ${syncedSummaries["applemusic"]}"
                                    else "Sync your Apple Music library and playlists.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // Toggle ON opens the setup wizard (first-time axis
                            // selection); OFF disables AM sync directly.
                            Switch(
                                checked = appleMusicSyncEnabled || pendingEnableProviderId == "applemusic",
                                onCheckedChange = { enabled ->
                                    if (enabled) {
                                        // Gate: confirm what syncs before enabling.
                                        pendingEnableProviderId = "applemusic"
                                        configSyncProviderId = "applemusic"
                                    } else {
                                        stopSyncProviderId = "applemusic"
                                    }
                                },
                            )
                        }
                        if (appleMusicSyncEnabled) {
                            Spacer(modifier = Modifier.height(16.dp))
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            OutlinedButton(
                                onClick = { configSyncProviderId = "applemusic" },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text("Configure what syncs")
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                "Note: Apple Music's API doesn't allow Parachord to delete or " +
                                    "rename playlists, or remove tracks from a playlist. Those " +
                                    "actions silently no-op on Apple Music — make those changes in " +
                                    "the Music app instead.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // ── ListenBrainz Sync section (Task 19) ──────────────────────
        // Only shown when LB is authorized (token present). Toggle
        // writes to enabled_sync_providers, which the multi-provider
        // sync engine reads on every cycle. Loved tracks already sync
        // separately via the scrobbler love-push pipeline — this
        // controls playlist sync (pushing Parachord-curated playlists
        // up to the user's LB profile).
        if (listenBrainzConnected) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item { SettingsGroupLabel("ListenBrainz Sync") }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (listenBrainzSyncEnabled) "Syncing enabled" else "Syncing disabled",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    if (listenBrainzSyncEnabled && syncedSummaries["listenbrainz"].orEmpty().isNotEmpty())
                                        "Syncing: ${syncedSummaries["listenbrainz"]}"
                                    else "Pushes Parachord-curated playlists to your ListenBrainz " +
                                        "profile. Loved tracks sync separately via scrobblers.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = listenBrainzSyncEnabled || pendingEnableProviderId == "listenbrainz",
                                onCheckedChange = { enabled ->
                                    if (enabled) {
                                        // Gate: confirm what syncs before enabling.
                                        pendingEnableProviderId = "listenbrainz"
                                        configSyncProviderId = "listenbrainz"
                                    } else {
                                        stopSyncProviderId = "listenbrainz"
                                    }
                                },
                            )
                        }
                        // Configure what syncs — push picker (#266): All / Choose /
                        // None over the local playlists eligible to mirror to LB.
                        if (listenBrainzSyncEnabled) {
                            Spacer(modifier = Modifier.height(16.dp))
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            OutlinedButton(
                                onClick = { configSyncProviderId = "listenbrainz" },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text("Configure what syncs")
                            }
                        }
                    }
                }
            }
        }

        // ── New sync engine — opt-in migration (ALL builds) ─────────
        // User-facing preview → accept flow (desktop parity, parachord#911 /
        // v0.9.5). Nothing is armed until the user accepts; accept flips
        // sync_engine_mode='new'. The MigrationPreviewDialog (rendered later in
        // this composable, outside any build gate) drives the diff/accept/report
        // UI. The shadow-mode + propagation toggles further down stay DEV-only —
        // validation tooling users never need.
        item { Spacer(modifier = Modifier.height(8.dp)) }
        item { SettingsGroupLabel("New sync engine") }
        item {
            ListItem(
                headlineContent = { Text("Use new sync (preview)") },
                supportingContent = {
                    Text(
                        "Make playlist edits round-trip across every service instead of one " +
                            "always winning. Preview exactly what switching would change — then " +
                            "accept, report a problem, or cancel. Nothing changes until you accept, " +
                            "and you can switch back anytime.",
                    )
                },
                trailingContent = {
                    Button(onClick = { settingsViewModel.openMigrationPreview() }) { Text("Preview") }
                },
            )
        }

        // ── N-way shadow + propagation (DEV ONLY) ────────────────────
        // Dev validation only: continuous dry-run logging + scoped real-write
        // testing. The preview → accept entry above is the real user path.
        if (BuildConfig.DEBUG) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item { SettingsGroupLabel("Developer · sync engine") }
            item {
                ListItem(
                    headlineContent = { Text("N-way shadow mode") },
                    supportingContent = {
                        Text(
                            "Runs the multimaster merge in shadow on every sync — logs what " +
                                "it WOULD push, but pushes nothing. Dev validation only.",
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = nwayEnabled,
                            onCheckedChange = { settingsViewModel.setNwayEnabled(it) },
                        )
                    },
                )
            }
            if (nwayEnabled) {
                item {
                    Button(
                        onClick = { settingsViewModel.runShadowScan() },
                        enabled = !shadowScanning,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        Text(if (shadowScanning) "Scanning…" else "Run shadow scan")
                    }
                }
                if (nwayShadowLog.isEmpty()) {
                    item {
                        Text(
                            "No pending changes. Run a shadow scan — it lists only playlists " +
                                "where a copy diverged from the baseline (cheap: one list call " +
                                "per provider, no pushes).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    items(nwayShadowLog) { entry ->
                        ListItem(
                            headlineContent = {
                                Text(if (entry.massChange) "⚠️ ${entry.playlistName}" else entry.playlistName)
                            },
                            supportingContent = {
                                Text(
                                    "changed: ${entry.changedCopies.joinToString().ifEmpty { "—" }}\n" +
                                        "→ merged ${entry.mergedCount} track(s), " +
                                        "would push to: ${entry.wouldPushTo.joinToString().ifEmpty { "none" }}" +
                                        (if (entry.dropPercent > 0) " · drop ${entry.dropPercent}%" else "") +
                                        (if (entry.massChange) " · MASS-CHANGE, would abort" else ""),
                                )
                            },
                        )
                    }
                }

                // ── Propagation (REAL writes, stricter opt-in) ──────────
                item { Spacer(modifier = Modifier.height(8.dp)) }
                item { SettingsGroupLabel("Developer · N-way propagation (writes)") }
                item {
                    ListItem(
                        headlineContent = { Text("Enable real writes") },
                        supportingContent = {
                            Text(
                                "Lets propagation PUSH the merged tracklist to your real " +
                                    "Spotify / Apple Music / ListenBrainz playlists. Leave OFF to " +
                                    "preview only. Dry-run works without this.",
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = nwayPropagateEnabled,
                                onCheckedChange = { settingsViewModel.setNwayPropagateEnabled(it) },
                            )
                        },
                    )
                }
                item {
                    Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Button(
                            onClick = { settingsViewModel.runPropagation(dryRun = true) },
                            enabled = !propagating,
                        ) {
                            Text(if (propagating) "Running…" else "Dry-run")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { settingsViewModel.runPropagation(dryRun = false) },
                            enabled = !propagating && nwayPropagateEnabled,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text("Run writes")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { settingsViewModel.resetNwayState() },
                            enabled = !propagating,
                        ) {
                            Text("Reset state")
                        }
                    }
                }
                if (nwayPropagationLog.isEmpty()) {
                    item {
                        Text(
                            "No propagation outcome yet. Dry-run previews what WOULD be pushed " +
                                "(no writes); review it on your real library before enabling writes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    items(nwayPropagationLog) { entry ->
                        val badge = when (entry.status) {
                            "pushed" -> "✅"
                            "would-push" -> "👁"
                            "partial" -> "◑"
                            "total-wipe-abort", "partial-abort" -> "⚠️"
                            else -> "•"
                        }
                        ListItem(
                            headlineContent = { Text("$badge ${entry.playlistName}") },
                            supportingContent = {
                                Text(
                                    "${entry.status} · merged ${entry.mergedCount} track(s) → " +
                                        "targets: ${entry.pushTargets.joinToString().ifEmpty { "none" }}" +
                                        (if (entry.pendingAdds > 0) " · ${entry.pendingAdds} pending" else "") +
                                        (if (entry.unsupportedRemoves > 0) " · ${entry.unsupportedRemoves} not-removable" else ""),
                                )
                            },
                            trailingContent = {
                                // Scoped real-write: push THIS playlist only (needs
                                // the writes toggle on) — validate one before the
                                // full run.
                                TextButton(
                                    onClick = {
                                        settingsViewModel.runPropagationForPlaylist(
                                            entry.localPlaylistId,
                                            dryRun = false,
                                        )
                                    },
                                    enabled = !propagating && nwayPropagateEnabled,
                                ) {
                                    Text("Push this")
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    // Per-provider "Configure what syncs" sheet (#266) — pull picker for
    // Spotify / Apple Music, push picker for ListenBrainz.
    configSyncProviderId?.let { pid ->
        ProviderSyncConfigSheet(
            providerId = pid,
            // Done in a first-time ENABLE gate actually turns sync on; a plain
            // "Configure what syncs" open (no pending) just persists + closes.
            onDone = { pendingEnableProviderId?.let { syncViewModel.enableProviderFromConfig(it) } },
            onDismiss = {
                configSyncProviderId = null
                pendingEnableProviderId = null
            },
            viewModel = syncViewModel,
        )
    }

    // Stop syncing confirmation dialog
    // Migration preview (#289 brick #5) — the dialog + the "Report a problem"
    // effect (copy the body to the clipboard, then open the prefilled issue).
    MigrationPreviewDialog(
        state = migrationPreview,
        onAccept = { settingsViewModel.acceptMigration() },
        onReport = { settingsViewModel.reportMigrationProblem() },
        onCancel = { settingsViewModel.cancelMigration() },
    )
    val migrationClipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val migrationUriHandler = LocalUriHandler.current
    LaunchedEffect(migrationReport) {
        val report = migrationReport ?: return@LaunchedEffect
        migrationClipboard.setText(androidx.compose.ui.text.AnnotatedString(report.body))
        runCatching { migrationUriHandler.openUri(report.githubUrl) }
        settingsViewModel.clearMigrationReport()
    }

    stopSyncProviderId?.let { stopId ->
        AlertDialog(
            onDismissRequest = { stopSyncProviderId = null },
            containerColor = ModalBg,
            titleContentColor = ModalTextActive,
            textContentColor = ModalTextPrimary,
            title = { Text("Stop syncing ${com.parachord.shared.playback.resolverDisplayName(stopId)}?") },
            text = { Text("Do you want to keep or remove the synced items from your Collection?") },
            confirmButton = {
                TextButton(onClick = {
                    syncViewModel.stopSyncing(stopId, removeItems = true)
                    stopSyncProviderId = null
                }) { Text("Remove Items", color = Color(0xFFEF4444)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    syncViewModel.stopSyncing(stopId, removeItems = false)
                    stopSyncProviderId = null
                }) { Text("Keep Items", color = ModalTextPrimary) }
            },
        )
    }
}

private fun formatRelativeTime(timestamp: Long): String =
    com.parachord.shared.sync.SyncStatusText.lastSynced(timestamp)

// ── About Tab ──────────────────────────────────────────────────────

@Composable
private fun AboutTab() {
    val uriHandler = LocalUriHandler.current
    val accent = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsStore = org.koin.compose.koinInject<com.parachord.shared.settings.SettingsStore>()
    var exportingLogs by remember { mutableStateOf(false) }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Parachord",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Version ${com.parachord.android.BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Short line about the car this runs on, when it is one: which
                // media UI draws Parachord's browse tree, and whether a Car App
                // Library templates host is present (Parachord no longer drives
                // its car UI through one — templated media apps are beta-only).
                val carHost = remember { com.parachord.android.car.CarHostInfo.of(context) }
                if (carHost.isCar) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = buildString {
                            append("Android Automotive")
                            carHost.mediaCenter?.let { append(" · Media Center $it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = tertiary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = carHost.templatesHost
                            ?.let { "Templates host $it · not used" }
                            ?: "No templates host",
                        style = MaterialTheme.typography.bodySmall,
                        color = tertiary,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))

                // Tagline + Tomahawk link — mirrors desktop exactly. Built
                // with AnnotatedString so the inline link gets the accent
                // color and click target without dropping out of a single
                // centered paragraph.
                val tomahawkUrl = "https://github.com/tomahawk-player/tomahawk"
                val tagline = buildAnnotatedString {
                    append("A modern multi-source music player inspired by ")
                    pushStringAnnotation(tag = "URL", annotation = tomahawkUrl)
                    withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Medium)) {
                        append("Tomahawk")
                    }
                    pop()
                    append(".")
                }
                ClickableText(
                    text = tagline,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    ),
                    modifier = Modifier.padding(horizontal = 32.dp),
                    onClick = { offset ->
                        tagline.getStringAnnotations("URL", offset, offset)
                            .firstOrNull()?.let { uriHandler.openUri(it.item) }
                    },
                )

                Spacer(modifier = Modifier.height(24.dp))

                // Report a bug with logs — opens a prefilled GitHub issue that
                // carries the recent app exits and the newest log lines, so
                // reporters don't need adb (#327 follow-up). The full log is
                // too big for a new-issue URL, so it also goes to the clipboard.
                // No tokens are included.
                OutlinedButton(
                    onClick = {
                        if (exportingLogs) return@OutlinedButton
                        exportingLogs = true
                        scope.launch {
                            val report = DiagnosticLogExporter(context, settingsStore).prepareBugReport()
                            exportingLogs = false
                            if (report != null) {
                                android.widget.Toast.makeText(
                                    context,
                                    "Recent logs are in the issue. The full log is on your clipboard.",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                try {
                                    uriHandler.openUri(report.issueUrl)
                                } catch (e: Exception) {
                                    android.widget.Toast.makeText(
                                        context, "Couldn't open GitHub", android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            } else {
                                android.widget.Toast.makeText(
                                    context, "Couldn't collect logs", android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    if (exportingLogs) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Collecting…")
                    } else {
                        Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Report a bug with logs")
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Copies your logs and opens a prefilled GitHub issue — just paste and describe the problem. No account tokens are included.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tertiary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )

                Spacer(modifier = Modifier.height(32.dp))
                Box(
                    modifier = Modifier
                        .width(64.dp)
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
                Spacer(modifier = Modifier.height(32.dp))

                // Open Source section — same copy as desktop, retargeted
                // for the Android stack and repo.
                Text(
                    text = "OPEN SOURCE SOFTWARE",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = tertiary,
                    letterSpacing = 1.2.sp,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Built with Kotlin, Jetpack Compose, and Material 3",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "View on GitHub →",
                    style = MaterialTheme.typography.bodySmall,
                    color = accent,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable {
                        uriHandler.openUri("https://github.com/Parachord/parachord-mobile")
                    },
                )

                Spacer(modifier = Modifier.height(24.dp))

                // Copyright + license — auto-updates the year so we don't
                // ship a stale `© 2026` past New Year's.
                val year = remember { java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) }
                Text(
                    text = "© $year Jason Herskowitz. All rights reserved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tertiary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Licensed under the MIT License",
                    style = MaterialTheme.typography.bodySmall,
                    color = tertiary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

// ── Theme Mode Selector ────────────────────────────────────────────

@Composable
private fun ThemeModeSelector(
    currentMode: String,
    onModeChanged: (String) -> Unit,
) {
    val modes = listOf("system" to "Auto", "light" to "Light", "dark" to "Dark")
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        modes.forEach { (value, label) ->
            FilterChip(
                selected = currentMode == value,
                onClick = { onModeChanged(value) },
                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
                    selectedLabelColor = MaterialTheme.colorScheme.primary,
                ),
            )
        }
    }
}
