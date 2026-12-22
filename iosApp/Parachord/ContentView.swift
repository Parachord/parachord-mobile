import SwiftUI
import Shared
import JavaScriptCore
import AVFoundation
import UIKit
import Combine
import MediaPlayer
import MusicKit
import Network
import AuthenticationServices
import CryptoKit

// MARK: - Audio session management (#322 — background playback)
//
// There is exactly ONE `AVAudioSession` per process. Our `AVPlayer` (local /
// soundcloud / direct) and `ApplicationMusicPlayer` (Apple Music) both share
// it; Spotify plays in its own app. The category *options* decide whether we
// interrupt other apps — the iOS analog of Android's `handleAudioFocus` flag.
//
// Ported from Android's external-playback survival (`PlaybackController` /
// `PlaybackService`, docs/agents/playback-and-handlers.md "External Playback Background Survival"):
//   • Local playback → `.playback`, no options: we ARE the audio, ducking
//     others is correct.
//   • External playback (Spotify / Apple Music) → `.playback` + `.mixWithOthers`
//     (== `handleAudioFocus = false`) PLUS a silent keepalive loop, so the app
//     keeps producing (silent) audio and iOS doesn't suspend it in the
//     background — without interrupting the real audio.

enum IosAudioSession {
    /// Own the session for OUR AVPlayer audio (non-mixable). Resets from any
    /// prior mixable "external" mode.
    static func configureForLocal() { apply(options: []) }

    /// **Apple Music → mixable `.playback` (`.mixWithOthers`).** AM needs the
    /// silent keepalive to stay alive in the background (it renders out of
    /// process, so iOS otherwise suspends us and auto-advance freezes) — but our
    /// keepalive `AVAudioEngine` and `ApplicationMusicPlayer` then share ONE
    /// process session. On a NON-mixable session those two fight and AM stutters
    /// ~once a second (confirmed on-device with a SINGLE keepalive, #322).
    /// `.mixWithOthers` makes our engine register as SECONDARY so it no longer
    /// fights AM — the same config Spotify uses. Cost: MusicKit force-resets the
    /// session (options 1→0) once on the first background, briefly dropping the
    /// track — a one-time hiccup, far better than a per-second stutter. Order
    /// matters: configure mixable BEFORE `keepAlive.start()` so the engine comes
    /// up secondary.
    static func configureForAppleMusic() { apply(options: [.mixWithOthers]) }

    /// **Spotify → mixable `.playback`.** Spotify plays in its OWN app, so our
    /// (silent-keepalive) session must NOT interrupt it — `.mixWithOthers` is the
    /// iOS analog of Android's `handleAudioFocus = false`. This is also what stops
    /// Spotify dropping out when Parachord returns to the foreground.
    static func configureForSpotify() { apply(options: [.mixWithOthers]) }

    /// **SoundCloud's widget → mixable `.playback`**, as Apple Music: WebKit
    /// renders the widget's audio out of process, so the app needs the silent
    /// keepalive to stay alive in the background, and the keepalive must not
    /// fight the real audio (#495).
    static func configureForSoundCloud() { apply(options: [.mixWithOthers]) }

    private static func apply(options: AVAudioSession.CategoryOptions) {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .default, options: options)
            try session.setActive(true)
        } catch {
            // Non-fatal — leave the prior session config in place.
        }
    }

    static func deactivate() {
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        } catch {
            // Non-fatal — often "session still in use" during a fast handoff.
        }
    }
}

/// Silent-audio keepalive for EXTERNAL playback (#322) — the iOS port of
/// Android's `res/raw/silence.wav` loop (+ its partial WakeLock / WiFi lock).
/// When Spotify / Apple Music is the source, Parachord produces no audio
/// itself, so iOS would suspend the app in the background — freezing its
/// polling / auto-advance and (for `ApplicationMusicPlayer`, whose controller
/// is our process) pausing the music. A looped SILENT buffer at volume 0 keeps
/// `UIBackgroundModes: audio` satisfied so the app stays alive; iOS grants an
/// actively-playing app both CPU and network in the background, so there's no
/// separate wakelock/wifi-lock to port. The session is `.mixWithOthers` for
/// Spotify so the silence never interrupts the real audio.
///
/// **Resilience is the load-bearing part for background AUTO-ADVANCE.** Unlike
/// Android's FGS + wakelock (inherently persistent), an `AVAudioEngine` is
/// stopped by the system on audio-route / configuration changes (and after
/// interruptions). If it isn't restarted the app is suspended the moment the
/// screen locks and the poll loop dies — so the current track keeps playing (in
/// Spotify's app) but never advances. So this observes
/// `AVAudioEngineConfigurationChange` and re-arms itself, and the coordinator
/// re-arms it after interruptions (`resumeActiveEngine`). The buffer is
/// generated in code — no bundled asset to register in the Xcode project.
final class IosExternalKeepAlive {
    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 2)
    private var running = false
    private var graphBuilt = false
    private var configObserver: NSObjectProtocol?

    deinit {
        if let o = configObserver { NotificationCenter.default.removeObserver(o) }
    }

    /// Start the silent loop and keep it alive across route/config changes.
    /// Idempotent — a no-op if already running (use `restart()` to force).
    func start() {
        guard !running else { return }
        running = true
        buildGraphIfNeeded()
        startEngineAndPlay()
        // A route/format change (headphones, AirPlay, Bluetooth) STOPS the
        // engine; restart it so we keep producing (silent) audio and the app
        // stays alive — the durability Android gets from the wakelock. CRITICAL:
        // only restart when the engine has actually STOPPED, and NEVER reconnect
        // a running engine here. Reconnecting a running AVAudioEngine itself
        // posts an AVAudioEngineConfigurationChange, so a reconnect-on-every-
        // notification loops many times a second and thrashes the shared audio
        // route — observed distorting Spotify and wedging the audio daemon until
        // a reboot (#322). Restart-only-when-stopped can't feed itself.
        configObserver = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak self] _ in
            guard let self, self.running, !self.engine.isRunning else { return }
            self.startEngineAndPlay()
        }
    }

    /// Force the engine back to a playing state — used after an audio-session
    /// interruption, where the engine is stopped but `running` is still true.
    /// No-op if it's already running (never restart a healthy engine).
    func restart() {
        guard running else { start(); return }
        guard !engine.isRunning else { return }
        startEngineAndPlay()
    }

    /// Attach + connect the silent node ONCE. Connecting only ever happens here,
    /// on a stopped engine — never on the config-change path (see `start`).
    private func buildGraphIfNeeded() {
        guard !graphBuilt, let format else { return }
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        node.volume = 0
        graphBuilt = true
    }

    /// Start the engine and (re)schedule the looping silent buffer. Does NOT
    /// reconnect the graph — safe to call after the engine stops.
    private func startEngineAndPlay() {
        guard let format, let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 44_100) else {
            return
        }
        buffer.frameLength = buffer.frameCapacity   // zero-filled == silence
        do {
            if !engine.isRunning { try engine.start() }
            if !node.isPlaying {
                node.scheduleBuffer(buffer, at: nil, options: [.loops], completionHandler: nil)
                node.play()
            }
        } catch {
            // Non-fatal — the config-change observer re-attempts on the next change.
        }
    }

    /// Stop the silent loop. Idempotent.
    func stop() {
        guard running else { return }
        running = false
        if let o = configObserver {
            NotificationCenter.default.removeObserver(o)
            configObserver = nil
        }
        node.stop()
        engine.stop()
    }
}

/// Observes audio-session interruptions and resumes the active engine when an
/// interruption ends with `.shouldResume` (e.g. after a phone call), so external
/// playback recovers instead of staying silent (#322).
///
/// Not actor-isolated so the coordinator can construct it in its synchronous
/// init; the observer fires on `.main`, so the `onShouldResume` hand-off is
/// main-thread-safe.
final class IosAudioSessionMonitor {
    private var tokens: [NSObjectProtocol] = []
    /// Invoked on interruption-ended-with-shouldResume. The coordinator resumes
    /// whichever engine is active.
    var onShouldResume: (() -> Void)?

    init() {
        let nc = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        tokens.append(nc.addObserver(forName: AVAudioSession.interruptionNotification, object: session, queue: .main) { [weak self] note in
            self?.handleInterruption(note)
        })
    }

    deinit { tokens.forEach { NotificationCenter.default.removeObserver($0) } }

    private func handleInterruption(_ note: Notification) {
        guard let info = note.userInfo,
              let raw = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        switch type {
        case .began:
            break
        case .ended:
            let optsRaw = (info[AVAudioSessionInterruptionOptionKey] as? UInt) ?? 0
            let shouldResume = AVAudioSession.InterruptionOptions(rawValue: optsRaw).contains(.shouldResume)
            if shouldResume { onShouldResume?() }
        @unknown default:
            break
        }
    }
}

// MARK: - Spotify Connect (phase 4.8)
//
// iOS Spotify playback uses the Web API (Spotify Connect over HTTP),
// NOT the Spotify iOS SDK — exactly the architecture decision Android
// made. The HTTP surface (getDevices / transferPlayback / startPlayback
// / pause / seek / volume / getPlaybackState) ALREADY LIVES in the
// shared `SpotifyClient` and is reused unchanged. The only genuinely
// iOS-specific piece is the device-wake strategy, because Android's
// media-button broadcast to `com.spotify.music` has no iOS equivalent.
//
// ## Wake strategy
//
// Android wakes Spotify two ways (invisible media-button broadcast,
// then a launch-intent fallback). iOS app sandboxing blocks targeted
// media-key broadcasts entirely, so iOS has ONE path: the `spotify://`
// universal/scheme deep link via `UIApplication.open`. It briefly
// foregrounds Spotify (less invisible than Android's broadcast) but is
// the same fallback Android already uses when the broadcast fails on a
// killed Spotify. `canWakeSpotify` (canOpenURL) reports whether the
// Spotify app is installed at all.
//
// ## Verification status
//
// `canWakeSpotify` is verifiable: in the simulator Spotify isn't
// installed so it reports false; on a device with Spotify it reports
// true and `wakeSpotify()` foregrounds it. The actual play flow
// (ensureDevice → pickDevice → startPlayback via the shared
// SpotifyClient) needs an OAuth access token (phase 4.9) AND a Spotify
// Premium account, neither suppliable headlessly. The orchestration
// logic is platform-agnostic and largely already in the shared layer;
// this class is the thin iOS shim that adds wake + ties it together.

@MainActor
@Observable
final class IosSpotifyConnect {

    /// The Spotify app's URL scheme. `canOpenURL` requires it be listed
    /// in `LSApplicationQueriesSchemes` (Info.plist) to return true on a
    /// device where Spotify is installed.
    private static let spotifyScheme = "spotify://"

    var spotifyInstalled: Bool = false
    var lastAction: String?

    /// Whether the Connect session is currently playing. Tracked optimistically
    /// (set on play/resume/pause) so the mini-player play/pause glyph reflects
    /// Connect state WITHOUT a per-500ms `getPlaybackState` poll (that ungated
    /// poll is exactly the kind of traffic that re-arms Spotify's rate limit).
    var isPlaying: Bool = false

    /// True when a Spotify OAuth token is present (mirrors the shared
    /// `getSpotifyConnectedFlow()`). Drives `canPlay` so the PlaybackRouter
    /// only routes to Spotify once auth is wired.
    private(set) var connected: Bool = false

    @ObservationIgnored
    private let connectWatcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
    @ObservationIgnored
    private var connectSubscription: Shared.Cancellable?

    // Spotify Connect device-resolution state (mirrors Android
    // SpotifyPlaybackHandler). Plumbing — not observable UI state.
    @ObservationIgnored private var deviceVerified = false
    @ObservationIgnored private var lastResolvedLocalId: String?
    /// Whether `lastResolvedLocalId` is this phone's own Spotify device (not a
    /// remote one). In the car only the phone's device is used, so the warm
    /// path is taken only when this is true.
    @ObservationIgnored private var lastResolvedIsLocal = false
    /// Synthetic "this device" id persisted as the preferred device — the real
    /// id changes between Spotify sessions, so we persist this token instead.
    static let localDeviceId = "__local_device__"

    /// Non-nil while the device picker should be shown. Observed by the root
    /// view's `.sheet`. Mirrors Android's `devicePickerRequest` StateFlow.
    var pickerRequest: SpotifyPickerRequest?
    /// Bridges the async `play()` flow to the user's picker choice — the Swift
    /// analogue of Android's `CompletableDeferred<SpDevice?>`.
    @ObservationIgnored private var pickerContinuation: CheckedContinuation<SpDevice?, Never>?

    init() {
        // Observe token presence; held for the lifetime of this object so the
        // FlowWatcher + Cancellable aren't deallocated mid-collection.
        connectSubscription = connectWatcher.watch(
            flow: IosContainer.companion.shared.getSpotifyConnectedFlow()
        ) { [weak self] value in
            self?.connected = (value as? Bool) ?? ((value as? KotlinBoolean)?.boolValue ?? false)
        }
    }

    func refreshInstalled() {
        guard let url = URL(string: Self.spotifyScheme) else {
            spotifyInstalled = false
            return
        }
        spotifyInstalled = UIApplication.shared.canOpenURL(url)
    }

    /// Wake Spotify by foregrounding it via the `spotify://` deep link.
    /// The iOS equivalent of Android's media-button broadcast → launch
    /// intent fallback. After this, the shared SpotifyClient's
    /// getDevices() should report Spotify's local device as available
    /// for a Connect transfer.
    func wakeSpotify() {
        guard let url = URL(string: Self.spotifyScheme) else { return }
        UIApplication.shared.open(url, options: [:]) { [weak self] success in
            Task { @MainActor in
                self?.lastAction = success
                    ? "Opened spotify:// (Spotify foregrounded)"
                    : "Couldn't open spotify:// (app not installed)"
            }
        }
    }

    /// Wake Spotify by opening the TRACK deep link (`spotify:track:<id>`)
    /// instead of bare `spotify://`, so Spotify lands on the right track while
    /// it registers as a Connect device (avoiding a wrong-track auto-resume
    /// flash). Playback itself is then started via the Web API once the device
    /// appears. Falls back to the bare scheme if `trackUri` isn't a valid URL.
    func wakeSpotifyPlaying(_ trackUri: String) {
        guard let url = URL(string: trackUri) else { wakeSpotify(); return }
        UIApplication.shared.open(url, options: [:]) { [weak self] success in
            Task { @MainActor in
                self?.lastAction = success
                    ? "Opened \(trackUri) (testing autoplay)"
                    : "Couldn't open Spotify (app not installed)"
            }
        }
    }

    /// Whether Spotify playback can currently run. True once a Spotify OAuth
    /// token is present (observed from `getSpotifyConnectedFlow()`). The
    /// PlaybackRouter gates on this and falls through to the next source when
    /// false.
    var canPlay: Bool { connected }

    /// Start Spotify Connect playback on the device Parachord is running on
    /// (this iPad/iPhone), mirroring Android's `SpotifyPlaybackHandler`
    /// (docs/agents/playback-and-handlers.md "Spotify Connect — Device Wake & Playback"):
    ///
    /// 1. **Warm path** — a cached resolved local device still in the list →
    ///    `startPlayback` directly.
    /// 2. **Prefer the LOCAL device** — this device's own Spotify entry (by
    ///    name / Tablet|Smartphone type), NEVER an active *remote* (a phantom
    ///    Bedroom-TV / a just-closed desktop the API still lists). That phantom
    ///    pickup was the "succeeds into the void / nothing plays" bug.
    /// 3. **Resolve local** — if this device's Spotify isn't registered yet,
    ///    wake it (`spotify://` — iOS's only wake; no invisible broadcast) and
    ///    poll until it appears (cold launch ~15-20s), pausing once so Spotify
    ///    doesn't auto-resume its own last track.
    /// 4. `startPlayback` with `device_id` (no separate transfer — it activates
    ///    an inactive device). Single 502 retry.
    ///
    /// Returns `false` when no local device can be established → `PlaybackRouter`
    /// falls through to the next source in the user's resolver order, instead of
    /// "succeeding" onto a phantom remote.
    ///
    /// **In the car** (`CarPlaySession.shared.isConnected`): no picker, no
    /// saved device, no wake. Only the phone's own Spotify device, already
    /// listed, is used; otherwise this returns `false` at once.
    @MainActor
    /// Where the next play starts, in ms (a resumed track, #657): sent as
    /// `position_ms`, so Spotify starts there. Used by one play.
    private var startMs: Int64 = 0

    /// The Spotify track id of the last play asked for (`spotify:track:<id>`),
    /// to recognise our track resumed outside Parachord (#666).
    @ObservationIgnored private(set) var playingTrackId: String?

    func play(uri: String, startAtSec: Double = 0) async -> Bool {
        startMs = startAtSec > 0 ? Int64(startAtSec * 1000) : 0
        playingTrackId = uri.split(separator: ":").last.map(String.init)
        let client = IosContainer.companion.shared.spotifyClient
        let settings = IosContainer.companion.shared.settingsStore

        // 0. Honor the shared rate-limit cooldown BEFORE any Connect call.
        // The device/playback endpoints are ungated (they must work during
        // normal playback), so without this guard the play flow would flood
        // getDevices/startPlayback at a rate-limited account — keeping
        // Spotify's rolling abuse window hot and re-arming the cooldown so it
        // never clears. Android rule: never make ungated Spotify calls during
        // an abuse window. Return false → PlaybackRouter falls through.
        let cooldownMs = client.rateLimitRemainingMs()
        if cooldownMs > 0 {
            lastAction = "Spotify rate-limited — try again in ~\(Int(cooldownMs) / 1000)s"
            return false
        }

        // 1. Warm path — fire startPlayback DIRECTLY at the cached local device
        //    id, with NO getDevices() gate. A Spotify device that just finished a
        //    track drops out of GET /me/player/devices (that endpoint only lists
        //    ACTIVE sessions), so gating on presence made auto-transition between
        //    songs miss the warm path and fall to the cold path — which wakes /
        //    foregrounds Spotify on almost every track (#283). Manual skip didn't
        //    hit it because the previous track is still actively playing, so the
        //    device is still listed. Connect's startPlayback re-activates an
        //    idle-but-present device silently; only a genuinely stale id (Spotify
        //    restarted) fails → we clear + fall through to the cold resolve.
        //    Mirrors Android's "fire startPlayback directly without any device
        //    fetch" warm-path optimization.
        // In the car (CarPlaySession): only this phone's own Spotify device is
        // used, so a remembered remote device isn't fired at.
        let inCar = CarPlaySession.shared.isConnected
        if deviceVerified, let warmId = lastResolvedLocalId, !inCar || lastResolvedIsLocal {
            if await startPlayback(client, uri: uri, deviceId: warmId) {
                return true
            }
            lastResolvedLocalId = nil
            lastResolvedIsLocal = false
            deviceVerified = false
        }

        var target: SpDevice?
        if inCar {
            // 2a. In the car: no picker, no saved device, no wake that opens
            //     the Spotify app (the driver isn't looking at the phone, and a
            //     locked phone can't switch apps). Only the phone's own
            //     Spotify device, if it's already listed; else fail at once so
            //     the next source plays.
            target = await resolveLocalDevice(client, playUri: uri)
            if target == nil {
                lastAction = "Spotify isn't running on this phone"
                return false
            }
        } else {
            // 2b. Resolve the target device (Android `pickDevice` parity).
            //    - preferred == "This device"  → wake this device.
            //    - preferred remote present     → control it silently.
            //    - stale preference             → clear, fall through.
            //    - no live device at all        → wake this device (only option).
            //    - otherwise (ambiguous)        → ASK via the picker; remember the
            //      choice (LOCAL token for this-device, real id for a remote).
            let preferred = (try? await settings.getPreferredSpotifyDeviceId()) ?? nil
            let usable = ((try? await client.getDevices())?.devices ?? []).filter { !$0.isRestricted }

            if preferred == Self.localDeviceId {
                target = await resolveLocalDevice(client, playUri: uri)
            } else if let pid = preferred, let match = usable.first(where: { $0.id == pid }) {
                target = match
            } else {
                if let pid = preferred, !pid.isEmpty {
                    try? await settings.clearPreferredSpotifyDeviceId() // stale
                }
                if usable.isEmpty {
                    target = await resolveLocalDevice(client, playUri: uri)
                } else {
                    // Offer the live devices plus a synthetic "This device".
                    guard let chosen = await presentPicker(usable + [localDeviceEntry()]) else {
                        lastAction = "Playback cancelled"
                        return false
                    }
                    try? await settings.setPreferredSpotifyDeviceId(deviceId: chooseStableId(chosen))
                    target = isLocalPlaceholder(chosen) ? await resolveLocalDevice(client, playUri: uri) : chosen
                }
            }
        }

        guard let dev = target else {
            lastAction = "Couldn't find a Spotify device. Open Spotify and try again."
            return false
        }

        // 4. Play. (We're on the COLD path here — the warm path returns
        // early on success — so deviceVerified is currently false.)
        let ok = await startPlayback(client, uri: uri, deviceId: dev.id)
        if ok {
            // Quick verification on cold devices only (2 polls × 500ms),
            // mirroring Android's verifyPlaybackStarted. Optimistic: if it
            // can't confirm, proceed anyway (the device accepted the call).
            if !deviceVerified {
                let verified = await verifyPlaybackStarted(client)
                if !verified { lastAction = "Spotify playback started (unverified)" }
            }
            deviceVerified = true
            lastResolvedLocalId = dev.id
            // From the device itself, not the path that found it: the
            // post-wake poll can accept any phone/tablet, which the car
            // mustn't fire at.
            lastResolvedIsLocal = isLocalRealDevice(dev)
            // Sticky default (parity with Android): persist the SYNTHETIC
            // localDeviceId, never the real id (it changes between Spotify
            // sessions). Only when no preference is already set, and not from
            // the car, whose device choice is forced rather than the person's.
            let existing = (try? await settings.getPreferredSpotifyDeviceId()) ?? nil
            if existing == nil && !inCar {
                try? await settings.setPreferredSpotifyDeviceId(deviceId: Self.localDeviceId)
            }
        }
        return ok
    }

    /// Synthetic "This device" entry injected into the picker (Android's
    /// `localDeviceEntry`). Picking it routes through `resolveLocalDevice`
    /// (wake this device's Spotify).
    private func localDeviceEntry() -> SpDevice {
        let isPad = UIDevice.current.userInterfaceIdiom == .pad
        return SpDevice(
            id: Self.localDeviceId,
            name: UIDevice.current.name,
            isActive: false,
            isRestricted: false,
            type: isPad ? "Tablet" : "Smartphone",
            volumePercent: nil
        )
    }

    private func isLocalPlaceholder(_ device: SpDevice) -> Bool { device.id == Self.localDeviceId }

    /// Persist LOCAL_DEVICE_ID for this device (synthetic OR a matched local
    /// smartphone) — its real id rotates between Spotify sessions; remotes keep
    /// their real id. Mirrors Android `chooseStableId`.
    private func chooseStableId(_ chosen: SpDevice) -> String {
        (isLocalPlaceholder(chosen) || isLocalRealDevice(chosen)) ? Self.localDeviceId : chosen.id
    }

    /// Present the device picker and await the user's choice (or nil on
    /// cancel) — the Swift analogue of Android's `CompletableDeferred.await()`.
    private func presentPicker(_ devices: [SpDevice]) async -> SpDevice? {
        pickerContinuation?.resume(returning: nil) // cancel any stale picker
        pickerContinuation = nil
        return await withCheckedContinuation { cont in
            pickerContinuation = cont
            pickerRequest = SpotifyPickerRequest(devices: devices)
        }
    }

    /// Called by the picker sheet when the user taps a device (or nil to
    /// cancel / dismiss). Mirrors Android's `onDevicePicked`. Idempotent.
    func onDevicePicked(_ device: SpDevice?) {
        pickerRequest = nil
        let cont = pickerContinuation
        pickerContinuation = nil
        cont?.resume(returning: device)
    }

    /// Pause the active Connect session via the Web API (PUT /me/player/pause).
    /// Used by the mini-player / Now Playing play-pause toggle when Spotify is
    /// the active engine. Optimistically flips `isPlaying` so the glyph updates
    /// immediately; reverts if the call fails.
    @MainActor
    func pause() async {
        isPlaying = false
        let resp = try? await IosContainer.companion.shared.spotifyClient.pausePlayback()
        if let code = resp?.status.value, !(200...204).contains(Int(code)) {
            isPlaying = true // couldn't pause — restore glyph to reality
        }
    }

    /// Resume the active Connect session (PUT /me/player/play with no body).
    @MainActor
    func resume() async {
        isPlaying = true
        let resp = try? await IosContainer.companion.shared.spotifyClient.resumePlayback()
        if let code = resp?.status.value, !(200...204).contains(Int(code)) {
            isPlaying = false
        }
    }

    /// Authoritative Web-API playback snapshot for the slow scrubber +
    /// auto-advance poll (position/duration in SECONDS). Returns nil on 204
    /// (no active device) / error. Callers must skip this during a rate-limit
    /// cooldown — check `rateLimitRemainingMs()` first (NOT a 500ms poll; this
    /// is the ungated endpoint that re-arms the limit if hammered).
    @MainActor
    func fetchPlaybackState() async -> SpotifyPlaybackSnapshot? {
        guard let s = (try? await IosContainer.companion.shared.spotifyClient.getPlaybackStateOrNull()) ?? nil else {
            return nil
        }
        return SpotifyPlaybackSnapshot(
            positionSec: (s.progressMs?.doubleValue ?? 0) / 1000.0,
            durationSec: (s.item?.durationMs?.doubleValue ?? 0) / 1000.0,
            isPlaying: s.isPlaying,
            itemId: s.item?.id,
            linkedFromId: s.item?.linkedFrom?.id
        )
    }

    /// Seek the Connect session to `toSec` (Web API PUT /me/player/seek).
    @MainActor
    func seek(toSec: Double) async {
        _ = try? await IosContainer.companion.shared.spotifyClient.seekPlayback(positionMs: Int64(max(0, toSec) * 1000))
    }

    /// User-initiated device re-pick (the Connect "speaker" affordance).
    /// Fetches live devices, shows the picker (live devices + "This device"),
    /// persists the choice, and clears the warm-path cache so the NEXT play
    /// targets it. Lets the user escape a remembered device (e.g. switch from
    /// "This device", which must foreground Spotify, to a Mac that plays
    /// silently). Does not start playback itself.
    @MainActor
    func chooseDevice() async {
        let client = IosContainer.companion.shared.spotifyClient
        let settings = IosContainer.companion.shared.settingsStore
        if client.rateLimitRemainingMs() > 0 {
            lastAction = "Spotify rate-limited — try again shortly"
            return
        }
        let usable = ((try? await client.getDevices())?.devices ?? []).filter { !$0.isRestricted }
        guard let chosen = await presentPicker(usable + [localDeviceEntry()]) else { return }
        try? await settings.setPreferredSpotifyDeviceId(deviceId: chooseStableId(chosen))
        deviceVerified = false
        lastResolvedLocalId = nil
        lastResolvedIsLocal = false
        lastAction = isLocalPlaceholder(chosen) ? "Spotify target: This device" : "Spotify target: \(chosen.name)"
    }

    /// Wake this device's Spotify and poll until its own Connect device
    /// registers. Always wakes — remote devices appear in the API without the
    /// LOCAL Spotify running, so finding *a* device isn't enough (mirrors
    /// Android `resolveLocalDevice`). iOS wake = foreground `spotify://`.
    @MainActor
    private func resolveLocalDevice(_ client: SpotifyClient, playUri: String) async -> SpDevice? {
        // FAST PATH (#232): if THIS device's Spotify is ALREADY a live Connect
        // device, use it directly and NEVER foreground Spotify. iOS wake =
        // foregrounding the Spotify app; the warm path in play() misses whenever
        // `deviceVerified` was reset (Spotify briefly dropped from the device
        // list between tracks), and without this guard every such play fell
        // straight to wakeSpotifyPlaying — the "opens Spotify on virtually every
        // track" bug. Match the LOCAL device by name (isLocalRealDevice), never a
        // generic remote phone/tablet (a remote registers without local Spotify
        // running, so finding *a* device isn't enough — see the poll fallback).
        if client.rateLimitRemainingMs() == 0 {
            let live = ((try? await client.getDevices())?.devices ?? []).filter { !$0.isRestricted }
            if let local = live.first(where: { isLocalRealDevice($0) }) { return local }
        }
        // In the car, never wake: it opens the Spotify app on a phone the
        // driver isn't looking at (and a locked phone can't). Not listed = fail.
        if CarPlaySession.shared.isConnected { return nil }

        // Poll at 1s (not 300ms) so a cold play makes ~18 getDevices calls over
        // ~18s instead of 66 — those ungated /v1/me/player/devices calls add up
        // fast and contribute to Spotify's shared-key abuse window. 1s
        // granularity is plenty for device discovery.
        let pollIntervalNs: UInt64 = 1_000_000_000
        let maxPolls = 18 // ~18s at 1s (Spotify cold-launches in ~15-20s)

        // CRITICAL: waking Spotify foregrounds it, which BACKGROUNDS Parachord —
        // and iOS suspends a backgrounded app within a few seconds, freezing
        // this poll loop so the device never registers. A background-task
        // assertion buys ~30s of continued execution so the wake completes.
        let bgTask = UIApplication.shared.beginBackgroundTask(withName: "spotify-device-wake")
        defer { if bgTask != .invalid { UIApplication.shared.endBackgroundTask(bgTask) } }

        // Wake Spotify by opening the TRACK deep link (spotify:track:<id>),
        // which sends Spotify straight to the right track — so we no longer need
        // the old wrong-track-auto-resume pause. Cold first-play still
        // foregrounds Spotify (iOS has no invisible wake; the SDK's
        // authorizeAndPlayURI would foreground it too), but the background-task
        // assertion above lets this poll complete so the device registers and
        // the Web API startPlayback (below) plays it reliably; subsequent plays
        // hit the warm path silently. Verified on-device 2026-06-08.
        wakeSpotifyPlaying(playUri)
        try? await Task.sleep(nanoseconds: 1_500_000_000) // let Spotify start

        for _ in 0..<maxPolls {
            // Bail early if a 429 lands mid-wait — keep parity with the
            // cooldown guard in play() and stop hammering during a window.
            if client.rateLimitRemainingMs() > 0 { return nil }
            let usable = ((try? await client.getDevices())?.devices ?? []).filter { !$0.isRestricted }
            if let local = usable.first(where: { isLocalRealDevice($0) })
                ?? usable.first(where: { isTabletOrPhone($0) }) {
                return local
            }
            try? await Task.sleep(nanoseconds: pollIntervalNs)
        }
        return nil
    }

    /// `startPlayback` with a single 502 retry. True on 2xx (204 = success).
    @MainActor
    private func startPlayback(_ client: SpotifyClient, uri: String, deviceId: String) async -> Bool {
        // The track's album + an offset, not a bare `uris` play: Spotify's
        // Android app plays nothing for the bare form (shared
        // `SpotifyPlayRequests`, the same request Android sends).
        let body = (try? await IosContainer.companion.shared.spotifyPlayRequest(trackUri: uri, startMs: startMs))
            ?? SpPlaybackRequest(uris: [uri], contextUri: nil, offset: nil, positionMs: startMs > 0 ? KotlinLong(value: startMs) : nil)
        func attempt() async -> Int {
            do {
                let resp = try await client.startPlayback(
                    body: body,
                    deviceId: deviceId
                )
                return Int(resp.status.value)
            } catch {
                lastAction = "Spotify play error: \(error.localizedDescription)"
                return -1
            }
        }
        var status = await attempt()
        // Retry transient failures before giving up: a 502, or -1 (a thrown Ktor
        // network error — common when the screen is LOCKED and the network stack
        // churns, seen as `nw_protocol …udp` noise). The device is still valid, so
        // a brief retry usually succeeds. Critically we must NOT fall through to
        // the cold wake path on a transient blip: cold wake foregrounds Spotify,
        // which CAN'T happen while locked, so a warm auto-advance would stall
        // (#322). 3 × 0.8s ≈ 2.4s covers a lock-time network hiccup.
        var retries = 0
        while (status == 502 || status < 0) && retries < 3 {
            try? await Task.sleep(nanoseconds: 800_000_000)
            retries += 1
            status = await attempt()
        }
        switch status {
        case 200...204:
            lastAction = "Spotify playback started"
            isPlaying = true
            return true
        case 403: lastAction = "Spotify Premium required"; return false
        case 429: lastAction = "Spotify rate-limited"; return false
        default:
            if status >= 0 { lastAction = "Spotify play failed (status \(status))" }
            return false
        }
    }

    /// Quick confirmation that playback actually started on a freshly-resolved
    /// (cold) device — 2 polls × 500ms via the typed playback-state endpoint,
    /// mirroring Android's `verifyPlaybackStarted`. Optimistic: returns false
    /// if it can't confirm within 1s, and the caller proceeds anyway.
    @MainActor
    private func verifyPlaybackStarted(_ client: SpotifyClient) async -> Bool {
        for _ in 0..<2 {
            try? await Task.sleep(nanoseconds: 500_000_000)
            if let state = try? await client.getPlaybackStateOrNull(), state.isPlaying {
                return true
            }
        }
        return false
    }

    /// True when [device] is THIS device's own Spotify entry — matched by name
    /// (Spotify registers the device's user-set name; `UIDevice.current.name`)
    /// AND a handheld/tablet type. iOS has no `Build.MODEL`; the name is the
    /// reliable signal. `resolveLocalDevice` falls back to the type alone.
    private func isLocalRealDevice(_ device: SpDevice) -> Bool {
        let myName = UIDevice.current.name.lowercased()
        guard !myName.isEmpty else { return false }
        let devName = device.name.lowercased()
        return (devName.contains(myName) || myName.contains(devName)) && isTabletOrPhone(device)
    }

    /// A handheld/tablet device type — plausibly THIS device, not a remote
    /// Computer / TV / Speaker phantom.
    private func isTabletOrPhone(_ device: SpDevice) -> Bool {
        device.type == "Smartphone" || device.type == "Tablet"
    }
}

// MARK: - Spotify device picker (Android SpotifyDevicePickerDialog parity)

/// Identifiable wrapper so the root view can drive a `.sheet(item:)`.
struct SpotifyPickerRequest: Identifiable {
    let id = UUID()
    let devices: [SpDevice]
}

/// Authoritative Connect playback snapshot (seconds) for the scrubber +
/// auto-advance poll.
struct SpotifyPlaybackSnapshot {
    let positionSec: Double
    let durationSec: Double
    let isPlaying: Bool
    /// The track Spotify reports, and the one it was relinked from.
    let itemId: String?
    let linkedFromId: String?
}

/// "Choose Spotify Device" sheet — mirrors Android's `SpotifyDevicePickerDialog`
/// (type emoji, name, "This device" label, active badge). Shown when there are
/// live Connect devices but no remembered preference; the choice is persisted.
struct SpotifyDevicePickerSheet: View {
    let request: SpotifyPickerRequest
    let onPick: (SpDevice?) -> Void

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(request.devices, id: \.id) { device in
                        Button { onPick(device) } label: { row(device) }
                            .buttonStyle(.plain)
                    }
                } header: {
                    Text("Where would you like to play?")
                } footer: {
                    // #285: set expectations for the "This device" cold-launch —
                    // Spotify has to come to the foreground once to start, then
                    // the rest of the queue plays silently via Connect.
                    Text("Choosing “This device” opens Spotify once to start playback — then come back to Parachord to keep listening. The rest of your queue plays without leaving the app.")
                }
            }
            .navigationTitle("Choose Spotify Device")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { onPick(nil) }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    @ViewBuilder
    private func row(_ device: SpDevice) -> some View {
        let isLocal = device.id == IosSpotifyConnect.localDeviceId
        HStack(spacing: 12) {
            Text(Self.emoji(device.type)).font(.title3)
            VStack(alignment: .leading, spacing: 2) {
                Text(isLocal ? "This device" : device.name)
                    .font(.body).foregroundStyle(.primary).lineLimit(1)
                if isLocal {
                    Text(device.name).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                } else if let vol = device.volumePercent {
                    Text("Volume \(vol)%").font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
            if device.isActive {
                Text("Active").font(.caption2)
                    .foregroundStyle(Color(red: 0.49, green: 0.23, blue: 0.93))
            }
        }
        .contentShape(Rectangle())
        .padding(.vertical, 4)
    }

    /// Type → emoji, matching Android's `deviceTypeEmoji`.
    private static func emoji(_ type: String) -> String {
        switch type {
        case "Computer": return "💻"
        case "Smartphone": return "📱"
        case "Tablet": return "📱"
        case "Speaker": return "🔊"
        case "TV", "CastVideo": return "📺"
        case "CastAudio": return "🔊"
        case "GameConsole": return "🎮"
        case "AVR": return "🎵"
        default: return "🎶"
        }
    }
}

// MARK: - OAuth (phase 4.9)
//
// PKCE + state OAuth via `ASWebAuthenticationSession`, the iOS analogue
// of Android's Chrome-Custom-Tabs `OAuthManager`. ASWebAuthenticationSession
// is strictly nicer than the Android flow: it presents an ephemeral
// in-app Safari sheet, intercepts the `parachord://` redirect itself
// (no dedicated RedirectUriReceiverActivity / intent-filter dance), and
// hands the callback URL straight back to a completion handler.
//
// ## Verification status
//
// Compiles and the session can be constructed/launched, but a full
// round-trip needs things that can't be supplied headlessly:
//   - A real `client_id` (Android sources these from BuildConfig /
//     AppConfig; the iOS app will read them from the same shared
//     `AppConfig` once wired through). The placeholder below makes the
//     authorize page render Spotify's "invalid client" rather than a
//     real consent screen.
//   - The redirect URI (`parachord://auth/callback/spotify`) registered
//     in the Spotify dashboard.
//   - An interactive login.
//
// So this is reusable infrastructure: the PKCE generation, state CSRF
// param, URL building, session presentation, and callback parsing are
// all correct and match Android's `OAuthManager` byte-for-byte on the
// wire. Token exchange (the POST to /api/token) routes through the
// shared HTTP layer and isn't reimplemented here.

struct OAuthConfig {
    let service: String
    let authorizeURL: String
    let clientId: String
    let scopes: [String]
    /// Custom-scheme redirect. ASWebAuthenticationSession matches on the
    /// scheme (`parachord`) and returns the full URL.
    let redirectURI: String
    let callbackScheme: String

    /// Spotify config — scopes match Android's OAuthManager exactly so
    /// a token minted on either platform grants the same access.
    static func spotify(clientId: String) -> OAuthConfig {
        OAuthConfig(
            service: "spotify",
            authorizeURL: "https://accounts.spotify.com/authorize",
            clientId: clientId,
            scopes: [
                "user-read-playback-state",
                "user-modify-playback-state",
                "user-read-private",
                "user-library-read",
                "user-library-modify",
                "user-follow-read",
                "user-follow-modify",
                "playlist-read-private",
                "playlist-read-collaborative",
                "playlist-modify-public",
                "playlist-modify-private",
            ],
            redirectURI: "parachord://auth/callback/spotify",
            callbackScheme: "parachord"
        )
    }

    /// SoundCloud OAuth 2.1 (PKCE + state) — same endpoint and redirect as
    /// Android's `OAuthManager.launchSoundCloudAuth`: desktop's
    /// http://127.0.0.1:8888/callback/soundcloud, where the app's loopback
    /// listener (shared `SoundCloudLoopback`) bounces it to parachord://,
    /// which this session catches. SoundCloud takes no scopes.
    static func soundCloud(clientId: String, redirectURI: String) -> OAuthConfig {
        OAuthConfig(
            service: "soundcloud",
            authorizeURL: "https://secure.soundcloud.com/authorize",
            clientId: clientId,
            scopes: [],
            redirectURI: redirectURI,
            callbackScheme: "parachord"
        )
    }
}

struct OAuthResult {
    let code: String
    let codeVerifier: String
    let state: String
}

enum OAuthError: Error, LocalizedError {
    case cancelled
    case stateMismatch
    case missingCode
    case sessionFailed(String)

    var errorDescription: String? {
        switch self {
        case .cancelled: "Authentication cancelled"
        case .stateMismatch: "State mismatch (possible CSRF) — aborted"
        case .missingCode: "No authorization code in callback"
        case .sessionFailed(let m): "Auth session failed: \(m)"
        }
    }
}

@MainActor
final class IosOAuthManager: NSObject, ASWebAuthenticationPresentationContextProviding {

    private var session: ASWebAuthenticationSession?

    /// Run the full PKCE authorize step. Returns the authorization
    /// `code` + the `codeVerifier` (caller exchanges them for tokens
    /// via the shared HTTP layer). Throws on cancel / state mismatch /
    /// missing code. Pass [state] when something must know it before the
    /// browser opens (SoundCloud's loopback listener).
    func authorize(_ config: OAuthConfig, state presetState: String? = nil) async throws -> OAuthResult {
        let verifier = Self.makeCodeVerifier()
        let challenge = Self.codeChallenge(for: verifier)
        let state = presetState ?? Self.makeState()

        var components = URLComponents(string: config.authorizeURL)!
        components.queryItems = [
            URLQueryItem(name: "client_id", value: config.clientId),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "redirect_uri", value: config.redirectURI),
        ]
        if !config.scopes.isEmpty {
            components.queryItems?.append(URLQueryItem(name: "scope", value: config.scopes.joined(separator: " ")))
        }
        components.queryItems? += [
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "code_challenge", value: challenge),
            URLQueryItem(name: "state", value: state),
        ]
        let authURL = components.url!

        let callbackURL: URL = try await withCheckedThrowingContinuation { cont in
            let session = ASWebAuthenticationSession(
                url: authURL,
                callbackURLScheme: config.callbackScheme
            ) { url, error in
                if let error {
                    let nsError = error as NSError
                    if nsError.code == ASWebAuthenticationSessionError.canceledLogin.rawValue {
                        cont.resume(throwing: OAuthError.cancelled)
                    } else {
                        cont.resume(throwing: OAuthError.sessionFailed(error.localizedDescription))
                    }
                    return
                }
                guard let url else {
                    cont.resume(throwing: OAuthError.missingCode)
                    return
                }
                cont.resume(returning: url)
            }
            session.presentationContextProvider = self
            // Ephemeral = don't share cookies with Safari, so each auth
            // starts clean (matches the Custom-Tabs incognito feel).
            session.prefersEphemeralWebBrowserSession = true
            self.session = session
            session.start()
        }

        // Parse + validate the callback.
        let comps = URLComponents(url: callbackURL, resolvingAgainstBaseURL: false)
        let returnedState = comps?.queryItems?.first { $0.name == "state" }?.value
        guard returnedState == state else { throw OAuthError.stateMismatch }
        guard let code = comps?.queryItems?.first(where: { $0.name == "code" })?.value else {
            throw OAuthError.missingCode
        }
        return OAuthResult(code: code, codeVerifier: verifier, state: state)
    }

    /// Last.fm web-auth (NOT OAuth2/PKCE — Last.fm's own flow): open
    /// `last.fm/api/auth/?api_key&cb=`, intercept the `parachord://` redirect,
    /// and return the `token` query param. The caller exchanges it for a
    /// session key via the shared `LastFmClient.getSession` (#193). Mirrors
    /// Android's OAuthManager.launchLastFmAuth + handleLastFmCallback.
    func authorizeLastFm(apiKey: String) async throws -> String {
        var components = URLComponents(string: "https://www.last.fm/api/auth/")!
        components.queryItems = [
            URLQueryItem(name: "api_key", value: apiKey),
            URLQueryItem(name: "cb", value: "parachord://auth/callback/lastfm"),
        ]
        let authURL = components.url!

        let callbackURL: URL = try await withCheckedThrowingContinuation { cont in
            let session = ASWebAuthenticationSession(
                url: authURL,
                callbackURLScheme: "parachord"
            ) { url, error in
                if let error {
                    let nsError = error as NSError
                    if nsError.code == ASWebAuthenticationSessionError.canceledLogin.rawValue {
                        cont.resume(throwing: OAuthError.cancelled)
                    } else {
                        cont.resume(throwing: OAuthError.sessionFailed(error.localizedDescription))
                    }
                    return
                }
                guard let url else { cont.resume(throwing: OAuthError.missingCode); return }
                cont.resume(returning: url)
            }
            session.presentationContextProvider = self
            session.prefersEphemeralWebBrowserSession = true
            self.session = session
            session.start()
        }

        let comps = URLComponents(url: callbackURL, resolvingAgainstBaseURL: false)
        guard let token = comps?.queryItems?.first(where: { $0.name == "token" })?.value else {
            throw OAuthError.missingCode
        }
        return token
    }

    // MARK: ASWebAuthenticationPresentationContextProviding

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        // Grab the active window scene's key window as the presentation
        // anchor.
        let scene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive }
        return scene?.keyWindow ?? ASPresentationAnchor()
    }

    /// Generate a sample PKCE verifier + S256 challenge + state so the
    /// smoke-test card can prove the crypto path (SecRandom → SHA256 →
    /// base64url) works without a real client_id or network round-trip.
    /// Returns (verifier, challenge, state) — the challenge being a
    /// correct base64url(SHA256(verifier)) is the verifiable property.
    static func samplePKCE() -> (verifier: String, challenge: String, state: String) {
        let verifier = makeCodeVerifier()
        return (verifier, codeChallenge(for: verifier), makeState())
    }

    // MARK: PKCE primitives (match Android's OAuthManager)

    /// 64-char high-entropy verifier, RFC 7636 unreserved charset.
    private static func makeCodeVerifier() -> String {
        randomURLSafe(byteCount: 48)
    }

    /// base64url(SHA256(verifier)) — the S256 challenge.
    private static func codeChallenge(for verifier: String) -> String {
        let digest = SHA256.hash(data: Data(verifier.utf8))
        return Data(digest).base64URLEncoded()
    }

    /// 192-bit random state param for CSRF protection (matches Android).
    static func makeState() -> String {
        randomURLSafe(byteCount: 24)
    }

    private static func randomURLSafe(byteCount: Int) -> String {
        var bytes = [UInt8](repeating: 0, count: byteCount)
        _ = SecRandomCopyBytes(kSecRandomDefault, byteCount, &bytes)
        return Data(bytes).base64URLEncoded()
    }
}

private extension Data {
    /// base64url without padding (RFC 4648 §5) — the encoding PKCE and
    /// OAuth state both use.
    func base64URLEncoded() -> String {
        base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}

// `import MusicKit` introduces `MusicKit.Track`, which collides with the
// shared module's `Track` model. Disambiguate every plain `Track` in
// this file to the KMP one. (MusicKit's own Track is never used here —
// we resolve catalog items as `Song`.)
typealias Track = Shared.Track

// MARK: - MusicKit player (phase 4.7)
//
// Native Apple Music playback via the MusicKit framework's
// `ApplicationMusicPlayer.shared`. This is dramatically simpler than
// Android's approach (a hidden WebView hosting MusicKit JS with all
// the WebView-lifecycle / GPU-layer / background-ANR workarounds in
// docs/agents/playback-and-handlers.md) — on iOS, MusicKit is a first-class framework.
//
// ## Verification status
//
// This class compiles and `authorizationStatus` (read-only) works
// with just the `NSAppleMusicUsageDescription` Info.plist string.
// Three things gate ACTUAL catalog playback, none of which can be
// done headlessly:
//   1. The MusicKit *entitlement* — enable via Xcode → Signing &
//      Capabilities → + Capability → MusicKit (adds
//      `com.apple.developer.musickit` + updates the provisioning
//      profile). Deliberately NOT added to the build here because an
//      entitlement the provisioning profile doesn't include breaks
//      code-signing.
//   2. `MusicAuthorization.request()` showing the system prompt and
//      the user granting access.
//   3. An active Apple Music subscription + a signed-in account on the
//      device (the simulator usually has neither).
//
// So `requestAuthorization()` + `play(appleMusicId:)` are written and
// correct, but the smoke-test card only exercises the read-only
// `currentStatus` until the capability is enabled on a real device.

/// Runs a MusicKit call with a time limit, so a start that never answers
/// can't hold a play (and the spinner) forever. MusicKit's calls don't stop
/// when their task is cancelled, so the call keeps running past the limit;
/// `onLate` runs if it then succeeds.
@MainActor
enum MusicKitDeadline {
    struct Expired: Error, CustomStringConvertible {
        let seconds: Double
        var description: String { "no answer within \(Int(seconds)) s" }
    }

    static func run<T>(seconds: Double,
                       onLate: (@MainActor () -> Void)? = nil,
                       _ operation: @escaping @MainActor () async throws -> T) async throws -> T {
        let once = Once()
        return try await withCheckedThrowingContinuation { (cont: CheckedContinuation<T, Error>) in
            let timer = Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                if Task.isCancelled { return }
                if once.claim() { cont.resume(throwing: Expired(seconds: seconds)) }
            }
            Task { @MainActor in
                do {
                    let value = try await operation()
                    timer.cancel()
                    if once.claim() { cont.resume(returning: value) } else { onLate?() }
                } catch {
                    timer.cancel()
                    if once.claim() { cont.resume(throwing: error) }
                }
            }
        }
    }

    @MainActor private final class Once {
        private var done = false
        func claim() -> Bool {
            if done { return false }
            done = true
            return true
        }
    }
}

/// Whether the device has a network path (`NWPathMonitor`). Online until the
/// first update arrives, so a slow first update never reads as offline. A play
/// that nothing could start while offline stops on its track (shared
/// `PlayFailure.START_FAILED`) instead of skipping through the queue, since
/// every track would fail the same way. Observable, so `PCOfflineBanner`
/// (`RootView.swift`) follows it; updates arrive on the main queue.
@Observable
final class IosNetworkStatus {
    static let shared = IosNetworkStatus()
    @ObservationIgnored private let monitor = NWPathMonitor()
    private(set) var isOnline = true

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let now = path.status == .satisfied
            guard self.isOnline != now else { return }
            self.isOnline = now
            NSLog("NETWORK \(now ? "online" : "offline")")
        }
        monitor.start(queue: .main)
    }
}

@Observable
final class IosMusicKitPlayer {

    /// Current Apple Music authorization. Read-only access works with
    /// just the usage-description string; no entitlement needed.
    var authorizationStatus: String = MusicAuthorization.currentStatus.shortName

    var nowPlayingTitle: String = ""
    var isPlaying = false
    var lastError: String?

    // Published from the state-polling loop so the coordinator's unified
    // now-playing state (Now Playing scrubber) works for the MusicKit engine.
    var currentTime: Double = 0
    var duration: Double = 0

    /// Fired once when the current track plays to its natural end. The queue
    /// coordinator sets this to auto-advance — the MusicKit analogue of
    /// `IosAVPlayer.onTrackEnded`. `ApplicationMusicPlayer` has no native
    /// end callback, so we detect it from the polling loop.
    var onTrackEnded: (() -> Void)?

    // Poll-loop state.
    private var pollTask: Task<Void, Never>?
    private var trackEndHandled = false   // fire onTrackEnded once per track
    private var observedPlaying = false   // require .playing before honoring .stopped

    /// A catalog `Song` fetched AHEAD of the boundary and cached by id, so
    /// `play(appleMusicId:)` at a track transition can skip the ~1.5s
    /// `MusicCatalogResourceRequest` round-trip (measured in the #322 trace:
    /// ENTER→calling-play was ~1.6s, all of it the catalog lookup). Mirrors
    /// Android's PlaybackController pre-resolving the next track ~30s early
    /// (`PlaybackController.kt:1273`). A catalog lookup is a plain REST call —
    /// it does NOT touch `ApplicationMusicPlayer`, so pre-fetching mid-playback
    /// can't disrupt the outgoing Spotify or Apple Music stream (unlike
    /// Android's WebView `preload()` caveat).
    private var prefetchedSong: (id: String, song: Song)?

    /// Fetch + cache the catalog `Song` for `appleMusicId` ahead of a boundary.
    /// Idempotent per id, failures swallowed (play() falls back to its own
    /// fetch), safe to call during active playback. Fire-and-forget.
    @MainActor
    func prefetch(appleMusicId: String) async {
        guard MusicAuthorization.currentStatus == .authorized else { return }
        if prefetchedSong?.id == appleMusicId { return }   // already warm
        do {
            let request = MusicCatalogResourceRequest<Song>(
                matching: \.id, equalTo: MusicItemID(appleMusicId))
            let response = try await request.response()
            if let song = response.items.first {
                prefetchedSong = (appleMusicId, song)
            }
        } catch {
            // Non-fatal — play() falls back to its own catalog fetch on a miss.
        }
    }

    /// Request Apple Music access. Shows the system prompt IF the
    /// MusicKit entitlement is present; without it this resolves to
    /// `.denied` (or errors) — see the verification note above.
    @MainActor
    func requestAuthorization() async {
        let status = await MusicAuthorization.request()
        authorizationStatus = status.shortName
    }

    /// How a `play(appleMusicId:)` ended.
    enum PlayOutcome: Equatable {
        case started
        /// Apple Music can't play it here (not authorized, not in the
        /// catalog, no subscription): the router tries the next source and
        /// the queue may move on.
        case unavailable
        /// Apple Music should have played it and couldn't start: the catalog
        /// request or the player failed (offline, MusicKit unreachable) or
        /// took too long. Shared `PlayFailure.START_FAILED` /
        /// `START_TIMED_OUT`: the coordinator stops on the track for Play.
        case failed(timedOut: Bool)
    }

    /// The catalog lookup's limit. Offline it fails at once; this only bounds
    /// a network that accepts the request and never answers.
    static let catalogTimeoutSec: Double = 20
    /// `ApplicationMusicPlayer.play()`'s limit. Online a start takes 1–3 s.
    static let playTimeoutSec: Double = 30

    /// Bumped on every play, so a MusicKit call that outlived its time limit
    /// can tell whether a newer play has taken the player since.
    private var playGeneration = 0

    /// Play an Apple Music catalog song by its numeric catalog ID
    /// (the `appleMusicId` field already on `Track`). Resolves the ID
    /// to a `Song` via a catalog request, then hands it to the shared
    /// application player.
    /// Returns `.started` only when playback actually started — the
    /// PlaybackRouter uses the outcome to decide whether to fall through to
    /// the next ranked source, and the coordinator whether to stop on the
    /// track (`.failed`) or let the queue move on (`.unavailable`).
    @MainActor
    @discardableResult
    /// [startAtSec]: where the song starts (a resumed track, #657), set after
    /// `prepareToPlay` and before `play`, as desktop's native player does.
    func play(appleMusicId: String, startAtSec: Double = 0) async -> PlayOutcome {
        lastError = nil
        playGeneration += 1
        let generation = playGeneration
        guard MusicAuthorization.currentStatus == .authorized else {
            lastError = "Not authorized for Apple Music"
            return .unavailable
        }
        do {
            let song: Song
            if let cached = prefetchedSong, cached.id == appleMusicId {
                // Warmed by prefetch() ~15s before the boundary — skip the fetch.
                song = cached.song
                prefetchedSong = nil
            } else {
                let request = MusicCatalogResourceRequest<Song>(
                    matching: \.id,
                    equalTo: MusicItemID(appleMusicId)
                )
                let response = try await MusicKitDeadline.run(seconds: Self.catalogTimeoutSec) {
                    try await request.response()
                }
                guard let fetched = response.items.first else {
                    lastError = "Catalog song \(appleMusicId) not found"
                    return .unavailable
                }
                song = fetched
            }
            // SUPPRESS end-detection ACROSS the queue swap, BEFORE mutating the
            // shared player. Swapping `queue` flips `playbackStatus` to .stopped
            // for the ~½s the new item takes to load; if the running poll loop
            // ticks during that window with a STALE `observedPlaying == true`
            // (from the outgoing track), it fires a phantom onTrackEnded →
            // skipNext → a SECOND play() that interrupts THIS queue
            // ("MPMusicPlayerControllerErrorDomain.2 Queue was interrupted by
            // another queue"), and the tapped track silently fails. Guarding
            // here — not after the await (the old bug) — closes that race.
            // Tapping any out-of-queue track while Apple Music is playing hit it.
            trackEndHandled = true
            observedPlaying = false
            currentTime = 0
            duration = 0
            let player = ApplicationMusicPlayer.shared
            player.queue = [song]
            if startAtSec > 0 {
                try? await player.prepareToPlay()
                player.playbackTime = startAtSec
            }
            try await MusicKitDeadline.run(seconds: Self.playTimeoutSec, onLate: { [weak self] in
                // The play started after its limit, when the coordinator had
                // already stopped on the track: silence it, unless a newer
                // play owns the player by now.
                guard let self, self.playGeneration == generation else { return }
                NSLog("MUSICKIT play of \(appleMusicId) started after its time limit; pausing it")
                ApplicationMusicPlayer.shared.pause()
            }) {
                try await player.play()
            }
            nowPlayingTitle = song.title
            isPlaying = true
            duration = song.duration ?? 0
            currentTime = startAtSec
            // Re-arm end-detection now that the new track is actually playing.
            trackEndHandled = false
            observedPlaying = false
            startPollingIfNeeded()
            return .started
        } catch {
            lastError = "Playback failed: \(error.localizedDescription)"
            // Re-arm so a transient failure can't leave end-detection
            // permanently suppressed for the next successful play.
            trackEndHandled = false
            observedPlaying = false
            let timedOut = error is MusicKitDeadline.Expired
            NSLog("MUSICKIT play of \(appleMusicId) failed\(timedOut ? " (timed out)" : ""): \(error)")
            // A subscription that can't play catalog content is Apple Music
            // being unavailable, not a failed start: the queue may move on.
            if !timedOut, await Self.subscriptionCantPlayCatalog() {
                NSLog("MUSICKIT no subscription that plays catalog content")
                return .unavailable
            }
            return .failed(timedOut: timedOut)
        }
    }

    /// True only when MusicKit says, within 3 s, that this Apple ID can't
    /// play catalog content. Unknown (offline, no answer) is false.
    @MainActor
    private static func subscriptionCantPlayCatalog() async -> Bool {
        guard let subscription = try? await MusicKitDeadline.run(seconds: 3, {
            try await MusicSubscription.current
        }) else { return false }
        return !subscription.canPlayCatalogContent
    }

    @MainActor
    func pause() {
        ApplicationMusicPlayer.shared.pause()
        isPlaying = false
    }

    /// Resume the current track WITHOUT resetting the queue (re-`play()`ing by
    /// id would restart from 0). Used by the coordinator's toggle + lock-screen
    /// play command.
    @MainActor
    func resume() {
        Task { @MainActor in
            try? await ApplicationMusicPlayer.shared.play()
            isPlaying = true
        }
    }

    /// Seek the Apple Music player to `seconds` (scrubber). The polling loop
    /// republishes `currentTime`, but set it optimistically for instant UI.
    @MainActor
    func seek(to seconds: Double) {
        ApplicationMusicPlayer.shared.playbackTime = seconds
        currentTime = seconds
    }

    // ── State polling (auto-advance + scrubber) ────────────────────────
    //
    // Mirrors Android's startAppleMusicStatePolling: a 500ms main-actor loop
    // reads ApplicationMusicPlayer state and (1) publishes position/duration,
    // (2) fires onTrackEnded when a track finishes. NEVER blocks on async work
    // — it only reads state. Detection no-ops once handled for a track
    // (trackEndHandled) and won't false-fire on our own queue swaps (requires
    // .playing observed before honoring .stopped).

    @MainActor
    private func startPollingIfNeeded() {
        guard pollTask == nil else { return }
        pollTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard let self else { return }
                self.tick()
            }
        }
    }

    @MainActor
    private func tick() {
        let amp = ApplicationMusicPlayer.shared
        let status = amp.state.playbackStatus
        currentTime = amp.playbackTime
        if status == .playing { observedPlaying = true }

        // End detection: primary = playing→stopped (single-song queue ends);
        // safety net = within 1s of a known duration.
        let naturalStop = observedPlaying && status == .stopped
        let nearEnd = duration > 0 && currentTime > 0 && (duration - currentTime) < 1.0
        if (naturalStop || nearEnd) && !trackEndHandled {
            trackEndHandled = true
            onTrackEnded?()
        }

        // Publish isPlaying — but HOLD it "playing" through the inter-track
        // handoff (trackEndHandled): MusicKit reports the finished track as
        // .stopped for the ~½s the next track takes to resolve + start, which
        // would blink the play/pause glyph. play() resets trackEndHandled and
        // sets isPlaying for the new track.
        if !trackEndHandled {
            isPlaying = (status == .playing)
        }
    }
}

private extension MusicAuthorization.Status {
    var shortName: String {
        switch self {
        case .notDetermined: "notDetermined"
        case .denied: "denied"
        case .restricted: "restricted"
        case .authorized: "authorized"
        @unknown default: "unknown"
        }
    }
}

// MARK: - AVPlayer engine (phase 4.4)
//
// First-iteration iOS playback layer. Plays one URL at a time via
// `AVPlayer`, exposes the bare state SwiftUI needs (isPlaying,
// currentTime, duration, status), and wires `AVAudioSession` for the
// `.playback` category so audio keeps routing through the iPad's
// speaker / connected output instead of being treated as a UI sound.
//
// Scoped DELIBERATELY to single-track playback. The shared
// `PlaybackEngine` interface (queue management, shuffle, repeat,
// skip next/prev, PlaybackContext) is a follow-up — this class is
// the foundation those features sit on top of, not the full
// implementation.
//
// The lock screen / CarPlay info and remote commands for this player are
// published by the coordinator's `NowPlayingPublisher`, not here.

@Observable
/// Per-resolver volume offsets, cached so they can be applied SYNCHRONOUSLY.
///
/// Reading them is a suspend call into the shared SettingsStore, but the
/// volume has to be set in the same turn the AVPlayer is created — setting it
/// from a Task afterwards lets the first few milliseconds play at full volume,
/// which is an audible blip on exactly the loud sources this feature exists to
/// tame. So the values are cached and refreshed at startup and whenever a
/// slider moves.
/// Per-resolver volume offsets, cached so they can be applied SYNCHRONOUSLY.
///
/// Reading them is a suspend call into the shared SettingsStore, but the
/// volume has to be set in the same turn the AVPlayer is created — setting it
/// from a Task afterwards lets the first few milliseconds play at full volume,
/// which is an audible blip on exactly the loud sources this feature exists to
/// tame. So the values are cached and refreshed at startup and whenever a
/// slider moves.
///
/// Deliberately NOT @MainActor: `IosAVPlayer.load` is nonisolated and must
/// read this synchronously. A lock around a tiny dictionary is cheaper than
/// hopping actors on the play path.
final class IosVolumeOffsets: @unchecked Sendable {
    static let shared = IosVolumeOffsets()
    /// Posted when a slider moves; `userInfo["resolver"]` is the resolver id.
    static let changed = Notification.Name("pc.resolverVolumeChanged")
    private let lock = NSLock()
    private var offsets: [String: Int] = [:]

    /// 0.0–1.0 gain for an AVPlayer. Unknown resolver → full volume, which is
    /// what a 0 dB offset produces anyway.
    func fraction(for resolver: String) -> Float {
        Float(percent(for: resolver)) / 100.0
    }

    /// 0–100, the shape Spotify's Connect volume endpoint wants.
    func percent(for resolver: String) -> Int {
        lock.lock()
        let db = offsets[resolver] ?? 0
        lock.unlock()
        guard db != 0 else { return 100 }
        return Int(ResolverVolume.shared.effectiveVolumePercent(baseVolume: 100, offsetDb: Int32(db)))
    }

    /// Re-read every offset from the shared store. Cheap; call after any
    /// slider change and once at startup.
    func refresh() async {
        let container = IosContainer.companion.shared
        var next: [String: Int] = [:]
        for id in ["spotify", "applemusic", "localfiles", "soundcloud", "bandcamp", "youtube", "direct"] {
            if let db = try? await container.resolverVolumeOffsetDb(resolverId: id) {
                next[id] = Int(truncating: db)
            }
        }
        lock.lock()
        offsets = next
        lock.unlock()
    }
}

// Observable, so Now Playing's button, bar and times follow AVPlayer (local
// files, direct streams, plug-in streams). #387 inserted `IosVolumeOffsets`
// between this attribute and this class, which moved it onto that class and
// left every AVPlayer play's screen frozen until something else redrew it.
@Observable
final class IosAVPlayer {
    enum Status: String {
        case idle, loading, ready, playing, paused, failed
    }

    private var player: AVPlayer?
    /// The resolver whose offset the loaded item was started at ([applyVolume]).
    private var loadedResolver: String?

    /// A changed offset, applied to the item now playing (desktop re-applies live).
    func applyVolume(for resolver: String) {
        guard loadedResolver == resolver else { return }
        player?.volume = IosVolumeOffsets.shared.fraction(for: resolver)
    }
    private var timeObserver: Any?
    private var statusObservation: NSKeyValueObservation?
    private var endObservation: NSObjectProtocol?
    private var failedObservation: NSObjectProtocol?
    /// The item has played (its clock ran) since `load`, so a failure now is a
    /// stream that failed while playing, not a start that failed.
    private var startedPlaying = false
    /// Whether a failure was already reported for the loaded item (once each).
    private var failureReported = false
    /// The tag the loaded item was given (`load(tag:)`), reported with its failure.
    private var loadedTag = 0
    /// The resolver the loaded item plays for (`load(resolver:)`).
    var loadedResolverId: String? { loadedResolver }
    /// The HTTP status the loaded item's last error carried (its error log),
    /// 0 when none: a plug-in stream's 401/403 is a wrong password (#670).
    private(set) var failedHttpStatus = 0
    /// The loaded item's failure as the shared `StreamFailureKind` name (#980,
    /// `iosStreamFailureKind`: its HTTP status and `NSError`), set with
    /// `failedHttpStatus`; "OTHER" when none.
    private(set) var failedStreamKind = "OTHER"

    var status: Status = .idle
    var isPlaying = false
    var currentTime: Double = 0
    var duration: Double = 0
    var errorMessage: String?
    var loadedURL: URL?

    // The loaded track's title and artist, as `load` was given them.
    var nowPlayingTitle: String = ""
    var nowPlayingArtist: String = ""

    /// Fired when the current item plays to its end. The queue
    /// coordinator (phase 4.6) sets this to auto-advance. Nil by
    /// default, so standalone single-track use just stops at the end.
    var onTrackEnded: (() -> Void)?
    /// Fired when what the lock screen shows for this player changed: the
    /// duration became known, or it played, paused or finished a seek. The
    /// coordinator's `NowPlayingPublisher` republishes; this player doesn't
    /// touch `MPNowPlayingInfoCenter` or `MPRemoteCommandCenter` itself.
    var onNowPlayingChanged: (() -> Void)?
    /// Fired once per loaded item when it fails, with where it was and its
    /// length, in seconds, whether it had started playing (a stream that
    /// dropped) or not (a start that failed: a dead link, a URL that isn't
    /// media), and the tag `load` was given, so the coordinator books the
    /// failure against the play that loaded it. Only for the item that is
    /// still loaded: a replaced item's late failure is dropped.
    var onPlaybackFailed: ((_ atSec: Double, _ durationSec: Double, _ started: Bool, _ tag: Int) -> Void)?
    /// Fired once per loaded item when its clock first runs (it played), with
    /// the tag `load` was given: a plug-in stream that plays frees its
    /// stale-source attempt (#980).
    var onStartedPlaying: ((_ tag: Int) -> Void)?

    init() {
        configureAudioSession()
    }

    deinit {
        teardown()
    }

    /// Set the `.playback` category so OUR audio plays through the device
    /// speaker (not the silent-ringer-respecting `.ambient` default) and
    /// ignores the hardware mute switch. **Category only — NOT `setActive`.**
    ///
    /// #322: there is ONE `AVAudioSession` per process. Activating a
    /// non-mixable `.playback` session at launch — while we produce no audio
    /// ourselves (Spotify plays in its own app; Apple Music via
    /// `ApplicationMusicPlayer`) — (a) interrupts Spotify the moment Parachord
    /// becomes active, and (b) makes iOS suspend the app in the background for
    /// holding an active-but-silent session, which pauses Apple Music. So we
    /// only *activate* the session when our own AVPlayer is about to play
    /// (`play()` → `IosAudioSession.configureForLocal`); for external engines the
    /// coordinator switches to the mixable session + silent keepalive instead.
    /// Setting the category here is inert until activation, so it's safe at init.
    private func configureAudioSession() {
        do {
            try AVAudioSession.sharedInstance().setCategory(
                .playback,
                mode: .default,
                options: []
            )
        } catch {
            errorMessage = "AVAudioSession setup failed: \(error.localizedDescription)"
        }
    }

    /// Stop our AVPlayer's audio WITHOUT touching the shared session or
    /// `MPNowPlayingInfoCenter` — used when handing playback off to an external
    /// engine (Spotify / Apple Music). The coordinator reconfigures the session
    /// for that engine and starts the silent keepalive itself
    /// (`IosAudioSession.configureForSpotify` / `configureForAppleMusic` +
    /// `IosExternalKeepAlive`), so we must NOT deactivate here: the app has to
    /// keep a live session to survive backgrounding (Android `silence.wav` parity).
    func haltAudio() {
        teardown()
    }

    /// Imported local files are referenced container-relative (`pcfile://…`) or,
    /// for rows written before that, as an absolute `file://` embedding an OLD
    /// app-container UUID. iOS changes the data-container UUID across reinstalls /
    /// App Store updates (it migrates the files, but a stored absolute path then
    /// points at the gone container). Re-root any imported-file reference to the
    /// CURRENT Documents dir; pass everything else (ipod-library://, http://, a
    /// current file://) through unchanged.
    static func resolveLocalImportPath(_ s: String) -> String {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        if s.hasPrefix("pcfile://") {
            return docs.appendingPathComponent(String(s.dropFirst(9))).absoluteString
        }
        if let r = s.range(of: "/Documents/localfiles/") {
            return docs.appendingPathComponent("localfiles/" + String(s[r.upperBound...])).absoluteString
        }
        return s
    }

    func load(
        url urlString: String,
        title: String = "",
        artist: String = "",
        /// Drives the per-resolver volume offset. "direct" is the fast-path
        /// default and carries no offset unless one has been set for it.
        resolver: String = "direct",
        /// Which play loaded this item (the coordinator's play request
        /// number), handed back with its failure.
        tag: Int = 0,
        /// Where the item starts (a resumed track, #657): sought before play,
        /// so the opening isn't heard first.
        startAtSec: Double = 0,
        /// The stream cache's key (#974): only a plug-in stream with the cache
        /// on has one. Nil plays the URL directly, exactly as before.
        cacheKey: String? = nil
    ) {
        teardown()
        loadedTag = tag
        loadedResolver = resolver
        guard let url = URL(string: Self.resolveLocalImportPath(urlString)) else {
            status = .failed
            errorMessage = "Invalid URL"
            NSLog("AVPLAYER invalid URL (load %d)", tag)
            onPlaybackFailed?(0, 0, false, tag)
            return
        }
        if let cacheKey, url.scheme == "https" || url.scheme == "http" {
            let loader = StreamCacheLoader(realURL: url, key: cacheKey, cache: IosContainer.companion.shared.streamCache)
            // A stream with no length (a transcode) isn't cached: play the URL
            // directly, as with the cache off. Only for this load's loader.
            loader.onNeedsDirectPlayback = { [weak self, weak loader] in
                guard let self, let loader, self.streamCacheLoader === loader, self.loadedTag == tag else { return }
                self.playDirectly(url: url, resolver: resolver, tag: tag, startAtSec: startAtSec)
            }
            begin(item: AVPlayerItem(asset: loader.makeAsset()), url: url, title: title, artist: artist,
                  resolver: resolver, tag: tag, startAtSec: startAtSec)
            streamCacheLoader = loader
            return
        }
        begin(item: AVPlayerItem(url: url), url: url, title: title, artist: artist, resolver: resolver,
              tag: tag, startAtSec: startAtSec)
    }

    /// The stream cache's loader for the loaded item (#974); finished with it.
    private var streamCacheLoader: StreamCacheLoader?

    /// Replaces the cached item with today's plain `AVPlayerItem(url:)`: the
    /// loader found no length to cache with. The probe answers before the item
    /// can play, so it starts where the load asked; it keeps playing if play was
    /// already asked for. The old item is torn down (its loader finished) and
    /// never reports a failure, so the queue sees one ordinary load.
    private func playDirectly(url: URL, resolver: String, tag: Int, startAtSec: Double) {
        let resume = isPlaying || status == .playing
        begin(item: AVPlayerItem(url: url), url: url, title: nowPlayingTitle, artist: nowPlayingArtist,
              resolver: resolver, tag: tag, startAtSec: startAtSec)
        if resume { play() }
    }

    /// The FairPlay key session for the loaded item (#794); dropped with it.
    private var fairPlayKeys: IosFairPlayKeys?

    /// Loads a plug-in's FairPlay HLS (#794): [cookies] go with the playlist
    /// and segment requests (on the playlist's host), and [keys] answers the
    /// stream's `skd://` key requests. False when the URL isn't https.
    /// The URL and cookies are credentials for this play only: never logged.
    @discardableResult
    func load(
        fairPlayURL urlString: String,
        cookies: [(String, String)],
        keys: IosFairPlayKeys,
        title: String,
        artist: String,
        resolver: String,
        tag: Int,
        startAtSec: Double = 0
    ) -> Bool {
        guard let url = URL(string: urlString), url.scheme == "https", let host = url.host else { return false }
        let httpCookies: [HTTPCookie] = cookies.compactMap { name, value in
            HTTPCookie(properties: [.name: name, .value: value, .domain: host, .path: "/", .secure: "TRUE"])
        }
        let asset = AVURLAsset(url: url, options: [AVURLAssetHTTPCookiesKey: httpCookies])
        keys.attach(asset)
        begin(item: AVPlayerItem(asset: asset), url: url, title: title, artist: artist, resolver: resolver,
              tag: tag, startAtSec: startAtSec)
        fairPlayKeys = keys
        return true
    }

    /// The play that owns the loaded item now (a FairPlay item is loaded under
    /// a tag of its own until it has started, `PlaybackRouter.playFairPlay`).
    func retag(_ tag: Int) {
        loadedTag = tag
    }

    private func begin(item: AVPlayerItem, url: URL, title: String, artist: String, resolver: String,
                       tag: Int, startAtSec: Double) {
        teardown()
        loadedTag = tag
        nowPlayingTitle = title
        nowPlayingArtist = artist
        let newPlayer = AVPlayer(playerItem: item)
        // Set BEFORE the item can start: AVPlayer.volume is a real per-player
        // gain independent of system volume, so this is the half of desktop's
        // normalizer that genuinely ports to iOS.
        newPlayer.volume = IosVolumeOffsets.shared.fraction(for: resolver)
        loadedResolver = resolver
        // KVO on `status` — when item becomes `.readyToPlay`, durationis known
        // and we can publish it. `.failed` surfaces the error to the UI.
        statusObservation = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            guard let self else { return }
            Task { @MainActor in
                // Queued before a newer load replaced this item: not ours any more.
                guard self.player?.currentItem === item else { return }
                switch item.status {
                case .readyToPlay:
                    self.status = .ready
                    self.duration = item.duration.seconds.isFinite
                        ? item.duration.seconds : 0
                    // Duration is now known — refresh the lock-screen
                    // payload so the scrubber shows the right length.
                    self.onNowPlayingChanged?()
                case .failed:
                    self.status = .failed
                    self.errorMessage = item.error?.localizedDescription
                        ?? "Item failed (unknown)"
                    self.reportFailure(item, error: item.error)
                default:
                    break
                }
            }
        }
        // Periodic clock observer fires twice a second on the main
        // queue — fine granularity for a progress slider without
        // burning CPU.
        timeObserver = newPlayer.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.5, preferredTimescale: 600),
            queue: .main
        ) { [weak self] time in
            guard let self else { return }
            self.currentTime = time.seconds.isFinite ? time.seconds : 0
            if self.duration == 0,
               let d = newPlayer.currentItem?.duration.seconds,
               d.isFinite {
                self.duration = d
            }
            self.isPlaying = newPlayer.timeControlStatus == .playing
            if self.isPlaying, self.currentTime > 0, !self.startedPlaying {
                self.startedPlaying = true
                self.onStartedPlaying?(self.loadedTag)
            }
        }
        failedObservation = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            guard let self else { return }
            let error = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
            self.errorMessage = error?.localizedDescription ?? "Item failed to play to its end"
            self.reportFailure(item, error: error)
        }
        endObservation = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            self?.isPlaying = false
            self?.status = .paused
            // Auto-advance if a queue coordinator is attached;
            // otherwise the track just ends.
            self?.onTrackEnded?()
        }
        player = newPlayer
        loadedURL = url
        status = .loading
        errorMessage = nil
        if startAtSec > 0 {
            newPlayer.seek(to: CMTime(seconds: startAtSec, preferredTimescale: 600))
            currentTime = startAtSec
        }
    }

    /// The item failed: report it once, saying whether it had started playing,
    /// and only while it is still the loaded item.
    private func reportFailure(_ item: AVPlayerItem, error: Error?) {
        guard player?.currentItem === item else { return }
        guard !failureReported else { return }
        failureReported = true
        // A cached stream's requests are the loader's, so its status comes first.
        let loaderStatus = streamCacheLoader?.lastHttpStatus ?? 0
        failedHttpStatus = loaderStatus != 0 ? loaderStatus : (item.errorLog()?.events.last?.errorStatusCode ?? 0)
        let nsError = error.map { $0 as NSError }
        let underlying = nsError?.userInfo[NSUnderlyingErrorKey] as? NSError
        failedStreamKind = IosStreamFailureKindKt.iosStreamFailureKind(
            httpStatus: Int32(failedHttpStatus), domain: nsError?.domain, code: Int64(nsError?.code ?? 0),
            underlyingDomain: underlying?.domain, underlyingCode: Int64(underlying?.code ?? 0))
        let at = currentTime
        let length = duration
        isPlaying = false
        NSLog("AVPLAYER item failed %@ at %.1f s (load %d, %@, HTTP %d): %@",
              startedPlaying ? "while playing" : "before it started",
              at, loadedTag, failedStreamKind, failedHttpStatus, errorMessage ?? "")
        onPlaybackFailed?(at, length, startedPlaying, loadedTag)
    }

    /// Called when the pre-play ready poll times out waiting for `AVPlayerItem`
    /// to become ready (dead/hung server or slow TCP stall): fails the item with
    /// a pre-play `NETWORK` error so playback falls through instead of stalling.
    func failStalledLoad(tag: Int) {
        guard loadedTag == tag, status == .loading, !failureReported else { return }
        failureReported = true
        status = .failed
        errorMessage = "Timed out waiting for stream"
        failedStreamKind = "NETWORK"
        let at = currentTime
        let length = duration
        isPlaying = false
        NSLog("AVPLAYER stalled before it started (load %d, resolver %@)", tag, loadedResolver ?? "?")
        onPlaybackFailed?(at, length, false, tag)
    }

    func play() {
        // Take the shared session in LOCAL mode (`.playback`, non-mixable) right
        // before producing audio (#322 — we don't hold it at launch, and we
        // reset from any prior mixable "external" mode so our own audio ducks
        // others as it should).
        IosAudioSession.configureForLocal()
        player?.play()
        isPlaying = true
        status = .playing
        onNowPlayingChanged?()
    }

    func pause() {
        player?.pause()
        isPlaying = false
        status = .paused
        onNowPlayingChanged?()
    }

    func togglePlayPause() {
        if isPlaying { pause() } else { play() }
    }

    func seek(to seconds: Double) {
        let target = CMTime(seconds: seconds, preferredTimescale: 600)
        player?.seek(to: target) { [weak self] finished in
            // Reflect the new position into the lock-screen scrubber now, not
            // at the next periodic tick.
            DispatchQueue.main.async {
                guard let self, finished else { return }
                self.currentTime = seconds
                self.onNowPlayingChanged?()
            }
        }
    }

    func stop() {
        teardown()
        // Release the shared session so other apps can resume (#322). The
        // coordinator stops the silent keepalive around this for external
        // playback; for local playback this is the final release.
        IosAudioSession.deactivate()
        // Nothing playing: the publisher takes the info off the lock screen.
        onNowPlayingChanged?()
    }

    private func teardown() {
        if let obs = timeObserver {
            player?.removeTimeObserver(obs)
            timeObserver = nil
        }
        statusObservation?.invalidate()
        statusObservation = nil
        if let endObs = endObservation {
            NotificationCenter.default.removeObserver(endObs)
            endObservation = nil
        }
        if let failedObs = failedObservation {
            NotificationCenter.default.removeObserver(failedObs)
            failedObservation = nil
        }
        startedPlaying = false
        failureReported = false
        failedHttpStatus = 0
        failedStreamKind = "OTHER"
        loadedTag = 0
        fairPlayKeys?.close()
        fairPlayKeys = nil
        streamCacheLoader?.finish()
        streamCacheLoader = nil
        player?.pause()
        player = nil
        isPlaying = false
        currentTime = 0
        duration = 0
        loadedURL = nil
        loadedResolver = nil
        status = .idle
        errorMessage = nil
    }
}

// MARK: - Queue playback coordinator (phase 4.6)
//
// Bridges the SHARED `QueueManager` (KMP, already in Shared.framework)
// to the iOS `IosAVPlayer`. No queue logic is reimplemented in Swift —
// `QueueManager` owns upNext / history / shuffle / setQueue / skipNext /
// skipPrevious / playFromQueue exactly as it does on Android. This
// coordinator just:
//   - holds the QueueManager + player
//   - on each queue mutation, reads `queueManager.snapshot.value`
//     (synchronous — we're the mutator, so no Flow collection needed)
//     and republishes it as Swift @Observable state for SwiftUI
//   - loads + plays the track QueueManager hands back
//   - auto-advances when the player reports a track ended
//   - routes the lock-screen skip commands to real next/previous track
//
// This is the iOS analogue of Android's PlaybackController queue half.
// playTrack closes the loop: cache → on-the-fly resolve → PlaybackRouter →
// the right engine (AVPlayer / MusicKit / Spotify Connect), with unified
// engine-agnostic now-playing state for the UI.

@Observable
final class QueuePlaybackCoordinator {

    let player: IosAVPlayer
    let musicKit: IosMusicKitPlayer
    let spotify: IosSpotifyConnect
    let soundCloud: IosSoundCloudWidget
    let bandcamp: IosBandcampEmbed
    private let resolverCache: IosTrackResolverCache
    private let container = IosContainer.companion.shared
    private let queueManager = QueueManager()
    /// Saves and restores the queue (shared `QueuePersistenceStore`, #594).
    @ObservationIgnored private lazy var queuePersistence = container.makeQueuePersistence(queueManager: queueManager)

    private var router: PlaybackRouter {
        PlaybackRouter(avPlayer: player, musicKit: musicKit, spotify: spotify, soundCloud: soundCloud, bandcamp: bandcamp,
                       nonStreamingResolvers: nonStreamingResolvers)
    }

    /// A playback message for the shell to show as a banner, with an optional
    /// action that opens `actionUrl` ("Open in SoundCloud" for a track its
    /// widget won't play). Android's snackbar / toast equivalent (#495).
    struct Notice: Equatable, Identifiable {
        let id = UUID()
        let message: String
        var actionLabel: String? = nil
        var actionUrl: String? = nil
        /// The action is Sign in to this plug-in (desktop #1624), not a link
        /// (`IosContainer.signInFromNotice`).
        var signInResolver: String? = nil
        /// Shown as an alert on the CarPlay screen (`CarNowPlaying`). False for
        /// information that needs nothing from the driver ("Playing via X"),
        /// as Android Auto shows only the errors that stopped playback.
        var showInCar = true
        /// How long the banner stays; nil is 3.5 s (8 s with an action).
        var seconds: Double? = nil
    }
    var notice: Notice?

    /// Tracks in a row no source could play. In the car with no phone window
    /// it stops playback on the third (`CAR_UNPLAYABLE_RUN_LIMIT`) instead of
    /// skipping through the whole queue; see `CarUnplayableRun`. Counted from
    /// the car's connect (`CarPlaySession.connectionCount`, which the shared
    /// run checks itself) and the last explicit play.
    @ObservationIgnored private let unplayableRun = CarUnplayableRun(limit: CarUnplayableRunKt.CAR_UNPLAYABLE_RUN_LIMIT)

    /// The first source an embedded player refused during one route.
    private final class EmbedRefusal {
        var service: String?
        var pageUrl: String?
        var reason = "unplayable"
        /// A Spotify source was tried during the route and didn't start.
        var spotifyFailed = false
        /// An engine should have started a source and couldn't (Apple Music
        /// offline, or no answer in time).
        var startFailure: PlayFailure?
        /// An Apple Music source was skipped: the app may not use Apple Music.
        var appleMusicUnauthorized = false
        /// Nothing usable came back from the play-time resolve and a resolver
        /// couldn't answer, or the resolve threw (#566): the lookup didn't
        /// really run, so the track isn't known to have no source.
        var resolversCouldNotAnswer = false
        /// A plug-in stream's own words (#670): the settings message, or
        /// why its plug-in refused the track.
        var startFailedMessage: String?
        var refusedMessage: String?
        /// A plug-in refused the track as not signed in and the sign-in
        /// prompt will ask (#775): the route stopped there.
        var signInResolver: String?
        /// A plug-in refused it as signed out and the route moved on to
        /// another source (desktop #1624): the notice says so, with Sign in.
        var signedOutResolver: String?
        /// That plug-in's quiet retry (its hiccup rule) was used.
        var signedOutRetried = false
        /// A plug-in's server no longer has the track and the plug-in named
        /// nothing new (#980): the first such message, shown only when no
        /// source plays and nothing else recorded a message.
        var staleMessage: String?
        /// A plug-in stream's settings error (not configured, wrong credentials):
        /// stops on the track rather than skipping.
        var isSettingsError = false
        /// True when any resolved source failed terminally pre-play during this
        /// route (or was carried over from an earlier AVPlayer pre-play failure).
        var hasTerminalFailure = false
        /// Every resolver that failed pre-play or could not play during this route,
        /// so a live re-resolve excludes them.
        var failedResolvers: Set<String> = []

        func seed(from ctx: FallbackContext) {
            if let s = ctx.service {
                service = s
                pageUrl = ctx.pageUrl
                reason = ctx.reason
            }
            if ctx.spotifyFailed { spotifyFailed = true }
            if startFailure == nil { startFailure = ctx.startFailure }
            if ctx.appleMusicUnauthorized { appleMusicUnauthorized = true }
            if startFailedMessage == nil { startFailedMessage = ctx.startFailedMessage }
            if refusedMessage == nil { refusedMessage = ctx.refusedMessage }
            if staleMessage == nil { staleMessage = ctx.staleMessage }
            if ctx.isSettingsError { isSettingsError = true }
            if ctx.hasTerminalFailure { hasTerminalFailure = true }
        }

        func toFallbackContext() -> FallbackContext {
            FallbackContext(
                service: service,
                pageUrl: pageUrl,
                reason: reason,
                spotifyFailed: spotifyFailed,
                startFailure: startFailure,
                appleMusicUnauthorized: appleMusicUnauthorized,
                startFailedMessage: startFailedMessage,
                refusedMessage: refusedMessage,
                staleMessage: staleMessage,
                isSettingsError: isSettingsError,
                hasTerminalFailure: hasTerminalFailure
            )
        }
    }

    private struct FallbackContext {
        var service: String?
        var pageUrl: String?
        var reason: String = "unplayable"
        var spotifyFailed = false
        var startFailure: PlayFailure?
        var appleMusicUnauthorized = false
        var startFailedMessage: String?
        var refusedMessage: String?
        var staleMessage: String?
        var isSettingsError = false
        var hasTerminalFailure = false
    }

    /// The track a sign-in prompt already played again once (#775): a second
    /// not-signed-in refusal for it isn't asked about.
    @ObservationIgnored private var signInRetriedTrackId: String?

    /// A track on screen that no engine holds (the shared `LoadOnPlay`, as
    /// Android's slot): a queue restored paused at launch or given back
    /// paused (`RESTORED`), or a track that stopped because nothing could play
    /// it (`FAILED`). Play loads it through `playTrack` at its position, with
    /// its picked resolver, instead of resuming whatever the active engine last
    /// held. Only while its track is the current one (`loadOnPlayTarget`).
    /// Observed: `currentTime` / `duration` show the slot's position.
    private var loadOnPlay: LoadOnPlay?

    /// The resolver the person picked by hand (the Now Playing deck) for the
    /// track that is playing, so a slot made for that track retries the same
    /// source. Set when a play starts; nil when it started without a pick.
    @ObservationIgnored private var playingPick: (trackId: String, resolver: String)?

    /// The latest requested play (`playTrack`): its request number, track,
    /// where it aimed, its forced resolver, whether the queue (or a spinoff)
    /// was moving on, and the sources it routed. A start that fails on
    /// AVPlayer before playing builds its slot from this, and only while it's
    /// still the latest play (a superseded start's failure is ignored); a dead
    /// plug-in source plays again or falls through with its `advancing` (#980).
    @ObservationIgnored private var latestStart: (request: Int, trackId: String, aimedAtMs: Int64, pickedResolver: String?,
                                                  deckSwitch: Bool, advancing: Bool, sources: [ResolvedSource],
                                                  excludingResolvers: Set<String>, didLiveResolve: Bool,
                                                  liveResolvedSources: [ResolvedSource],
                                                  fallbackContext: FallbackContext?)?

    /// The slot Play would load now: `loadOnPlay` while its track is current.
    private var loadOnPlayTarget: LoadOnPlay? {
        LoadOnPlayKt.loadOnPlayTarget(pending: loadOnPlay, currentTrackId: currentTrack?.id)
    }

    /// The hand-picked resolver of `track`'s current play, if any.
    private func pick(for track: Track) -> String? {
        guard let p = playingPick, p.trackId == track.id else { return nil }
        return p.resolver
    }
    /// Position saving (`PlaybackResumePosition`): was the last tick playing,
    /// and when was the position last written.

    /// Resolver ids that open in the browser instead of streaming (stream:false,
    /// e.g. Bandcamp). Seeded with the known default so it holds before the .axe
    /// layer reports; refreshed from plugin capabilities in `init`.
    @ObservationIgnored private var nonStreamingResolvers: Set<String> = ["bandcamp"]
    /// The last URL handed to the browser, so the mini-player play button can
    /// re-open it for a Bandcamp track.
    @ObservationIgnored private var browserUrl: String?

    /// The in-flight `playTrack` task. Each new start cancels the previous one
    /// so only the LATEST request reaches the router. Without this, two
    /// overlapping starts (rapid tap B then C before B resolves; or a user tap
    /// racing an auto-advance `skipNext`) both call `router.play` →
    /// `ApplicationMusicPlayer.play()` and the second interrupts the first's
    /// queue ("Queue was interrupted by another queue"), silently dropping a
    /// track. Resolution is async, so the window is real on a slow lookup.
    @ObservationIgnored private var playTask: Task<Void, Never>?
    /// Pre-play ready-poll task for the active AVPlayer item; cancelled on a new play or halt.
    @ObservationIgnored private var avReadyTask: Task<Void, Never>?

    /// A `parachord://` play link arrived in this run (#604). It searches
    /// before it plays, so `playTask` is still nil while it does; the restore
    /// checks this too, so it doesn't put the last session's queue over the
    /// link's track.
    @ObservationIgnored private var linkPlayRequested = false

    /// Mark the run before a play link's search (#604). Only the mark: a
    /// restored track waiting for Play stays, in case the link finds nothing.
    func noteLinkPlayRequested() { linkPlayRequested = true }

    /// 1s engine-agnostic tick that pushes the playback snapshot to the shared
    /// ScrobbleManager (#193). Cancelled with the coordinator.
    @ObservationIgnored private var scrobblePublishTask: Task<Void, Never>?

    /// One-shot guard so we pre-fetch the NEXT track's Apple Music `Song` only
    /// once per current track (see `prefetchNextIfNeeded`). Reset when a new
    /// track starts in `playTrack`.
    @ObservationIgnored private var prefetchedNextForCurrentTrack = false

    /// Republished from `QueueManager.snapshot.value` after every
    /// mutation so SwiftUI can render the up-next list reactively.
    var currentTrack: Track?
    var upNext: [Track] = []
    var shuffleEnabled = false
    /// Where the current queue was populated from (#209) — drives the queue
    /// panel's "Playing from: …" context banner/link. Nil for ad-hoc queues.
    var playbackContext: PlaybackContext?

    /// Called when the current track ENDED (`.trackEnded` only, not an
    /// unplayable track being skipped). True means the listener (Listen Along)
    /// handled it: the queue doesn't advance, replay (repeat one) or wrap
    /// (repeat all). If the listener started no play, the ended track stays on
    /// screen, not playing (`holdEndedTrack`).
    @ObservationIgnored var onTrackFinished: (() -> Bool)?

    /// Called when `track` couldn't play (no source, a start that failed or
    /// timed out, an embed refused with no fallback, an AVPlayer item that
    /// failed before or after it started, #618). True means the listener
    /// handled it: no notice and no skip. Play still loads the track unless the
    /// listener plays another.
    @ObservationIgnored var onTrackUnplayable: ((Track) -> Bool)?

    /// Called for a user's playback action (the shared `UserPlaybackAction`),
    /// before the coordinator acts on it. The result matters for `.skip` and
    /// `.resume` only: true means the coordinator mustn't act on it (the
    /// listener started playback itself, stopped and cleared the track, or
    /// holds it).
    @ObservationIgnored var onUserAction: ((UserPlaybackAction) -> Bool)?

    /// Called as any play of `track` starts (`playTrack`), so the listener
    /// knows its track is playing again.
    @ObservationIgnored var onTrackStarting: ((Track) -> Void)?

    /// Counts requested plays (`playTrack`), so a hook that answers can be told
    /// apart from one that started a play.
    @ObservationIgnored private var playRequestCount = 0
    /// The play whose AVPlayer load failed before it started
    /// (`avPlaybackFailed`), so its `.played` result isn't taken as a play.
    @ObservationIgnored private var avFailedLoad: Int?

    /// The track on screen is held for the listener (Listen Along waiting for
    /// the friend's next track, after its song ended or couldn't play): Play
    /// does nothing until the listener plays something or lets go
    /// (`releaseListenerHold`). Cleared by any play.
    @ObservationIgnored private var heldForListener = false

    /// Repeat mode (#221), the shared `RepeatMode`: off → all → one
    /// (`nextRepeatMode`). What it does at each advance is the shared
    /// `advanceAction` (see `advance(_:)`).
    var repeatMode: RepeatMode = .off

    /// A track started playing (`.played`) since the queue was set, restored
    /// or last wrapped. Under repeat all an unplayable last track wraps only
    /// when this is true (shared `advanceAction`'s `playedSinceWrap`), so a
    /// queue where nothing plays stops instead of looping forever.
    @ObservationIgnored private var playedSinceWrap = false

    // ── Spinoff (#231) — Android PlaybackController parity ──────────────────
    // The pool is a SEPARATE hidden list; the user's QueueManager queue is NEVER
    // modified — only the playback CONTEXT is saved + restored — so it resumes
    // intact after the pool exhausts. On start the current song KEEPS PLAYING;
    // skipNext()/autoAdvance() pull from the pool when it ends (matches Android's
    // kickStartFirstTrack=false in-app path). Mutually exclusive with Listen Along.
    @ObservationIgnored private var spinoffPool: [Track] = []
    @ObservationIgnored private var preSpinoffContext: PlaybackContext?
    // Radio (#256): a deep-link station with a refill URL tops its pool up from
    // that URL as it drains. The shared `PoolRefiller` (Android's) owns the rate
    // limit, the stop after 3 empty refills and the dedup; `refillUrl` is nil for
    // the in-app Spinoff button (a finite similar-track pool).
    @ObservationIgnored private let spinoffRefiller = IosContainer.companion.shared.makeSpinoffRefiller()
    /// Bumped on every spinoff start and exit, so a refill that lands after its
    /// station ended (or another started) is dropped instead of joining a pool
    /// it doesn't belong to.
    @ObservationIgnored private var spinoffGeneration = 0
    /// True while a spinoff station is active — observed; gates the Spinoff button, the
    /// "YOUR QUEUE" suspended queue display, and the "Spinoff from X" peek.
    var spinoffMode = false
    /// Last.fm availability for the CURRENT track: nil = unchecked (button enabled),
    /// true = has similar tracks, false = none (button DISABLED). Refreshed on every
    /// track change (Android's checkSpinoffAvailability, limit=1).
    var spinoffAvailable: Bool? = nil
    @ObservationIgnored private var spinoffCheckTask: Task<Void, Never>?

    /// Enter spinoff: stash the pool, save the current context, set the spinoff
    /// banner. Does NOT touch playback — the current song finishes first, then the
    /// pool plays. No-op on an empty pool.
    func beginSpinoff(pool: [Track], displayName: String) {
        guard !pool.isEmpty else { return }
        // A spinoff ends Listen Along (silently; its suspended queue is
        // dropped), so a Listen Along context isn't one to come back to.
        _ = onUserAction?(.spinoffStarted)
        preSpinoffContext = Self.contextToRestore(playbackContext)
        spinoffPool = pool
        spinoffGeneration += 1
        spinoffRefiller.refillUrl = nil
        spinoffRefiller.resetCounters()
        spinoffMode = true
        queueManager.setContext(context: PlaybackContext(type: "spinoff", name: displayName, id: nil))
        preresolveSpinoffPool()
        syncSnapshot()
    }

    /// Start a deep-link RADIO station (#256): kick the first track immediately
    /// ("start fresh radio now"), suspend the user queue like spinoff, and top up
    /// from [refillUrl] as the pool drains. Distinct from beginSpinoff, which keeps
    /// the current song playing and has a finite pool.
    func beginRadio(pool: [Track], displayName: String, refillUrl: String?) {
        guard !pool.isEmpty else { return }
        _ = onUserAction?(.spinoffStarted)
        preSpinoffContext = Self.contextToRestore(playbackContext)
        spinoffPool = Array(pool.dropFirst())
        spinoffGeneration += 1
        spinoffRefiller.refillUrl = refillUrl
        spinoffRefiller.resetCounters()
        spinoffMode = true
        queueManager.setContext(context: PlaybackContext(type: "spinoff", name: displayName, id: nil))
        // The queue stays (suspended) on iOS: the track that was playing is the
        // seed and stays in the lap; the radio's first track is a pool track.
        poolTrackStarting()
        playTrack(pool[0])
        preresolveSpinoffPool()
        syncSnapshot()
    }

    /// Pull the next pool track if a spinoff is active. Returns true when it handled
    /// the advance (caller returns). On pool-exhaustion it exits spinoff and returns
    /// false so the caller falls through to the normal queue ("return to queue").
    private func advanceSpinoff() -> Bool {
        guard spinoffMode else { return false }
        guard !spinoffPool.isEmpty else {
            exitSpinoff()
            return false
        }
        let next = spinoffPool.removeFirst()
        poolTrackStarting()
        // Checked once the next track is taken, as on Android: refill when
        // fewer than 3 are left after it.
        if SpinoffSessionKt.spinoffNeedsRefill(poolSize: Int32(spinoffPool.count)) {
            refillSpinoffIfNeeded()   // top up a draining radio
        }
        playTrack(next, advancing: true)
        preresolveSpinoffPool()
        return true
    }

    /// A pool track is starting. The shared `QueueManager.poolTrackStarted`
    /// keeps the seed (the track playing when the first one starts) in the
    /// repeat-all lap and the pool tracks out of it.
    private func poolTrackStarting() {
        if !queueManager.currentIsPoolTrack, let seed = currentTrack {
            NSLog("SPINOFF seed '%@' kept in history", seed.title)
        }
        queueManager.poolTrackStarted(current: currentTrack)
    }

    /// Resolve the pool's next few tracks ahead of time (shared
    /// `spinoffTracksToPreresolve`), as the queue rows do, so each starts quickly.
    private func preresolveSpinoffPool() {
        let next = SpinoffSessionKt.spinoffTracksToPreresolve(pool: spinoffPool).compactMap { $0 as? Track }
        guard !next.isEmpty else { return }
        let cache = resolverCache
        Task { @MainActor in
            for (i, t) in next.enumerated() {
                cache.resolve(ResolveRequest(artist: t.artist, title: t.title, album: t.album), order: i)
            }
        }
    }

    /// Async top-up for a deep-link radio station whose pool is draining (#256).
    /// Fire-and-forget; the shared `PoolRefiller` gates it (rate limit, 3 empty
    /// refills in a row stop it). Appends only while the same station is running.
    private func refillSpinoffIfNeeded() {
        guard spinoffMode, spinoffRefiller.canRefill() else { return }
        let generation = spinoffGeneration
        let snapshot = spinoffPool
        let refiller = spinoffRefiller
        Task { @MainActor [weak self] in
            let fresh: [Track]
            do {
                fresh = try await IosContainer.companion.shared.refillSpinoffPool(refiller: refiller, currentPool: snapshot) ?? []
            } catch {
                return
            }
            guard let self, !fresh.isEmpty else { return }
            guard self.spinoffMode, self.spinoffGeneration == generation else {
                NSLog("SPINOFF refill: dropped %d tracks, the spinoff it was for has ended", fresh.count)
                return
            }
            self.spinoffPool.append(contentsOf: fresh)
            NSLog("SPINOFF refill: appended %d tracks (pool now %d)", fresh.count, self.spinoffPool.count)
            self.preresolveSpinoffPool()
        }
    }

    /// The context a spinoff gives back when it ends: never a Listen Along
    /// one, whose session the spinoff ended (Android's `startSpinoffFromPool`).
    private static func contextToRestore(_ context: PlaybackContext?) -> PlaybackContext? {
        context?.type == ListenAlongController.listenAlongContext ? nil : context
    }

    /// Exit spinoff: drop the pool, restore the saved context. The queue was never
    /// modified, so the next skipNext resumes it. Also the Spinoff button's toggle-off.
    /// The Spinoff button's pending fetch, if any (`SpinoffController`): whether
    /// one is running, and how to cancel it. Set when the controller binds.
    @ObservationIgnored var spinoffFetching: () -> Bool = { false }
    @ObservationIgnored var cancelSpinoffFetch: () -> Void = {}

    func exitSpinoff() {
        let exit = SpinoffSessionKt.spinoffExit(spinoffMode: spinoffMode, fetching: spinoffFetching())
        if exit == SpinoffExit.nothing { return }
        if exit == SpinoffExit.cancelFetch {
            // Its tracks would start it later and end what was chosen since
            // (#612: a Listen Along session started while it fetched).
            cancelSpinoffFetch()
            NSLog("SPINOFF cancelled the fetch still running")
            return
        }
        spinoffPool.removeAll()
        spinoffGeneration += 1
        spinoffRefiller.refillUrl = nil
        spinoffRefiller.resetCounters()
        spinoffMode = false
        queueManager.setContext(context: preSpinoffContext)
        preSpinoffContext = nil
        syncSnapshot()
    }

    /// Refresh `spinoffAvailable` for `track` (Android parity: a limit=1
    /// getSimilarTracks on every track change). Skipped during spinoff; nil while
    /// in flight or on error (button stays enabled until proven unavailable).
    func checkSpinoffAvailability(for track: Track) {
        guard !spinoffMode else { return }
        spinoffCheckTask?.cancel()
        spinoffAvailable = nil
        let artist = track.artist, title = track.title
        guard !artist.isEmpty, !title.isEmpty else { return }
        spinoffCheckTask = Task { @MainActor [weak self] in
            guard let container = self?.container else { return }
            let ok = try? await container.spinoffAvailable(seedArtist: artist, seedTitle: title)
            if Task.isCancelled { return }
            self?.spinoffAvailable = ok?.boolValue
        }
    }

    /// Which engine the current track is playing on. The UI reads unified
    /// state below so it doesn't care which one.
    var activeEngine: PlaybackEngineKind = .avPlayer

    // ── Background survival (#322) ─────────────────────────────────────
    /// Silent-audio keepalive that keeps the app alive in the background during
    /// EXTERNAL playback (Spotify / Apple Music) — Android `silence.wav` parity.
    @ObservationIgnored private let keepAlive = IosExternalKeepAlive()
    /// Resumes the active engine after a resumable audio-session interruption
    /// (e.g. a phone call), so external playback recovers instead of staying
    /// silent (#322).
    @ObservationIgnored private var audioMonitor: IosAudioSessionMonitor?
    /// Lock screen / Control Center / CarPlay: the info for engines with no
    /// publisher of their own, and the remote commands, routed here. Only the
    /// primary coordinator has one (MPRemoteCommandCenter is process-wide).
    @ObservationIgnored private var nowPlaying: NowPlayingPublisher?

    /// The current track's start failed and it waits for Play: nothing is coming.
    var startFailed: Bool { !isStarting && !isPlaying && loadOnPlayTarget?.why == .failed }


    /// True from the moment a track is tapped until its engine starts (resolve
    /// + route can take a beat). The mini-player shows a spinner so the tap
    /// feels responsive instead of the play/pause glyph lagging behind.
    var isStarting = false

    /// A source picked in Now Playing's deck whose play is still starting. The
    /// deck shows it at once (shared `pickerShownResolver`), only while
    /// `isStarting`, so a switch that ends either way (started: the track's
    /// resolver is the pick; failed: the deck goes back to what plays, #287)
    /// drops it. Never written onto the track. Every play resets it.
    private(set) var pendingSourcePick: PendingSourcePick?

    /// Mirror of `spotify.isPlaying`, updated from the @MainActor contexts that
    /// drive Connect (play start + toggle). Lets the nonisolated `isPlaying`
    /// getter below read Spotify state without crossing into the @MainActor
    /// `IosSpotifyConnect` from a nonisolated getter.
    private var spotifyPlaying = false
    /// Connect position/duration (seconds) for the scrubber, fed by the slow
    /// poll + local interpolation in `startSpotifyPolling`.
    private var spotifyPositionSec: Double = 0
    private var spotifyDurationSec: Double = 0
    /// Seconds since the current Connect track started (grace + interpolation).
    private var spotifyElapsedSec = 0
    /// Once-per-track guard so auto-advance fires a single `skipNext`.
    private var spotifyEndHandled = false
    @ObservationIgnored private var spotifyPollTask: Task<Void, Never>?
    /// When the user paused the Spotify track (Play / Pause, remote commands),
    /// so a resume outside Parachord is noticed (#666, shared
    /// `SpotifyResumeWatch`). Nil while playing, and for a hold or a stop.
    @ObservationIgnored private var spotifyUserPausedAt: Date?
    /// When the paused track was last checked, every `CHECK_INTERVAL_MS`.
    @ObservationIgnored private var spotifyResumeCheckedAt: Date?

    // ── Unified now-playing state (engine-agnostic) ────────────────────
    // AVPlayer and MusicKit both expose real position/duration (MusicKit via
    // its state-polling loop). Spotify is play-state-only for now (stubbed).
    var isPlaying: Bool {
        switch activeEngine {
        case .avPlayer: return player.isPlaying
        case .musicKit: return musicKit.isPlaying
        case .spotify: return spotifyPlaying
        case .soundCloud: return soundCloud.isPlaying
        case .bandcamp: return bandcamp.isPlaying
        case .browser: return false   // external — we don't manage its playback
        }
    }
    var currentTime: Double {
        // A track no engine holds shows where Play will start it.
        if let load = loadOnPlayTarget, !isStarting { return Double(load.positionMs) / 1000 }
        switch activeEngine {
        case .avPlayer: return player.currentTime
        case .musicKit: return musicKit.currentTime
        case .spotify: return spotifyPositionSec
        case .soundCloud: return soundCloud.currentTime
        case .bandcamp: return bandcamp.currentTime
        case .browser: return 0
        }
    }
    var duration: Double {
        if let load = loadOnPlayTarget, !isStarting {
            return Double(load.track.duration?.int64Value ?? 0) / 1000
        }
        switch activeEngine {
        case .avPlayer: return player.duration
        case .musicKit: return musicKit.duration
        case .spotify: return spotifyDurationSec
        case .soundCloud: return soundCloud.duration
        case .bandcamp: return bandcamp.duration
        case .browser: return 0
        }
    }

    /// Engine-agnostic seek (scrubber). Routes to the active engine — AVPlayer
    /// inline, MusicKit / Spotify on the main actor (the latter via the Web API).
    func seek(to seconds: Double) {
        // A track no engine holds: move where Play starts it (shown and saved),
        // without touching an engine that holds nothing (Android's seek on a slot).
        if let load = loadOnPlayTarget, !isStarting {
            var ms = Int64(max(seconds, 0) * 1000)
            if let length = load.track.duration?.int64Value, length > 0 { ms = min(ms, length) }
            setLoadOnPlayPosition(load.doCopy(track: load.track, positionMs: ms, skipReselect: load.skipReselect,
                                              why: load.why, pickedResolver: load.pickedResolver,
                                              continuesScrobbled: load.continuesScrobbled))
            return
        }
        switch activeEngine {
        case .avPlayer:
            player.seek(to: seconds)
        case .musicKit:
            Task { @MainActor in musicKit.seek(to: seconds) }
        case .spotify:
            spotifyPositionSec = seconds // optimistic; resync corrects drift
            Task { @MainActor in await spotify.seek(toSec: seconds) }
        case .soundCloud:
            Task { @MainActor in soundCloud.seek(to: seconds) }
        case .bandcamp:
            Task { @MainActor in bandcamp.seek(to: seconds) }
        case .browser:
            break   // external playback — nothing to seek
        }
    }

    @ObservationIgnored private var volumeObserver: NSObjectProtocol?
    @ObservationIgnored private var volumeReapplyTask: Task<Void, Never>?

    @MainActor private func reapplyVolumeLive(_ resolver: String) {
        volumeReapplyTask?.cancel()
        volumeReapplyTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard let self, !Task.isCancelled else { return }
            guard ResolverVolume.shared.reappliesLive(changedResolver: resolver, currentResolver: self.currentTrack?.resolver) else { return }
            // Spotify plays at the phone's volume (its row is off), so only
            // the app's own player takes an offset here.
            self.player.applyVolume(for: resolver)
        }
    }

    // ── Resolver deck (Now Playing "Playing From") ─────────────────────

    /// The resolver currently producing audio, for the Now Playing deck.
    @MainActor var activeResolverName: String {
        if let shown = SourceReselection.shared.pickerShownResolver(
            playingResolver: currentTrack?.resolver,
            pendingPick: isStarting ? pendingSourcePick : nil,
            currentTrackId: currentTrack?.id
        ), !shown.isEmpty, shown != currentTrack?.resolver {
            return shown
        }
        // Android parity: the deck shows `track.resolver` — the resolver actually
        // playing, stamped onto `currentTrack` by `trackWithResolvedSources` after
        // the (gated) route. Prefer it so the deck reflects the real played source
        // instead of reverse-engineering it from the engine (which collapses every
        // AVPlayer source to a hardcoded "localfiles"). Fall back to engine
        // inference only while the very first route is still in flight.
        if let r = currentTrack?.resolver, !r.isEmpty { return r }
        switch activeEngine {
        case .spotify: return "spotify"
        case .musicKit: return "applemusic"
        case .soundCloud: return "soundcloud"
        case .bandcamp: return "bandcamp"
        case .avPlayer:
            // AVPlayer plays soundcloud / localfiles / direct — surface the
            // best cached URL-based source for the current track.
            guard let t = currentTrack,
                  let srcs = resolverCache.cached(artist: t.artist, title: t.title, album: t.album)
            else { return "localfiles" }
            return srcs.first(where: { ["bandcamp", "localfiles", "direct"].contains($0.resolver) })?.resolver ?? "localfiles"
        case .browser:
            // The stream:false source we opened (Bandcamp et al).
            guard let t = currentTrack,
                  let srcs = resolverCache.cached(artist: t.artist, title: t.title, album: t.album)
            else { return "bandcamp" }
            return srcs.first(where: { nonStreamingResolvers.contains($0.resolver) })?.resolver ?? "bandcamp"
        }
    }

    /// The deck's selectable sources: resolvers with a source for the current
    /// track that can play, in the user's resolver order (as Android's).
    @MainActor func availableResolvers() -> [String] {
        guard let t = currentTrack,
              let srcs = resolverCache.cached(artist: t.artist, title: t.title, album: t.album)
        else { return [] }
        // Sources that can play, one per resolver, in the user's order (shared, #587).
        return SourceReselection.shared.switchableSources(sources: srcs, order: ResolverPrefs.shared.order, notPlaying: Array(ResolverPrefs.shared.notPlaying))
            .map { $0.resolver }
    }

    /// Hand the shared process audio session off when the active engine changes
    /// (#322). Only OUR AVPlayer holds a non-mixable session; Spotify and Apple
    /// Music run on a MIXABLE session + a silent keepalive so the app survives
    /// backgrounding without interrupting them (Android external-playback
    /// parity). Also stops the previous engine's audio so two never overlap.
    @MainActor
    private func applyEngineHandoff(from previousEngine: PlaybackEngineKind, to kind: PlaybackEngineKind) async {
        guard previousEngine != kind else { return }
        // Leaving an embedded player halts it (it's never left paused). Moving
        // between the two keeps WebKit's audio session: they share the hold.
        if previousEngine == .soundCloud { soundCloud.stop(keepAudioSession: kind == .bandcamp) }
        if previousEngine == .bandcamp { await bandcamp.stop(keepAudioSession: kind == .soundCloud) }
        switch kind {
        case .avPlayer:
            // Our own audio — drop the external keepalive; player.play()
            // (startAVPlaybackWhenReady) reconfigures the session to local mode.
            keepAlive.stop()
            if previousEngine == .musicKit { musicKit.pause() }
            if previousEngine == .spotify { await spotify.pause() }
        case .musicKit:
            // Apple Music via ApplicationMusicPlayer. Stop our AVPlayer audio,
            // keep the session NON-mixable (what MusicKit wants), and run the
            // silent keepalive: AM's audio renders OUT OF PROCESS
            // (RemotePlayerService), so from iOS's background-execution view our
            // app isn't "producing audio" and gets suspended — freezing the
            // IosMusicKitPlayer tick loop so the track never auto-advances until
            // you foreground (#322). Our silent AVAudioEngine keeps the app
            // alive so the tick loop runs and advances in the background. (The
            // earlier once-a-second AM stutter was the DOUBLED keepalive from a
            // second coordinator — now impossible via the AppPlayback singleton.)
            player.haltAudio()
            if previousEngine == .spotify { await spotify.pause() }
            IosAudioSession.configureForAppleMusic()
            keepAlive.start()
        case .spotify:
            // Spotify plays in its own app — mixable session + keepalive so we
            // neither interrupt it nor get suspended (breaking auto-advance).
            player.haltAudio()
            if previousEngine == .musicKit { musicKit.pause() }
            IosAudioSession.configureForSpotify()
            keepAlive.start()
        case .soundCloud:
            // SoundCloud's widget (#495): WebKit plays it out of process, so as
            // for Apple Music, a mixable session + the silent keepalive keep the
            // app alive in the background for the widget's events and
            // auto-advance.
            player.haltAudio()
            if previousEngine == .musicKit { musicKit.pause() }
            if previousEngine == .spotify { await spotify.pause() }
            IosAudioSession.configureForSoundCloud()
            keepAlive.start()
        case .bandcamp:
            // Bandcamp's embed (#513): out of process like SoundCloud's widget,
            // with the same session and keepalive. Coming from SoundCloud the
            // previous engine's already stopped above.
            player.haltAudio()
            if previousEngine == .musicKit { musicKit.pause() }
            if previousEngine == .spotify { await spotify.pause() }
            IosAudioSession.configureForSoundCloud()
            keepAlive.start()
        case .browser:
            keepAlive.stop()
        }
    }

    /// Resume the currently-active engine after a resumable audio-session
    /// interruption ended (#322 — wired from `IosAudioSessionMonitor`). For the
    /// external engines this ALSO re-activates the session and re-arms the silent
    /// keepalive: an interruption stops our `AVAudioEngine`, and if we don't
    /// restart it the app is suspended and background auto-advance stops.
    @MainActor
    private func resumeActiveEngine() {
        switch activeEngine {
        case .avPlayer:
            if !player.isPlaying { player.play() }
        case .musicKit:
            IosAudioSession.configureForAppleMusic()
            keepAlive.restart()
            musicKit.resume()
        case .spotify:
            Task { @MainActor in
                IosAudioSession.configureForSpotify()
                keepAlive.restart()
                await spotify.resume()
                spotifyPlaying = spotify.isPlaying
            }
        case .soundCloud:
            IosAudioSession.configureForSoundCloud()
            keepAlive.restart()
            soundCloud.play()
        case .bandcamp:
            IosAudioSession.configureForSoundCloud()
            keepAlive.restart()
            bandcamp.play()
        case .browser:
            break
        }
    }

    /// Switch the current track to a specific resolver's source (deck tap):
    /// re-route the SAME track through the existing router with just that
    /// source, so playback moves to the chosen service.
    @MainActor func switchResolver(_ resolver: String) {
        guard let t = currentTrack,
              let srcs = resolverCache.cached(artist: t.artist, title: t.title, album: t.album),
              srcs.contains(where: { $0.resolver == resolver && !$0.noMatch && !$0.purchaseOnly })
        else { return }
        // Android parity (switchSource → playTrackInternal(switched, skipReselect=true)):
        // restart the song from 0:00 on the picked source via the shared play path,
        // which stops the old engine, runs the engine handoff, and shows the buffering
        // spinner. Pass the CURRENT track (no optimistic restamp): playTrack flips the
        // "Playing From" label to the picked resolver only on a confirmed `.played`, so
        // a switch to a source that can't actually play leaves the label — and playback
        // — on the current source instead of showing a resolver that isn't playing (the
        // "selection updates but nothing plays" symptom, #287). The deck still shows the
        // pick at once, as a separate display state (`pendingSourcePick`) dropped when
        // the start ends, and the play button spins meanwhile (`isStarting`).
        playTrack(t, forcedResolver: resolver)
    }

    init(
        player: IosAVPlayer,
        musicKit: IosMusicKitPlayer,
        spotify: IosSpotifyConnect,
        soundCloud: IosSoundCloudWidget = IosSoundCloudWidget(),
        bandcamp: IosBandcampEmbed = IosBandcampEmbed(),
        resolverCache: IosTrackResolverCache,
        installLifecycleMonitor: Bool = true
    ) {
        self.player = player
        self.musicKit = musicKit
        self.spotify = spotify
        self.soundCloud = soundCloud
        self.bandcamp = bandcamp
        self.bandcamp.audioHold = soundCloud
        self.resolverCache = resolverCache
        // Auto-advance: both engines pull the next queued track when the
        // current one ends. AVPlayer fires onTrackEnded from its end
        // notification; MusicKit fires it from its state-polling loop
        // (ApplicationMusicPlayer has no native end callback).
        self.player.onTrackEnded = { [weak self] in
            self?.autoAdvance()
        }
        self.player.onPlaybackFailed = { [weak self] atSec, durationSec, started, tag in
            // Called on the main queue (the item's KVO hops there; the
            // notification is delivered on `.main`).
            MainActor.assumeIsolated { self?.avPlaybackFailed(atSec: atSec, durationSec: durationSec, started: started, tag: tag) }
        }
        // A track that plays frees its stale-source attempt (#980). On the
        // main queue (the periodic time observer's).
        self.player.onStartedPlaying = { [weak self] tag in
            MainActor.assumeIsolated {
                guard let self, tag == self.playRequestCount, let id = self.currentTrack?.id else { return }
                IosContainer.companion.shared.staleStreamPlaying(trackId: id)
            }
        }
        self.musicKit.onTrackEnded = { [weak self] in
            self?.autoAdvance()
        }
        // A slider moved: apply it to what plays now when it's that
        // resolver's track, after 250 ms of quiet (one Spotify request per drag).
        volumeObserver = NotificationCenter.default.addObserver(
            forName: IosVolumeOffsets.changed, object: nil, queue: .main) { [weak self] note in
            guard let resolver = note.userInfo?["resolver"] as? String else { return }
            MainActor.assumeIsolated { self?.reapplyVolumeLive(resolver) }
        }
        self.soundCloud.onTrackEnded = { [weak self] in
            self?.autoAdvance()
        }
        // SoundCloud's lock-screen buttons arrive through WebKit's Media
        // Session (the page), not MPRemoteCommandCenter.
        self.soundCloud.onRemoteCommand = { [weak self] command in
            guard let self else { return }
            switch command {
            // Bandcamp's track too: this page holds the audio session for it, and
            // WebKit can show this page's lock screen instead of Bandcamp's.
            case "play":
                // A track no engine holds (its page was halted): Play loads
                // it, through `togglePlayPause` (which asks the listener and
                // checks `heldForListener` first).
                if !self.isPlaying, !self.isStarting, self.loadOnPlayTarget != nil {
                    self.togglePlayPause()
                    return
                }
                // A user's resume, as `togglePlayPause` reports it.
                if !self.isPlaying, !self.isStarting, self.onUserAction?(.resume) == true { return }
                if !self.isPlaying, self.heldForListener { return }
                Task { @MainActor in
                    if self.activeEngine == .bandcamp { self.bandcamp.play() } else { self.soundCloud.play() }
                }
            case "pause":
                if self.isPlaying { _ = self.onUserAction?(.pause) }
                Task { @MainActor in
                    if self.activeEngine == .bandcamp { self.bandcamp.pause() } else { self.soundCloud.pause() }
                }
            case "next": self.skipNext()
            case "previous": self.skipPrevious()
            default: break
            }
        }
        self.soundCloud.onRemoteSeek = { [weak self] seconds in self?.seek(to: seconds) }
        self.bandcamp.onTrackEnded = self.soundCloud.onTrackEnded
        self.bandcamp.onRemoteCommand = self.soundCloud.onRemoteCommand
        self.bandcamp.onRemoteSeek = { [weak self] seconds in self?.seek(to: seconds) }
        // Lock screen / Control Center / CarPlay: remote commands drive the
        // coordinator (whichever engine is playing), and the local player's
        // info is published from one place. The Dev-tab smoke-test coordinator
        // (installLifecycleMonitor: false) doesn't register a second set.
        // Every coordinator is created on the main actor.
        if installLifecycleMonitor {
            let publisher = MainActor.assumeIsolated { NowPlayingPublisher(coordinator: self) }
            self.nowPlaying = publisher
            self.player.onNowPlayingChanged = { [weak publisher] in
                Task { @MainActor in publisher?.refresh(force: true) }
            }
        }
        // #322: observe audio-session interruptions and resume the active engine
        // after a resumable interruption (e.g. a phone call). The observer fires
        // on .main; hop onto the main actor to touch engine state. ONLY the
        // primary (AppPlayback) coordinator installs this — the Dev-tab smoke-test
        // coordinator passes false so we don't get two monitors (a stray resume
        // on the idle Dev player).
        if installLifecycleMonitor {
            // Start watching the network now, so a play that fails offline
            // knows it (the monitor's first update arrives asynchronously).
            _ = IosNetworkStatus.shared
            let monitor = IosAudioSessionMonitor()
            monitor.onShouldResume = { [weak self] in
                Task { @MainActor in self?.resumeActiveEngine() }
            }
            self.audioMonitor = monitor
            // A plug-in named a new source for a dead one (#980): Swift's
            // halves of saving it (the rows and the shared queue are Kotlin's).
            // Both called on the main thread. The cache changes at once, so
            // the replay that follows reads the new source.
            IosContainer.companion.shared.setStaleSourceSaver(
                cache: { [resolverCache] key, fresh in
                    MainActor.assumeIsolated { resolverCache.replace(key: key, source: fresh) }
                },
                currentTrack: { [weak self] heal in
                    MainActor.assumeIsolated {
                        guard let self else { return }
                        if let track = self.currentTrack { self.currentTrack = heal(track) }
                        // The saver healed the shared queue just before: Up Next
                        // and the persisted queue pick it up here.
                        self.syncSnapshot()
                    }
                })
        }
        // Refresh the stream:false resolver set from plugin capabilities (the
        // seeded "bandcamp" default covers the pre-load window).
        Task { @MainActor [weak self] in
            if let ids = try? await IosContainer.companion.shared.nonStreamingResolverIds(), !ids.isEmpty {
                self?.nonStreamingResolvers = Set(ids.map { String(describing: $0) })
            }
        }
        // Scrobbling (#193): publish playback snapshots to the shared
        // ScrobbleManager (LB / Last.fm / Libre.fm). Engine-agnostic 1s tick —
        // the unified getters abstract AVPlayer / MusicKit / Spotify. The shared
        // manager handles now-playing + the max(30s, min(½,4m)) threshold and
        // the scrobbling-enabled gate, exactly like Android.
        let scrobbleContainer = IosContainer.companion.shared
        scrobbleContainer.startScrobbling()
        scrobbleContainer.startRecentContexts(queueManager: queueManager)
        scrobblePublishTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                if let self {
                    scrobbleContainer.updateScrobbleState(
                        currentTrack: self.currentTrack,
                        isPlaying: self.isPlaying,
                        positionMs: Int64(self.currentTime * 1000),
                        durationMs: Int64(self.duration * 1000)
                    )
                    // #322: warm the next track's Apple Music `Song` in the last
                    // 30 s so its play() skips the ~1.6s catalog fetch.
                    self.prefetchNextIfNeeded()
                    // Track changes, artwork that resolved late, and drift.
                    self.nowPlaying?.refresh()
                    // #567: where the track is, for a queue restored after iOS ends the app.
                    self.savePositionIfDue()
                    // Home's Jump back in leaves out what's playing (shared `isActiveContext`).
                    scrobbleContainer.updateHomePlayback(
                        context: self.playbackContext,
                        isPlaying: self.isPlaying && !self.isStarting
                    )
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }

    /// Pre-fetch the NEXT queued track's Apple Music catalog `Song` when the
    /// current track is in its last 30 s (shared `NextTrackPreparation`, the
    /// window Android readies the next track in), so the boundary `play()`
    /// skips the ~1.6s `MusicCatalogResourceRequest` (#322 trace). One-shot per current track; fire-and-forget; a plain catalog REST
    /// lookup that never touches `ApplicationMusicPlayer`, so it can't disrupt
    /// the outgoing Spotify or Apple Music stream. Only fires when the next
    /// track will actually route to Apple Music (has an `appleMusicId`).
    @MainActor
    private func prefetchNextIfNeeded() {
        // The last 30 s, as Android readies the next track (shared, #594).
        guard !prefetchedNextForCurrentTrack, isPlaying,
              NextTrackPreparation.shared.shouldPrepareNext(
                positionMs: Int64(currentTime * 1000), durationMs: Int64(duration * 1000)),
              let next = upNext.first else { return }
        prefetchedNextForCurrentTrack = true
        Task { @MainActor in
            // The queue already resolved title/artist → appleMusicId; read that
            // (cache hit, instant), falling back to a live resolve on a miss.
            var ranked = resolverCache.cached(artist: next.artist, title: next.title, album: next.album)
            if ranked == nil || ranked!.isEmpty {
                ranked = (try? await container.resolveSources(
                    artist: next.artist, title: next.title, album: next.album,
                    spotifyId: next.spotifyId, appleMusicId: next.appleMusicId,
                    // #402: an exact ISRC / recording-MBID match scores 1.0.
                    targetIsrc: next.isrc, targetMbid: next.recordingMbid)) ?? []
            }
            let amId = (ranked ?? []).first { $0.resolver == "applemusic" && !$0.noMatch }?.appleMusicId
                ?? next.appleMusicId
            guard let amId, !amId.isEmpty else { return }
            await musicKit.prefetch(appleMusicId: amId)
        }
    }

    /// Engine-agnostic play/pause toggle for the mini player + Now Playing.
    func togglePlayPause() {
        // A resume (nothing playing or starting): the listener may play
        // something else instead (Listen Along's held friend track).
        let wasPlaying = isPlaying
        if !wasPlaying, !isStarting, onUserAction?(.resume) == true { return }
        if wasPlaying { _ = onUserAction?(.pause) }
        // Held for the listener: nothing to resume, and the track isn't
        // replayed (Android plays only its silent loop there).
        if !wasPlaying, heldForListener {
            NSLog("QUEUE play ignored: '%@' is held for Listen Along", currentTrack?.title ?? "")
            return
        }
        // No track on screen (the queue ended and the track was cleared):
        // nothing to start, so don't resume the last engine (shared, #617).
        if LoadOnPlayKt.playStartsNothing(hasCurrentTrack: currentTrack != nil, isPlaying: wasPlaying,
                                          isStarting: isStarting) {
            NSLog("QUEUE play ignored: no track")
            return
        }
        // Nothing loaded for the track on screen (the shared `LoadOnPlay`: a
        // restored queue, or stopped because nothing could play it): start it
        // at the slot's position (#567), on the source picked by hand if one was.
        if !isStarting {
            if let load = loadOnPlayTarget {
                let resumeAtSec = Double(load.positionMs) / 1000
                NSLog("QUEUE Play loads '%@' (%@) at %.1f s%@", load.track.title, load.why.name, resumeAtSec,
                      load.pickedResolver.map { " on \($0)" } ?? "")
                startedAtPositionFor = nil
                // A restored listen already scrobbled resumes as submitted (#657).
                if resumeAtSec > 0, load.continuesScrobbled {
                    IosContainer.companion.shared.scrobbleManager.continueScrobbledListen(trackId: load.track.id)
                }
                playTrack(load.track, forcedResolver: load.pickedResolver, aimedAtSec: resumeAtSec, fromLoadOnPlay: true)
                if resumeAtSec > 0 { seekOnceStarted(trackId: load.track.id, toSec: resumeAtSec) }
                return
            }
            // A slot for a track that's no longer current is stale.
            loadOnPlay = nil
        }
        switch activeEngine {
        case .avPlayer:
            player.isPlaying ? player.pause() : player.play()
        case .musicKit:
            // Resume in place rather than re-playing by id (which restarts
            // the track from 0). pause()/resume() are @MainActor.
            Task { @MainActor in
                if musicKit.isPlaying { musicKit.pause() } else { musicKit.resume() }
            }
        case .spotify:
            // Control the Spotify Connect session over the Web API
            // (pause / resume) — NOT a local engine.
            Task { @MainActor in
                if spotify.isPlaying { await spotify.pause() } else { await spotify.resume() }
                spotifyPlaying = spotify.isPlaying
                // Watch a user pause for a resume outside Parachord (#666).
                spotifyUserPausedAt = spotifyPlaying ? nil : Date()
                spotifyResumeCheckedAt = nil
            }
        case .soundCloud:
            Task { @MainActor in
                if soundCloud.isPlaying { soundCloud.pause() } else { soundCloud.play() }
            }
        case .bandcamp:
            Task { @MainActor in
                if bandcamp.isPlaying { bandcamp.pause() } else { bandcamp.play() }
            }
        case .browser:
            // Re-open the track's page (playback happens in the browser).
            if let url = browserUrl, let u = URL(string: url) {
                Task { @MainActor in _ = await UIApplication.shared.open(u) }
            }
        }
    }

    /// Establish a new queue and start playing the track at
    /// `startIndex`. Mirrors `PlaybackEngine.setQueue`. [shuffle] overrides
    /// the current shuffle setting (the car's Shuffle rows); nil keeps it.
    /// A track row's source icon was tapped (#760): the next play of that track
    /// (by title and artist) starts from `resolver`, as the Now Playing deck's
    /// pick does. The row then runs its usual play (one track, or the list from
    /// that row), so the queue and its context are those of a tap on the row,
    /// as desktop's `onPlay(resolverId)`. Any other track's play drops it.
    func pickSourceForNextPlay(title: String, artist: String, resolver: String) {
        nextPlaySourcePick = (Self.sourcePickKey(title, artist), resolver)
    }

    @ObservationIgnored private var nextPlaySourcePick: (key: String, resolver: String)?

    private static func sourcePickKey(_ title: String, _ artist: String) -> String {
        "\(title.lowercased().trimmingCharacters(in: .whitespaces))|\(artist.lowercased().trimmingCharacters(in: .whitespaces))"
    }

    func setQueue(_ tracks: [Track], startIndex: Int, context: PlaybackContext? = nil, shuffle: Bool? = nil) {
        // Spinoff (#231): the user starting their own playback ends any active
        // spinoff (it's not the pool driving this setQueue). Exclude the spinoff's
        // own context so beginSpinoff's setContext path isn't mistaken for takeover.
        if spinoffMode, context?.type != "spinoff" { exitSpinoff() }
        // The user playing something else ends a Listen Along session at once.
        if context?.type != ListenAlongController.listenAlongContext { _ = onUserAction?(.playSomethingElse) }
        // The track it replaces goes to history, so Previous reaches it (#605).
        let toPlay = queueManager.setQueue(
            tracks: tracks,
            startIndex: Int32(startIndex),
            context: context,
            shuffle: shuffle ?? shuffleEnabled,
            outgoing: currentTrack
        )
        playedSinceWrap = false
        syncSnapshot()
        if let track = toPlay {
            playTrack(track)
        }
    }

    /// Next button, lock screen, CarPlay, chat: move on one track (wraps to
    /// the start under repeat all, see `advance(_:)`).
    func skipNext() {
        // The listener took over (Listen Along restored the user's queue):
        // that play is the answer, so don't skip it as well.
        if onUserAction?(.skip) == true { return }
        advance(.nextPressed)
    }

    /// The one advance path, following the shared `advanceAction` (Android's
    /// `skipNextInternal` does the same). A listener (Listen Along) owns a
    /// track that ended (`onTrackFinished`); a spinoff pool comes next (#231:
    /// on exhaustion it exits and the untouched queue resumes); then the queue
    /// and repeat mode decide.
    private func advance(_ trigger: AdvanceTrigger) {
        if trigger == .trackEnded, let hook = onTrackFinished {
            let requestsBefore = playRequestCount
            if hook() {
                if playRequestCount == requestsBefore { holdEndedTrack() }
                return
            }
        }
        if advanceSpinoff() { return }
        let action = QueueAdvancePolicyKt.advanceAction(
            trigger: trigger,
            repeatMode: repeatMode,
            hasNext: queueManager.hasNext,
            hasCurrent: currentTrack != nil,
            playedSinceWrap: playedSinceWrap
        )
        NSLog("QUEUE advance \(trigger.name) → \(action.name)")
        // A track outside the repeat-all lap (a spinoff pool track, history
        // from before a cleared queue) stays out of it; the shared
        // QueueManager decides.
        if !queueManager.currentInLap && action != .replayCurrent {
            NSLog("QUEUE '%@' isn't in the repeat-all lap; keeping it out", currentTrack?.title ?? "")
        }
        var next: Track?
        switch action {
        case .playNext: next = queueManager.skipNext(currentTrack: currentTrack)
        case .replayCurrent: next = currentTrack
        case .wrapToStart:
            next = queueManager.wrapToStart(currentTrack: currentTrack)
            playedSinceWrap = false
        default: next = nil
        }
        guard let next else {
            stopAtEndOfQueue()
            return
        }
        syncSnapshot()
        playTrack(next, advancing: true)
    }

    /// The listener (Listen Along) handled the end of the current track and
    /// started no play (it waits for its next poll): the track stays on screen,
    /// not playing, and nothing advances or clears. Its engine is paused (so
    /// Spotify can't run on into the album's next song) but the silent
    /// keepalive and the embeds' audio hold stay, so the app keeps running in
    /// the background and the next poll can still start the friend's track.
    /// Play does nothing meanwhile (`heldForListener`). The pause is dropped if
    /// a play was requested meanwhile.
    private func holdEndedTrack() {
        guard let track = currentTrack else { return }
        NSLog("QUEUE '%@' ended; holding it on screen", track.title)
        heldForListener = true
        loadOnPlay = nil
        let requests = playRequestCount
        Task { @MainActor in
            guard playRequestCount == requests, currentTrack?.id == track.id else { return }
            await holdForListener()
        }
    }

    /// The listener let go of a held track (its session ended without playing
    /// anything else): Play loads the track again, as for any stopped track.
    func releaseListenerHold() {
        guard heldForListener else { return }
        heldForListener = false
        loadOnPlay = currentTrack.map { track in
            let picked = pick(for: track)
            return LoadOnPlay(track: track, positionMs: 0, skipReselect: picked != nil, why: .failed, pickedResolver: picked, continuesScrobbled: false)
        }
    }

    /// Pause whichever engine is playing for a listener waiting to play its
    /// next track, keeping the keepalive running (unlike `haltActiveEngine`).
    @MainActor
    private func holdForListener() async {
        switch activeEngine {
        case .avPlayer: player.pause()
        case .musicKit: musicKit.pause()
        case .spotify: await spotify.pause(); spotifyPlaying = false
        case .soundCloud: soundCloud.pause()
        case .bandcamp: bandcamp.pause()
        case .browser: break
        }
    }

    /// Stop and take the current track off screen, as at the end of the queue
    /// (it goes to history, so Previous reaches it). For a listener whose
    /// session ended at a song's end with nothing to go back to.
    func stopAndClear() {
        stopAtEndOfQueue()
    }

    /// The queue ran out: stop. The track leaves the screen and the external
    /// session is released (#322).
    private func stopAtEndOfQueue() {
        let engine = activeEngine
        Task { @MainActor in
            switch engine {
            case .musicKit: musicKit.pause()
            case .spotify: await spotify.pause(); spotifyPlaying = false
            case .soundCloud: soundCloud.stop()
            case .bandcamp: await bandcamp.stop()
            case .avPlayer, .browser: break
            }
        }
        keepAlive.stop()
        player.stop()
        // The cleared track goes to history, so Previous goes back to it
        // rather than to the track before it.
        if let last = currentTrack { queueManager.pushToHistory(track: last) }
        currentTrack = nil
        syncSnapshot()
    }

    /// Previous: past the first few seconds (or with no history) it restarts
    /// the track, else it goes back one (shared `previousAction`).
    func skipPrevious() {
        if onUserAction?(.skip) == true { return }
        // With no current track (the queue ran out and was cleared) the
        // active engine is stopped but still reports its stale position, which
        // would read as "past the first seconds" and restart a stopped engine
        // instead of playing the track just pushed to history.
        // A track no engine holds measures from its slot's position (shared
        // `positionForPrevious`), not from an engine that holds nothing.
        let slot = loadOnPlayTarget
        let playerPositionMs: Int64 = (currentTrack != nil && currentTime.isFinite) ? Int64(currentTime * 1000) : 0
        let action = QueueAdvancePolicyKt.previousAction(
            positionMs: LoadOnPlayKt.positionForPrevious(
                playerPositionMs: playerPositionMs, pending: loadOnPlay, currentTrackId: currentTrack?.id),
            hasPrevious: queueManager.hasPrevious
        )
        guard action == .playPrevious,
              let prev = queueManager.skipPrevious(currentTrack: currentTrack) else {
            if let slot {
                // Restart without playing: Play then starts it from the top,
                // and a relaunch doesn't bring the old position back.
                NSLog("QUEUE Previous restarts '%@' from the top; nothing plays", slot.track.title)
                setLoadOnPlayPosition(slot.restartedFromTop())
            } else {
                seek(to: 0)
            }
            return
        }
        syncSnapshot()
        playTrack(prev)
    }

    /// User tapped a track in the up-next list.
    func playFromQueue(_ index: Int) {
        guard let track = queueManager.playFromQueue(
            index: Int32(index),
            currentTrack: currentTrack
        ) else { return }
        _ = onUserAction?(.playSomethingElse)
        syncSnapshot()
        playTrack(track)
    }

    /// Whether shuffle may change now (shared `shuffleAllowed`): not during a
    /// spinoff or Listen Along, whose queue isn't the user's to reorder.
    var shuffleAllowed: Bool {
        SpinoffSessionKt.shuffleAllowed(spinoffMode: spinoffMode, playbackContextType: playbackContext?.type)
    }

    /// Flip shuffle. Returns false, changing nothing, when `shuffleAllowed` is false.
    @discardableResult
    func toggleShuffle() -> Bool {
        guard shuffleAllowed else {
            NSLog("SHUFFLE refused: spinoff or Listen Along")
            return false
        }
        shuffleEnabled = queueManager.toggleShuffle()
        syncSnapshot()
        return true
    }

    /// Set shuffle on or off. True when shuffle is now `enabled`; false when
    /// refused (`shuffleAllowed`).
    @discardableResult
    func setShuffle(_ enabled: Bool) -> Bool {
        if shuffleEnabled == enabled { return true }
        return toggleShuffle()
    }

    /// Whether repeat may change now: not during Listen Along, which follows
    /// the friend rather than the queue.
    var repeatAllowed: Bool {
        playbackContext?.type != ListenAlongController.listenAlongContext
    }

    /// Cycle repeat off → all → one → off (#221, shared `nextRepeatMode`).
    /// Refused during Listen Along (`repeatAllowed`).
    func cycleRepeatMode() {
        guard repeatAllowed else {
            NSLog("REPEAT refused: Listen Along")
            return
        }
        repeatMode = QueueAdvancePolicyKt.nextRepeatMode(mode: repeatMode)
    }

    /// A track ENDED (wired to every engine's onTrackEnded).
    func autoAdvance() {
        advance(.trackEnded)
    }

    func clearQueue() {
        queueManager.clearQueue(outgoing: nil, next: nil)
        syncSnapshot()
    }

    /// Give a queue back paused: `tracks` become the queue in `context`, the
    /// first one is on screen, paused, with nothing loaded, and Play starts it
    /// (a `RESTORED` `loadOnPlay`, as for the queue restored at launch). For a listener
    /// whose session ended while the user had paused.
    func setQueuePaused(_ tracks: [Track], context: PlaybackContext?) {
        guard let track = queueManager.setQueue(
            tracks: tracks, startIndex: 0, context: context, shuffle: shuffleEnabled,
            outgoing: currentTrack) else { return }
        NSLog("QUEUE given back paused at '%@'", track.title)
        playedSinceWrap = false
        heldForListener = false
        currentTrack = track
        loadOnPlay = LoadOnPlay(track: track, positionMs: 0, skipReselect: false, why: .restored, pickedResolver: nil, continuesScrobbled: false)
        syncSnapshot()
    }

    /// Remove a single track from the up-next queue by its upNext index (#220).
    /// Same index space as playFromQueue.
    func removeFromQueue(_ index: Int) {
        queueManager.removeFromQueue(index: Int32(index))
        syncSnapshot()
    }

    /// Drag-reorder an up-next item (#220). `to` is the destination in the
    /// shared QueueManager's POST-removal index space — callers translating from
    /// SwiftUI's `.onMove` (pre-removal `toOffset`) must adjust before calling.
    func moveInQueue(from: Int, to: Int) {
        queueManager.moveInQueue(fromIndex: Int32(from), toIndex: Int32(to))
        syncSnapshot()
    }

    /// Insert a track right after the current one (context-menu "Play Next").
    func playNext(_ track: Track) { playNext([track]) }

    func playNext(_ tracks: [Track]) {
        queueManager.insertNext(tracks: tracks)
        syncSnapshot()
    }

    /// Append a track to the end of the queue (context-menu "Add to Queue").
    func addToQueue(_ track: Track) { addToQueue([track]) }

    func addToQueue(_ tracks: [Track]) {
        queueManager.addToQueue(tracks: tracks)
        syncSnapshot()
    }

    /// Play (or restart) a track. When [forcedResolver] is set the user explicitly
    /// picked a source in the Now Playing deck: play ONLY that resolver's cached
    /// source and skip the active-resolver re-gate — Android's
    /// `switchSource → playTrackInternal(switched, skipReselect = true)`. Reusing
    /// this path (not a bespoke router call) guarantees the switch stops the old
    /// engine, restarts the song from 0:00 on the chosen source, shows the
    /// buffering spinner, and runs the engine handoff.
    ///
    /// [advancing]: the queue (or a spinoff) is moving on, so a track no source
    /// can play is skipped rather than reported (desktop `autoSkipIfAdvancing`).
    ///
    /// [aimedAtSec]: where the caller will seek once it plays (a restored
    /// track's first play, #567). A failed start keeps it, so the next Play
    /// still resumes there (the shared `failedLoad`).
    ///
    /// [fromLoadOnPlay]: Play on a track no engine holds. Its [forcedResolver]
    /// is the slot's picked resolver, a retry rather than a deck switch, so a
    /// failure stops on the track for Play like any other (a failed deck
    /// switch leaves the playback that was going on as it was).
    ///
    /// [excludingResolvers]: resolvers already tried that failed pre-play for this
    /// track; [didLiveResolve]: whether a live re-resolve has already run in this
    /// fallback chain; [liveResolvedSources]: candidates returned by that live
    /// re-resolve for subsequent AVPlayer hops; [fallbackContext]: failure context
    /// carried across fallback hops if no other source plays.
    private func playTrack(_ track: Track, forcedResolver: String? = nil, advancing: Bool = false,
                           aimedAtSec: Double = 0, fromLoadOnPlay: Bool = false,
                           excludingResolvers: Set<String> = [], didLiveResolve: Bool = false,
                           liveResolvedSources: [ResolvedSource] = [],
                           fallbackContext: FallbackContext? = nil) {
        // A track row's source icon picked where this track plays from (#760):
        // play it forced to that resolver, as the Now Playing deck does.
        let pick = nextPlaySourcePick
        nextPlaySourcePick = nil
        if forcedResolver == nil, !advancing, !fromLoadOnPlay, let pick,
           pick.key == Self.sourcePickKey(track.title, track.artist) {
            playTrack(track, forcedResolver: pick.resolver, aimedAtSec: aimedAtSec)
            return
        }
        currentTrack = track
        loadOnPlay = nil
        heldForListener = false
        playRequestCount += 1
        // This play's number: the AVPlayer item it loads carries it, so an
        // earlier load's late failure isn't booked against this track.
        let request = playRequestCount
        let deckSwitch = forcedResolver != nil && !fromLoadOnPlay
        // A deck switch shows its pick while it starts; any other play drops it.
        pendingSourcePick = deckSwitch ? PendingSourcePick(trackId: track.id, resolver: forcedResolver!) : nil
        // The start a pre-start AVPlayer failure belongs to (`avPlaybackFailed`).
        latestStart = (request: playRequestCount, trackId: track.id,
                       aimedAtMs: Int64(aimedAtSec * 1000), pickedResolver: forcedResolver,
                       deckSwitch: deckSwitch, advancing: advancing, sources: [],
                       excludingResolvers: excludingResolvers, didLiveResolve: didLiveResolve,
                       liveResolvedSources: liveResolvedSources, fallbackContext: fallbackContext)
        onTrackStarting?(track)
        // An explicit play (a tap, Play on a stopped track) starts a new run of
        // unplayable tracks; only the queue moving on adds to one.
        if !advancing { unplayableRun.reset() }
        // New track → re-arm the next-track Apple Music pre-fetch (#322).
        prefetchedNextForCurrentTrack = false
        // Refresh whether spinoff is available for this track (#231) — no-op during
        // spinoff (the pool tracks don't re-check; the Spinoff button shows "exit").
        checkSpinoffAvailability(for: track)
        isStarting = true
        // Supersede any in-flight start so only the LATEST request reaches the
        // router (rapid tap B-then-C before B resolves; or a user tap racing an
        // auto-advance skipNext). Two starts each awaiting resolution would both
        // call router.play → ApplicationMusicPlayer.play(), and the second
        // interrupts the first's queue, silently dropping a track.
        avReadyTask?.cancel()
        avReadyTask = nil
        playTask?.cancel()
        playTask = Task { @MainActor in
            // Enrich the recording MBID in the background at playback start
            // (mirrors Android's PlaybackController.enrichInBackground, #215) so
            // it's cached/persisted by scrobble time and the scrobble path's
            // getRecordingMbid hits the cache instead of a live mapper call.
            // Unconditional + fire-and-forget, so it covers every engine
            // including the direct-URL fast path below.
            container.enrichTrackMbidInBackground(track: track)

            let cachedEntry = resolverCache.cached(artist: track.artist, title: track.title, album: track.album)
            // Only a plug-in library's sources so far (#872): route by them. The
            // play fill (`fillLocalPlay`, after the play started) is the one
            // resolve that finds its other sources: a server's song counts as local.

            // The resolver this play is forced to. A slot's pick whose source
            // the cache no longer holds is dropped: the retry re-selects, so
            // Play can't loop on a source that's gone.
            var forced = forcedResolver
            if let f = forced, fromLoadOnPlay,
               !(cachedEntry ?? []).contains(where: { $0.resolver == f && !$0.noMatch && !$0.purchaseOnly }) {
                NSLog("QUEUE '%@': picked source %@ is gone; re-selecting", track.title, f)
                forced = nil
                latestStart?.pickedResolver = nil
            }

            // Direct-URL fast path (e.g. already-resolved / Dev sample tracks):
            // play straight through AVPlayer, no resolver round-trip. Skipped for a
            // forced-resolver switch or once its resolver is excluded.
            let directResolver = track.resolver ?? "direct"
            let directPlayable = !excludingResolvers.contains(directResolver)
                && !excludingResolvers.contains("direct")
                && (track.resolver.map { PlaybackRouter.avPlayerResolvers.contains($0) } ?? true)
            let emptyEntryIsNone = fromLoadOnPlay
                && (track.resolver.map { PlaybackRouter.avPlayerResolvers.contains($0) } ?? false)
            if forced == nil, directPlayable, let url = track.sourceUrl, !url.isEmpty,
               cachedEntry == nil || (emptyEntryIsNone && cachedEntry!.isEmpty) {
                // Stop the engine that was playing, as the routed path does:
                // without this a Bandcamp or Apple Music track kept playing under
                // this one, and kept the lock screen / CarPlay.
                // activeEngine flips only after the handoff (which can suspend)
                // and a staleness check: a newer start during the handoff must
                // still see the engine that was actually playing.
                let previousEngine = activeEngine
                await applyEngineHandoff(from: previousEngine, to: .avPlayer)
                if Task.isCancelled || playRequestCount != request { return }
                activeEngine = .avPlayer
                player.load(url: url, title: track.title, artist: track.artist, resolver: directResolver, tag: request,
                            startAtSec: aimedAtSec)
                if Task.isCancelled || playRequestCount != request { return }
                if aimedAtSec > 0 { startedAtPositionFor = track.id }
                playingPick = nil
                // The URL couldn't even be loaded: `avPlaybackFailed` stopped
                // on the track already (or started a fallback).
                if avFailedLoad == request { isStarting = false; return }
                startAVPlaybackWhenReady(tag: request)
                isStarting = false
                return
            }

            // Filter excluded resolvers BEFORE deciding whether the cache is empty,
            // so a cache that only held failed resolvers (e.g. `[subsonic]`) or
            // only non-playable entries (e.g. `purchaseOnly`) falls through to
            // stored-ID routing or a live re-resolve excluding them.
            let filteredCache: [ResolvedSource]? = cachedEntry.map { sources in
                excludingResolvers.isEmpty ? sources : sources.filter { !excludingResolvers.contains($0.resolver) }
            }
            var ranked = filteredCache
            var liveSources = liveResolvedSources
            if container.playableSources(sources: ranked ?? []).isEmpty, !liveSources.isEmpty {
                let remaining = excludingResolvers.isEmpty
                    ? liveSources
                    : liveSources.filter { !excludingResolvers.contains($0.resolver) }
                if !container.playableSources(sources: remaining).isEmpty { ranked = remaining }
            }
            // Set when the play-time resolve couldn't answer (#566). A cached
            // entry counts as answered: it held sources when it was resolved.
            var resolversCouldNotAnswer = false
            var ranLiveResolve = didLiveResolve
            if let forced {
                // Manual deck switch (Android skipReselect=true): honor the user's
                // explicit pick — play ONLY that resolver's cached source, never
                // re-gate it back to the auto-best.
                // Its best source that can play (shared with Android, #587).
                ranked = SourceReselection.shared.sourceForSwitch(sources: cachedEntry ?? [], resolver: forced).map { [$0] } ?? []
            } else if container.playableSources(sources: ranked ?? []).isEmpty,
                      let stored = try? await container.storedIdRoute(track: track),
                      !stored.filter({ !excludingResolvers.contains($0.resolver) }).isEmpty {
                // Nothing resolved yet (a cold start from CarPlay, a restored
                // queue) and no service the user ranks above the track's stored
                // IDs could play: play at once from those IDs, and resolve fully
                // in the background so its badges show and the next play has
                // every source.
                let eligibleStored = excludingResolvers.isEmpty
                    ? stored
                    : stored.filter { !excludingResolvers.contains($0.resolver) }
                NSLog("QUEUE '%@': nothing resolved yet; routing by stored IDs (%@)", track.title,
                      eligibleStored.map { $0.resolver }.joined(separator: ", "))
                ranked = eligibleStored
                resolverCache.resolve(ResolveRequest(artist: track.artist, title: track.title, album: track.album,
                                                     spotifyId: track.spotifyId), order: 0)
            } else if (ranked == nil || ranked!.isEmpty || (!excludingResolvers.isEmpty && container.playableSources(sources: ranked!).isEmpty)) && !didLiveResolve {
                if !IosNetworkStatus.shared.isOnline {
                    ranked = []
                    resolversCouldNotAnswer = true
                } else {
                    ranLiveResolve = true
                    do {
                        let report = try await container.resolveSourcesReportExcluding(
                            artist: track.artist, title: track.title, album: track.album,
                            // Play-time fallback also benefits from the #211 hint when the
                            // track already carries streaming IDs.
                            spotifyId: track.spotifyId, appleMusicId: track.appleMusicId,
                            // #402: an exact ISRC / recording-MBID match scores 1.0.
                            targetIsrc: track.isrc, targetMbid: track.recordingMbid,
                            excludeResolvers: excludingResolvers)
                        liveSources = report.sources
                        ranked = report.sources
                        // Nothing came back and a resolver couldn't answer (a
                        // Spotify cooldown, a plugin timeout): not a miss (#566).
                        resolversCouldNotAnswer = report.sources.isEmpty && !report.failed.isEmpty
                        if resolversCouldNotAnswer {
                            NSLog("QUEUE '%@': resolvers couldn't answer (%@)", track.title,
                                  report.failed.sorted().joined(separator: ", "))
                        }
                    } catch {
                        if Task.isCancelled { return }
                        NSLog("QUEUE '%@': the play-time resolve failed: %@", track.title, String(describing: error))
                        ranked = []
                        resolversCouldNotAnswer = true
                    }
                }
            } else if let current = ranked, !current.isEmpty {
                // Android parity (PlaybackController.reselectBestSource → selectBest):
                // re-apply the LIVE active-resolver gate to CACHED sources on every
                // play.
                let regated = (try? await container.rankSources(sources: current)) ?? []
                if !regated.isEmpty { ranked = regated }
            }
            // A newer playTrack superseded us during the async resolve — don't
            // route a stale track over the one the user actually wants.
            if Task.isCancelled || playRequestCount != request { return }
            if !excludingResolvers.isEmpty {
                ranked = ranked?.filter { !excludingResolvers.contains($0.resolver) }
            }
            // Everything found, for the scrobbler's links; a buy-only source
            // (#727) is one of them but never plays.
            let found = ranked ?? []
            ranked = container.playableSources(sources: found)
            // The sources this play routes: a dead plug-in source after a
            // player error is found here when the cache doesn't hold it (#980).
            if latestStart?.request == request {
                latestStart?.sources = ranked ?? []
                latestStart?.didLiveResolve = ranLiveResolve
                latestStart?.liveResolvedSources = liveSources
            }

            // An embedded player (SoundCloud's widget) refusing a source is a
            // failed source: the router moves on to the next one (#495).
            let refusal = EmbedRefusal()
            if let fallbackContext { refusal.seed(from: fallbackContext) }
            refusal.resolversCouldNotAnswer = resolversCouldNotAnswer
            var router = self.router
            router.avLoadTag = request
            router.onRefused = { service, pageUrl, reason in
                if refusal.service == nil { refusal.service = service; refusal.pageUrl = pageUrl; refusal.reason = reason }
                refusal.hasTerminalFailure = true
            }
            router.onSpotifyFailed = {
                refusal.spotifyFailed = true
                refusal.hasTerminalFailure = true
            }
            router.onStartFailed = { timedOut in
                if refusal.startFailure == nil { refusal.startFailure = timedOut ? .startTimedOut : .startFailed }
                refusal.hasTerminalFailure = true
            }
            router.onAppleMusicUnauthorized = { refusal.appleMusicUnauthorized = true }
            // A plug-in's server no longer has the track (#980): the walk
            // moves on silently; its message shows only if nothing plays.
            router.onStaleSource = { message in
                if refusal.staleMessage == nil { refusal.staleMessage = message }
                refusal.hasTerminalFailure = true
            }
            // A plug-in's getStreamUrl gave no stream (#670): its settings or a
            // failed request stop on the track for Play with its words (shared
            // START_FAILED); a plug-in that won't play it is a refused source.
            router.onPluginStreamFailed = { kind, message, service in
                refusal.hasTerminalFailure = true
                if kind == IosPluginStream.companion.REFUSED || kind == IosPluginStream.companion.NOT_SIGNED_IN {
                    if refusal.service == nil {
                        refusal.service = service; refusal.pageUrl = nil; refusal.reason = "plugin"
                        refusal.refusedMessage = message
                    }
                } else if kind == IosPluginStream.companion.SETTINGS {
                    refusal.startFailure = .startFailed
                    refusal.startFailedMessage = message
                    refusal.isSettingsError = true
                } else {
                    if refusal.startFailure == nil {
                        refusal.startFailure = .startFailed
                        refusal.startFailedMessage = message
                    }
                }
            }
            router.onSourceTriedFailure = { resolver in
                refusal.failedResolvers.insert(resolver)
            }
            // Not signed in to a plug-in (#775, desktop parachord#1523): ask
            // first, unless this is a deck switch or the track was already
            // played again after a sign-in.
            let signInAlreadyRetried = signInRetriedTrackId == track.id
            if signInAlreadyRetried { signInRetriedTrackId = nil }
            if !deckSwitch, !signInAlreadyRetried {
                let personAsked = !advancing
                router.signInFirst = { resolver, hasOther in
                    let container = IosContainer.companion.shared
                    // Another source: nothing is asked; the plug-in leaves
                    // playback and the track plays from that one (desktop #1624).
                    if hasOther {
                        let step = (try? await container.signedOutWithOtherSource(
                            resolverId: resolver, personAsked: personAsked, retried: refusal.signedOutRetried))
                            ?? IosContainer.companion.SIGNED_OUT_REFUSED
                        if step == IosContainer.companion.SIGNED_OUT_RETRY {
                            refusal.signedOutRetried = true
                            return .retry
                        }
                        if step == IosContainer.companion.SIGNED_OUT_MOVE_ON { refusal.signedOutResolver = resolver }
                        return .moveOn
                    }
                    let ask = (try? await container.wouldAskSignIn(
                        resolverId: resolver, personAsked: personAsked))?.boolValue ?? false
                    if ask { refusal.signInResolver = resolver; return .ask }
                    return .moveOn
                }
            }
            // The embeds' lock screen / CarPlay art: the cover the phone shows
            // (the track's own unless it's Last.fm's placeholder, else its
            // resolved sources'), then the playing source's.
            let result = await router.play(ranked: ranked ?? [], title: track.title, artist: track.artist,
                                           startAtSec: aimedAtSec,
                                           album: track.album,
                                           artworkUrl: pcTrackArt(track.artworkUrl, artist: track.artist,
                                                                  title: track.title, album: track.album),
                                           trackId: track.id, durationMs: track.duration?.int64Value ?? 0)
            // Superseded while the engine was starting — skip the stale UI
            // state updates (the newer start owns activeEngine now).
            if Task.isCancelled || playRequestCount != request { return }
            // The engine started at the resumed position itself (#657): no seek
            // follows. AVPlayer, Apple Music and Spotify can; the embeds can't.
            if aimedAtSec > 0, case .played(let kind, _) = result,
               kind == .avPlayer || kind == .musicKit || kind == .spotify {
                startedAtPositionFor = track.id
            }
            switch result {
            case .played(let kind, let playedResolver):
                if kind == .avPlayer, avFailedLoad == request {
                    // If `avPlaybackFailed` already triggered a fallback `playTrack`,
                    // do not halt or clear `isStarting` over the newer start.
                    if Task.isCancelled || playRequestCount != request { return }
                    // AVPlayer refused the URL as it loaded (`avPlaybackFailed`
                    // stopped on the track and left it for Play): nothing
                    // played, so stop what was playing before and don't mark it.
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    isStarting = false
                    return
                }
                // Anything left for Play on this track is superseded by its play.
                if loadOnPlay?.track.id == track.id { loadOnPlay = nil }
                unplayableRun.started()
                playedSinceWrap = true
                // Resolve the next few queued tracks now, so their badges show
                // and they start quickly (shared with Android, #594). Behind
                // the rows on screen in the resolve queue.
                for (i, next) in NextTrackPreparation.shared.tracksToPreresolve(upNext: upNext).enumerated() {
                    resolverCache.resolve(ResolveRequest(artist: next.artist, title: next.title, album: next.album,
                                                         spotifyId: next.spotifyId), order: 10_000 + i)
                }
                playingPick = forced.map { (trackId: track.id, resolver: $0) }
                let previousEngine = activeEngine
                await applyEngineHandoff(from: previousEngine, to: kind)
                if Task.isCancelled || playRequestCount != request { return }
                if kind == .avPlayer, avFailedLoad == request {
                    isStarting = false
                    return
                }
                activeEngine = kind
                // Enrich the now-playing track with the resolved streaming IDs so
                // the scrobble path carries them: achordion's played-source
                // confidence, the native Achordion submit (#215), and LB source
                // enrichment all read spotifyId/appleMusicId/soundcloudId off the
                // Track.
                currentTrack = container.trackWithResolvedSources(track: track, sources: ranked ?? [], playedResolver: playedResolver)
                // Hand the full resolved-source set to the scrobbler (off-main).
                container.updateScrobbleSources(trackId: track.id, sources: found)
                // A local file with no other source: find its others once (#769).
                resolverCache.fillLocalPlay(artist: track.artist, title: track.title, album: track.album,
                                            playedResolver: playedResolver, isrc: track.isrc,
                                            recordingMbid: track.recordingMbid)
                if let signedOut = refusal.signedOutResolver {
                    // Signed out of a plug-in, so another source played (desktop
                    // #1624): once per plug-in a session, with Sign in.
                    if let message = container.signedOutFallbackNotice(resolverId: signedOut, playedResolver: playedResolver) {
                        notice = Notice(message: message, actionLabel: SignInPromptCopy.shared.SIGN_IN_ACTION,
                                        signInResolver: signedOut, showInCar: false)
                    }
                } else if let service = refusal.service, playedResolver != "soundcloud" {
                    notice = Notice(message: PlaybackMessages.shared.playingViaInstead(service: service, playedResolver: playedResolver),
                                    showInCar: false)
                }
                if kind == .avPlayer { startAVPlaybackWhenReady(tag: request) }
                if kind == .spotify {
                    spotifyPlaying = spotify.isPlaying
                    spotifyUserPausedAt = nil
                    spotifyPositionSec = 0
                    spotifyDurationSec = 0
                    spotifyElapsedSec = 0
                    spotifyEndHandled = false
                    startSpotifyPolling()
                }
            case .openBrowser(let url):
                // A browser-only resolver (stream:false): stop the prior engine's audio, show
                // the track in the mini player (not playing), open the URL.
                switch activeEngine {
                case .avPlayer: player.pause()
                case .musicKit: musicKit.pause()
                case .spotify: await spotify.pause()
                case .soundCloud: soundCloud.stop()
                case .bandcamp: await bandcamp.stop()
                case .browser: break
                }
                if Task.isCancelled || playRequestCount != request { return }
                activeEngine = .browser
                browserUrl = url
                if let u = URL(string: url) { _ = await UIApplication.shared.open(u) }

            case .noPlayableSource:
                // A listener's own track (Listen Along's): it decides what
                // comes next, with no notice and no skip. Unless it started
                // another play, the track is held for it: Play does nothing
                // until the friend's next track plays or the session ends.
                if !deckSwitch, let hook = onTrackUnplayable {
                    let requestsBefore = playRequestCount
                    if hook(track) {
                        if playRequestCount == requestsBefore {
                            heldForListener = true
                            isStarting = false
                            await holdForListener()
                        }
                        return
                    }
                }
                // The slot a stop on this track leaves for Play: where this
                // play aimed, on the source picked by hand if there was one.
                let pickedResolver = forced
                // Apple Music would play it but the app may not use Apple
                // Music: stop on the track and say so (Android's sign-in
                // message, shared). Access is granted in iOS Settings, which
                // the action opens; Play then tries the track again.
                if refusal.appleMusicUnauthorized, !deckSwitch {
                    NSLog("QUEUE '\(track.title)' didn't play: Apple Music access not granted")
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    notice = Notice(message: PlayFailureKt.APPLE_MUSIC_SIGN_IN_MESSAGE,
                                    actionLabel: "Open Settings", actionUrl: UIApplication.openSettingsURLString)
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    return
                }
                // A plug-in says it isn't signed in (#775): stop on the track
                // for Play and ask to sign in; after a sign-in (or the plug-in's
                // quiet retry) it plays again, once, if nothing else was played
                // meanwhile. "Not now" leaves it stopped; Play asks again.
                if let resolver = refusal.signInResolver {
                    NSLog("QUEUE '\(track.title)': \(resolver) says not signed in; asking to sign in")
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    notice = Notice(message: refusal.refusedMessage ?? PlayFailureKt.PLAY_START_FAILED_MESSAGE)
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    askToSignIn(resolver: resolver, track: track, personAsked: !advancing)
                    return
                }
                // Its only sources are from a plug-in that's out of playback
                // because it's signed out (desktop #1624): ask to sign in to
                // it, and play once it's back in playback. Never while the
                // queue advances on its own or a spinoff runs.
                if !deckSwitch, !advancing, !spinoffMode,
                   let resolver = try? await container.signedOutTrackResolver(sources: cachedEntry ?? []) {
                    if Task.isCancelled || playRequestCount != request { return }
                    NSLog("QUEUE '\(track.title)': only \(resolver) has it and it's signed out; asking to sign in")
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    notice = Notice(message: container.notSignedInMessage(resolverId: resolver))
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    askToSignIn(resolver: resolver, track: track, personAsked: true, signedOutTrack: true)
                    return
                }
                if Task.isCancelled || playRequestCount != request { return }
                // On a deck switch, DON'T stop or skip: the user asked to
                // change source, not to leave the song, so the current
                // playback stays as it is (shared `failedSwitchKeepsPlayback`),
                // with the shared message saying so.
                if deckSwitch {
                    let current = playingPick?.trackId == track.id ? playingPick?.resolver : track.resolver
                    NSLog("QUEUE '\(track.title)': switch to \(forcedResolver ?? "?") didn't start; staying on \(current ?? "?")")
                    if let picked = forcedResolver {
                        notice = Notice(message: PlaybackMessages.shared.couldNotSwitchTo(
                            pickedResolver: picked, currentResolver: current, playing: isPlaying))
                    }
                    break
                }
                // Pre-play terminal failure on cached sources while online:
                // run one live re-resolve excluding every failed resolver so
                // other active sources (not yet in the cache) can play.
                if !ranLiveResolve, IosNetworkStatus.shared.isOnline, !refusal.isSettingsError,
                   refusal.hasTerminalFailure, !refusal.failedResolvers.isEmpty {
                    let combinedExcluded = excludingResolvers.union(refusal.failedResolvers)
                    NSLog("QUEUE '%@': sources (%@) failed pre-play; re-resolving excluding them",
                          track.title, combinedExcluded.sorted().joined(separator: ", "))
                    isStarting = false
                    playTrack(track, advancing: advancing, aimedAtSec: aimedAtSec,
                              excludingResolvers: combinedExcluded, didLiveResolve: false,
                              fallbackContext: refusal.toFallbackContext())
                    return
                }
                // Classify the exhausted outcome via the shared rules: offline /
                // resolversCouldNotAnswer / settings stop on the track; an online
                // pre-play source failure or refused embed auto-skips when advancing
                // (subject to CarPlay's 3-in-a-row stop).
                let online = IosNetworkStatus.shared.isOnline
                let noSource = PlayFailureKt.noSourceFailure(
                    online: online,
                    resolversCouldNotAnswer: refusal.resolversCouldNotAnswer)
                let carriedMessage = refusal.service == nil ? refusal.staleMessage : nil
                let failure: PlayFailure
                if noSource == .startFailed || refusal.isSettingsError {
                    failure = .startFailed
                } else if refusal.service != nil {
                    failure = .embedRefused
                } else if refusal.startFailure != nil || refusal.hasTerminalFailure || carriedMessage != nil {
                    failure = PlayFailureKt.terminalSourceFailure(
                        online: online,
                        isSettingsError: refusal.isSettingsError,
                        resolversCouldNotAnswer: refusal.resolversCouldNotAnswer)
                } else {
                    failure = noSource
                }
                let startFailed = failure == .startFailed || failure == .startTimedOut
                if !startFailed, refusal.spotifyFailed, CarPlaySession.shared.isConnected {
                    // In the car, Spotify couldn't start (it isn't running on
                    // the phone, and the car never opens it) and nothing else
                    // can play the track: stop on it with Android Auto's
                    // message rather than skip through a Spotify-only
                    // playlist. Play again retries it once Spotify is open.
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    notice = Notice(message: CarMessages.shared.OPEN_SPOTIFY_ON_PHONE)
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    return
                }
                if !startFailed, refusal.service != nil, refusal.reason == "page" || refusal.reason == "unplayable",
                   !(advancing || spinoffMode), CarPlaySession.shared.phoneAppNotInFront {
                    // Tapped in the car with Parachord not in front on the
                    // phone: the embed had no window, or may not have been let
                    // start while locked, so its "only plays on its own site"
                    // message would be wrong and nobody could act on a phone
                    // banner. Play retries it.
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    notice = Notice(message: CarMessages.shared.OPEN_PARACHORD_ON_PHONE)
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    return
                }
                // Stop or skip, and what to say: the shared rule (#616),
                // Android's too.
                let session = CarPlaySession.shared
                let refusedMessage: String? = refusal.isSettingsError
                    ? refusal.startFailedMessage
                    : ((failure == .startFailed && !online)
                        ? nil
                        : (refusal.refusedMessage ?? refusal.service.map {
                            SoundCloudWidget.shared.refusedMessage(serviceName: $0, title: track.title, reason: refusal.reason)
                        } ?? carriedMessage ?? refusal.startFailedMessage))
                let outcome = PlayFailureKt.unplayableTrackOutcome(
                    failure: failure, advancing: advancing, spinoffMode: spinoffMode,
                    refusedMessage: refusedMessage,
                    carStopsSkip: { [unplayableRun] in
                        KotlinBoolean(bool: unplayableRun.failed(carWithoutPhone: session.phoneAppNotInFront,
                                                                 connection: Int32(session.connectionCount)))
                    })
                if let stop = outcome as? UnplayableTrackOutcome.Stop {
                    if stop.byCar {
                        NSLog("CARPLAY stopped on '\(track.title)': \(CarUnplayableRunKt.CAR_UNPLAYABLE_RUN_LIMIT) tracks in a row had no playable source")
                    } else {
                        NSLog("QUEUE '\(track.title)' didn't play (\(failure.name)); Play will load it")
                    }
                    await haltActiveEngine()
                    if Task.isCancelled || playRequestCount != request { return }
                    if failure == .embedRefused, !stop.byCar, let service = refusal.service {
                        notice = Notice(message: stop.message,
                                        actionLabel: refusal.pageUrl == nil ? nil : PlaybackMessages.shared.openIn(service: service),
                                        actionUrl: refusal.pageUrl)
                    } else {
                        notice = Notice(message: stop.message)
                    }
                    awaitLoadOnPlay(track, aimedAtSec: aimedAtSec, pickedResolver: pickedResolver)
                    return
                }
                NSLog("QUEUE '\(track.title)' has no playable source; skipping (advancing)")
                advance(.skippedUnplayable)
            }
            isStarting = false
        }
    }

    /// Asks to sign in to [resolver] (the shared `PluginSignInPrompt`, through
    /// `RootView`'s alert) and, on a sign-in, presses Play on [track] once.
    @MainActor
    private func askToSignIn(resolver: String, track: Track, personAsked: Bool, signedOutTrack: Bool = false) {
        let requests = playRequestCount
        Task { @MainActor [weak self] in
            let onMessage: (String) -> Void = { message in
                Task { @MainActor in self?.notice = Notice(message: message) }
            }
            let container = IosContainer.companion.shared
            // A track only a signed-out plug-in has (desktop #1624): no
            // hiccup retry, and Play once the plug-in is back in playback.
            let retry = signedOutTrack
                ? ((try? await container.promptSignInForSignedOutTrack(resolverId: resolver, onMessage: onMessage))?.boolValue ?? false)
                : ((try? await container.promptPluginSignIn(
                    resolverId: resolver, personAsked: personAsked, onMessage: onMessage))?.boolValue ?? false)
            guard let self, retry, self.currentTrack?.id == track.id, self.playRequestCount == requests,
                  !self.isStarting, self.loadOnPlay?.track.id == track.id else { return }
            NSLog("QUEUE '\(track.title)': signed in to \(resolver); playing it again")
            self.signInRetriedTrackId = track.id
            self.togglePlayPause()
        }
    }

    /// A play that nothing could start leaves its track on screen for Play
    /// to load (a `FAILED` `loadOnPlay`), at the position that play aimed
    /// for, on the source picked by hand if there was one. The play never
    /// started, so there's no failure position (shared `failedLoad`).
    @MainActor
    private func awaitLoadOnPlay(_ track: Track, aimedAtSec: Double, pickedResolver: String?) {
        loadOnPlay = LoadOnPlayKt.failedLoad(
            track: track, skipReselect: pickedResolver != nil,
            failedAtMs: 0, durationMs: track.duration?.int64Value ?? 0,
            aimedAtMs: Int64(aimedAtSec * 1000), pickedResolver: pickedResolver)
        isStarting = false
    }

    /// AVPlayer's item failed. After it had started playing (a stream that
    /// dropped): stop on the track and leave it for Play to start again where
    /// it stopped (shared `failedLoad`: its first 5 s or last 10 s start over).
    /// Before it started (a dead link, a URL that isn't media): stop on the
    /// track for Play at the position that play aimed for, advancing or not
    /// (Android's `PLAYER_ERROR`, which `failedPlayAwaitsLoad` always stops
    /// on), unless a newer play has superseded that start. Either way with
    /// the shared start-failed message; the player reports each item once.
    @MainActor
    private func avPlaybackFailed(atSec: Double, durationSec: Double, started: Bool, tag: Int) {
        guard let track = currentTrack else { return }
        // Loaded by an earlier play (the user moved on while it was still
        // loading or playing): nothing to do with the track on screen.
        guard tag == playRequestCount else {
            NSLog("QUEUE an earlier load's AVPlayer failure (load %d, now %d); ignored", tag, playRequestCount)
            return
        }
        let lengthMs = durationSec > 0 ? Int64(durationSec * 1000) : (track.duration?.int64Value ?? 0)
        // What failed, read before `player.stop()` clears it.
        let failedResolver = player.loadedResolverId
        let failedHttpStatus = player.failedHttpStatus
        let failedKind = player.failedStreamKind
        // The failed start, for a dead plug-in source's recovery (#980) or pre-play fallback.
        var failedStart: (aimedAtMs: Int64, pickedResolver: String?, deckSwitch: Bool, advancing: Bool,
                          sources: [ResolvedSource], excludingResolvers: Set<String>, didLiveResolve: Bool,
                          liveResolvedSources: [ResolvedSource], fallbackContext: FallbackContext?)?
        if started {
            guard activeEngine == .avPlayer, !isStarting else { return }
            let picked = pick(for: track)
            player.stop()
            loadOnPlay = LoadOnPlayKt.failedLoad(
                track: track, skipReselect: picked != nil,
                failedAtMs: Int64(atSec * 1000), durationMs: lengthMs,
                aimedAtMs: 0, pickedResolver: picked)
            NSLog("QUEUE '%@' stream failed at %.1f s; Play resumes at %.1f s", track.title, atSec,
                  Double(loadOnPlay?.positionMs ?? 0) / 1000)
        } else {
            guard let start = latestStart, start.request == playRequestCount, start.trackId == track.id else {
                NSLog("QUEUE an earlier start's AVPlayer failure; ignored")
                return
            }
            latestStart = nil
            failedStart = (start.aimedAtMs, start.pickedResolver, start.deckSwitch, start.advancing,
                           start.sources, start.excludingResolvers, start.didLiveResolve,
                           start.liveResolvedSources, start.fallbackContext)
            avFailedLoad = tag
            player.stop()
            loadOnPlay = LoadOnPlayKt.failedLoad(
                track: track, skipReselect: start.pickedResolver != nil,
                failedAtMs: 0, durationMs: lengthMs,
                aimedAtMs: start.aimedAtMs, pickedResolver: start.pickedResolver)
            NSLog("QUEUE '%@' failed to start on AVPlayer; Play will load it at %.1f s", track.title,
                  Double(start.aimedAtMs) / 1000)
        }
        // A listener's own track (Listen Along's), whether it failed to start
        // or partway through (#618, as Android): the session decides what
        // comes next, with no notice.
        if let hook = onTrackUnplayable {
            let requestsBefore = playRequestCount
            if hook(track) {
                NSLog("QUEUE '%@' failed on AVPlayer: the listener handles it", track.title)
                if playRequestCount == requestsBefore { heldForListener = true }
                return
            }
        }
        // An html5Stream plug-in's server refused the stream's credentials
        // (Subsonic answers 401/403 for a wrong password): its settings (#670).
        if let resolver = failedResolver, [401, 403].contains(failedHttpStatus),
           container.isHtml5StreamResolver(resolverId: resolver) {
            NSLog("QUEUE '%@': %@ refused the stream (HTTP %d)", track.title, resolver, failedHttpStatus)
            notice = Notice(message: container.pluginSettingsMessage(resolverId: resolver))
            return
        }
        // An html5Stream plug-in's stream that failed before it played (#980):
        // online NOT_AUDIO / GONE re-asks the plug-in once; network/unreachable
        // errors fall through directly to other sources below.
        if let start = failedStart, let resolver = failedResolver,
           container.isHtml5StreamResolver(resolverId: resolver),
           IosNetworkStatus.shared.isOnline,
           failedKind == "NOT_AUDIO" || failedKind == "GONE" {
            recoverStaleStream(track, resolver: resolver, kind: failedKind, tag: tag, aimedAtMs: start.aimedAtMs,
                               pickedResolver: start.pickedResolver, advancing: start.advancing, sources: start.sources,
                               excludingResolvers: start.excludingResolvers, didLiveResolve: start.didLiveResolve,
                               liveResolvedSources: start.liveResolvedSources, fallbackContext: start.fallbackContext)
            return
        }
        // Any resolved AVPlayer source that failed before it started (Subsonic
        // server down, direct stream, local file, DRM plain stream) falls back
        // to the next source or re-resolves excluding failed resolvers.
        if let start = failedStart, !start.deckSwitch {
            let online = IosNetworkStatus.shared.isOnline
            let failureMessage = container.terminalSourceMessage(
                resolverId: failedResolver, online: online, failureKind: failedKind)
            var nextContext = start.fallbackContext ?? FallbackContext()
            if nextContext.staleMessage == nil { nextContext.staleMessage = failureMessage }
            if nextContext.startFailedMessage == nil { nextContext.startFailedMessage = failureMessage }
            if nextContext.startFailure == nil { nextContext.startFailure = .startFailed }
            nextContext.hasTerminalFailure = true
            let nextExcluded = failedResolver.map { start.excludingResolvers.union([$0]) } ?? start.excludingResolvers
            NSLog("QUEUE '%@' failed pre-play on %@ (%@); falling through",
                  track.title, failedResolver ?? "avplayer", failedKind)
            playTrack(track, advancing: start.advancing,
                      aimedAtSec: Double(start.aimedAtMs) / 1000,
                      excludingResolvers: nextExcluded,
                      didLiveResolve: start.didLiveResolve,
                      liveResolvedSources: start.liveResolvedSources,
                      fallbackContext: nextContext)
            return
        }
        notice = Notice(message: PlayFailureKt.PLAY_START_FAILED_MESSAGE)
    }

    /// A plug-in stream failed before it played (#980): the shared
    /// `staleStreamFailure` re-asks the plug-in once for a server that
    /// answered without audio.
    @MainActor
    private func recoverStaleStream(_ track: Track, resolver: String, kind: String, tag: Int, aimedAtMs: Int64,
                                    pickedResolver: String?, advancing: Bool, sources: [ResolvedSource],
                                    excludingResolvers: Set<String> = [], didLiveResolve: Bool = false,
                                    liveResolvedSources: [ResolvedSource] = [],
                                    fallbackContext: FallbackContext? = nil) {
        // The source that failed: the cache's (it holds a recovered one too),
        // else the one this play routed.
        let failed = (resolverCache.cached(artist: track.artist, title: track.title, album: track.album) ?? [])
            .first { $0.resolver == resolver } ?? sources.first { $0.resolver == resolver }
        let aimedAtSec = Double(aimedAtMs) / 1000
        Task { @MainActor [weak self] in
            let container = IosContainer.companion.shared
            let outcome = try? await container.staleStreamFailure(
                kind: kind, online: IosNetworkStatus.shared.isOnline, failed: failed, pluginId: resolver,
                trackId: track.id, artist: track.artist, title: track.title, album: track.album)
            guard let self else { return }
            guard tag == self.playRequestCount, self.currentTrack?.id == track.id else {
                NSLog("QUEUE '%@': something else was played during its stream recovery", track.title)
                return
            }
            switch outcome {
            case IosStaleFailure.shared.REPLAY:
                // The healed copy: the saver rewrote its placeholder.
                NSLog("QUEUE '%@': %@ named a new source; playing it again", track.title, resolver)
                self.playTrack(self.currentTrack ?? track, forcedResolver: pickedResolver, advancing: advancing,
                               aimedAtSec: aimedAtSec, fromLoadOnPlay: pickedResolver != nil,
                               excludingResolvers: excludingResolvers, didLiveResolve: didLiveResolve,
                               liveResolvedSources: liveResolvedSources, fallbackContext: fallbackContext)
            case IosStaleFailure.shared.NEXT:
                NSLog("QUEUE '%@': %@'s server no longer has it; trying its other sources", track.title, resolver)
                var nextContext = fallbackContext ?? FallbackContext()
                if nextContext.staleMessage == nil {
                    nextContext.staleMessage = container.staleSourceMessage(resolverId: resolver)
                }
                nextContext.hasTerminalFailure = true
                self.playTrack(track, advancing: advancing, aimedAtSec: aimedAtSec,
                               excludingResolvers: excludingResolvers.union([resolver]),
                               didLiveResolve: didLiveResolve,
                               liveResolvedSources: liveResolvedSources,
                               fallbackContext: nextContext)
            default:
                self.notice = Notice(message: PlayFailureKt.PLAY_START_FAILED_MESSAGE)
            }
        }
    }

    /// Stop whichever engine is playing and drop the keepalive, keeping the
    /// current track on screen (not playing).
    @MainActor
    private func haltActiveEngine() async {
        avReadyTask?.cancel()
        avReadyTask = nil
        switch activeEngine {
        case .avPlayer: player.pause()
        case .musicKit: musicKit.pause()
        case .spotify: await spotify.pause(); spotifyPlaying = false
        case .soundCloud: soundCloud.stop()
        case .bandcamp: await bandcamp.stop()
        case .browser: break
        }
        keepAlive.stop()
    }

    /// Slow Spotify Connect state loop for the scrubber + auto-advance.
    ///
    /// A 1s local tick interpolates the position (free, no API), with an
    /// AUTHORITATIVE Web-API resync only every ~8s and only while playing —
    /// deliberately NOT a 500ms poll (that ungated endpoint re-arms the rate
    /// limit). Skips the resync entirely during a cooldown. Self-cancels when
    /// the active engine is no longer Spotify.
    private func startSpotifyPolling() {
        guard spotifyPollTask == nil else { return } // idempotent across tracks
        spotifyPollTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard let self else { return }
                guard self.activeEngine == .spotify else {
                    self.spotifyPollTask = nil
                    return
                }
                self.spotifyElapsedSec += 1
                if self.spotifyPlaying { self.spotifyPositionSec += 1 } // interpolate
                let resyncDue = self.spotifyElapsedSec == 2 || self.spotifyElapsedSec % 8 == 0
                let cooldown = IosContainer.companion.shared.spotifyClient.rateLimitRemainingMs()
                if resyncDue, self.spotifyPlaying, cooldown == 0 {
                    if let snap = await self.spotify.fetchPlaybackState() {
                        if snap.durationSec > 0 { self.spotifyDurationSec = snap.durationSec }
                        self.spotifyPositionSec = snap.positionSec
                        self.spotifyPlaying = snap.isPlaying
                    }
                }
                if !self.spotifyPlaying, cooldown == 0 {
                    await self.checkSpotifyResumedElsewhere()
                }
                self.checkSpotifyEnd()
            }
        }
    }

    /// The Spotify track the user paused here may have been resumed outside
    /// Parachord (Spotify's app, another Connect device; #666). Every 5 s while
    /// paused, ask Spotify; when it plays our track again (shared
    /// `SpotifyResumeWatch`), show it as playing, so the poll's end-of-track
    /// check moves the queue on and Play / Pause stays in step.
    @MainActor
    private func checkSpotifyResumedElsewhere() async {
        guard let pausedAt = spotifyUserPausedAt else { return }
        let watch = SpotifyResumeWatch.shared
        guard watch.watches(userPaused: true, trackHeldBySlot: loadOnPlayTarget != nil,
                            playStarting: isStarting),
              !heldForListener else { return }
        let now = Date()
        if let last = spotifyResumeCheckedAt,
           now.timeIntervalSince(last) * 1000 < Double(watch.CHECK_INTERVAL_MS) { return }
        spotifyResumeCheckedAt = now
        guard let ours = spotify.playingTrackId,
              let snap = await spotify.fetchPlaybackState() else { return }
        // A newer play or a Play tap may have run while the request was out.
        guard spotifyUserPausedAt == pausedAt, activeEngine == .spotify, !spotifyPlaying else { return }
        let msSincePause = Int64(Date().timeIntervalSince(pausedAt) * 1000)
        guard watch.resumedElsewhere(msSincePause: msSincePause, isPlaying: snap.isPlaying,
                                     itemId: snap.itemId, linkedFromId: snap.linkedFromId,
                                     ourTrackIds: [ours]) else { return }
        NSLog("QUEUE '%@' was resumed outside Parachord; showing it as playing", currentTrack?.title ?? "")
        spotifyUserPausedAt = nil
        spotify.isPlaying = true
        spotifyPlaying = true
        spotifyPositionSec = snap.positionSec
        if snap.durationSec > 0 { spotifyDurationSec = snap.durationSec }
    }

    /// Auto-advance detection for Connect, mirroring Android `isOurTrackDone`:
    /// advance EARLY (within 2s of the end, while still playing) to preempt
    /// Spotify's own autoplay; also fire when stopped at/near the end. A 5s
    /// grace after start avoids false positives from transient post-`play`
    /// state. Fires `skipNext` once per track.
    private func checkSpotifyEnd() {
        guard !spotifyEndHandled, spotifyDurationSec > 0, spotifyElapsedSec >= 5 else { return }
        let nearEnd = spotifyPositionSec >= spotifyDurationSec - 2 && spotifyPlaying
        let finished = !spotifyPlaying && spotifyPositionSec >= spotifyDurationSec - 1
        if nearEnd || finished {
            spotifyEndHandled = true
            autoAdvance()
        }
    }

    /// Poll the async AVPlayerItem status, then play once it's ready.
    /// If the item is still `.loading` after ~8.1 s, fail it so hung
    /// servers fall through to the next source instead of stalling forever.
    private func startAVPlaybackWhenReady(tag: Int) {
        avReadyTask?.cancel()
        avReadyTask = Task { @MainActor [weak self] in
            for _ in 0..<54 {
                guard let self, !Task.isCancelled else { return }
                if self.player.status == .ready || self.player.status == .paused {
                    self.player.play()
                    return
                }
                // A failed item is reported by the player (`onPlaybackFailed`).
                if self.player.status == .failed { return }
                try? await Task.sleep(nanoseconds: 150_000_000)
            }
            guard let self, !Task.isCancelled else { return }
            self.player.failStalledLoad(tag: tag)
        }
    }

    /// Pull the latest snapshot from the shared QueueManager and mirror
    /// it into Swift @Observable properties. Reads `.value` directly —
    /// safe because every call happens immediately after a mutation we
    /// performed on the same actor, so there's no need to collect the
    /// StateFlow asynchronously.
    private func syncSnapshot() {
        // Kotlin `StateFlow<QueueSnapshot>.value` bridges to Swift as
        // `Any?` (the generic erases), so cast back to the concrete
        // snapshot type.
        guard let snap = queueManager.snapshot.value as? QueueSnapshot else { return }
        upNext = snap.upNext
        shuffleEnabled = snap.shuffleEnabled
        playbackContext = snap.playbackContext   // #209 queue-source banner
        // Persist after every queue mutation (#220). Debounced + gated on the
        // setting inside persistSoon, so this is cheap to call on every sync.
        persistSoon()
    }

    // MARK: - Queue persistence (#220)

    /// Save the queue: the shared store takes it as it is now and writes the
    /// latest 500 ms after the last change, when "Remember queue" is on (#594).
    private func persistSoon() {
        queuePersistence.saveSoon(currentTrack: currentTrack)
    }

    /// Restore the saved queue on launch (paused — never auto-plays, Android
    /// parity). Sets currentTrack + upNext/shuffle/context from the persisted
    /// blob if the "Remember queue" setting is on and a blob exists.
    func restoreQueue() async {
        guard let state = try? await queuePersistence.load() else { return }
        var resumeAtMs: Int64 = 0
        var continuesScrobbled = false
        if let id = state.currentTrack?.id,
           let ms = try? await queuePersistence.resumePositionMs(trackId: id) {
            resumeAtMs = ms.int64Value
            // Its listen was already scrobbled: resuming it mustn't scrobble it again (#657).
            if resumeAtMs > 0 {
                continuesScrobbled = (try? await queuePersistence.resumeContinuesScrobbled(trackId: id))?.boolValue ?? false
            }
        }
        await MainActor.run {
            // The reads above wait, and a play can start meanwhile (a deep
            // link, a tap on the phone). Putting the last session's queue back
            // over it would show the old track (shared QueueRestorePolicy).
            // CarPlay taps wait for the bootstrap, so they never race this.
            guard QueueRestorePolicy.shared.shouldApply(
                hasCurrentTrack: self.currentTrack != nil,
                playRequested: self.playTask != nil || self.linkPlayRequested
            ) else {
                NSLog("QUEUE restore skipped: something is already playing")
                return
            }
            self.currentTrack = self.queuePersistence.apply(state: state)
            self.playedSinceWrap = false
            // Shown paused but loaded in no engine: play starts it, at the
            // saved position when it's for this track (#567).
            self.loadOnPlay = state.currentTrack.map { track in
                LoadOnPlay(track: track, positionMs: resumeAtMs,
                           skipReselect: false, why: .restored, pickedResolver: nil,
                           continuesScrobbled: continuesScrobbled)
            }
            self.syncSnapshot()
        }
    }

    /// Saves the current track's position on a pause and every 15 s while it
    /// plays, apart from the queue (shared `PlaybackResumePosition`, #567).
    /// `scrobbled` records that the listen was counted: scrobbled, or, with
    /// scrobbling off, reported as a listen (#977).
    /// Called from the 1 s tick.
    @MainActor
    private func savePositionIfDue() {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let due = queuePersistence.positionSaveDue(isPlaying: isPlaying, nowMs: nowMs)
        // A track no engine holds keeps the position its slot saved.
        guard due, let track = currentTrack, loadOnPlayTarget == nil else { return }
        savePosition(trackId: track.id, positionMs: Int64(currentTime * 1000),
                     durationMs: Int64(max(duration, 0) * 1000),
                     scrobbled: IosContainer.companion.shared.scrobbleManager.hasScrobbled(trackId: track.id))
    }

    /// Writes the saved resume position (`persisted_queue_position`), when
    /// "Remember queue" is on.
    private func savePosition(trackId: String, positionMs: Int64, durationMs: Int64, scrobbled: Bool) {
        queuePersistence.savePosition(trackId: trackId, positionMs: positionMs, durationMs: durationMs,
                                      scrobbled: scrobbled)
    }

    /// Moves where Play starts the track no engine holds (Previous restarting
    /// it, a seek): the slot, the shown position (`currentTime` reads the
    /// slot) and the saved one, so a relaunch doesn't bring the old one back.
    private func setLoadOnPlayPosition(_ load: LoadOnPlay) {
        loadOnPlay = load
        NSLog("QUEUE '%@' will start at %.1f s", load.track.title, Double(load.positionMs) / 1000)
        savePosition(trackId: load.track.id, positionMs: load.positionMs,
                     durationMs: load.track.duration?.int64Value ?? 0, scrobbled: load.continuesScrobbled)
    }

    /// The track whose play started at its resume position itself (#657).
    @ObservationIgnored private var startedAtPositionFor: String?

    /// Seeks [trackId] to [toSec] once it's playing: the first play of a
    /// restored queue (#567). Waits up to 60 s, since a slow network can hold
    /// the start back; another track playing meanwhile cancels it.
    private func seekOnceStarted(trackId: String, toSec: Double) {
        Task { @MainActor [weak self] in
            let deadline = Date().addingTimeInterval(60)
            while Date() < deadline {
                guard let self, self.currentTrack?.id == trackId else { return }
                if self.isPlaying && !self.isStarting {
                    if self.startedAtPositionFor == trackId {
                        NSLog("QUEUE restored track started at %.1f s; no seek needed", toSec)
                    } else {
                        self.seek(to: toSec)
                    }
                    return
                }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            NSLog("QUEUE restored track didn't start within 60 s; not seeking")
        }
    }
}

// MARK: - JSC Polyfills (phase 4.2)
//
// Swift companion to `IosJsRuntime`. The Kotlin runtime stands up the
// JSContext and owns the lifecycle; this struct attaches the
// console / fetch / storage polyfills via the JSC subscript API that
// Kotlin/Native's bindings don't expose
// (`ctx["__nativeLog"] = { level, msg in ... }`).
//
// Polyfills route to Swift closures the call site provides, so a smoke-
// test harness can capture log lines into a SwiftUI @State buffer
// without the polyfill itself owning any UI concerns.

enum JsPolyfills {

    /// Attach the `NativeBridge` object the bootstrap polyfills (in
    /// `IosJsRuntime.BOOTSTRAP_JS`) reference — `log` / `fetchAsync` /
    /// `storageGet` / `storageSet`, matching Android's `@JavascriptInterface`
    /// surface so the same bootstrap + `.axe` plugins run unmodified.
    ///
    /// Called by the iOS plugin host (`IosContainer.pluginJsRuntime`) via
    /// the `nativeBridgeInstaller` hook, BEFORE the bootstrap JS runs.
    static func installNativeBridge(to context: JSContext) {
        let bridge = JSValue(newObjectIn: context)!

        let log: @convention(block) (String, String) -> Void = { level, message in
            // NSLog (not print) so .axe / resolver-loader console output is
            // captured by `xcrun simctl log stream` for on-device debugging.
            // Redacted: a plugin's console output can carry the URLs it fetches
            // (an old gemini.axe's ?key=, Subsonic's t= / s=).
            NSLog("[plugin:%@] %@", level, SecretRedaction.shared.redactSecrets(text: message))
        }
        let storageGet: @convention(block) (String) -> String? = { key in
            guard isAllowedStorageKey(key) else { return nil }
            return UserDefaults.standard.string(forKey: key)
        }
        let storageSet: @convention(block) (String, String) -> Void = { key, value in
            guard isAllowedStorageKey(key) else { return }
            UserDefaults.standard.set(value, forKey: key)
        }
        let fetchAsync: @convention(block) (String, String, String, String, String) -> Void = {
            callbackId, url, method, headersJson, body in
            performFetch(
                context: context,
                callbackId: callbackId,
                url: url, method: method, headersJson: headersJson, body: body
            )
        }
        // achordion LOVE path (#215): JS `window.resolveMbidForLove(track)` →
        // shared MbidEnrichmentService → resume the promise. The shared
        // IosContainer owns the parse/short-circuit/mapper logic (mirrors
        // Android's NativeBridge.resolveMbidForLove); this block is the thin
        // async bridge. JSContext is main-thread-bound, so the callback fires
        // on MainActor — same discipline as performFetch.
        let resolveMbidForLove: @convention(block) (String, String) -> Void = { callbackId, trackJson in
            Task {
                let mbid = (try? await IosContainer.companion.shared.resolveMbidForLove(trackJson: trackJson)) ?? nil
                await MainActor.run {
                    fireMbidCallback(context: context, callbackId: callbackId, mbid: mbid)
                }
            }
        }

        bridge.setObject(log, forKeyedSubscript: "log" as NSString)
        bridge.setObject(storageGet, forKeyedSubscript: "storageGet" as NSString)
        bridge.setObject(storageSet, forKeyedSubscript: "storageSet" as NSString)
        bridge.setObject(fetchAsync, forKeyedSubscript: "fetchAsync" as NSString)
        // Apple Music hooks (`appleMusicSearchWithMusicKit`, `appleMusicLookup*`
        // in IosJsRuntime's bootstrap): a catalog GET with the developer token,
        // done by the shared AppleMusicCatalog so the token stays out of JS.
        // Resumes `window.__amCatalogCallbacks[callbackId]` with the body, or
        // nothing so the hook falls back to iTunes. Android parity:
        // NativeBridge.appleMusicCatalogGet.
        let appleMusicCatalogGet: @convention(block) (String, String) -> Void = { callbackId, path in
            Task {
                let body = (try? await IosContainer.companion.shared.appleMusicCatalogGet(path: path)) ?? nil
                await MainActor.run {
                    fireAmCatalogCallback(context: context, callbackId: callbackId, body: body)
                }
            }
        }

        // The Apple Music plugin's personal recommendations (`window.
        // appleMusicPersonalRecommendations` in IosJsRuntime's bootstrap): the
        // shared AppleMusicCatalog does the GET with the developer token and
        // the Music User Token, which stay out of JS. Resumes
        // `window.__amRecsCallbacks[callbackId]` with the result envelope.
        // Android parity: NativeBridge.appleMusicPersonalRecommendations.
        let appleMusicPersonalRecommendations: @convention(block) (String, Double) -> Void = { callbackId, limit in
            Task {
                let envelope = (try? await IosContainer.companion.shared.appleMusicPersonalRecommendations(limit: Int32(limit))) ?? "{\"failed\":0}"
                await MainActor.run {
                    let callbacks = context.objectForKeyedSubscript("__amRecsCallbacks")
                    let callback = callbacks?.objectForKeyedSubscript(callbackId)
                    if let callback, !callback.isUndefined { callback.call(withArguments: [envelope]) }
                }
            }
        }

        // The `musicKit` host bridge (IosJsRuntime's `musickit-bridge` block):
        // applemusic.axe's sign-in check and favourites (its loves), answered
        // by the shared MusicKitBridgeCalls with the Music User Token, which
        // stays out of JS. Resumes `window.__amMusicKitCallbacks[callbackId]`.
        // Android parity: NativeBridge.appleMusicMusicKit.
        let appleMusicMusicKit: @convention(block) (String, String, String) -> Void = { callbackId, method, arg in
            guard IosContainer.companion.shared.isMusicKitCallbackId(callbackId: callbackId) else {
                NSLog("appleMusicMusicKit: refused a malformed callback id")
                return
            }
            Task {
                let answer = (try? await IosContainer.companion.shared.appleMusicMusicKit(method: method, arg: arg)) ?? "{\"failed\":0}"
                await MainActor.run {
                    let callbacks = context.objectForKeyedSubscript("__amMusicKitCallbacks")
                    let callback = callbacks?.objectForKeyedSubscript(callbackId)
                    if let callback, !callback.isUndefined { callback.call(withArguments: [answer]) }
                }
            }
        }

        // Timers (`setTimeout` in IosJsRuntime's bootstrap): JavaScriptCore has
        // none, and listenbrainz.axe waits between retries with one (its
        // getRecommendations, #606). Fires `window.__timerFire(id)` on the
        // JSContext's thread (main), like the fetch callback.
        let setTimeout: @convention(block) (Double, Double) -> Void = { timerId, ms in
            DispatchQueue.main.asyncAfter(deadline: .now() + max(0, ms) / 1000) {
                let fire = context.objectForKeyedSubscript("__timerFire")
                if let fire, !fire.isUndefined { fire.call(withArguments: [timerId]) }
            }
        }

        bridge.setObject(resolveMbidForLove, forKeyedSubscript: "resolveMbidForLove" as NSString)
        bridge.setObject(appleMusicCatalogGet, forKeyedSubscript: "appleMusicCatalogGet" as NSString)
        bridge.setObject(appleMusicPersonalRecommendations, forKeyedSubscript: "appleMusicPersonalRecommendations" as NSString)
        bridge.setObject(appleMusicMusicKit, forKeyedSubscript: "appleMusicMusicKit" as NSString)
        bridge.setObject(setTimeout, forKeyedSubscript: "setTimeout" as NSString)
        // The plug-in host contract's `openExternal` (desktop parachord#1561):
        // an https link, opened in the browser. The resolver-loader admits
        // https only; checked again here.
        let openExternal: @convention(block) (String) -> Void = { url in
            guard url.lowercased().hasPrefix("https://"), let link = URL(string: url) else { return }
            DispatchQueue.main.async { UIApplication.shared.open(link) }
        }
        bridge.setObject(openExternal, forKeyedSubscript: "openExternal" as NSString)
        // The `webSession` host bridge (#779, desktop parachord#1356): the
        // bootstrap's `web-session-bridge` block (the same text as Android's)
        // calls these. The shared `WebSessionJsCalls` runs each call and
        // answers `window.__wsCallbacks[callbackId]`; a sign-in tick's verdict
        // comes back through `webSessionDecide`. Android parity:
        // NativeBridge.webSessionCall / webSessionDecide. No value is logged.
        let webSessionCall: @convention(block) (String, String, String) -> Void = { callbackId, method, argsJson in
            if !IosContainer.companion.shared.webSessionCall(callbackId: callbackId, method: method, argsJson: argsJson) {
                NSLog("webSessionCall: refused a malformed callback id")
            }
        }
        let webSessionDecide: @convention(block) (String, Bool) -> Void = { callbackId, verdict in
            IosContainer.companion.shared.webSessionDecide(callbackId: callbackId, verdict: verdict)
        }
        // `this.host.saveConfig` (desktop parachord#1728): the supplier's
        // `saveConfig` calls this; the shared PluginConfigJsCalls saves and
        // answers `window.__pcSaveConfigCallbacks[callbackId]`. Android parity:
        // NativeBridge.saveConfig. Nothing in the patch is logged.
        let saveConfig: @convention(block) (String, String, String) -> Void = { callbackId, pluginId, patchJson in
            if !IosContainer.companion.shared.pluginSaveConfig(callbackId: callbackId, pluginId: pluginId, patchJson: patchJson) {
                NSLog("saveConfig: refused a malformed callback id")
            }
        }
        bridge.setObject(saveConfig, forKeyedSubscript: "saveConfig" as NSString)
        bridge.setObject(webSessionCall, forKeyedSubscript: "webSessionCall" as NSString)
        bridge.setObject(webSessionDecide, forKeyedSubscript: "webSessionDecide" as NSString)
        context.setObject(bridge, forKeyedSubscript: "NativeBridge" as NSString)
    }

    /// Resume an Apple Music catalog read. Passes the response body as a
    /// string (the bootstrap's `__amCatalog` parses it), or no args when the
    /// read failed. Must run on the JSContext's thread (main).
    private static func fireAmCatalogCallback(context: JSContext, callbackId: String, body: String?) {
        let callbacks = context.objectForKeyedSubscript("__amCatalogCallbacks")
        let callback = callbacks?.objectForKeyedSubscript(callbackId)
        if let callback, !callback.isUndefined {
            callback.call(withArguments: body != nil ? [body!] : [])
        }
    }

    /// Resume the `window.resolveMbidForLove` promise (#215). Mirrors
    /// `fireFetchCallback`: invoke `window.__resolveMbidCallbacks[callbackId]`
    /// with the MBID string, or no args when null (JS `mbidOrNull || null`
    /// resolves to null). Must run on the JSContext's thread (main).
    private static func fireMbidCallback(context: JSContext, callbackId: String, mbid: String?) {
        let callbacks = context.objectForKeyedSubscript("__resolveMbidCallbacks")
        let callback = callbacks?.objectForKeyedSubscript(callbackId)
        if let callback, !callback.isUndefined {
            callback.call(withArguments: mbid != nil ? [mbid!] : [])
        }
    }

    /// Bounded session for `.axe` plugin `fetch()` calls (matches Android's
    /// `NativeBridge.pluginHttpClient`): fast connect/read timeouts so unreachable
    /// self-hosted servers fail quickly instead of stalling for 60 s.
    private static let pluginFetchSession: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 8
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config)
    }()

    /// Shared fetch implementation: URLSession → `{ok,status,body}`
    /// envelope (matching Android's `NativeBridge.fetchAsync`) → resolve
    /// the JS Promise via `window.__fetchCallbacks[callbackId]`.
    private static func performFetch(
        context: JSContext,
        callbackId: String,
        url: String, method: String, headersJson: String, body: String
    ) {
        guard let requestURL = URL(string: url) else {
            fireFetchCallback(context: context, callbackId: callbackId,
                              envelope: errorEnvelope("Invalid URL: \(url)"))
            return
        }
        var request = URLRequest(url: requestURL)
        request.httpMethod = method
        if let headersData = headersJson.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: headersData),
           let headers = parsed as? [String: String] {
            for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        }
        // Parachord's User-Agent unless the plugin set its own: plugins now
        // ask api.listenbrainz.org (#606), and MetaBrainz blocks clients that
        // don't identify themselves. Android's plugin fetch inherits it from
        // the shared OkHttp client.
        if request.value(forHTTPHeaderField: "User-Agent") == nil {
            request.setValue(IosContainer.companion.shared.appConfig.userAgent, forHTTPHeaderField: "User-Agent")
        }
        if !body.isEmpty { request.httpBody = body.data(using: .utf8) }
        Task.detached {
            do {
                let (data, response) = try await pluginFetchSession.data(for: request)
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                let envelope: [String: Any] = [
                    "ok": (200..<300).contains(status),
                    "status": status,
                    "body": String(data: data, encoding: .utf8) ?? "",
                ]
                await MainActor.run {
                    fireFetchCallback(context: context, callbackId: callbackId, envelope: envelope)
                }
            } catch {
                await MainActor.run {
                    fireFetchCallback(context: context, callbackId: callbackId,
                                      envelope: errorEnvelope(error.localizedDescription))
                }
            }
        }
    }

    /// Attach a `console.log` / info / warn / error / debug polyfill
    /// that routes through `__nativeLog(level, message)` to the
    /// caller-provided `onLog` closure. Fires synchronously inside the
    /// next `evaluateScript`; if `onLog` updates SwiftUI state it MUST
    /// dispatch to the main actor itself.
    static func attachConsole(
        to context: JSContext,
        onLog: @escaping (_ level: String, _ message: String) -> Void
    ) {
        let nativeLog: @convention(block) (String, String) -> Void = { level, message in
            onLog(level, message)
        }
        context.setObject(
            nativeLog,
            forKeyedSubscript: "__nativeLog" as NSString
        )
        context.evaluateScript("""
            (function() {
                var levels = ['log', 'info', 'warn', 'error', 'debug'];
                if (typeof console === 'undefined') { console = {}; }
                levels.forEach(function(level) {
                    console[level] = function() {
                        var args = Array.prototype.slice.call(arguments);
                        __nativeLog(level, args.map(String).join(' '));
                    };
                });
            })();
        """)
    }

    /// Attach a `window.fetch` polyfill that routes through
    /// `__nativeFetchAsync(callbackId, url, method, headersJson, body)`
    /// to a Swift `URLSession` call, then resolves the JS Promise via
    /// `window.__fetchCallbacks[callbackId](envelopeStr)`. Mirrors the
    /// Android `NativeBridge.fetchAsync` callback pattern in
    /// `bootstrap.html` byte-for-byte so .axe plugins written against
    /// the Android host work unmodified on iOS.
    ///
    /// The Swift block fires synchronously on whatever thread JS's
    /// `evaluateScript` was called from; the `URLSession.shared.data`
    /// work happens on the system's URL-loading queue; the callback
    /// dispatches BACK to main before invoking the JS callback,
    /// because `JSContext` is thread-bound to its creation thread
    /// (main in our setup).
    ///
    /// Captures `context` strongly — fine for the smoke test, but
    /// production should hold a weak ref or pin the closure's lifetime
    /// to the runtime's.
    static func attachFetch(to context: JSContext) {
        let nativeFetchAsync: @convention(block) (
            _ callbackId: String,
            _ url: String,
            _ method: String,
            _ headersJson: String,
            _ body: String
        ) -> Void = { callbackId, url, method, headersJson, body in
            guard let requestURL = URL(string: url) else {
                fireFetchCallback(
                    context: context,
                    callbackId: callbackId,
                    envelope: errorEnvelope("Invalid URL: \(url)")
                )
                return
            }
            var request = URLRequest(url: requestURL)
            request.httpMethod = method
            // headersJson is the JSON of the JS options.headers object —
            // a flat map of header-name → string-value. Parse defensively
            // (.axe plugins occasionally pass empty objects or arrays).
            if let headersData = headersJson.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: headersData),
               let headers = parsed as? [String: String] {
                for (name, value) in headers {
                    request.setValue(value, forHTTPHeaderField: name)
                }
            }
            if !body.isEmpty {
                request.httpBody = body.data(using: .utf8)
            }
            Task.detached {
                do {
                    let (data, response) = try await pluginFetchSession.data(for: request)
                    let httpResponse = response as? HTTPURLResponse
                    let status = httpResponse?.statusCode ?? 0
                    let responseBody = String(data: data, encoding: .utf8) ?? ""
                    let envelope: [String: Any] = [
                        "ok": (200..<300).contains(status),
                        "status": status,
                        "body": responseBody,
                    ]
                    await MainActor.run {
                        fireFetchCallback(
                            context: context,
                            callbackId: callbackId,
                            envelope: envelope
                        )
                    }
                } catch {
                    await MainActor.run {
                        fireFetchCallback(
                            context: context,
                            callbackId: callbackId,
                            envelope: errorEnvelope(error.localizedDescription)
                        )
                    }
                }
            }
        }
        context.setObject(
            nativeFetchAsync,
            forKeyedSubscript: "__nativeFetchAsync" as NSString
        )
        // JS-side polyfill matches `app/src/main/assets/js/bootstrap.html`
        // for byte-compatibility with .axe plugins ported from Android.
        // The `window` alias is required because Android's WebView
        // provides `window` natively; JSC is pure JavaScript and only
        // has `globalThis`. Aliasing once at the top means every plugin
        // that does `window.fetch(...)` keeps working unmodified.
        context.evaluateScript("""
            (function() {
                if (typeof window === 'undefined') { globalThis.window = globalThis; }
                window.__fetchCallbacks = window.__fetchCallbacks || {};
                var __fetchIdCounter = 0;
                window.fetch = function(url, options) {
                    options = options || {};
                    var method = (options.method || 'GET').toUpperCase();
                    var headers = JSON.stringify(options.headers || {});
                    var body = typeof options.body === 'string' ? options.body
                             : options.body ? JSON.stringify(options.body) : '';
                    var callbackId = 'fetch_' + (++__fetchIdCounter);
                    return new Promise(function(resolve, reject) {
                        window.__fetchCallbacks[callbackId] = function(envelopeStr) {
                            delete window.__fetchCallbacks[callbackId];
                            try {
                                var parsed = JSON.parse(envelopeStr);
                                var responseBody = parsed.body || '';
                                if (parsed.error) {
                                    reject(new Error(parsed.error));
                                    return;
                                }
                                resolve({
                                    ok: parsed.ok,
                                    status: parsed.status,
                                    statusText: parsed.ok ? 'OK' : 'Error',
                                    text: function() { return Promise.resolve(responseBody); },
                                    json: function() {
                                        try { return Promise.resolve(JSON.parse(responseBody)); }
                                        catch (e) { return Promise.reject(e); }
                                    }
                                });
                            } catch (e) { reject(e); }
                        };
                        __nativeFetchAsync(callbackId, url, method, headers, body);
                    });
                };
            })();
        """)
    }

    /// Attach a `window.storage.get(key)` / `set(key, value)` polyfill
    /// backed by `UserDefaults`. Mirrors the Android
    /// `NativeBridge.storageGet` / `storageSet` allowlist —
    /// keys MUST start with `parachord.` or `plugin.` or the get
    /// returns null / the set is dropped. Without that allowlist,
    /// a compromised .axe plugin could read arbitrary settings.
    ///
    /// For a smoke-test demo we go straight to `UserDefaults.standard`.
    /// The Android production path goes through DataStore (typed,
    /// async, observable). When the shared `KvStore` /
    /// `SettingsStore` gets wired through Koin on iOS, this should
    /// swap to call into shared Kotlin so storage stays unified
    /// between native code and JS plugins.
    static func attachStorage(to context: JSContext) {
        let nativeStorageGet: @convention(block) (String) -> String? = { key in
            guard isAllowedStorageKey(key) else { return nil }
            return UserDefaults.standard.string(forKey: key)
        }
        let nativeStorageSet: @convention(block) (String, String) -> Void = { key, value in
            guard isAllowedStorageKey(key) else { return }
            UserDefaults.standard.set(value, forKey: key)
        }
        context.setObject(
            nativeStorageGet,
            forKeyedSubscript: "__nativeStorageGet" as NSString
        )
        context.setObject(
            nativeStorageSet,
            forKeyedSubscript: "__nativeStorageSet" as NSString
        )
        context.evaluateScript("""
            (function() {
                if (typeof window === 'undefined') { globalThis.window = globalThis; }
                window.storage = {
                    get: function(key) { return __nativeStorageGet(key); },
                    set: function(key, value) { __nativeStorageSet(key, value); }
                };
            })();
        """)
    }

    // MARK: - Helpers

    private static func isAllowedStorageKey(_ key: String) -> Bool {
        return key.hasPrefix("parachord.") || key.hasPrefix("plugin.")
    }

    private static func errorEnvelope(_ message: String) -> [String: Any] {
        return [
            "ok": false,
            "status": 0,
            "body": "",
            "error": message,
        ]
    }

    /// Call back into JS to resolve a pending fetch. Calls the
    /// JSValue function directly via `JSValue.call(withArguments:)`
    /// — no string-escaping into `evaluateScript`, no risk of JS
    /// injection if the upstream returns funky body content.
    private static func fireFetchCallback(
        context: JSContext,
        callbackId: String,
        envelope: [String: Any]
    ) {
        guard let envelopeData = try? JSONSerialization.data(
            withJSONObject: envelope,
            options: []
        ),
        let envelopeStr = String(data: envelopeData, encoding: .utf8) else {
            return
        }
        let callbacks = context.objectForKeyedSubscript("__fetchCallbacks")
        let callback = callbacks?.objectForKeyedSubscript(callbackId)
        if let callback, !callback.isUndefined {
            callback.call(withArguments: [envelopeStr])
        }
    }
}

/// Phase 2 + 2.5 "Hello-shared" smoke test.
///
/// Phase 2 (the static, pure-math section): proves the
/// `Shared.framework` static binary links, ObjC interop exposes
/// Kotlin classes + companion constants, and top-level Kotlin
/// functions are reachable from Swift (`scoreConfidence` is
/// declared in `ResolverModels.kt` so it bridges as
/// `ResolverModelsKt.scoreConfidence`).
///
/// Phase 2.5 (the async section): proves Ktor's Darwin engine
/// fires real HTTP, kotlinx.serialization parses live JSON on iOS,
/// and Kotlin `suspend fun` bridges to Swift `async throws` end-to-
/// end. Calls MusicBrainz because it's the only first-party API
/// surface in the shared module that needs no auth.
/// Phase 1–4 smoke-test harness. Kept as a "Dev" tab in the real app
/// shell so the platform-actual proofs (resolver scoring, JSC, mosaic,
/// AVPlayer, queue, MusicKit, Spotify Connect, OAuth) stay one tap away
/// while real screens get built out in phase 5.
struct DevSmokeTestView: View {
    private let smokeTest = IosSmokeTest()
    private let threshold = ResolverScoring.companion.MIN_CONFIDENCE_THRESHOLD

    private let correctMatch = ResolverModelsKt.scoreConfidence(
        targetTitle: "Imagine",
        targetArtist: "John Lennon",
        matchedTitle: "Imagine",
        matchedArtist: "John Lennon",
        targetIsrc: nil, targetMbid: nil, matchedIsrc: nil, matchedMbid: nil
    )

    private let wrongArtist = ResolverModelsKt.scoreConfidence(
        targetTitle: "Imagine",
        targetArtist: "John Lennon",
        matchedTitle: "Imagine",
        matchedArtist: "A Perfect Circle",
        targetIsrc: nil, targetMbid: nil, matchedIsrc: nil, matchedMbid: nil
    )

    private let noMatch = ResolverModelsKt.scoreConfidence(
        targetTitle: "Imagine",
        targetArtist: "John Lennon",
        matchedTitle: "Smells Like Teen Spirit",
        matchedArtist: "Nirvana",
        targetIsrc: nil, targetMbid: nil, matchedIsrc: nil, matchedMbid: nil
    )

    @State private var artistQuery = "Radiohead"
    @State private var artists: [SmokeTestArtist] = []
    @State private var loading = false
    @State private var error: String?

    @State private var mosaicURL: URL?
    @State private var mosaicLoading = false
    @State private var mosaicError: String?

    @State private var jsResults: [(label: String, value: String)] = []
    @State private var jsError: String?
    @State private var jsConsoleOutput: [String] = []
    @State private var jsPolyfillsAttached = false

    @State private var pluginIds: [String] = []
    @State private var pluginResolveResult: String?
    @State private var pluginLoading = false
    @State private var pluginError: String?

    @State private var avPlayer = IosAVPlayer()
    @State private var queue: QueuePlaybackCoordinator?
    @State private var musicKit = IosMusicKitPlayer()
    @State private var oauthManager = IosOAuthManager()
    @State private var pkceSample: (verifier: String, challenge: String, state: String)?
    @State private var oauthError: String?
    @State private var spotifyConnect = IosSpotifyConnect()

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                header
                resolverScoringCard
                pluginHostCard
                queueCard
                avPlayerCard
                musicKitCard
                spotifyConnectCard
                oauthCard
                jsRuntimeCard
                mosaicSmokeTestCard
                ktorSmokeTestCard
            }
            .padding()
        }
    }

    // MARK: - Phase 2 (sync)

    private var header: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("Parachord")
                .font(.largeTitle.weight(.semibold))
            Text("Hello, shared 👋")
                .font(.title3)
                .foregroundStyle(.secondary)
        }
    }

    private var resolverScoringCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Resolver scoring (shared module, sync)")
                .font(.headline)

            row(label: "MIN_CONFIDENCE_THRESHOLD", value: threshold)
            Divider()
            row(label: "Imagine / Lennon → Imagine / Lennon", value: correctMatch)
            row(label: "Imagine / Lennon → Imagine / A Perfect Circle", value: wrongArtist)
            row(label: "Imagine / Lennon → Teen Spirit / Nirvana", value: noMatch)
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
    }

    private var expectedSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Expected:")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
            Text("• Threshold: 0.6")
                .font(.caption)
            Text("• Both-match: 0.95")
                .font(.caption)
            Text("• Single-axis match: 0.50 (filtered by threshold)")
                .font(.caption)
            Text("• Neither: 0.50 (filtered by threshold)")
                .font(.caption)
        }
        .foregroundStyle(.secondary)
    }

    // MARK: - Phase 2.5 (async / Ktor)

    private var ktorSmokeTestCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("MusicBrainz search (Ktor Darwin, async)")
                .font(.headline)

            HStack(spacing: 8) {
                TextField("Artist name", text: $artistQuery)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()

                Button {
                    Task { await runSearch() }
                } label: {
                    if loading {
                        ProgressView()
                    } else {
                        Text("Search")
                    }
                }
                .buttonStyle(.borderedProminent)
                .disabled(loading || artistQuery.trimmingCharacters(in: .whitespaces).isEmpty)
            }

            if let error {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(.red)
            }

            ForEach(artists, id: \.id) { artist in
                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text(artist.name)
                            .font(.body.weight(.medium))
                        if let topTag = artist.topTag {
                            Text(topTag)
                                .font(.caption2)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.accentColor.opacity(0.15))
                                .clipShape(Capsule())
                        }
                    }
                    if let disambig = artist.disambiguation {
                        Text(disambig)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.vertical, 4)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        // Auto-run for the prefilled query on first appear. Subsequent
        // queries come from the Search button. This is meant as nice
        // UX *and* makes the async path observable end-to-end without
        // needing to script a synthetic tap in the screenshot harness.
        .task {
            if artists.isEmpty && error == nil && !loading {
                await runSearch()
            }
        }
    }

    private func runSearch() async {
        loading = true
        error = nil
        artists = []
        do {
            let results = try await smokeTest.searchArtists(
                query: artistQuery,
                limit: 5
            )
            artists = results
        } catch {
            self.error = "Error: \(error.localizedDescription)"
        }
        loading = false
    }

    // MARK: - Phase 4 (CoreGraphics mosaic)

    private var mosaicSmokeTestCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Playlist mosaic (CoreGraphics, async)")
                .font(.headline)

            Text(
                "Downloads 4 images via Ktor, composites them 2×2 at 600×600 " +
                "via UIGraphicsImageRenderer, writes JPEG to Application Support. " +
                "Returns the file:// URL that ImageEnrichmentService would store."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            HStack(spacing: 8) {
                Button {
                    Task { await runMosaic() }
                } label: {
                    if mosaicLoading {
                        ProgressView()
                    } else {
                        Text("Compose Mosaic")
                    }
                }
                .buttonStyle(.borderedProminent)
                .disabled(mosaicLoading)

                if let mosaicURL {
                    Text(mosaicURL.lastPathComponent)
                        .font(.caption.monospaced())
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                }
            }

            if let mosaicError {
                Text(mosaicError)
                    .font(.caption)
                    .foregroundStyle(.red)
            }

            if let mosaicURL,
               let uiImage = UIImage(contentsOfFile: mosaicURL.path) {
                Image(uiImage: uiImage)
                    .resizable()
                    .aspectRatio(contentMode: .fit)
                    .frame(maxWidth: 300)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        // Auto-run on first appear so the screenshot harness can
        // observe the full pipeline (download + composite + write +
        // render) without a synthetic tap. Subsequent runs come from
        // the button.
        .task {
            if mosaicURL == nil && mosaicError == nil && !mosaicLoading {
                await runMosaic()
            }
        }
    }

    // MARK: - Phase 4.4 (AVPlayer)

    /// Stable, free-to-stream test track. SoundHelix hosts a set of
    /// algorithmic compositions that have been online for years and
    /// don't require any auth — perfect for proving AVPlayer + audio
    /// session work in our setup without depending on a resolved
    /// Spotify / Apple Music / SoundCloud URL.
    private static let testAudioURL =
        "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3"

    private var avPlayerCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("AVPlayer (Phase 4.4)")
                .font(.headline)
            Text(
                "Direct AVFoundation playback of an HTTPS audio stream " +
                "via the `.playback` AVAudioSession category. Foundation " +
                "for the iOS half of `PlaybackEngine` — queue, shuffle, " +
                "repeat, skip next/prev, and lock-screen now-playing are " +
                "follow-ups (phase 4.4.5 and 4.5)."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            HStack(spacing: 8) {
                Button(loadButtonLabel) {
                    if avPlayer.status == .idle || avPlayer.status == .failed {
                        avPlayer.load(
                            url: Self.testAudioURL,
                            title: "SoundHelix Song 1",
                            artist: "T. Schürger"
                        )
                    } else {
                        avPlayer.stop()
                    }
                }
                .buttonStyle(.bordered)

                Button(avPlayer.isPlaying ? "Pause" : "Play") {
                    avPlayer.togglePlayPause()
                }
                .buttonStyle(.borderedProminent)
                .disabled(avPlayer.status == .idle
                          || avPlayer.status == .loading
                          || avPlayer.status == .failed)

                Spacer()

                Text("status: \(avPlayer.status.rawValue)")
                    .font(.caption.monospaced())
                    .foregroundStyle(.secondary)
            }

            if avPlayer.duration > 0 {
                Slider(
                    value: Binding(
                        get: { avPlayer.currentTime },
                        set: { avPlayer.seek(to: $0) }
                    ),
                    in: 0...avPlayer.duration
                )
                .tint(.accentColor)

                HStack {
                    Text(Self.formatTime(avPlayer.currentTime))
                    Spacer()
                    Text(Self.formatTime(avPlayer.duration))
                }
                .font(.caption.monospacedDigit())
                .foregroundStyle(.secondary)
            }

            if let error = avPlayer.errorMessage {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        // No auto-play here in phase 4.6 — the queue card below owns the
        // single shared `avPlayer` and drives it through a multi-track
        // queue. This card is now the transport + now-playing view of
        // whatever the queue is playing.
    }

    // MARK: - Phase 4.6 (queue coordinator)

    /// Three stable free-stream SoundHelix tracks for the queue demo.
    private static let queueTracks: [(title: String, url: String)] = [
        ("SoundHelix Song 1", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3"),
        ("SoundHelix Song 2", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-2.mp3"),
        ("SoundHelix Song 3", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-3.mp3"),
    ]

    private var queueCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Queue (Phase 4.6)")
                .font(.headline)
            queueBlurb
            if let queue {
                queueControls(queue)
                queueNowPlaying(queue)
                queueUpNext(queue)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        // Stand up the coordinator (wrapping the shared avPlayer) on
        // first appear and load a 3-track queue. Auto-plays track 1
        // immediately; the queue drives auto-advance on track end.
        .task {
            if queue == nil {
                let coordinator = QueuePlaybackCoordinator(
                    player: avPlayer,
                    musicKit: IosMusicKitPlayer(),
                    spotify: IosSpotifyConnect(),
                    resolverCache: IosTrackResolverCache.shared,
                    // Dev-tab smoke test — don't install the audio-session monitor
                    // (the primary AppPlayback coordinator owns it). #322.
                    installLifecycleMonitor: false
                )
                queue = coordinator
                let tracks = Self.queueTracks.enumerated().map { idx, t in
                    Self.makeTrack(id: "smoke-queue-\(idx)", title: t.title, url: t.url)
                }
                coordinator.setQueue(tracks, startIndex: 0)
            }
        }
    }

    @ViewBuilder
    private var queueBlurb: some View {
        Text(
            "Shared KMP `QueueManager` drives the iOS `IosAVPlayer` " +
            "through a 3-track queue. No queue logic reimplemented in " +
            "Swift — setQueue / skipNext / skipPrevious / playFromQueue " +
            "/ shuffle all run in the shared module exactly as on Android."
        )
        .font(.caption)
        .foregroundStyle(.secondary)
    }

    @ViewBuilder
    private func queueControls(_ queue: QueuePlaybackCoordinator) -> some View {
        HStack(spacing: 8) {
            Button("◀ prev") { queue.skipPrevious() }
                .buttonStyle(.bordered)
            Button("next ▶") { queue.skipNext() }
                .buttonStyle(.bordered)
            Button(queue.shuffleEnabled ? "shuffle: on" : "shuffle: off") {
                queue.toggleShuffle()
            }
            .buttonStyle(.bordered)
            .tint(queue.shuffleEnabled ? .accentColor : .gray)
            Spacer()
        }
    }

    @ViewBuilder
    private func queueNowPlaying(_ queue: QueuePlaybackCoordinator) -> some View {
        if let current = queue.currentTrack {
            HStack {
                Image(systemName: "play.fill")
                    .font(.caption)
                    .foregroundStyle(Color.accentColor)
                Text("Now: \(current.title)")
                    .font(.callout.weight(.medium))
            }
        }
    }

    @ViewBuilder
    private func queueUpNext(_ queue: QueuePlaybackCoordinator) -> some View {
        if !queue.upNext.isEmpty {
            Text("Up Next (\(queue.upNext.count))")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
            ForEach(Array(queue.upNext.enumerated()), id: \.offset) { index, track in
                Button {
                    queue.playFromQueue(index)
                } label: {
                    HStack {
                        Text("\(index + 1).")
                            .font(.caption.monospaced())
                            .foregroundStyle(.secondary)
                        Text(track.title)
                            .font(.callout)
                        Spacer()
                    }
                }
                .buttonStyle(.plain)
            }
        } else if queue.currentTrack != nil {
            Text("queue exhausted")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    /// Build a shared `Track` for the queue demo. Broken out of the
    /// `.map` closure because the 19-parameter Kotlin-bridged
    /// initializer overwhelms Swift's inline type-checker inside a
    /// trailing closure. An explicit return type + statement context
    /// keeps the build fast.
    private static func makeTrack(id: String, title: String, url: String) -> Track {
        return Track(
            id: id,
            title: title,
            artist: "T. Schürger",
            album: nil,
            albumId: nil,
            duration: nil,
            artworkUrl: nil,
            sourceType: "direct",
            sourceUrl: url,
            addedAt: 0,
            resolver: "direct",
            spotifyUri: nil,
            soundcloudId: nil,
            spotifyId: nil,
            appleMusicId: nil,
            isrc: nil,
            recordingMbid: nil,
            artistMbid: nil,
            releaseMbid: nil,
            crossResolverEnrichedAt: nil, inCollection: true, albumArtist: nil, fileAlbumArtist: nil, discNumber: nil, trackNumber: nil, year: nil
        )
    }

    private var loadButtonLabel: String {
        switch avPlayer.status {
        case .idle, .failed: "Load track"
        default: "Stop"
        }
    }

    private static func formatTime(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let s = Int(seconds)
        return String(format: "%d:%02d", s / 60, s % 60)
    }

    // MARK: - Phase 4.7 (MusicKit)

    private var musicKitCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("MusicKit (Phase 4.7)")
                .font(.headline)
            Text(
                "Native Apple Music via `ApplicationMusicPlayer.shared` — " +
                "no WebView/JS bridge like Android. Auth status reads with " +
                "just the usage-description string; requesting access + " +
                "catalog playback need the MusicKit capability (Xcode → " +
                "Signing & Capabilities → + MusicKit), an Apple Music " +
                "subscription, and a real device."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            HStack {
                Text("authorization:")
                    .font(.callout)
                Text(musicKit.authorizationStatus)
                    .font(.callout.monospaced())
                    .foregroundStyle(
                        musicKit.authorizationStatus == "authorized" ? .green : .orange
                    )
                Spacer()
                Button("Request") {
                    Task { await musicKit.requestAuthorization() }
                }
                .buttonStyle(.bordered)
            }

            if let error = musicKit.lastError {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
    }

    // MARK: - Phase 4.8 (Spotify Connect)

    private var spotifyConnectCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Spotify Connect (Phase 4.8)")
                .font(.headline)
            Text(
                "Web API (Connect over HTTP), not the Spotify iOS SDK — " +
                "same decision as Android. The HTTP surface (getDevices / " +
                "transfer / startPlayback / pause / seek) is reused from " +
                "the shared SpotifyClient unchanged; only the device-wake " +
                "deep link is iOS-specific. Play needs an OAuth token + " +
                "Premium account."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            HStack {
                Text("Spotify app installed:")
                    .font(.callout)
                Text(spotifyConnect.spotifyInstalled ? "yes" : "no")
                    .font(.callout.monospaced())
                    .foregroundStyle(spotifyConnect.spotifyInstalled ? .green : .orange)
                Spacer()
                Button("Wake") { spotifyConnect.wakeSpotify() }
                    .buttonStyle(.bordered)
                    .disabled(!spotifyConnect.spotifyInstalled)
            }

            if let action = spotifyConnect.lastAction {
                Text(action)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .task {
            spotifyConnect.refreshInstalled()
        }
    }

    // MARK: - Phase 4.9 (OAuth / ASWebAuthenticationSession)

    private var oauthCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("OAuth — PKCE (Phase 4.9)")
                .font(.headline)
            Text(
                "PKCE + state via `ASWebAuthenticationSession`. The crypto " +
                "path (SecRandom → SHA256 → base64url) is verifiable here; " +
                "the full authorize round-trip needs a real client_id, a " +
                "registered parachord:// redirect, and an interactive login."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            if let pkce = pkceSample {
                VStack(alignment: .leading, spacing: 4) {
                    pkceRow("verifier", pkce.verifier)
                    pkceRow("challenge", pkce.challenge)
                    pkceRow("state", pkce.state)
                    Text("challenge = base64url(SHA256(verifier)) ✓")
                        .font(.caption2)
                        .foregroundStyle(.green)
                }
                .padding(8)
                .background(Color.black.opacity(0.06))
                .clipShape(RoundedRectangle(cornerRadius: 6))
            }

            if let oauthError {
                Text(oauthError)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .task {
            if pkceSample == nil {
                pkceSample = IosOAuthManager.samplePKCE()
            }
        }
    }

    private func pkceRow(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .font(.caption2.monospaced())
                .foregroundStyle(.secondary)
                .frame(width: 72, alignment: .leading)
            Text(value)
                .font(.caption2.monospaced())
                .lineLimit(1)
                .truncationMode(.middle)
        }
    }

    // MARK: - Cross-platform .axe plugin host

    private var pluginHostCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(".axe plugin host (cross-platform)")
                .font(.headline)

            Text(
                "Loads resolver-loader.js + the bundled .axe plugins into " +
                "JavaScriptCore via the SHARED PluginManager — the same host " +
                "as desktop + Android. Swift provides NativeBridge " +
                "(log/fetch/storage); the plugins run unmodified."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            if pluginLoading {
                ProgressView()
            }

            if !pluginIds.isEmpty {
                Text("Loaded \(pluginIds.count) plugins:")
                    .font(.caption.weight(.semibold))
                Text(pluginIds.joined(separator: ", "))
                    .font(.caption.monospaced())
                    .foregroundStyle(.secondary)
            }

            if let pluginResolveResult {
                Divider()
                Text("resolve(\"Spoon\", \"The Underdog\"):")
                    .font(.caption.weight(.semibold))
                Text(pluginResolveResult)
                    .font(.caption.monospaced())
                    .foregroundStyle(pluginResolveResult.hasPrefix("error") ? .red : .green)
                    .lineLimit(4)
            }

            if let pluginError {
                Text(pluginError)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .task {
            if pluginIds.isEmpty && pluginError == nil {
                await runPluginHost()
            }
        }
    }

    private func runPluginHost() async {
        pluginLoading = true
        let container = IosContainer.companion.shared
        // Attach the NativeBridge the bootstrap polyfills reference, BEFORE
        // PluginManager initializes the runtime.
        container.pluginJsRuntime.nativeBridgeInstaller = { ctx in
            JsPolyfills.installNativeBridge(to: ctx)
        }
        do {
            let ids = try await container.loadPluginsAndList()
            pluginIds = ids
            // Drive the full iOS resolver pipeline: IosResolverCoordinator
            // fans out resolve() across stream-capable resolvers concurrently
            // (unique JSC result keys, no clobber), re-scores via
            // scoreConfidence, and ranks via selectRanked. Proves the
            // coordinator end-to-end before the UI layers sit on top.
            let ranked = try await container.resolveSources(
                artist: "Spoon",
                title: "The Underdog",
                album: nil,
                spotifyId: nil,
                appleMusicId: nil,
                targetIsrc: nil,
                targetMbid: nil
            )
            if ranked.isEmpty {
                pluginResolveResult = "(no source above 0.60 floor)"
            } else {
                pluginResolveResult = ranked
                    .map { "\($0.resolver)@\(String(format: "%.2f", $0.confidence?.doubleValue ?? 0))" }
                    .joined(separator: ", ")
            }
        } catch {
            pluginError = "error: \(error.localizedDescription)"
        }
        pluginLoading = false
    }

    // MARK: - Phase 4.1 (JavaScriptCore)

    private var jsRuntimeCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("JavaScriptCore runtime (Phase 4.1)")
                .font(.headline)

            Text(
                "Stands up a JSContext via shared `IosJsRuntime`, then runs " +
                "synchronous + async JS through `evaluate(script)`. Polyfills " +
                "for fetch/console/storage land in a follow-up — the binding " +
                "gap for JS↔Kotlin callbacks is documented in IosJsRuntime.kt."
            )
            .font(.caption)
            .foregroundStyle(.secondary)

            ForEach(jsResults, id: \.label) { result in
                HStack(alignment: .top) {
                    Text(result.label)
                        .font(.callout.monospaced())
                    Spacer()
                    Text(result.value)
                        .font(.callout.monospacedDigit())
                        .foregroundStyle(.green)
                }
            }

            if let jsError {
                Text(jsError)
                    .font(.caption)
                    .foregroundStyle(.red)
            }

            if !jsConsoleOutput.isEmpty {
                Divider()
                Text("console.log polyfill (phase 4.2)")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 2) {
                    ForEach(Array(jsConsoleOutput.enumerated()), id: \.offset) { _, line in
                        Text(line)
                            .font(.caption.monospaced())
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                .padding(8)
                .background(Color.black.opacity(0.06))
                .clipShape(RoundedRectangle(cornerRadius: 6))
            }
        }
        .padding()
        .background(Color(.systemGray6))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .task {
            if jsResults.isEmpty && jsError == nil {
                await runJsEvaluations()
            }
        }
    }

    private func runJsEvaluations() async {
        do {
            // Phase 4.2: stand up the runtime so `nativeContext` is
            // populated, then attach Swift-side polyfills BEFORE
            // running any script that uses `console.log`.
            try await smokeTest.ensureJsRuntimeReady()
            if !jsPolyfillsAttached,
               let ctx = smokeTest.jsRuntime.nativeContext {
                JsPolyfills.attachConsole(to: ctx) { level, message in
                    // JS callback fires synchronously during
                    // `evaluateScript`, on whatever thread Kotlin's
                    // coroutine ended up on — bounce to main before
                    // mutating SwiftUI state.
                    Task { @MainActor in
                        jsConsoleOutput.append("[\(level)] \(message)")
                    }
                }
                JsPolyfills.attachFetch(to: ctx)
                JsPolyfills.attachStorage(to: ctx)
                jsPolyfillsAttached = true
            }

            // Drive four cases:
            //   1. Synchronous arithmetic — runtime alive
            //   2. JSON.stringify — built-in globals work
            //   3. Synchronous IIFE returning a string — the pattern
            //      .axe plugins use when they're not awaiting native
            //      callbacks
            //   4. console.log via the polyfill — JS calls
            //      `__nativeLog(level, message)`, which the Swift
            //      block fires, which appends a line to the
            //      `jsConsoleOutput` panel below. This is the JS→Swift
            //      callback path the rest of phase 4 (fetch, storage,
            //      MBID resolution) all sit on top of.
            let cases: [(label: String, script: String)] = [
                ("2 + 40", "2 + 40"),
                ("JSON.stringify({a:1,b:[2,3]})", "JSON.stringify({a:1,b:[2,3]})"),
                ("IIFE returning string", "(function() { var x = 21; return JSON.stringify({status: 'ok', value: x * 2}); })()"),
                (
                    "console.log → polyfill",
                    """
                    (function() {
                        console.log('hello from JS', 42, {plug: 'in'});
                        console.warn('warn-level message');
                        console.error('error-level message');
                        return 'logged ' + 3 + ' lines';
                    })()
                    """
                ),
                (
                    "storage.set + get round-trip",
                    """
                    (function() {
                        var key = 'parachord.smoke-test.phase4_3';
                        var value = 'roundtrip-' + Date.now();
                        storage.set(key, value);
                        var got = storage.get(key);
                        return JSON.stringify({set: value, got: got, match: got === value});
                    })()
                    """
                ),
                (
                    "storage allowlist (no prefix)",
                    """
                    (function() {
                        storage.set('attacker.steals.spotify.token', 'pwned');
                        var got = storage.get('attacker.steals.spotify.token');
                        return JSON.stringify({got: got === null ? 'null' : got});
                    })()
                    """
                ),
                (
                    "fetch → console (async)",
                    """
                    (function() {
                        fetch('https://musicbrainz.org/ws/2/artist?query=radiohead&limit=1&fmt=json', {
                            headers: { 'Accept': 'application/json' }
                        })
                        .then(function(r) { return r.json(); })
                        .then(function(data) {
                            var first = (data.artists && data.artists[0]) || {};
                            console.log('fetch ok →', first.name || '<no name>', '(' + (first['sort-name'] || '?') + ')');
                        })
                        .catch(function(e) {
                            console.error('fetch failed:', e.message);
                        });
                        return 'fetching… (check console below)';
                    })()
                    """
                ),
            ]
            var collected: [(label: String, value: String)] = []
            for (label, script) in cases {
                let result = try await smokeTest.evaluateJs(script: script)
                collected.append((label: label, value: result ?? "<null>"))
            }
            jsResults = collected
        } catch {
            jsError = "Error: \(error.localizedDescription)"
        }
    }

    private func runMosaic() async {
        mosaicLoading = true
        mosaicError = nil
        // picsum.photos has stable, deterministic 300×300 endpoints that
        // serve real photo content — perfect for proving the composite
        // pipeline without depending on MB/CAA's release-group MBIDs being
        // exactly right.
        let urls = [
            "https://picsum.photos/id/1/300/300",
            "https://picsum.photos/id/100/300/300",
            "https://picsum.photos/id/200/300/300",
            "https://picsum.photos/id/300/300/300",
        ]
        // Unique ID per tap so the SwiftUI image cache doesn't show a
        // stale result when re-running.
        let id = "smoke-\(Int(Date().timeIntervalSince1970))"
        do {
            if let pathString = try await smokeTest.composeMosaic(
                playlistId: id,
                urls: urls
            ) {
                // Kotlin returns a "file://<absolute path>" string; parse it.
                mosaicURL = URL(string: pathString)
                if mosaicURL == nil {
                    mosaicError = "Couldn't parse returned path: \(pathString)"
                }
            } else {
                mosaicError = "Mosaic returned null — likely a download or encode failure."
            }
        } catch {
            mosaicError = "Error: \(error.localizedDescription)"
        }
        mosaicLoading = false
    }

    // MARK: - Helpers

    private func row(label: String, value: Double) -> some View {
        HStack {
            Text(label)
                .font(.callout)
            Spacer()
            Text(String(format: "%.2f", value))
                .font(.callout.monospacedDigit())
                .foregroundStyle(value >= threshold ? .green : .red)
        }
    }
}

#Preview {
    DevSmokeTestView()
}
