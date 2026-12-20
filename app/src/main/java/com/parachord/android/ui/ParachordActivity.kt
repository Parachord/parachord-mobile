package com.parachord.android.ui

import com.parachord.android.ui.navigation.isShowing
import com.parachord.android.ui.navigation.openArtist
import com.parachord.android.ui.navigation.openPage
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.koin.androidx.compose.koinViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import com.parachord.android.playback.showsLoading
import com.parachord.android.ui.navigation.bottomNavSelected
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.parachord.android.auth.OAuthManager
import com.parachord.android.car.CarActivityMode
import com.parachord.android.car.carActivityMode
import com.parachord.android.car.shouldFinishAfterVoiceSearch
import com.parachord.android.car.shouldForwardNonAuthDeepLink
import com.parachord.android.deeplink.DeepLinkNavEvent
import com.parachord.android.deeplink.DeepLinkViewModel
import com.parachord.android.deeplink.LaunchIntentPolicy
import com.parachord.android.data.store.SettingsStore
import com.parachord.android.playback.effectiveArtwork
import com.parachord.android.playback.handlers.MusicKitWebBridge
import com.parachord.android.ui.components.edgeSwipes
import com.parachord.android.ui.components.ActionOverlay
import com.parachord.android.ui.components.NetworkBanner
import com.parachord.android.ui.components.CreatePlaylistDialog
import com.parachord.android.ui.components.DeepLinkConfirmationDialog
import com.parachord.android.ui.components.ImportPlaylistDialog
import com.parachord.android.ui.components.SpotifyDevicePickerDialog
import com.parachord.android.ui.components.DrawerContent
import com.parachord.android.ui.components.MiniPlayer
import com.parachord.android.ui.components.MiniPlayerLoading
import com.parachord.android.ui.components.ParachordIcon
import com.parachord.android.ui.navigation.BottomNavItem
import com.parachord.android.ui.navigation.ParachordNavHost
import com.parachord.android.ui.navigation.Routes
import com.parachord.android.ui.screens.settings.SettingsScreen
import com.parachord.android.ui.theme.LocalResolverOrder
import com.parachord.android.ui.theme.ParachordTheme
import com.parachord.shared.ui.LayoutRules
import com.parachord.android.ui.theme.PlayerSurface
import androidx.compose.foundation.layout.widthIn
import org.koin.android.ext.android.inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Concrete main Activity for the full Parachord UI.
 *
 * On a phone the launcher `<activity-alias>` `.ui.MainActivity` ends up here (via
 * [com.parachord.android.car.CarLaunchActivity]), so existing home-screen
 * shortcuts keep working. On a car that alias opens the car's Media Center instead
 * (and Play's `automotiveRelease` bundle strips the alias altogether), and this
 * activity is reached from Media Center's gear (`ACTION_APPLICATION_PREFERENCES`)
 * in [CarActivityMode.SETTINGS_ONLY] — rendering only [SettingsScreen] and sign-in
 * flows while parked (no `distractionOptimized`, so AAOS blocks starting it while
 * driving, and [com.parachord.android.car.CarDrivingExitGuard] finishes it if
 * driving starts).
 */
class ParachordActivity : ComponentActivity() {

    private val oAuthManager: OAuthManager by inject()
    private val lockedLinkNotifier: com.parachord.android.deeplink.LockedLinkNotifier by inject()
    private val musicKitBridge: MusicKitWebBridge by inject()
    private val settingsStore: SettingsStore by inject()
    private val announcementsRepository: com.parachord.shared.repository.AnnouncementsRepository by inject()
    private val backgroundSweeper: com.parachord.android.resolver.BackgroundResolveSweeper by inject()

    private val activityMode: CarActivityMode by lazy(LazyThreadSafetyMode.NONE) {
        carActivityMode(packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE))
    }

    /** Pending deep link URI stored for the composable to process. */
    internal val pendingDeepLink = MutableStateFlow<Uri?>(null)

    /**
     * Runtime POST_NOTIFICATIONS request, registered as an Activity Result
     * launcher so it can be invoked from [onCreate]. The result is
     * intentionally ignored — granted means the next playback notification
     * will surface as expected; denied means the user can grant later via
     * Settings → Apps → Parachord → Notifications. The OS rate-limits
     * repeat prompts on its own, so we don't add app-side gating.
     */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* no-op */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.parachord.android.car.CarDrivingExitGuard.attach(this)
        enableEdgeToEdge()
        // Handle the launch link once. A recreate (rotation) or a relaunch
        // from Recents hands back the same intent; replaying a play link
        // would interrupt what's playing. New links come via onNewIntent.
        if (LaunchIntentPolicy.shouldHandleOnCreate(
                isRestoring = savedInstanceState != null,
                intentFlags = intent?.flags ?: 0,
            )
        ) {
            handleDeepLink(intent)
        }
        if (isFinishing) return
        requestNotificationPermissionIfNeeded()
        val mode = activityMode
        setContent {
            ParachordApp(
                mode = mode,
                onClose = { finish() },
            )
        }
    }

    /**
     * Android 13+ (API 33) made POST_NOTIFICATIONS a runtime permission.
     * Until the user grants it, the OS silently drops every notification
     * the app posts — including the MediaSession transport notification
     * that shows playback controls on the lockscreen. Without this prompt,
     * users see nothing on the lockscreen even while music is playing.
     * Older Android versions get the permission at install time, so this
     * is a no-op there.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        // Desktop's idle background pre-resolution, while Parachord is on screen.
        backgroundSweeper.setForeground(true)
        musicKitBridge.setActivity(this)
        // Auto-configure MusicKit on launch if the user has previously set up Apple Music.
        // configure() restores the saved Music User Token, so no login popup is needed.
        if (!musicKitBridge.configured.value) {
            CoroutineScope(Dispatchers.IO).launch {
                val devToken = settingsStore.getAppleMusicDeveloperToken()
                if (!devToken.isNullOrBlank()) {
                    musicKitBridge.configure()
                }
            }
        }
        // Announcements feed (#127). Gated to 6h since last successful fetch
        // so we don't slam the endpoint on every foreground return — the
        // server caches at s-maxage=60 but our own gate is the polite floor.
        // Fire-and-forget: failures inside refreshIfStale() are swallowed.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                announcementsRepository.refreshIfStale()
            } catch (_: Exception) { /* swallow */ }
        }
        // Proactive Spotify token refresh when within the 5-minute expiry
        // window. Without this, the first signal that a refresh token is
        // dead is when the user taps play and waits in silence for ~23s.
        // Doing it on foreground shifts the discovery to "open app → banner
        // immediately appears". Fire-and-forget; the kill-switch flag in
        // OAuthManager handles all error cases.
        proactiveSpotifyTokenRefreshIfNeeded()
    }

    private fun proactiveSpotifyTokenRefreshIfNeeded() {
        // No point hammering if the session already knows the refresh
        // token is dead — the banner is already showing.
        if (oAuthManager.spotifyReauthRequired.value) return
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (settingsStore.getSpotifyRefreshToken().isNullOrBlank()) return@launch
                val expiresAt = settingsStore.getSpotifyAccessTokenExpiresAt()
                // expiresAt == 0L means we don't know — treat as "refresh
                // now" since the user's earlier session may have predated
                // the expiry-tracking persistence.
                val withinWindow = expiresAt == 0L ||
                    expiresAt - System.currentTimeMillis() < 5 * 60 * 1000L
                if (!withinWindow) return@launch
                oAuthManager.refreshSpotifyToken()
            } catch (_: com.parachord.android.auth.SpotifyReauthRequiredException) {
                // Kill-switch already tripped the StateFlow → banner shows.
            } catch (_: Exception) { /* swallow */ }
        }
    }

    /** Touches pause the background sweep for a few seconds (desktop's activity gate). */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        backgroundSweeper.noteUserActivity()
        return super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        super.onPause()
        backgroundSweeper.setForeground(false)
        musicKitBridge.setActivity(null)
    }

    // NOTE: We intentionally do NOT override onStop() to call keepAlive().
    // WebView.onResume()/resumeTimers() can block the main thread when the
    // Chromium renderer is being suspended, causing a background ANR that
    // kills the process. The brief WebView stutter on screen-off (~500ms)
    // recovers on its own and is far less harmful than a process kill.
    // keepAlive() is called from MusicKitWebBridge.play() instead, which
    // runs while the app is in the foreground.

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        // "Play X on Parachord" from an assistant: the same voice path as Android Auto's.
        if (intent?.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            // Locked, Android treats Parachord as a background app (no playback
            // foreground, no network, no audio focus), as for a play link: ask to
            // unlock instead (LockedLinkNotifier). The car's own voice path is the
            // media session, which is unaffected.
            if (lockedLinkNotifier.isLocked()) {
                lockedLinkNotifier.notifyUnlockToPlayVoice(intent)
            } else {
                startService(
                    Intent(this, com.parachord.android.playback.PlaybackService::class.java).apply {
                        action = com.parachord.android.playback.PlaybackService.ACTION_VOICE_SEARCH
                        putExtra(com.parachord.android.playback.PlaybackService.EXTRA_VOICE_QUERY, intent.getStringExtra(android.app.SearchManager.QUERY) ?: "")
                        putExtra(com.parachord.android.playback.PlaybackService.EXTRA_VOICE_EXTRAS, intent.extras)
                    }
                )
            }
            if (shouldFinishAfterVoiceSearch(activityMode)) {
                finish()
            }
            return
        }
        val uri = resolveLaunchUri(intent) ?: return
        // Auth callbacks go directly to OAuthManager (fast path)
        if (uri.scheme == "parachord" && uri.host == "auth") {
            CoroutineScope(Dispatchers.IO).launch {
                oAuthManager.handleRedirect(uri)
            }
            return
        }
        if (!shouldForwardNonAuthDeepLink(activityMode)) return
        // Store for the composable-scoped ViewModel to process
        pendingDeepLink.value = uri
    }

    companion object {
        /**
         * Maps an incoming Activity [intent] (Media Center's Settings gear,
         * share sheet `ACTION_SEND`, or `ACTION_VIEW` deep link) to the URI
         * `DeepLinkViewModel` handles, or null when the intent carries none.
         */
        internal fun resolveLaunchUri(intent: Intent?): Uri? {
            if (intent == null) return null
            // AAOS Media Center's top-right Settings gear (and Android App Info ->
            // Additional settings) launches with ACTION_APPLICATION_PREFERENCES.
            if (intent.action == Intent.ACTION_APPLICATION_PREFERENCES) {
                return Uri.parse("parachord://settings")
            }
            // Handle ACTION_SEND from the share sheet (user shared a URL from
            // another app like Spotify, Apple Music, or a browser)
            if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!sharedText.isNullOrBlank()) {
                    val url = extractUrl(sharedText)
                    if (url != null) return Uri.parse(url)
                }
                return null
            }
            return intent.data
        }

        /** Extract the first URL from shared text (which may include extra context). */
        private fun extractUrl(text: String): String? {
            // Common patterns: "Check out X on Spotify https://open.spotify.com/..."
            val urlRegex = Regex("""https?://[^\s]+""")
            return urlRegex.find(text)?.value
        }
    }
}

@Composable
internal fun ParachordApp(
    mode: CarActivityMode = CarActivityMode.FULL_APP,
    onClose: () -> Unit = {},
) {
    val mainViewModel: MainViewModel = koinViewModel()
    val themeMode by mainViewModel.themeMode.collectAsStateWithLifecycle()
    val darkTheme = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }

    val resolverOrder by mainViewModel.resolverOrder.collectAsStateWithLifecycle()
    val notPlaying by org.koin.compose.koinInject<com.parachord.shared.plugin.PluginStatusStore>()
        .notPlaying.collectAsStateWithLifecycle()
    // The services the user can play from (Home's `playbackResolvers`, desktop's
    // `playbackResolvers`): their count sizes every track row's icon column.
    val playbackResolvers by org.koin.compose.koinInject<com.parachord.shared.home.HomeSources>()
        .playbackResolvers.collectAsStateWithLifecycle(initialValue = emptyList())
    val sourceColumnWidth = com.parachord.shared.ui.TrackRowRules.sourceColumnWidth(playbackResolvers.size).dp
    val resolverCache = org.koin.compose.koinInject<com.parachord.android.resolver.TrackResolverCache>()
    val rowResolvers = resolverCache.trackResolvers.collectAsStateWithLifecycle()
    val rowDurations = resolverCache.trackSourceDurations.collectAsStateWithLifecycle()
    val rowLooking = resolverCache.lookingSources.collectAsStateWithLifecycle()
    val trackRowCache = androidx.compose.runtime.remember(rowResolvers, rowDurations, rowLooking) {
        com.parachord.android.ui.theme.TrackRowCache(rowResolvers, rowDurations, rowLooking)
    }

    ParachordTheme(darkTheme = darkTheme) {
        CompositionLocalProvider(
            LocalResolverOrder provides resolverOrder,
            com.parachord.android.ui.theme.LocalNotPlaying provides notPlaying,
            com.parachord.android.ui.theme.LocalPlaybackResolvers provides playbackResolvers,
            com.parachord.android.ui.theme.LocalSourceColumnWidth provides sourceColumnWidth,
            com.parachord.android.ui.theme.LocalTrackRowCache provides trackRowCache,
        ) {
            when (mode) {
                CarActivityMode.SETTINGS_ONLY -> ParachordCarSettingsContent(
                    mainViewModel = mainViewModel,
                    onBack = onClose,
                )
                CarActivityMode.FULL_APP -> ParachordAppContent(mainViewModel)
            }
        }
    }
}

private data class ParachordSnackbarHosts(
    val playback: androidx.compose.material3.SnackbarHostState,
    val status: androidx.compose.material3.SnackbarHostState,
)

/**
 * Shared activity-level overlays (toasts, notice snackbars, Spotify device
 * picker, and plugin sign-in prompt) used by both the phone shell and the
 * AAOS parked Settings-only host.
 */
@Composable
private fun rememberParachordActivityOverlays(
    mainViewModel: MainViewModel,
    onOpenPluginSettings: (String) -> Unit,
): ParachordSnackbarHosts {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        mainViewModel.toastEvents.collect { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    // Playback messages with an action ("Open in SoundCloud" for a track its
    // widget won't play).
    val playbackSnackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    // Messages raised while no screen showed (a playlist whose source is gone,
    // found by the background worker, #872): shown straight in the snackbar
    // while the activity is started, and removed only once shown (shared
    // `PendingNotices.deliver`). Not through the playback notices' flow, which
    // has no replay and would drop one emitted before its collector started.
    val pendingNotices = org.koin.compose.koinInject<com.parachord.shared.ui.PendingNotices>()
    val noticeLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(noticeLifecycle) {
        noticeLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            pendingNotices.deliver { message ->
                playbackSnackbarHostState.showSnackbar(message = message, withDismissAction = true)
            }
        }
    }
    LaunchedEffect(Unit) {
        mainViewModel.playbackNotices.collect { notice ->
            val result = playbackSnackbarHostState.showSnackbar(
                message = notice.message,
                actionLabel = notice.actionLabel,
                withDismissAction = notice.actionLabel == null,
                duration = if (notice.actionLabel != null) {
                    androidx.compose.material3.SnackbarDuration.Long
                } else {
                    androidx.compose.material3.SnackbarDuration.Short
                },
            )
            val url = notice.actionUrl
            val signInResolver = notice.signInResolver
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed && signInResolver != null) {
                mainViewModel.signInFromNotice(signInResolver)
            } else if (result == androidx.compose.material3.SnackbarResult.ActionPerformed && url != null) {
                try {
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: Exception) {
                    Toast.makeText(context, "Couldn't open $url", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // Last.fm / ListenBrainz status (#718): state in MainViewModel, its own host, so it
    // can stay until dismissed without holding the playback notices.
    val statusSnackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    val statusNotices by mainViewModel.statusNotices.collectAsStateWithLifecycle()
    val statusNotice = statusNotices.firstOrNull()
    LaunchedEffect(statusNotice) {
        val notice = statusNotice ?: return@LaunchedEffect
        val result = statusSnackbarHostState.showSnackbar(
            message = notice.message,
            actionLabel = notice.actionLabel,
            withDismissAction = true,
            duration = androidx.compose.material3.SnackbarDuration.Indefinite,
        )
        mainViewModel.dismissStatusNotice(notice)
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            onOpenPluginSettings(notice.pluginId)
        }
    }

    // Spotify device picker dialog (matches desktop's device picker)
    val devicePickerRequest by mainViewModel.spotifyDevicePickerRequest.collectAsStateWithLifecycle()
    devicePickerRequest?.let { request ->
        SpotifyDevicePickerDialog(
            devices = request.devices,
            onDeviceSelected = { mainViewModel.onSpotifyDevicePicked(it) },
            onDismiss = { mainViewModel.onSpotifyDevicePicked(null) },
        )
    }

    // "Sign in to X?" after a not-signed-in refusal (#775).
    com.parachord.android.ui.components.PluginSignInPromptDialog()

    // How a playlist link updates, asked before it's imported (#689) — also
    // triggered from SettingsScreen's server plugin playlist import (#872).
    val pendingImportAsk by mainViewModel.pendingImportAsk.collectAsStateWithLifecycle()
    pendingImportAsk?.let { ask ->
        com.parachord.android.ui.components.PlaylistImportQuestionDialog(
            question = ask.question,
            onImport = { mode -> mainViewModel.answerImportAsk(mode) },
            onCancel = { mainViewModel.cancelImportAsk() },
        )
    }

    return remember(playbackSnackbarHostState, statusSnackbarHostState) {
        ParachordSnackbarHosts(
            playback = playbackSnackbarHostState,
            status = statusSnackbarHostState,
        )
    }
}

/**
 * Android Automotive OS parked surface ([CarActivityMode.SETTINGS_ONLY]).
 *
 * Hosts only [SettingsScreen] (Plug-Ins, Sync, General, About, Backup) and
 * sign-in/setup overlays — no bottom nav bar, mini player, Now Playing,
 * navigation drawer, edge swipes, or phone browsing routes — to comply with
 * Google Play's AAOS Parked Experiences guideline (PE-1).
 */
@Composable
private fun ParachordCarSettingsContent(
    mainViewModel: MainViewModel,
    onBack: () -> Unit,
) {
    val isOnline by mainViewModel.isOnline.collectAsStateWithLifecycle()
    var requestedPluginId by remember { mutableStateOf<String?>(null) }
    var requestedTab by remember { mutableStateOf<Int?>(null) }

    val snackbarHosts = rememberParachordActivityOverlays(
        mainViewModel = mainViewModel,
        onOpenPluginSettings = { pluginId -> requestedPluginId = pluginId },
    )

    // Switch back to Plug-Ins tab when Apple Music sign-in is required.
    LaunchedEffect(Unit) {
        mainViewModel.navigateToSettings.collect {
            requestedTab = 0
        }
    }

    Scaffold(
        snackbarHost = {
            Column {
                androidx.compose.material3.SnackbarHost(snackbarHosts.status)
                androidx.compose.material3.SnackbarHost(snackbarHosts.playback)
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            NetworkBanner(isOnline = isOnline)
            SettingsScreen(
                modifier = Modifier.weight(1f),
                requestedPluginId = requestedPluginId,
                onRequestedPluginHandled = { requestedPluginId = null },
                requestedTab = requestedTab,
                onRequestedTabHandled = { requestedTab = null },
                onBack = onBack,
            )
        }
    }
}

@Composable
private fun ParachordAppContent(mainViewModel: MainViewModel) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    val fullScreenRoutes = setOf(Routes.NOW_PLAYING, Routes.CHAT)
    val showBottomBar = currentDestination?.route !in fullScreenRoutes

    val playbackState by mainViewModel.playbackState.collectAsStateWithLifecycle()
    val trackArtwork by mainViewModel.trackArtwork.collectAsStateWithLifecycle()
    val currentTrack = playbackState.currentTrack
    val isCurrentTrackFavorited by mainViewModel.isCurrentTrackFavorited.collectAsStateWithLifecycle()
    val isCurrentArtistOnTour by mainViewModel.isOnTour.collectAsStateWithLifecycle()
    val isOnline by mainViewModel.isOnline.collectAsStateWithLifecycle()
    val friends by mainViewModel.friends.collectAsStateWithLifecycle()
    val listenAlongFriend by mainViewModel.listenAlongFriend.collectAsStateWithLifecycle()
    val listenAlongSuspendedQueue by mainViewModel.listenAlongSuspendedQueue.collectAsStateWithLifecycle()
    val listenAlongCanAdvance by mainViewModel.listenAlongFriendIsAhead.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val snackbarHosts = rememberParachordActivityOverlays(
        mainViewModel = mainViewModel,
        onOpenPluginSettings = { pluginId ->
            navController.navigate(Routes.settings(pluginId)) { launchSingleTop = true }
        },
    )

    // Navigate to Settings when Apple Music sign-in is required
    LaunchedEffect(Unit) {
        mainViewModel.navigateToSettings.collect {
            navController.navigate(Routes.SETTINGS) { launchSingleTop = true }
        }
    }

    // Handle deep link navigation events — subscribe BEFORE pendingDeepLink so
    // cold-start launch intents (e.g. ACTION_APPLICATION_PREFERENCES) never race.
    val deepLinkViewModel: DeepLinkViewModel = koinViewModel()

    LaunchedEffect(Unit) {
        deepLinkViewModel.navEvents.collect { event ->
            when (event) {
                is DeepLinkNavEvent.Artist ->
                    navController.openArtist(event.name) { launchSingleTop = navController.isShowing(Routes.artist(event.name)) }
                is DeepLinkNavEvent.Album ->
                    navController.openPage(Routes.album(event.title, event.artist))
                is DeepLinkNavEvent.Playlist ->
                    navController.openPage(Routes.playlistDetail(event.id))
                is DeepLinkNavEvent.WeeklyPlaylist ->
                    navController.openPage(Routes.weeklyPlaylist(event.id, Routes.WEEKLY_LINK_TYPE))
                is DeepLinkNavEvent.ImportPlaylistLink ->
                    mainViewModel.importPlaylistLink(event.url, event.confirmsExternalLink) { playlistId ->
                        navController.openPage(Routes.playlistDetail(playlistId))
                    }
                is DeepLinkNavEvent.Home ->
                    navController.navigate(Routes.HOME) { launchSingleTop = true }
                is DeepLinkNavEvent.Library ->
                    navController.navigate(Routes.collection(event.tab)) { launchSingleTop = true }
                is DeepLinkNavEvent.History ->
                    navController.openPage(Routes.history(event.tab, event.period))
                is DeepLinkNavEvent.Friend ->
                    navController.openPage(Routes.friendDetail(event.id, event.tab, event.period))
                is DeepLinkNavEvent.Recommendations ->
                    navController.navigate(Routes.RECOMMENDATIONS) { launchSingleTop = true }
                is DeepLinkNavEvent.Charts ->
                    navController.navigate(Routes.POP_OF_THE_TOPS) { launchSingleTop = true }
                is DeepLinkNavEvent.CriticalDarlings ->
                    navController.navigate(Routes.CRITICAL_DARLINGS) { launchSingleTop = true }
                is DeepLinkNavEvent.Playlists ->
                    navController.navigate(Routes.PLAYLISTS) { launchSingleTop = true }
                is DeepLinkNavEvent.Settings ->
                    navController.navigate(Routes.SETTINGS) { launchSingleTop = true }
                is DeepLinkNavEvent.Search ->
                    navController.navigate(Routes.SEARCH) { launchSingleTop = true }
                is DeepLinkNavEvent.Chat ->
                    navController.navigate(Routes.CHAT) { launchSingleTop = true }
                is DeepLinkNavEvent.Toast -> {
                    val duration = if (event.longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    Toast.makeText(context, event.message, duration).show()
                }
                is DeepLinkNavEvent.StartListenAlong -> {
                    // The dispatcher already ran the listen-along
                    // handover teardown (exit-spinoff + clear-queue,
                    // skipping listen-along stop). startListenAlong
                    // replaces any active session and keeps the
                    // suspended queue, so the swap is atomic.
                    mainViewModel.startListenAlong(event.friend)
                }
            }
        }
    }

    // Process pending deep links from the Activity (intent handling).
    // The Activity stores the URI; the composable-scoped ViewModel processes it.
    val activity = context as? ParachordActivity
    LaunchedEffect(Unit) {
        activity?.pendingDeepLink?.collect { uri ->
            if (uri != null) {
                deepLinkViewModel.handleUri(uri)
                activity.pendingDeepLink.value = null
            }
        }
    }

    // Show confirmation dialog for deep link actions that need user approval
    val pendingConfirmation by deepLinkViewModel.pendingConfirmation.collectAsStateWithLifecycle()
    pendingConfirmation?.let { confirmation ->
        DeepLinkConfirmationDialog(
            confirmation = confirmation,
            onConfirm = { deepLinkViewModel.confirmPendingAction() },
            onDismiss = { deepLinkViewModel.dismissPendingAction() },
        )
    }

    var showActionOverlay by rememberSaveable { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var showImportPlaylistDialog by remember { mutableStateOf(false) }

    if (showCreatePlaylistDialog) {
        CreatePlaylistDialog(
            onDismiss = { showCreatePlaylistDialog = false },
            onCreate = { name ->
                mainViewModel.createPlaylist(name)
                showCreatePlaylistDialog = false
                // Navigate to playlists to see the new playlist
                navController.navigate(Routes.PLAYLISTS) {
                    launchSingleTop = true
                }
            },
        )
    }

    if (showImportPlaylistDialog) {
        val importLoading by mainViewModel.importLoading.collectAsStateWithLifecycle()
        val importError by mainViewModel.importError.collectAsStateWithLifecycle()

        ImportPlaylistDialog(
            onDismiss = {
                showImportPlaylistDialog = false
                mainViewModel.clearImportError()
            },
            onImportUrl = { url ->
                mainViewModel.importPlaylistFromUrl(url) { playlistId ->
                    showImportPlaylistDialog = false
                    navController.openPage(Routes.playlistDetail(playlistId))
                }
            },
            onImportFile = { uri ->
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                if (content != null) {
                    val filename = uri.lastPathSegment
                    mainViewModel.importPlaylistFromFile(content, filename) { playlistId ->
                        showImportPlaylistDialog = false
                        navController.openPage(Routes.playlistDetail(playlistId))
                    }
                }
            },
            isLoading = importLoading,
            errorMessage = importError,
        )
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val onOpenDrawer: () -> Unit = {
        if (currentDestination?.route !in fullScreenRoutes) {
            scope.launch { drawerState.open() }
        }
    }
    val onOpenChat: () -> Unit = {
        if (currentDestination?.route !in fullScreenRoutes) {
            navController.navigate(Routes.CHAT) { launchSingleTop = true }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            // Swiping anywhere only closes an open drawer; opening is the
            // left-edge zone's job, so a carousel's drag can't open it.
            gesturesEnabled = showBottomBar && drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet {
                    DrawerContent(
                        // Without optional args, so "history?tab={tab}&period={period}" matches the History item.
                        currentRoute = currentDestination?.route?.substringBefore('?'),
                        friends = friends,
                        onItemClick = { route ->
                            scope.launch { drawerState.close() }
                            navController.navigate(route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    inclusive = false
                                }
                                launchSingleTop = true
                            }
                        },
                        onFriendClick = { friendId ->
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.friendDetail(friendId)) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    inclusive = false
                                }
                                launchSingleTop = true
                            }
                        },
                        onListenAlong = { friend ->
                            scope.launch { drawerState.close() }
                            mainViewModel.startListenAlong(friend)
                        },
                        onUnpinFriend = { friendId ->
                            mainViewModel.unpinFriend(friendId)
                        },
                    )
                }
            },
        ) {
            Scaffold(
                snackbarHost = {
                    Column {
                        androidx.compose.material3.SnackbarHost(snackbarHosts.status)
                        androidx.compose.material3.SnackbarHost(snackbarHosts.playback)
                    }
                },
                bottomBar = {
                    if (showBottomBar) {
                        Column {
                            if (currentTrack != null) {
                                val progress = if (playbackState.duration > 0) {
                                    playbackState.position.toFloat() / playbackState.duration.toFloat()
                                } else 0f
                                val streamMeta = playbackState.streamingMetadata
                                // On a tablet the bar's colour runs the full width, its
                                // contents stop at BAR_MAX, centred (shared LayoutRules).
                                Box(
                                    modifier = Modifier.fillMaxWidth().background(PlayerSurface),
                                    contentAlignment = Alignment.Center,
                                ) {
                                MiniPlayer(
                                    modifier = Modifier.widthIn(max = LayoutRules.BAR_MAX.dp),
                                    trackTitle = streamMeta?.title ?: currentTrack.title,
                                    artistName = streamMeta?.artist ?: currentTrack.artist,
                                    artworkUrl = playbackState.effectiveArtwork(trackArtwork),
                                    albumTitle = streamMeta?.album ?: currentTrack.album,
                                    isPlaying = playbackState.isPlaying,
                                    isBuffering = playbackState.showsLoading,
                                    isFavorited = isCurrentTrackFavorited,
                                    isOnTour = isCurrentArtistOnTour,
                                    progress = progress,
                                    onPlayPause = { mainViewModel.togglePlayPause() },
                                    onSkipNext = { mainViewModel.skipNext() },
                                    onToggleFavorite = { mainViewModel.toggleCurrentTrackFavorite() },
                                    onClick = {
                                        navController.navigate(Routes.NOW_PLAYING) {
                                            launchSingleTop = true
                                        }
                                    },
                                )
                                }
                            } else if (playbackState.isPlaybarLoading || playbackState.spinoffLoading) {
                                // Deeplink radio (Mode C) or seed-spinoff
                                // (Mode B) is mid-fetch with no first
                                // track yet — show a placeholder bar so
                                // the user knows something's happening.
                                MiniPlayerLoading()
                            }
                            // Subtle top border
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(0.5.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant),
                            )
                            val navBarBg = if (ParachordTheme.isDark) Color(0xFF262626) else Color(0xFF1F2937)
                            val selectedTabBg = Color.White.copy(alpha = 0.12f)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(navBarBg)
                                    .navigationBarsPadding()
                                    .height(56.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                            Row(
                                // The tabs stop at BAR_MAX on a tablet rather than spreading across it.
                                modifier = Modifier
                                    .widthIn(max = LayoutRules.BAR_MAX.dp)
                                    .fillMaxWidth()
                                    .fillMaxHeight(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BottomNavItem.entries.forEach { item ->
                                    val selected = bottomNavSelected(
                                        item.route,
                                        currentDestination?.hierarchy?.map { it.route } ?: emptySequence(),
                                    )

                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .background(if (selected) selectedTabBg else Color.Transparent)
                                            .clickable {
                                                if (item.isAction) {
                                                    showActionOverlay = !showActionOverlay
                                                } else {
                                                    item.route?.let { route ->
                                                        navController.navigate(route) {
                                                            popUpTo(navController.graph.findStartDestination().id) {
                                                                inclusive = false
                                                            }
                                                            launchSingleTop = true
                                                        }
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (item.isAction) {
                                            ParachordIcon(
                                                item.icon,
                                                contentDescription = item.label,
                                                tint = Color.White.copy(alpha = 0.7f),
                                                size = 28.dp,
                                            )
                                        } else {
                                            // The selected tab takes its page's colour (the bar is always dark).
                                            val tint = if (selected) {
                                                item.page?.let { com.parachord.android.ui.theme.tokenColor(com.parachord.shared.ui.PageHero.tabColor(it, onDark = true)) } ?: Color.White
                                            } else Color.White.copy(alpha = 0.55f)
                                            val systemIcon = item.systemIcon
                                            if (systemIcon != null) {
                                                Icon(systemIcon, contentDescription = item.label, tint = tint, modifier = Modifier.size(26.dp))
                                            } else {
                                                ParachordIcon(item.icon, contentDescription = item.label, tint = tint, size = 24.dp)
                                            }
                                        }
                                    }
                                }
                            }
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .padding(innerPadding),
                ) {
                    // Network connectivity banner — slides in when offline
                    NetworkBanner(isOnline = isOnline)

                    // The drawer and the chat open only from a swipe that starts
                    // in an edge band (ui/components/EdgeSwipe.kt).
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .then(
                                if (showBottomBar) Modifier.edgeSwipes(onLeft = onOpenDrawer, onRight = onOpenChat)
                                else Modifier,
                            ),
                    ) {
                    ParachordNavHost(
                        navController = navController,
                        onOpenDrawer = onOpenDrawer,
                        onOpenChat = onOpenChat,
                        onOpenImportPlaylist = { showImportPlaylistDialog = true },
                        onAsk = { prompt -> deepLinkViewModel.handleInAppChatPrompt(prompt) },
                        onOpenInAppLink = { url -> deepLinkViewModel.handleUri(android.net.Uri.parse(url)) },
                        listenAlongFriend = listenAlongFriend,
                        onStopListenAlong = { mainViewModel.stopListenAlong() },
                        listenAlongSuspendedQueue = listenAlongSuspendedQueue,
                        listenAlongCanAdvance = listenAlongCanAdvance,
                        onListenAlongNext = { mainViewModel.advanceToFriend() },
                    )
                    }
                }
            }
        }

        // Full-screen action overlay on top of everything
        ActionOverlay(
            visible = showActionOverlay,
            onDismiss = { showActionOverlay = false },
            onCreatePlaylist = {
                showActionOverlay = false
                showCreatePlaylistDialog = true
            },
            onImportPlaylist = {
                showActionOverlay = false
                showImportPlaylistDialog = true
            },
            onAddFriend = {
                showActionOverlay = false
                navController.navigate(Routes.FRIENDS) {
                    launchSingleTop = true
                }
            },
            onChatWithShuffleupagus = {
                showActionOverlay = false
                navController.navigate(Routes.CHAT) {
                    launchSingleTop = true
                }
            },
        )
    }
}
