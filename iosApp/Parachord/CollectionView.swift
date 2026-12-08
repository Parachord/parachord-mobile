import SwiftUI
import Shared

// MARK: - Collection (saved Artists / Albums / Songs / Friends) — #195
//
// Mirrors Android's LibraryScreen / LibraryViewModel + the shared
// LibraryRepository's NON-SYNC slice: four tabs, per-tab sort, a shared
// free-text filter, and a header Sync action. Songs, Albums and Artists are
// the shared CollectionRepository's merged lists (#713: saved music and local
// files as one, Android's too), watched through IosContainer
// (watchCollection{Tracks,Albums,Artists,Friends}); the model subscribes ONCE
// for the app lifetime (CriticalDarlingsModel pattern). Sorting, filtering,
// looked-up covers, Remove and an album card's tracks are all shared.
//
// Known gaps: friend-detail navigation has no iOS screen yet (#196) — rows show
// activity + offer remove but don't push. The header Sync asks which service
// (the shared `collectionSyncChoices`) and opens its "Configure what syncs"
// sheet, the one Settings › Sync uses (Android's Collection does the same).
// See docs/plans/2026-06-17-ios-collection-195.md.

// ── Sort options: the shared CollectionSort (#593), Android's too ─────
typealias CollectionTrackSort = TrackSort
typealias CollectionAlbumSort = AlbumSort
typealias CollectionArtistSort = ArtistSort
typealias CollectionFriendSort = FriendSort

@MainActor @Observable
final class CollectionModel {
    // App-lifetime singleton; subscribes ONCE to the facade Flows (the
    // CriticalDarlingsModel pattern). The DAO Flows are reactive, so add/remove
    // anywhere in the app re-emits here and the UI updates with no manual reload.
    static let shared = CollectionModel()
    private let container = IosContainer.companion.shared

    var tracks: [Track] = []
    /// The Albums and Artists tabs as shown: sorted and filtered in Kotlin, off
    /// the main thread, once per change of the cards, sort or filter (#713). A
    /// cover found later arrives without a re-sort.
    private(set) var sortedAlbums: [IosCollectionAlbum] = []
    private(set) var sortedArtists: [IosCollectionArtist] = []
    /// Every card, before the filter (the tab labels).
    private(set) var albumCount = 0
    private(set) var artistCount = 0
    var friends: [Friend] = []

    // Per-tab sort — persisted across launches via the shared SettingsStore (#250),
    // so it survives app restart (not just screen recreation). The rawValue is the
    // Android enum .name, kept consistent across platforms. `loadingSorts`
    // suppresses the echo-write while loadSorts() applies the stored value.
    private var loadingSorts = false
    var trackSort: CollectionTrackSort = TrackSort.companion.DEFAULT {
        didSet { if !loadingSorts { Task { try? await container.setTracksSort(sort: trackSort.name) } } }
    }
    var albumSort: CollectionAlbumSort = AlbumSort.companion.DEFAULT {
        didSet {
            pushCardView()
            if !loadingSorts { Task { try? await container.setAlbumsSort(sort: albumSort.name) } }
        }
    }
    var artistSort: CollectionArtistSort = ArtistSort.companion.DEFAULT {
        didSet {
            pushCardView()
            if !loadingSorts { Task { try? await container.setArtistsSort(sort: artistSort.name) } }
        }
    }
    var friendSort: CollectionFriendSort = FriendSort.companion.DEFAULT {
        didSet { if !loadingSorts { Task { try? await container.setFriendsSort(sort: friendSort.name) } } }
    }

    // Free-text filter shared across tabs (mirrors LibraryViewModel._searchQuery).
    var searchQuery: String = "" {
        didSet { if searchQuery != oldValue { pushCardView() } }
    }

    /// Hands the sorts and filter to Kotlin, which sorts the cards again.
    private func pushCardView() {
        container.setCollectionView(albumSort: albumSort, artistSort: artistSort, query: searchQuery)
    }

    private var trackSub: Cancellable?
    private var albumSub: Cancellable?
    private var artistSub: Cancellable?
    private var countSub: Cancellable?
    private var friendSub: Cancellable?
    private var started = false

    func start() {
        guard !started else { return }
        started = true
        loadSorts()
        trackSub = container.watchCollectionTracks { [weak self] list in self?.tracks = list }
        pushCardView()
        albumSub = container.watchCollectionAlbums { [weak self] list in self?.sortedAlbums = list }
        artistSub = container.watchCollectionArtists { [weak self] list in self?.sortedArtists = list }
        countSub = container.watchCollectionCounts { [weak self] c in
            self?.albumCount = Int(c.albums)
            self?.artistCount = Int(c.artists)
        }
        friendSub = container.watchCollectionFriends { [weak self] list in self?.friends = list }
    }

    /// Restore the persisted per-tab sorts (#250). Guarded so applying the stored
    /// value doesn't immediately echo-write it back.
    private func loadSorts() {
        Task { @MainActor in
            loadingSorts = true
            if let s = (try? await container.getTracksSort()) ?? nil { trackSort = TrackSort.companion.fromName(name: s) }
            if let s = (try? await container.getAlbumsSort()) ?? nil { albumSort = AlbumSort.companion.fromName(name: s) }
            if let s = (try? await container.getArtistsSort()) ?? nil { artistSort = ArtistSort.companion.fromName(name: s) }
            if let s = (try? await container.getFriendsSort()) ?? nil { friendSort = FriendSort.companion.fromName(name: s) }
            loadingSorts = false
        }
    }

    /// Refresh each friend's cached now-playing (fire-and-forget in the repo).
    func refreshFriends() { container.refreshFriendsActivity() }
    /// Import friends from LB/Last.fm into the local DB (mirrors Android's
    /// FriendsViewModel.init), then the reactive flow shows them.
    func syncFriends() { container.syncFriends() }

    // ── Sorted + filtered views: the shared CollectionSort (#593) ──────
    var sortedTracks: [Track] { CollectionSort.shared.tracks(list: tracks, sort: shownTrackSort, query: searchQuery) }

    /// A songs sort for this visit only, never saved (Home's Recent Loves opens
    /// Collection sorted Recently Added: Android's `takeLinkTrackSort`). The
    /// person's own pick, or leaving the tab, drops it.
    private(set) var linkTrackSort: CollectionTrackSort?
    /// The songs sort shown: this visit's link sort, else the saved one.
    var shownTrackSort: CollectionTrackSort { linkTrackSort ?? trackSort }

    /// Applies a one-shot songs sort for this visit, without saving it.
    func applyLinkTrackSort(_ sort: TrackSort) { linkTrackSort = sort }
    /// The person picked a sort: it's theirs, and saved.
    func pickTrackSort(_ sort: TrackSort) { linkTrackSort = nil; trackSort = sort }
    /// The visit ended.
    func endLinkTrackSort() { linkTrackSort = nil }
    var sortedFriends: [Friend] { CollectionSort.shared.friends(list: friends, sort: friendSort, query: searchQuery) }

    // ── Mutations — LOCAL only (sync propagation lands with #194). ──────
    func removeTrack(_ t: Track)   { Task { try? await container.removeTrackFromCollection(track: t) } }
    /// Remove on an album card (#713): its saved copies go, its files' album is hidden.
    func removeAlbum(_ a: IosCollectionAlbum) { Task { try? await container.removeCollectionAlbum(album: a) } }
    /// Play or queue an album card's own tracks (merged copies and files).
    func playAlbum(_ a: IosCollectionAlbum, queue: Bool, coordinator: QueuePlaybackCoordinator) {
        Task {
            guard let q = try? await container.collectionAlbumQueue(album: a) else { return }
            if queue { q.tracks.forEach { coordinator.addToQueue($0) } }
            else { coordinator.setQueue(q.tracks, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: q.context) }
        }
    }
    func albumShown(_ a: IosCollectionAlbum) { container.collectionAlbumShown(album: a) }
    func artistShown(_ a: IosCollectionArtist) { container.collectionArtistShown(artist: a) }
    func removeFriend(_ f: Friend) { Task { try? await container.removeFriend(friendId: f.id) } }
    func pinFriend(_ f: Friend, _ pinned: Bool) { Task { try? await container.pinFriend(friendId: f.id, pinned: pinned) } }
}

// Tab order mirrors Android LibraryScreen + the iOS design (Artists, Albums,
// Songs, Friends) — not the Songs-first order from the original M3 sketch.
// Internal (not private) so the shell can request a sub-tab when navigating from
// the queue-source "Playing from: Collection" banner (#209).
enum CollectionTab: Int, CaseIterable { case artists = 0, albums = 1, songs = 2, friends = 3 }

struct CollectionView: View {
    @Environment(\.pcLayoutWidth) private var layoutWidth
    let onMenu: () -> Void
    /// One-shot sub-tab the shell injects when navigating from the queue-source
    /// banner (#209) — e.g. "Playing from: Collection" lands on Songs. Consumed
    /// once on appear, then cleared.
    @Binding var pendingTab: CollectionTab?
    /// One-shot songs sort for this visit (Home's Recent Loves), not saved.
    var pendingTrackSort: Binding<TrackSort?> = .constant(nil)

    @State private var model = CollectionModel.shared
    @State private var tab: CollectionTab = .artists
    @State private var path: [PCRoute] = []
    @State private var searchExpanded = false
    @FocusState private var searchFocused: Bool
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    @Environment(\.pcOpenSettingsTab) private var openSettingsTab
    /// The header Sync: which service (shared `collectionSyncChoices`), then its
    /// "Configure what syncs" sheet, the one Settings › Sync uses.
    @State private var sync = SyncViewModel()
    @State private var syncChoices: [CollectionSyncChoice] = []
    /// Loves-only rows (#861 step 3): each love provider with no library sync.
    @State private var loveSyncRows: [LoveSyncRow] = []
    @Environment(\.pcOpenPluginSettings) private var openPluginSettings
    @State private var showSyncPicker = false
    @State private var syncSheet: SyncConfigSheet?
    // Non-private so the synthesized memberwise init (which carries `onMenu`)
    // stays accessible from RootView. Observed for resolver-badge re-renders.
    var resolverCache = IosTrackResolverCache.shared

    var body: some View {
        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                // Trailing Sync: pick a service, then configure what syncs
                // (Android's Collection header action).
                PCPageHero(page: .collection, leading: .menu, onLeading: onMenu,
                           trailingIcon: "arrow.triangle.2.circlepath", trailingLabel: "Sync",
                           onTrailing: { openSyncPicker() })
                PCTabs(tabs: tabLabels, selection: Binding(
                    get: { tab.rawValue },
                    set: { tab = CollectionTab(rawValue: $0) ?? .artists }), page: .collection)
                sortBar

                ScrollView {
                    switch tab {
                    case .artists: artistsGrid
                    case .albums:  albumsGrid
                    case .songs:   songsList
                    case .friends: friendsList
                    }
                }
            }
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: PCRoute.self) { pcRouteDestination($0) }
        }
        .task { model.start() }
        // Refresh friend now-playing whenever the Friends tab is shown (mirrors
        // Android's activity refresh). Cheap + gated by the repo's rate guards.
        .onChange(of: tab) { _, t in if t == .friends { model.syncFriends(); model.refreshFriends() } }
        .confirmationDialog(CollectionSyncCopy.shared.TITLE, isPresented: $showSyncPicker, titleVisibility: .visible) {
            if syncChoices.isEmpty {
                Button(CollectionSyncCopy.shared.OPEN_SETTINGS) { openSettingsTab(SettingsTab.shared.SYNC) }
            } else {
                ForEach(syncChoices, id: \.providerId) { choice in
                    Button("\(choice.name) · \(choice.hint)") { pickSync(choice) }
                }
            }
            // A dialog holds no switches, so each loves row says its state and a tap
            // flips it ("Push loves to X"); signed out or not set up, it opens the
            // plug-in's settings instead, the saved choice kept.
            ForEach(loveSyncRows, id: \.id) { row in
                Button("\(row.menuLabel) · \(row.trailing ?? (row.checked ? "On" : "Off"))") {
                    if row.signedIn {
                        Task { try? await IosContainer.companion.shared.setLovePushEnabled(service: row.id, enabled: !row.pushOn) }
                    } else {
                        openPluginSettings(row.id)
                    }
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(syncChoices.isEmpty ? CollectionSyncCopy.shared.NONE_CONNECTED : CollectionSyncCopy.shared.MESSAGE)
        }
        // Turning a service on opens its sheet as the enable gate (Apple Music
        // asks for its sign-in first); sync starts at Done, as in Settings › Sync.
        .onChange(of: sync.pendingEnable) { _, new in
            if let id = new {
                syncSheet = .gate(id: id, name: syncChoices.first { $0.providerId == id }?.name ?? id)
            } else if case .gate = syncSheet {
                syncSheet = nil
            }
        }
        .onChange(of: sync.status) { _, new in
            if new == SyncViewModel.appleMusicAuthFailed { coordinator.notice = .init(message: new ?? "") }
        }
        .sheet(item: $syncSheet, onDismiss: {
            if sync.pendingEnable != nil { sync.cancelEnable() }
        }) { sheet in
            switch sheet {
            case .configure(let id, let name):
                ProviderSyncConfigSheet(target: ProviderConfigTarget(id: id, name: name))
            case .gate(let id, let name):
                ProviderSyncConfigSheet(
                    target: ProviderConfigTarget(id: id, name: name),
                    onDone: {
                        sync.confirmEnable()
                        coordinator.notice = .init(message: CollectionSyncCopy.shared.startedSyncing(name: name))
                    },
                    onCancel: { sync.cancelEnable() }
                )
            }
        }
        // Consume a shell-requested sub-tab (#209 queue-source banner → Songs).
        .onChange(of: pendingTab, initial: true) { _, t in
            if let t { tab = t; pendingTab = nil }
        }
        .onChange(of: pendingTrackSort.wrappedValue, initial: true) { _, s in
            if let s { model.applyLinkTrackSort(s); pendingTrackSort.wrappedValue = nil }
        }
        .onDisappear { model.endLinkTrackSort() }
    }

    private var tabLabels: [String] {
        ["Artists (\(model.artistCount))",
         "Albums (\(model.albumCount))",
         "Songs (\(model.tracks.count))",
         "Friends (\(model.friends.count))"]
    }

    // ── Sort / filter bar — cycling sort on the left, expanding search on the
    // right (mirrors Android's CollectionFilterBar). ──────────────────────
    private var sortBar: some View {
        HStack(spacing: 8) {
            Menu {
                sortMenuItems
            } label: {
                HStack(spacing: 4) {
                    Text(currentSortLabel).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1)
                    Image(systemName: "chevron.down").font(.system(size: 12, weight: .semibold)).foregroundStyle(PC.fg2)
                }
            }
            .buttonStyle(.plain)
            Spacer(minLength: 0)

            if searchExpanded {
                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass").font(.system(size: 13)).foregroundStyle(PC.fg3)
                    TextField("Filter…", text: $model.searchQuery)
                        .font(.system(size: 14)).foregroundStyle(PC.fg1)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .focused($searchFocused).submitLabel(.search)
                    Button {
                        model.searchQuery = ""
                        withAnimation(.easeOut(duration: 0.18)) { searchExpanded = false }
                    } label: {
                        Image(systemName: "xmark.circle.fill").font(.system(size: 15)).foregroundStyle(PC.fg3)
                    }
                    .buttonStyle(.plain)
                }
                .padding(.horizontal, 12).padding(.vertical, 7)
                .frame(width: 200)
                .background(PC.bgInset, in: Capsule())
                .overlay(Capsule().strokeBorder(PC.accent.opacity(0.5)))
                .transition(.move(edge: .trailing).combined(with: .opacity))
            } else {
                Button {
                    withAnimation(.easeOut(duration: 0.18)) { searchExpanded = true }
                    searchFocused = true
                } label: {
                    Image(systemName: "magnifyingglass").font(.system(size: 17)).foregroundStyle(PC.fg2)
                        .frame(width: 34, height: 34)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 8)
    }

    // Header Sync: the services this phone can sync (as Settings › Sync shows
    // them: Spotify signed in with its Client ID, Apple Music, which asks for
    // its sign-in when turned on, ListenBrainz with a token), marked syncing.
    private func openSyncPicker() {
        Task {
            await sync.load()
            let store = IosContainer.companion.shared.settingsStore
            var connected = Set<String>(["applemusic"])
            let spotifyToken = (try? await store.getSpotifyAccessToken()) ?? nil
            let clientId = ((try? await store.getSpotifyClientId()) ?? nil) ?? ""
            if spotifyToken != nil && !clientId.isEmpty { connected.insert("spotify") }
            let lbToken = ((try? await store.getListenBrainzToken()) ?? nil) ?? ""
            if !lbToken.isEmpty { connected.insert("listenbrainz") }
            let syncing = Set(["spotify", "applemusic", "listenbrainz"].filter { sync.enabled($0) })
            syncChoices = CollectionSyncChoicesKt.collectionSyncChoices(connected: connected, syncing: syncing)
            loveSyncRows = (try? await IosContainer.companion.shared.loveSyncMenuRows()) ?? []
            showSyncPicker = true
        }
    }

    private func pickSync(_ choice: CollectionSyncChoice) {
        if choice.syncing {
            syncSheet = .configure(id: choice.providerId, name: choice.name)
        } else {
            sync.requestEnable(choice.providerId)   // sets pendingEnable → the gate
        }
    }

    private var currentSortLabel: String {
        switch tab {
        case .songs:   return model.shownTrackSort.label
        case .albums:  return model.albumSort.label
        case .artists: return model.artistSort.label
        case .friends: return model.friendSort.label
        }
    }

    /// Sort options for the active tab — a real dropdown (was a tap-to-cycle
    /// button that confused the chevron-down affordance). Checkmarks the active one.
    @ViewBuilder private var sortMenuItems: some View {
        switch tab {
        case .songs:
            ForEach(TrackSort.entries, id: \.self) { s in
                Button { model.pickTrackSort(s) } label: { sortItemLabel(s.label, s == model.shownTrackSort) }
            }
        case .albums:
            ForEach(AlbumSort.entries, id: \.self) { s in
                Button { model.albumSort = s } label: { sortItemLabel(s.label, s == model.albumSort) }
            }
        case .artists:
            ForEach(ArtistSort.entries, id: \.self) { s in
                Button { model.artistSort = s } label: { sortItemLabel(s.label, s == model.artistSort) }
            }
        case .friends:
            ForEach(FriendSort.entries, id: \.self) { s in
                Button { model.friendSort = s } label: { sortItemLabel(s.label, s == model.friendSort) }
            }
        }
    }

    @ViewBuilder private func sortItemLabel(_ text: String, _ selected: Bool) -> some View {
        if selected { Label(text, systemImage: "checkmark") } else { Text(text) }
    }

    // ── Songs (list + resolver badges + context menu) ──────────────────
    private var songsList: some View {
        let items = model.sortedTracks
        return LazyVStack(spacing: 0) {
            ForEach(Array(items.enumerated()), id: \.element.id) { i, t in
                // The shared track row (#760).
                let play = { coordinator.setQueue(items, startIndex: i,
                                                  context: PlaybackContext(type: HomeModelKt.COLLECTION_CONTEXT, name: "Collection", id: nil)) }
                PCTrackRow(title: t.title, artist: t.artist, album: t.album, artworkUrl: t.artworkUrl,
                           isPlaying: coordinator.currentTrack?.id == t.id,
                           durationMs: t.duration?.int64Value,
                           onPlaySource: pcPlayFromSource(coordinator, title: t.title, artist: t.artist, play: play),
                           onTap: play)
                    .padding(.horizontal, 20).padding(.vertical, 8)
                .onAppear { resolverCache.resolve(ResolveRequest(artist: t.artist, title: t.title, album: t.album), order: i) }
                .onDisappear { IosTrackResolverCache.shared.leave(artist: t.artist, title: t.title) }
                .pcTrackContextMenu(t, coordinator: coordinator,
                    onGoToArtist: { path.append(.artist(t.artist)) },
                    onGoToAlbum: t.album.map { a in { path.append(.album(title: a, artist: t.artist)) } })
            }
            if items.isEmpty { emptyState(icon: "music.note", text: "No saved songs yet.") }
        }
        .padding(.vertical, 4).padding(.bottom, 130)
    }

    // ── Albums (2-col grid) ────────────────────────────────────────────
    private var albumsGrid: some View {
        let items = model.sortedAlbums
        return LazyVGrid(columns: PCLayout.columns(layoutWidth, gutter: homeGutter, spacing: 12), spacing: 16) {
            ForEach(items, id: \.rowId) { a in
                Button { path.append(.album(title: a.title, artist: a.artist)) } label: {
                    PCAlbumCard(title: a.title, artist: albumSubtitle(a), artworkUrl: a.artworkUrl, width: nil)
                }
                .buttonStyle(.plain)
                .onAppear { if a.artworkUrl == nil { model.albumShown(a) } }
                // The Collection's album menu always offers Remove (desktop's
                // collection-album menu): a local-only card is hidden, nothing saved (#713).
                .pcAlbumContextMenu(title: a.title, artist: a.artist, artworkUrl: a.artworkUrl,
                    coordinator: coordinator,
                    onGoToAlbum: { path.append(.album(title: a.title, artist: a.artist)) },
                    onGoToArtist: { path.append(.artist(a.artist)) },
                    onPlay: { model.playAlbum(a, queue: false, coordinator: coordinator) },
                    onQueue: { model.playAlbum(a, queue: true, coordinator: coordinator) },
                    onRemove: { model.removeAlbum(a) })
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 8).padding(.bottom, 130)
        .overlay { if items.isEmpty { emptyState(icon: "square.stack", text: "No saved albums yet.").padding(.top, 60) } }
    }

    private func albumSubtitle(_ a: IosCollectionAlbum) -> String {
        let n = Int(a.trackCount)
        if n > 0 {
            return "\(a.artist) · \(n) \(n == 1 ? "track" : "tracks")"
        }
        return a.artist
    }

    // ── Artists (3-col grid, circular) ─────────────────────────────────
    private var artistsGrid: some View {
        let items = model.sortedArtists
        return LazyVGrid(columns: PCLayout.columns(layoutWidth, gutter: homeGutter, spacing: 12), spacing: 16) {
            ForEach(items, id: \.id) { a in
                Button { path.append(.artist(a.name)) } label: {
                    PCArtistCard(name: a.name, imageUrl: a.imageUrl, width: nil)
                }
                .buttonStyle(.plain)
                .onAppear { if a.imageUrl == nil { model.artistShown(a) } }
                .pcArtistContextMenu(name: a.name, imageUrl: a.imageUrl, coordinator: coordinator,
                    onGoToArtist: { path.append(.artist(a.name)) })
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 12).padding(.bottom, 130)
        .overlay { if items.isEmpty { emptyState(icon: "person.crop.circle", text: "No saved artists yet.").padding(.top, 60) } }
    }

    // ── Friends (list) ─────────────────────────────────────────────────
    // Desktop's Friends tab: a grid of listener cards (`collection-page.js`), with this tab's menu.
    private var friendsList: some View {
        let items = model.sortedFriends
        return LazyVGrid(columns: PCLayout.columns(layoutWidth, gutter: homeGutter, spacing: 16), spacing: 20) {
            ForEach(items, id: \.id) { f in
                PCListenerCard(
                    name: f.displayName, avatarUrl: f.avatarUrl, width: nil,
                    onAir: f.isOnAir, pinned: FriendCard.shared.pinned(friend: f),
                    onOpen: { path.append(.friend(id: f.id, username: f.username, service: f.service, name: f.displayName)) },
                    onPlay: { playTopTracks(f) }
                ) { friendLines(f) }
                    .contextMenu {
                        // Listen along only while they're on air (Android parity);
                        // keep it available to STOP if already listening.
                        if f.isOnAir || ListenAlongController.shared.isActive(f) {
                            Button { ListenAlongController.shared.toggle(f) } label: {
                                Label(ListenAlongController.shared.isActive(f) ? "Stop Listening Along" : "Listen Along",
                                      systemImage: "headphones")
                            }
                        }
                        if f.pinnedToSidebar {
                            Button { model.pinFriend(f, false) } label: { Label("Unpin from Sidebar", systemImage: "pin.slash") }
                        } else {
                            Button { model.pinFriend(f, true) } label: { Label("Pin to Sidebar", systemImage: "pin") }
                        }
                        Button(role: .destructive) { model.removeFriend(f) } label: {
                            Label("Remove Friend", systemImage: "person.badge.minus")
                        }
                    }
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 8).padding(.bottom, 130)
        .overlay { if items.isEmpty { emptyState(icon: "person.2", text: "No friends yet.\nAdd friends in Settings.") } }
    }

    /// The lines under a friend's card: the service badge, the track while on air, or "Listening hidden".
    @ViewBuilder private func friendLines(_ f: Friend) -> some View {
        let card = FriendCard.shared
        VStack(spacing: 6) {
            PCBadge(text: card.serviceLabel(service: f.service)).padding(.top, 4)
            // One line always, empty when there's nothing to say, so every card in a row is one height.
            Group {
                if let track = card.nowPlaying(friend: f) {
                    Text(card.NOW_PLAYING_MARK).foregroundStyle(PC.textSuccess) + Text(track).foregroundStyle(PC.fg2)
                } else if card.showsHidden(friend: f) {
                    Text(card.LISTENING_HIDDEN).foregroundStyle(PC.fg3)
                } else {
                    Text("\u{00A0}")
                }
            }
            .font(.system(size: 11)).lineLimit(1).multilineTextAlignment(.center)
        }
    }

    /// Plays the friend's recent top 10 (desktop's `playListenerTopTracks`).
    private func playTopTracks(_ f: Friend) {
        Task {
            guard let r = try? await IosContainer.companion.shared.friendTopTracksPlay(
                service: f.service, username: f.username, name: f.displayName) else { return }
            if let q = r.queue { coordinator.setQueue(q.tracks, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: q.context) }
            if let m = r.message { coordinator.notice = QueuePlaybackCoordinator.Notice(message: m) }
        }
    }

    /// Relative "last active" label — port of Android FriendsScreen.formatTimeAgo.
    /// `timestampSeconds` is seconds-since-epoch (Friend.cachedTrackTimestamp).
    private func serviceBadge(_ service: String) -> (String, Color) {
        switch service {
        case "lastfm":       return ("Last.fm", ResolverColor.solid("lastfm"))
        case "listenbrainz": return ("ListenBrainz", Color(uiColor: UIColor(hex: 0xEB743B)))
        default:             return (service, PC.fg3)
        }
    }

    // ── Empty state ────────────────────────────────────────────────────
    private func emptyState(icon: String, text: String) -> some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 38)).foregroundStyle(PC.fg3)
            Text(text).font(.system(size: 14)).foregroundStyle(PC.fg2)
                .multilineTextAlignment(.center).padding(.horizontal, 40)
        }
        .frame(maxWidth: .infinity).padding(.top, 60)
    }
}
