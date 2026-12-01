import SwiftUI
import Shared
import UniformTypeIdentifiers

/// App shell (Phase 1 redesign — docs/design/parachord-ios).
///
/// Custom floating chrome instead of the system TabView: Home / Search /
/// Collection / Playlists with a center Shuffleupagus FAB, a liquid-glass
/// tab bar, a floating mini-player that expands to Now Playing, a slide-in
/// Sidebar, and the Add action sheet. Components live in `Shell.swift`.
struct ContentView: View {
    // Shared singleton, NOT a fresh AppPlayback() — a second window scene or a
    // @State re-init must not create a second playback coordinator (#322).
    @State private var playback = AppPlayback.shared
    @State private var theme = ThemeObserver()
    @State private var creator = PlaylistCreator.shared
    @State private var importer = PlaylistImporter.shared
    @State private var friendAdder = FriendAdder.shared
    @State private var sharer = ShareCoordinator.shared
    @State private var metaEditor = TrackMetadataEditor.shared
    @State private var listenAlong = ListenAlongController.shared
    @State private var spinoff = SpinoffController.shared
    @State private var tab: PCTab = .home
    @State private var showSidebar = false
    @State private var showAdd = false
    @State private var showNowPlaying = false
    /// Settings, presented with the values it opens on (a nil one is the first page).
    @State private var settings: SettingsDestination?
    /// A restore has landed: the data on disk is new, everything this process
    /// still holds is old. Block the UI and stop the periodic work writing it
    /// back (see `BackupRestoreCompleteCover`).
    @State private var restorePending = false
    @State private var showChat = false
    @State private var pendingChat = false
    // Deep-link prefills (#256): seed the Search query / Shuffleupagus prompt.
    @State private var pendingSearchQuery: String?
    @State private var pendingChatPrompt: String?
    @State private var chatDragX: CGFloat = 0
    /// Bumped when the active tab is re-tapped; folded into the tab content's
    /// `.id` so re-tapping pops that tab's NavigationStack to root (and thus
    /// back to where the sidebar menu lives).
    @State private var navResetCount = 0
    /// One-shot route the sidebar injects into the Home tab (HomeScreen owns
    /// the actual nav stack as internal @State so re-tap reliably pops to root).
    @State private var homePendingRoute: PCRoute?
    /// One-shot sub-tab for the Collection tab, set when the queue-source banner
    /// links to "Collection" so it opens on Songs rather than the default. (#209)
    @State private var collectionPendingTab: CollectionTab?
    /// One-shot songs sort for the Collection tab's next visit, not saved
    /// (Home's Recent Loves: Recently Added, Android's `takeLinkTrackSort`).
    @State private var collectionPendingTrackSort: TrackSort?
    /// Deep-link (#228): transient ack banner + the queue-mutating command
    /// awaiting confirmation (queue add / clear).
    @State private var dlToast: String?
    @State private var dlConfirm: IosDeepLinkCommand?
    /// "Sign in to X?" after a play a plug-in refused as not signed in (#775).
    @State private var signInPrompt = SignInPromptModel()
    /// Last.fm / ListenBrainz status notices (#718): kept until dismissed, in their own banner.
    @State private var statusNotices = ScrobblerStatusNoticeModel()
    /// Messages raised while nothing was on screen (#872: a playlist whose source is gone).
    @State private var pendingNotices = PendingNoticeModel()
    @Environment(\.scenePhase) private var rootScenePhase
    @Environment(\.verticalSizeClass) private var rootVSize
    /// The window's size, handed to every screen as `pcLayoutWidth` /
    /// `pcLayoutHeight` so rows, grids and headers size to the space they have
    /// (iPad, landscape, Split View).
    @State private var layoutWidth: CGFloat = 390
    @State private var layoutHeight: CGFloat = 844
    /// Shared namespace for the mini-player ↔ Now Playing artwork morph.
    @Namespace private var artNS

    private var coordinator: QueuePlaybackCoordinator { playback.coordinator }

    var body: some View {
        ZStack(alignment: .bottom) {
            // ── Active tab content ───────────────────────────────────
            Group {
                switch tab {
                case .home:       HomeScreen(pendingRoute: $homePendingRoute, onMenu: { showSidebar = true }, onOpenSettings: { settings = SettingsDestination() }, onSelectTab: { t, sub in if let sub { collectionPendingTab = sub }; tab = t }, onOpenRecentLoves: {
                    collectionPendingTab = .songs
                    collectionPendingTrackSort = TrackSort.recent
                    tab = .collection
                })
                case .search:     SearchView(onMenu: { showSidebar = true }, pendingQuery: $pendingSearchQuery)
                case .collection: CollectionView(onMenu: { showSidebar = true }, pendingTab: $collectionPendingTab, pendingTrackSort: $collectionPendingTrackSort)
                case .playlists:  PlaylistsScreen(onMenu: { showSidebar = true })
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            // Re-tapping the active tab bumps navResetCount → new id → fresh
            // NavigationStack (pops to root). Switching tabs already recreates.
            .id("\(tab.rawValue)-\(navResetCount)")

            // ── Floating mini-player + tab bar ───────────────────────
            // A phone held sideways has ~390 pt of height: the mini player and the
            // tab bar share one row there instead of stacking (~70 pt, not ~135).
            let barsInRow = rootVSize == .compact
            let bars = barsInRow ? AnyLayout(HStackLayout(alignment: .center, spacing: 0))
                                 : AnyLayout(VStackLayout(spacing: 10))
            bars {
                if let t = coordinator.currentTrack {
                    PCMiniPlayer(
                        track: t,
                        title: t.title, artist: t.artist,
                        artworkUrl: pcTrackArt(t.artworkUrl, artist: t.artist, title: t.title, album: t.album),
                        isPlaying: coordinator.isPlaying,
                        isStarting: coordinator.isStarting,
                        progress: coordinator.duration > 0 ? coordinator.currentTime / coordinator.duration : 0,
                        artNamespace: artNS, artIsSource: !showNowPlaying,
                        onToggle: { coordinator.togglePlayPause() },
                        onNext: { coordinator.skipNext() },
                        onExpand: { withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = true } }
                    )
                }
                PCTabBar(selected: $tab, onCenter: { showAdd = true },
                         // Re-tapping the active tab bumps navResetCount → new
                         // `.id` → the tab content (and its NavigationStack,
                         // whose path is internal @State) is recreated fresh at
                         // root, popping every push regardless of how it got there.
                         onReselect: { _ in navResetCount += 1 })
                    .frame(maxWidth: barsInRow ? 380 : .infinity)
            }
            // On an iPad the bars stop at `BAR_MAX` and sit centred, rather than
            // spreading four tabs across the screen; side by side they get twice that.
            .frame(maxWidth: PCLayout.barMax * (barsInRow ? 2 : 1))
            .padding(.bottom, 6)
            .opacity(showNowPlaying ? 0 : 1)

            // ── Now Playing (in-shell overlay for the shared-element morph) ──
            if showNowPlaying {
                PCNowPlaying(
                    coordinator: coordinator,
                    artNamespace: artNS,
                    onClose: { withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false } },
                    // Tapping the artist closes Now Playing and pushes the artist
                    // page onto the Home tab's stack.
                    onArtist: { name in
                        guard canOpenArtist(name) else { return }
                        withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false }
                        tab = .home
                        homePendingRoute = .artist(name)
                    },
                    // On-tour dot (#201): same path as onArtist, but deep-links
                    // straight to the artist's On Tour tab.
                    onArtistOnTour: { name in
                        withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false }
                        tab = .home
                        homePendingRoute = .artistOnTour(name)
                    },
                    // Single tap on the art (Android parity): open the album.
                    onAlbum: { title, artist in
                        withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false }
                        tab = .home
                        homePendingRoute = .album(title: title, artist: artist)
                    },
                    onNavigateToContext: { ctx in openPlaybackContext(ctx) }
                )
                // NOTE: do NOT add .ignoresSafeArea() here — the content must
                // respect the top safe area (status bar / Dynamic Island). The
                // dark background goes full-bleed via npBg.ignoresSafeArea()
                // INSIDE PCNowPlaying.
                .zIndex(5)
                .transition(.move(edge: .bottom))
            }

            // ── Sidebar drawer (slide-in over a scrim) ───────────────
            if showSidebar {
                Color.black.opacity(0.44).ignoresSafeArea()
                    .transition(.opacity)
                    .onTapGesture { withAnimation(.easeOut(duration: 0.25)) { showSidebar = false } }
                // The drawer's panel runs to the screen's edges; its content keeps
                // clear of the status bar and (in landscape) the camera by the
                // insets measured here, and its width leaves a scrim to tap in a
                // narrow Split View window.
                GeometryReader { geo in
                    HStack(spacing: 0) {
                        PCSidebar(onNav: handleSidebar, onClose: { closeSidebar() },
                                  onListenAlong: { listenAlong.toggle($0) },
                                  onFriendProfile: { f in
                                      closeSidebar()
                                      tab = .home
                                      homePendingRoute = .friend(id: f.id, username: f.username, service: f.service, name: f.displayName)
                                  },
                                  insets: geo.safeAreaInsets,
                                  width: min(320, geo.size.width * 0.85))
                        Spacer(minLength: 0)
                    }
                    .ignoresSafeArea()
                }
                .transition(.move(edge: .leading))
            }

            // ── DJ Chat / Shuffleupagus (slides in from the RIGHT, Android parity) ──
            if showChat {
                // On a wide screen the chat is a drawer at the trailing edge over a
                // scrim, as a phone's chat is a full-width one.
                if PCLayout.isWide(layoutWidth) {
                    Color.black.opacity(0.44).ignoresSafeArea()
                        .transition(.opacity)
                        .onTapGesture { closeChat() }
                        .zIndex(59)
                }
                ChatScreen(onClose: { closeChat() }, seedPrompt: pendingChatPrompt, onOpenPlaylist: { id in
                    closeChat()
                    tab = .home
                    homePendingRoute = .savedPlaylist(id: id)
                }, onOpenInAppLink: { url in
                    if ChatContent.shared.inAppLinkOpensPage(url: url.absoluteString) { closeChat() }
                    handleDeepLink(url)
                })
                    .environment(coordinator)
                    .frame(maxWidth: PCLayout.isWide(layoutWidth) ? PCLayout.chatDrawerMax : .infinity, maxHeight: .infinity)
                    // Only the background runs under the status bar, home indicator
                    // and (in landscape) the camera: the header, messages and input
                    // keep to the safe area, and the input rises with the keyboard.
                    .background(PC.Player.bg.ignoresSafeArea())
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .offset(x: chatDragX)
                    .overlay(alignment: .leading) {
                        // Thin leading-edge swipe-right-to-close zone — a screen-wide
                        // drag would fight the chat's scroll/input, so scope it to the edge.
                        Color.clear.frame(width: 22).contentShape(Rectangle()).ignoresSafeArea()
                            .highPriorityGesture(
                                DragGesture(minimumDistance: 10)
                                    .onChanged { v in chatDragX = max(0, v.translation.width) }
                                    .onEnded { v in
                                        if v.translation.width > 90 { closeChat() }
                                        else { withAnimation(.spring(response: 0.3, dampingFraction: 0.85)) { chatDragX = 0 } }
                                    }
                            )
                    }
                    .transition(.move(edge: .trailing))
                    .zIndex(60)
            }
        }
        // Offline banner (Android's NetworkBanner): below the status bar,
        // pushing the screens down, after 2 s offline. The sidebar and chat
        // ignore the safe area and cover it, as on Android.
        .safeAreaInset(edge: .top, spacing: 0) {
            PCOfflineBanner(isOnline: IosNetworkStatus.shared.isOnline)
        }
        // NOTE: no faux Dynamic Island while the app is in the FOREGROUND — the
        // mini-player already shows what's playing, and a real Dynamic Island is
        // a system-managed Live Activity that only appears when the app is
        // BACKGROUNDED. Rendering a mock island over our own UI covered the real
        // status bar / camera housing and is non-standard. (A real ActivityKit
        // Live Activity for background playback is a separate, larger feature.)
        .environment(coordinator)
        // Opens Settings on one plugin's sheet (Recommendations' Connect buttons, Android's
        // `Routes.settings(pluginId)`).
        .environment(\.pcOpenPluginSettings, PCOpenPluginSettings { id in
            settings = SettingsDestination(service: id)
        })
        // Opens the playlist import dialog (Home's "Build your collection" card).
        .environment(\.pcOpenImport, PCOpenImport { importer.showOptions = true })
        // Opens Settings on one tab (Home's "Sync your library", Android's `Routes.settings(pluginId, tab)`).
        .environment(\.pcOpenSettingsTab, PCOpenSettingsTab { tab in
            settings = SettingsDestination(tab: tab)
        })
        // Home's Ask Shuffleupagus: an in-app prompt, sent by the chat once it's
        // open with a provider, with no link confirmation (Android's
        // `DeepLinkViewModel.handleInAppChatPrompt`).
        .environment(\.pcAskShuffleupagus, PCAskShuffleupagus { prompt in
            guard IosContainer.companion.shared.askShuffleupagus(prompt: prompt) else { return }
            pendingChatPrompt = nil
            withAnimation(.easeInOut(duration: 0.3)) { showChat = true }
        })
        // #234: honor the Settings › General theme override (system/light/dark).
        // Forcing the scheme here also flips the `dyn()` palette (SwiftUI overrides
        // the trait). NowPlaying stays dark regardless — its surfaces use the
        // constant PC.Player.* tokens, not `dyn`.
        .preferredColorScheme(theme.scheme)
        .onGeometryChange(for: CGSize.self) { $0.size } action: { layoutWidth = $0.width; layoutHeight = $0.height }
        .environment(\.pcLayoutWidth, layoutWidth)
        .environment(\.pcLayoutHeight, layoutHeight)
        .task { theme.start() }
        // Playback start-up (plugin host, ResolverPrefs, the Listen Along /
        // Spinoff / chat binds, the queue restore and the current track's artwork) lives in
        // AppBootstrap so CarPlay can start it with no phone screen. RootGate has
        // usually run it already; this just awaits that run.
        .task { await AppBootstrap.shared.start() }
        // SwiftUI's App lifecycle delivers BOTH custom-scheme URLs AND Universal
        // Links through .onOpenURL (the UL arrives as the raw https:// URL), so
        // route by scheme here. Previously handleDeepLink's `scheme == "parachord"`
        // guard silently dropped the https UL, and .onContinueUserActivity (below)
        // doesn't fire in this lifecycle — so HTTPS playlist links did nothing
        // while parachord:// worked (parachord-mobile#280).
        .onOpenURL { url in
            if url.scheme == "parachord" { handleDeepLink(url) } else { handleUniversalLink(url) }
        }
        // Belt-and-suspenders for any iOS/SwiftUI version that DOES route Universal
        // Links here instead of through .onOpenURL (#124/#138).
        .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { activity in
            if let url = activity.webpageURL { handleUniversalLink(url) }
        }
        // Desktop's sign-in prompt (#775, parachord#1523): the shared
        // PluginSignInPrompt's question. It asks only while Parachord is in
        // front on the phone (`phoneAppInFront`).
        .onAppear { IosContainer.companion.shared.phoneAppInFront = rootScenePhase == .active }
        .onChange(of: rootScenePhase) { _, phase in
            IosContainer.companion.shared.phoneAppInFront = phase == .active
            showPendingNotice()
        }
        .task { pendingNotices.start() }
        .onChange(of: pendingNotices.revision) { _, _ in showPendingNotice() }
        .onChange(of: coordinator.notice == nil) { _, _ in showPendingNotice() }
        .task { signInPrompt.start() }
        .task { statusNotices.start() }
        .alert(signInPrompt.request?.title ?? "",
               isPresented: Binding(get: { signInPrompt.request != nil },
                                    set: { if !$0 { signInPrompt.answer(false) } })) {
            Button(SignInPromptCopy.shared.DECLINE, role: .cancel) { signInPrompt.answer(false) }
            Button(SignInPromptCopy.shared.CONFIRM) { signInPrompt.answer(true) }
        } message: {
            Text(signInPrompt.request?.message ?? "")
        }
        // Deep-link queue-mutation confirmation (#228 — parity with Android's
        // QueueAdd/QueueClear confirm dialogs).
        .alert("Deep link", isPresented: Binding(get: { dlConfirm != nil }, set: { if !$0 { dlConfirm = nil } })) {
            Button("Cancel", role: .cancel) { dlConfirm = nil }
            Button(dlConfirm?.kind == "queueClear" ? "Clear" : "Add") {
                if let c = dlConfirm { performConfirmed(c) }
                dlConfirm = nil
            }
        } message: {
            Text(dlConfirm?.kind == "queueClear"
                 ? "An external link wants to clear your queue."
                 : "An external link wants to add a track to your queue:\n\n\(dlConfirm?.artist ?? "") – \(dlConfirm?.title ?? "")")
        }
        // Deep-link ack banner (#228) — top, auto-dismissing.
        .overlay(alignment: .top) {
            if let msg = dlToast {
                Text(msg)
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Capsule().fill(Color.black.opacity(0.82)))
                    .padding(.top, 8)
                    .transition(.move(edge: .top).combined(with: .opacity))
            }
        }
        // Playback notices (#495): a SoundCloud track its widget won't play —
        // "Playing via X", or "Open in SoundCloud" when nothing else can.
        // Android shows the same as a toast / snackbar.
        .overlay(alignment: .bottom) {
          VStack(spacing: 0) {
            // Last.fm unavailable or a sign-in turned down (#718, desktop parachord#1696):
            // its own banner, so it never holds up or replaces a playback notice.
            if let s = statusNotices.current {
                HStack(spacing: 12) {
                    Text(s.message)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(.white)
                        .fixedSize(horizontal: false, vertical: true)
                    Button(s.actionLabel) {
                        statusNotices.dismiss(s)
                        settings = SettingsDestination(service: s.pluginId)
                    }
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(PC.accentSoft)
                    Button { withAnimation(.easeInOut(duration: 0.25)) { statusNotices.dismiss(s) } } label: {
                        Image(systemName: "xmark").font(.system(size: 12, weight: .semibold)).foregroundStyle(.white)
                    }
                    .accessibilityLabel("Dismiss")
                }
                .padding(.horizontal, 16).padding(.vertical, 12)
                .background(RoundedRectangle(cornerRadius: 10).fill(Color.black.opacity(0.88)))
                .padding(.horizontal, 16).padding(.bottom, coordinator.notice == nil ? 140 : 8)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
            if let n = coordinator.notice {
                HStack(spacing: 12) {
                    Text(n.message)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(.white)
                        .fixedSize(horizontal: false, vertical: true)
                    if let label = n.actionLabel, let resolver = n.signInResolver {
                        // Sign in to the plug-in (desktop #1624's toast action).
                        Button(label) {
                            coordinator.notice = nil
                            IosContainer.companion.shared.signInFromNotice(resolverId: resolver) { message in
                                Task { @MainActor in coordinator.notice = .init(message: message) }
                            }
                        }
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(PC.accentSoft)
                    } else if let label = n.actionLabel, let url = n.actionUrl.flatMap(URL.init(string:)) {
                        Button(label) {
                            coordinator.notice = nil
                            UIApplication.shared.open(url)
                        }
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(PC.accentSoft)
                    }
                }
                .padding(.horizontal, 16).padding(.vertical, 12)
                .background(RoundedRectangle(cornerRadius: 10).fill(Color.black.opacity(0.88)))
                .padding(.horizontal, 16).padding(.bottom, 140)
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .onTapGesture { coordinator.notice = nil }
                .task(id: n.id) {
                    let seconds = n.seconds ?? (n.actionLabel == nil ? 3.5 : 8)
                    try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                    if coordinator.notice?.id == n.id {
                        withAnimation(.easeInOut(duration: 0.25)) { coordinator.notice = nil }
                    }
                }
            }
          }
        }
        // #235 On-Air triggers: refresh every friend's now-playing and auto-pin
        // on-air friends into the sidebar (auto-unpin when they go offline),
        // every 2 min — mirrors Android's MainViewModel cycle. Runs an initial
        // pass on launch so currently-listening friends surface right away.
        .task {
            let container = IosContainer.companion.shared
            container.syncFriends()   // import LB following + Last.fm friends on launch
            while !Task.isCancelled {
                if container.isBackupRestartPending() { return }
                container.refreshFriendsAndAutoPin()
                try? await Task.sleep(nanoseconds: 120_000_000_000)
            }
        }
        // Collection sync (#194, Phase 1): prune expired tombstones once, then
        // run a foreground sync on launch + every 15 min. syncNow() is gated
        // internally on Settings → sync enabled, so this no-ops until the user
        // turns it on. (Background BGTaskScheduler is a follow-up.)
        .task {
            let container = IosContainer.companion.shared
            try? await container.pruneTombstonesOnLaunch()
            try? await container.migrateDurationUnitsOnLaunch()  // #349
            try? await container.repairAppleMusicLibraryIdsOnLaunch()  // #265
            while !Task.isCancelled {
                if container.isBackupRestartPending() { return }
                _ = try? await container.syncNow()
                try? await Task.sleep(nanoseconds: 900_000_000_000)   // 15 min
            }
        }
        // Hosted XSPF polling (#254): re-fetch hosted playlists on launch + every
        // 5 min while foregrounded (mirrors desktop cadence + Android's foreground
        // timer). pollHostedPlaylists() no-ops when there are no hosted rows.
        // Background BGTaskScheduler is a follow-up, same as collection sync.
        .task {
            let container = IosContainer.companion.shared
            while !Task.isCancelled {
                if container.isBackupRestartPending() { return }
                _ = try? await container.pollHostedPlaylists()
                try? await Task.sleep(nanoseconds: 300_000_000_000)   // 5 min
            }
        }
        // Settings › Backup: once a restore lands, cover the app and ask for a
        // reopen. A fresh launch starts with the flag clear. Shown as an
        // overlay rather than a second `fullScreenCover`: Settings is already
        // presented that way, and a cover presented from a presenter that is
        // already presenting is simply ignored.
        .task {
            let watcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
            _ = watcher.watch(flow: IosContainer.companion.shared.backupRestartPending) { value in
                guard let pending = value as? Bool, pending else { return }
                Task { @MainActor in
                    settings = nil
                    restorePending = true
                }
            }
        }
        .overlay {
            if restorePending { BackupRestoreCompleteCover() }
        }
        .sheet(isPresented: $showAdd, onDismiss: {
            // Slide the chat in AFTER the add sheet finishes dismissing.
            if pendingChat { pendingChat = false; withAnimation(.easeInOut(duration: 0.3)) { showChat = true } }
        }) {
            PCAddSheet(onShuffleupagus: { pendingChat = true; showAdd = false }, onDismiss: { showAdd = false })
        }
        // New-playlist create prompt (#242), hosted once at the root so both the
        // FAB's "New Playlist" and the track menu's "Add to Playlist → New
        // Playlist…" route through it.
        .alert("New Playlist", isPresented: Binding(get: { creator.showing }, set: { creator.showing = $0 })) {
            TextField("Playlist name", text: Binding(get: { creator.name }, set: { creator.name = $0 }))
            Button("Cancel", role: .cancel) { creator.showing = false }
            Button("Create") { creator.create() }
        }
        // XSPF import + Add Friend modals (#254/#198), hosted once at the root so
        // the FAB and the Playlists screen share one flow. Bundled into a single
        // ViewModifier — inlining all six modifiers blew the type-checker budget.
        .modifier(PCAddActionModals(importer: importer, friendAdder: friendAdder))
        // Outbound share sheet (#222) — ShareCoordinator builds the Achordion /
        // smart-link URL via the shared resolver, then presents it here.
        .sheet(item: Binding(get: { sharer.shareItem }, set: { sharer.shareItem = $0 })) { item in
            PCActivityView(items: [item.url])
        }
        // In-app track metadata editor (#248), hosted once at the root so the
        // track context menu's "Edit Metadata" can present it (a contextMenu
        // can't host its own sheet).
        .sheet(isPresented: Binding(get: { metaEditor.showing }, set: { metaEditor.showing = $0 })) {
            TrackMetadataEditorSheet(editor: metaEditor)
        }
        // Settings is a FULL-SCREEN cover (not a card sheet). SettingsView's
        // PCTopBar back button calls dismiss(), which closes the cover.
        .fullScreenCover(item: $settings) { dest in
            NavigationStack { SettingsView(initialService: dest.service, initialTab: dest.tab) }
        }
        // Spotify Connect device picker (Phase: Spotify) — hosted at the shell.
        .sheet(item: Binding(
            get: { playback.spotify.pickerRequest },
            set: { if $0 == nil { playback.spotify.onDevicePicked(nil) } }
        )) { request in
            SpotifyDevicePickerSheet(request: request) { playback.spotify.onDevicePicked($0) }
        }
    }

    private func closeChat() {
        pendingChatPrompt = nil
        // A queued Ask prompt that never went out is dropped (shared ChatPrompt.shouldDrop).
        IosContainer.companion.shared.chatVisibilityChanged(wasOpen: showChat, chatOpen: false)
        withAnimation(.easeInOut(duration: 0.28)) { showChat = false; chatDragX = 0 }
    }

    /// Shows the oldest waiting message (#872) while the app is in front and no
    /// other notice is up; the next one follows when that notice clears.
    private func showPendingNotice() {
        guard rootScenePhase == .active, coordinator.notice == nil,
              let message = IosContainer.companion.shared.takePendingNotice() else { return }
        coordinator.notice = QueuePlaybackCoordinator.Notice(message: message, showInCar: false)
    }

    private func closeSidebar() { withAnimation(.easeOut(duration: 0.25)) { showSidebar = false } }

    /// Full `parachord://` deep-link dispatch (#228). Parses via the shared
    /// `DeepLinkParser` (through the container) and drives navigation / playback.
    /// Protocol-play, radio, import, and external Spotify/Apple links are parsed
    /// as `unsupported` (a follow-up ticket); listen-along (#235) keeps working.
    private func handleDeepLink(_ url: URL) {
        guard url.scheme == "parachord",
              let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return }
        // parachord://external?url=<spotify/apple url> — from the Share Extension (#17).
        // Resolve the external provider URL → play/navigate off the main thread.
        if comps.host == "external" {
            if let ext = comps.queryItems?.first(where: { $0.name == "url" })?.value, !ext.isEmpty {
                Task { await resolveAndDispatchExternal(ext) }
            }
            return
        }
        let segs = comps.path.split(separator: "/").map(String.init)
        var query: [String: String] = [:]
        for item in comps.queryItems ?? [] { if let v = item.value { query[item.name] = v } }
        let container = IosContainer.companion.shared
        // A play link searches before it plays; marked now, so the saved-queue
        // restore on a cold start doesn't land on top of it (#604).
        if container.deepLinkStartsPlayback(scheme: url.scheme, host: comps.host, path: segs, query: query) {
            coordinator.noteLinkPlayRequested()
        }
        guard let cmd = container.parseDeepLink(
            scheme: url.scheme, host: comps.host, path: segs, query: query) else { return }
        // Protocol play / radio need async resolution (#256) — the sync parse
        // flags them "unsupported"; resolve + dispatch off the main thread.
        if cmd.kind == "unsupported" {
            Task { await resolveComplexDeepLink(scheme: url.scheme, host: comps.host, path: segs, query: query) }
            return
        }
        dispatchDeepLink(cmd)
    }

    /// Inbound Universal Link (#124/#138) on a domain we own (parachord.com /
    /// go.parachord.com). Resolve it to its `parachord://` equivalent off the main
    /// thread (go.parachord.com → smart-link lookup), then reuse the normal
    /// deep-link dispatch. Only fires once associated-domains + the site AASA are
    /// live; external Spotify/Apple links can't arrive this way (their AASA isn't
    /// ours).
    private func handleUniversalLink(_ url: URL) {
        guard let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return }
        let segs = comps.path.split(separator: "/").map(String.init)
        var query: [String: String] = [:]
        for item in comps.queryItems ?? [] { if let v = item.value { query[item.name] = v } }
        Task {
            guard let resolved = try? await IosContainer.companion.shared.resolveUniversalLink(
                host: comps.host, path: segs, query: query),
                let parachordUrl = URL(string: resolved) else {
                dlAck("Couldn't open that link"); return
            }
            handleDeepLink(parachordUrl)
        }
    }

    /// Resolve a Spotify/Apple Music URL shared INTO the app via the Share
    /// Extension (#17) → play (playlist/album/track) or navigate (artist).
    private func resolveAndDispatchExternal(_ ext: String) async {
        guard let r = try? await IosContainer.companion.shared.resolveExternalLink(rawUrl: ext) else {
            dlAck("Couldn't open that link"); return
        }
        switch r.kind {
        case "play":
            // setQueue ends a Listen Along session (the user played something else).
            coordinator.exitSpinoff()
            // A plugin-looked-up link (#502) brings its sources; keep them.
            if let first = r.tracks.first, !r.sources.isEmpty {
                IosTrackResolverCache.shared.seed(artist: first.artist, title: first.title, album: first.album, sources: r.sources)
            }
            coordinator.setQueue(r.tracks, startIndex: 0,
                                 context: PlaybackContext(type: "playlist", name: r.name, id: nil))
            dlAck("Playing \(r.name)")
        case "navArtist":
            guard canOpenArtist(r.name) else { return }
            tab = .home
            homePendingRoute = .artist(r.name)
            dlAck("Opening \(r.name)")
        default:
            dlAck(r.message ?? "Couldn't open that link")
        }
    }

    /// Resolve + dispatch the complex `parachord://play/album|playlist|radio`
    /// links (#256): a queue play or a radio station, or a "not supported" ack.
    private func resolveComplexDeepLink(scheme: String?, host: String?, path: [String], query: [String: String]) async {
        let container = IosContainer.companion.shared
        guard let r = try? await container.resolveComplexDeepLink(
            scheme: scheme, host: host, path: path, query: query) else {
            dlAck("That link type isn't supported yet"); return
        }
        switch r.kind {
        case "play":
            // setQueue ends a Listen Along session (the user played something else).
            coordinator.exitSpinoff()
            coordinator.setQueue(r.tracks, startIndex: 0,
                                 context: PlaybackContext(type: "playlist", name: r.name, id: nil))
            dlAck("Playing \(r.name)")
        case "radioPool":
            // A radio ends a Listen Along session silently, dropping its
            // suspended queue (`beginRadio` reports it as a spinoff starting).
            // End a running spinoff first, so the radio restores the context
            // from before it, not the old spinoff's.
            coordinator.exitSpinoff()
            coordinator.beginRadio(pool: r.tracks, displayName: r.name, refillUrl: r.refillUrl)
            dlAck("Starting \(r.name)")
        case "failed":
            dlAck(r.message ?? "Couldn't open that link")
        default:
            dlAck("That link type isn't supported yet")
        }
    }

    private func dispatchDeepLink(_ cmd: IosDeepLinkCommand) {
        let coord = coordinator
        switch cmd.kind {
        // ── Playback ──
        case "play":
            guard let a = cmd.artist, let t = cmd.title else { return }
            let track = IosContainer.companion.shared.metadataTrack(artist: a, title: t, album: cmd.album)
            coord.setQueue([track], startIndex: 0,
                           context: PlaybackContext(type: "deeplink", name: t, id: nil))
            dlAck("Playing \(t)")
        case "control":
            switch cmd.action {
            case "pause", "resume", "play":
                if ControlLinkKt.controlLinkShouldToggle(action: cmd.action ?? "", isPlaying: coord.isPlaying) {
                    coord.togglePlayPause()
                }
            case "skip", "next": coord.skipNext()
            case "previous": coord.skipPrevious()
            default: break
            }
        case "queueAdd", "queueClear": dlConfirm = cmd   // confirm first
        case "shuffle":
            if coord.setShuffle(cmd.shuffleOn) {
                dlAck(cmd.shuffleOn ? "Shuffle on" : "Shuffle off")
            } else {
                dlAck(PlaybackMessages.shared.SHUFFLE_UNAVAILABLE)
            }
        case "volume": break   // system-level on iOS; ignored (parity with Android)
        case "listenAlong":
            guard let s = cmd.service, let u = cmd.user else { return }
            dlAck("Catching up to \(u)…")
            Task { @MainActor in
                if let f = (try? await IosContainer.companion.shared
                    .fetchTransientFriendNowPlaying(service: s, user: u)) ?? nil {
                    listenAlong.start(f)
                } else {
                    dlAck("\(u) isn't listening on \(s) right now")
                }
            }
        // ── Navigation ──
        case "navHome": tab = .home; homePendingRoute = nil
        case "navArtist": if let n = cmd.name, canOpenArtist(n) { tab = .home; homePendingRoute = .artist(n) }
        case "navAlbum": if let a = cmd.artist, let t = cmd.title { tab = .home; homePendingRoute = .album(title: t, artist: a) }
        case "navLibrary": tab = .collection; collectionPendingTab = libraryTab(cmd.tab)
        case "navHistory": tab = .home; homePendingRoute = .history(tab: cmd.tab, period: cmd.period)
        case "navFriend": if let id = cmd.id { navigateToFriend(id, tab: cmd.tab, period: cmd.period) }
        case "navRecommendations": tab = .home; homePendingRoute = .recommendations
        case "navCharts": tab = .home; homePendingRoute = .pop
        case "navCritical": tab = .home; homePendingRoute = .critical
        case "navPlaylists": tab = .playlists
        case "navPlaylist":
            // A saved playlist opens its page (as on Android and desktop: a saved playlist's
            // Open, #865); any other id is a weekly playlist.
            if let id = cmd.id {
                Task {
                    let saved = (try? await IosContainer.companion.shared.hasSavedPlaylist(id: id))?.boolValue ?? false
                    tab = .home
                    homePendingRoute = saved ? .savedPlaylist(id: id) : .playlist(id: id, title: "")
                }
            }
        case "navSettings": settings = SettingsDestination()
        case "navSearch": tab = .search; pendingSearchQuery = cmd.query   // #256 prefill
        case "navChat":
            pendingChatPrompt = cmd.prompt   // #256 prompt injection
            withAnimation(.easeInOut(duration: 0.3)) { showChat = true }
        // parachord://import?url= — the shared importer (#256): service playlists
        // through the resolvers, anything else as a hosted XSPF.
        case "import":
            if let u = cmd.url, !u.isEmpty {
                PlaylistImporter.shared.url = u
                // The import question is the link's confirmation (#689, desktop's `case 'import'`).
                PlaylistImporter.shared.importFromUrl(confirmsExternalLink: true)
            }
        case "unsupported": dlAck("That link type isn't supported yet")
        default: break
        }
    }

    private func performConfirmed(_ cmd: IosDeepLinkCommand) {
        let coord = coordinator
        switch cmd.kind {
        case "queueAdd":
            guard let a = cmd.artist, let t = cmd.title else { return }
            coord.addToQueue(IosContainer.companion.shared.metadataTrack(artist: a, title: t, album: cmd.album))
            dlAck("Added to queue: \(t)")
        case "queueClear":
            coord.clearQueue(); dlAck("Queue cleared")
        default: break
        }
    }

    /// `id` is whatever the link carried: desktop writes the username (#470).
    private func navigateToFriend(_ id: String, tab linkTab: String?, period: String?) {
        Task { @MainActor in
            if let f = (try? await IosContainer.companion.shared.findFriendForLink(key: id)) ?? nil {
                tab = .home
                homePendingRoute = .friend(id: f.id, username: f.username, service: f.service, name: f.displayName,
                                           tab: linkTab, period: period)
            } else {
                dlAck("Friend not found")
            }
        }
    }

    private func libraryTab(_ tab: String?) -> CollectionTab? {
        switch tab?.lowercased() {
        case "albums": return .albums
        case "artists": return .artists
        case "songs", "tracks": return .songs
        case "friends": return .friends
        default: return nil
        }
    }

    /// Show a transient ack banner (#228). Auto-dismisses after ~2.6s.
    /// False, saying so, for an artist with no page (#840).
    private func canOpenArtist(_ name: String) -> Bool {
        if pcHasArtistPage(name) { return true }
        if !name.isEmpty { dlAck(ArtistPageKt.noArtistPageMessage(name: name)) }
        return false
    }

    private func dlAck(_ message: String) {
        withAnimation(.easeInOut(duration: 0.25)) { dlToast = message }
        let shown = message
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            if dlToast == shown { withAnimation(.easeInOut(duration: 0.25)) { dlToast = nil } }
        }
    }

    /// Queue-source banner (#209) → the source page. Pushable pages go on the
    /// Home stack; Collection is a tab, so switch to it.
    private func openPlaybackContext(_ ctx: PlaybackContext) {
        // Collection Radio and Recent Loves open Collection's songs; Recent
        // Loves sorted Recently Added once, as Home's tile does (shared destination).
        if let dest = pcCollectionDestination(ctx) {
            withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false }
            collectionPendingTab = .songs   // land on Songs, not the default Artists
            if dest.recentLoves { collectionPendingTrackSort = TrackSort.recent }
            tab = .collection
            return
        }
        guard let route = pcRouteForContext(ctx) else { return }
        withAnimation(.spring(response: 0.42, dampingFraction: 0.82)) { showNowPlaying = false }
        tab = .home
        homePendingRoute = route
    }

    private func handleSidebar(_ id: String) {
        closeSidebar()
        // Discover items push onto the Home tab's stack.
        let route: PCRoute? = switch id {
        case "recommendations": .recommendations
        case "pop":             .pop
        case "critical":        .critical
        case "fresh":           .fresh
        case "concerts":        .concerts
        case "history":         .history()
        default:                nil
        }
        if let route {
            tab = .home
            homePendingRoute = route
            return
        }
        switch id {
        case "collection": tab = .collection
        case "playlists":  tab = .playlists
        case "settings":   settings = SettingsDestination()
        default: break // history / concerts land with their screens
        }
    }
}

/// Simple styled placeholder for tabs whose data layer isn't wired yet
/// (Collection / Playlists need the iOS SQLDelight DB). Top nav (menu) +
/// large title to match the shell, with a note about what's coming.
struct PCPlaceholder: View {
    let title: String
    let systemImage: String
    let note: String
    let onMenu: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            PCTopBar(title: title, leading: .menu, onLeading: onMenu)
            Spacer()
            VStack(spacing: 12) {
                Image(systemName: systemImage).font(.system(size: 44)).foregroundStyle(PC.fg3)
                Text(note).font(.system(size: 14)).foregroundStyle(PC.fg2)
                    .multilineTextAlignment(.center).padding(.horizontal, 40)
            }
            Spacer(); Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(PC.bgPrimary)
    }
}

/// Root-level modals for the FAB's "Import Playlist" + "Add Friend" actions
/// (#254/#198). Bundled as a ViewModifier so ContentView's body stays within
/// the Swift type-checker's budget.
private struct PCAddActionModals: ViewModifier {
    @Bindable var importer: PlaylistImporter
    @Bindable var friendAdder: FriendAdder

    func body(content: Content) -> some View {
        content
            .confirmationDialog("Import Playlist", isPresented: $importer.showOptions, titleVisibility: .visible) {
                Button("Import .xspf File") { importer.showFileImporter = true }
                Button("Import from URL") { importer.url = ""; importer.showUrlPrompt = true }
            }
            .fileImporter(
                isPresented: $importer.showFileImporter,
                allowedContentTypes: [UTType(filenameExtension: "xspf") ?? .xml, .xml],
                allowsMultipleSelection: false,
            ) { result in
                switch result {
                case .success(let urls): if let u = urls.first { importer.importLocalFile(u) }
                case .failure(let e): importer.message = e.localizedDescription
                }
            }
            .alert("Import from URL", isPresented: $importer.showUrlPrompt) {
                TextField("https://…/playlist.xspf", text: $importer.url)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("Cancel", role: .cancel) {}
                Button("Import") { importer.importFromUrl() }
            } message: {
                Text("Paste a Spotify, Apple Music, or hosted XSPF playlist URL. Hosted XSPF playlists also stay in sync as the source changes.")
            }
            // How a playlist link updates, asked before it's imported (#689; shared
            // `PlaylistImportQuestion`, Android's `PlaylistImportQuestionDialog`).
            .alert(importer.question?.title ?? "", isPresented: Binding(get: { importer.question != nil }, set: { if !$0 { importer.cancelQuestion() } })) {
                if let q = importer.question {
                    if q.options.isEmpty {
                        Button(q.confirmLabel) { importer.answer(keepUpdated: -1) }
                    } else {
                        ForEach(q.options, id: \.label) { option in
                            Button(option.label) { importer.answer(keepUpdated: option.keepsUpdated ? 1 : 0) }
                        }
                    }
                    Button(q.cancelLabel, role: .cancel) { importer.cancelQuestion() }
                }
            } message: {
                if let q = importer.question {
                    Text(([q.blurb] + q.options.map { "\($0.label): \($0.hint)" }).joined(separator: "\n\n"))
                }
            }
            .alert("Import", isPresented: Binding(get: { importer.message != nil }, set: { if !$0 { importer.message = nil } })) {
                Button("OK") { importer.message = nil }
            } message: { Text(importer.message ?? "") }
            .alert("Add Friend", isPresented: $friendAdder.showing) {
                TextField("Username or profile URL", text: $friendAdder.input)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("Cancel", role: .cancel) {}
                Button("Add") { friendAdder.add() }
            } message: {
                Text("Follow a ListenBrainz or Last.fm user by username, or paste their profile URL.")
            }
            .alert("Add Friend", isPresented: Binding(get: { friendAdder.message != nil }, set: { if !$0 { friendAdder.message = nil } })) {
                Button("OK") { friendAdder.message = nil }
            } message: { Text(friendAdder.message ?? "") }
    }
}

#Preview { ContentView() }

/// "No internet connection", full width in red below the status bar: Android's
/// `NetworkBanner`, with the shared text and delay (`OfflineBanner`). It shows
/// only after the device has been offline for 2 s, so a brief drop doesn't
/// flash it, and hides as soon as the network is back.
struct PCOfflineBanner: View {
    let isOnline: Bool
    @State private var shown = false

    var body: some View {
        VStack(spacing: 0) {
            if shown {
                HStack(spacing: 8) {
                    Image(systemName: "wifi.slash")
                        .font(.system(size: 13, weight: .semibold))
                    Text(OfflineBanner.shared.MESSAGE)
                        .font(.system(size: 13, weight: .medium))
                }
                .foregroundStyle(.white)
                .frame(maxWidth: .infinity)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Color(red: 0xDC / 255, green: 0x26 / 255, blue: 0x26 / 255))
                .accessibilityElement(children: .combine)
                .transition(.move(edge: .top).combined(with: .opacity))
            }
        }
        .clipped()
        .task(id: isOnline) {
            if isOnline {
                withAnimation(.easeOut(duration: 0.2)) { shown = false }
                return
            }
            try? await Task.sleep(nanoseconds: UInt64(OfflineBanner.shared.SHOW_DELAY_MS) * 1_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeOut(duration: 0.25)) { shown = true }
        }
    }
}

/// Opens Settings with one plugin's settings sheet showing (its id, e.g. "listenbrainz").
struct PCOpenPluginSettings {
    let open: (String?) -> Void
    /// With no id, Settings opens on its first page (Android's `onOpenSettings(null)`).
    func callAsFunction(_ pluginId: String? = nil) { open(pluginId) }
}

/// Opens Settings on one tab (a shared `SettingsTab` name, e.g. `SettingsTab.shared.SYNC`).
struct PCOpenSettingsTab {
    let open: (String) -> Void
    func callAsFunction(_ tab: String) { open(tab) }
}

/// Opens the playlist import dialog (`PlaylistImporter.showOptions`).
struct PCOpenImport {
    let open: () -> Void
    func callAsFunction() { open() }
}

private struct PCOpenImportKey: EnvironmentKey {
    static let defaultValue = PCOpenImport {}
}

private struct PCOpenSettingsTabKey: EnvironmentKey {
    static let defaultValue = PCOpenSettingsTab { _ in }
}

private struct PCOpenPluginSettingsKey: EnvironmentKey {
    static let defaultValue = PCOpenPluginSettings { _ in }
}

extension EnvironmentValues {
    /// Opens Settings on a plugin's sheet. Set by RootView; a no-op outside it.
    var pcOpenPluginSettings: PCOpenPluginSettings {
        get { self[PCOpenPluginSettingsKey.self] }
        set { self[PCOpenPluginSettingsKey.self] = newValue }
    }
    /// Opens Settings on one tab. Set by RootView; a no-op outside it.
    var pcOpenSettingsTab: PCOpenSettingsTab {
        get { self[PCOpenSettingsTabKey.self] }
        set { self[PCOpenSettingsTabKey.self] = newValue }
    }
    /// Opens the playlist import dialog. Set by RootView; a no-op outside it.
    var pcOpenImport: PCOpenImport {
        get { self[PCOpenImportKey.self] }
        set { self[PCOpenImportKey.self] = newValue }
    }
    /// Sends an in-app prompt to Shuffleupagus's chat. Set by RootView; a no-op outside it.
    var pcAskShuffleupagus: PCAskShuffleupagus {
        get { self[PCAskShuffleupagusKey.self] }
        set { self[PCAskShuffleupagusKey.self] = newValue }
    }
}

/// Home's Ask Shuffleupagus: queues the prompt as an in-app one and opens the chat,
/// which sends it with no confirmation (`IosContainer.askShuffleupagus`).
struct PCAskShuffleupagus {
    let ask: (String) -> Void
    func callAsFunction(_ prompt: String) { ask(prompt) }
}

private struct PCAskShuffleupagusKey: EnvironmentKey {
    static let defaultValue = PCAskShuffleupagus { _ in }
}

/// What a Settings presentation opens on: a plug-in's sheet or a tab (a shared `SettingsTab` name); both nil is the first page.
struct SettingsDestination: Identifiable {
    let id = UUID()
    var service: String? = nil
    var tab: String? = nil
}


/// Watches the shared `PendingNotices` (#872): bumps [revision] when messages are
/// waiting, so `RootView` shows them in the coordinator's notice once the app is
/// in front. A background task's message is thus told once, never cleared unseen.
@MainActor @Observable
final class PendingNoticeModel {
    private(set) var revision = 0
    @ObservationIgnored private var watch: Cancellable?

    func start() {
        guard watch == nil else { return }
        watch = IosContainer.companion.shared.watchPendingNotices { [weak self] waiting in
            guard waiting.boolValue else { return }
            Task { @MainActor in self?.revision += 1 }
        }
    }
}

/// Last.fm's and ListenBrainz's status notices (#718): draws the shared
/// `ScrobblerStatusNotices` list (each state's notice once per session, held until the
/// person dismisses it or opens the plug-in), first one shown.
@MainActor @Observable
final class ScrobblerStatusNoticeModel {
    private(set) var notices: [ScrobblerStatusNotice] = []
    @ObservationIgnored private var watch: Cancellable?

    var current: ScrobblerStatusNotice? { notices.first }

    func start() {
        guard watch == nil else { return }
        watch = IosContainer.companion.shared.watchScrobblerStatusNotices { [weak self] list in
            Task { @MainActor in self?.notices = list }
        }
    }

    func dismiss(_ notice: ScrobblerStatusNotice) {
        IosContainer.companion.shared.dismissScrobblerStatusNotice(notice: notice)
    }
}

/// The shared `PluginSignInPrompt`'s pending question, for `RootView`'s alert (#775).
@MainActor @Observable
final class SignInPromptModel {
    private(set) var request: SignInPromptRequest?
    @ObservationIgnored private var watch: Cancellable?

    func start() {
        guard watch == nil else { return }
        watch = IosContainer.companion.shared.watchSignInPrompt { [weak self] value in
            Task { @MainActor in self?.request = value }
        }
    }

    /// The person's answer; the alert closes either way.
    func answer(_ signIn: Bool) {
        guard let r = request else { return }
        request = nil
        IosContainer.companion.shared.answerSignInPrompt(requestId: r.requestId, signIn: signIn)
    }
}
