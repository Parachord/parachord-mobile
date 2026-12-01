import SwiftUI
import Shared

/// "Configure what syncs" sheet (port of Android `ProviderSyncConfigSheet.kt`):
/// axis toggles ("What syncs", persisted live) + — when the Playlists axis is on
/// — the UNIFIED channel picker over `getProviderPickerRows`/`setPlaylistChannel`
/// (origin chips, sort, owner names, "Tap to import"). Every change persists live;
/// turning an axis OFF that still has synced items raises a Keep/Remove prompt.
struct ProviderSyncConfigSheet: View {
    let target: ProviderConfigTarget
    /// Phase-3 enable gate: when non-nil the sheet is an enable gate — show
    /// Done/Cancel and invoke `onDone` (enable) only on Done. Nil = normal config
    /// (live persistence, just a Close).
    var onDone: (() -> Void)? = nil
    var onCancel: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var m: ProviderConfigModel
    /// Loved tracks (#861 step 3): this service's "Push loves to X" when it's a love
    /// provider with library sync (ListenBrainz); applies at once, not with Done.
    @State private var loves: LoveSyncRow?

    init(target: ProviderConfigTarget, onDone: (() -> Void)? = nil, onCancel: (() -> Void)? = nil) {
        self.target = target
        self.onDone = onDone
        self.onCancel = onCancel
        _m = State(initialValue: ProviderConfigModel(providerId: target.id))
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if m.loading {
                        ProgressView().tint(PC.accent)
                            .frame(maxWidth: .infinity).padding(.vertical, 40)
                    } else {
                        sectionLabel("What syncs")
                        ForEach(m.supportedAxes, id: \.self) { axis in axisToggle(axis) }
                        if let loves { lovesToggle(loves) }

                        if m.axes.contains("playlists") {
                            HStack {
                                sectionLabel("\(target.name) playlists")
                                Spacer()
                                sortMenu
                            }
                            if m.channelRows.isEmpty {
                                Text("No playlists available for \(target.name) yet.")
                                    .font(.system(size: 13)).foregroundStyle(PC.fg3)
                                    .padding(.horizontal, 20).padding(.top, 10)
                            } else {
                                ForEach(m.channelRows, id: \.localId) { row in channelRow(row) }
                            }
                        }
                    }
                    Spacer(minLength: 40)
                }
                .padding(.top, 8)
            }
            .background(PC.bgPrimary.ignoresSafeArea())
            .navigationTitle(target.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if onDone != nil {
                    // Enable-gate mode (Phase 3): Cancel reverts, Done commits.
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel") { onCancel?(); dismiss() }.foregroundStyle(PC.fg2)
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") {
                            Task {
                                if await m.needsRemovalPrompt() { return }
                                onDone?(); dismiss()
                            }
                        }.foregroundStyle(PC.accent)
                    }
                } else {
                    // Normal mode: changes persist live; this just closes.
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { dismiss() }.foregroundStyle(PC.accent)
                    }
                }
            }
        }
        .task {
            await m.load()
            loves = try? await IosContainer.companion.shared.loveSyncSheetRow(providerId: target.id)
        }
        // Keep-or-remove when an axis with existing items was switched off (live).
        .confirmationDialog(
            "Stop syncing from \(target.name)?",
            isPresented: Binding(get: { m.pendingRemoval != nil }, set: { if !$0 { m.keepItems() } }),
            titleVisibility: .visible
        ) {
            Button("Remove \(m.pendingRemoval?.summary ?? "items")", role: .destructive) {
                Task { await m.confirmRemoval() }
            }
            Button("Keep in collection") { m.keepItems() }
            Button("Cancel", role: .cancel) { m.keepItems() }
        } message: {
            Text("You turned off syncing for \(m.pendingRemoval?.summary ?? "items") from \(target.name). Remove them from your collection, or keep them? Items also synced from another service are kept either way.")
        }
    }

    // ── Rows ─────────────────────────────────────────────────────────────
    private func axisToggle(_ axis: String) -> some View {
        Toggle(isOn: Binding(get: { m.axes.contains(axis) }, set: { m.toggleAxis(axis, $0) })) {
            Text(axisLabel(axis)).font(.system(size: 15)).foregroundStyle(PC.fg1)
        }
        .tint(PC.accent)
        .padding(.horizontal, 20).padding(.vertical, 6)
    }

    private func lovesToggle(_ row: LoveSyncRow) -> some View {
        Toggle(isOn: Binding(get: { row.checked }, set: { on in
            Task {
                try? await IosContainer.companion.shared.setLovePushEnabled(service: row.id, enabled: on)
                loves = try? await IosContainer.companion.shared.loveSyncSheetRow(providerId: target.id)
            }
        })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(row.sheetLabel).font(.system(size: 15)).foregroundStyle(PC.fg1)
                Text(row.sheetHint).font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
        }
        .tint(PC.accent)
        .disabled(!row.signedIn)
        .accessibilityLabel(row.toggleLabel)
        .padding(.horizontal, 20).padding(.vertical, 6)
    }

    private func channelRow(_ row: ProviderChannelPlaylist) -> some View {
        Button { m.toggleChannel(row.localId) } label: {
            HStack(spacing: 10) {
                Image(systemName: row.enabled ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 18)).foregroundStyle(row.enabled ? PC.accent : PC.fg3)
                VStack(alignment: .leading, spacing: 1) {
                    HStack(spacing: 6) {
                        Text(row.name).font(.system(size: 14)).foregroundStyle(PC.fg1).lineLimit(1)
                        if let origin = row.originLabel {
                            PCBadge(text: origin,
                                    tone: origin == "Hosted" ? .info : .neutral,
                                    color: row.originProviderId.map { ResolverColor.solid($0) })
                        }
                    }
                    Text(rowSubtitle(row))
                        .font(.system(size: 11)).foregroundStyle(PC.fg3).lineLimit(1)
                }
                Spacer()
            }
            .padding(.horizontal, 20).padding(.vertical, 7)
        }
        .buttonStyle(.plain)
    }

    private var sortMenu: some View {
        Menu {
            ForEach(PlaylistSort.entries, id: \.self) { opt in
                Button { m.setSort(opt) } label: {
                    HStack { Text(opt.label); if m.sort == opt { Image(systemName: "checkmark") } }
                }
            }
        } label: {
            HStack(spacing: 2) {
                Text(m.sort.label).font(.system(size: 13, weight: .medium))
                Image(systemName: "chevron.down").font(.system(size: 10, weight: .semibold))
            }
            .foregroundStyle(PC.accent)
            .padding(.horizontal, 20)
        }
    }

    private func rowSubtitle(_ row: ProviderChannelPlaylist) -> String {
        let n = Int(row.trackCount)
        var s = row.notImported ? "Tap to import" : "\(n) track\(n == 1 ? "" : "s")"
        if let owner = row.ownerName, !owner.isEmpty { s += " · \(owner)" }
        return s
    }

    private func sectionLabel(_ t: String) -> some View {
        Text(t.uppercased()).font(.system(size: 11, weight: .bold)).tracking(1.4).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 6)
    }

    /// Provider-native axis label (Apple Music names its library differently).
    private func axisLabel(_ axis: String) -> String {
        let isApple = target.id == "applemusic"
        switch axis {
        case "tracks": return isApple ? "Library Songs" : "Liked Songs"
        case "albums": return isApple ? "Library Albums" : "Saved Albums"
        case "artists": return isApple ? "Library Artists" : "Followed Artists"
        case "playlists": return "Playlists"
        default: return axis.capitalized
        }
    }
}


@MainActor @Observable
private final class ProviderConfigModel {
    private let container = IosContainer.companion.shared
    let providerId: String
    var axes: Set<String> = []
    var loading = true
    var pendingRemoval: AxisRemovalPrompt?

    // Unified channel rows (all providers): every playlist that CAN sync with
    // this provider; `enabled` = currently synced; `notImported` = a live-fetched
    // service playlist with no local row yet ("Tap to import"). Toggling
    // detaches/admits via setPlaylistChannel — live, no per-row keep/remove.
    var channelRows: [ProviderChannelPlaylist] = []
    var sort: PlaylistSort = PlaylistSort.companion.DEFAULT

    init(providerId: String) { self.providerId = providerId }

    /// Axes a provider can sync. ListenBrainz is playlists-only (loved tracks go
    /// via the scrobbler, not collection sync).
    var supportedAxes: [String] {
        providerId == "listenbrainz" ? ["playlists"] : ["tracks", "albums", "artists", "playlists"]
    }

    func load() async {
        let ax = (try? await container.getSyncCollections(providerId: providerId)) as? [String] ?? []
        axes = Set(ax)
        await reloadChannelRows()
        loading = false
    }

    func reloadChannelRows() async {
        let rows = (try? await container.getProviderPickerRows(providerId: providerId)) as? [ProviderChannelPlaylist] ?? []
        channelRows = ProviderConfigModel.sorted(rows, sort)
    }

    func setSort(_ s: PlaylistSort) {
        sort = s
        channelRows = ProviderConfigModel.sorted(channelRows, s)
    }

    func toggleChannel(_ localId: String) {
        guard let row = channelRows.first(where: { $0.localId == localId }) else { return }
        let newEnabled = !row.enabled
        Task {
            try? await container.setPlaylistChannel(localId: localId, providerId: providerId, enabled: newEnabled)
            await reloadChannelRows()
        }
    }

    func toggleAxis(_ axis: String, _ on: Bool) {
        if on { axes.insert(axis) } else { axes.remove(axis) }
        let snapshot = Array(axes)
        Task {
            try? await container.setSyncCollections(providerId: providerId, axes: snapshot)
            if !on { await maybePromptAxisRemoval(axis) }
        }
    }

    private func maybePromptAxisRemoval(_ axis: String) async {
        let n = Int((try? await container.countSyncedItems(providerId: providerId, axis: axis)) ?? 0)
        guard n > 0 else { return }
        pendingRemoval = AxisRemovalPrompt(summary: "\(n) \(axisNoun(axis, n))", axes: [axis])
    }

    /// For the enable-gate Done: if a dropped axis still has items, raise the
    /// prompt and return true (keep the sheet open); else false (safe to commit).
    func needsRemovalPrompt() async -> Bool {
        // In live mode the prompt already fired on toggle; this covers the gate's
        // Done. pendingRemoval may already be set from a live toggle.
        return pendingRemoval != nil
    }

    func confirmRemoval() async {
        if let p = pendingRemoval {
            for axis in p.axes { _ = try? await container.removeSyncedItems(providerId: providerId, axis: axis) }
        }
        pendingRemoval = nil
    }

    func keepItems() { pendingRemoval = nil }

    private func axisNoun(_ axis: String, _ n: Int) -> String {
        switch axis {
        case "tracks": return n == 1 ? "saved song" : "saved songs"
        case "albums": return n == 1 ? "album" : "albums"
        case "artists": return n == 1 ? "artist" : "artists"
        case "playlists": return n == 1 ? "playlist" : "playlists"
        default: return "items"
        }
    }

    /// The shared picker sort (#591), Android's too.
    static func sorted(_ list: [ProviderChannelPlaylist], _ s: PlaylistSort) -> [ProviderChannelPlaylist] {
        PlaylistSorting.shared.channelRows(list: list, sort: s)
    }
}
