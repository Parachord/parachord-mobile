import SwiftUI
import Shared

// MARK: - Critical Darlings + Fresh Drops (Android-parity layout)
//
// Match the Android screens (gradient header + list + Critical's critic blurb /
// Fresh's filter chips + release badge), not the design's grid — per the
// "Android wins on conflict" rule. Each row → AlbumScreen.

/// Shared page header bar — mirrors Android's TopAppBar: the title in ALL CAPS,
/// a light weight, letter-spaced (0.2em), on the SAME ROW as the leading
/// back/menu icon, with NO color background. Used by every pushed page + Home.
struct PCTopBar: View {
    enum Leading { case back, menu, none }
    let title: String
    var leading: Leading = .back
    var onLeading: (() -> Void)? = nil
    // Optional trailing icon action (e.g. Collection's Sync button). Default-nil
    // so existing call sites are unaffected.
    var trailingIcon: String? = nil
    var onTrailing: (() -> Void)? = nil

    var body: some View {
        HStack(spacing: 12) {
            if leading != .none {
                Button { onLeading?() } label: {
                    Image(systemName: leading == .back ? "chevron.left" : "line.3.horizontal")
                        .font(.system(size: 18, weight: .regular)).foregroundStyle(PC.fg1)
                        .frame(width: 34, height: 34)
                }
                .buttonStyle(.plain)
            }
            Text(title.uppercased())
                .font(.system(size: 21, weight: .light)).tracking(3.6)  // titleLarge · Light · 0.2em
                .foregroundStyle(PC.fg1).lineLimit(1)
            Spacer(minLength: 0)
            if let trailingIcon {
                Button { onTrailing?() } label: {
                    Image(systemName: trailingIcon)
                        .font(.system(size: 17, weight: .regular)).foregroundStyle(PC.fg1)
                        .frame(width: 34, height: 34)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 14).padding(.vertical, 6)
        .frame(maxWidth: .infinity)
    }
}

// MARK: - Loading skeletons (shimmer)
//
// Mirrors Android's shimmerBrush (a ~1.3s linear highlight sweep over a muted
// base). PCSkeletonBox is the primitive; PCSkeletonRow/Grid are the templates
// screens drop into their loading states.

struct PCSkeletonBox: View {
    var width: CGFloat? = nil
    var height: CGFloat? = nil
    var radius: CGFloat = 6
    @State private var x: CGFloat = -1
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        // The sweeping highlight is near-white in light mode but far too bright on
        // the dark inset surface — dim it heavily in dark mode.
        let highlight = Color.white.opacity(scheme == .dark ? 0.08 : 0.32)
        return RoundedRectangle(cornerRadius: radius, style: .continuous)
            .fill(PC.bgInset)
            .frame(width: width, height: height)
            .frame(maxWidth: width == nil ? .infinity : nil)
            .overlay(
                GeometryReader { g in
                    LinearGradient(colors: [.clear, highlight, .clear],
                                   startPoint: .leading, endPoint: .trailing)
                        .frame(width: g.size.width * 0.6)
                        .offset(x: x * g.size.width)
                }
            )
            .clipShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
            .onAppear { withAnimation(.linear(duration: 1.3).repeatForever(autoreverses: false)) { x = 1.5 } }
    }
}

/// A track/album-row skeleton: art square + two text lines.
struct PCSkeletonRow: View {
    var art: CGFloat = 56
    var body: some View {
        HStack(spacing: 12) {
            PCSkeletonBox(width: art, height: art, radius: 8)
            VStack(alignment: .leading, spacing: 8) {
                PCSkeletonBox(width: 170, height: 13, radius: 4)
                PCSkeletonBox(width: 110, height: 11, radius: 4)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 20).padding(.vertical, 10)
    }
}

struct PCSkeletonList: View {
    var count = 7
    var art: CGFloat = 56
    var body: some View {
        VStack(spacing: 0) { ForEach(0..<count, id: \.self) { _ in PCSkeletonRow(art: art) } }
    }
}

/// A grid of card skeletons in the real grid's columns: album cards (`PCCardSkeleton`), or with
/// `artists` artist cards (`PCArtistCardSkeleton`).
struct PCSkeletonGrid: View {
    var count = 6
    var artists = false
    @Environment(\.pcLayoutWidth) private var layoutWidth
    var body: some View {
        let grid = PCLayout.columns(layoutWidth, gutter: homeGutter, spacing: 12)
        LazyVGrid(columns: grid, spacing: 16) {
            ForEach(0..<max(count, grid.count * 2), id: \.self) { _ in
                if artists { PCArtistCardSkeleton(width: nil) } else { PCCardSkeleton(width: nil, lines: 1) }
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
    }
}

/// Shared tab strip — mirrors Android's SwipeableTabLayout: UPPERCASE, light,
/// letter-spaced labels with a purple underline indicator under the active tab,
/// no segmented-control chrome. Used by Pop / Recommendations / Artist.
struct PCTabs: View {
    let tabs: [String]
    @Binding var selection: Int
    /// The page whose colour the underline takes (under a page hero); nil: the accent.
    var page: DesignTokens.Page? = nil
    @Environment(\.colorScheme) private var colorScheme

    private var underline: Color {
        guard let page else { return PC.accent }
        return pcToken(PageHero.shared.tabColor(page: page, onDark: colorScheme == .dark))
    }

    var body: some View {
        // Horizontally scrollable (mirrors Android's ScrollableTabRow) so 4+
        // tabs don't overflow the screen width.
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 28) {
                ForEach(tabs.indices, id: \.self) { i in
                    Button { withAnimation(.easeOut(duration: 0.2)) { selection = i } } label: {
                        VStack(spacing: 0) {
                            Text(tabs[i].uppercased())
                                .font(.system(size: 12, weight: .light)).tracking(1.3)
                                .foregroundStyle(selection == i ? PC.fg1 : PC.fg3)
                                .padding(.vertical, 14)   // ~48dp tab height (Android parity)
                            Rectangle().fill(selection == i ? underline : .clear).frame(height: 2)
                        }
                        .fixedSize()
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 18)
        }
        .overlay(Rectangle().fill(PC.border).frame(height: 1), alignment: .bottom)
    }
}

// MARK: Critical Darlings

/// Re-runs a curated repository's flow on a later visit. The flows end after
/// one pass (cached list, then fresh), and these models are app-lifetime
/// singletons, so subscribing only once meant a process kept alive by
/// background audio never refreshed them. The repository's own TTL decides
/// whether a run actually hits the network; [minInterval] just stops every tab
/// switch from starting a run. A run still in flight is never cut short (an
/// interrupted Fresh Drops scan loses its progress).
@MainActor
final class RevalidatingWatch {
    private let watcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
    private var sub: Cancellable?
    private var running = false
    private var startedAt: Date?
    private let minInterval: TimeInterval

    init(minInterval: TimeInterval) { self.minInterval = minInterval }

    /// Starts a run unless one is in flight or the last started under
    /// [minInterval] ago. `force` (e.g. a new concert location) cancels any
    /// run in flight and starts over. `start` subscribes and must call `done`
    /// when the flow ends (pass it as `watchUntilDone`'s `onDone`). Returns
    /// whether it started.
    @discardableResult
    func run(force: Bool = false, _ start: (FlowWatcher, @escaping () -> Void) -> Cancellable) -> Bool {
        if !force {
            if running { return false }
            if let s = startedAt, Date().timeIntervalSince(s) < minInterval { return false }
        }
        sub?.cancel()
        running = true
        startedAt = Date()
        // Only the latest run may clear `running`: a cancelled run never calls
        // `done`, but guard on the generation anyway.
        generation += 1
        let gen = generation
        sub = start(watcher) { [weak self] in
            Task { @MainActor in if self?.generation == gen { self?.running = false } }
        }
        return true
    }
    private var generation = 0
}

@MainActor @Observable
final class CriticalDarlingsModel {
    // App-lifetime singleton. Watches the SHARED repository flow, which emits its
    // own disk-cached list first (instant on cold start) then the fresh one — the
    // repo owns persistence (cacheRead/cacheWrite), so there's no iOS-side cache.
    // Architecture realignment (plan 2026-06-12): no more collect-and-return-last
    // + parallel ios_critical_view.json.
    static let shared = CriticalDarlingsModel()
    private let container = IosContainer.companion.shared
    private let refresh = RevalidatingWatch(minInterval: 5 * 60)
    var albums: [CriticsPickAlbum] = []
    var isLoading = false
    var loaded = false
    /// The repository's error when the load failed with nothing to show.
    var error: String?
    /// Android's filter bar: search box, sort ("recent" / "artist"), refresh.
    var query = ""
    var sortMode = "recent"
    var refreshing = false

    var visibleAlbums: [CriticsPickAlbum] {
        container.filterAndSortCriticsPicks(albums: albums, query: query, sortMode: sortMode)
    }

    func load() async { start(force: false) }

    /// Try Again: starts over, past the revalidation interval and the repository's TTL.
    func retry() { start(force: true) }

    /// The refresh button: fetch the feed again past the repository's TTL.
    func refreshNow() {
        refreshing = true
        let started = Date()
        start(force: true) { [weak self] in
            // Spin at least 0.7 s so a fast refresh still reads as one (Android).
            let wait = max(0, 0.7 - Date().timeIntervalSince(started))
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
                self?.refreshing = false
            }
        }
    }

    private func start(force: Bool, finished: (() -> Void)? = nil) {
        refresh.run(force: force) { watcher, done in
            isLoading = true
            if force && albums.isEmpty { error = nil; loaded = false }
            return watcher.watchUntilDone(flow: container.criticsPicksFlow(forceRefresh: force), onEach: { [weak self] v in
                guard let self else { return }
                if let list = v as? [CriticsPickAlbum] {
                    if !list.isEmpty { withAnimation(.easeInOut(duration: 0.4)) { self.albums = list } }
                    self.error = nil
                } else if let e = v as? ResourceError {
                    self.error = e.message
                }
                self.isLoading = false
                self.loaded = true
            }, onDone: { [weak self] in
                Task { @MainActor in self?.isLoading = false; self?.loaded = true }
                done(); finished?()
            })
        }
    }
}

/// The artist line of a row whose own tap opens the album: a tap on the name
/// opens the artist (Android's `CriticsPickRow`). "Various Artists" has no page.
private struct CuratedArtistLink: View {
    let artist: String
    let open: () -> Void

    var body: some View {
        let name = Text(artist).font(.system(size: 13)).foregroundStyle(PC.fg2).lineLimit(1)
        if pcHasArtistPage(artist) {
            // A gesture, not a nested Button: VoiceOver leaves a button inside the
            // row's link out of the row's label, so the artist would go unread.
            // Its way to the artist is the menu's Go to Artist.
            name.highPriorityGesture(TapGesture().onEnded { open() })
        } else {
            name
        }
    }
}

private extension FreshDrop {
    /// Android's list key for the same row.
    var rowKey: String { "\(artist)|\(title)" }
}

struct CriticalDarlingsScreen: View {
    @State private var model = CriticalDarlingsModel.shared
    @Environment(\.dismiss) private var dismiss
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    @State private var navArtist: String?
    @State private var navAlbum: PCAlbumRef?

    var body: some View {
        VStack(spacing: 0) {
            PCPageHero(page: .criticalDarlings, line: PageHero.shared.line(page: .criticalDarlings, count: model.albums.isEmpty ? nil : KotlinInt(int: Int32(model.albums.count)), tracks: false), leading: .back, onLeading: { dismiss() })
            ScrollView {
                LazyVStack(spacing: 0) {
                    filterBar
                    if model.isLoading && !model.loaded {
                        PCSkeletonList(count: 6, art: 80)
                    } else if model.albums.isEmpty, let error = model.error {
                        PCErrorState(message: error) { model.retry() }
                    } else if model.albums.isEmpty && model.loaded {
                        PCEmptyState(message: UiMessages.shared.CRITICS_PICKS_EMPTY)
                    }
                    let visible = model.visibleAlbums
                    if model.loaded && visible.isEmpty && !model.query.trimmingCharacters(in: .whitespaces).isEmpty {
                        Text(UiMessages.shared.noResultsFor(query: model.query))
                            .font(.system(size: 14)).foregroundStyle(PC.fg3).padding(32)
                    }
                    ForEach(Array(visible.enumerated()), id: \.element.id) { _, album in
                        NavigationLink(value: PCRoute.album(title: album.title, artist: album.artist)) {
                            row(album)
                        }
                        .buttonStyle(.plain)
                        .pcAlbumContextMenu(title: album.title, artist: album.artist, artworkUrl: album.albumArt,
                            coordinator: coordinator,
                            onGoToAlbum: { navAlbum = PCAlbumRef(title: album.title, artist: album.artist) },
                            onGoToArtist: { navArtist = album.artist })
                        Divider().padding(.leading, 104)
                    }
                }
                .padding(.bottom, 130)
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .navigationDestination(item: $navArtist) { ArtistScreen(artistName: $0) }
        .navigationDestination(item: $navAlbum) { AlbumScreen(title: $0.title, artist: $0.artist) }
        .task { await model.load() }
    }

    // Android `CriticsFilterBar`: search toggle, sort menu, refresh.
    @State private var searchOpen = false

    private var filterBar: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Spacer()
                Button {
                    searchOpen.toggle()
                    if !searchOpen { model.query = "" }
                } label: {
                    Image(systemName: searchOpen ? "xmark" : "magnifyingglass")
                        .font(.system(size: 16)).foregroundStyle(PC.fg2).frame(width: 40, height: 40)
                }
                .accessibilityLabel(searchOpen ? "Close search" : "Search")
                Menu {
                    Button { model.sortMode = "recent" } label: {
                        if model.sortMode == "recent" { Label("Most Recent", systemImage: "checkmark") } else { Text("Most Recent") }
                    }
                    Button { model.sortMode = "artist" } label: {
                        if model.sortMode == "artist" { Label("Artist A\u{2013}Z", systemImage: "checkmark") } else { Text("Artist A\u{2013}Z") }
                    }
                } label: {
                    Image(systemName: "line.3.horizontal.decrease")
                        .font(.system(size: 16)).foregroundStyle(PC.fg2).frame(width: 40, height: 40)
                }
                .accessibilityLabel("Sort")
                Button { model.refreshNow() } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 16)).foregroundStyle(PC.fg2)
                        .rotationEffect(.degrees(model.refreshing ? 360 : 0))
                        .animation(model.refreshing ? .linear(duration: 1).repeatForever(autoreverses: false) : .default,
                                   value: model.refreshing)
                        .frame(width: 40, height: 40)
                }
                .disabled(model.refreshing)
                .accessibilityLabel("Refresh")
            }
            .padding(.horizontal, 8)
            if searchOpen {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass").font(.system(size: 14)).foregroundStyle(PC.fg3)
                    TextField("Search albums or artists\u{2026}", text: $model.query)
                        .font(.system(size: 14)).textInputAutocapitalization(.never).autocorrectionDisabled()
                    if !model.query.isEmpty {
                        Button { model.query = "" } label: {
                            Image(systemName: "xmark.circle.fill").foregroundStyle(PC.fg3)
                        }
                        .accessibilityLabel("Clear")
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .background(PC.bgInset, in: RoundedRectangle(cornerRadius: 8))
                .padding(.horizontal, 16).padding(.bottom, 8)
            }
        }
    }

    private func row(_ album: CriticsPickAlbum) -> some View {
        HStack(alignment: .top, spacing: 12) {
            pcCover(album.albumArt, seed: album.title + album.artist, size: 80, radius: 8, artist: album.artist, album: album.title)
            VStack(alignment: .leading, spacing: 3) {
                Text(album.title).font(.system(size: 15, weight: .semibold)).foregroundStyle(PC.fg1).lineLimit(2)
                CuratedArtistLink(artist: album.artist) { navArtist = album.artist }
                if !album.blurb.isEmpty {
                    // Android shows the full synopsis — no maxLines/truncation.
                    Text(album.blurb).font(.system(size: 12)).foregroundStyle(PC.fg3).padding(.top, 2)
                        .frame(maxWidth: PCLayout.readableMax, alignment: .leading)
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 20).padding(.vertical, 12)
        .contentShape(Rectangle())
    }
}

// MARK: Fresh Drops

@MainActor @Observable
final class FreshDropsModel {
    static let shared = FreshDropsModel()
    private let container = IosContainer.companion.shared
    private let refresh = RevalidatingWatch(minInterval: 5 * 60)
    var drops: [FreshDrop] = []
    var isLoading = false
    var loaded = false
    /// The repository's error when the load failed with nothing to show.
    var error: String?

    // Watch the shared repo flow (cached-first → fresh); re-run on a later
    // visit. `force` is Try Again.
    func load(force: Bool = false) async {
        refresh.run(force: force) { watcher, done in
            isLoading = true
            if force { error = nil; loaded = false }
            return watcher.watchUntilDone(flow: container.freshDropsFlow(), onEach: { [weak self] v in
                guard let self else { return }
                if let list = v as? [FreshDrop] {
                    if !list.isEmpty { withAnimation(.easeInOut(duration: 0.4)) { self.drops = list } }
                    self.error = nil
                } else if let e = v as? ResourceError {
                    self.error = e.message
                }
                self.isLoading = false
                self.loaded = true
            }, onDone: { [weak self] in
                Task { @MainActor in self?.isLoading = false; self?.loaded = true }
                done()
            })
        }
    }
}

private let freshFilters: [(key: String, label: String)] =
    [("all", "All"), ("album", "Albums"), ("ep", "EPs"), ("single", "Singles")]

/// Per-release-type pill/badge color (Fresh Drops, a discography, an album):
/// the one shared map (`DesignTokens.releaseTypeColor`, Android's too).
func pcReleaseTypeColor(_ key: String?) -> Color { PC.releaseType(key) }

struct FreshDropsScreen: View {
    @State private var model = FreshDropsModel.shared
    @State private var filter = "all"
    @State private var search = ""
    @State private var searchOpen = false
    @Environment(\.dismiss) private var dismiss
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    @State private var navArtist: String?
    @State private var navAlbum: PCAlbumRef?

    private var filtered: [FreshDrop] {
        let q = search.lowercased()
        return model.drops.filter { d in
            (filter == "all" || d.releaseType.lowercased() == filter) &&
            (q.isEmpty || d.title.lowercased().contains(q) || d.artist.lowercased().contains(q))
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            PCPageHero(page: .freshDrops, line: PageHero.shared.line(page: .freshDrops, count: model.drops.isEmpty ? nil : KotlinInt(int: Int32(model.drops.count)), tracks: false), leading: .back, onLeading: { dismiss() })
            ScrollView {
                LazyVStack(spacing: 0, pinnedViews: [.sectionHeaders]) {

                    Section {
                        if model.isLoading && !model.loaded {
                            PCSkeletonList(count: 6, art: 80)
                        } else if model.drops.isEmpty, let error = model.error {
                            PCErrorState(message: error) { Task { await model.load(force: true) } }
                        } else if filtered.isEmpty && model.loaded {
                            // Android's FreshDropsScreen empty states, in its order.
                            PCEmptyState(message: !search.isEmpty ? UiMessages.shared.noResultsFor(query: search)
                                         : filter != "all" ? UiMessages.shared.freshDropsFilterEmpty(type: filter)
                                         : UiMessages.shared.FRESH_DROPS_EMPTY)
                        }
                        // By release, not position: the list grows while it loads, and a
                        // row's taps and menu must stay on its own release.
                        ForEach(filtered, id: \.rowKey) { drop in
                            NavigationLink(value: PCRoute.album(title: drop.title, artist: drop.artist)) {
                                row(drop)
                            }
                            .buttonStyle(.plain)
                            .pcAlbumContextMenu(title: drop.title, artist: drop.artist, artworkUrl: drop.albumArt,
                                coordinator: coordinator,
                                onGoToAlbum: { navAlbum = PCAlbumRef(title: drop.title, artist: drop.artist) },
                                onGoToArtist: { navArtist = drop.artist })
                            Divider().padding(.leading, 112)
                        }
                    } header: {
                        filterBar
                    }
                }
                .padding(.bottom, 130)
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .navigationDestination(item: $navArtist) { ArtistScreen(artistName: $0) }
        .navigationDestination(item: $navAlbum) { AlbumScreen(title: $0.title, artist: $0.artist) }
        .task { await model.load() }
    }

    private var filterBar: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                // The release types in their colours; All takes the page's fill
                // when picked (desktop's FilterChips, Android's FreshDropsFilterBar).
                PCFilterChips(
                    chips: freshFilters.map { f in
                        PCChip(id: f.key, label: f.label,
                               color: f.key == "all" ? nil : UInt32(DesignTokens.shared.releaseTypeColor(type: f.key)))
                    },
                    selection: filter,
                    onSelect: { filter = $0 },
                    pageFill: UInt32(DesignTokens.Page.freshDrops.fill),
                    horizontalPadding: 0)
                .padding(.leading, CGFloat(DesignTokens.shared.SCREEN_GUTTER))
                Button {
                    withAnimation(.easeOut(duration: 0.2)) { searchOpen.toggle() }
                    if !searchOpen { search = "" }
                } label: {
                    Image(systemName: "magnifyingglass").font(.system(size: 17, weight: .regular))
                        .foregroundStyle(searchOpen ? PC.accent : PC.fg1).frame(width: 34, height: 34)
                }
                .buttonStyle(.plain).padding(.trailing, 14)
            }
            .padding(.vertical, 10)

            if searchOpen {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass").font(.system(size: 14)).foregroundStyle(PC.fg3)
                    TextField("Search releases or artists…", text: $search)
                        .font(.system(size: 14)).textInputAutocapitalization(.never).autocorrectionDisabled()
                    if !search.isEmpty {
                        Button { search = "" } label: {
                            Image(systemName: "xmark.circle.fill").foregroundStyle(PC.fg3)
                        }.buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(PC.bgInset, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                .padding(.horizontal, 20).padding(.bottom, 10)
            }
        }
        .background(PC.bgPrimary)
    }

    private func row(_ drop: FreshDrop) -> some View {
        HStack(spacing: 12) {
            pcCover(drop.albumArt, seed: drop.title + drop.artist, size: 80, radius: 8, artist: drop.artist, album: drop.title)
            VStack(alignment: .leading, spacing: 3) {
                Text(drop.title).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1).lineLimit(1)
                CuratedArtistLink(artist: drop.artist) { navArtist = drop.artist }
                HStack(spacing: 8) {
                    // The shared release badge (desktop's .release-badge).
                    PCReleaseBadge(type: drop.releaseType)
                    if let d = freshDate(drop.date) {
                        Text(d.text).font(.system(size: 12))
                            .foregroundStyle(d.upcoming ? PC.success : PC.fg3)
                    }
                }
                .padding(.top, 1)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 20).padding(.vertical, 9)
        .contentShape(Rectangle())
    }
}

/// Fresh Drops date label — mirrors Android's displayDate/isUpcoming:
/// "MMM d, yyyy" for past releases (grey), "Coming MMM d, yyyy" for future
/// (emerald). Input is ISO `yyyy-MM-dd`.
private let freshInFmt: DateFormatter = {
    let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd"; f.locale = Locale(identifier: "en_US_POSIX"); return f
}()
private let freshOutFmt: DateFormatter = {
    let f = DateFormatter(); f.dateFormat = "MMM d, yyyy"; f.locale = Locale(identifier: "en_US"); return f
}()
func freshDate(_ raw: String?) -> (text: String, upcoming: Bool)? {
    guard let raw, !raw.isEmpty else { return nil }
    guard let date = freshInFmt.date(from: String(raw.prefix(10))) else { return (raw, false) }
    let formatted = freshOutFmt.string(from: date)
    let upcoming = date > Date()
    return (upcoming ? "Coming \(formatted)" : formatted, upcoming)
}

// MARK: - Concerts (#10)
//
// Upcoming shows from the user's top recommended artists via the shared
// ConcertsRepository (Ticketmaster + SeatGeek). Needs the user's API keys in
// Settings; empty otherwise. Mirrors Android's ConcertsScreen layout.

@MainActor @Observable
final class ConcertsModel {
    static let shared = ConcertsModel()
    private let container = IosContainer.companion.shared
    private var store: SettingsStore { container.settingsStore }
    private let refresh = RevalidatingWatch(minInterval: 5 * 60)
    var events: [ConcertEvent] = []
    /// The artists' photos (the shared ConcertArtistImages), keyed by
    /// `concertArtistKey`; a row draws `container.concertPhotoUrl(event:images:)`.
    var artistImages: [String: String] = [:]
    @ObservationIgnored private let imageWatcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
    @ObservationIgnored private var imagesSub: Cancellable?
    /// The running photo lookup, cancelled when a new list replaces it.
    @ObservationIgnored private var imagesLoad: Cancellable?
    var isLoading = false
    var loaded = false
    /// The repository's error ("Failed to load concerts: …") when the load
    /// failed with nothing to show, shown as Android's Concerts screen does.
    var error: String?

    // ── Concert location (parity with Android's ConcertsViewModel #201) ──
    // Location lives on the Concerts PAGE now (was duplicated in each concert
    // plugin's Settings sheet). The picker (GPS detect / Nominatim typeahead /
    // radius) is driven from here.
    static let radiusOptions = [10, 25, 50, 100, 200]
    /// Display city of the committed location (nil/empty = unset).
    var concertCity = ""
    /// Saved radius in miles (default 50).
    var concertRadius = 50
    /// Nominatim typeahead results AND the geoIP "confirm me" suggestion.
    var locationSuggestions: [GeoLocation] = []
    /// Spinner state while GPS/geoIP detection runs.
    var isDetectingLocation = false
    /// Bound to the search TextField in the picker sheet.
    var locationQuery = ""
    /// Drives the location picker sheet's presentation (the screen binds to it).
    var showLocationPicker = false
    /// CoreLocation one-shot GPS helper (lazy — constructed on first detect).
    @ObservationIgnored private lazy var locationManager = IosLocationManager()
    /// Debounce handle for the typeahead search.
    @ObservationIgnored private var locationSearchTask: Task<Void, Never>?
    /// True once the initial location load has run (so `load()` reads the store once).
    @ObservationIgnored private var locationLoaded = false

    var hasLocation: Bool { !concertCity.isEmpty }

    // Watch the shared concerts flow (builds the artist seed, then streams the
    // ConcertsRepository's cached-first + fresh events). The repo owns persistence
    // — no iOS-side cache fighting it (architecture realignment; fixes the cache bug).
    func load() async {
        // Load the saved location once so the bar + radius render correctly.
        if !locationLoaded {
            locationLoaded = true
            let loc = try? await store.getConcertLocation()
            concertCity = loc?.city ?? ""
            concertRadius = Int(loc?.radiusMiles ?? 50)
            // Returning-user silent GPS auto-detect (Android parity, ConcertsViewModel.init):
            // no saved location AND permission ALREADY granted → detect via GPS in the
            // background and commit. Gated on `isAuthorized` so it NEVER prompts on a
            // browse, and GPS-only (no geoIP) so it never silently commits a coarse fix.
            if concertCity.isEmpty && locationManager.isAuthorized {
                autoDetectViaGps()
            }
        }
        watchArtistImages()
        subscribe(locationChanged: false)
    }

    /// The shared artist photos (Android parity: one app-wide cache).
    private func watchArtistImages() {
        guard imagesSub == nil else { return }
        imagesSub = imageWatcher.watch(flow: container.concertArtistImagesFlow()) { [weak self] v in
            let map = (v as? [String: String]) ?? [:]
            Task { @MainActor in self?.artistImages = map }
        }
    }

    /// Every loaded show's artist photo, in the shared batches of five (desktop's
    /// Concerts page). A new list cancels the lookups still to run for the old one.
    private func loadArtistImages(_ list: [ConcertEvent]) {
        imagesLoad?.cancel()
        imagesLoad = container.loadConcertArtistImages(events: list)
    }

    /// Silent cold-launch GPS auto-detect (Android parity). Commits a GPS fix when
    /// one lands; does nothing otherwise (no geoIP fallback, no permission prompt —
    /// the caller only invokes this when already authorized).
    private func autoDetectViaGps() {
        guard !isDetectingLocation else { return }
        isDetectingLocation = true
        Task { @MainActor in
            defer { isDetectingLocation = false }
            if let coords = await locationManager.detectViaGPS() {
                let name = (try? await container.reverseGeocode(lat: coords.lat, lng: coords.lon))
                    ?? "Current location"
                commitLocation(name, coords.lat, coords.lon)
            }
        }
    }

    /// (Re)subscribe to the concerts flow. It re-runs on a later visit (the
    /// repository's 30-min TTL decides whether that refetches), and a committed
    /// location/radius forces a fresh run that drops the old area's cached events
    /// (mirrors Android's `loadEvents(forceRefresh = true)` + `clearLocalEvents`).
    private func subscribe(locationChanged: Bool) {
        refresh.run(force: locationChanged) { watcher, done in
            isLoading = true
            return watcher.watchUntilDone(flow: container.concertsFlow(locationChanged: locationChanged), onEach: { [weak self] v in
                guard let self else { return }
                if let list = v as? [ConcertEvent] {
                    if !list.isEmpty {
                        withAnimation(.easeInOut(duration: 0.4)) { self.events = list }
                        self.loadArtistImages(list)
                    }
                    self.error = nil
                } else if let e = v as? ResourceError {
                    self.error = e.message
                }
                self.isLoading = false
                self.loaded = true
            }, onDone: { [weak self] in
                // Whatever happened, the load is over — never leave the skeleton up.
                Task { @MainActor in self?.isLoading = false; self?.loaded = true }
                done()
            })
        }
    }

    /// Try again after a failed load: a fresh fetch, past the revalidation interval.
    func retry() {
        error = nil
        subscribe(locationChanged: true)
    }

    /// Re-arm the concerts flow for a freshly-committed location/radius.
    private func reloadEvents() {
        loaded = false
        events = []
        error = nil
        subscribe(locationChanged: true)
    }

    // ── Location detection (#199 parity): GPS → geoIP → typeahead ────────

    /// Detect the user's concert location. GPS is trustworthy → COMMIT directly.
    /// geoIP is coarse on cellular → surface as a CONFIRMABLE suggestion (the
    /// user taps it to commit). Mirrors desktop/Android, adding GPS on iOS.
    func detectLocation() {
        guard !isDetectingLocation else { return }
        isDetectingLocation = true
        Task { @MainActor in
            defer { isDetectingLocation = false }

            // 1. Try GPS first (CoreLocation). City-level, single fix, ~10s cap.
            if let coords = await locationManager.detectViaGPS() {
                let name = (try? await container.reverseGeocode(lat: coords.lat, lng: coords.lon))
                    ?? "Current location"
                // GPS is trustworthy — commit immediately, clear any suggestions.
                locationSuggestions = []
                commitLocation(name, coords.lat, coords.lon)
                return
            }

            // 2. GPS denied/failed → geoIP fallback. Coarse on cellular, so do
            //    NOT silently commit — surface as a single confirmable suggestion.
            if let geo = try? await container.detectLocationByIp() {
                locationSuggestions = [geo]
            }
        }
    }

    /// Debounced Nominatim typeahead. ≥2 chars searches; empty clears.
    func searchLocation(_ query: String) {
        locationSearchTask?.cancel()
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2 else {
            locationSuggestions = []
            return
        }
        locationSearchTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 300_000_000)  // 300ms debounce
            if Task.isCancelled { return }
            let results = (try? await container.searchLocations(query: trimmed)) ?? []
            if Task.isCancelled { return }
            locationSuggestions = results
        }
    }

    /// Commit a chosen location (typeahead row OR the geoIP confirm suggestion).
    func pickLocation(_ g: GeoLocation) {
        locationSuggestions = []
        locationQuery = ""
        commitLocation(g.displayName, g.lat, g.lng)
    }

    /// Persist + apply a committed location: closes the picker (close-on-commit
    /// parity), persists to the store, and re-arms the concerts flow.
    private func commitLocation(_ city: String, _ lat: Double, _ lon: Double) {
        concertCity = city
        showLocationPicker = false   // close-on-commit (GPS / pick / confirmed geoIP)
        let radius = Int32(concertRadius)
        Task {
            try? await store.setConcertLocation(lat: lat, lon: lon, city: city, radiusMiles: radius)
            await MainActor.run { self.reloadEvents() }
        }
    }

    /// Change the search radius — persist + reload events for the new radius.
    func setConcertRadius(_ r: Int) {
        concertRadius = r
        let radius = Int32(r)
        Task {
            try? await store.setConcertRadius(radiusMiles: radius)
            await MainActor.run { self.reloadEvents() }
        }
    }

    func clearLocationSuggestions() {
        locationSuggestions = []
        locationQuery = ""
        locationSearchTask?.cancel()
    }
}

private let concertInFmt: DateFormatter = {
    let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd"; f.locale = Locale(identifier: "en_US_POSIX"); return f
}()
private func concertDate(_ raw: String?) -> Date? {
    guard let raw, raw.count >= 10 else { return nil }
    return concertInFmt.date(from: String(raw.prefix(10)))
}
private func concertFmt(_ raw: String?, _ pattern: String) -> String {
    guard let d = concertDate(raw) else { return "" }
    let f = DateFormatter(); f.dateFormat = pattern; f.locale = Locale(identifier: "en_US"); return f.string(from: d)
}

struct ConcertsScreen: View {
    @State private var model = ConcertsModel.shared
    @Environment(\.dismiss) private var dismiss
    /// A show's artist, opened on the On Tour tab (all their dates). Local
    /// item-based navigation, so it works from any host stack.
    @State private var navTourArtist: String?
    private let container = IosContainer.companion.shared

    private var grouped: [(month: String, events: [ConcertEvent])] {
        let sorted = model.events.filter { $0.date != nil }.sorted { ($0.date ?? "") < ($1.date ?? "") }
        var groups: [String: [ConcertEvent]] = [:]; var order: [String] = []
        for e in sorted {
            let m = concertFmt(e.date, "MMMM yyyy")
            if groups[m] == nil { order.append(m) }
            groups[m, default: []].append(e)
        }
        return order.map { ($0, groups[$0]!) }
    }

    var body: some View {
        VStack(spacing: 0) {
            PCPageHero(page: .concerts, line: PageHero.shared.line(page: .concerts, count: model.events.isEmpty ? nil : KotlinInt(int: Int32(model.events.count)), tracks: false), leading: .back, onLeading: { dismiss() })

            // Location bar — tap to open the picker. "Near {city} · {radius}mi"
            // when set, else "Set your location" (parity with Android's bar).
            locationBar

            // Radius chips appear once a location is set (Android parity).
            if model.hasLocation { radiusChips }

            ScrollView {
                // Banner renders immediately with the title — never gated behind
                // the content load.
                if model.isLoading && !model.loaded {
                    PCSkeletonList(count: 6, art: 56)
                } else if model.events.isEmpty, let error = model.error {
                    // A failed load: the repository's message and Try again
                    // (desktop's "Couldn't load concerts" ErrorState).
                    PCErrorState(message: error) { model.retry() }
                } else if model.events.isEmpty {
                    // iOS ships no Ticketmaster / SeatGeek keys (Android's
                    // build has them), so the hint names the keys instead of
                    // Android's "Add artists to your collection…".
                    PCEmptyState(message: UiMessages.shared.CONCERTS_EMPTY,
                                 hint: "Add Ticketmaster / SeatGeek keys in Settings to see shows.",
                                 icon: .ticket)
                } else {
                        LazyVStack(alignment: .leading, spacing: 0) {
                            ForEach(grouped, id: \.month) { group in
                                Text(group.month).font(.system(size: 13, weight: .semibold)).foregroundStyle(PC.fg2)
                                    .padding(.horizontal, 20).padding(.top, 16).padding(.bottom, 6)
                                // Use the stable event id, NOT enumerated offset:
                                // enumerated() restarts at 0 per month group, so
                                // offsets collided across groups in this one LazyVStack
                                // → duplicate ForEach ids → blank/mis-rendered rows
                                // (worse on iPad, where more groups are on-screen).
                                ForEach(group.events, id: \.id) { e in
                                    eventRow(e)
                                    Divider().padding(.leading, 80)
                                }
                            }
                        }
                        .padding(.bottom, 130)
                    }
                }
        }
        .toolbar(.hidden, for: .navigationBar)
        .task { await model.load() }
        .navigationDestination(item: $navTourArtist) { ArtistScreen(artistName: $0, initialTab: .onTour) }
        .sheet(isPresented: $model.showLocationPicker, onDismiss: { model.clearLocationSuggestions() }) {
            ConcertLocationPicker(model: model)
        }
    }

    // MARK: - Location bar + radius chips

    private var locationBar: some View {
        Button { model.showLocationPicker = true } label: {
            HStack(spacing: 8) {
                Image(systemName: "mappin.circle.fill").font(.system(size: 18)).foregroundStyle(PC.onTour)
                Text(model.hasLocation ? model.concertCity : "Set your location")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(model.hasLocation ? PC.fg1 : PC.fg2)
                    .lineLimit(1)
                Spacer(minLength: 0)
                if model.isDetectingLocation {
                    ProgressView().controlSize(.small).tint(PC.onTour)
                } else {
                    Text("\(model.concertRadius)mi").font(.system(size: 13)).foregroundStyle(PC.fg2)
                }
            }
            .padding(.horizontal, 20).padding(.vertical, 10)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private var radiusChips: some View {
        PCFilterChips(
            chips: ConcertsModel.radiusOptions.map { PCChip(id: String($0), label: "\($0)mi") },
            selection: String(model.concertRadius),
            onSelect: { if let r = Int($0) { model.setConcertRadius(r) } },
            pageFill: UInt32(DesignTokens.Page.concerts.fill))
        .padding(.bottom, 8)
    }

    private func eventRow(_ e: ConcertEvent) -> some View {
        let artist = container.concertArtistName(event: e)
        // Nil when the event names no artist: then the row opens nothing (shared rule).
        let tourArtist = container.concertTourArtist(event: e)
        return eventRowContent(e, artist: artist)
            .contentShape(Rectangle())
            // The row opens the artist's On Tour tab; the ticket link keeps its own tap.
            .onTapGesture { if let tourArtist { navTourArtist = tourArtist } }
            // One VoiceOver element reading the row's text (date, artist, venue,
            // place), with the open as its default action and Tickets as a named one.
            .accessibilityElement(children: .combine)
            .modifier(ConcertRowAccessibility(
                tourArtist: tourArtist,
                tickets: (e.ticketUrl.flatMap { URL(string: $0) }).map { [(label: HomeCopy.shared.TICKETS, url: $0)] } ?? [],
                open: { navTourArtist = $0 }))
    }

    private func eventRowContent(_ e: ConcertEvent, artist: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(spacing: 1) {
                Text(concertFmt(e.date, "MMM").uppercased()).font(.system(size: 10, weight: .bold)).tracking(0.5)
                    .foregroundStyle(PC.onTour)
                Text(concertFmt(e.date, "d")).font(.system(size: 20, weight: .bold)).foregroundStyle(PC.fg1)
                Text(concertFmt(e.date, "EEE")).font(.system(size: 10)).foregroundStyle(PC.fg3)
            }
            .frame(width: 44)
            concertImage(container.concertPhotoUrl(event: e, images: model.artistImages), seed: artist)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(artist).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1).lineLimit(1)
                    Spacer(minLength: 0)
                    if let url = e.ticketUrl, let u = URL(string: url) {
                        Link(destination: u) {
                            Image(systemName: "arrow.up.right.square").font(.system(size: 16)).foregroundStyle(PC.onTour)
                        }
                    }
                }
                if let v = e.venueName, !v.isEmpty { Text(v).font(.system(size: 13)).foregroundStyle(PC.fg2).lineLimit(1) }
                let loc = e.displayLocation ?? [e.city, e.state].compactMap { $0 }.joined(separator: ", ")
                if !loc.isEmpty {
                    HStack(spacing: 6) {
                        Text(loc).font(.system(size: 11)).foregroundStyle(PC.fg3).lineLimit(1)
                        if let t = e.time, !t.isEmpty { Text("· \(t)").font(.system(size: 11)).foregroundStyle(PC.fg3) }
                    }
                }
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 10)
    }

    @ViewBuilder
    private func concertImage(_ url: String?, seed: String) -> some View {
        if let url, let u = URL(string: url) {
            // Held a quarter of the way down (desktop's `center 25%`) so faces stay in.
            PCCachedImage(url: u) { img in
                img.resizable().aspectRatio(contentMode: .fill)
                    .frame(width: 56, height: 56, alignment: Alignment(horizontal: .center, vertical: .concertPhotoFocus))
            } placeholder: { PCArtwork(name: seed, size: 56, radius: 8) }
                .frame(width: 56, height: 56).clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        } else { PCArtwork(name: seed, size: 56, radius: 8) }
    }
}

/// A concert row's VoiceOver actions: the default action opens the artist's
/// On Tour tab (when the event names one), and "Tickets" opens the ticket link,
/// so both stay reachable on the combined element.
struct ConcertRowAccessibility: ViewModifier {
    let tourArtist: String?
    /// The seller links: one gets "Tickets", several get one action each ("Tickets from <seller>", shared copy).
    let tickets: [(label: String, url: URL)]
    let open: (String) -> Void
    @Environment(\.openURL) private var openURL

    func body(content: Content) -> some View {
        var view = AnyView(content
            .accessibilityAddTraits(tourArtist != nil ? .isButton : [])
            .accessibilityHint(tourArtist.map { HomeCopy.shared.concertsOf(artist: $0) } ?? "")
            .accessibilityAction { if let tourArtist { open(tourArtist) } })
        for t in tickets {
            let name = tickets.count == 1 ? HomeCopy.shared.TICKETS : HomeCopy.shared.ticketsFrom(seller: t.label)
            view = AnyView(view.accessibilityAction(named: name) { openURL(t.url) })
        }
        return view
    }
}

/// A concert photo's focus: a quarter of the way down (the shared
/// `CONCERT_PHOTO_FOCUS_Y`, desktop's `object-position: center 25%`). An
/// aspect-filled image framed with this guide keeps that line of it at the
/// same line of the frame, so faces aren't cut off.
extension VerticalAlignment {
    private enum ConcertPhotoFocus: AlignmentID {
        static func defaultValue(in d: ViewDimensions) -> CGFloat {
            d.height * CGFloat(HomePageKt.CONCERT_PHOTO_FOCUS_Y)
        }
    }
    static let concertPhotoFocus = VerticalAlignment(ConcertPhotoFocus.self)
}

// MARK: - Concert location picker (#201)
//
// The redesigned picker shown from the Concerts page (was a per-plugin Settings
// section). Mirrors Android's `LocationSearchDialog`: a prominent tonal "Use my
// current location" button with inline spinner, an "or search" divider, a
// bordered rounded search field, and a scrollable suggestion list. GPS commits
// directly; geoIP surfaces below as a confirmable suggestion. Closing/committing
// is owned by ConcertsModel (close-on-commit parity with Android).
private struct ConcertLocationPicker: View {
    @Bindable var model: ConcertsModel
    @Environment(\.dismiss) private var dismiss

    /// Binding that fires the debounced typeahead as the user types.
    private var queryBinding: Binding<String> {
        Binding(get: { model.locationQuery },
                set: { model.locationQuery = $0; model.searchLocation($0) })
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    // "Currently: {city}" header when a location is set.
                    if model.hasLocation {
                        HStack(spacing: 6) {
                            Image(systemName: "mappin.circle.fill").font(.system(size: 14)).foregroundStyle(PC.onTour)
                            Text("Currently: \(model.concertCity)")
                                .font(.system(size: 13)).foregroundStyle(PC.fg2)
                        }
                    }

                    // Primary action — use current location (GPS commits; geoIP
                    // surfaces below as a confirmable suggestion).
                    Button { model.detectLocation() } label: {
                        HStack(spacing: 8) {
                            if model.isDetectingLocation {
                                ProgressView().controlSize(.small).tint(PC.onTour)
                            } else {
                                Image(systemName: "location.fill").font(.system(size: 16))
                            }
                            Text(model.isDetectingLocation ? "Detecting…" : "Use my current location")
                                .font(.system(size: 15, weight: .medium))
                        }
                        .foregroundStyle(PC.onTour)
                        .frame(maxWidth: .infinity)
                        .frame(height: 48)
                        .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(PC.onTour.opacity(0.14)))
                    }
                    .buttonStyle(.plain)
                    .disabled(model.isDetectingLocation)

                    // "or search" divider.
                    HStack(spacing: 8) {
                        Rectangle().fill(PC.border).frame(height: 1)
                        Text("or search").font(.system(size: 12)).foregroundStyle(PC.fg2).fixedSize()
                        Rectangle().fill(PC.border).frame(height: 1)
                    }

                    // Bordered rounded search field (Nominatim typeahead).
                    HStack(spacing: 10) {
                        Image(systemName: "magnifyingglass").font(.system(size: 16)).foregroundStyle(PC.fg2)
                        TextField("Search any city…", text: queryBinding)
                            .textInputAutocapitalization(.words)
                            .autocorrectionDisabled()
                            .submitLabel(.search)
                            .font(.system(size: 15))
                    }
                    .padding(.horizontal, 14).padding(.vertical, 13)
                    .background(
                        RoundedRectangle(cornerRadius: 12, style: .continuous)
                            .fill(PC.bgInset)
                            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(PC.border, lineWidth: 1))
                    )

                    // Suggestion list (typeahead results + the geoIP confirm row).
                    if !model.locationSuggestions.isEmpty {
                        VStack(spacing: 2) {
                            ForEach(Array(model.locationSuggestions.enumerated()), id: \.offset) { _, g in
                                Button { model.pickLocation(g) } label: {
                                    HStack(spacing: 10) {
                                        Image(systemName: "mappin.and.ellipse").font(.system(size: 16))
                                            .foregroundStyle(PC.onTour.opacity(0.85))
                                        Text(g.displayName).font(.system(size: 15)).foregroundStyle(PC.fg1)
                                            .lineLimit(2).multilineTextAlignment(.leading)
                                        Spacer(minLength: 0)
                                    }
                                    .padding(.horizontal, 12).padding(.vertical, 12)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
                .padding(20)
            }
            .background(PC.bgPrimary.ignoresSafeArea())
            .navigationTitle("Set concert location")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }.tint(PC.accent)
                }
            }
        }
    }
}
