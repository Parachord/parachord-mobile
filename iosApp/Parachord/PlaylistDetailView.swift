import SwiftUI
import Shared

// MARK: - Playlist detail (phase 5.4)
//
// Loads + shows the tracks of a single ListenBrainz weekly playlist via
// the shared WeeklyPlaylistsRepository. The header (kind, date, blurb) comes
// from the recommendation sections (`IosContainer.weeklyPlaylistHeader`, the
// shared rule Android's WeeklyPlaylistScreen uses). The tracks are
// metadata-only LB tracks that resolve per visible row.

@MainActor
@Observable
final class PlaylistDetailViewModel {

    private let container = IosContainer.companion.shared

    let playlistId: String
    let title: String
    /// `weekly-jam` / `weekly-exploration` when the route knew it (the saved name's kind with no header).
    let contextType: String?

    var tracks: [IosPlaylistTrack] = []
    /// The weekly header from the recommendation sections; nil when the page
    /// doesn't carry this playlist (the passed title shows alone).
    var header: IosWeeklyHeader?
    /// Metadata-only shared Tracks (no resolver IDs) — what the coordinator
    /// queues + resolves on the fly. Parallel to `tracks` by index.
    var trackEntities: [Track] = []
    var isLoading = false
    var loaded = false
    /// Whether this ephemeral weekly playlist is already saved to the library
    /// (#236). Reactive — flips when the save lands (or if it's already saved).
    var saved = false
    var saving = false
    private var savedSub: Cancellable?
    private var headerSub: Cancellable?

    init(playlistId: String, title: String, contextType: String? = nil) {
        self.playlistId = playlistId
        self.title = title
        self.contextType = contextType
    }

    /// The header line: the shared headline once the header arrives, else the route's title.
    var headline: String { header?.headline ?? title }
    /// The playlist's name: the header's label once it arrives (a link passes no title).
    var displayTitle: String { header?.title ?? title }
    /// `weekly-jam` / `weekly-exploration`: the route's, else the header's (a link
    /// passes only the id), else nil (not a weekly playlist, or not known yet). The
    /// shared `weeklyPlayType`, Android's rule too.
    var weeklyType: String? {
        WeeklyPlaylistHeaderKt.weeklyPlayType(routeType: contextType, headerType: header?.contextType)
    }

    func load() async {
        // Start watching saved-state regardless of the early-return below, so a
        // re-opened (already-saved) playlist shows "Saved".
        if savedSub == nil {
            savedSub = container.watchWeeklyPlaylistSaved(playlistId: playlistId) { [weak self] yes in
                self?.saved = yes.boolValue
            }
        }
        // The header fills in when the recommendation sections first carry
        // this playlist (at once if they already do), as desktop waits for
        // its weekly data; a view opened before the page loaded shows the
        // route's title until then.
        if headerSub == nil {
            headerSub = container.watchWeeklyPlaylistHeader(playlistId: playlistId) { [weak self] h in
                self?.header = h
            }
        }
        guard !loaded else { return }
        isLoading = true
        tracks = (try? await container.loadWeeklyPlaylistTracks(playlistId: playlistId)) ?? []
        trackEntities = tracks.map { Self.makeTrack($0) }
        isLoading = false
        loaded = true

        // NOTE: tracks are NOT bulk-resolved here. Resolution is driven
        // per-visible-row from the List (`.onAppear`), mirroring the
        // desktop's ResolutionScheduler, which resolves ONLY imminently-
        // visible tracks (viewport + overscan) rather than the whole list.
        // Bulk-resolving a 50-track playlist on open fired ~50 Spotify
        // searches (+ ~50 iTunes) in one burst, which tripped Spotify's
        // abuse window (HTTP 429, Retry-After ~3600s) on the shared client
        // ID. See `resolveVisible(_:)`.
    }

    /// Stops both watches (saved state, header) when the view goes away; a
    /// return runs `load()` again, which starts them over.
    func stop() {
        savedSub?.cancel(); savedSub = nil
        headerSub?.cancel(); headerSub = nil
    }

    /// Save this ephemeral weekly playlist to the library (#236). No-op if empty
    /// or already saved/in-flight; `saved` flips reactively via the watcher.
    func save() {
        guard !saved, !saving, !trackEntities.isEmpty else { return }
        saving = true
        let artwork = tracks.compactMap { $0.albumArt }.first { !$0.isEmpty }
        Task {
            _ = try? await container.saveWeeklyPlaylist(
                playlistId: playlistId,
                // A per-week name: sync merges playlists by name (shared weeklySavedName).
                title: container.weeklySavedName(playlistId: playlistId, contextType: weeklyType),
                description: header?.blurb,
                artworkUrl: artwork, tracks: trackEntities)
            saving = false
        }
    }

    /// Resolve a single track on demand (called when its row scrolls into
    /// view), tagged with its row `index` as the priority order so the shared
    /// cache drains top-down (top of the page first), not in `onAppear` order.
    /// The cache dedups by key + in-flight + queued, so this is safe to call
    /// repeatedly as rows recycle.
    func resolveVisible(_ track: IosPlaylistTrack, index: Int) {
        IosTrackResolverCache.shared.resolve(
            ResolveRequest(artist: track.artist, title: track.title, album: track.album),
            order: index
        )
    }

    /// Build a metadata-only shared `Track` from an LB playlist track. The
    /// 19-param Kotlin-bridged initializer overwhelms Swift's inline type
    /// checker in a `.map` closure, so it lives in a standalone func.
    private static func makeTrack(_ t: IosPlaylistTrack) -> Track {
        Track(
            id: t.id, title: t.title, artist: t.artist,
            album: t.album, albumId: nil, duration: nil, artworkUrl: t.albumArt,
            sourceType: nil, sourceUrl: nil, addedAt: 0,
            resolver: nil, spotifyUri: nil, soundcloudId: nil,
            spotifyId: nil, appleMusicId: nil, isrc: nil, recordingMbid: nil,
            artistMbid: nil, releaseMbid: nil, crossResolverEnrichedAt: nil, inCollection: true, albumArtist: nil, fileAlbumArtist: nil, discNumber: nil, trackNumber: nil, year: nil
        )
    }
}

struct PlaylistDetailView: View {
    @State private var model: PlaylistDetailViewModel
    @State private var navArtist: String?
    @State private var navAlbum: PCAlbumRef?
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    @Environment(\.dismiss) private var dismiss
    /// Observed so badge rows re-render as background resolution lands.
    private var resolverCache = IosTrackResolverCache.shared

    init(playlistId: String, title: String, contextType: String? = nil) {
        _model = State(initialValue: PlaylistDetailViewModel(playlistId: playlistId, title: title, contextType: contextType))
    }

    /// Queue-source context (#209) so the queue panel shows a "Playing from: …"
    /// link back to this playlist.
    private var playlistContext: PlaybackContext {
        // A weekly playlist plays under its own context type and ListenBrainz id, named as
        // Android names it ("This Week's Weekly Jams", the shared weeklyContext), so Jump
        // back in can offer it unsaved (#977); anything else is a saved playlist.
        // A link passes only the id: the type then comes from the header.
        guard let type = model.weeklyType else {
            return PlaybackContext(type: "playlist", name: model.displayTitle, id: model.playlistId)
        }
        // Before the header arrives (or once the sections no longer carry the playlist) there is
        // no week label: the shared weeklyContext names it by the queue label alone, as Android does.
        let header = model.header
        return RecommendationQueuesKt.weeklyContext(weekly: WeeklyInfo(
            id: model.playlistId, contextType: type,
            label: RecommendationQueuesKt.weeklyQueueLabel(contextType: type),
            weekLabel: header?.weekLabel ?? "", date: nil))
    }

    /// First 4 distinct track covers for the header mosaic.
    private var covers: [String] {
        var seen = Set<String>(); var out: [String] = []
        for t in model.tracks {
            guard let a = t.albumArt, !a.isEmpty, seen.insert(a).inserted else { continue }
            out.append(a); if out.count == 4 { break }
        }
        return out
    }

    var body: some View {
        VStack(spacing: 0) {
            PCTopBar(title: model.displayTitle, leading: .back, onLeading: { dismiss() })
            if model.isLoading && !model.loaded {
                ScrollView { VStack(spacing: 0) { ForEach(0..<8, id: \.self) { _ in PCTrackRowSkeleton() } } }
            } else if model.tracks.isEmpty {
                ContentUnavailableView("No tracks", systemImage: "music.note.list",
                    description: Text("This playlist came back empty."))
            } else {
                ScrollView {
                    header
                    LazyVStack(spacing: 0) {
                        // ZIP tracks + entities so the two parallel arrays are always
                        // paired — `tracks` and `trackEntities` are set in two separate
                        // @Observable assignments (non-atomic), so a raw
                        // `trackEntities[index]` can go out of range mid-update and
                        // crash on the next render (e.g. after a background auto-advance
                        // changes currentTrack). #322.
                        ForEach(Array(zip(model.tracks, model.trackEntities).enumerated()), id: \.offset) { index, pair in
                            let (track, entity) = pair
                            row(index: index, track: track) {
                                coordinator.setQueue(model.trackEntities, startIndex: index, context: playlistContext)
                            }
                            .onAppear { model.resolveVisible(track, index: index) }
                            .onDisappear { IosTrackResolverCache.shared.leave(artist: track.artist, title: track.title) }
                            .pcTrackContextMenu(
                                entity, coordinator: coordinator,
                                onGoToArtist: { navArtist = entity.artist },
                                onGoToAlbum: entity.album.map { album in
                                    { navAlbum = PCAlbumRef(title: album, artist: entity.artist) }
                                })
                        }
                    }
                    .padding(.bottom, 130)
                }
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        // On an iPad the header and tracks sit in a centred column (`LIST_MAX`).
        .pcListColumn()
        .navigationDestination(item: $navArtist) { ArtistScreen(artistName: $0) }
        .navigationDestination(item: $navAlbum) { AlbumScreen(title: $0.title, artist: $0.artist) }
        .task { await model.load() }
        .onDisappear { model.stop() }
    }

    // Mosaic cover + title + meta + Play All / Save (Android WeeklyPlaylistScreen).
    private var header: some View {
        VStack(spacing: 12) {
            LazyVGrid(columns: [GridItem(.fixed(80), spacing: 0), GridItem(.fixed(80), spacing: 0)], spacing: 0) {
                ForEach(0..<4, id: \.self) { j in
                    mosaicCell(j < covers.count ? covers[j] : nil, seed: "\(model.playlistId)\(j)")
                }
            }
            .frame(width: 160, height: 160)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
            .shadow(color: .black.opacity(0.12), radius: 10, y: 5)

            Text(model.headline).font(.system(size: 18, weight: .semibold)).foregroundStyle(PC.fg1)
                .multilineTextAlignment(.center)
            Text("ListenBrainz · \(model.tracks.count) tracks").font(.system(size: 13)).foregroundStyle(PC.fg2)
            if let blurb = model.header?.blurb, !blurb.isEmpty {
                Text(blurb).font(.system(size: 13)).foregroundStyle(PC.fg2)
                    .multilineTextAlignment(.center).lineLimit(2)
            }

            HStack(spacing: 10) {
                Button { coordinator.setQueue(model.trackEntities, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: playlistContext) } label: {
                    Label("Play All", systemImage: "play.fill").font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(.white).padding(.horizontal, 22).frame(height: 40)
                        .background(PC.fillAccent, in: Capsule())
                }.buttonStyle(.plain)
                // Save the ephemeral weekly playlist to the library (#236). Flips
                // to "Saved" reactively once written (or if already saved).
                Button { model.save() } label: {
                    Label(model.saved ? "Saved" : "Save",
                          systemImage: model.saved ? "checkmark" : "square.and.arrow.down")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(model.saved ? PC.accent : PC.fg1)
                        .padding(.horizontal, 18).frame(height: 40)
                        .overlay(Capsule().strokeBorder(model.saved ? PC.accent : PC.border))
                }
                .buttonStyle(.plain)
                .disabled(model.saved || model.saving || model.trackEntities.isEmpty)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 20).padding(.top, 12).padding(.bottom, 16)
    }

    @ViewBuilder
    private func mosaicCell(_ url: String?, seed: String) -> some View {
        if let url, let u = URL(string: url) {
            PCCachedImage(url: u) { img in img.resizable().aspectRatio(contentMode: .fill) }
                placeholder: { PCArtwork(name: seed, size: 80, radius: 0) }
                .frame(width: 80, height: 80).clipped()
        } else { PCArtwork(name: seed, size: 80, radius: 0) }
    }

    /// The shared track row (#760).
    private func row(index: Int, track: IosPlaylistTrack, onTap: @escaping () -> Void) -> some View {
        let isCurrent = index < model.trackEntities.count
            && coordinator.currentTrack?.id == model.trackEntities[index].id
        return PCTrackRow(title: track.title, artist: track.artist, album: track.album,
                          artworkUrl: track.albumArt, subtitle: albumLine(track), number: index + 1,
                          isPlaying: isCurrent, durationMs: track.durationMs?.int64Value,
                          onPlaySource: pcPlayFromSource(coordinator, title: track.title, artist: track.artist, play: onTap),
                          onTap: onTap)
            .padding(.horizontal, 20).padding(.vertical, 8)
    }

    @ViewBuilder
    private func trackArt(_ track: IosPlaylistTrack) -> some View {
        if let url = track.albumArt, let u = URL(string: url) {
            PCCachedImage(url: u) { img in img.resizable().aspectRatio(contentMode: .fill) }
                placeholder: { PCArtwork(name: track.title + track.artist, size: 44, radius: 6) }
                .frame(width: 44, height: 44).clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        } else { PCArtwork(name: track.title + track.artist, size: 44, radius: 6) }
    }

    private func albumLine(_ track: IosPlaylistTrack) -> String {
        if let album = track.album, !album.isEmpty {
            return "\(track.artist) · \(album)"
        }
        return track.artist
    }
}

// MARK: - Saved playlists library (iOS playlist views — list / detail / edit)
//
// The Playlists tab + a saved-playlist detail backed by the SQLDelight DB
// (playlistDao / playlistTrackDao via IosContainer), distinct from the
// EPHEMERAL weekly PlaylistDetailView above (WeeklyPlaylistsRepository). Detail
// supports full edit: rename, delete, remove track, and drag-to-reorder (the
// #220 List + .onMove + always-active editMode pattern). Saving a weekly
// playlist (#236) lands here.

/// Global "new playlist" create prompt (#242). The track menu's Add-to-Playlist
/// "New Playlist…" and the FAB's "New Playlist" both trigger it; a single alert
/// hosted at the ContentView root presents the name field and creates the
/// playlist — optionally appending a pending track (the add-to-playlist case).
@MainActor
@Observable
final class PlaylistCreator {
    static let shared = PlaylistCreator()
    private init() {}
    var showing = false
    var name = ""
    private var pendingTrack: Track?

    func start(track: Track? = nil) { pendingTrack = track; name = ""; showing = true }

    func create() {
        let n = name.trimmingCharacters(in: .whitespaces)
        let track = pendingTrack
        pendingTrack = nil
        guard !n.isEmpty else { return }
        Task {
            let container = IosContainer.companion.shared
            let id = try? await container.createPlaylist(name: n)
            if let id, let track { try? await container.addTrackToPlaylist(playlistId: id, track: track) }
        }
    }
}

/// Global XSPF importer (#254 / #198). Hosted once at the RootView root so BOTH
/// the FAB's "Import Playlist" and the Playlists-screen import button route
/// through one set of file-picker + URL-prompt modifiers (mirrors PlaylistCreator).
@MainActor
@Observable
final class PlaylistImporter {
    static let shared = PlaylistImporter()
    private init() {}
    var showOptions = false
    var showFileImporter = false
    var showUrlPrompt = false
    var url = ""
    var importing = false
    var message: String?

    /// Open the "file or URL?" chooser (called from the FAB + Playlists button).
    func start() { url = ""; showOptions = true }

    /// Read a picked `.xspf` file (security-scoped) off-main, import as local.
    func importLocalFile(_ fileUrl: URL) {
        importing = true
        Task {
            defer { importing = false }
            let scoped = fileUrl.startAccessingSecurityScopedResource()
            defer { if scoped { fileUrl.stopAccessingSecurityScopedResource() } }
            do {
                let content = try String(contentsOf: fileUrl, encoding: .utf8)
                let r = try await IosContainer.companion.shared.importLocalXspf(content: content)
                message = "Imported “\(r.playlistName)” — \(r.trackCount) track\(r.trackCount == 1 ? "" : "s")."
            } catch {
                message = "Couldn't import that file: \(error.localizedDescription)"
            }
        }
    }

    /// The import question for the link waiting on it (#689): keep it updated
    /// or a snapshot, or a plain confirmation for a `parachord://import` link
    /// already imported. Shared words and rule (`playlistImportQuestion`).
    var question: IosImportQuestion?
    private var questionUrl = ""

    /// Import a playlist from the pasted URL (#18) through the shared importer:
    /// service playlists via the resolvers (Spotify, Apple Music, any plugin that
    /// claims the link), anything else as a hosted XSPF. A new link is asked
    /// first whether to keep it updated; `confirmsExternalLink` for a
    /// `parachord://import` link, which is always confirmed.
    func importFromUrl(confirmsExternalLink: Bool = false) {
        let u = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !u.isEmpty else { return }
        importing = true
        Task {
            let q = try? await IosContainer.companion.shared.playlistImportQuestion(url: u, confirmsExternalLink: confirmsExternalLink)
            if let q {
                importing = false
                questionUrl = u
                question = q
            } else {
                await run(u, keepUpdated: -1)
            }
        }
    }

    /// The question's answer: 1 keep it updated, 0 a snapshot, -1 a plain confirmation.
    func answer(keepUpdated: Int32) {
        let u = questionUrl
        question = nil
        importing = true
        Task { await run(u, keepUpdated: keepUpdated) }
    }

    /// The question's Cancel: nothing is imported.
    func cancelQuestion() { question = nil }

    private func run(_ u: String, keepUpdated: Int32) async {
        defer { importing = false }
        do {
            let r = try await IosContainer.companion.shared.importPlaylistLink(url: u, keepUpdated: keepUpdated)
            if let failure = r.failure {
                message = failure
            } else {
                message = "Imported “\(r.playlistName)” — \(r.trackCount) track\(r.trackCount == 1 ? "" : "s")."
            }
        } catch {
            message = PlaylistUpdateCopy.shared.IMPORT_FAILED
        }
    }
}

/// Global "add friend" prompt (#198, FAB "Add Friend"). Hosted at the RootView
/// root so the FAB can present it (a sheet's button can't host its own alert).
@MainActor
@Observable
final class FriendAdder {
    static let shared = FriendAdder()
    private init() {}
    var showing = false
    var input = ""
    var message: String?

    func start() { input = ""; showing = true }

    func add() {
        let v = input.trimmingCharacters(in: .whitespaces)
        guard !v.isEmpty else { return }
        Task {
            // addFriend returns nil on success, else a user-facing error string.
            let err: String? = (try? await IosContainer.companion.shared.addFriend(input: v)) ?? nil
            message = err ?? "Now following \(v)."
        }
    }
}

/// Global outbound-share coordinator (#222). Hosted once at the RootView root so
/// any track/album/artist menu can build an Achordion / smart-link share URL via
/// the shared ShareLinkResolver and present the system share sheet — replacing the
/// old plain-text ShareLink. Mirrors PlaylistImporter's global pattern.
@MainActor
@Observable
final class ShareCoordinator {
    static let shared = ShareCoordinator()
    private init() {}
    var shareItem: PCShareItem?
    var sharing = false

    func shareTrack(_ track: Track) {
        let sources = IosTrackResolverCache.shared.cached(artist: track.artist, title: track.title, album: track.album) ?? []
        run { try await IosContainer.companion.shared.shareTrack(track: track, sources: sources) }
    }
    func shareAlbum(title: String, artist: String, releaseGroupMbid: String?) {
        run { try await IosContainer.companion.shared.shareAlbum(title: title, artist: artist, releaseGroupMbid: releaseGroupMbid) }
    }
    func shareArtist(name: String, artistMbid: String?) {
        run { try await IosContainer.companion.shared.shareArtist(name: name, artistMbid: artistMbid) }
    }

    private func run(_ block: @escaping () async throws -> IosShareResult?) {
        guard !sharing else { return }
        sharing = true
        Task {
            let r = try? await block()
            sharing = false
            if let r, let url = URL(string: r.url) { shareItem = PCShareItem(url: url) }
        }
    }
}

/// PlaylistTrack → playable Track (19-param init in a helper to spare Swift's
/// inline type-checker). Shared by the playlist detail + the "Play Playlist" menu.
func pcTrack(from t: PlaylistTrack) -> Track {
    Track(
        id: "\(t.trackTitle)|\(t.trackArtist)", title: t.trackTitle, artist: t.trackArtist,
        album: t.trackAlbum, albumId: nil, duration: t.trackDuration, artworkUrl: t.trackArtworkUrl,
        sourceType: nil, sourceUrl: t.trackSourceUrl, addedAt: 0,
        resolver: t.trackResolver, spotifyUri: t.trackSpotifyUri, soundcloudId: t.trackSoundcloudId,
        spotifyId: t.trackSpotifyId, appleMusicId: t.trackAppleMusicId, isrc: nil,
        recordingMbid: t.trackRecordingMbid, artistMbid: nil, releaseMbid: nil, crossResolverEnrichedAt: nil, inCollection: true, albumArtist: nil, fileAlbumArtist: nil, discNumber: nil, trackNumber: nil, year: nil
    )
}

@MainActor
@Observable
final class PlaylistsListModel {
    private let container = IosContainer.companion.shared
    private var raw: [Playlist] = []
    var sort: PlaylistSort = PlaylistSort.companion.DEFAULT
    var playlists: [Playlist] { sorted(raw) }
    var offlinePlaylistIds: Set<String> = []
    private var sub: Cancellable?
    private var offlineSub: Cancellable?

    func start() {
        guard sub == nil else { return }
        sub = container.watchSavedPlaylists { [weak self] list in
            self?.raw = list
        }
        offlinePlaylistIds = Set(container.offlineManager.offlinePlaylistIds())
        offlineSub = container.offlineManager.watch { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                self.offlinePlaylistIds = Set(self.container.offlineManager.offlinePlaylistIds())
            }
        }
        Task {
            if let s = try? await container.getPlaylistsSort() {
                sort = PlaylistSort.companion.fromName(name: s)
            }
        }
    }

    func setAvailableOffline(_ playlistId: String, _ enabled: Bool) {
        Task { try? await container.offlineManager.setPlaylistOffline(playlistId: playlistId, enabled: enabled) }
    }

    func setSort(_ s: PlaylistSort) {
        sort = s
        Task { try? await container.setPlaylistsSort(sort: s.name) }
    }

    /// The shared playlists sort (#591), Android's too.
    private func sorted(_ list: [Playlist]) -> [Playlist] {
        PlaylistSorting.shared.playlists(list: list, sort: sort, query: "")
    }
}

/// Wrapper so a share URL can drive a `.sheet(item:)`.
struct PCShareItem: Identifiable {
    let id = UUID()
    let url: URL
}

/// Minimal system share sheet (iOS has no other UIActivityViewController use yet).
struct PCActivityView: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}

struct PlaylistsScreen: View {
    @State private var model = PlaylistsListModel()
    @State private var path: [String] = []
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    private let container = IosContainer.companion.shared
    @State private var renameTarget: Playlist?
    @State private var renameText = ""
    @State private var deleteTarget: Playlist?
    @State private var syncTarget: Playlist?
    @State private var shareFlow = PlaylistShareFlow()
    // XSPF import (#254/#198) — hosted globally so the FAB shares the same flow.
    @State private var importer = PlaylistImporter.shared
    let onMenu: () -> Void
    init(onMenu: @escaping () -> Void = {}) { self.onMenu = onMenu }

    var body: some View {
        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                PCPageHero(page: .playlists,
                           line: PageHero.shared.line(page: .playlists, count: model.playlists.isEmpty ? nil : KotlinInt(int: Int32(model.playlists.count)), tracks: false),
                           leading: .menu, onLeading: onMenu,
                           trailingIcon: importer.importing ? "arrow.triangle.2.circlepath" : "square.and.arrow.down",
                           trailingLabel: "Import",
                           onTrailing: { if !importer.importing { importer.start() } })
                if !model.playlists.isEmpty {
                    HStack {
                        Menu {
                            ForEach(PlaylistSort.entries, id: \.self) { s in
                                Button { model.setSort(s) } label: {
                                    if model.sort == s { Label(s.label, systemImage: "checkmark") } else { Text(s.label) }
                                }
                            }
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "arrow.up.arrow.down").font(.system(size: 11))
                                Text(model.sort.label).font(.system(size: 13, weight: .medium))
                                Image(systemName: "chevron.down").font(.system(size: 9))
                            }
                            .foregroundStyle(PC.fg2)
                        }
                        Spacer()
                    }
                    .padding(.horizontal, 20).padding(.vertical, 8)
                }
                if model.playlists.isEmpty {
                    Spacer()
                    VStack(spacing: 8) {
                        Image(systemName: "music.note.list").font(.system(size: 34)).foregroundStyle(PC.fg3)
                        Text("No saved playlists yet").font(.system(size: 14)).foregroundStyle(PC.fg2)
                        Text("Save a Weekly Jam or Exploration to see it here.")
                            .font(.system(size: 12)).foregroundStyle(PC.fg3).multilineTextAlignment(.center)
                    }.padding(.horizontal, 40)
                    Spacer()
                } else {
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(model.playlists, id: \.id) { p in
                                Button { path.append(p.id) } label: { row(p) }.buttonStyle(.plain)
                                    .contextMenu {
                                        Button { playPlaylist(p) } label: { Label("Play Playlist", systemImage: "play.fill") }
                                        let isOffline = model.offlinePlaylistIds.contains(p.id)
                                        Button { model.setAvailableOffline(p.id, !isOffline) } label: {
                                            Label(isOffline ? OfflineCopy.shared.REMOVE_OFFLINE : OfflineCopy.shared.MAKE_AVAILABLE_OFFLINE,
                                                  systemImage: "arrow.down.circle")
                                        }
                                        Button { shareFlow.share(localId: p.id, name: p.name) } label: { Label("Share…", systemImage: "square.and.arrow.up") }
                                        Button { syncTarget = p } label: { Label("Sync…", systemImage: "arrow.triangle.2.circlepath") }
                                        Button { renameTarget = p; renameText = p.name } label: { Label("Rename", systemImage: "pencil") }
                                        Button(role: .destructive) { deleteTarget = p } label: { Label("Delete Playlist", systemImage: "trash") }
                                    }
                            }
                        }.padding(.bottom, 130)
                    }
                }
            }
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: String.self) { id in SavedPlaylistDetailView(playlistId: id) }
            .task { model.start() }
            .alert("Rename Playlist", isPresented: Binding(get: { renameTarget != nil }, set: { if !$0 { renameTarget = nil } })) {
                TextField("Name", text: $renameText)
                Button("Cancel", role: .cancel) { renameTarget = nil }
                Button("Save") {
                    let n = renameText.trimmingCharacters(in: .whitespaces)
                    if let p = renameTarget, !n.isEmpty { Task { try? await container.renamePlaylist(id: p.id, name: n) } }
                    renameTarget = nil
                }
            }
            .sheet(isPresented: Binding(get: { deleteTarget != nil }, set: { if !$0 { deleteTarget = nil } })) {
                if let p = deleteTarget {
                    DeletePlaylistSheet(playlist: p) { deleteTarget = nil }
                        .presentationDetents([.medium])
                }
            }
            .sheet(isPresented: Binding(get: { syncTarget != nil }, set: { if !$0 { syncTarget = nil } })) {
                if let p = syncTarget {
                    PlaylistSyncChannelsSheet(playlist: p) {
                        syncTarget = nil
                    }
                    .presentationDetents([.medium])
                }
            }
            .playlistShareFlow(shareFlow)
        }
    }

    private func playPlaylist(_ p: Playlist) {
        Task {
            let tracks = (try? await container.getPlaylistTracksOnce(id: p.id)) ?? []
            let entities = tracks.map { pcTrack(from: $0) }
            guard !entities.isEmpty else { return }
            coordinator.setQueue(entities, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: PlaybackContext(type: "playlist", name: p.name, id: p.id))
        }
    }

    private func row(_ p: Playlist) -> some View {
        HStack(spacing: 12) {
            pcCover(p.artworkUrl, seed: p.name, size: 52, radius: 8,
                    fallback: IosContainer.companion.shared.playlistMosaicFallbackUrl(playlistId: p.id))
            VStack(alignment: .leading, spacing: 2) {
                Text(p.name).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1).lineLimit(1)
                Text(subtitle(p)).font(.system(size: 13)).foregroundStyle(PC.fg2).lineLimit(1)
                if PlaylistUpdateModeKt.isHostedXspf(playlist: p) { hostedChip }
            }
            Spacer(minLength: 8)
            if model.offlinePlaylistIds.contains(p.id) {
                PCIcon(icon: .download, size: 14, tint: PC.accent)
            }
            Image(systemName: "chevron.right").font(.system(size: 12)).foregroundStyle(PC.fg3)
        }
        .padding(.horizontal, 20).padding(.vertical, 8).contentShape(Rectangle())
    }

    // The hosted-XSPF chip. Desktop's Playlists page shows no service badges;
    // where a playlist syncs is on its own page.
    private var hostedChip: some View {
        Text("🌐 Hosted").font(.system(size: 10, weight: .medium))
            .foregroundStyle(Color(uiColor: UIColor(hex: 0x3B82F6)))
            .padding(.horizontal, 6).padding(.vertical, 1)
            .background(RoundedRectangle(cornerRadius: 4).fill(Color(uiColor: UIColor(hex: 0xEFF6FF))))
            .padding(.top, 1)
    }

    private func subtitle(_ p: Playlist) -> String {
        let n = Int(p.trackCount)
        let t = "\(n) \(n == 1 ? "track" : "tracks")"
        if let owner = p.ownerName, !owner.isEmpty { return "\(t) · \(owner)" }
        return t
    }
}

/// Delete a playlist with a per-mirror choice: each remote it's linked to gets a
/// toggle (default on) for "also delete from there". Unchecked services keep
/// their copy. Apple Music can't be deleted via its API (handled server-side as
/// Unsupported — local removal still happens).
struct DeletePlaylistSheet: View {
    let playlist: Playlist
    let onClose: () -> Void
    /// After the delete ran (not on Cancel): the playlist screen closes itself.
    var onDeleted: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    private let container = IosContainer.companion.shared
    @State private var providers: [String] = []
    @State private var selected: Set<String> = []
    @State private var working = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Text("This removes “\(playlist.name)” from Parachord.")
                        .font(.system(size: 14)).foregroundStyle(PC.fg2)
                        .padding(.horizontal, 20).padding(.top, 14).padding(.bottom, 4)

                    if !providers.isEmpty {
                        sectionLabel("Also delete from")
                        ForEach(providers, id: \.self) { pid in mirrorToggle(pid) }
                        Text("Unchecked services keep their copy (it may re-import on the next sync). Apple Music can’t be deleted via its API — remove it in the Apple Music app.")
                            .font(.system(size: 11)).foregroundStyle(PC.fg3)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 20).padding(.top, 8)
                    }

                    Button(role: .destructive) { confirm() } label: {
                        Text(working ? "Deleting…" : "Delete Playlist")
                            .font(.system(size: 15, weight: .semibold)).foregroundStyle(.white)
                            .frame(maxWidth: .infinity).padding(.vertical, 12)
                            .background(Capsule().fill(Color(uiColor: UIColor(hex: 0xEF4444))))
                    }
                    .disabled(working)
                    .padding(.horizontal, 20).padding(.top, 20).padding(.bottom, 24)
                }
            }
            .background(PC.bgPrimary.ignoresSafeArea())
            .navigationTitle("Delete Playlist").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss(); onClose() }.foregroundStyle(PC.accent)
                }
            }
        }
        .task {
            providers = (try? await container.getPlaylistMirrorProviders(id: playlist.id)) as? [String] ?? []
            selected = Set(providers)
        }
    }

    private func mirrorToggle(_ pid: String) -> some View {
        Toggle(isOn: Binding(get: { selected.contains(pid) }, set: { on in
            if on { selected.insert(pid) } else { selected.remove(pid) }
        })) {
            Text(providerName(pid)).font(.system(size: 15)).foregroundStyle(PC.fg1)
        }
        .tint(PC.accent).padding(.horizontal, 20).padding(.vertical, 6)
    }

    private func confirm() {
        working = true
        Task {
            let unsupported = (try? await container.deletePlaylistFromMirrors(id: playlist.id, fromProviders: Array(selected))) ?? []
            dismiss(); onClose(); onDeleted?()
            // Apple Music can't delete a playlist through its API: say it's
            // still there, as Android's toast does (Phase 6.5, Decision D8).
            if !unsupported.isEmpty {
                AppPlayback.shared.coordinator.notice = QueuePlaybackCoordinator.Notice(
                    message: UiMessages.shared.playlistDeletionUnsupported(providerNames: unsupported),
                    showInCar: false, seconds: 6)
            }
        }
    }

    private func providerName(_ id: String) -> String {
        switch id {
        case "spotify": return "Spotify"
        case "applemusic": return "Apple Music"
        case "listenbrainz": return "ListenBrainz"
        default: return id.capitalized
        }
    }

    private func sectionLabel(_ t: String) -> some View {
        Text(t.uppercased()).font(.system(size: 11, weight: .bold)).tracking(1.4).foregroundStyle(PC.fg3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 20).padding(.top, 16).padding(.bottom, 4)
    }
}

/// Per-playlist Sync menu: toggle which services this playlist syncs with. The
/// per-playlist channel override is authoritative — disabling detaches (no dup),
/// enabling mirrors it to that service on the next sync.
struct PlaylistSyncChannelsSheet: View {
    let playlist: Playlist
    let onClose: () -> Void
    @Environment(\.dismiss) private var dismiss
    private let container = IosContainer.companion.shared
    @State private var channels: [IosSyncChannel] = []
    @State private var pendingOff: IosSyncChannel?   // channel awaiting keep/delete choice
    @State private var note: String?                 // e.g. AM-can't-delete message
    @State private var mirrorOnly = false            // one-way mirror — effective (checked)
    @State private var mirrorOnlyForced = false      // locked ON (followed / hosted playlist)

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Text("Choose which services “\(playlist.name)” syncs with.")
                        .font(.system(size: 13)).foregroundStyle(PC.fg2)
                        .padding(.horizontal, 20).padding(.top, 14).padding(.bottom, 8)
                    ForEach(channels, id: \.providerId) { ch in channelRow(ch) }
                    Text("Turning a service off keeps the playlist in Parachord but stops syncing it there. Turning one on mirrors it to that service on the next sync.")
                        .font(.system(size: 11)).foregroundStyle(PC.fg3)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 20).padding(.top, 10)
                    mirrorOnlyRow
                    Spacer(minLength: 24)
                }
            }
            .background(PC.bgPrimary.ignoresSafeArea())
            .navigationTitle("Sync").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss(); onClose() }.foregroundStyle(PC.accent)
                }
            }
        }
        .task { await reload() }
        // Toggle a channel OFF → keep on the service, or delete it there too?
        .confirmationDialog(
            "Stop syncing to \(pendingOff?.displayName ?? "")?",
            isPresented: Binding(get: { pendingOff != nil }, set: { if !$0 { pendingOff = nil } }),
            titleVisibility: .visible
        ) {
            if let ch = pendingOff {
                Button("Just stop syncing") { Task { await applyOff(ch.providerId, deleteRemote: false); pendingOff = nil } }
                Button("Delete from \(ch.displayName) too", role: .destructive) {
                    Task { await applyOff(ch.providerId, deleteRemote: true); pendingOff = nil }
                }
            }
            Button("Cancel", role: .cancel) { pendingOff = nil }
        } message: {
            Text("Keep “\(playlist.name)” on \(pendingOff?.displayName ?? "") and just stop syncing it, or delete it from \(pendingOff?.displayName ?? "") too?")
        }
        .alert("Heads up", isPresented: Binding(get: { note != nil }, set: { if !$0 { note = nil } })) {
            Button("OK") { note = nil }
        } message: { Text(note ?? "") }
    }

    private func channelRow(_ ch: IosSyncChannel) -> some View {
        // Toggleable when connected AND (can mirror here OR already on — so you
        // can always turn an enabled channel off).
        let interactive = ch.connected && (ch.available || ch.enabled)
        return HStack(spacing: 12) {
            Circle().fill(channelColor(ch.providerId)).frame(width: 8, height: 8)
            VStack(alignment: .leading, spacing: 1) {
                Text(ch.displayName).font(.system(size: 15)).foregroundStyle(interactive ? PC.fg1 : PC.fg3)
                if !ch.connected {
                    Text("Connect in Settings to sync here").font(.system(size: 11)).foregroundStyle(PC.fg3)
                } else if !ch.available && !ch.enabled {
                    Text("Can’t mirror this playlist here").font(.system(size: 11)).foregroundStyle(PC.fg3)
                }
            }
            Spacer()
            Toggle("", isOn: Binding(get: { ch.enabled }, set: { on in
                if on { Task { await set(ch.providerId, true) } }   // enable: apply directly
                else { pendingOff = ch }                            // disable: ask keep/delete
            }))
                .labelsHidden().tint(PC.accent).disabled(!interactive)
        }
        .padding(.horizontal, 20).padding(.vertical, 10)
    }

    // One-way MIRROR toggle — for dynamic / algorithmic playlists that rebuild
    // themselves (a followed Daily Brew, or a SmarterPlaylists-managed one Spotify
    // reports as yours). When on, the source replaces the other services each sync
    // (exact rotation) instead of two-way merging. Parity with Android's MirrorOnlyRow.
    private var mirrorOnlyRow: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 1) {
                Text("Mirror only (one-way)").font(.system(size: 15)).foregroundStyle(PC.fg1)
                // Forced playlists (followed / hosted) are inherently one-way and the
                // toggle is locked on — explain why.
                Text(mirrorOnlyForced
                    ? "This playlist is followed or hosted, so it always mirrors one-way from its source — you can’t make it two-way."
                    : "For dynamic playlists that rebuild themselves — a followed Daily Brew, or one an app manages for you. The source replaces the other services each sync, with no two-way merge.")
                    .font(.system(size: 11)).foregroundStyle(PC.fg3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer()
            Toggle("", isOn: Binding(get: { mirrorOnly }, set: { on in
                mirrorOnly = on
                Task { await setMirror(on) }
            }))
                .labelsHidden().tint(PC.accent).disabled(mirrorOnlyForced)
        }
        .padding(.horizontal, 20).padding(.vertical, 10)
    }

    private func set(_ pid: String, _ on: Bool) async {
        try? await container.setPlaylistChannel(localId: playlist.id, providerId: pid, enabled: on)
        await reload()
    }

    private func setMirror(_ on: Bool) async {
        try? await container.setPlaylistMirrorOnly(localId: playlist.id, mirrorOnly: on)
    }

    private func applyOff(_ pid: String, deleteRemote: Bool) async {
        let unsupported = (try? await container.disablePlaylistChannel(
            localId: playlist.id, providerId: pid, deleteRemote: deleteRemote)) ?? nil
        if let u = unsupported {
            note = "\(u) doesn’t allow deletion via its API — remove “\(playlist.name)” manually in the \(u) app."
        }
        await reload()
    }

    private func reload() async {
        channels = (try? await container.getPlaylistSyncChannels(localId: playlist.id)) as? [IosSyncChannel] ?? []
        let st = try? await container.getPlaylistMirrorOnlyState(localId: playlist.id)
        mirrorOnly = st?.effective ?? false
        mirrorOnlyForced = st?.forced ?? false
    }

    private func channelColor(_ id: String) -> Color {
        switch id {
        case "spotify": return Color(uiColor: UIColor(hex: 0x1DB954))
        case "applemusic": return Color(uiColor: UIColor(hex: 0xFA243C))
        case "listenbrainz": return Color(uiColor: UIColor(hex: 0xEB743B))
        default: return PC.fg3
        }
    }
}

@MainActor
@Observable
final class SavedPlaylistModel {
    private let container = IosContainer.companion.shared
    let playlistId: String
    var playlist: Playlist?
    var tracks: [PlaylistTrack] = []
    var entities: [Track] = []
    private var pSub: Cancellable?
    private var tSub: Cancellable?
    private var offlineSub: Cancellable?
    var offlineProgress: OfflinePlaylistProgress?

    /// The services it pushes to (not the one it's pulled from), and its "Source: X" line.
    var mirrors: [IosPlaylistMirrorLink] = []
    /// Where it syncs (#898, shared `PlaylistSyncLine`); nil with no source and no mirror.
    var syncLine: IosSyncLine?
    var sourceLine: String?
    /// Later copies of a song the playlist holds, when the duplicates banner
    /// shows (shared `PlaylistDuplicates`); 0 hides it.
    var duplicateCount = 0
    /// What the last Remove duplicates did ("Removed 3 duplicate tracks").
    var duplicatesNote: String?
    /// A link import's line and buttons (#689, shared `playlistLinkPage`); nil otherwise.
    var linkPage: IosPlaylistLinkPage?
    /// A link button's work is running; the buttons wait for it.
    var linkBusy = false

    init(playlistId: String) { self.playlistId = playlistId }
    var name: String { playlist?.name ?? "Playlist" }

    func start() {
        if pSub == nil {
            pSub = container.watchPlaylist(id: playlistId) { [weak self] p in
                self?.playlist = p
                self?.recountDuplicates()
                self?.loadLinkPage()
                self?.loadSyncLine()
            }
        }
        if tSub == nil {
            tSub = container.watchPlaylistTracks(id: playlistId) { [weak self] ts in
                self?.tracks = ts
                self?.entities = ts.map { Self.makeTrack($0) }
                self?.recountDuplicates()
            }
        }
        if offlineSub == nil {
            offlineSub = container.offlineManager.watchPlaylist(playlistId: playlistId) { [weak self] p in
                self?.offlineProgress = p
            }
        }
        loadMirrors()
    }

    func setAvailableOffline(_ enabled: Bool) {
        Task { try? await container.offlineManager.setPlaylistOffline(playlistId: playlistId, enabled: enabled) }
    }

    func retryOfflineDownloads() {
        Task { try? await container.offlineManager.retryPlaylist(playlistId: playlistId) }
    }

    /// Refresh the source/mirror chips — called on start and after the Sync
    /// channels sheet edits which providers this playlist mirrors to.
    func loadMirrors() {
        Task {
            let origin = try? await container.getPlaylistOrigin(id: playlistId)
            mirrors = origin?.pushMirrors ?? []
            sourceLine = origin?.sourceLine
        }
    }

    func loadSyncLine() {
        Task { syncLine = try? await container.playlistSyncLine(localId: playlistId) }
    }

    private func say(_ message: String) {
        AppPlayback.shared.coordinator.notice = QueuePlaybackCoordinator.Notice(message: message, showInCar: false, seconds: 4)
    }

    /// The sync line's Keep local only / Resume syncing.
    func setLocalOnly(_ on: Bool) {
        Task {
            if let message = try? await container.setPlaylistLocalOnly(localId: playlistId, localOnly: on) { say(message) }
            loadSyncLine()
        }
    }

    /// The sync line's "Sync to X": the next sync makes the copy.
    func startSync(_ providerId: String) {
        Task {
            if let message = try? await container.startPlaylistSync(localId: playlistId, providerId: providerId) { say(message) }
            loadSyncLine()
        }
    }

    /// Stop syncing to a mirror (asked first by the page). Returns the service
    /// that can't delete it, for the heads-up, when deleting was asked for.
    func stopSync(_ providerId: String, deleteRemote: Bool) async -> String? {
        let unsupported = (try? await container.disablePlaylistChannel(
            localId: playlistId, providerId: providerId, deleteRemote: deleteRemote)) ?? nil
        loadMirrors()
        loadSyncLine()
        return unsupported
    }

    func rename(_ newName: String) {
        let n = newName.trimmingCharacters(in: .whitespaces)
        guard !n.isEmpty else { return }
        Task { try? await container.renamePlaylist(id: playlistId, name: n) }
    }
    private func loadLinkPage() {
        Task { linkPage = try? await container.playlistLinkPage(playlistId: playlistId) }
    }

    /// An Auto-update menu item (its switch, or Refresh now); says how it went as a notice.
    func performLinkAction(_ item: IosAutoUpdateItem) {
        guard !linkBusy else { return }
        linkBusy = true
        Task {
            defer { linkBusy = false }
            if let message = try? await container.performPlaylistLinkAction(playlistId: playlistId, actionId: item.actionId) {
                AppPlayback.shared.coordinator.notice = QueuePlaybackCoordinator.Notice(message: message, showInCar: false, seconds: 4)
            }
            loadLinkPage()
        }
    }

    private func recountDuplicates() {
        duplicateCount = Int(container.playlistDuplicateCount(playlist: playlist, tracks: tracks))
    }

    func removeDuplicates() {
        Task {
            guard let removed = try? await container.removePlaylistDuplicates(id: playlistId) else { return }
            let n = Int32(truncating: removed)
            if n > 0 { duplicatesNote = PlaylistDuplicateCopy.shared.done(count: n) }
        }
    }

    func removeAt(_ i: Int) { Task { try? await container.removePlaylistTrackAt(id: playlistId, index: Int32(i)) } }
    func move(from: Int, to: Int) { Task { try? await container.movePlaylistTrack(id: playlistId, from: Int32(from), to: Int32(to)) } }

    private static func makeTrack(_ t: PlaylistTrack) -> Track { pcTrack(from: t) }
}

struct SavedPlaylistDetailView: View {
    @State private var model: SavedPlaylistModel
    @State private var editing = false
    @State private var showRename = false
    @State private var renameText = ""
    @State private var showDelete = false
    @State private var navArtist: String?
    @State private var navAlbum: PCAlbumRef?
    // Overflow (⋯) menu + its actions — Share via Achordion, Sync channels (#274).
    @State private var showMenu = false
    @State private var showSync = false
    /// The sync line's Stop syncing to X…, waiting for keep or delete.
    @State private var pendingStop: IosSyncLineParty?
    @State private var stopNote: String?
    @Environment(\.pcOpenPluginSettings) private var openPluginSettings
    @Environment(\.openURL) private var openURL
    @State private var shareFlow = PlaylistShareFlow()
    @State private var showRemoveDuplicates = false
    @Environment(QueuePlaybackCoordinator.self) private var coordinator
    @Environment(\.dismiss) private var dismiss
    private let container = IosContainer.companion.shared
    private var resolverCache = IosTrackResolverCache.shared

    init(playlistId: String) { _model = State(initialValue: SavedPlaylistModel(playlistId: playlistId)) }

    private var ctx: PlaybackContext { PlaybackContext(type: "playlist", name: model.name, id: model.playlistId) }

    var body: some View {
        VStack(spacing: 0) {
            // ⋯ overflow in view mode; ✓ to finish in edit mode. Mirrors the
            // playlist-row context menu (Share via Achordion, Sync, Rename,
            // Delete) so the detail page has parity with the list (#274).
            PCTopBar(title: model.name, leading: .back, onLeading: { dismiss() },
                     trailingIcon: editing ? "checkmark" : "ellipsis",
                     onTrailing: { if editing { editing = false } else { showMenu = true } })
            if !editing && model.duplicateCount > 0 { duplicatesBanner }
            if editing { editList } else { viewList }
        }
        .animation(.default, value: model.duplicateCount > 0)
        .toolbar(.hidden, for: .navigationBar)
        .alert(PlaylistDuplicateCopy.shared.confirmTitle(count: Int32(model.duplicateCount)),
               isPresented: $showRemoveDuplicates) {
            Button(PlaylistDuplicateCopy.shared.CANCEL, role: .cancel) {}
            Button(PlaylistDuplicateCopy.shared.REMOVE, role: .destructive) { model.removeDuplicates() }
        } message: {
            Text(PlaylistDuplicateCopy.shared.confirmBody(playlistName: model.name))
        }
        .alert(model.duplicatesNote ?? "",
               isPresented: Binding(get: { model.duplicatesNote != nil }, set: { if !$0 { model.duplicatesNote = nil } })) {
            Button("OK", role: .cancel) {}
        }
        .navigationDestination(item: $navArtist) { ArtistScreen(artistName: $0) }
        .navigationDestination(item: $navAlbum) { AlbumScreen(title: $0.title, artist: $0.artist) }
        .task { model.start() }
        .confirmationDialog(model.name, isPresented: $showMenu, titleVisibility: .visible) {
            let isOffline = model.offlineProgress?.enabled == true
            Button(isOffline ? OfflineCopy.shared.REMOVE_OFFLINE : OfflineCopy.shared.MAKE_AVAILABLE_OFFLINE) {
                model.setAvailableOffline(!isOffline)
            }
            Button("Share…") { shareFlow.share(localId: model.playlistId, name: model.name) }
            Button("Sync…") { showSync = true }
            Button("Edit Playlist") { editing = true }
            Button("Rename") { renameText = model.name; showRename = true }
            Button("Delete Playlist", role: .destructive) { showDelete = true }
        }
        .playlistShareFlow(shareFlow)
        .modifier(SyncLineStopDialogs(pending: $pendingStop, note: $stopNote, playlistName: model.name, onStop: stop))
        .sheet(isPresented: $showSync) {
            if let p = model.playlist {
                PlaylistSyncChannelsSheet(playlist: p) {
                    showSync = false
                    model.loadMirrors()   // refresh chips after channel edits
                    model.loadSyncLine()
                }
                .presentationDetents([.medium])
            }
        }
        .alert("Rename Playlist", isPresented: $showRename) {
            TextField("Name", text: $renameText)
            Button("Cancel", role: .cancel) {}
            Button("Save") { model.rename(renameText) }
        }
        // The same sheet as the playlists list: the playlist is removed from
        // the services it syncs with too (each a toggle, default on), and
        // Apple Music's can't-delete is reported. This used to delete the
        // local row only, so its Spotify / ListenBrainz copies stayed and
        // could sync it back (Android's playlist screen deletes with sync).
        .sheet(isPresented: $showDelete) {
            if let p = model.playlist {
                DeletePlaylistSheet(playlist: p, onClose: { showDelete = false }, onDeleted: { dismiss() })
                    .presentationDetents([.medium])
            }
        }
    }

    /// Shows while the playlist holds later copies of a song (shared
    /// `PlaylistDuplicates`); Android draws the same banner.
    private var duplicatesBanner: some View {
        HStack(spacing: 8) {
            Text(PlaylistDuplicateCopy.shared.banner(count: Int32(model.duplicateCount)))
                .font(.system(size: 13, weight: .medium)).foregroundStyle(PC.fg1)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button(PlaylistDuplicateCopy.shared.REMOVE) { showRemoveDuplicates = true }
                .font(.system(size: 13, weight: .semibold)).foregroundStyle(PC.fillAccent)
                .buttonStyle(.plain)
        }
        .padding(.horizontal, 16).padding(.vertical, 10)
        .background(PC.fillAccent.opacity(0.10))
        .transition(.move(edge: .top).combined(with: .opacity))
    }

    private var header: some View {
        VStack(spacing: 12) {
            pcCover(model.playlist?.artworkUrl, seed: model.name, size: 160, radius: 10,
                    fallback: model.playlist.flatMap { IosContainer.companion.shared.playlistMosaicFallbackUrl(playlistId: $0.id) })
                .shadow(color: .black.opacity(0.12), radius: 10, y: 5)
            Text(model.name).font(.system(size: 18, weight: .semibold)).foregroundStyle(PC.fg1)
                .multilineTextAlignment(.center)
            Text("\(model.tracks.count) \(model.tracks.count == 1 ? "track" : "tracks")")
                .font(.system(size: 13)).foregroundStyle(PC.fg2)
            if let line = model.sourceLine {
                Text(line).font(.system(size: 13)).foregroundStyle(PC.fg2)
            }
            // A link import: how it updates, and desktop's Auto-update menu
            // (#898, Android's playlist page too): its switch, and Refresh now while on.
            if let link = model.linkPage {
                Text(link.line).font(.system(size: 13)).foregroundStyle(PC.fg2)
                    .multilineTextAlignment(.center)
                Menu {
                    Section(link.menuHeading) {
                        ForEach(link.menu(busy: model.linkBusy), id: \.actionId) { item in
                            if item.isSwitch {
                                Toggle(item.label, isOn: Binding(
                                    get: { item.switchOn },
                                    set: { _ in model.performLinkAction(item) }
                                ))
                                .disabled(!item.enabled)
                            } else {
                                Button(item.label) { model.performLinkAction(item) }
                                    .disabled(!item.enabled)
                            }
                        }
                    }
                } label: {
                    // Secondary button (design system: outlined pill, primary text).
                    HStack(spacing: 4) {
                        Text(link.buttonLabel(busy: model.linkBusy))
                            .font(.system(size: 14, weight: .medium)).foregroundStyle(PC.fg1)
                        PCIcon(icon: .chevrondown, size: 14, tint: PC.fg2)
                    }
                    .padding(.horizontal, 18).frame(height: 40)
                    .overlay(Capsule().strokeBorder(PC.border))
                }
                .buttonStyle(.plain)
                .accessibilityHint(link.hint)
            }
            // Where it syncs (#898, desktop's sync line): the source, then its
            // mirrors, joined by arrows; a menu for each service and for the row.
            // It replaced the badges.
            if let line = model.syncLine {
                PlaylistSyncLineView(line: line) { item in handleSyncLine(item, line: line) }
                    .padding(.horizontal, 24)
            }
            HStack(spacing: 10) {
                Button { coordinator.setQueue(model.entities, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: ctx) } label: {
                    Label("Play All", systemImage: "play.fill").font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(.white).padding(.horizontal, 22).frame(height: 40)
                        .background(PC.fillAccent, in: Capsule())
                }.buttonStyle(.plain).disabled(model.entities.isEmpty)
                let isOffline = model.offlineProgress?.enabled == true
                let isSyncing = model.offlineProgress?.isSyncing == true
                Button { model.setAvailableOffline(!isOffline) } label: {
                    Group {
                        if isSyncing {
                            ProgressView().controlSize(.small).tint(PC.accent)
                        } else {
                            PCIcon(icon: .download, size: 18, tint: isOffline ? PC.accent : PC.fg2)
                        }
                    }
                    .frame(width: 40, height: 40)
                    .overlay(Circle().strokeBorder(isOffline ? PC.accent : PC.border))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(isOffline ? OfflineCopy.shared.REMOVE_OFFLINE : OfflineCopy.shared.MAKE_AVAILABLE_OFFLINE)
                if editing {
                    Button { renameText = model.name; showRename = true } label: {
                        Label("Rename", systemImage: "pencil").font(.system(size: 15, weight: .medium))
                            .foregroundStyle(PC.fg1).padding(.horizontal, 16).frame(height: 40)
                            .overlay(Capsule().strokeBorder(PC.border))
                    }.buttonStyle(.plain)
                    Button { showDelete = true } label: {
                        Image(systemName: "trash").font(.system(size: 15)).foregroundStyle(PC.error)
                            .frame(width: 40, height: 40).overlay(Circle().strokeBorder(PC.border))
                    }.buttonStyle(.plain)
                }
            }
            if let progress = model.offlineProgress, progress.enabled {
                HStack(spacing: 8) {
                    Text(OfflineCopy.shared.playlistStatusLine(progress: progress))
                        .font(.system(size: 12))
                        .foregroundStyle(progress.hasIssues ? PC.textWarning : PC.fg2)
                        .multilineTextAlignment(.center)
                    if progress.hasIssues && !progress.isSyncing {
                        Button(OfflineCopy.shared.RETRY_DOWNLOADS) { model.retryOfflineDownloads() }
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(PC.accent)
                            .buttonStyle(.plain)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity).padding(.horizontal, 20).padding(.top, 12).padding(.bottom, 16)
    }


    // View mode: tap-to-play rows with badges + context menus (app-wide style).
    private var viewList: some View {
        ScrollView {
            header
            if model.tracks.isEmpty {
                Text("No tracks in this playlist.").font(.system(size: 14)).foregroundStyle(PC.fg3).padding(40)
            } else {
                LazyVStack(spacing: 0) {
                    // ZIP so tracks + entities stay paired (non-atomic @Observable
                    // updates would otherwise let entities[i] go out of range and
                    // crash on render after a background auto-advance). #322.
                    ForEach(Array(zip(model.tracks, model.entities).enumerated()), id: \.offset) { i, pair in
                        let (t, entity) = pair
                        trackRow(t, index: i) { coordinator.setQueue(model.entities, startIndex: i, context: ctx) }
                        .onAppear { resolverCache.resolve(ResolveRequest(playlistTrack: t), order: i) }
                        .onDisappear { IosTrackResolverCache.shared.leave(artist: t.trackArtist, title: t.trackTitle) }
                        .pcTrackContextMenu(
                            entity, coordinator: coordinator,
                            onGoToArtist: { navArtist = t.trackArtist },
                            onGoToAlbum: t.trackAlbum.map { a in { navAlbum = PCAlbumRef(title: a, artist: t.trackArtist) } },
                            onRemoveFromPlaylist: { model.removeAt(i) })
                    }
                }
                .padding(.bottom, 130)
            }
        }
    }

    /// The shared track row (#760).
    private func trackRow(_ t: PlaylistTrack, index: Int, onTap: @escaping () -> Void) -> some View {
        PCTrackRow(title: t.trackTitle, artist: t.trackArtist, album: t.trackAlbum, known: t.knownIds,
                   artworkUrl: t.trackArtworkUrl,
                   subtitle: t.trackAlbum.map { "\(t.trackArtist) · \($0)" } ?? t.trackArtist,
                   number: index + 1,
                   isPlaying: coordinator.currentTrack?.id == model.entities[safe: index]?.id,
                   durationMs: t.trackDuration?.int64Value,
                   onPlaySource: pcPlayFromSource(coordinator, title: t.trackTitle, artist: t.trackArtist, play: onTap),
                   onTap: onTap)
            .padding(.horizontal, 20).padding(.vertical, 8)
    }

    // Edit mode: a styled List so .onMove (drag-reorder) + .onDelete (remove)
    // work, with editMode forced active so the handles + delete controls are
    // always visible (#220 queue-panel pattern).
    private var editList: some View {
        List {
            ForEach(Array(model.tracks.enumerated()), id: \.offset) { _, t in
                HStack(spacing: 12) {
                    pcCover(t.trackArtworkUrl, seed: t.trackTitle + t.trackArtist, size: 40, radius: 6)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(t.trackTitle).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1).lineLimit(1)
                        Text(t.trackArtist).font(.system(size: 13)).foregroundStyle(PC.fg2).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .listRowBackground(PC.bgPrimary)
                .listRowInsets(EdgeInsets(top: 4, leading: 16, bottom: 4, trailing: 12))
            }
            .onMove { src, dst in
                guard let from = src.first else { return }
                model.move(from: from, to: dst > from ? dst - 1 : dst)
            }
            .onDelete { idx in idx.sorted(by: >).forEach { model.removeAt($0) } }
        }
        .listStyle(.plain)
        .environment(\.editMode, .constant(.active))
    }

    /// What a sync line menu item does (the shared `SyncLineAction`).
    private func handleSyncLine(_ item: IosSyncLineItem, line: IosSyncLine) {
        switch item.actionId {
        case "OPEN_PLUGIN":
            if let id = item.providerId { openPluginSettings(id) }
        case "STOP":
            if let id = item.providerId {
                pendingStop = (line.mirrors.first { $0.providerId == id })
            }
        case "START":
            if let id = item.providerId { model.startSync(id) }
        case "TOGGLE_LOCAL_ONLY":
            model.setLocalOnly(!line.paused)
        case "OPEN_PAGE":
            if let u = item.url, let url = URL(string: u) { openURL(url) }
        default:
            break
        }
    }

    private func stop(_ party: IosSyncLineParty, _ deleteRemote: Bool) {
        pendingStop = nil
        Task {
            if let u = await model.stopSync(party.providerId, deleteRemote: deleteRemote) {
                stopNote = "\(u) doesn’t allow deletion via its API — remove “\(model.name)” manually in the \(u) app."
            }
        }
    }
}

// MARK: - Sharing a playlist

/// Shares a playlist through its ListenBrainz link once ListenBrainz has been asked
/// about it (#527, desktop parachord#1265): the system share sheet, a note when
/// there's nothing to share, or the "Make this playlist public?" prompt. The rules
/// live in the shared `PlaylistShareCheck`.
@MainActor @Observable
final class PlaylistShareFlow {
    var item: PCShareItem?
    var note: String?
    var prompt: IosPlaylistShare?
    private let container = IosContainer.companion.shared

    func share(localId: String, name: String) {
        Task {
            guard let share = try? await container.preparePlaylistShare(localId: localId, name: name) else {
                note = "Couldn’t share “\(name)”."
                return
            }
            handle(share)
        }
    }

    func makePublic() {
        guard let mbid = prompt?.privateMbid else { return }
        prompt = nil
        Task {
            guard let share = try? await container.makePlaylistPublicAndShare(mbid: mbid) else {
                note = "Couldn’t make this playlist public."
                return
            }
            handle(share)
        }
    }

    private func handle(_ share: IosPlaylistShare) {
        if share.privateMbid != nil {
            prompt = share
        } else if let s = share.url, let url = URL(string: s) {
            item = PCShareItem(url: url)
        } else {
            note = share.message
        }
    }
}

extension View {
    /// Hosts what a `PlaylistShareFlow` shows. Cancel changes nothing and shares nothing.
    func playlistShareFlow(_ flow: PlaylistShareFlow) -> some View {
        self
            .sheet(item: Binding(get: { flow.item }, set: { flow.item = $0 })) { item in
                PCActivityView(items: [item.url])
            }
            .alert("Sharing", isPresented: Binding(get: { flow.note != nil }, set: { if !$0 { flow.note = nil } })) {
                Button("OK") { flow.note = nil }
            } message: { Text(flow.note ?? "") }
            .alert(
                flow.prompt?.promptTitle ?? "",
                isPresented: Binding(get: { flow.prompt != nil }, set: { if !$0 { flow.prompt = nil } })
            ) {
                Button(flow.prompt?.promptConfirm ?? "") { flow.makePublic() }
                Button("Cancel", role: .cancel) { flow.prompt = nil }
            } message: { Text(flow.prompt?.promptMessage ?? "") }
    }
}


/// The playlist page's sync line (#898, desktop's `PlaylistSyncLine`): where a
/// playlist comes from and where it goes, one row of service icons joined by
/// arrows (→ one-way, ⇄ between every pair under N-way sync), a line under it,
/// and a menu for each icon and for the row (the chevron). Everything it shows
/// comes from the shared `PlaylistSyncLine` through `IosSyncLine`; this only
/// draws it and hands each chosen item back.
struct PlaylistSyncLineView: View {
    let line: IosSyncLine
    let onSelect: (IosSyncLineItem) -> Void
    /// Desktop's tile: 20 pt icons.
    private let tile: CGFloat = 20

    var body: some View {
        // Centred under the page's title and source line: the bordered row hugs
        // its icons and chevron, and the summary is centred under it.
        VStack(alignment: .center, spacing: 4) {
            HStack(alignment: .top, spacing: 4) {
                PCSyncLineFlow(spacing: 4) {
                    if let source = line.source { party(source) } else { here }
                    if line.twoWay {
                        ForEach(line.mirrors, id: \.providerId) { m in arrow; party(m) }
                    } else {
                        arrow
                        if line.mirrors.isEmpty {
                            here
                        } else {
                            ForEach(line.mirrors, id: \.providerId) { m in party(m) }
                        }
                    }
                }
                .frame(minHeight: 24)
                menu(line.rowMenu()) {
                    PCIcon(icon: .chevrondown, size: 16, tint: PC.fg2)
                        .frame(width: 24, height: 24)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel(line.rowMenuLabel)
            }
            .padding(4)
            .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(PC.border))
            if !line.summary.isEmpty {
                Text(line.summary).font(.system(size: 12)).foregroundStyle(PC.fg2)
                    .multilineTextAlignment(.center)
            }
        }
    }

    private var dim: Double { line.paused ? 0.5 : 1 }

    private var arrow: some View {
        PCIcon(icon: line.twoWay ? .arrowleftright : .arrowright, size: 14, tint: PC.fg3)
            .frame(width: 14, height: tile)
            .accessibilityHidden(true)
    }

    private var here: some View {
        Image("AppLogo").resizable().scaledToFit()
            .frame(width: tile, height: tile)
            .clipShape(RoundedRectangle(cornerRadius: 4))
            .opacity(dim)
            .accessibilityLabel(line.hereLabel)
    }

    private func party(_ p: IosSyncLineParty) -> some View {
        menu(p.menu) {
            ResolverIconSquare(resolver: p.providerId, size: tile)
                .overlay(alignment: .topTrailing) {
                    if p.hasProblem {
                        Circle().fill(PC.warning)
                            .frame(width: 5, height: 5)
                            .padding(2)
                            .background(Circle().fill(PC.bgPrimary))
                            .offset(x: 3, y: -3)
                    }
                }
                .opacity(dim)
        }
        .accessibilityLabel("\(p.name): \(p.label)")
    }

    /// A menu with the shared heading and items (a disabled item only informs).
    private func menu<L: View>(_ m: IosSyncLineMenu, @ViewBuilder label: () -> L) -> some View {
        Menu {
            Section(m.heading) {
                ForEach(m.items, id: \.key) { item in
                    if item.separatorBefore { Divider() }
                    Button(item.label) { onSelect(item) }.disabled(!item.enabled)
                }
            }
        } label: { label() }
        .buttonStyle(.plain)
    }
}

/// Lays its children out left to right, wrapping onto a new line when they
/// don't fit (four or more services in a narrow column), each line centred
/// vertically on its tallest child.
struct PCSyncLineFlow: Layout {
    var spacing: CGFloat = 4

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = arrange(subviews, width: proposal.width ?? .infinity)
        let height = rows.reduce(0) { $0 + $1.height } + spacing * CGFloat(max(rows.count - 1, 0))
        let width = rows.map(\.width).max() ?? 0
        return CGSize(width: width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in arrange(subviews, width: bounds.width) {
            var x = bounds.minX
            for i in row.indices {
                let size = subviews[i].sizeThatFits(.unspecified)
                subviews[i].place(at: CGPoint(x: x, y: y + (row.height - size.height) / 2), proposal: .unspecified)
                x += size.width + spacing
            }
            y += row.height + spacing
        }
    }

    private struct Row { var indices: [Int] = []; var width: CGFloat = 0; var height: CGFloat = 0 }

    private func arrange(_ subviews: Subviews, width: CGFloat) -> [Row] {
        var rows: [Row] = [Row()]
        for i in subviews.indices {
            let size = subviews[i].sizeThatFits(.unspecified)
            let extra = rows[rows.count - 1].indices.isEmpty ? size.width : size.width + spacing
            if rows[rows.count - 1].width + extra > width, !rows[rows.count - 1].indices.isEmpty {
                rows.append(Row())
            }
            let gap = rows[rows.count - 1].indices.isEmpty ? 0 : spacing
            rows[rows.count - 1].indices.append(i)
            rows[rows.count - 1].width += gap + size.width
            rows[rows.count - 1].height = max(rows[rows.count - 1].height, size.height)
        }
        return rows
    }
}


/// The sync line's Stop syncing (#898): keep the copy on the service and just
/// stop, or delete it there too, then Apple Music's heads-up when it can't delete.
private struct SyncLineStopDialogs: ViewModifier {
    @Binding var pending: IosSyncLineParty?
    @Binding var note: String?
    let playlistName: String
    let onStop: (IosSyncLineParty, Bool) -> Void

    func body(content: Content) -> some View {
        content
            .confirmationDialog(
                "Stop syncing to \(pending?.name ?? "")?",
                isPresented: Binding(get: { pending != nil }, set: { if !$0 { pending = nil } }),
                titleVisibility: .visible
            ) {
                if let party = pending {
                    Button("Stop syncing") { onStop(party, false) }
                    Button("Delete from \(party.name) too", role: .destructive) { onStop(party, true) }
                }
                Button("Cancel", role: .cancel) { pending = nil }
            } message: {
                Text("Keep “\(playlistName)” on \(pending?.name ?? "") and just stop syncing it, or delete it from \(pending?.name ?? "") too?")
            }
            .alert("Heads up", isPresented: Binding(get: { note != nil }, set: { if !$0 { note = nil } })) {
                Button("OK") { note = nil }
            } message: { Text(note ?? "") }
    }
}
