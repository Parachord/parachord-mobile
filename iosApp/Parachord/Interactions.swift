import SwiftUI
import Shared

// MARK: - Phase 2.5 interactions (docs/design/parachord-ios)
//
// Haptic-style track context menus (long-press) + the mock Dynamic Island
// live activity. Pure UI — no Spotify calls.

extension View {
    /// Long-press haptic context menu for a track row, mirroring the design's
    /// ContextMenu items. Play Next / Add to Queue are wired to the queue;
    /// nav + share items land with later phases.
    func pcTrackContextMenu(
        _ track: Track,
        coordinator: QueuePlaybackCoordinator,
        onGoToArtist: (() -> Void)? = nil,
        onGoToAlbum: (() -> Void)? = nil,
        onRemoveFromQueue: (() -> Void)? = nil,
        onRemoveFromPlaylist: (() -> Void)? = nil,
        collectionRow: Bool = false
    ) -> some View {
        contextMenu {
            // The rows and their order come from the shared TrackMenu
            // (desktop's track menu groups), as on Android; this only draws them.
            let items = TrackMenu.shared.items(
                inCollection: nil,
                canAddToPlaylist: true,
                canRemoveFromQueue: onRemoveFromQueue != nil,
                canRemoveFromPlaylist: onRemoveFromPlaylist != nil,
                // Local files only: streaming tracks resolve by title and artist,
                // so editing those would break resolution.
                canEditMetadata: track.resolver == "localfiles",
                canGoToArtist: onGoToArtist != nil && pcHasArtistPage(track.artist),
                canGoToAlbum: onGoToAlbum != nil,
                canShare: true)
            ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                if item.startsGroup { Divider() }
                switch item.action {
                case .playNext:
                    Button { coordinator.playNext(track) } label: {
                        Label(item.label, systemImage: "text.line.first.and.arrowtriangle.forward")
                    }
                case .addToQueue:
                    Button { coordinator.addToQueue(track) } label: { Label(item.label, systemImage: "text.append") }
                case .addToPlaylist:
                    PCAddToPlaylistMenu(track: track)
                case .removeFromQueue:
                    Button(role: .destructive) { onRemoveFromQueue?() } label: {
                        Label(item.label, systemImage: "text.badge.minus")
                    }
                case .removeFromPlaylist:
                    Button(role: .destructive) { onRemoveFromPlaylist?() } label: {
                        Label(item.label, systemImage: "minus.circle")
                    }
                case .editMetadata:
                    Button { TrackMetadataEditor.shared.start(track) } label: { Label(item.label, systemImage: "pencil") }
                case .collection:
                    // Self-managed: observes the database for its label and adds or removes.
                    PCCollectionToggleButton(target: collectionRow ? .collectionRow(track) : .track(track))
                case .goToArtist:
                    Button { onGoToArtist?() } label: { Label(item.label, systemImage: "music.mic") }
                case .goToAlbum:
                    Button { onGoToAlbum?() } label: { Label(item.label, systemImage: "square.stack") }
                case .share:
                    Button { ShareCoordinator.shared.shareTrack(track) } label: {
                        Label(item.label, systemImage: "square.and.arrow.up")
                    }
                default:
                    EmptyView()
                }
            }
        } preview: {
            // Rich preview: artwork + title/artist (Apple Music style).
            HStack(spacing: 12) {
                PCArtwork(name: track.title, size: 56, radius: 8)
                VStack(alignment: .leading, spacing: 3) {
                    Text(track.title).font(.system(size: 15, weight: .semibold)).lineLimit(1)
                    Text(track.artist).font(.system(size: 13)).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(14)
            .frame(width: 280)
        }
    }

    /// Long-press menu for an ALBUM card (#204, Android `AlbumContextMenu`):
    /// Play / Queue album, Go to Album / Artist, collection toggle, Share. Play/Queue
    /// fetch the album's tracks (MetadataService) and route through the queue.
    func pcAlbumContextMenu(
        title: String, artist: String, artworkUrl: String? = nil,
        coordinator: QueuePlaybackCoordinator,
        onGoToAlbum: (() -> Void)? = nil,
        onGoToArtist: (() -> Void)? = nil,
        onPlay: (() -> Void)? = nil,
        onQueue: (() -> Void)? = nil,
        onRemove: (() -> Void)? = nil,
        releaseGroupMbid: String? = nil
    ) -> some View {
        contextMenu {
            PCAlbumMenuItems(title: title, artist: artist, artworkUrl: artworkUrl,
                             coordinator: coordinator, onGoToAlbum: onGoToAlbum, onGoToArtist: onGoToArtist,
                             onPlay: onPlay, onQueue: onQueue, onRemove: onRemove,
                             releaseGroupMbid: releaseGroupMbid)
        }
    }

    /// Long-press menu for an ARTIST card (#204, Android `ArtistContextMenu`):
    /// Play / Queue top songs, Go to Artist, collection toggle, Share.
    func pcArtistContextMenu(
        name: String, imageUrl: String? = nil,
        coordinator: QueuePlaybackCoordinator,
        onGoToArtist: (() -> Void)? = nil
    ) -> some View {
        contextMenu {
            PCArtistMenuItems(name: name, imageUrl: imageUrl, coordinator: coordinator, onGoToArtist: onGoToArtist)
        }
    }
}

// MARK: - Heart (collection toggle) button — Now Playing + mini-player

/// Reactive love/collection heart for the current track. Observes the DB so the
/// fill reflects membership, and toggles add/remove on tap. Styled for the
/// always-dark player surfaces (filled = brand red, empty = muted white).
struct PCHeartButton: View {
    let track: Track
    var iconSize: CGFloat = 20
    var tap: CGFloat = 40
    @State private var inCollection = false
    @State private var sub: Cancellable?
    private let container = IosContainer.companion.shared

    var body: some View {
        Button { toggle() } label: {
            Image(systemName: inCollection ? "heart.fill" : "heart")
                .font(.system(size: iconSize))
                .foregroundStyle(inCollection ? PC.error : .white.opacity(0.6))
                .frame(width: tap, height: tap)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // Re-watch when the track changes (the player stays mounted; currentTrack swaps).
        .task(id: SavedSongs.shared.heartKey(track: track)) { watch() }
        .onDisappear { sub?.cancel(); sub = nil }
    }

    private func watch() {
        sub?.cancel()
        sub = container.watchTrackInCollection(track: track) { yes in inCollection = yes.boolValue }
    }

    private func toggle() {
        Task {
            if inCollection { try? await container.removeTrackFromCollection(track: track) }
            else { try? await container.addTrackToCollection(track: track) }
        }
    }
}

// MARK: - Add to Playlist submenu (#240)

/// Track-menu "Add to Playlist…" → a native submenu listing the saved playlists;
/// tapping one appends the track. Loads the list when the menu opens. (Creating
/// a NEW playlist needs a host-presented text prompt — tracked separately.)
struct PCAddToPlaylistMenu: View {
    let track: Track
    @State private var playlists: [Playlist] = []
    private let container = IosContainer.companion.shared

    var body: some View {
        Menu {
            Button { PlaylistCreator.shared.start(track: track) } label: {
                Label("New Playlist…", systemImage: "plus")
            }
            if !playlists.isEmpty {
                Divider()
                ForEach(playlists, id: \.id) { p in
                    Button(p.name) {
                        Task { try? await container.addTrackToPlaylist(playlistId: p.id, track: track) }
                    }
                }
            }
        } label: {
            Label("Add to Playlist…", systemImage: "text.badge.plus")
        }
        .task { playlists = (try? await container.getSavedPlaylistsOnce()) ?? [] }
    }
}

// MARK: - Track metadata (tag) editor (#248)

/// Global presenter for the in-app metadata editor, hosted once at the root
/// (mirrors `PlaylistCreator`) so a context-menu button — which can't host its
/// own sheet — can trigger it. Edits the DB row's title/artist/album; does NOT
/// rewrite the on-disk file's tags.
@MainActor
@Observable
final class TrackMetadataEditor {
    static let shared = TrackMetadataEditor()
    private init() {}
    var showing = false
    var trackId = ""
    var title = ""
    var artist = ""
    var album = ""

    func start(_ track: Track) {
        trackId = track.id
        title = track.title
        artist = track.artist
        album = track.album ?? ""
        showing = true
    }

    func save() {
        let id = trackId, t = title, a = artist, al = album
        showing = false
        guard !id.isEmpty else { return }
        let albumOpt = al.isEmpty ? nil : al
        Task { @MainActor in
            try? await IosContainer.companion.shared.updateTrackMetadata(
                id: id, title: t, artist: a, album: albumOpt)
            // Re-resolve under the NEW title/artist so badges + album art refresh.
            // The DB write lands first so the localfiles match (findLocalFile) uses
            // the corrected metadata; the art skeleton shows until this resolves.
            IosTrackResolverCache.shared.resolve(
                ResolveRequest(artist: a, title: t, album: albumOpt), order: 0)
        }
    }
}

/// The editor sheet — title / artist / album fields. Hosted from RootView via
/// `TrackMetadataEditor.shared.showing`.
struct TrackMetadataEditorSheet: View {
    @Bindable var editor: TrackMetadataEditor
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section("Track Info") {
                    TextField("Title", text: $editor.title)
                    TextField("Artist", text: $editor.artist)
                    TextField("Album", text: $editor.album)
                }
                Section {
                    Text("Updates how this track appears in Parachord — its title, artist, and album for display, playback, and scrobbles. The original file on disk isn't changed.")
                        .font(.system(size: 12)).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Edit Metadata")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { editor.showing = false; dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { editor.save(); dismiss() }
                        .disabled(editor.title.trimmingCharacters(in: .whitespaces).isEmpty)
                }
            }
        }
    }
}

// MARK: - Album / Artist context-menu content (#204)

/// Album menu buttons. Play/Queue are async (fetch tracks → resolve-on-play via
/// the coordinator). Collection toggle is self-managed via PCCollectionToggleButton.
private struct PCAlbumMenuItems: View {
    let title: String
    let artist: String
    let artworkUrl: String?
    let coordinator: QueuePlaybackCoordinator
    var onGoToAlbum: (() -> Void)?
    var onGoToArtist: (() -> Void)?
    /// The Collection tab's card plays its own tracks (#713) instead of the catalog's.
    var onPlay: (() -> Void)? = nil
    var onQueue: (() -> Void)? = nil
    /// The Collection tab's card: always "Remove from Collection" (desktop's
    /// collection-album menu), in place of the add/remove toggle.
    var onRemove: (() -> Void)? = nil
    /// The album's MusicBrainz release group, when the row knows it: a save keeps it (#1043).
    var releaseGroupMbid: String? = nil
    private let container = IosContainer.companion.shared

    var body: some View {
        Button { if let onPlay { onPlay() } else { play(queue: false) } } label: { Label("Play Album", systemImage: "play.fill") }
        Button { if let onQueue { onQueue() } else { play(queue: true) } } label: { Label("Queue Album", systemImage: "text.append") }
        if let onGoToAlbum {
            Button { onGoToAlbum() } label: { Label("Go to Album", systemImage: "square.stack") }
        }
        if let onGoToArtist, pcHasArtistPage(artist) {
            Button { onGoToArtist() } label: { Label("Go to Artist", systemImage: "music.mic") }
        }
        Divider()
        if let onRemove {
            Button(role: .destructive) { onRemove() } label: {
                Label("Remove from Collection", systemImage: "heart.slash")
            }
        } else {
            PCCollectionToggleButton(target: .album(title: title, artist: artist, artworkUrl: artworkUrl, releaseGroupMbid: releaseGroupMbid))
        }
        // Android `AlbumContextMenu` onShare: an Achordion album link (the
        // lookup URL when no release-group MBID is known, as on Android).
        Divider()
        Button { ShareCoordinator.shared.shareAlbum(title: title, artist: artist, releaseGroupMbid: nil) } label: {
            Label("Share", systemImage: "square.and.arrow.up")
        }
    }

    private func play(queue: Bool) {
        Task {
            // Shared with Android (#588): metadata-only tracks that resolve
            // when they play, and the album page's context.
            guard let q = try? await container.albumQueue(title: title, artist: artist) else {
                container.postNotice(message: RecommendationCopy.shared.couldntLoad(name: title))
                return
            }
            if queue {
                q.tracks.forEach { coordinator.addToQueue($0) }
            } else {
                coordinator.setQueue(q.tracks, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: q.context)
            }
        }
    }
}

/// Artist menu buttons. Play/Queue use the artist's top tracks.
private struct PCArtistMenuItems: View {
    let name: String
    let imageUrl: String?
    let coordinator: QueuePlaybackCoordinator
    var onGoToArtist: (() -> Void)?
    private let container = IosContainer.companion.shared

    var body: some View {
        Button { play(queue: false) } label: { Label("Play Top Songs", systemImage: "play.fill") }
        Button { play(queue: true) } label: { Label("Queue Top Songs", systemImage: "text.append") }
        if let onGoToArtist, pcHasArtistPage(name) {
            Button { onGoToArtist() } label: { Label("Go to Artist", systemImage: "music.mic") }
        }
        Divider()
        PCCollectionToggleButton(target: .artist(name: name, imageUrl: imageUrl))
        // Android `ArtistContextMenu` onShare.
        Divider()
        Button { ShareCoordinator.shared.shareArtist(name: name, artistMbid: nil) } label: {
            Label("Share", systemImage: "square.and.arrow.up")
        }
    }

    private func play(queue: Bool) {
        Task {
            // Shared with Android (#588), including the fallbacks (top songs, then
            // their library tracks, then an album of theirs) and the words for an
            // artist with nothing to play — Android shows the same notice.
            guard let q = try? await container.artistTopSongsQueue(name: name) else {
                container.postNotice(message: RecommendationCopy.shared.artistNoTracks(name: name))
                return
            }
            if queue {
                q.tracks.forEach { coordinator.addToQueue($0) }
            } else {
                coordinator.setQueue(q.tracks, startIndex: Int(ShufflePlayKt.PLAY_ALL_START), context: q.context)
            }
        }
    }
}

/// Self-managed Add/Remove-from-Collection button used by all three context
/// menus (#204). Observes the DB for the live in-collection state (so the label
/// is correct) and toggles via the container. Used inside `.contextMenu { }`,
/// so the watcher starts when the menu opens.
struct PCCollectionToggleButton: View {
    enum Target {
        case track(Track)
        /// A row of the Collection list: its own heart, and Remove takes only it
        /// (#1013), as Android's and desktop's.
        case collectionRow(Track)
        case album(title: String, artist: String, artworkUrl: String?, releaseGroupMbid: String? = nil)
        case artist(name: String, imageUrl: String?)
    }
    let target: Target
    @State private var inCollection = false
    @State private var sub: Cancellable?
    private let container = IosContainer.companion.shared

    /// Various Artists can't be added (#840); one added before can be removed.
    private var canToggle: Bool {
        if case .artist(let name, _) = target { return inCollection || pcHasArtistPage(name) }
        return true
    }

    var body: some View {
        Button(role: inCollection ? .destructive : nil) { toggle() } label: {
            Label(inCollection ? "Remove from Collection" : "Add to Collection",
                  systemImage: inCollection ? "heart.slash" : "heart")
        }
        .disabled(!canToggle)
        .task { startWatch() }
        .onDisappear { sub?.cancel(); sub = nil }
    }

    private func startWatch() {
        guard sub == nil else { return }
        switch target {
        case .track(let t):
            sub = container.watchTrackInCollection(track: t) { yes in inCollection = yes.boolValue }
        case .collectionRow(let t):
            inCollection = t.inCollection
        case .album(let title, let artist, _, _):
            sub = container.watchAlbumInCollection(title: title, artist: artist) { yes in inCollection = yes.boolValue }
        case .artist(let name, _):
            sub = container.watchArtistInCollection(name: name) { yes in inCollection = yes.boolValue }
        }
    }

    private func toggle() {
        Task {
            switch target {
            case .track(let t):
                if inCollection { try? await container.removeTrackFromCollection(track: t) }
                else { try? await container.addTrackToCollection(track: t) }
            case .collectionRow(let t):
                if inCollection { try? await container.removeCollectionRow(track: t) }
                else { try? await container.addTrackToCollection(track: t) }
            case .album(let title, let artist, let art, let group):
                if let m = try? await container.toggleAlbumCollection(title: title, artist: artist, artworkUrl: art, year: 0, trackCount: 0, releaseGroupMbid: group) {
                    AppPlayback.shared.coordinator.notice = QueuePlaybackCoordinator.Notice(message: m, showInCar: false)
                }
            case .artist(let name, let image):
                try? await container.toggleArtistCollection(name: name, imageUrl: image, mbid: nil)
            }
        }
    }
}

// MARK: - Mock Dynamic Island live activity (chrome.jsx DynamicIslandLive)

/// Prototype now-playing pill near the top. Collapsed = artwork + EQ bars;
/// expands ~4.5s on each track change to reveal the title. A MOCK visual (not
/// an ActivityKit Live Activity), so on a device it sits at/over the hardware
/// Dynamic Island.
struct PCDynamicIsland: View {
    let title: String
    let isPlaying: Bool
    @State private var expanded = false
    @State private var eqUp = false

    var body: some View {
        HStack(spacing: 8) {
            PCArtwork(name: title, size: 24, radius: 6)
            if expanded {
                Text(title).font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(.white).lineLimit(1).transition(.opacity)
            }
            Spacer(minLength: 0)
            if isPlaying { eqBars }
        }
        .padding(.horizontal, 8)
        .frame(width: expanded ? 220 : 128, height: 37)
        .background(.black, in: Capsule())
        .onAppear { eqUp = true; pulse() }
        .onChange(of: title) { _, _ in pulse() }
    }

    private func pulse() {
        withAnimation(.spring(duration: 0.32)) { expanded = true }
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 4_500_000_000)
            withAnimation(.spring(duration: 0.32)) { expanded = false }
        }
    }

    private var eqBars: some View {
        HStack(spacing: 2) {
            ForEach(0..<3, id: \.self) { i in
                let lows: [CGFloat] = [0.4, 0.8, 0.6]
                let highs: [CGFloat] = [1.0, 0.5, 0.85]
                Capsule().fill(PC.accentSoft)
                    .frame(width: 2.5, height: 14)
                    .scaleEffect(y: eqUp ? highs[i] : lows[i], anchor: .center)
                    .animation(.easeInOut(duration: 0.5).repeatForever().delay(Double(i) * 0.15), value: eqUp)
            }
        }
        .frame(height: 14)
    }
}
