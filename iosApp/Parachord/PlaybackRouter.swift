import Foundation
import MusicKit
import Shared

// MARK: - Playback router (playback-loop phase)
//
// iOS's equivalent of Android's PlaybackRouter. Given an ALREADY-RANKED list
// of resolved sources (ResolverScoring.selectRanked: floor-filtered,
// priority-then-confidence sorted), it walks the list and plays the FIRST
// source whose engine is actually available on this device. It never
// re-decides which match is best — that ranking is authoritative. A 0.95
// Apple Music source that can't play (no subscription) falls to the NEXT
// ranked source, not below a lower-confidence one.
//
// Engine routing mirrors docs/agents/playback-and-handlers.md "Playback Routing":
//   localfiles / direct (a playable URL) → AVPlayer
//   soundcloud                           → SoundCloud's widget (#495)
//   bandcamp                             → Bandcamp's embed (#513)
//   applemusic (catalog ID)              → MusicKit
//   spotify (track URI)                  → Spotify Connect
//   a plug-in played through getStreamUrl → AVPlayer, with a URL the plug-in
//     builds at play time (Subsonic's html5Stream; Amazon Music's purchases,
//     a Widevine plug-in's plain stream, desktop parachord#1613; #670)

enum PlaybackEngineKind: String {
    case avPlayer, musicKit, spotify, soundCloud, bandcamp, browser
}

enum RouteResult: Equatable {
    /// Playback started on this engine. The second value is the resolver id of
    /// the source that ACTUALLY played — which is NOT necessarily the top-ranked
    /// source (a higher-ranked Spotify match can fall through to Apple Music when
    /// Spotify isn't connected). The caller stamps this onto the now-playing
    /// track so the scrobble origin reflects what truly streamed, not the
    /// cross-match (#260 / #276). For `.avPlayer` the caller still drives the
    /// ready-poll-then-play (the item loads asynchronously).
    case played(PlaybackEngineKind, resolver: String)
    /// A non-streaming resolver (stream:false, e.g. Bandcamp) — the caller opens
    /// this URL in the browser and shows the track without managing audio.
    case openBrowser(String)
    /// Every ranked source needed an engine we lack (no subscription / token).
    case noPlayableSource
}

@MainActor
struct PlaybackRouter {
    /// Resolvers whose source is a URL AVPlayer plays itself (a local file, a
    /// direct stream), not a service's page.
    static let avPlayerResolvers: Set<String> = ["localfiles", "direct"]

    let avPlayer: IosAVPlayer
    let musicKit: IosMusicKitPlayer
    let spotify: IosSpotifyConnect
    let soundCloud: IosSoundCloudWidget
    let bandcamp: IosBandcampEmbed
    /// Called when an embedded player refuses a source (SoundCloud's widget
    /// can't play, or only previews, the track; Bandcamp's embed doesn't start) with the service's name and
    /// the track's page on it. The walk then moves on to the next source.
    var onRefused: ((_ service: String, _ pageUrl: String?, _ reason: String, _ resolver: String) -> Void)? = nil
    /// Called when a Spotify source was tried and didn't start (no usable
    /// device, rate-limited, Premium needed), with Spotify's own words when it
    /// has them (`IosSpotifyConnect.failureMessage`). The walk then moves on.
    /// In the car the caller uses it to stop on the track instead of skipping it.
    var onSpotifyFailed: ((_ resolver: String, _ message: String?) -> Void)? = nil
    /// Called when an Apple Music source should have played and couldn't
    /// start (offline, MusicKit unreachable, no answer in time), with
    /// whether it timed out. The walk then moves on (a local file can still
    /// play offline); if nothing plays, the caller stops on the track for
    /// Play rather than skip it (shared `PlayFailure.START_FAILED`).
    var onStartFailed: ((_ timedOut: Bool) -> Void)? = nil
    /// An Apple Music source was skipped because the app isn't allowed to use
    /// Apple Music (access denied or restricted). If nothing plays, the caller
    /// says so (Android's "Sign in to Apple Music to play this track").
    var onAppleMusicUnauthorized: (() -> Void)? = nil
    /// A plug-in's `getStreamUrl` gave no stream ([IosPluginStream]'s kind:
    /// `settings` / `startFailed` stop on the track with [message], `refused` /
    /// `notSignedIn` is a refused source named [service]). The walk then moves on.
    var onPluginStreamFailed: ((_ kind: String, _ message: String, _ service: String, _ resolver: String) -> Void)? = nil
    /// A plug-in's server no longer has the track's source and the plug-in
    /// named nothing new (#980, `IosPluginStream.GONE`): the walk moves on to
    /// the next source silently (no `onRefused`, no "Playing via" notice);
    /// [message] (`staleStreamSourceMessage`) shows only if nothing plays.
    var onStaleSource: ((_ message: String) -> Void)? = nil
    /// Called whenever a resolved source couldn't start pre-play and the router
    /// moves on (cumulative excluded-resolver tracking for live fallback).
    var onSourceTriedFailure: ((_ resolver: String) -> Void)? = nil
    /// What a not-signed-in refusal does next ([signInFirst]).
    enum SignInStep {
        /// Stop the route here: the coordinator asks to sign in (#775).
        case ask
        /// The plug-in's hiccup rule: try the same source once more, quietly.
        case retry
        /// A refused source: try the next one (desktop #1624: with another
        /// source the plug-in is now out of playback and nothing is asked).
        case moveOn
    }
    /// A plug-in refused its stream as not signed in. [hasOther]: a later
    /// source from another plug-in could play the track. Unset, it's any
    /// refused source.
    var signInFirst: ((_ resolver: String, _ hasOther: Bool) async -> SignInStep)? = nil
    /// Resolver ids that resolve but can't stream (stream:false, e.g. Bandcamp)
    /// — opened in the browser. Mirrors Android's PlaybackRouter browser branch.
    var nonStreamingResolvers: Set<String> = []
    /// The play this walk is for, given to an AVPlayer item it loads so the
    /// item's failure is booked against this play only (`IosAVPlayer.load(tag:)`).
    var avLoadTag: Int = 0

    /// Walk the ranked sources; start the first engine-available one.
    /// [startAtSec]: where a resumed track starts (#657). AVPlayer, Apple Music
    /// and Spotify start there; the SoundCloud and Bandcamp embeds can't, so the
    /// caller seeks once they play (`PlaybackEngineKind.startsAtPosition`).
    func play(ranked: [ResolvedSource], title: String, artist: String, startAtSec: Double = 0,
              album: String? = nil, artworkUrl: String? = nil,
              trackId: String = "", durationMs: Int64 = 0) async -> RouteResult {
        for (index, source) in ranked.enumerated() {
            // A later source from another plug-in (desktop #1624's hasOtherSource).
            let hasOther = ranked[(index + 1)...].contains { $0.resolver != source.resolver }
            // Non-streaming resolver — hand its URL back to open in the browser,
            // before trying any audio engine for this source. Not Bandcamp, which
            // keeps `stream: false` so older app versions still open the browser,
            // and plays in its embed here (#513).
            if source.resolver != "bandcamp", nonStreamingResolvers.contains(source.resolver), !source.url.isEmpty {
                return .openBrowser(source.url)
            }
            switch source.resolver {
            case "soundcloud":
                // SoundCloud's widget (#495, desktop parachord#1209): the API
                // no longer gives full tracks. A refused track falls through
                // to the next ranked source, like Android's fallback.
                let widget = SoundCloudWidget.shared
                guard let link = widget.widgetLink(url: source.url, soundcloudUrl: source.soundcloudUrl,
                                                   soundcloudId: source.soundcloudId) else {
                    onSourceTriedFailure?(source.resolver)
                    continue
                }
                let result = await soundCloud.load(link: link,
                                                   volume: IosVolumeOffsets.shared.fraction(for: "soundcloud"),
                                                   title: title, artist: artist, album: album,
                                                   artworkUrl: artworkUrl ?? source.artworkUrl)
                switch result {
                case .started:
                    return .played(.soundCloud, resolver: source.resolver)
                case .refused(let reason):
                    if reason == "superseded" { return .noPlayableSource }
                    onRefused?(widget.SERVICE_NAME, widget.pageLink(url: source.url, soundcloudUrl: source.soundcloudUrl), reason, source.resolver)
                }

            case "bandcamp":
                // Bandcamp's embed (#513, desktop parachord#1231). A track it
                // won't start, or that has no id to be found, falls through to
                // the next ranked source, as SoundCloud's does.
                let embed = BandcampEmbed.shared
                let pageLink = embed.pageLink(url: source.url)
                var result = IosBandcampEmbed.LoadResult.refused("unplayable")
                if let embedUrl = try? await IosContainer.companion.shared.bandcampEmbedUrl(
                    trackId: source.bandcampTrackId, pageUrl: source.url) {
                    result = await bandcamp.load(embedUrl: embedUrl,
                                                 volume: IosVolumeOffsets.shared.fraction(for: "bandcamp"),
                                                 title: title, artist: artist, album: album,
                                                 artworkUrl: artworkUrl ?? source.artworkUrl)
                }
                switch result {
                case .started:
                    return .played(.bandcamp, resolver: source.resolver)
                case .refused(let reason):
                    if reason == "superseded" { return .noPlayableSource }
                    onRefused?(embed.SERVICE_NAME, pageLink, reason, source.resolver)
                }

            case let resolver where IosContainer.companion.shared.playsThroughFairPlay(resolverId: resolver):
                // A plug-in's DRM pair as FairPlay HLS (#794, desktop #1627):
                // AVPlayer with an AVContentKeySession relaying each key
                // request through the plug-in. When it doesn't start (no
                // licence, an engine error, the simulator, which has no
                // FairPlay), the plug-in's plain stream plays instead if it
                // has one (shared drmPlainStreamFallbackAllowed), as on Android.
                var fairPlay = await playFairPlay(source, resolver: resolver, title: title, artist: artist, album: album,
                                                  trackId: trackId, durationMs: durationMs, startAtSec: startAtSec,
                                                  hasOther: hasOther)
                // The plug-in's hiccup rule: once more, quietly.
                if fairPlay == .retry {
                    fairPlay = await playFairPlay(source, resolver: resolver, title: title, artist: artist, album: album,
                                                  trackId: trackId, durationMs: durationMs, startAtSec: startAtSec,
                                                  hasOther: hasOther)
                }
                switch fairPlay {
                case .played: return .played(.avPlayer, resolver: source.resolver)
                case .superseded, .stop: return .noPlayableSource
                case .refused: continue
                case .next, .retry:
                    onSourceTriedFailure?(source.resolver)
                    continue
                case .plainStream: break
                }
                switch await playPluginStream(source, resolver: resolver, title: title, artist: artist, album: album,
                                              trackId: trackId, durationMs: durationMs, startAtSec: startAtSec,
                                              hasOther: hasOther) {
                case .played: return .played(.avPlayer, resolver: source.resolver)
                case .superseded, .stop: return .noPlayableSource
                case .refused: continue
                case .next, .plainStream, .retry:
                    onSourceTriedFailure?(source.resolver)
                    continue
                }

            case let resolver where IosContainer.companion.shared.playsThroughStreamUrl(resolverId: resolver):
                // A plug-in played through `getStreamUrl` (#670).
                switch await playPluginStream(source, resolver: resolver, title: title, artist: artist, album: album,
                                              trackId: trackId, durationMs: durationMs, startAtSec: startAtSec,
                                              hasOther: hasOther) {
                case .played: return .played(.avPlayer, resolver: source.resolver)
                case .superseded, .stop: return .noPlayableSource
                case .refused: continue
                case .next, .plainStream, .retry:
                    onSourceTriedFailure?(source.resolver)
                    continue
                }

            case let resolver where Self.avPlayerResolvers.contains(resolver):
                guard !source.url.isEmpty else {
                    onSourceTriedFailure?(source.resolver)
                    continue
                }
                avPlayer.load(url: source.url, title: title, artist: artist, resolver: source.resolver, tag: avLoadTag,
                              startAtSec: startAtSec)
                return .played(.avPlayer, resolver: source.resolver)

            case "applemusic":
                guard let id = source.appleMusicId, !id.isEmpty else {
                    onSourceTriedFailure?(source.resolver)
                    continue
                }
                // Request Apple Music access on the first play so a fresh
                // install doesn't depend on the Dev tab: notDetermined →
                // prompt; denied/restricted → skip this source. (The router is
                // @MainActor, so request() runs on the main actor as required.)
                var status = MusicAuthorization.currentStatus
                if status == .notDetermined { status = await MusicAuthorization.request() }
                guard status == .authorized else {
                    onAppleMusicUnauthorized?()
                    onSourceTriedFailure?(source.resolver)
                    continue
                }
                switch await musicKit.play(appleMusicId: id, startAtSec: startAtSec) {
                case .started:
                        return .played(.musicKit, resolver: source.resolver)
                case .unavailable:
                    onSourceTriedFailure?(source.resolver)   // not in the catalog / no subscription → next source
                case .failed(let timedOut):
                    onStartFailed?(timedOut)   // couldn't start → next source
                    onSourceTriedFailure?(source.resolver)
                }

            case "spotify":
                guard spotify.canPlay, let uri = source.spotifyUri, !uri.isEmpty else {
                    onSourceTriedFailure?(source.resolver)
                    continue
                }
                if await spotify.play(uri: uri, startAtSec: startAtSec) {
                        return .played(.spotify, resolver: source.resolver)
                }
                onSpotifyFailed?(source.resolver, spotify.failureMessage)
                onSourceTriedFailure?(source.resolver)

            default:
                onSourceTriedFailure?(source.resolver)
                continue
            }
        }
        return .noPlayableSource
    }

    /// What a plug-in path did for one source.
    enum PluginStep {
        /// It loaded on AVPlayer: the walk is done.
        case played
        /// A newer play took over: stop the walk, report nothing.
        case superseded
        /// Stop the walk here (the coordinator asks to sign in, #775).
        case stop
        /// The source was refused (plan / sign-in / plugin refusal): try the next cached source without live re-resolve.
        case refused
        /// The source failed pre-play: try the next one (and allow live re-resolve if exhausted).
        case next
        /// The plug-in's hiccup rule: try the same source once more.
        case retry
        /// The DRM stream didn't start: try the plug-in's plain stream.
        case plainStream
    }

    /// A plug-in played through `getStreamUrl` (#670): the URL is built now,
    /// by capability and method, never by id, and lives for this play only
    /// (AVPlayer's item; never the track, a cache, the saved queue or a log line).
    private func playPluginStream(_ source: ResolvedSource, resolver: String, title: String, artist: String,
                                  album: String?, trackId: String, durationMs: Int64,
                                  startAtSec: Double, hasOther: Bool = false, retried: Bool = false) async -> PluginStep {
        let container = IosContainer.companion.shared
        // Defense in depth: if this track is already downloaded for offline
        // playback from the same resolver, play the verified local file
        // directly with cacheKey: nil so it never re-streams or enters the
        // stream cache.
        if let downloaded = try? await container.offlineManager.downloadedFile(title: title, artist: artist),
           downloaded.resolver == resolver {
            if Task.isCancelled { return .superseded }
            avPlayer.load(url: downloaded.fileUri, title: title, artist: artist, resolver: downloaded.resolver,
                          tag: avLoadTag, startAtSec: startAtSec, cacheKey: nil)
            return .played
        }
        let stream = try? await container.pluginStream(source: source, trackId: trackId, title: title,
                                                       artist: artist, album: album, durationMs: durationMs)
        // A newer play took over while the plug-in (or its stream check, #980) answered.
        if Task.isCancelled { return .superseded }
        guard let stream else {
            let msg = container.terminalSourceMessage(
                resolverId: resolver, online: IosNetworkStatus.shared.isOnline, failureKind: "NETWORK")
            onPluginStreamFailed?(IosPluginStream.companion.START_FAILED, msg, resolver, resolver)
            return .next
        }
        if stream.kind == IosPluginStream.companion.SETTINGS {
            onPluginStreamFailed?(stream.kind, stream.message ?? PlayFailureKt.PLAY_START_FAILED_MESSAGE, stream.serviceName, resolver)
            return .stop
        }
        if stream.kind == IosPluginStream.companion.GONE {
            // The server answered without audio and the plug-in named nothing
            // new (#980). A plug-in that couldn't be asked is a start failure;
            // otherwise the next source, silently.
            if stream.couldNotAsk {
                onPluginStreamFailed?(IosPluginStream.companion.START_FAILED, PlayFailureKt.PLAY_START_FAILED_MESSAGE,
                                      stream.serviceName, resolver)
            } else {
                onStaleSource?(stream.message ?? PlayFailureKt.staleStreamSourceMessage(serviceName: stream.serviceName))
            }
            return .next
        }
        if stream.kind == IosPluginStream.companion.PLAY, let url = stream.url {
            // Nil (cache off, or a resolver it doesn't cover) plays the URL directly (#974).
            // A recovered source (#980) keys the cache by the id that plays.
            let cacheKey = try? await container.streamCache.keyFor(resolver: source.resolver, url: url,
                                                                   trackId: stream.freshPluginTrackId ?? trackId)
            avPlayer.load(url: url, title: title, artist: artist, resolver: source.resolver, tag: avLoadTag,
                          startAtSec: startAtSec, cacheKey: cacheKey)
            return .played
        }
        if stream.kind == IosPluginStream.companion.SUPERSEDED { return .superseded }
        if stream.kind == IosPluginStream.companion.NOT_SIGNED_IN, let signInFirst {
            switch await signInFirst(resolver, hasOther) {
            case .ask:
                onPluginStreamFailed?(stream.kind, stream.message ?? PlayFailureKt.PLAY_START_FAILED_MESSAGE, stream.serviceName, resolver)
                return .stop
            case .retry where !retried:
                return await playPluginStream(source, resolver: resolver, title: title, artist: artist, album: album,
                                              trackId: trackId, durationMs: durationMs, startAtSec: startAtSec,
                                              hasOther: hasOther, retried: true)
            default:
                break
            }
        }
        onPluginStreamFailed?(stream.kind, stream.message ?? PlayFailureKt.PLAY_START_FAILED_MESSAGE, stream.serviceName, resolver)
        let isRefusal = stream.kind == IosPluginStream.companion.REFUSED || stream.kind == IosPluginStream.companion.NOT_SIGNED_IN
        return isRefusal ? .refused : .next
    }

    /// How long a FairPlay start may take: the licence and the item ready
    /// (Android's `DRM_START_TIMEOUT_MS`, desktop's `untilAudible`).
    static let fairPlayStartTimeoutSec: Double = 30

    /// A plug-in's FairPlay HLS (#794): open the session, load the stream on
    /// AVPlayer with its key session, and wait until a licence came back and
    /// the item is ready to play. It doesn't play here: the coordinator starts
    /// it, so the engine playing before doesn't run over a start that fails.
    /// Loaded under a tag of its own until it has started, so a failure
    /// during the start is this walk's to handle (the plain stream), not the
    /// coordinator's.
    private func playFairPlay(_ source: ResolvedSource, resolver: String, title: String, artist: String,
                              album: String?, trackId: String, durationMs: Int64,
                              startAtSec: Double, hasOther: Bool = false) async -> PluginStep {
        let container = IosContainer.companion.shared
        let plainNext: PluginStep = container.hasDrmPlainStream(resolverId: resolver) ? .plainStream : .next
        guard let open = try? await container.openFairPlay(source: source, trackId: trackId, title: title,
                                                           artist: artist, album: album, durationMs: durationMs) else {
            return plainNext
        }
        if Task.isCancelled { return .superseded }
        switch open.kind {
        case IosFairPlayOpen.companion.PLAY:
            break
        case IosFairPlayOpen.companion.SUPERSEDED:
            return .superseded
        case IosPluginStream.companion.NOT_SIGNED_IN, IosPluginStream.companion.REFUSED:
            // A plan or sign-in refusal: never the plain stream (the track
            // isn't the account's to play), as Android and desktop.
            return await refused(kind: open.kind, message: open.message, service: open.serviceName, resolver: resolver,
                                 hasOther: hasOther)
        default:
            NSLog("FAIRPLAY '%@': %@ didn't open a stream (%@)", title, resolver, open.kind)
            return open.allowPlainStreamFallback ? .plainStream : .next
        }
        guard let sessionId = open.sessionId, let url = open.url, let cert = open.certificateB64,
              let keys = IosFairPlayKeys(sessionId: sessionId, certificateB64: cert, resolverId: resolver) else {
            return plainNext
        }
        let cookies = zip(open.cookieNames, open.cookieValues).map { ($0, $1) }
        guard avPlayer.load(fairPlayURL: url, cookies: cookies, keys: keys, title: title, artist: artist,
                            resolver: source.resolver, tag: -1, startAtSec: startAtSec) else {
            Task { try? await container.closeFairPlay(sessionId: sessionId) }
            return plainNext
        }
        let deadline = Date().addingTimeInterval(Self.fairPlayStartTimeoutSec)
        while Date() < deadline {
            if Task.isCancelled {
                avPlayer.haltAudio()
                Task { try? await container.closeFairPlay(sessionId: sessionId) }
                return .superseded
            }
            switch keys.state {
            case .refused(let kind, let message, let allowPlainStreamFallback):
                avPlayer.haltAudio()
                Task { try? await container.closeFairPlay(sessionId: sessionId) }
                if kind == IosPluginStream.companion.NOT_SIGNED_IN || kind == IosPluginStream.companion.REFUSED {
                    return await refused(kind: kind, message: message, service: open.serviceName, resolver: resolver,
                                         hasOther: hasOther)
                }
                NSLog("FAIRPLAY '%@': the licence was refused (%@)", title, kind)
                return allowPlainStreamFallback ? .plainStream : .next
            case .failed(let why):
                avPlayer.haltAudio()
                Task { try? await container.closeFairPlay(sessionId: sessionId) }
                NSLog("FAIRPLAY '%@': the key request failed: %@", title, why)
                return plainNext
            case .licensed where avPlayer.status == .ready:
                NSLog("FAIRPLAY '%@' licensed and ready (%@)", title, resolver)
                avPlayer.retag(avLoadTag)
                return .played
            default:
                break
            }
            if avPlayer.status == .failed {
                NSLog("FAIRPLAY '%@': the stream failed before it started: %@", title, avPlayer.errorMessage ?? "")
                avPlayer.haltAudio()
                Task { try? await container.closeFairPlay(sessionId: sessionId) }
                return plainNext
            }
            try? await Task.sleep(nanoseconds: 150_000_000)
        }
        NSLog("FAIRPLAY '%@': no licence and ready item within %.0f s", title, Self.fairPlayStartTimeoutSec)
        avPlayer.haltAudio()
        Task { try? await container.closeFairPlay(sessionId: sessionId) }
        return .next
    }

    /// A plan or sign-in refusal: the sign-in prompt may stop the walk (#775), else a refused source.
    private func refused(kind: String, message: String?, service: String, resolver: String,
                         hasOther: Bool) async -> PluginStep {
        let words = message ?? PlayFailureKt.PLAY_START_FAILED_MESSAGE
        if kind == IosPluginStream.companion.NOT_SIGNED_IN, let signInFirst {
            switch await signInFirst(resolver, hasOther) {
            case .ask:
                onPluginStreamFailed?(kind, words, service, resolver)
                return .stop
            case .retry:
                return .retry
            case .moveOn:
                break
            }
        }
        onPluginStreamFailed?(kind, words, service, resolver)
        return .refused
    }
}
