import SwiftUI
import Foundation
import Shared

// MARK: - Resolver icon squares (matches Android's ResolverIconSquare/Row)
//
// Small brand-colored rounded squares (NOT text capsules) — the same visual
// language as Android/desktop. Which badges show, in what order and how dim,
// is the shared `ResolverBadges` rule (#592; docs/agents/resolvers-and-metadata.md "Resolver Badge
// Display"); the leftmost square is the source that will actually play.
//
// In a track row each square plays that source (`PCTrackRowSources.onPlaySource`,
// desktop's `SourceIconButton`, #760); elsewhere it's display-only. Each square is
// the service's colour (its plugin manifest's, shared `ServiceColors`) with
// desktop's logo on it in white (shared `ServiceLogos`, `PCServiceLogo`); a
// service with no logo shows the Music icon (shared `ServiceMarkRules`).

struct ResolverIconSquare: View {
    let resolver: String
    var size: CGFloat = 18
    var confidence: Double = 1

    // The plugin manifest colour (shared ServiceColors), as Android.
    private var color: Color { ResolverColor.solid(resolver) }
    /// The logo's share of the square; the fallback icon is a little smaller (shared `ServiceMarkRules`).
    private var markShare: CGFloat {
        let rules = ServiceMarkRules.shared
        return rules.hasLogo(serviceId: resolver) ? 0.65 : 0.65 * CGFloat(rules.FALLBACK_SHARE / rules.LOGO_SHARE)
    }

    var body: some View {
        Group {
            if resolver.lowercased() == "achordion" {
                // Its logo carries its own dark circle and colours.
                PCServiceLogo(serviceId: resolver)
            } else {
                RoundedRectangle(cornerRadius: 4, style: .continuous)
                    .fill(color)
                    .overlay {
                        PCServiceLogo(serviceId: resolver).frame(width: size * markShare, height: size * markShare)
                    }
            }
        }
        .frame(width: size, height: size)
        .opacity(ResolverBadges.shared.isDimmed(confidence: confidence) ? 0.6 : 1)
        .accessibilityLabel(PlaybackMessagesKt.resolverDisplayName(resolver: resolver))
    }
}

/// The badges for [sources], by the shared rule (`ResolverBadges`, #592,
/// Android's and desktop's): playable sources only, from resolvers the user has
/// on, one per resolver, in the user's order. Reading `ResolverPrefs.shared`
/// here redraws the row when the user reorders or enables resolvers in Settings.
/// With none of them, the ones [known] gives: the matches the track came with,
/// shown at once while its services are asked (shared `KnownIds`).
@MainActor
func pcResolverBadges(_ sources: [ResolvedSource]?, known: KnownIds? = nil) -> [ResolverBadge] {
    let prefs = ResolverPrefs.shared
    // No explicit order yet: ResolverScoring.CANONICAL_RESOLVER_ORDER.
    let order = prefs.order.isEmpty
        ? ["spotify", "applemusic", "bandcamp", "soundcloud", "localfiles", "subsonic", "youtube"] : prefs.order
    let found = sources.map {
        ResolverBadges.shared.badges(sources: $0, order: order, active: Array(prefs.active),
                                     disabled: Array(prefs.disabled), notPlaying: Array(prefs.notPlaying))
    } ?? []
    return known?.orResolved(resolved: found, order: order, playback: prefs.playbackServices) ?? found
}

// MARK: - PCTrackRow (#760): the one track row every list draws
//
// Desktop's `TrackRow` (`components/track-lists.js`) and Android's `TrackRow`,
// in their columns: number · cover · title over artist · [cell] · source icons
// · duration. The duration is the last column, the same width in every row, so
// durations line up; the icons sit right up against it, right-aligned in a
// column one icon per service the user can play from
// (`ResolverPrefs.sourceColumnWidth`). The length, the row's state and the
// widths are the shared `TrackRowRules`: the track's own length, else the one
// its resolved sources know, never "0:00"; a row that resolved with nothing to
// play is dimmed; while it resolves the icon column shimmers. Each icon plays
// that source (`onPlaySource`).
struct PCTrackRow: View {
    let title: String
    let artist: String
    var album: String? = nil
    /// The matches the track came with: shown at once, until its resolve answers.
    var known: KnownIds? = nil
    var artworkUrl: String? = nil
    /// The line under the title, when it isn't just the artist.
    var subtitle: String? = nil
    var number: Int? = nil
    var isPlaying = false
    /// The track's own length, in ms.
    var durationMs: Int64? = nil
    /// One extra column before the icons (desktop's `cells`): "2h ago", "Now".
    var cell: String? = nil
    var cellAccent = false
    var showDuration = true
    /// Plays the track from one source, when its icon is tapped.
    var onPlaySource: ((String) -> Void)? = nil
    /// The row's own tap (its usual play). The row takes it rather than being
    /// wrapped in a `Button`, so each source icon's button gets its own tap.
    var onTap: (() -> Void)? = nil

    private var cache: IosTrackResolverCache { IosTrackResolverCache.shared }

    var body: some View {
        let sources = cache.cached(artist: artist, title: title, album: album)
        let resolving = sources == nil && cache.isResolving(artist: artist, title: title, album: album)
        let badges = pcResolverBadges(sources, known: known)
        let state = TrackRowRules.shared.state(sources: sources, badges: badges)
        let order = ResolverPrefs.shared.order
        let length = TrackRowRules.shared.durationLabel(
            trackDurationMs: durationMs.map { KotlinLong(value: $0) }, sources: sources, order: order)
        HStack(spacing: 12) {
            if let number {
                Text("\(number)").font(.system(size: 13, design: .monospaced)).foregroundStyle(PC.fg3)
                    .frame(width: CGFloat(TrackRowRules.shared.NUMBER_COLUMN), alignment: .leading)
            }
            pcCover(pcTrackArt(artworkUrl, artist: artist, title: title, album: album),
                    seed: title + artist, size: CGFloat(TrackRowRules.shared.COVER), radius: 4,
                    resolving: artworkUrl == nil && resolving, artist: artist, album: album)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 14, weight: .medium))
                    .foregroundStyle(isPlaying ? PC.accent : PC.fg1).lineLimit(1)
                Text(subtitle ?? artist).font(.system(size: 13)).foregroundStyle(PC.fg2).lineLimit(1)
            }
            Spacer(minLength: 0)
            if let cell {
                Text(cell).font(.system(size: 11)).foregroundStyle(cellAccent ? PC.accent : PC.fg3).lineLimit(1)
            }
            PCTrackRowSources(badges: badges, resolving: resolving,
                              looking: cache.lookingCount(artist: artist, title: title, album: album),
                              onPlaySource: onPlaySource)
                // A row reused for another track shows its icons in place.
                .id("\(title)\u{1}\(artist)")
            if showDuration { PCTrackRowDuration(label: length) }
        }
        .opacity(state.dimmed ? CGFloat(TrackRowRules.shared.UNPLAYABLE_ALPHA) : 1)
        .contentShape(Rectangle())
        .onTapGesture { onTap?() }
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(onTap != nil ? .isButton : [])
    }
}

/// A track row's source icon column (#760): `ResolverPrefs.sourceColumnWidth`
/// wide, the icons at its right edge (right up against the duration), then a
/// grey square per service still being asked (at most three), two shimmer
/// squares while the row resolves with nothing yet, nothing when nothing can
/// play. When the sources change, icons and squares slide to their new places
/// one after another and new icons fade in (`PCSourceSlot`); a row drawn for
/// the first time shows them in place.
struct PCTrackRowSources: View {
    let badges: [ResolverBadge]
    var resolving = false
    /// Services still being asked (#922): a grey square each after the icons, at most three.
    var looking = 0
    var size = CGFloat(TrackRowRules.shared.SOURCE_ICON)
    /// Plays that source (desktop's `SourceIconButton`, #760); nil draws plain icons.
    var onPlaySource: ((String) -> Void)? = nil
    @State private var drawn = false

    private var squares: Int {
        if badges.isEmpty { return resolving ? 2 : 0 }
        // Desktop's "still looking" placeholders (parachord#1704).
        return Int(TrackRowRules.shared.lookingSquares(
            looking: Int32(looking), shownIcons: Int32(badges.count),
            columnWidth: Int32(ResolverPrefs.shared.sourceColumnWidth)))
    }

    var body: some View {
        let squares = squares
        let count = badges.count + squares
        let label = badges.isEmpty ? TrackRowRules.shared.FINDING_SOURCES : TrackRowRules.shared.FINDING_MORE_SOURCES
        ZStack(alignment: .leading) {
            ForEach(Array(badges.enumerated()), id: \.element.resolver) { index, badge in
                PCSourceSlot(index: index, count: count, fadeIn: drawn) { icon(badge) }
            }
            // Counted from the right, so the squares that stay don't move.
            ForEach(0..<squares, id: \.self) { fromRight in
                PCSourceSlot(index: count - 1 - fromRight, count: count, fadeIn: false) {
                    PCSkeletonBox(width: size, height: size, radius: 4)
                        .accessibilityElement(children: .ignore)
                        .accessibilityLabel(label)
                        .accessibilityHidden(fromRight != squares - 1)
                }
            }
        }
        .frame(width: ResolverPrefs.shared.sourceColumnWidth, height: size, alignment: .leading)
        .clipped()
        .onAppear { drawn = true }
    }

    @ViewBuilder private func icon(_ badge: ResolverBadge) -> some View {
        let square = ResolverIconSquare(resolver: badge.resolver, size: size, confidence: badge.confidence)
        if let onPlaySource {
            Button { onPlaySource(badge.resolver) } label: { square }
                .buttonStyle(.plain)
                .accessibilityLabel("Play from \(PlaybackMessagesKt.resolverDisplayName(resolver: badge.resolver))")
        } else {
            square
        }
    }
}

/// An icon or square at the [index]th of [count] places in the source column.
/// It moves there by itself when its place changes, one after another (shared
/// `TrackRowRules.sourceMoveDelayMs`), never as a block with the others.
/// Desktop's standard easing; in place at once with Reduce Motion.
private struct PCSourceSlot<Content: View>: View {
    let index: Int
    let count: Int
    let fadeIn: Bool
    @ViewBuilder let content: Content
    @State private var x: CGFloat?
    @State private var opacity: Double?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var target: CGFloat {
        CGFloat(TrackRowRules.shared.sourceX(index: Int32(index), count: Int32(count),
                                             columnWidth: Int32(ResolverPrefs.shared.sourceColumnWidth)))
    }

    private func ease(right: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        let rules = TrackRowRules.shared
        let delay = rules.sourceMoveDelayMs(index: Int32(index), count: Int32(count), right: right)
        return .timingCurve(0.4, 0, 0.2, 1, duration: Double(rules.SOURCE_MOVE_MS) / 1000).delay(Double(delay) / 1000)
    }

    var body: some View {
        content
            .opacity(opacity ?? (fadeIn ? 0 : 1))
            .offset(x: x ?? target)
            .onAppear {
                if x == nil { x = target }
                guard opacity == nil else { return }
                opacity = fadeIn ? 0 : 1
                if fadeIn { withAnimation(ease(right: false)) { opacity = 1 } }
            }
            .onChange(of: target) { old, new in
                withAnimation(ease(right: new > old)) { x = new }
            }
    }
}

/// A track row's duration column: right-aligned, the same width in every row.
struct PCTrackRowDuration: View {
    let label: String
    var color: Color = PC.fg3
    var body: some View {
        Text(label).font(.system(size: 12).monospacedDigit()).foregroundStyle(color).lineLimit(1)
            .frame(width: CGFloat(TrackRowRules.shared.DURATION_COLUMN), alignment: .trailing)
    }
}

/// A `PCTrackRow`'s placeholder, in its columns (cover, title over artist, the
/// source icons, the duration), so nothing moves when the rows land.
struct PCTrackRowSkeleton: View {
    var showDuration = true
    var body: some View {
        HStack(spacing: 12) {
            PCSkeletonBox(width: CGFloat(TrackRowRules.shared.COVER), height: CGFloat(TrackRowRules.shared.COVER), radius: 4)
            VStack(alignment: .leading, spacing: 8) {
                PCSkeletonBox(width: 170, height: 13, radius: 4)
                PCSkeletonBox(width: 110, height: 11, radius: 4)
            }
            Spacer(minLength: 0)
            PCTrackRowSources(badges: [], resolving: true)
            if showDuration {
                HStack { Spacer(minLength: 0); PCSkeletonBox(width: 28, height: 11, radius: 4) }
                    .frame(width: CGFloat(TrackRowRules.shared.DURATION_COLUMN))
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 8)
    }
}

/// What a `PCTrackRow`'s source icon does (#760): pick that source for the
/// row's track, then run the row's usual play, so the queue and its context
/// are those of a tap on the row.
@MainActor
func pcPlayFromSource(_ coordinator: QueuePlaybackCoordinator, title: String, artist: String,
                      play: @escaping () -> Void) -> (String) -> Void {
    { resolver in
        coordinator.pickSourceForNextPlay(title: title, artist: artist, resolver: resolver)
        play()
    }
}

// MARK: - ResolverPrefs (global, live mirror of resolver order + active set)
//
// iOS equivalent of Android's `LocalResolverOrder` CompositionLocal + the
// active-resolver set. Kept live from the shared SettingsStore flows so
// every row's icons re-sort reactively (#4) and resolver enable/disable can
// drive additive re-resolution (#1). Lives here (not its own file) to avoid
// Xcode project-file surgery.
@Observable
final class ResolverPrefs {
    static let shared = ResolverPrefs()

    /// User-configured resolver priority order (leftmost = highest priority).
    var order: [String] = []
    /// Enabled ("active") resolver ids.
    var active: Set<String> = []
    /// Explicitly DISABLED plugin/resolver ids (authoritative off-switch).
    var disabled: Set<String> = []
    /// On but not playing (shared `notPlayingIds`, #707): a plan that can't
    /// play, or "Play from X" off. Still searched; never badged, picked or numbered.
    var notPlaying: Set<String> = []
    /// The services the user can play from (Home's `playbackResolvers`,
    /// desktop's): their count sizes every track row's source icon column (#760),
    /// and a track's stored match shows only for one of them.
    var playbackServiceCount: Int { playbackServices.count }
    var playbackServices: [String] = []
    /// The width of every `PCTrackRow`'s icon column, in points (shared
    /// `TrackRowRules.sourceColumnWidth`, desktop's `--source-col`).
    var sourceColumnWidth: CGFloat {
        CGFloat(TrackRowRules.shared.sourceColumnWidth(playableServices: Int32(playbackServiceCount)))
    }
    /// Suppress additive re-resolution on the FIRST active-flow emit (initial
    /// load isn't a user "enable").
    @ObservationIgnored private var activeInitialized = false

    private let container = IosContainer.companion.shared
    private let watcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
    private var subs: [Any] = []

    private init() {}

    /// Idempotent — begin watching the store flows. Call once at app start.
    func start() {
        guard subs.isEmpty else { return }
        subs.append(watcher.watch(flow: container.settingsStore.getResolverOrderFlow()) { [weak self] v in
            if let list = v as? [String] { self?.order = list }
        })
        subs.append(watcher.watch(flow: container.settingsStore.getDisabledPluginsFlow()) { [weak self] v in
            if let list = v as? [String] { self?.disabled = Set(list) }
            else if let set = v as? Set<String> { self?.disabled = set }
        })
        subs.append(watcher.watch(flow: container.homeSources.playbackResolvers) { [weak self] v in
            if let list = v as? [String] { self?.playbackServices = list }
        })
        subs.append(watcher.watch(flow: container.pluginStatusStore.notPlaying) { [weak self] v in
            if let list = v as? [String] { self?.notPlaying = Set(list) }
        })
        subs.append(watcher.watch(flow: container.settingsStore.getActiveResolversFlow()) { [weak self] v in
            guard let self, let list = v as? [String] else { return }
            let newSet = Set(list)
            // Additive re-resolution (#1): when a resolver is newly enabled,
            // resolve just it for already-cached tracks and merge the result.
            // Skip the first emit (initial load isn't a user enable).
            if self.activeInitialized {
                for r in newSet.subtracting(self.active) {
                    Task { @MainActor in IosTrackResolverCache.shared.resolverEnabled(r) }
                }
            }
            self.active = newSet
            self.activeInitialized = true
        })
    }
}

// MARK: - ArtistImageCache (#187: header + related-artist images)
//
// Thin @Observable so views (Artist hero header + Related Artists grid) reactively
// pick up an artist's image URL as it lands. CROSS-SESSION persistence now lives in
// the shared MetadataService.getArtistImage cache (artist_images_cache.json), so
// this no longer keeps its own artist-images.json (architecture realignment D) — it
// just memoizes in memory for the session + dedups in-flight fetches.
@MainActor
@Observable
final class ArtistImageCache {
    static let shared = ArtistImageCache()

    private let container = IosContainer.companion.shared
    /// lowercased artist name → image URL.
    private(set) var images: [String: String] = [:]
    private var inFlight: Set<String> = []

    func image(for name: String) -> String? { images[name.lowercased()] }

    /// A working image found after the stored one failed to load (BrokenArtRetry).
    func replace(_ name: String, with url: String) { images[name.lowercased()] = url }

    /// Fetch an artist's image via the shared (now persistently-cached)
    /// getArtistImage. No-op if already in memory or in flight.
    func fetch(_ name: String) {
        let key = name.lowercased()
        guard !key.isEmpty, images[key] == nil, !inFlight.contains(key) else { return }
        inFlight.insert(key)
        Task { @MainActor in
            let url = try? await container.getArtistImage(artistName: name)
            if let u = url, !u.isEmpty { images[key] = u }
            inFlight.remove(key)
        }
    }
}
