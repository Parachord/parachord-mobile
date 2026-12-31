import SwiftUI
import UniformTypeIdentifiers
import StoreKit
import Shared
import OSLog
import UIKit

// MARK: - Settings (full, tabbed) — Plug-ins / General / About
//
// Mirrors Android's SettingsScreen: a Plug-ins tab with a reorderable Content
// Resolvers strip (priority drives the resolver pipeline), Meta Services +
// Concerts grids, and a Plugin Updates / marketplace row; a General tab
// (theme, scrobbling); and an About tab. Tapping any service tile opens a
// config sheet for OAuth / BYO API keys / model selection — all persisted to
// the shared SettingsStore (Keychain for secrets).

// ── Service catalog (id, display name, brand color, kind) ──────────────
struct PCService: Identifiable {
    let id: String
    let name: String
    let color: UInt32
    enum Kind { case resolver, meta, concert }
    let kind: Kind
}

/// A plugin actually loaded by the shared PluginManager (mirrors Android's
/// dynamic `buildPluginList`). The Settings grids render from THESE — not the
/// static PCServices catalog — so marketplace-downloaded plugins (Achordion) and
/// bundled-but-uncataloged ones (Wikipedia) appear, and the "N plugins loaded"
/// count always matches what's shown.
struct PCLoadedPlugin: Identifiable {
    let id: String
    let name: String
    let colorHex: String
    let version: String
    let caps: [String]
    let kind: PCService.Kind
}

/// Parse a `.axe` hex color ("#1DB954") into the UInt32 PCService uses; falls
/// back to brand purple. The parsing is the shared `ServiceColors.parseHex`.
func pcParseHex(_ hex: String) -> UInt32 {
    UInt32(truncating: ServiceColors.shared.parseHex(hex: hex) ?? KotlinInt(int: ServiceColors.shared.DEFAULT))
}

/// Presentation for the known services. Colours are the plugin manifests'
/// (shared `ServiceColors`), never copied here.
enum PCServices {
    static let resolvers: [PCService] = [
        .init(id: "spotify", name: "Spotify", color: ResolverColor.hex("spotify"), kind: .resolver),
        .init(id: "applemusic", name: "Apple Music", color: ResolverColor.hex("applemusic"), kind: .resolver),
        .init(id: "bandcamp", name: "Bandcamp", color: ResolverColor.hex("bandcamp"), kind: .resolver),
        .init(id: "soundcloud", name: "SoundCloud", color: ResolverColor.hex("soundcloud"), kind: .resolver),
        .init(id: "localfiles", name: "Local Files", color: ResolverColor.hex("localfiles"), kind: .resolver),
        // Its own server (#670): set up in its sheet's field editor; drawn with its logo (the yellow submarine).
        .init(id: "subsonic", name: "Subsonic", color: ResolverColor.hex("subsonic"), kind: .resolver),
    ]
    static let meta: [PCService] = [
        .init(id: "lastfm", name: "Last.fm", color: ResolverColor.hex("lastfm"), kind: .meta),
        .init(id: "listenbrainz", name: "ListenBrainz", color: ResolverColor.hex("listenbrainz"), kind: .meta),
        .init(id: "librefm", name: "Libre.fm", color: ResolverColor.hex("librefm"), kind: .meta),
        .init(id: "discogs", name: "Discogs", color: ResolverColor.hex("discogs"), kind: .meta),
        .init(id: "chatgpt", name: "ChatGPT", color: ResolverColor.hex("chatgpt"), kind: .meta),
        .init(id: "claude", name: "Claude", color: ResolverColor.hex("claude"), kind: .meta),
        .init(id: "gemini", name: "Gemini", color: ResolverColor.hex("gemini"), kind: .meta),
    ]
    static let concerts: [PCService] = [
        .init(id: "ticketmaster", name: "Ticketmaster", color: ResolverColor.hex("ticketmaster"), kind: .concert),
        .init(id: "seatgeek", name: "SeatGeek", color: ResolverColor.hex("seatgeek"), kind: .concert),
        .init(id: "bandsintown", name: "Bandsintown", color: ResolverColor.hex("bandsintown"), kind: .concert),
        .init(id: "songkick", name: "Songkick", color: ResolverColor.hex("songkick"), kind: .concert),
    ]
    static let all = resolvers + meta + concerts
    static func find(_ id: String) -> PCService? { all.first { $0.id == id } }

    /// "Where do I get my key?" dev-portal URLs (mirrors desktop + Android).
    static func helpUrl(_ id: String) -> String? {
        switch id {
        case "soundcloud":   return "https://soundcloud.com/you/apps"
        case "listenbrainz": return "https://listenbrainz.org/settings/"
        case "discogs":      return "https://www.discogs.com/settings/developers"
        case "chatgpt":      return "https://platform.openai.com/api-keys"
        case "claude":       return "https://console.anthropic.com/settings/keys"
        case "gemini":       return "https://aistudio.google.com/apikey"
        case "ticketmaster": return "https://developer-acct.ticketmaster.com/"
        case "seatgeek":     return "https://seatgeek.com/account/develop"
        case "bandsintown":  return "https://artists.bandsintown.com/support/api-installation"
        case "songkick":     return "https://www.songkick.com/developer"
        default:             return nil
        }
    }
    static func helpLabel(_ id: String) -> String {
        guard let url = helpUrl(id), let host = URL(string: url)?.host else { return "Get a key →" }
        return host.replacingOccurrences(of: "www.", with: "") + " →"
    }
}

// MARK: - ViewModel

@MainActor @Observable
final class SettingsViewModel {
    private let container = IosContainer.companion.shared
    private var store: SettingsStore { container.settingsStore }
    private let watcher = FlowWatcher(scope: IosContainer.companion.shared.appScope)
    private var subs: [Cancellable] = []
    private var oauthManager: IosOAuthManager?

    var themeMode = "system"
    var scrobblingEnabled = false
    var persistQueue = true   // "Remember queue" (#220) — default on, Android parity
    /// Settings → General → Stream Cache (#974): the switch, the size limit and the usage line.
    var streamCacheEnabled = false
    var streamCacheMaxBytes: Int64 = PlaybackCacheLimitPreset.companion.DEFAULT.bytes
    var streamCacheUsage = ""
    /// Settings → General → Offline Playback: precedence + Wi-Fi-only toggles + storage usage.
    var preferDownloadedOverPriority = true
    var offlineWifiOnly = true
    var offlineStorageSummary = ""
    var hasOfflineDownloads = false
    /// Settings → CarPlay: what a Home or Recommendations tile does (`play` / `open`, shared `CarHomeTileTap`).
    var carHomeTileTap = "play"
    /// Settings → CarPlay: use Shuffleupagus to interpret natural-language voice requests.
    var carVoiceAiIntent = true
    /// Its choices and words, from the shared `CarSettingsCopy`.
    let carHomeTileChoices: [IosCarHomeTileChoice] = IosContainer.companion.shared.carHomeTileChoices()
    var spotifyConnected = false
    var spotifyClientId = ""        // BYO Developer Client ID (Parachord ships none)
    var spotifyError: String?
    /// Last.fm session-key connection (scrobbling). Driven by the session-key
    /// flow, NOT the read-only username — only the session key authenticates
    /// writes (#193).
    var lastFmConnected = false
    var lastFmError: String?
    var lastFmBusy = false
    /// Last.fm's and ListenBrainz's status lines (#718, shared `ScrobblerStatus`); nil while each works.
    var scrobblerStatus = IosScrobblerStatus(lastFmLine: nil, lastFmOffersSignIn: false, listenBrainzLine: nil)
    /// Loved tracks (#861, shared `LovesService`): each love provider's rows.
    var loveRows: [String: IosLoveRows] = [:]
    /// The question an import asks before it also loves on other services.
    var loveImportQuestion: (service: String, start: IosLoveImportStart)?
    /// SoundCloud sign-in token present. Finding SoundCloud tracks needs it:
    /// `soundcloud.axe` returns nothing without `config.token`.
    var soundCloudConnected = false
    var soundCloudError: String?
    var soundCloudBusy = false
    /// Enabled-AND-usable resolvers, in priority order (mirrors desktop's
    /// `resolver_order`, which only holds resolvers that are actually usable).
    var resolverOrder: [String] = []
    /// User intent (`active_resolvers`): resolvers the user wants on. An
    /// auth-gated resolver only reaches the priority list once it's also
    /// connected (isUsable) — so a not-connected Spotify is never "enabled".
    var activeResolvers: Set<String> = Set(PCServices.resolvers.map { $0.id })
    private var resolversReady = false

    /// Resolvers needing an explicit connection before they can resolve.
    /// Bandcamp / Local Files need none. Apple Music needs its Music User Token,
    /// as on desktop (its plugin declares `requiresAuth`; `app.js` treats an
    /// active-but-unauthorized Apple Music as "Setup required") and Android
    /// (`appleMusicConfigured && appleMusicAuthorized`). It's also what iOS
    /// resolution itself gates on (#327), so listing it unconnected promised a
    /// source that never resolves.
    func requiresConnection(_ id: String) -> Bool {
        id == "spotify" || id == "soundcloud" || id == "applemusic" || needsSetup(id)
    }
    /// Usable = no connection required, or connected. A plug-in set up in its
    /// field editor whose state isn't known yet counts as usable, so opening
    /// Settings before its answer never turns it off.
    func isUsable(_ id: String) -> Bool {
        !requiresConnection(id) || isConnected(id) || (needsSetup(id) && pluginConfigured[id] == nil)
    }

    // ── Plug-ins set up in their sheet's field editor (#670: Subsonic) ──
    /// The plug-ins' own `isConfigured` answers; absent while unknown.
    var pluginConfigured: [String: Bool] = [:]
    /// The saved field values, per plug-in (passwords from the Keychain).
    var pluginFieldValues: [String: [String: String]] = [:]
    /// A plug-in's own switches (`settings.switches`, #992), per plug-in id.
    var pluginSwitchRows: [String: [PluginSwitchRowState]] = [:]
    /// Test connection: running, then its line (ok or the error).
    var connectionTests: [String: IosConnectionTest] = [:]
    var connectionTesting: Set<String> = []
    /// The plug-in's sheet is the generic field editor (shared `PluginUserConfig`).
    func usesFieldEditor(_ id: String) -> Bool { container.pluginUsesFieldEditor(id: id) }
    /// Its sheet's own on switch (#398, a chat/generate plug-in with fields).
    func usesAiSwitch(_ id: String) -> Bool { container.pluginUsesAiSwitch(id: id) }
    /// It needs its fields before it can resolve or play (`requiresAuth`).
    func needsSetup(_ id: String) -> Bool { container.pluginRequiresSetup(id: id) }
    func fields(_ id: String) -> [IosPluginField] { container.pluginConfigFields(id: id) }
    func refreshPluginConfigured(_ id: String) async {
        if let answer = try? await container.pluginConfigured(id: id) { pluginConfigured[id] = answer.boolValue }
    }
    func loadPluginSwitches(_ id: String) {
        Task { @MainActor in
            pluginSwitchRows[id] = (try? await container.pluginSwitchRows(id: id)) ?? []
        }
    }
    /// Turns one of a plug-in's own switches on or off; saved as a JSON boolean in its config.
    func setPluginOwnSwitch(_ id: String, _ key: String, _ on: Bool) {
        Task { @MainActor in
            if let rows = try? await container.setPluginOwnSwitch(id: id, key: key, on: on) {
                pluginSwitchRows[id] = rows
            }
        }
    }
    func loadPluginFields(_ id: String) {
        Task { @MainActor in
            pluginFieldValues[id] = (try? await container.pluginConfigValues(id: id)) ?? [:]
            await refreshPluginConfigured(id)
        }
    }
    /// Saves the fields; the container puts the plug-in in or out of
    /// `active_resolvers` by its configured answer, and the list follows.
    func savePluginFields(_ id: String, _ values: [String: String]) {
        Task { @MainActor in await savePluginFieldsAwait(id, values) }
    }
    /// The same, awaited: a caller that must act on the saved state (a model
    /// list read with the new endpoint) waits for it instead of racing it.
    func savePluginFieldsAwait(_ id: String, _ values: [String: String]) async {
        let configured = try? await container.savePluginConfig(id: id, values: values)
        pluginFieldValues[id] = (try? await container.pluginConfigValues(id: id)) ?? values
        connectionTests[id] = nil
        if let configured {
            pluginConfigured[id] = configured.boolValue
            if configured.boolValue { activeResolvers.insert(id) } else { activeResolvers.remove(id) }
        }
        recomputeResolvers()
    }
    /// A `dynamic-select` model list, read from the plug-in (#398); its own
    /// `fallbackOptions` stand in when the plug-in answers nothing.
    func pluginModelOptions(_ id: String, values: [String: String]) async -> [IosPluginOption] {
        (try? await container.pluginModelOptions(id: id, values: values)) ?? []
    }
    /// The saved field values as one stable string, for a view that must re-read
    /// after a save (`AiServiceSwitchRow`).
    func pluginFieldFingerprint(_ id: String) -> String {
        (pluginFieldValues[id] ?? [:]).sorted { $0.key < $1.key }
            .map { "\($0.key)=\($0.value)" }.joined(separator: "|")
    }
    /// Whether saving these values should refetch the model list (shared rule, #398).
    func pluginSavesRefetchModels(_ id: String, before: [String: String], saved: [String: String]) -> Bool {
        container.pluginSavesRefetchModels(id: id, before: before, saved: saved)
    }
    /// A chat/generate meta-service's own on switch (its `config.enabled`, #398).
    func loadPluginAiSwitch(_ id: String) async -> PluginSwitchState? {
        try? await container.pluginAiSwitch(id: id)
    }
    func setPluginAiEnabled(_ id: String, _ on: Bool) async {
        try? await container.setPluginAiEnabled(id: id, enabled: on)
    }
    func testConnection(_ id: String) {
        guard !connectionTesting.contains(id) else { return }
        connectionTesting.insert(id)
        connectionTests[id] = nil
        Task { @MainActor in
            connectionTests[id] = try? await container.testPluginConnection(id: id)
            connectionTesting.remove(id)
        }
    }
    /// In the priority list = user-enabled AND usable AND mobile-allowed.
    func isEnabledUsable(_ id: String) -> Bool {
        activeResolvers.contains(id) && !mobileBlocked.contains(id) && isUsable(id)
    }
    /// Below the list: user-disabled, or auth-gated and not yet connected.
    var disabledResolvers: [String] {
        resolverCatalog.map { $0.id }.filter { !mobileBlocked.contains($0) && !isEnabledUsable($0) }
    }

    /// The resolver catalog — DYNAMIC from the loaded resolve-capable plugins so a
    /// resolver downloaded/updated from the marketplace appears in the list and can
    /// be prioritised/enabled (Android parity). Falls back to the static catalog
    /// before the plugin layer has loaded.
    var resolverCatalog: [PCService] {
        let dynamic = displayServices(.resolver)
        return dynamic.isEmpty ? PCServices.resolvers : dynamic
    }
    func resolverService(_ id: String) -> PCService? { resolverCatalog.first { $0.id == id } }

    /// service id → its stored key/token/username (empty = not configured).
    var values: [String: String] = [:]
    /// A key that was refused when saved (ListenBrainz's token validation),
    /// shown under its Save button as Android's Settings does.
    var keyErrors: [String: String] = [:]
    var aiModels: [String: String] = ["chatgpt": "", "claude": "", "gemini": ""]
    var selectedAiProvider = "chatgpt"
    /// Global "let the DJ see my listening data" gate (shared `send_listening_history`).
    var sendListeningHistory = false

    var libreFmConnected = false
    var libreFmUser = ""
    var libreFmPass = ""

    /// Apple Music **Music User Token** present. Not cosmetic: catalog
    /// RESOLUTION is gated on this token (`IosResolverRuntime
    /// .resolveAppleMusicNative` returns null without it, #327), so with no MUT
    /// Apple Music silently resolves nothing at all. Previously this screen
    /// hardcoded Apple Music as connected and told users "No key needed",
    /// leaving no way to acquire the token and no hint why AM produced no
    /// results — the only acquisition path was the unrelated Sync tab.
    /// Per-resolver dB offsets (desktop parity). Loaded in loadAll, written
    /// straight through on change so the cached gain stays truthful.
    var volumeOffsets: [String: Int] = [:]

    var appleMusicConnected = false
    var appleMusicBusy = false
    var appleMusicError: String?
    var libreFmError: String?
    var libreFmBusy = false

    var pluginCount = 0
    /// The live set of loaded plugins, mapped from PluginManager (Android parity).
    /// Drives the Meta/Concerts grids + the count.
    var loadedPlugins: [PCLoadedPlugin] = []
    /// Plugin ids the user has explicitly disabled (shared `disabled_plugins`).
    /// Gates resolution (IosResolverCoordinator) + metadata (getDisabledProviders).
    var disabledPlugins: Set<String> = []
    func setPluginEnabled(_ id: String, _ enabled: Bool) {
        Task { try? await store.setPluginEnabled(pluginId: id, enabled: enabled) }
    }

    // ── Plug-in switches and status (#707, desktop parachord#1505) ──────
    /// The switch lists: an id is listed while its switch is off.
    var switchLists = IosPluginSwitchLists(playbackOff: [], metadataOff: [], recommendationsOff: [], libraryOff: [], offlineOff: [])
    /// Bumped when a plugin's status reply changes, so the account rows redraw.
    var statusTick = 0
    /// The plugin whose Sign in / Sign out is running.
    var sessionBusy: String?
    /// The last Sign in / Sign out result, shown under the account row.
    var sessionMessage: String?
    /// The whole ranking, disabled plug-ins included (`resolver_order_memory`).
    private var orderMemory: [String] = []

    /// On but not playing (a plan limit, or "Play from" off): unnumbered.
    func isNotPlaying(_ id: String) -> Bool { ResolverPrefs.shared.notPlaying.contains(id) }
    /// The priority list's numbered part: the plug-ins that play.
    var playingOrder: [String] { tileOrder.numbered }
    private var tileOrder: PluginTileOrder {
        container.pluginTileOrder(onInOrder: resolverOrder, notPlaying: Array(ResolverPrefs.shared.notPlaying), signedOut: signedOutOrder)
    }
    /// On but not playing, in their saved slots.
    var notPlayingOrder: [String] { tileOrder.unnumbered }

    /// The sheet's switches for [svc]; [active] is its "Enable X".
    func pluginSheet(_ svc: PCService, active: Bool) -> IosPluginSheet {
        _ = statusTick
        return container.pluginSheet(id: svc.id, name: svc.name, isResolver: svc.kind == .resolver, active: active,
                                     lists: switchLists, hostSignedIn: hostSignedIn, hostSignedOut: hostSignedOut)
    }
    /// The host's own sign-ins once checked (#782, shared `signedInMap`): none
    /// until `loadAll` has read them, so nothing reads signed out at launch.
    var hostChecked = false
    private var hostSignIns: [(String, Bool)] {
        guard hostChecked else { return [] }
        return [("spotify", spotifyConnected), ("soundcloud", soundCloudConnected), ("applemusic", appleMusicConnected)]
    }
    var hostSignedIn: [String] { hostSignIns.filter { $0.1 }.map { $0.0 } }
    var hostSignedOut: [String] { hostSignIns.filter { !$0.1 }.map { $0.0 } }
    /// On but signed out (#782): the row reads as off, says "Sign in", unnumbered.
    var signedOutOrder: [String] {
        _ = statusTick
        return container.signedOutPlugins(activeIds: resolverOrder, hostSignedIn: hostSignedIn, hostSignedOut: hostSignedOut)
    }
    func isSignedOut(_ id: String) -> Bool { signedOutOrder.contains(id) }
    func tileStatus(_ id: String) -> String? {
        _ = statusTick
        return container.pluginTileStatus(id: id, playbackOff: switchLists.playbackOff)
    }
    func statusLine(_ id: String) -> String { _ = statusTick; return container.pluginStatusLine(id: id) }
    func pluginSignedIn(_ id: String) -> Bool { _ = statusTick; return container.pluginSignedIn(id: id) }

    /// `playback`, `metadata`, `recommendations` or `library` (#872).
    func setPluginSwitch(_ kind: String, _ id: String, _ on: Bool) {
        Task { @MainActor in
            try? await container.setPluginSwitch(kind: kind, id: id, on: on)
            await reloadSwitchLists()
        }
    }
    func reloadSwitchLists() async {
        if let lists = try? await container.pluginSwitchLists() { switchLists = lists }
    }
    func refreshPluginStatus(_ id: String?) { container.refreshPluginStatus(id: id) }
    func pluginSession(_ svc: PCService, signIn: Bool) {
        guard sessionBusy == nil else { return }
        sessionBusy = svc.id
        sessionMessage = nil
        Task { @MainActor in
            let message = try? await container.pluginSession(id: svc.id, name: svc.name, signIn: signIn)
            sessionMessage = message
            sessionBusy = nil
        }
    }
    /// Plugin ids declaring `capabilities.mobile == false` — hidden everywhere
    /// (youtube, ollama). Seeded with the known defaults so filtering holds even
    /// if the .axe layer hasn't loaded yet; augmented from plugin metadata.
    var mobileBlocked: Set<String> = ["youtube", "ollama"]

    /// Re-read the loaded plugins (mobile-filtered — same set everywhere) and map
    /// them to display models. `pluginCount` == `loadedPlugins.count` so the count
    /// and the grids never disagree.
    func refreshLoadedPlugins() async {
        let loaded = (try? await container.loadPlugins()) ?? []
        loadedPlugins = loaded.map { p in
            let kind: PCService.Kind =
                (p.capabilities["resolve"]?.boolValue == true) ? .resolver
                : (p.capabilities["concerts"]?.boolValue == true) ? .concert : .meta
            let caps = p.capabilities.compactMap { $0.value.boolValue ? $0.key.capitalized : nil }.sorted()
            return PCLoadedPlugin(id: p.id, name: p.name, colorHex: p.color, version: p.version, caps: caps, kind: kind)
        }
        pluginCount = loadedPlugins.count
        // A marketplace-downloaded/updated resolver just changed the catalog —
        // fold it into the priority list (canonical-insert if newly usable).
        if resolversReady { recomputeResolvers() }
    }

    /// The services to render for a category — built from the LIVE loaded plugins,
    /// using the PCServices catalog for rich presentation when available and
    /// synthesizing a tile (axe name/color) for uncataloged ones.
    func displayServices(_ kind: PCService.Kind) -> [PCService] {
        loadedPlugins.filter { $0.kind == kind }.map { p in
            PCServices.find(p.id)
                ?? PCService(id: p.id, name: p.name, color: pcParseHex(p.colorHex), kind: kind)
        }
    }
    enum SyncState: Equatable { case idle, syncing, done(String), failed }
    var syncState: SyncState = .idle

    static let aiProviders = ["chatgpt", "claude", "gemini"]

    func start() {
        guard subs.isEmpty else { return }
        subs.append(watcher.watch(flow: store.themeMode) { [weak self] v in if let s = v as? String { self?.themeMode = s } })
        subs.append(watcher.watch(flow: store.scrobblingEnabled) { [weak self] v in if let b = v as? Bool { self?.scrobblingEnabled = b } })
        subs.append(watcher.watch(flow: store.persistQueue) { [weak self] v in if let b = v as? Bool { self?.persistQueue = b } })
        subs.append(watcher.watch(flow: store.streamCacheEnabled) { [weak self] v in if let b = v as? Bool { self?.streamCacheEnabled = b } })
        subs.append(watcher.watch(flow: store.streamCacheMaxBytes) { [weak self] v in
            if let n = v as? NSNumber { self?.streamCacheMaxBytes = n.int64Value }
        })
        streamCacheUsage = container.streamCache.usageText()
        subs.append(container.streamCache.watch { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                self.streamCacheUsage = self.container.streamCache.usageText()
            }
        })
        subs.append(watcher.watch(flow: store.preferDownloadedOverPriorityFlow) { [weak self] v in
            if let b = v as? Bool { self?.preferDownloadedOverPriority = b }
            else if let kb = v as? KotlinBoolean { self?.preferDownloadedOverPriority = kb.boolValue }
        })
        subs.append(watcher.watch(flow: store.offlineWifiOnlyFlow) { [weak self] v in
            if let b = v as? Bool { self?.offlineWifiOnly = b }
            else if let kb = v as? KotlinBoolean { self?.offlineWifiOnly = kb.boolValue }
        })
        offlineStorageSummary = container.offlineManager.storageSummaryText()
        hasOfflineDownloads = container.offlineManager.hasOfflineDownloads()
        subs.append(container.offlineManager.watch { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                self.offlineStorageSummary = self.container.offlineManager.storageSummaryText()
                self.hasOfflineDownloads = self.container.offlineManager.hasOfflineDownloads()
            }
        })
        Task { [weak self] in
            if let key = try? await self?.container.carHomeTileTap() { self?.carHomeTileTap = key }
            if let enabled = try? await self?.container.carVoiceAiIntent() { self?.carVoiceAiIntent = enabled.boolValue }
        }
        subs.append(watcher.watch(flow: store.getDisabledPluginsFlow()) { [weak self] v in self?.disabledPlugins = (v as? Set<String>) ?? [] })
        subs.append(watcher.watch(flow: container.pluginStatusStore.statuses) { [weak self] _ in self?.statusTick += 1 })
        refreshPluginStatus(nil)
        subs.append(watcher.watch(flow: container.getSpotifyConnectedFlow()) { [weak self] v in
            self?.spotifyConnected = (v as? Bool) ?? ((v as? KotlinBoolean)?.boolValue ?? false)
            self?.recomputeResolvers()   // connect/disconnect moves Spotify in/out of the list
        })
        subs.append(watcher.watch(flow: container.getLibreFmConnectedFlow()) { [weak self] v in
            self?.libreFmConnected = (v as? Bool) ?? ((v as? KotlinBoolean)?.boolValue ?? false) })
        subs.append(watcher.watch(flow: container.getLastFmConnectedFlow()) { [weak self] v in
            self?.lastFmConnected = (v as? Bool) ?? ((v as? KotlinBoolean)?.boolValue ?? false) })
        subs.append(container.watchLoveRows { [weak self] rows in
            self?.loveRows = Dictionary(uniqueKeysWithValues: rows.map { ($0.service, $0) })
        })
        subs.append(container.watchScrobblerStatus { [weak self] status in self?.scrobblerStatus = status })
        subs.append(watcher.watch(flow: container.getSoundCloudConnectedFlow()) { [weak self] v in
            self?.soundCloudConnected = (v as? Bool) ?? ((v as? KotlinBoolean)?.boolValue ?? false)
            self?.recomputeResolvers()   // sign-in / sign-out (or a dead refresh token) moves it in/out
        })
        loadAll()
    }
    func stop() { subs.forEach { $0.cancel() }; subs.removeAll() }

    private func loadAll() {
        Task { @MainActor in
            selectedAiProvider = (try? await store.getSelectedChatProvider()) ?? "chatgpt"
            sendListeningHistory = (try? await store.getSendListeningHistory())?.boolValue ?? false
            values["lastfm"] = (try? await store.getLastFmUsername()) ?? ""
            values["listenbrainz"] = (try? await store.getListenBrainzToken()) ?? ""
            values["discogs"] = (try? await store.getDiscogsToken()) ?? ""
            values["soundcloud"] = (try? await store.getSoundCloudClientId()) ?? ""
            values["ticketmaster"] = (try? await store.getTicketmasterApiKey()) ?? ""
            values["seatgeek"] = (try? await store.getSeatGeekClientId()) ?? ""
            for p in Self.aiProviders {
                values[p] = (try? await store.getAiProviderApiKey(providerId: p)) ?? ""
                aiModels[p] = (try? await store.getAiProviderModel(providerId: p)) ?? ""
            }
            values["bandsintown"] = (try? await store.getAiProviderApiKey(providerId: "bandsintown")) ?? ""
            values["songkick"] = (try? await store.getAiProviderApiKey(providerId: "songkick")) ?? ""

            // Mobile capability filter — mirror PluginManager.plugins (which keeps
            // capabilities["mobile"] != false). loadPlugins() is already
            // mobile-filtered; allLoadedPlugins surfaces the hidden ids.
            let all = (try? await container.loadAllPlugins()) ?? []
            var blocked = Set(all.filter { $0.capabilities["mobile"]?.boolValue == false }.map { $0.id })
            blocked.formUnion(["youtube", "ollama"])
            mobileBlocked = blocked
            await refreshLoadedPlugins()
            for p in loadedPlugins where needsSetup(p.id) { await refreshPluginConfigured(p.id) }

            appleMusicConnected = (try? await container.hasAppleMusicUserToken())?.boolValue ?? false

            var vo: [String: Int] = [:]
            for id in ["spotify", "applemusic", "localfiles", "soundcloud", "bandcamp", "youtube"] {
                if let db = try? await container.resolverVolumeOffsetDb(resolverId: id) {
                    vo[id] = Int(truncating: db)
                }
            }
            volumeOffsets = vo
            await IosVolumeOffsets.shared.refresh()

            spotifyClientId = (try? await store.getSpotifyClientId()) ?? ""
            // Read Spotify connection up-front so the load-time recompute gates
            // it correctly (the connected-flow watcher only fires later).
            spotifyConnected = (try? await store.getSpotifyAccessToken()) != nil
            soundCloudConnected = !(((try? await store.getSoundCloudToken()) ?? nil) ?? "").isEmpty
            hostChecked = true

            // Resolver intent (active_resolvers): empty stored = all catalogued.
            // Whether each actually reaches the priority list is gated by
            // isUsable (connected / no-auth) inside recomputeResolvers.
            let catalogIds = resolverCatalog.map { $0.id }
            let storedActive = (try? await store.getActiveResolvers()) ?? []
            // Fresh install: only no-auth resolvers are enabled by default (matches
            // desktop's ['bandcamp','localfiles']); auth-gated ones (Spotify /
            // SoundCloud / Apple Music) join the enabled set when connected — so one
            // already connected before this first seed (Apple Music via the Sync
            // tab) starts enabled. A NEW marketplace
            // resolver on an EXISTING install lands in the disabled section with an
            // Enable button (we can't distinguish "new" from "user-disabled" here,
            // so we don't auto-enable it — avoids un-disabling a user's choice).
            let defaultActive = Set(catalogIds.filter { isUsable($0) })
            activeResolvers = storedActive.isEmpty ? defaultActive : Set(storedActive).intersection(catalogIds)
            resolverOrder = ((try? await store.getResolverOrder())?.filter { resolverService($0) != nil }) ?? []
            orderMemory = (try? await store.getResolverOrderMemory()) ?? []
            await reloadSwitchLists()
            resolversReady = true
            recomputeResolvers()
        }
    }

    func setVolumeOffset(_ resolverId: String, _ db: Int) {
        volumeOffsets[resolverId] = db
        Task { @MainActor in
            try? await container.setResolverVolumeOffsetDb(resolverId: resolverId, db: Int32(db))
            // Refresh the synchronous cache the players read, or the change
            // only takes effect after the next app launch.
            await IosVolumeOffsets.shared.refresh()
            NotificationCenter.default.post(name: IosVolumeOffsets.changed, object: nil,
                                            userInfo: ["resolver": resolverId])
        }
    }

    /// Acquire the Apple Music Music User Token, decoupled from sync.
    ///
    /// The same StoreKit call the Sync tab makes — but wanting Apple Music
    /// PLAYBACK shouldn't require turning on Apple Music LIBRARY SYNC, which
    /// was the only way to get here before.
    func connectAppleMusic() {
        Task { @MainActor in
            appleMusicBusy = true
            appleMusicError = nil
            defer { appleMusicBusy = false }
            let dev = (try? await container.appleMusicDeveloperToken()) ?? ""
            guard !dev.isEmpty else {
                appleMusicError = "This build has no Apple Music developer key."
                return
            }
            guard let mut = await acquireAppleMusicMUT(developerToken: dev), !mut.isEmpty else {
                appleMusicError = "Apple Music authorization was declined."
                return
            }
            try? await container.setAppleMusicUserToken(token: mut)
            appleMusicConnected = true              // before recompute, so the prune keeps it
            activeResolvers.insert("applemusic")    // connecting enables it (desktop parity)
            setPluginEnabled("applemusic", true)
            recomputeResolvers()
            // Tracks resolved while the gate was closed cached no Apple Music
            // source. Merge it in additively so existing results survive —
            // without this the fix appears not to work until each track is
            // re-resolved by some other means.
            IosTrackResolverCache.shared.resolverEnabled("applemusic")
        }
    }

    /// Disconnect Apple Music (desktop `disconnectAppleMusic`): it leaves the
    /// priority list, its cached sources go, and the token is forgotten. iOS
    /// can't revoke the MusicKit permission itself; the footer says where to.
    func disconnectAppleMusic() {
        appleMusicError = nil
        appleMusicConnected = false          // before recompute, so the prune drops it
        activeResolvers.remove("applemusic")
        recomputeResolvers()
        IosTrackResolverCache.shared.resolverRemoved("applemusic")
        Task { try? await container.disconnectAppleMusic() }
    }

    // ── Connect status ────────────────────────────────────────────────
    func isConnected(_ id: String) -> Bool {
        switch id {
        // A stale token alone (e.g. iCloud-Keychain-synced) isn't a usable
        // connection without the BYO Client ID — both are required.
        case "spotify": return spotifyConnected && !spotifyClientId.isEmpty
        // Signed in. The token refreshes with the saved app credentials, else
        // Parachord's built-in app (clearing saved credentials signs out).
        case "soundcloud": return soundCloudConnected
        case "librefm": return libreFmConnected
        // Scrobbling needs the session key (OAuth), not the read-only username.
        case "lastfm": return lastFmConnected
        case "localfiles", "bandcamp": return true   // genuinely need no credentials
        // A plug-in set up in its field editor (Subsonic): its own isConfigured.
        case let id where needsSetup(id): return pluginConfigured[id] == true
        // NOT unconditionally true: resolution needs the Music User Token.
        case "applemusic": return appleMusicConnected
        // No-key meta (Discogs) + any uncataloged loaded plugin (Wikipedia,
        // Achordion): they work without credentials, so "active" == enabled.
        case "discogs": return !disabledPlugins.contains(id)
        default:
            if PCServices.find(id) == nil { return !disabledPlugins.contains(id) }
            return !(values[id]?.isEmpty ?? true)
        }
    }

    // ── Resolver priority ─────────────────────────────────────────────
    func moveResolver(_ from: Int, _ to: Int) {
        guard from >= 0, to >= 0, from < resolverOrder.count, to < resolverOrder.count else { return }
        let item = resolverOrder.remove(at: from)
        resolverOrder.insert(item, at: to)
        persistResolvers()
    }

    func isResolverEnabled(_ id: String) -> Bool { activeResolvers.contains(id) }

    /// Toggle user intent; recompute rebuilds the usable priority list + persists.
    /// A not-connected auth-gated resolver won't reach the list — connecting it
    /// (which calls recompute) is what enables it.
    ///
    /// Gates ONLY the resolver, via `active_resolvers`: the coordinator skips
    /// natives not in the set, `ResolverScoring` filters cached badges/selection
    /// on it, and `axeResolverIds` gates `.axe` on it (active is seeded to all,
    /// so removing one leaves the rest on). We deliberately do NOT also write
    /// `disabled_plugins` — that key gates the METADATA cascade
    /// (`getDisabledProviders`), and disabling a resolver should not silence that
    /// source's album-art metadata. A resolver toggle ≠ a service kill. This
    /// keeps resolver-disable and metadata-disable independent, matching Android
    /// (#213).
    func setResolverEnabled(_ id: String, _ enabled: Bool) {
        if enabled { activeResolvers.insert(id) } else { activeResolvers.remove(id) }
        // "Enable X" is the one on switch (#707): a hidden old kill switch
        // (`disabled_plugins`) mustn't keep it off.
        if enabled && disabledPlugins.contains(id) { setPluginEnabled(id, true) }
        recomputeResolvers()
    }

    /// Rebuild resolverOrder = enabled-usable resolvers (preserving the current
    /// order; canonical-insert any newly-usable one). Persists once load is done.
    func recomputeResolvers() {
        // Auth-gated resolvers that aren't usable (no connection / no key) must
        // not linger in the enabled set — desktop drops them on disconnect. This
        // also clears a stale-token Spotify on launch when no Client ID is set.
        for id in resolverCatalog.map({ $0.id }) where requiresConnection(id) && !isUsable(id) {
            activeResolvers.remove(id)
        }
        var order = resolverOrder.filter { isEnabledUsable($0) && resolverService($0) != nil }
        // A re-enabled plug-in goes back where the user ranked it (desktop's
        // insertRemembered), else to its canonical place.
        for id in resolverCatalog.map({ $0.id }) where isEnabledUsable(id) && !order.contains(id) {
            order = ResolverOrderMemory.shared.insertRemembered(order: order, id: id, memory: orderMemory)
        }
        resolverOrder = order
        if resolversReady { persistResolvers() }
    }

    private func persistResolvers() {
        let active = Array(activeResolvers); let order = resolverOrder
        // The whole ranking, disabled plug-ins kept beside the ones they followed.
        orderMemory = ResolverOrderMemory.shared.rememberOrder(memory: orderMemory, order: order)
        let memory = orderMemory
        Task {
            try? await store.setResolverOrderMemory(memory: memory)
            try? await store.setActiveResolvers(resolvers: active)
            try? await store.setResolverOrder(order: order)
        }
    }

    // ── BYO key/token writes (routes to the right SettingsStore method) ─
    func setValue(_ id: String, _ value: String, secret: String? = nil) {
        let previous = values[id]
        keyErrors[id] = nil
        // A ListenBrainz token counts as set only once ListenBrainz accepts it.
        if !(id == "listenbrainz" && !value.isEmpty) { values[id] = value }
        if value.isEmpty && Self.aiProviders.contains(id) { dynamicModels[id] = nil }
        if requiresConnection(id) { recomputeResolvers() }   // soundcloud: clearing creds disables it
        Task {
            switch id {
            case "lastfm": try? await store.setLastFmUsername(username: value)
            case "listenbrainz":
                // Validate first and save only a token ListenBrainz accepts,
                // with the username the ListenBrainz plugin and sync need
                // (desktop/Android validateToken). An invalid token is
                // refused with Android's message, not saved.
                if value.isEmpty {
                    try? await store.setListenBrainzToken(token: value)
                    try? await store.clearListenBrainzUsername()
                } else if let username = try? await container.listenBrainzClient.validateToken(token: value),
                          !username.isEmpty {
                    try? await store.setListenBrainzToken(token: value)
                    try? await store.setListenBrainzUsername(username: username)
                    // Send what was queued for ListenBrainz meanwhile (#718).
                    container.scrobbleManager.retryQueued(scrobblerId: "listenbrainz")
                    values[id] = value
                } else {
                    values[id] = previous
                    keyErrors[id] = UiMessages.shared.LISTENBRAINZ_INVALID_TOKEN
                }
            case "discogs": try? await store.setDiscogsToken(token: value)
            case "ticketmaster": try? await store.setTicketmasterApiKey(key: value)
            case "seatgeek": try? await store.setSeatGeekClientId(id: value)
            case "soundcloud":
                // Clearing the credentials signs out too (Android parity).
                if value.isEmpty { try? await store.clearSoundCloudCredentials() }
                else { try? await store.setSoundCloudCredentials(clientId: value, clientSecret: secret ?? "") }
            case "chatgpt", "claude", "gemini", "bandsintown", "songkick":
                try? await store.setAiProviderApiKey(providerId: id, apiKey: value)
            default: break
            }
        }
    }
    func setAiModel(_ id: String, _ model: String) {
        aiModels[id] = model
        Task { try? await store.setAiProviderModel(providerId: id, model: model) }
    }
    func setSelectedAiProvider(_ p: String) {
        selectedAiProvider = p
        Task { try? await store.setSelectedChatProvider(providerId: p) }
    }

    func setSendListeningHistory(_ on: Bool) {
        sendListeningHistory = on
        Task { try? await store.setSendListeningHistory(enabled: on) }
    }

    // Dynamic model lists fetched live from each provider's API (the static
    // shared fallback options are used when there's no key / fetch fails).
    var dynamicModels: [String: [IosPluginOption]] = [:]
    var pluginDefault: [String: String] = [:]
    var loadingModels: Set<String> = []
    private var modelLoadTasks: [String: Task<Void, Never>] = [:]
    func hasDynamicModels(_ id: String) -> Bool {
        container.hasDynamicModel(pluginId: id)
    }
    func loadModels(_ id: String, apiKeyOverride: String? = nil) {
        guard Self.aiProviders.contains(id) else { return }
        modelLoadTasks[id]?.cancel()
        // No key gate: static `select` plugins (e.g. claude) expose their curated
        // options without one; dynamic-select plugins return fallbackOptions when the key's blank.
        let overrideKey = apiKeyOverride?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let key = overrideKey.isEmpty ? (values[id] ?? "") : overrideKey
        loadingModels.insert(id)
        modelLoadTasks[id] = Task { @MainActor in
            if let def = try? await container.chatModelDefault(providerId: id), !def.isEmpty { pluginDefault[id] = def }
            let models = (try? await container.chatModelOptions(providerId: id, apiKey: key)) ?? []
            guard !Task.isCancelled else { return }
            dynamicModels[id] = models.isEmpty ? nil : models
            loadingModels.remove(id)
        }
    }
    /// Live model list if fetched, else the shared fallback options.
    func modelOptions(_ id: String) -> [IosPluginOption] {
        container.aiModelOptions(providerId: id, fetched: dynamicModels[id] ?? [])
    }
    /// Picker selection: the user's stored choice, else the plugin's `default`
    /// (desktop: `metaServiceConfigs[id].model || modelSetting.default`).
    func selectedModel(_ id: String) -> String {
        container.effectiveAiModel(
            savedModel: aiModels[id] ?? "",
            pluginDefault: pluginDefault[id] ?? "",
            options: modelOptions(id)
        )
    }
    func setTheme(_ m: String) { themeMode = m; Task { try? await store.setThemeMode(mode: m) } }
    func setScrobbling(_ b: Bool) { scrobblingEnabled = b; Task { try? await store.setScrobblingEnabled(enabled: b) } }
    func setLovePush(_ service: String, _ on: Bool) {
        Task { try? await container.setLovePushEnabled(service: service, enabled: on) }
    }
    func sendLoves(_ service: String) { container.sendLoves(service: service) }
    /// Import: starts, asks the cross-service question, or posts why it can't start.
    func importLoves(_ service: String) {
        Task { @MainActor in
            guard let start = try? await container.importLoves(service: service) else { return }
            if start.questionMessage != nil { loveImportQuestion = (service, start) }
        }
    }
    func answerLoveImport(_ confirmed: Bool) {
        guard let q = loveImportQuestion else { return }
        loveImportQuestion = nil
        container.answerLoveImport(service: q.service, confirmed: confirmed)
    }
    func setPersistQueue(_ b: Bool) { persistQueue = b; Task { try? await store.setPersistQueue(enabled: b) } }
    func setStreamCacheEnabled(_ on: Bool) {
        streamCacheEnabled = on
        Task { try? await container.streamCache.setEnabled(on: on) }
    }
    func setStreamCacheMaxBytes(_ bytes: Int64) {
        streamCacheMaxBytes = bytes
        Task { try? await container.streamCache.setMaxBytes(bytes: bytes) }
    }
    func clearStreamCache() { Task { try? await container.streamCache.clear() } }
    func setPreferDownloadedOverPriority(_ prefer: Bool) {
        preferDownloadedOverPriority = prefer
        Task { try? await container.offlineManager.setPreferDownloadedOverPriority(prefer: prefer) }
    }
    func setOfflineWifiOnly(_ wifiOnly: Bool) {
        offlineWifiOnly = wifiOnly
        Task { try? await container.offlineManager.setWifiOnly(wifiOnly: wifiOnly) }
    }
    func clearAllOfflineDownloads() { Task { try? await container.offlineManager.clearAllDownloads() } }
    func setCarHomeTileTap(_ key: String) {
        carHomeTileTap = key
        Task { try? await container.setCarHomeTileTap(key: key) }
    }
    func setCarVoiceAiIntent(_ on: Bool) {
        carVoiceAiIntent = on
        Task { try? await container.setCarVoiceAiIntent(enabled: on) }
    }

    // ── Spotify OAuth (BYO Client ID) ─────────────────────────────────
    func setSpotifyClientId(_ id: String) {
        let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
        spotifyClientId = trimmed
        Task { try? await container.setSpotifyClientId(clientId: trimmed) }
        recomputeResolvers()   // a Client ID gain/loss flips Spotify's usability
    }
    func connectSpotify() {
        guard !spotifyClientId.isEmpty else {
            spotifyError = "Enter your Spotify Client ID first."; return
        }
        Task { @MainActor in
            do {
                let m = IosOAuthManager(); oauthManager = m
                let cfg = OAuthConfig.spotify(clientId: spotifyClientId)
                let r = try await m.authorize(cfg)
                try await container.connectSpotify(code: r.code, codeVerifier: r.codeVerifier)
                spotifyError = nil
                spotifyConnected = true              // before recompute, so the prune keeps it
                activeResolvers.insert("spotify")    // connecting enables it (desktop parity)
                setPluginEnabled("spotify", true)    // clear any prior disabled flag
                recomputeResolvers()
            } catch { spotifyError = error.localizedDescription }
            oauthManager = nil
        }
    }
    func disconnectSpotify() {
        activeResolvers.remove("spotify")   // auth-gated removal (desktop parity)
        Task { try? await container.disconnectSpotify() }
        recomputeResolvers()
    }

    // ── SoundCloud OAuth (the user's own app, else Parachord's built-in one) ──
    func connectSoundCloud() {
        soundCloudBusy = true; soundCloudError = nil
        Task { @MainActor in
            // Every sign-in uses desktop's redirect URI, so the loopback listener
            // runs first (shared SoundCloudLoopback); it bounces SoundCloud's
            // redirect to parachord://, which the auth session catches.
            let clientId = (try? await container.soundCloudClientId()) ?? ""
            let redirectURI = container.soundCloudRedirectUri
            let state = IosOAuthManager.makeState()
            if let message = try? await container.startSoundCloudLoopback(state: state) {
                soundCloudError = message
                soundCloudBusy = false
                return
            }
            defer { container.stopSoundCloudLoopback() }
            do {
                let m = IosOAuthManager(); oauthManager = m
                let r = try await m.authorize(OAuthConfig.soundCloud(clientId: clientId, redirectURI: redirectURI), state: state)
                try await container.connectSoundCloud(code: r.code, codeVerifier: r.codeVerifier, redirectUri: redirectURI)
                soundCloudConnected = true             // before recompute, so the prune keeps it
                activeResolvers.insert("soundcloud")   // connecting enables it (desktop parity)
                setPluginEnabled("soundcloud", true)
                recomputeResolvers()
                // Tracks resolved while signed out cached no SoundCloud source.
                IosTrackResolverCache.shared.resolverEnabled("soundcloud")
            } catch {
                if case OAuthError.cancelled = error { soundCloudError = nil }
                else { soundCloudError = error.localizedDescription }
            }
            oauthManager = nil
            soundCloudBusy = false
        }
    }
    func disconnectSoundCloud() {
        activeResolvers.remove("soundcloud")
        Task { try? await container.disconnectSoundCloud() }
        soundCloudConnected = false
        recomputeResolvers()
    }

    // ── Last.fm (web-auth token → auth.getSession session key) ────────
    func connectLastFm() {
        lastFmBusy = true; lastFmError = nil
        Task { @MainActor in
            do {
                let m = IosOAuthManager(); oauthManager = m
                let token = try await m.authorizeLastFm(apiKey: container.appConfig.lastFmApiKey)
                let ok = (try? await container.connectLastFm(token: token))?.boolValue ?? false
                lastFmError = ok ? nil : "Couldn't connect to Last.fm. Please try again."
            } catch {
                // A user cancel isn't an error worth surfacing.
                if case OAuthError.cancelled = error { lastFmError = nil }
                else { lastFmError = error.localizedDescription }
            }
            oauthManager = nil
            lastFmBusy = false
        }
    }
    func disconnectLastFm() { Task { try? await container.disconnectLastFm() } }

    // ── Libre.fm (username + password → session) ──────────────────────
    func connectLibreFm() {
        guard !libreFmUser.isEmpty, !libreFmPass.isEmpty else { return }
        libreFmBusy = true; libreFmError = nil
        Task { @MainActor in
            let ok = (try? await container.connectLibreFm(username: libreFmUser, password: libreFmPass))?.boolValue ?? false
            if ok { libreFmPass = ""; libreFmError = nil }
            else { libreFmError = "Couldn't sign in — check your username and password." }
            libreFmBusy = false
        }
    }
    func disconnectLibreFm() { Task { try? await container.disconnectLibreFm() } }

    // ── Plugin marketplace ────────────────────────────────────────────
    func syncPlugins() {
        guard syncState != .syncing else { return }
        syncState = .syncing
        Task { @MainActor in
            if let r = try? await container.syncPluginsNow() {
                let changed = Int(r.added.count) + Int(r.updated.count)
                syncState = .done(changed > 0 ? "\(changed) updated" : "Up to date")
                await refreshLoadedPlugins()   // same (mobile-filtered) source as initial load
            } else { syncState = .failed }
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            syncState = .idle
        }
    }
}

// MARK: - Settings screen

struct SettingsView: View {
    @State private var model = SettingsViewModel()
    /// Settings › Backup's model, owned here so a backup or restore in flight
    /// survives the person switching tabs.
    @State private var backupModel = BackupModel()
    @State private var tab = 0
    @State private var configService: PCService?
    /// A plugin whose settings sheet shows on open (`PCOpenPluginSettings`), once.
    var initialService: String? = nil
    /// A tab Settings opens on (`PCOpenSettingsTab`, a shared `SettingsTab` name), once.
    var initialTab: String? = nil
    /// Whether the initial tab and plugin sheet were applied (once, on the first appearance).
    @State private var openedInitial = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            PCTopBar(title: "Settings", leading: .back, onLeading: { dismiss() })
            PCTabs(tabs: ["Plug-ins", "Sync", "General", "About", "Backup"], selection: $tab)
            ScrollView {
                Group {
                    switch tab {
                    case 0: PlugInsTab(model: model, onConfig: { configService = $0 })
                    case 1: SyncSettingsView(model: model)
                    case 2: GeneralTab(model: model)
                    case 3: AboutTab()
                    default: BackupTab(model: backupModel)
                    }
                }
                // On an iPad the rows sit in a readable column (their own 20 gutters
                // included), not a name at the left and its switch 900 pt away.
                .pcReadableWidth(gutter: 20)
            }

        }
        .toolbar(.hidden, for: .navigationBar)
        .sheet(item: $configService) { svc in
            PluginConfigSheet(service: svc, model: model)
        }
        .onAppear {
            model.start()
            // RootView presents Settings with an item, so the values it was asked
            // for are here from the start: apply them on the first appearance.
            guard !openedInitial else { return }
            openedInitial = true
            switch initialTab {
            case SettingsTab.shared.PLUGINS: tab = 0
            case SettingsTab.shared.SYNC: tab = 1
            case SettingsTab.shared.GENERAL: tab = 2
            case SettingsTab.shared.ABOUT: tab = 3
            case SettingsTab.shared.BACKUP: tab = 4
            default: break
            }
            if let id = initialService { configService = PCServices.find(id) }
        }
        .onDisappear {
            model.stop()
            backupModel.stop()
        }
    }
}

// MARK: - Plug-ins tab

private struct PlugInsTab: View {
    @Environment(\.pcLayoutWidth) private var layoutWidth
    @Bindable var model: SettingsViewModel
    let onConfig: (PCService) -> Void
    @State private var draggingResolver: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            sectionLabel("Content Resolvers")
            Text("Drag priority sets which source plays first.")
                .font(.system(size: 12)).foregroundStyle(PC.fg3).padding(.horizontal, 20).padding(.bottom, 6)
            VStack(spacing: 0) {
                ForEach(Array(model.playingOrder.enumerated()), id: \.element) { i, id in
                    if let svc = model.resolverService(id) {
                        resolverRow(svc, index: i)
                            .opacity(draggingResolver == id ? 0.4 : 1)
                            .draggable(id) {
                                resolverRow(svc, index: i)
                                    .frame(width: 300)
                                    .background(PC.bgElevated)
                                    .onAppear { draggingResolver = id }
                            }
                            .dropDestination(for: String.self) { dropped, _ in
                                draggingResolver = nil
                                guard let dragged = dropped.first, dragged != id,
                                      let from = model.resolverOrder.firstIndex(of: dragged),
                                      let to = model.resolverOrder.firstIndex(of: id) else { return false }
                                withAnimation { model.moveResolver(from, to) }
                                return true
                            } isTargeted: { _ in }
                        if i < model.playingOrder.count - 1 { Divider().padding(.leading, 64) }
                    }
                }
                // On but not playing (#707): unnumbered, in their saved slots,
                // with the plan's label or "Search and links only".
                ForEach(model.notPlayingOrder, id: \.self) { id in
                    if let svc = model.resolverService(id) {
                        Divider().padding(.leading, 64)
                        notPlayingRow(svc)
                    }
                }
            }

            if !model.disabledResolvers.isEmpty {
                Text("DISABLED").font(.system(size: 10, weight: .bold)).tracking(1.2).foregroundStyle(PC.fg3)
                    .padding(.horizontal, 20).padding(.top, 14).padding(.bottom, 4)
                VStack(spacing: 0) {
                    ForEach(model.disabledResolvers, id: \.self) { id in
                        if let svc = model.resolverService(id) { disabledResolverRow(svc) }
                    }
                }
            }

            sectionLabel("Meta Services")
            serviceGrid(model.displayServices(.meta), columns: 3)

            sectionLabel("Concerts & Events")
            serviceGrid(model.displayServices(.concert), columns: 2)

            pluginUpdates
        }
        .padding(.bottom, 130)
    }

    private func resolverRow(_ svc: PCService, index: Int) -> some View {
        HStack(spacing: 12) {
            Text("\(index + 1)").font(.system(size: 13, weight: .bold, design: .monospaced)).foregroundStyle(PC.fg3).frame(width: 18)
            tileIcon(svc, size: 34)
            VStack(alignment: .leading, spacing: 1) {
                Text(svc.name).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1)
                if let plan = model.tileStatus(svc.id) {
                    // A plan that plays only what the account owns (#1494):
                    // "Prime: purchases only" (shared tileStatus).
                    Text(plan).font(.system(size: 12)).foregroundStyle(Color(uiColor: UIColor(hex: 0xD97706)))
                } else {
                    Text(model.isConnected(svc.id) ? "Connected" : "Not connected")
                        .font(.system(size: 12)).foregroundStyle(model.isConnected(svc.id) ? Color(uiColor: UIColor(hex: 0x10B981)) : PC.fg3)
                }
            }
            Spacer(minLength: 0)
            Button { onConfig(svc) } label: { Image(systemName: "gearshape").foregroundStyle(PC.fg2) }.buttonStyle(.plain)
            // Drag handle — long-press a row and drag to reorder priority.
            Image(systemName: "line.3.horizontal").font(.system(size: 16)).foregroundStyle(PC.fg3)
        }
        .padding(.horizontal, 20).padding(.vertical, 9)
        .contentShape(Rectangle())
    }

    private func notPlayingRow(_ svc: PCService) -> some View {
        // Signed out (#782): greyed, reads as off, "Sign in" in the warning colour.
        let signedOut = model.isSignedOut(svc.id)
        return HStack(spacing: 12) {
            Text("").frame(width: 18)
            tileIcon(svc, size: 34).opacity(signedOut ? 0.4 : 1).grayscale(signedOut ? 1 : 0)
            VStack(alignment: .leading, spacing: 1) {
                Text(svc.name).font(.system(size: 15, weight: .medium)).foregroundStyle(signedOut ? PC.fg3 : PC.fg1)
                Text(signedOut ? PluginAccountsKt.SIGN_IN_TILE_LABEL : (model.tileStatus(svc.id) ?? "Search and links only"))
                    .font(.system(size: 12)).foregroundStyle(Color(uiColor: UIColor(hex: 0xD97706)))
            }
            Spacer(minLength: 0)
            Button { onConfig(svc) } label: { Image(systemName: "gearshape").foregroundStyle(PC.fg2) }.buttonStyle(.plain)
            Image(systemName: "line.3.horizontal").font(.system(size: 16)).foregroundStyle(.clear)
        }
        .padding(.horizontal, 20).padding(.vertical, 9)
        .contentShape(Rectangle())
    }

    private func disabledResolverRow(_ svc: PCService) -> some View {
        // Auth-gated + not connected → "Connect" (opens config); otherwise the
        // user disabled it → "Enable" re-adds it directly.
        let needsConnect = model.requiresConnection(svc.id) && !model.isConnected(svc.id)
        // A plug-in with its own server reads "Set up" (#670), as Android's tile.
        let connectWord = model.needsSetup(svc.id) ? "Set up" : "Connect"
        return HStack(spacing: 12) {
            tileIcon(svc, size: 34).opacity(0.4).grayscale(1)
            VStack(alignment: .leading, spacing: 1) {
                Text(svc.name).font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg3)
                if needsConnect {
                    Text("\(connectWord) to enable").font(.system(size: 12)).foregroundStyle(PC.fg3)
                }
            }
            Spacer(minLength: 0)
            Button { onConfig(svc) } label: { Image(systemName: "gearshape").foregroundStyle(PC.fg3) }.buttonStyle(.plain)
            // Fixed-width action so the gear sits at the same x on every row
            // regardless of the "Connect" vs "Enable" label width.
            Button(needsConnect ? connectWord : "Enable") {
                if needsConnect { onConfig(svc) } else { model.setResolverEnabled(svc.id, true) }
            }
            .font(.system(size: 14, weight: .medium)).foregroundStyle(PC.accent).buttonStyle(.plain)
            .frame(width: 72, alignment: .trailing)
        }
        .padding(.horizontal, 20).padding(.vertical, 9)
    }

    private func serviceGrid(_ services: [PCService], columns: Int) -> some View {
        LazyVGrid(columns: PCLayout.columns(min(layoutWidth, PCLayout.readableMax), gutter: 20, spacing: 12, minCard: 96, minColumns: columns), spacing: 12) {
            ForEach(services.filter { !model.mobileBlocked.contains($0.id) }) { svc in
                Button { onConfig(svc) } label: {
                    VStack(spacing: 6) {
                        ZStack(alignment: .topTrailing) {
                            tileIcon(svc, size: 48)
                            if model.isConnected(svc.id) {
                                Image(systemName: "checkmark.circle.fill").font(.system(size: 15))
                                    .foregroundStyle(Color(uiColor: UIColor(hex: 0x10B981)), .white).offset(x: 5, y: -5)
                            }
                        }
                        .opacity(model.isConnected(svc.id) ? 1 : 0.55)
                        Text(svc.name).font(.system(size: 11)).foregroundStyle(PC.fg1).lineLimit(1)
                    }
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 20).padding(.bottom, 8)
    }

    private var pluginUpdates: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text("Plugin Updates").font(.system(size: 15, weight: .medium)).foregroundStyle(PC.fg1)
                Text("\(model.pluginCount) plugins loaded").font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
            Spacer()
            Button { model.syncPlugins() } label: {
                switch model.syncState {
                case .idle: Text("Check for updates").font(.system(size: 14, weight: .medium)).foregroundStyle(PC.accent)
                case .syncing: HStack(spacing: 6) { ProgressView().controlSize(.small); Text("Checking…").font(.system(size: 14)).foregroundStyle(PC.fg2) }
                case .done(let s): Text("✓ \(s)").font(.system(size: 14)).foregroundStyle(Color(uiColor: UIColor(hex: 0x10B981)))
                case .failed: Text("⚠ Failed").font(.system(size: 14)).foregroundStyle(PC.error)
                }
            }
            .buttonStyle(.plain).disabled(model.syncState == .syncing)
        }
        .padding(.horizontal, 20).padding(.vertical, 14)
        .overlay(Rectangle().fill(PC.border).frame(height: 1), alignment: .top)
        .padding(.top, 10)
    }

    private func sectionLabel(_ t: String) -> some View {
        Text(t.uppercased()).font(.system(size: 11, weight: .bold)).tracking(1.4).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 8)
    }
    private func tileIcon(_ svc: PCService, size: CGFloat) -> some View {
        PCServiceMark(serviceId: svc.id, color: pcToken(Int32(svc.color)), size: size, radius: size * 0.22)
    }
}

// MARK: - Plugin config sheet

private struct PluginConfigSheet: View {
    let service: PCService
    @Bindable var model: SettingsViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var draft = ""
    @State private var secretDraft = ""
    @State private var spotifyIdDraft = ""
    @State private var scanner = MediaLibraryScanner.shared
    @State private var showImporter = false
    /// The Playlists section's state (#872): here, so a recycled row can't lose it.
    @State private var playlistsModel = PluginPlaylistsModel()

    private var isAi: Bool { ["chatgpt", "claude", "gemini"].contains(service.id) }

    /// "Enable X" and the switches under it (#707); signed out, read off and locked (#782).
    @ViewBuilder private func enableSections(_ sheet: IosPluginSheet, active: Bool) -> some View {
        if service.kind == .resolver && (model.isUsable(service.id) || sheet.enable.disabled) {
            Section {
                switchRow(sheet.enableLabel, sheet.enable.hint, on: sheet.enable.checked,
                          locked: sheet.enable.disabled) { model.setResolverEnabled(service.id, $0) }
                if sheet.playback.shown {
                    switchRow(sheet.playbackLabel, sheet.playback.hint, on: sheet.playback.checked, nested: true,
                              locked: sheet.playback.disabled) { model.setPluginSwitch("playback", service.id, $0) }
                }
                if sheet.metadata.shown {
                    switchRow(sheet.metadataLabel, sheet.metadata.hint, on: sheet.metadata.checked, nested: true,
                              locked: sheet.metadata.disabled) {
                        model.setPluginSwitch("metadata", service.id, $0)
                    }
                }
                if sheet.recommendations.shown {
                    switchRow(sheet.recommendationsLabel, sheet.recommendations.hint, on: sheet.recommendations.checked, nested: true,
                              locked: sheet.recommendations.disabled) {
                        model.setPluginSwitch("recommendations", service.id, $0)
                    }
                }
                // "Show my library in the Collection" (#872): its songs,
                // albums and artists shown there, never saved.
                if sheet.library.shown {
                    switchRow(sheet.libraryLabel, sheet.library.hint, on: sheet.library.checked, nested: true,
                              locked: sheet.library.disabled) {
                        model.setPluginSwitch("library", service.id, $0)
                    }
                }
                if sheet.offline.shown {
                    switchRow(sheet.offlineLabel, sheet.offline.hint, on: sheet.offline.checked, nested: true,
                              locked: sheet.offline.disabled) {
                        model.setPluginSwitch("offline", service.id, $0)
                    }
                }
                // "Playback quality" (shared `PlaybackQualityLine`): on iOS
                // something else always sets it (iOS Settings for Apple
                // Music, the Spotify app, the service's player, the server).
                if sheet.enable.checked, let title = sheet.qualityTitle {
                    qualityLine(title, sheet.qualityDetail)
                }
            }
        }
        if service.kind != .resolver {
            Section {
                // A chat/generate meta-service with fields of its own (#398):
                // desktop turns it on only by its config's `enabled`, so a saved
                // base URL or key doesn't offer it to the DJ chat by itself.
                if model.usesAiSwitch(service.id) {
                    AiServiceSwitchRow(service: service, model: model,
                                       label: sheet.enableLabel, hint: sheet.enableHint)
                } else {
                    switchRow(sheet.enableLabel,
                              sheet.enableHint.isEmpty ? "Turn off to stop using this plugin." : sheet.enableHint,
                              on: active) { model.setPluginEnabled(service.id, $0) }
                }
                if sheet.recommendations.shown {
                    switchRow(sheet.recommendationsLabel, sheet.recommendations.hint, on: sheet.recommendations.checked, nested: true,
                              locked: sheet.recommendations.disabled) {
                        model.setPluginSwitch("recommendations", service.id, $0)
                    }
                }
            }
        }
    }

    /// The plug-in's own on/off options (settings.switches, #992: Subsonic's
    /// "Report plays to your server" and "Send the password itself"), while
    /// it's on: nested under its account and keys, in the manifest's words
    /// (desktop's PluginSwitches, Android's sheet).
    @ViewBuilder private func ownSwitchesSection(_ sheet: IosPluginSheet, active: Bool) -> some View {
        let on = service.kind == .resolver ? sheet.enable.checked : active
        if on, let rows = model.pluginSwitchRows[service.id], !rows.isEmpty {
            Section {
                ForEach(rows, id: \.key) { row in
                    switchRow(row.label, row.hint, on: row.on, nested: true) {
                        model.setPluginOwnSwitch(service.id, row.key, $0)
                    }
                }
            }
        }
    }

    /// The account row for a status-capable plugin (desktop's AccountRow),
    /// shown whether or not the plug-in is on.
    @ViewBuilder private func statusAccountSection(_ sheet: IosPluginSheet) -> some View {
        if sheet.hasStatus {
            Section {
                accountRow(sheet)
            } footer: {
                if let message = model.sessionMessage { Text(message) }
            }
        }
    }

    /// The plug-in's own settings: its account and keys, or what it needs.
    @ViewBuilder private var serviceSection: some View {
        switch service.id {
        case "spotify": spotifySection
        case "soundcloud": soundCloudSection
        case "lastfm": lastFmSection
        case "librefm": libreFmSection
        case "applemusic": appleMusicSection
        case "localfiles": localFilesSection
        case "bandcamp": infoSection("Bandcamp needs no credentials — tracks play through Bandcamp's own player.")
        // No key required (matches Android's toggle-only Discogs) — the
        // public API works unauthenticated; a token would only raise rate
        // limits, which we don't surface.
        case "discogs": infoSection("Discogs provides artist bios and images from the community database — no API key required.")
        // A plug-in with its own settings fields and no screen of the app's
        // own (Subsonic's server URL / username / password, #670): the
        // generic field editor, Android's PluginFieldsConfig.
        case let id where model.usesFieldEditor(id): PluginFieldsSection(service: service, model: model)
        // Uncataloged loaded plugins (e.g. Wikipedia, Achordion) have no
        // BYO-key config — show read-only info instead of a stray key field.
        case let id where PCServices.find(id) == nil: pluginInfoSection
        default: keySection
        }
    }

    /// One of the sheet's switches; nested ones sit indented under "Enable X" (#707).
    private func switchRow(_ label: String, _ hint: String, on: Bool, nested: Bool = false, locked: Bool = false,
                           set: @escaping (Bool) -> Void) -> some View {
        // A locked switch (a plan limit, signed out) never writes its list.
        Toggle(isOn: Binding(get: { on }, set: { if !locked { set($0) } })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(label).font(.system(size: nested ? 14 : 16))
                if !hint.isEmpty { Text(hint).font(.system(size: 12)).foregroundStyle(.secondary) }
            }
        }
        .tint(PC.accent)
        .disabled(locked)
        .padding(.leading, nested ? 16 : 0)
    }

    /// The sheet's "Playback quality" line, nested under the switches.
    private func qualityLine(_ title: String, _ detail: String?) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text("Playback quality").font(.system(size: 14))
            Text(title).font(.system(size: 12)).foregroundStyle(.secondary)
            if let detail { Text(detail).font(.system(size: 12)).foregroundStyle(.secondary) }
        }
        .padding(.leading, 16)
        .accessibilityElement(children: .combine)
    }

    /// "X account", the status line, and Sign in / Sign out (desktop's AccountRow).
    private func accountRow(_ sheet: IosPluginSheet) -> some View {
        let signedIn = model.pluginSignedIn(service.id)
        return HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text("\(service.name) account").font(.system(size: 16))
                Text(model.statusLine(service.id)).font(.system(size: 12)).foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
            if model.sessionBusy == service.id {
                ProgressView().controlSize(.small)
            } else if signedIn && sheet.canSignOut {
                Button("Sign out") { model.pluginSession(service, signIn: false) }.buttonStyle(.bordered)
            } else if !signedIn && sheet.canSignIn {
                Button("Sign in") { model.pluginSession(service, signIn: true) }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(uiColor: UIColor(hex: service.color)))
            }
        }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack(spacing: 12) {
                        PCServiceMark(serviceId: service.id, color: pcToken(Int32(service.color)), size: 52, radius: 12)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(service.name).font(.system(size: 18, weight: .semibold))
                            Text(model.isConnected(service.id) ? "Connected" : "Not connected")
                                .font(.system(size: 13)).foregroundStyle(model.isConnected(service.id) ? .green : .secondary)
                        }
                        Spacer()
                    }
                }

                // The enable toggle only makes sense once a resolver is usable
                // (no-auth, or connected). A not-connected Spotify/SoundCloud
                // shows just its Connect/credentials section — connecting is what
                // enables it.
                // "Enable X" (#707, desktop parachord#1505): a music plug-in's
                // `active_resolvers`, with "Play from X", "Use metadata from X"
                // and "Use recommendations from X" under it while it's on. A
                // meta-service's "Enable X" is its own on/off (`disabled_plugins`).
                let active = service.kind == .resolver
                    ? model.isResolverEnabled(service.id)
                    : !model.disabledPlugins.contains(service.id)
                let sheet = model.pluginSheet(service, active: active)
                // A plug-in that needs a sign-in (Spotify, SoundCloud, Apple
                // Music, a status plug-in) shows its account and keys first,
                // then Enable; always, so nothing moves after signing in
                // (#782, desktop parachord#1615, shared accountFirst).
                if sheet.accountFirst {
                    statusAccountSection(sheet)
                    serviceSection
                    enableSections(sheet, active: active)
                    ownSwitchesSection(sheet, active: active)
                    // Loved tracks for a plug-in that signs in (Plex's likes, Apple
                    // Music's favourites): after its switches, as in the other branch.
                    if let rows = model.loveRows[service.id] {
                        lovedTracksSection(rows)
                    }
                } else {
                    enableSections(sheet, active: active)
                    statusAccountSection(sheet)
                    // Scrobbling (#193): the "send my plays" toggle lives in each
                    // scrobbler's sheet (Android parity) rather than buried in
                    // General. Shown once the service is connected; backed by the
                    // single global scrobblingEnabled flag.
                    if ["lastfm", "listenbrainz", "librefm"].contains(service.id) && model.isConnected(service.id) {
                        Section {
                            Toggle("Scrobble my plays", isOn: Binding(
                                get: { model.scrobblingEnabled },
                                set: { model.setScrobbling($0) }))
                        } footer: {
                            Text("Send your listening history to connected scrobblers (Last.fm, ListenBrainz, Libre.fm).")
                        }
                    }

                    // Loved tracks (#861, Android `LovedTrackRows`): every love provider.
                    // Import needs only a username, so the rows show signed out too.
                    if let rows = model.loveRows[service.id] {
                        lovedTracksSection(rows)
                    }

                    serviceSection
                    ownSwitchesSection(sheet, active: active)
                }
                // A server's playlists (#872, desktop's PluginPlaylists): shown
                // while the plug-in is on and set up (shared `showsPluginPlaylists`).
                if sheet.playlistsWhenConfigured && model.pluginConfigured[service.id] == true {
                    PluginPlaylistsSection(service: service, model: playlistsModel)
                }
            }
            .modifier(PluginPlaylistsAlerts(model: playlistsModel))
            .navigationTitle("Configure").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onAppear {
                draft = model.values[service.id] ?? ""
                spotifyIdDraft = model.spotifyClientId
                model.sessionMessage = nil
                model.refreshPluginStatus(service.id)
                model.loadPluginSwitches(service.id)
            }
        }
    }

    @ViewBuilder private var localFilesSection: some View {
        Section {
            Text("Play local songs two ways: scan your device's Music library (downloaded, non-DRM tracks only), or import audio files from the Files app — iOS sandboxing hides Files-app audio from the library scan, so a downloaded WAV/MP3 needs Import.")
                .font(.system(size: 13)).foregroundStyle(PC.fg2)
            switch scanner.phase {
            case .requesting:
                HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Requesting access…") }
            case .scanning(let done, let total):
                HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Scanning… \(done)/\(total)") }
            case .importing(let done, let total):
                HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Importing… \(done)/\(total)") }
            case .imported(let n):
                Text("Imported \(n) file\(n == 1 ? "" : "s").").font(.system(size: 13)).foregroundStyle(PC.fg3)
            case .denied:
                Text("Music access denied. Enable it in iOS Settings › Privacy › Media & Apple Music.")
                    .font(.system(size: 13)).foregroundStyle(.red)
            case .failed(let m):
                Text("Failed: \(m)").font(.system(size: 13)).foregroundStyle(.red)
            case .done(let n):
                Text("Scanned \(n) tracks.").font(.system(size: 13)).foregroundStyle(PC.fg3)
            case .idle:
                if scanner.libraryCount > 0 {
                    Text("\(scanner.libraryCount) local tracks in your library.").font(.system(size: 13)).foregroundStyle(PC.fg3)
                }
            }
            Button { scanner.scan() } label: {
                Label(scanner.libraryCount > 0 ? "Re-scan Library" : "Scan Music Library",
                      systemImage: "arrow.triangle.2.circlepath")
            }
            .disabled(localFilesBusy)
            Button { showImporter = true } label: {
                Label("Import Files…", systemImage: "folder.badge.plus")
            }
            .disabled(localFilesBusy)
            .fileImporter(isPresented: $showImporter,
                          allowedContentTypes: [.audio],
                          allowsMultipleSelection: true) { result in
                if case .success(let urls) = result, !urls.isEmpty { scanner.importFiles(urls) }
            }
        }
        .onAppear { scanner.refreshCount() }
    }

    private var localFilesBusy: Bool {
        switch scanner.phase {
        case .scanning, .requesting, .importing: return true
        default: return false
        }
    }

    /// Android `LovedTrackRows` (shared `loveRowsView`, desktop's `LovedTracks`):
    /// Import, "Push loves to X" (locked until signed in) and "Send N loved tracks
    /// to X" (signed in, with something unsent). Runs keep going when the sheet
    /// closes; their results arrive as notices.
    @ViewBuilder private func lovedTracksSection(_ rows: IosLoveRows) -> some View {
        Section {
            if rows.importShown {
                loveRow(rows.importLabel, rows.importHint) {
                    Button { model.importLoves(service.id) } label: {
                        if rows.importBusy { ProgressView() } else { Text(rows.importButton) }
                    }
                    .disabled(!rows.importEnabled)
                }
            }
            loveRow(rows.pushLabel, rows.pushHint) {
                Toggle("", isOn: Binding(get: { rows.pushChecked }, set: { model.setLovePush(service.id, $0) }))
                    .labelsHidden()
                    .disabled(!rows.pushEnabled)
            }
            if rows.sendShown {
                loveRow(rows.sendLabel, rows.sendHint) {
                    Button { model.sendLoves(service.id) } label: {
                        if rows.sendBusy { ProgressView() } else { Text(rows.sendButton) }
                    }
                    .disabled(rows.sendBusy)
                }
            }
        }
        .alert(
            model.loveImportQuestion?.start.questionTitle ?? "",
            isPresented: Binding(
                get: { model.loveImportQuestion?.service == service.id },
                set: { if !$0 && model.loveImportQuestion != nil { model.answerLoveImport(false) } }),
            actions: {
                Button(model.loveImportQuestion?.start.questionButton ?? "Import") { model.answerLoveImport(true) }
                Button("Cancel", role: .cancel) { model.answerLoveImport(false) }
            },
            message: { Text(model.loveImportQuestion?.start.questionMessage ?? "") })
    }

    private func loveRow<Control: View>(_ label: String, _ hint: String, @ViewBuilder control: () -> Control) -> some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(label)
                Text(hint).font(.system(size: 12)).foregroundStyle(.secondary)
            }
            Spacer(minLength: 8)
            control()
        }
    }

    @ViewBuilder private var lastFmSection: some View {
        Section {
            if let line = model.scrobblerStatus.lastFmLine { scrobblerStatusLine(line) }
            if model.lastFmConnected {
                if !model.scrobblerStatus.lastFmOffersSignIn {
                    Label("Last.fm connected", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                }
                if model.scrobblerStatus.lastFmOffersSignIn {
                    // Last.fm signed the user out (#718): the same sign-in as Connect.
                    Button { model.connectLastFm() } label: {
                        HStack {
                            if model.lastFmBusy { ProgressView().controlSize(.small) }
                            Text(LastFmCopy.shared.SIGN_IN_AGAIN).bold().frame(maxWidth: .infinity)
                        }
                    }
                    .buttonStyle(.borderedProminent).tint(ResolverColor.solid("lastfm"))
                    .disabled(model.lastFmBusy)
                    .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                    if let e = model.lastFmError { Text(e).font(.caption).foregroundStyle(.red) }
                }
                Button("Disconnect", role: .destructive) { model.disconnectLastFm() }
            } else {
                Button { model.connectLastFm() } label: {
                    HStack {
                        if model.lastFmBusy { ProgressView().controlSize(.small) }
                        Text("Connect Last.fm").bold().frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent).tint(ResolverColor.solid("lastfm"))
                .disabled(model.lastFmBusy)
                .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                if let e = model.lastFmError { Text(e).font(.caption).foregroundStyle(.red) }
            }
        } header: { Text("Connection") } footer: {
            Text("Sign in through Last.fm to authorize scrobbling. Opens Last.fm in a secure in-app browser; Parachord never sees your password.")
        }
    }

    @ViewBuilder private var libreFmSection: some View {
        Section {
            if model.libreFmConnected {
                Label("Libre.fm connected", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                Button("Disconnect", role: .destructive) { model.disconnectLibreFm() }
            } else {
                TextField("Username", text: $model.libreFmUser)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                SecureField("Password", text: $model.libreFmPass)
                Button { model.connectLibreFm() } label: {
                    HStack {
                        if model.libreFmBusy { ProgressView().controlSize(.small) }
                        Text("Sign in").bold().frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent).tint(Color(uiColor: UIColor(hex: 0x4CAF50)))
                .disabled(model.libreFmUser.isEmpty || model.libreFmPass.isEmpty || model.libreFmBusy)
                .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                if let e = model.libreFmError { Text(e).font(.caption).foregroundStyle(.red) }
            }
        } header: { Text("Connection") } footer: {
            Text("Sign in with your Libre.fm account — the free, open scrobbling service. Password is sent once to get a session key and never stored.")
        }
    }

    @ViewBuilder private var spotifySection: some View {
        Section {
            SecureField("Client ID", text: $spotifyIdDraft)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .font(.system(.body, design: .monospaced))
            Button("Save Client ID") { model.setSpotifyClientId(spotifyIdDraft) }
                .disabled(spotifyIdDraft.trimmingCharacters(in: .whitespaces).isEmpty || spotifyIdDraft == model.spotifyClientId)
            if !model.spotifyClientId.isEmpty {
                Button("Clear", role: .destructive) { spotifyIdDraft = ""; model.setSpotifyClientId("") }
            }
            Link(destination: URL(string: "https://developer.spotify.com/dashboard")!) {
                Label("Get a Client ID — developer.spotify.com →", systemImage: "key.fill").font(.system(size: 14))
            }
        } header: { Text("Spotify Developer Client ID") } footer: {
            Text("Parachord ships no Spotify key. Create a free app at developer.spotify.com/dashboard, add the redirect URI parachord://auth/callback/spotify, then paste the Client ID. The Spotify account that creates the app needs Spotify Premium, and the app stops working if that Premium lapses.")
        }

        Section("Connection") {
            if model.spotifyConnected {
                Label("Spotify Premium connected", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                Button("Disconnect", role: .destructive) { model.disconnectSpotify() }
            } else {
                Button { model.connectSpotify() } label: {
                    Text("Connect Spotify").bold().frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent).tint(Color(uiColor: UIColor(hex: 0x1DB954)))
                .disabled(model.spotifyClientId.isEmpty)
                .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                if model.spotifyClientId.isEmpty {
                    Text("Save your Client ID above to enable Connect.").font(.caption).foregroundStyle(.secondary)
                }
                if let e = model.spotifyError { Text(e).font(.caption).foregroundStyle(.red) }
            }
        }
    }

    /// SoundCloud: sign-in plus the user's app credentials (Android's
    /// `SoundCloudConfig`). Playing needs neither (the widget); finding tracks
    /// needs both.
    @ViewBuilder private var soundCloudSection: some View {
        let credsSaved = !(model.values["soundcloud"]?.isEmpty ?? true)
        Section {
            if model.soundCloudConnected {
                Label("SoundCloud connected", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                Button("Disconnect", role: .destructive) { model.disconnectSoundCloud() }
            } else {
                Button { model.connectSoundCloud() } label: {
                    HStack {
                        if model.soundCloudBusy { ProgressView().controlSize(.small) }
                        Text("Connect SoundCloud").bold().frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent).tint(Color(uiColor: UIColor(hex: 0xFF5500)))
                .disabled(model.soundCloudBusy)
                .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                if let e = model.soundCloudError { Text(e).font(.caption).foregroundStyle(.red) }
            }
        } header: { Text("Connection") } footer: {
            Text(credsSaved
                 ? "Sign in through SoundCloud with your own app to let Parachord find SoundCloud tracks. Opens SoundCloud in a secure in-app browser; Parachord never sees your password. If SoundCloud's page stays blank, it doesn't recognize the Client ID, or the app's Redirect URI isn't http://127.0.0.1:8888/callback/soundcloud."
                 : "Sign in through SoundCloud to let Parachord find SoundCloud tracks. Playing them needs no sign-in. Opens SoundCloud in a secure in-app browser; Parachord never sees your password.")
        }

        Section {
            SecureField("Client ID", text: $draft)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            SecureField("Client Secret", text: $secretDraft)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            Button {
                model.setValue("soundcloud", draft, secret: secretDraft)
                secretDraft = ""
            } label: {
                Text("Save").bold().frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(PC.accent)
            .disabled(draft.isEmpty || secretDraft.isEmpty)
            .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
            if credsSaved {
                Button("Clear", role: .destructive) { draft = ""; secretDraft = ""; model.setValue("soundcloud", "") }
            }
            Link(destination: URL(string: "https://soundcloud.com/you/apps")!) {
                Label("Create an app — soundcloud.com/you/apps →", systemImage: "key.fill").font(.system(size: 14))
            }
        } header: { Text("Your own SoundCloud app (optional)") } footer: {
            Text("Only needed to use your own SoundCloud app instead of Parachord's. Set its Redirect URI to http://127.0.0.1:8888/callback/soundcloud, the same as Parachord on desktop and Android, so one app works everywhere; during sign-in Parachord receives it on this device. Clearing the credentials also signs you out.")
        }
    }

    /// A scrobbler's "unavailable" or "signed you out" line, in the warning text colour (#718).
    private func scrobblerStatusLine(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13))
            .foregroundStyle(PC.textWarning)
            .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder private var keySection: some View {
        Section {
            if service.id == "listenbrainz", let line = model.scrobblerStatus.listenBrainzLine {
                scrobblerStatusLine(line)
            }
            SecureField(keyPlaceholder, text: $draft)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            if service.id == "soundcloud" {
                SecureField("Client Secret", text: $secretDraft).textInputAutocapitalization(.never).autocorrectionDisabled()
            }
            Button {
                model.setValue(service.id, draft, secret: service.id == "soundcloud" ? secretDraft : nil)
            } label: {
                Text("Save").bold().frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(PC.accent)
            .disabled(draft.isEmpty)
            .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
            if let e = model.keyErrors[service.id] { Text(e).font(.caption).foregroundStyle(.red) }
            if !(model.values[service.id]?.isEmpty ?? true) {
                Button("Clear", role: .destructive) { draft = ""; model.setValue(service.id, "") }
            }
            if let url = PCServices.helpUrl(service.id), let u = URL(string: url) {
                Link(destination: u) {
                    Label("Get a key — \(PCServices.helpLabel(service.id))", systemImage: "key.fill").font(.system(size: 14))
                }
            }
        } header: { Text(keyHeader) } footer: { Text(keyFooter) }

        if isAi {
            Section("Model") {
                let choices = model.modelOptions(service.id)
                let currentSelection = model.selectedModel(service.id)
                Picker("Model", selection: Binding(get: { currentSelection }, set: { model.setAiModel(service.id, $0) })) {
                    if !currentSelection.isEmpty && !choices.contains(where: { $0.value == currentSelection }) {
                        Text(currentSelection).tag(currentSelection)
                    }
                    ForEach(choices, id: \.value) { option in
                        Text(option.label).tag(option.value)
                    }
                }
                .task(id: model.values[service.id] ?? "") { model.loadModels(service.id) }
                if model.hasDynamicModels(service.id) {
                    HStack {
                        Text(model.loadingModels.contains(service.id) ? "Reading the model list…"
                             : (model.dynamicModels[service.id]?.isEmpty == false ? "Models from the plugin" : "No model list from the plugin"))
                            .font(.system(size: 12)).foregroundStyle(PC.fg3)
                        Spacer()
                        Button("Refresh models") {
                            model.loadModels(service.id, apiKeyOverride: draft)
                        }
                        .font(.system(size: 13)).buttonStyle(.plain)
                        .foregroundStyle(PC.accent).disabled(model.loadingModels.contains(service.id))
                    }
                }
                Toggle("Use as DJ provider", isOn: Binding(
                    get: { model.selectedAiProvider == service.id },
                    set: { if $0 { model.setSelectedAiProvider(service.id) } }))
            }
            Section {
                Toggle("Share my listening history", isOn: Binding(
                    get: { model.sendListeningHistory },
                    set: { model.setSendListeningHistory($0) }))
            } footer: {
                Text("Lets the DJ use your recent listening, top artists, and library to personalize replies. Applies to all AI providers.")
            }
        }
    }

    /// Apple Music: a real Connect action, not a claim that none is needed.
    ///
    /// The copy here used to read "authorized at playback time via MusicKit. No
    /// key needed." True of playback, FALSE of resolution — which is gated on
    /// the Music User Token and silently returns nothing without it. So the one
    /// screen a user checks asserted there was nothing to do, while Apple Music
    /// resolved zero tracks and the only way to get a token was to enable an
    /// unrelated feature (library sync) on another tab.
    @ViewBuilder private var appleMusicSection: some View {
        Section {
            if model.appleMusicConnected {
                HStack {
                    Label("Connected", systemImage: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                    Spacer()
                }
                Button("Disconnect", role: .destructive) { model.disconnectAppleMusic() }
            } else {
                Button {
                    model.connectAppleMusic()
                } label: {
                    HStack(spacing: 8) {
                        if model.appleMusicBusy { ProgressView().controlSize(.small) }
                        Text(model.appleMusicBusy ? "Connecting…" : "Connect Apple Music")
                    }
                }
                .disabled(model.appleMusicBusy)
            }
            if let err = model.appleMusicError {
                Text(err).font(.caption).foregroundStyle(.red)
            }
        } footer: {
            Text(
                model.appleMusicConnected
                    ? "Apple Music can match tracks in your library and play them. Requires an active subscription. "
                      + "Disconnecting also turns off Apple Music sync; your synced items stay. "
                      + "To also revoke Parachord's access, use iOS Settings › Privacy & Security › Media & Apple Music."
                    : "Connect to let Parachord match your tracks to Apple Music and play them. "
                      + "Until you do, Apple Music won't appear as a source for any track. "
                      + "Requires an active subscription."
            )
        }
    }

    private func infoSection(_ s: String) -> some View {
        Section { Text(s).font(.system(size: 14)).foregroundStyle(.secondary) }
    }

    /// Read-only detail for a loaded plugin that has no user configuration
    /// (version + capabilities), mirroring Android's plugin detail sheet.
    @ViewBuilder private var pluginInfoSection: some View {
        let plugin = model.loadedPlugins.first { $0.id == service.id }
        Section {
            if let plugin {
                HStack { Text("Version"); Spacer(); Text("v\(plugin.version)").foregroundStyle(.secondary) }
                if !plugin.caps.isEmpty {
                    HStack(alignment: .top) {
                        Text("Capabilities"); Spacer()
                        Text(plugin.caps.joined(separator: ", "))
                            .foregroundStyle(.secondary).multilineTextAlignment(.trailing)
                    }
                }
            }
        } header: { Text("Plugin") } footer: {
            Text("This plugin runs automatically and needs no configuration.")
        }
    }

    private var keyPlaceholder: String {
        switch service.id {
        case "lastfm": return "Last.fm username"
        case "listenbrainz": return "ListenBrainz user token"
        case "seatgeek": return "SeatGeek client ID"
        case "soundcloud": return "Client ID"
        default: return "API key"
        }
    }
    private var keyHeader: String { service.id == "lastfm" ? "Username" : "Credentials" }
    private var keyFooter: String {
        switch service.id {
        case "lastfm": return "Enables Top Songs/Albums/Artists, recent plays, and charts."
        case "listenbrainz": return "Find it at listenbrainz.org/settings. Enables playlists, follows, and recent plays."
        case "chatgpt", "claude", "gemini": return "Bring your own key for Shuffleupagus (DJ chat) and AI recommendations."
        case "ticketmaster", "seatgeek", "bandsintown", "songkick": return "Powers the Concerts page + On Tour indicators."
        case "discogs": return "Supplements artist/album metadata."
        case "soundcloud": return "Client ID + Secret enable SoundCloud streaming."
        default: return ""
        }
    }
}

// MARK: - General tab

private struct GeneralTab: View {
    @Bindable var model: SettingsViewModel
    @State private var showClearOfflineConfirm = false
    private let themes = ["system", "light", "dark"]

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            label("Appearance")
            Picker("Theme", selection: Binding(get: { model.themeMode }, set: { model.setTheme($0) })) {
                ForEach(themes, id: \.self) { Text($0.capitalized).tag($0) }
            }.pickerStyle(.segmented).padding(.horizontal, 20)

            label("Playback")
            Toggle(isOn: Binding(get: { model.persistQueue }, set: { model.setPersistQueue($0) })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Remember queue").font(.system(size: 15)).foregroundStyle(PC.fg1)
                    Text("Restore your queue and current track when the app restarts.")
                        .font(.system(size: 12)).foregroundStyle(PC.fg3)
                }
            }
            .tint(PC.accent)
            .padding(.horizontal, 20).padding(.top, 4)

            volumeNormalizationSection

            streamCacheSection

            offlinePlaybackSection

            carPlaySection
        }
        .padding(.bottom, 130)
        .alert(OfflineCopy.shared.CLEAR_ALL_CONFIRM_TITLE, isPresented: $showClearOfflineConfirm) {
            Button(OfflineCopy.shared.CANCEL, role: .cancel) {}
            Button(OfflineCopy.shared.CLEAR_ALL_CONFIRM_BUTTON, role: .destructive) {
                model.clearAllOfflineDownloads()
            }
        } message: {
            Text(OfflineCopy.shared.CLEAR_ALL_CONFIRM_BODY)
        }
    }

    /// What a tile on CarPlay's Home does (Android's Settings → Auto; the words are
    /// the shared `CarSettingsCopy`, the rule `CarBrowse`'s).
    @ViewBuilder private var carPlaySection: some View {
        label(CarSettingsCopy.shared.SECTION_IOS)
        Text(CarSettingsCopy.shared.HOME_TILES_TITLE).font(.system(size: 15)).foregroundStyle(PC.fg1)
            .padding(.horizontal, 20).padding(.bottom, 8)
        Picker(CarSettingsCopy.shared.HOME_TILES_TITLE, selection: Binding(get: { model.carHomeTileTap }, set: { model.setCarHomeTileTap($0) })) {
            ForEach(model.carHomeTileChoices, id: \.key) { Text($0.label).tag($0.key) }
        }.pickerStyle(.segmented).padding(.horizontal, 20)
        if let chosen = model.carHomeTileChoices.first(where: { $0.key == model.carHomeTileTap }) {
            Text(chosen.detail).font(.system(size: 12)).foregroundStyle(PC.fg3)
                .padding(.horizontal, 20).padding(.top, 6)
        }
        Text(CarSettingsCopy.shared.HOME_TILES_HINT).font(.system(size: 12)).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 4)
        Toggle(isOn: Binding(get: { model.carVoiceAiIntent }, set: { model.setCarVoiceAiIntent($0) })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(CarSettingsCopy.shared.VOICE_AI_TITLE).font(.system(size: 15)).foregroundStyle(PC.fg1)
                Text(CarSettingsCopy.shared.VOICE_AI_HINT)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
        }
        .tint(PC.accent)
        .padding(.horizontal, 20).padding(.top, 12)
    }

    /// Stream Cache (#974): opt-in disk cache for plug-in streams. Words and presets are the
    /// shared `PlaybackCacheCopy` / `PlaybackCacheLimitPreset`. Settings has no toast, so a
    /// cleared cache shows as the usage line back at 0 MB.
    @ViewBuilder private var streamCacheSection: some View {
        label(PlaybackCacheCopy.shared.SECTION_TITLE)
        Text(PlaybackCacheCopy.shared.DESCRIPTION)
            .font(.system(size: 12)).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.bottom, 6)
        Toggle(isOn: Binding(get: { model.streamCacheEnabled }, set: { model.setStreamCacheEnabled($0) })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(PlaybackCacheCopy.shared.ENABLE_LABEL).font(.system(size: 15)).foregroundStyle(PC.fg1)
                Text(PlaybackCacheCopy.shared.ENABLE_HINT)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
        }
        .tint(PC.accent)
        .padding(.horizontal, 20).padding(.top, 4)
        HStack {
            Text(PlaybackCacheCopy.shared.SIZE_LIMIT_TITLE).font(.system(size: 15)).foregroundStyle(PC.fg1)
            Spacer()
            Picker(PlaybackCacheCopy.shared.SIZE_LIMIT_TITLE, selection: Binding(
                get: { PlaybackCacheLimitPreset.companion.fromBytes(bytes: KotlinLong(value: model.streamCacheMaxBytes)).bytes },
                set: { model.setStreamCacheMaxBytes($0) }
            )) {
                ForEach(PlaybackCacheLimitPreset.companion.ORDERED, id: \.bytes) { Text($0.label).tag($0.bytes) }
            }
            .pickerStyle(.menu).tint(PC.accent)
            .disabled(!model.streamCacheEnabled)
        }
        .opacity(model.streamCacheEnabled ? 1 : 0.5)
        .padding(.horizontal, 20).padding(.top, 8)
        HStack {
            Text(PlaybackCacheCopy.shared.USAGE_TITLE).font(.system(size: 15)).foregroundStyle(PC.fg1)
            Spacer()
            Text(model.streamCacheUsage).font(.system(size: 13)).foregroundStyle(PC.fg3)
            Button(PlaybackCacheCopy.shared.CLEAR_ACTION) { model.clearStreamCache() }
                .buttonStyle(.bordered)
                .disabled(model.streamCacheUsage.hasPrefix("0 MB "))
        }
        .padding(.horizontal, 20).padding(.top, 8)
    }

    /// Generic offline playlist playback settings (shared `OfflineCopy`).
    @ViewBuilder private var offlinePlaybackSection: some View {
        label(OfflineCopy.shared.SETTINGS_SECTION_TITLE)
        Text(OfflineCopy.shared.SETTINGS_DESCRIPTION)
            .font(.system(size: 12)).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.bottom, 6)
        Toggle(isOn: Binding(get: { model.preferDownloadedOverPriority }, set: { model.setPreferDownloadedOverPriority($0) })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(OfflineCopy.shared.PREFER_DOWNLOADED_LABEL).font(.system(size: 15)).foregroundStyle(PC.fg1)
                Text(OfflineCopy.shared.PREFER_DOWNLOADED_HINT)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
        }
        .tint(PC.accent)
        .padding(.horizontal, 20).padding(.top, 4)
        Toggle(isOn: Binding(get: { model.offlineWifiOnly }, set: { model.setOfflineWifiOnly($0) })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(OfflineCopy.shared.WIFI_ONLY_LABEL).font(.system(size: 15)).foregroundStyle(PC.fg1)
                Text(OfflineCopy.shared.WIFI_ONLY_HINT)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
            }
        }
        .tint(PC.accent)
        .padding(.horizontal, 20).padding(.top, 4)
        HStack {
            Text(OfflineCopy.shared.STORAGE_TITLE).font(.system(size: 15)).foregroundStyle(PC.fg1)
            Spacer()
            Text(model.offlineStorageSummary).font(.system(size: 13)).foregroundStyle(PC.fg3)
            Button(OfflineCopy.shared.CLEAR_ALL_ACTION) { showClearOfflineConfirm = true }
                .buttonStyle(.bordered)
                .disabled(!model.hasOfflineDownloads)
        }
        .padding(.horizontal, 20).padding(.top, 8)
    }

    /// Per-resolver loudness trim (desktop parity: -12…+6 dB sliders).
    ///
    /// Apple Music is listed but DISABLED, exactly as desktop does. iOS has no
    /// per-app volume and `ApplicationMusicPlayer` follows the system, so a
    /// working slider is impossible — showing one would be a placebo. Hiding
    /// the row entirely would be worse: users would wonder why the loudest
    /// source is missing from the loudness control. Spotify reads "Phone volume"
    /// (shared `ResolverVolume.playsAtPhoneVolume`), with the reason under it.
    @ViewBuilder private var volumeNormalizationSection: some View {
        label("Volume Normalization")
        Text("Balance loudness between different sources")
            .font(.system(size: 12)).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20)
        Text("Adjust each plug-in’s volume to balance loudness. Negative values reduce volume for louder sources.")
            .font(.system(size: 12)).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 2).padding(.bottom, 6)
        VStack(spacing: 0) {
            ForEach(Array(model.resolverOrder.enumerated()), id: \.element) { i, id in
                if let svc = model.resolverService(id) {
                    let controllable = IosContainer.companion.shared.isResolverVolumeControllable(resolverId: id)
                    let reason = IosContainer.companion.shared.resolverVolumeDisabledReason(resolverId: id)
                    let deviceTip = IosContainer.companion.shared.resolverVolumeDeviceTip(resolverId: id, pluginName: svc.name)
                    HStack(spacing: 12) {
                        Text(svc.name)
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(controllable ? PC.fg1 : PC.fg3)
                            .frame(width: 92, alignment: .leading)
                        Slider(
                            value: Binding(
                                get: { Double(model.volumeOffsets[id] ?? 0) },
                                set: { model.setVolumeOffset(id, Int($0.rounded())) }
                            ),
                            in: -12...6,
                            step: 1
                        )
                        .disabled(!controllable)
                        .tint(PC.accent)
                        Text(controllable ? "\(model.volumeOffsets[id] ?? 0) dB" : (reason ?? ""))
                            .font(.system(size: 12))
                            .foregroundStyle(PC.fg3)
                            .frame(width: 62, alignment: .trailing)
                    }
                    .padding(.horizontal, 20).padding(.top, 10).padding(.bottom, deviceTip == nil ? 10 : 2)
                    .opacity(controllable ? 1 : 0.5)
                    if let deviceTip {
                        Text(deviceTip)
                            .font(.system(size: 12)).foregroundStyle(PC.fg3)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal, 20).padding(.bottom, 10)
                    }
                    if i < model.resolverOrder.count - 1 { Divider().padding(.leading, 20) }
                }
            }
        }
    }

    private func label(_ t: String) -> some View {
        Text(t.uppercased()).font(.system(size: 11, weight: .bold)).tracking(1.4).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 8)
    }
}

/// Identifies which provider's sync-config sheet is open.
struct ProviderConfigTarget: Identifiable {
    let id: String
    let name: String
}

// MARK: - Per-provider sync config sheet

/// A keep-or-remove prompt shown when the user deselects sync axes that already
/// have items in the collection.
struct AxisRemovalPrompt: Identifiable {
    let id = UUID()
    let summary: String       // e.g. "2 albums and 84 artists"
    let axes: [String]        // dropped axes that have items
}


// MARK: - About tab

// MARK: - Diagnostic bug report (Settings → About → "Report a bug with logs")

/// Collects the app's own logs for a bug report. iOS can read its current
/// process's log entries via `OSLogStore(.currentProcessIdentifier)` with no
/// entitlement (iOS 15+), capturing what the shared `Log` (NSLog) wrote —
/// resolver / Spotify / Apple Music / sync — the context for reports like #327.
/// Logs are too big for a GitHub new-issue URL (~8 KB → 414), so the flow copies
/// the full text to the clipboard and opens a prefilled issue to paste into. The
/// prefilled URL renders via the in-app `SafariView` (NOT `UIApplication.open`,
/// which deep-links the GitHub app and drops the `?title&body` prefill — #318).
enum IosDiagnostics {
    static func prepareReport(container: IosContainer) async -> ReportLink? {
        let header = await buildHeader(container: container)
        let logs = await Task.detached(priority: .utility) { readLogs() }.value
        UIPasteboard.general.string = header + "\n\n" + logs
        return ReportLink(url: issueURL(header: header))
    }

    @MainActor private static func buildHeader(container: IosContainer) async -> String {
        let info = Bundle.main.infoDictionary
        let ver = (info?["CFBundleShortVersionString"] as? String) ?? "?"
        let build = (info?["CFBundleVersion"] as? String) ?? "?"
        let spotifyTok = (try? await container.settingsStore.getSpotifyAccessToken()) ?? nil
        let amTok = (try? await container.settingsStore.getAppleMusicUserToken()) ?? nil
        let df = DateFormatter()
        df.dateFormat = "yyyy-MM-dd HH:mm:ss z"
        let dev = UIDevice.current
        var s = "Parachord diagnostics\n"
        s += "generated:   \(df.string(from: Date()))\n"
        s += "app:         \(ver) (\(build))\n"
        s += "device:      \(dev.model) · iOS \(dev.systemVersion)\n"
        s += "locale:      \(Locale.current.identifier)\n"
        s += "spotify:     \((spotifyTok?.isEmpty == false) ? "connected" : "not connected")\n"
        s += "apple music: \((amTok?.isEmpty == false) ? "connected" : "not connected")"
        return s
    }

    private static func readLogs() -> String {
        guard let store = try? OSLogStore(scope: .currentProcessIdentifier) else {
            return "(diagnostic log store unavailable)"
        }
        let start = store.position(date: Date().addingTimeInterval(-2 * 60 * 60))
        guard let entries = try? store.getEntries(at: start) else {
            return "(no log entries)"
        }
        var lines: [String] = []
        for entry in entries {
            if let log = entry as? OSLogEntryLog {
                lines.append("\(log.date) \(log.composedMessage)")
            }
        }
        // Cap so the copied text pastes into a GitHub issue (~64 KB body limit)
        // and Slack / other apps. Keep the most recent slice (a just-happened bug
        // is at the tail).
        let tail = lines.suffix(1500).joined(separator: "\n")
        return tail.count > 45_000 ? "…(older log lines truncated to fit)…\n" + String(tail.suffix(45_000)) : tail
    }

    private static func issueURL(header: String) -> URL {
        let fallback = URL(string: "https://github.com/Parachord/parachord-mobile/issues/new")!
        let body = """
        ## What happened?
        <!-- Describe the problem: what you tapped, what you expected, what happened. -->

        ## Diagnostics
        <!-- Your full logs are on the clipboard — long-press below and Paste. -->

        <details><summary>Environment</summary>

        ```
        \(header)
        ```
        </details>
        """
        var comps = URLComponents(string: "https://github.com/Parachord/parachord-mobile/issues/new")
        comps?.queryItems = [
            URLQueryItem(name: "labels", value: "bug"),
            URLQueryItem(name: "title", value: "Bug report — Parachord (iOS)"),
            URLQueryItem(name: "body", value: body),
        ]
        return comps?.url ?? fallback
    }
}

private struct AboutTab: View {
    @State private var reportLink: ReportLink?
    @State private var collecting = false
    private let container = IosContainer.companion.shared

    var body: some View {
        VStack(spacing: 12) {
            Image("ParachordWordmark").renderingMode(.template).resizable().scaledToFit()
                .frame(height: 30).foregroundStyle(PC.fg1).padding(.top, 32)
            Text("A modern multi-source music player inspired by Tomahawk.")
                .font(.system(size: 14)).foregroundStyle(PC.fg2).multilineTextAlignment(.center).padding(.horizontal, 40)
            Divider().frame(width: 64).padding(.vertical, 6)
            Text("OPEN SOURCE SOFTWARE").font(.system(size: 11, weight: .semibold)).tracking(1.2).foregroundStyle(PC.fg3)
            Text("Built with Kotlin Multiplatform, SwiftUI, and JavaScriptCore.")
                .font(.system(size: 13)).foregroundStyle(PC.fg2).multilineTextAlignment(.center).padding(.horizontal, 40)
            Link("View on GitHub →", destination: URL(string: "https://github.com/Parachord/parachord-mobile")!)
                .font(.system(size: 13)).foregroundStyle(PC.accent)

            Divider().frame(width: 64).padding(.vertical, 6)

            // Report a bug with logs — copies the app's own logs to the clipboard
            // and opens a prefilled GitHub issue to paste them into, so reporters
            // don't need Xcode/Console (#327 follow-up). No tokens are included.
            Button {
                guard !collecting else { return }
                collecting = true
                Task {
                    let link = await IosDiagnostics.prepareReport(container: container)
                    collecting = false
                    reportLink = link
                }
            } label: {
                HStack(spacing: 6) {
                    if collecting { ProgressView().controlSize(.mini) } else { Image(systemName: "ladybug") }
                    Text(collecting ? "Collecting…" : "Report a bug with logs")
                }
                .font(.system(size: 13, weight: .medium)).foregroundStyle(PC.accent)
            }
            Text("Copies your logs and opens a prefilled GitHub issue — just paste and describe the problem. No account tokens are included.")
                .font(.system(size: 11)).foregroundStyle(PC.fg3).multilineTextAlignment(.center).padding(.horizontal, 40)

            Text("© Jason Herskowitz · Licensed under the MIT License")
                .font(.system(size: 11)).foregroundStyle(PC.fg3).padding(.top, 4)
        }
        .frame(maxWidth: .infinity).padding(.bottom, 130)
        .sheet(item: $reportLink) { SafariView(url: $0.url) }
    }
}


// MARK: - A plug-in's own settings fields (#670, Android's PluginFieldsConfig)

/// The generic field editor for a plug-in that brings its own settings
/// (Subsonic's server URL, username and password): one field per
/// `settings.configurable` entry, Save, and Test connection. Passwords go to
/// the Keychain (shared `PluginUserConfig`); the plug-in's own `isConfigured`
/// decides whether it's set up.
/// A chat/generate meta-service's own on switch (#398, desktop's `config.enabled`):
/// the shared `PluginFields.aiServiceSwitchState`, read when the row appears.
/// Off while it says a key is missing, so the row explains what to do first.
private struct AiServiceSwitchRow: View {
    let service: PCService
    @Bindable var model: SettingsViewModel
    /// "Enable X" and what it brings (the sheet's shared `enableSwitchLabel` / `enableSwitchHint`).
    let label: String
    let hint: String
    @State private var state: PluginSwitchState?
    /// Bumped per read: an older read that settles late must not overwrite a newer one.
    @State private var read = 0

    var body: some View {
        // The row waits for its read (never a false "off"), and the read runs
        // whenever the saved fields change: `.task(id:)` fires on appear too.
        Group {
            if let shown = state {
                Toggle(isOn: Binding(
                    get: { shown.checked },
                    set: { on in
                        // The row shows what the config holds once the write lands,
                        // read again here: a refused write must not leave it on.
                        Task { @MainActor in
                            await model.setPluginAiEnabled(service.id, on)
                            await reload()
                        }
                    }
                )) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(label).font(.system(size: 16))
                        Text(shown.hint.isEmpty ? hint : shown.hint)
                            .font(.system(size: 12)).foregroundStyle(.secondary)
                    }
                }
                .tint(PC.accent)
                .disabled(shown.disabled)
            }
        }
        .task(id: model.pluginFieldFingerprint(service.id)) { await reload() }
    }

    /// One read, dropped if a newer one started (cancelling this Task doesn't
    /// cancel the Kotlin suspend behind it).
    private func reload() async {
        read += 1
        let mine = read
        let answer = await model.loadPluginAiSwitch(service.id)
        if mine == read { state = answer }
    }
}

private struct PluginFieldsSection: View {
    let service: PCService
    @Bindable var model: SettingsViewModel
    @State private var drafts: [String: String] = [:]
    @State private var shown: Set<String> = []
    /// A `dynamic-select` model list read from the plug-in (#398).
    @State private var fetchedModels: [IosPluginOption] = []
    @State private var loadingModels = false

    /// The field a `dynamic-select` model list belongs to (customllm's model),
    /// decided by the manifest (shared `PluginFields.modelField`).
    private var modelField: IosPluginField? {
        model.fields(service.id).first { $0.model }
    }

    /// A field's choices: the plug-in's live model list, else its own
    /// `fallbackOptions`, else a `select`'s options (shared precedence).
    private func options(_ field: IosPluginField) -> [IosPluginOption] {
        guard field.key == modelField?.key else { return field.options }
        return fetchedModels.isEmpty ? field.fallbackOptions : fetchedModels
    }


    var body: some View {
        let fields = model.fields(service.id)
        let configured = model.pluginConfigured[service.id] == true
        Section {
            ForEach(fields, id: \.key) { field in
                let choices = options(field)
                VStack(alignment: .leading, spacing: 4) {
                    Text(field.label).font(.system(size: 13)).foregroundStyle(PC.fg2)
                    if field.choice {
                        // The value has to be one the plug-in offers: a picker
                        // (desktop's Select). A saved id the list no longer
                        // carries stays selectable, so nothing silently changes.
                        Picker(field.label, selection: binding(field.key)) {
                            if !choices.contains(where: { $0.value == (drafts[field.key] ?? "") }) {
                                Text(drafts[field.key] ?? "").tag(drafts[field.key] ?? "")
                            }
                            ForEach(choices, id: \.value) { option in
                                Text(option.label).tag(option.value)
                            }
                        }
                        .labelsHidden()
                        .disabled(loadingModels || choices.isEmpty)
                    } else {
                        HStack {
                            if field.secret && !shown.contains(field.key) {
                                SecureField(field.placeholder, text: binding(field.key))
                            } else {
                                TextField(field.placeholder, text: binding(field.key))
                                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                                    .keyboardType(field.number ? .numberPad : .default)
                            }
                            if field.secret {
                                Button(shown.contains(field.key) ? "Hide" : "Show") {
                                    if shown.contains(field.key) { shown.remove(field.key) } else { shown.insert(field.key) }
                                }
                                .font(.system(size: 13)).buttonStyle(.plain).foregroundStyle(PC.accent)
                            }
                            // A free-text model id whose endpoint lists models: the
                            // list as suggestions, an id it doesn't list still saves.
                            if field.key == modelField?.key && !choices.isEmpty {
                                Menu {
                                    ForEach(choices, id: \.value) { option in
                                        Button(option.label) { drafts[field.key] = option.value }
                                    }
                                } label: {
                                    Image(systemName: "chevron.up.chevron.down")
                                        .font(.system(size: 12)).foregroundStyle(PC.accent)
                                }
                            }
                        }
                    }
                    // Its list is the plug-in's to give: ask again (desktop's Refresh models).
                    if field.key == modelField?.key {
                        HStack {
                            Text(loadingModels ? "Reading the model list…"
                                 : (choices.isEmpty ? "No model list from the plugin" : "Models from the plugin"))
                                .font(.system(size: 12)).foregroundStyle(PC.fg3)
                            Spacer()
                            Button("Refresh models") { loadModels() }
                                .font(.system(size: 13)).buttonStyle(.plain)
                                .foregroundStyle(PC.accent).disabled(loadingModels)
                        }
                    }
                    if !field.hint.isEmpty {
                        Text(field.hint).font(.system(size: 12)).foregroundStyle(PC.fg3)
                    }
                }
            }
            // Save's feedback (desktop's "Credentials saved"): shown once the
            // plug-in's own `isConfigured` says it's set up.
            if configured {
                HStack(spacing: 6) {
                    PCIcon(icon: .check, size: 14, tint: PC.success)
                    Text(PluginUserConfigKt.CREDENTIALS_SAVED).font(.system(size: 12)).foregroundStyle(PC.textSuccess)
                }
                .accessibilityElement(children: .combine)
            }
            Button("Save") {
                // A changed endpoint, dialect or key changes what the server can
                // serve, so its models are read again — AFTER the save lands, or
                // the list would come from the old address (desktop's refetch, #398).
                let values = drafts
                let before = model.pluginFieldValues[service.id] ?? [:]
                let refetch = model.pluginSavesRefetchModels(service.id, before: before, saved: values)
                Task { @MainActor in
                    await model.savePluginFieldsAwait(service.id, values)
                    if refetch { loadModels() }
                }
            }
                .foregroundStyle(PC.accent)
            Button {
                model.testConnection(service.id)
            } label: {
                if model.connectionTesting.contains(service.id) {
                    HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Testing…") }
                } else {
                    Text("Test connection")
                }
            }
            .disabled(!configured || model.connectionTesting.contains(service.id))
            if let test = model.connectionTests[service.id] {
                Text(test.message).font(.system(size: 13))
                    .foregroundStyle(test.ok ? PC.success : PC.error)
            }
        } header: {
            Text("Settings")
        } footer: {
            if model.needsSetup(service.id) && model.pluginConfigured[service.id] == false {
                Text("Set up \(service.name) to use it: every field above is needed before it can resolve or play.")
            }
        }
        .onAppear {
            model.loadPluginFields(service.id)
            drafts = model.pluginFieldValues[service.id] ?? [:]
            if modelField != nil { loadModels() }
        }
        .onChange(of: model.pluginFieldValues[service.id] ?? [:]) { _, saved in drafts = saved }
    }

    private func loadModels() {
        guard modelField != nil else { return }
        loadingModels = true
        Task { @MainActor in
            fetchedModels = await model.pluginModelOptions(service.id, values: drafts)
            loadingModels = false
        }
    }

    private func binding(_ key: String) -> Binding<String> {
        Binding(get: { drafts[key] ?? "" }, set: { drafts[key] = $0 })
    }
}

/// The Playlists section's state (#872), held by `PluginConfigSheet` rather than
/// the section: a `Form` tears down a row's views when it scrolls off screen
/// (dismissing the import question hands focus back to a field at the top, which
/// scrolls the section away), and `@State` there would lose the open question
/// and its link, so the answer imported nothing. The question carries its link,
/// so the answer never reads state that may be gone.
@MainActor @Observable
final class PluginPlaylistsModel {
    struct Pending: Identifiable {
        let id = UUID()
        let url: String
        let question: IosImportQuestion
    }
    var state: IosPluginPlaylists?
    var importing: String?
    var pending: Pending?
    var message: String?
    private var readFor: String?
    private var container: IosContainer { IosContainer.companion.shared }

    /// Reads once per plug-in; a later appearance of the section (scrolling back) keeps what's shown.
    func readIfNeeded(_ id: String) async {
        guard readFor != id else { return }
        readFor = id
        await read(id)
    }

    func read(_ id: String) async {
        state = nil
        state = (try? await container.pluginPlaylists(id: id)) ?? IosPluginPlaylists(failed: true, rows: [])
    }

    func start(_ url: String) {
        guard importing == nil else { return }
        // The answer mustn't depend on a text field's focus: drop the keyboard first.
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        importing = url
        Task {
            let q = try? await container.playlistImportQuestion(url: url, confirmsExternalLink: false)
            if let q {
                importing = nil
                pending = Pending(url: url, question: q)
            } else {
                await run(url, keepUpdated: -1)
            }
        }
    }

    func answer(_ p: Pending, keepUpdated: Int32) {
        pending = nil
        importing = p.url
        Task { await run(p.url, keepUpdated: keepUpdated) }
    }

    private func run(_ url: String, keepUpdated: Int32) async {
        let outcome = try? await container.importPlaylistLink(url: url, keepUpdated: keepUpdated)
        importing = nil
        if let failure = outcome?.failure {
            message = failure
        } else if outcome == nil {
            message = PlaylistUpdateCopy.shared.IMPORT_FAILED
        } else if let shown = state, let marked = try? await container.pluginPlaylistsWithMarks(shown: shown) {
            // Mark the rows again without asking the server (shared `withImportedMarks`),
            // so a list on screen is never replaced by a failed read.
            state = marked
        }
    }
}

/// A server's playlists in its sheet (#872, desktop's `PluginPlaylists`): read
/// when the section first shows, a failure says so with Try again, and each row's
/// Import runs the app's link import (the shared question, kept updated or a
/// snapshot, then the import). The question is asked here: the app's own
/// import alert sits under Settings and can't show over it. Its state lives in
/// [PluginPlaylistsModel], owned by the sheet.
private struct PluginPlaylistsSection: View {
    let service: PCService
    @Bindable var model: PluginPlaylistsModel
    private let copy = PluginPlaylistsCopy.shared

    var body: some View {
        Section {
            Text(copy.hint(name: service.name)).font(.system(size: 12)).foregroundStyle(.secondary)
            if let state = model.state {
                if state.failed {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(copy.failedTitle(name: service.name)).font(.system(size: 14))
                            Text(copy.failedHint(name: service.name)).font(.system(size: 12)).foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 0)
                        Button(copy.TRY_AGAIN) { Task { await model.read(service.id) } }.buttonStyle(.bordered)
                    }
                } else if state.rows.isEmpty {
                    Text(copy.empty(name: service.name)).font(.system(size: 12)).foregroundStyle(.secondary)
                } else {
                    ForEach(state.rows, id: \.url) { row in playlistRow(row) }
                }
            } else {
                ForEach(0..<3, id: \.self) { _ in
                    HStack {
                        VStack(alignment: .leading, spacing: 6) {
                            RoundedRectangle(cornerRadius: 4).fill(PC.placeholder).frame(width: 140, height: 13)
                            RoundedRectangle(cornerRadius: 4).fill(PC.placeholder).frame(width: 70, height: 12)
                        }
                        Spacer()
                        RoundedRectangle(cornerRadius: 6).fill(PC.placeholder).frame(width: 64, height: 28)
                    }
                    .accessibilityHidden(true)
                }
            }
        } header: {
            Text(copy.SECTION)
        }
        .task { await model.readIfNeeded(service.id) }
    }

    private func playlistRow(_ row: IosPluginPlaylistRow) -> some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(row.title).font(.system(size: 14))
                if let hint = row.hint { Text(hint).font(.system(size: 12)).foregroundStyle(.secondary) }
            }
            Spacer(minLength: 0)
            if model.importing == row.url {
                ProgressView().controlSize(.small)
            } else {
                Button(row.imported ? copy.IMPORTED : copy.IMPORT) { model.start(row.url) }
                    .buttonStyle(.bordered)
                    .disabled(row.imported || model.importing != nil)
                    .accessibilityLabel(row.imported ? copy.importedLabel(title: row.title) : copy.importLabel(title: row.title))
            }
        }
    }
}

/// The import question and the import's message for [PluginPlaylistsModel],
/// attached to the sheet's `Form` (never recycled), not to the section.
private struct PluginPlaylistsAlerts: ViewModifier {
    @Bindable var model: PluginPlaylistsModel
    private let copy = PluginPlaylistsCopy.shared

    func body(content: Content) -> some View {
        content
            .alert(
                model.pending?.question.title ?? "",
                isPresented: Binding(get: { model.pending != nil }, set: { if !$0 { model.pending = nil } }),
                presenting: model.pending
            ) { p in
                let q = p.question
                if q.options.isEmpty {
                    Button(q.confirmLabel) { model.answer(p, keepUpdated: -1) }
                } else {
                    ForEach(q.options, id: \.label) { option in
                        Button(option.label) { model.answer(p, keepUpdated: option.keepsUpdated ? 1 : 0) }
                    }
                }
                Button(q.cancelLabel, role: .cancel) { model.pending = nil }
            } message: { p in
                Text(([p.question.blurb] + p.question.options.map { "\($0.label): \($0.hint)" }).joined(separator: "\n\n"))
            }
            .alert(copy.SECTION, isPresented: Binding(get: { model.message != nil }, set: { if !$0 { model.message = nil } })) {
                Button("OK") { model.message = nil }
            } message: { Text(model.message ?? "") }
    }
}
