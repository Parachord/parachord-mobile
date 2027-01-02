# iOS App — Agent Guide

Gotchas and patterns for working on the SwiftUI iOS app (`iosApp/`) that
sits on top of the KMP `shared/` module. The root `CLAUDE.md` (and its domain guides under `docs/agents/`) covers
Android + the shared module; **this file is iOS-only**. Read it before
touching anything under `iosApp/` or `shared/src/iosMain/`.

The hard-won rules below each cost at least one failed build or a
shipped bug. Don't relearn them.

---

## Core principle: research before you build — NEVER guess

**Before implementing or restyling ANY screen, component, or behavior, do
the research first. Do not guess, approximate, or infer from memory.** This
rule exists because guessing has repeatedly shipped iOS screens that looked
nothing like the design and behaved unlike the other platforms — then had to
be torn out and rebuilt. Half-built approximations are worse than nothing.

For every UI/UX or behavior task, in this order:

0. **Read the design system.** `docs/DESIGN_SYSTEM.md` holds the rules both
   apps follow (tokens, the fill accent, service and page colours, scales,
   desktop's icons and logos, section titles, filter chips, cards, copy),
   translated from desktop's. Icons are desktop's (`PCIcon`, `PCServiceLogo`,
   from the shared `AppIcon` / `ServiceLogos`), not SF Symbols,
   except the system actions the design system lists (back, share, more, close, search).
   Every track list draws `PCTrackRow` (#760: desktop's columns, the icons then
   the duration last, the rules in the shared `TrackRowRules`); the row takes its
   own tap (`onTap`) rather than sitting in a `Button`, so each source icon's
   button gets its tap. Never build a track row in a screen.
   Every album or playlist card draws `PCAlbumCard` / `PCPlaylistCard` (the shared
   `CardSpec`: the card box, art at radius 8, the pill, rank and badges), and a
   loading card `PCCardSkeleton`; in a grid pass `width: nil`, and leave `onOpen`
   nil when a `NavigationLink` or `Button` takes the tap. Never build a card in a screen.
   A page with a hero (Home, Collection, Playlists, History, Recommendations,
   Pop of the Tops, Fresh Drops, Critical Darlings, Concerts, Search) draws `PCPageHero`
   (the shared `PageHero`: its sizes, line and pattern) in place of `PCTopBar`.
   Every artist card draws `PCArtistCard` (a photo, else the shared `ArtistPattern`
   through `PCArtistPatternArt`) and its skeleton `PCArtistCardSkeleton`. A friend's
   avatar is `PCFriendAvatar` and a listener `PCListenerCard` (the shared `FriendAvatarSpec`).
   **One component per job (#761):** each of these exists once, and the table of
   names for both apps is `docs/DESIGN_SYSTEM.md` → Components; never build one in a screen.
   A status pill (a playlist's services, Hosted, Local, Connected with its check) is `PCBadge` (the shared `BadgeSpec`,
   a service's colour from `ResolverColor.solid`); never a coloured `Text` on a rounded rectangle.
   Where it and the handoff below disagree, the design system wins: desktop
   changed after the handoff was drawn (November 2026).
1. **Read the design files.** The Claude Design handoff lives at
   `docs/design/parachord-ios/project/` — `screens.jsx`, `morescreens.jsx`,
   `nowplaying.jsx`, `app.jsx`, and `styles.css`. Find the actual component
   (search for its function / CSS classes) and read the real structure,
   measurements, gradients, tabs, grids, badges — don't infer them.
2. **Read how the OTHER platforms do it.** Android is the source of truth
   (root `CLAUDE.md`: "Always match the desktop app's approach"). Find the
   Android screen (`app/src/main/java/.../ui/screens/...`) and the shared
   logic (`shared/src/commonMain/...`). Read the real component
   (`ResolverIcon.kt`, the screen's `*Screen.kt` + `*ViewModel.kt`, the repo).
3. **Resolve conflicts explicitly: Android wins.** When the design and
   Android disagree (e.g. a grid in the design vs. a list on Android),
   **Android wins** — match Android's structure, use the design for visual
   polish where they agree. State the conflict and the choice; don't silently
   pick one.
4. **Only then implement.** Match the spec you just read, not an approximation
   of it. Verify on-device against the design/Android (screenshot).

**When debugging "it doesn't work", apply the same discipline (and the
`systematic-debugging` skill): trace the real code path and read the wire/
log evidence BEFORE theorizing a cause.** This session burned hours theorizing
a Last.fm deserialization bug that was actually a dropped-query-param (the wire
response said `error 6` the whole time), and asserting the resolver badges
"don't play" was a code bug when the path was correct and the cause was
environmental (simulator can't play Apple Music; Spotify not connected).
Read the source-of-truth first — design file, other-platform code, actual
log/wire output — then act.

---

## Build / run / screenshot workflow

**Build (headless):**
```bash
xcodebuild build \
  -project /Users/jherskowitz/Development/parachord/parachord-android/iosApp/Parachord.xcodeproj \
  -scheme Parachord \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro,OS=26.5' \
  -derivedDataPath /Users/jherskowitz/Development/parachord/parachord-android/iosApp/build
```

- **Always use the ABSOLUTE `-project` path.** The Bash tool's cwd does
  NOT reliably persist between calls — a bare `cd iosApp && xcodebuild`
  fails with "no such file or directory" on the next call. Pass absolute
  paths to `-project` and `-derivedDataPath` every time.
- **Installed simulator runtime is iOS 26.5.** Devices that exist on it:
  `iPhone 17 Pro`, `iPad (A16)` (+ the rest of the 17 / Air / iPad M4–M5
  line). The iPhone 16 / iPad-10th-gen entries are iOS 18.3.1 — Xcode 26
  rejects those as incompatible with the 26.x SDK. Match `OS=26.5` and a
  26.5 device or the build errors with "Unable to find a destination".
- The "Run gradle :shared:embedAndSignAppleFrameworkForXcode" build
  phase rebuilds `Shared.framework` from KMP source on EVERY Xcode build
  (it's `alwaysOutOfDate = 1`). Edits to `shared/src/iosMain` are picked
  up automatically — no separate gradle step needed before xcodebuild.

**Install + launch:**
```bash
xcrun simctl terminate "iPhone 17 Pro" com.parachord.ios 2>/dev/null
xcrun simctl install  "iPhone 17 Pro" .../build/Build/Products/Debug-iphonesimulator/Parachord.app
xcrun simctl launch   "iPhone 17 Pro" com.parachord.ios
```
Terminate BEFORE install — a running process keeps the old binary.

**Screenshots:**
```bash
xcrun simctl io "iPhone 17 Pro" screenshot /tmp/shot.png
sips -Z 1400 /tmp/shot.png --out /tmp/shot-small.png   # REQUIRED
```
The Read tool **rejects images larger than ~2000px** (a full iPad/iPhone
screenshot is 1640×2360+ and comes back "media removed — rejected by
API"). Always `sips -Z 1400` (or smaller) before reading a simulator
screenshot.

**simctl CANNOT drive the UI** — no taps, no typing into `.searchable`
or `TextField`. To verify a screen that needs input (search results, a
started queue), add a TEMPORARY `.task { /* auto-seed */ }` that fires
the action on appear, screenshot, then **remove it before committing**.
Every such seed in this session was removed in the same commit.

---

## Adding a Swift file to the Xcode project

`Parachord.xcodeproj/project.pbxproj` is hand-maintained (no Xcode GUI in
the loop). A new `Foo.swift` needs **FOUR** entries, all using the stable
`AA00…00XX` hex-ID convention:

1. **PBXBuildFile** — `AA…0026 /* Foo.swift in Sources */ = {isa = PBXBuildFile; fileRef = AA…0016 /* Foo.swift */; };`
2. **PBXFileReference** — `AA…0016 /* Foo.swift */ = {isa = PBXFileReference; lastKnownFileType = sourcecode.swift; path = Foo.swift; sourceTree = "<group>"; };`
3. **PBXGroup children** — add `AA…0016 /* Foo.swift */,` to the `Parachord` group
4. **PBXSourcesBuildPhase files** — add `AA…0026 /* Foo.swift in Sources */,`

> **The #1 entry (PBXBuildFile) is the one that keeps getting missed.**
> A `perl -0pi -e` substitution against the PBXBuildFile line repeatedly
> fails to match (the `= {isa = PBXBuildFile; …}` + `/* */` escaping is
> fiddly). **Use the Edit tool for the PBXBuildFile entry**, or just
> verify afterward:
>
> ```bash
> grep -c "Foo.swift" Parachord.xcodeproj/project.pbxproj   # MUST be 4
> ```
>
> If it returns **3**, the PBXBuildFile entry is missing and the build
> fails with `cannot find 'Foo' in scope`. (The build-file line contains
> the name twice but grep counts lines: build-file=1, file-ref=1,
> group=1, sources=1 → 4 lines.)

Then add the screen as a tab in `RootView.swift` with a `.tag(n)`.

**Adding a whole TARGET (extension / app), not just a file → use the `xcodeproj`
Ruby gem, NOT hand-edits.** A new target means target + buildConfigList + container
proxy + dependency + an embed copy-files phase — far too error-prone to hand-wire.
`gem install --user-install xcodeproj` (no sudo), then a small Ruby script:
`Xcodeproj::Project.open('Parachord.xcodeproj')` → `proj.new_target(:app_extension,
'ShareExtension', :ios, '17.0', proj.products_group, :swift)` → set build settings →
`app.add_dependency(ext)` → a copy-files phase with `symbol_dst_subfolder_spec =
:plug_ins` embedding `ext.product_reference` → `proj.save`. The save **regenerates
the whole pbxproj in canonical format** (existing `AA00…` ids preserved, new objects
get real UUIDs) — a big but functionally-identical diff that builds fine. This is how
the Share Extension (#17) was added.

**Build settings already wired** (don't re-add): `OTHER_LDFLAGS` has
`-framework Shared` + `-lsqlite3` (SQLDelight's native driver needs
libsqlite3); `FRAMEWORK_SEARCH_PATHS` has `$(BUILT_PRODUCTS_DIR)`;
`INFOPLIST_KEY_UIBackgroundModes = audio` (background audio); Info.plist
is synthesized from `INFOPLIST_KEY_*` (`GENERATE_INFOPLIST_FILE = YES`,
no plist file in the tree).

---

## KMP → Swift bridging gotchas

These all compile-fail or mis-render at the Swift boundary.

- **NEVER name a Swift-facing Kotlin model property `description`.** It
  collides with ObjC's `NSObject.description` (which returns the
  data-class `toString()`), so `entry.description` renders
  `IosWeeklyEntry(id=…, title=…)` in the UI instead of the field. Use
  `summary` / `blurb` / `text`. (Shipped this bug once on the old Discover
  screen, since removed — caught only because real data exposed it.) Same applies to
  `hash`, `debugDescription` — avoid NSObject member names.
- **Primitive `Double` / `Int` / `Bool` bridge DIRECTLY.** No
  `.doubleValue` / `.intValue` / `.boolValue`. Calling `.doubleValue` on
  a bridged Swift `Double` is a compile error. (Only `KotlinInt?`-style
  *boxed optionals* from generics need `.intValue`.)
- **Top-level Kotlin functions** → `<FileName>Kt.func(...)`.
  `scoreConfidence` in `ResolverModels.kt` is `ResolverModelsKt.scoreConfidence`.
- **Companion constants** → `Type.companion.CONST`.
  `ResolverScoring.companion.MIN_CONFIDENCE_THRESHOLD`.
- **Big initializers overwhelm Swift's type-checker inside closures.**
  The ~19-param `Track(...)` initializer inside a `.map { }` triggers
  "unable to type-check this expression in reasonable time". Extract to a
  standalone `func makeX(...) -> Track` with an explicit return type.
- **Flatten nested response types to plain DTOs.** `MbArtistSearchResponse`
  / `List<MbArtist>` with nested `artist-credit` / `release-group`
  structs bridge awkwardly. Project them to flat `data class`
  `IosSearchArtist` / `IosSearchRelease` in `IosContainer` and return
  those to Swift.
- **suspend funcs** → Swift `async throws`; call from `Task { }`.
- **Every suspend function Swift calls needs `@Throws(Throwable::class)`.**
  Without it, Kotlin/Native turns only a `CancellationException` into a
  Swift error; any other exception aborts the app (SIGABRT in
  `Kotlin_ObjCExport_ExceptionAsNSError` → `terminateWithUnhandledException`),
  and Swift's `try` / `try?` never sees it. An Amazon Music playlist import
  crashed the app this way (#792). The Swift signature is `async throws`
  either way, so adding it changes no call site. Every public suspend
  function in `shared/src/iosMain` carries it, as do the commonMain ones
  Swift calls directly (`SettingsStore`, `QueuePersistenceStore`, some
  `SpotifyClient` / `ListenBrainzClient` methods, `BackgroundResolveSweep.next`).
  `SwiftSuspendThrowsTest` (`shared/src/androidUnitTest`, run by
  `:shared:testDebugUnitTest`) fails on a new iosMain suspend function
  without it, and on a Swift `try await x.name(` whose name is only a
  commonMain suspend function without it (matched by name; Swift's own
  functions with a colliding name go in its `SWIFT_NAMES`). A function
  that must never fail still gets the annotation and catches inside
  (rethrowing `CancellationException`), as `saveServicePlaylist` does.
- **Collecting a `Flow` from Swift**: Swift can't `collect` a suspend
  Flow. Use `FlowWatcher` (in `IosContainer.kt`) — it launches the
  collection on a scope and forwards each emission to a Swift `(Any?) ->
  Void`. Emissions erase to `Any?`; cast in the closure
  (`value as? String`). Store the returned `Cancellable` and call
  `.cancel()` in `onDisappear`.

---

## SwiftUI ↔ shared architecture pattern

Every screen follows the same shape — don't reinvent it:

1. **`IosContainer`** (`shared/src/iosMain/.../ios/IosContainer.kt`) — a
   hand-rolled DI singleton (`IosContainer.companion.shared`). Hosts the
   production Ktor `HttpClient` (User-Agent injected, shared plugins;
   auth via no-op stubs until OAuth lands), the API clients, repositories,
   and `SettingsStore`. Add a new dependency as a `val x by lazy { … }`.
   The full Koin graph is deliberately NOT used yet — this stays a
   hand-rolled container until the auth module needs wiring.
2. **Flat DTO methods on the container** for anything with nested or
   generic return types.
3. **`@MainActor @Observable` ViewModel** (Swift) — holds the shared
   service, subscribes to its Flows via `FlowWatcher` republishing as
   `@Observable` state, writes through suspend setters from
   `Task { }`.
4. **SwiftUI view** binds the VM; **register in pbxproj (4 entries)** +
   add a `.tag()`-ed tab in `RootView.swift`.

`AppPlayback` (in `NowPlayingView.swift`) is the single app-wide playback
engine — one `IosAVPlayer` + one shared `QueuePlaybackCoordinator`,
created by `AppBootstrap` (below), shared by the Now Playing tab and the
mini player.

**Playback starts from `AppBootstrap.shared.start()`, not from a view.**
CarPlay can launch the app with the phone locked and no phone window scene,
so `AppBootstrap.swift` holds everything playback needs, in order: the `.axe`
plugin host (NativeBridge installer, then `loadPluginsAndList`),
`ResolverPrefs`, `AppPlayback.shared`, the Spinoff / Listen Along / chat playback binds, the
paused queue restore, and the current track's re-resolve on every track
change (its artwork). `start()` is idempotent: concurrent and later callers
await the same run, and it logs `APP_BOOTSTRAP started` once per launch.
The restore applies the saved queue only if nothing has played yet
(`QueueRestorePolicy`, shared with Android, checked after it read storage):
a CarPlay tap waits for the bootstrap, but a deep link or a phone tap doesn't,
and the old queue used to land on top of it (`QUEUE restore skipped` in the log).
A `parachord://` play link counts as asked for when it arrives, before its
search (`RootView.handleDeepLink` → `noteLinkPlayRequested`, shared
`DeepLinkAction.startsPlayback`, #604), and an empty queue isn't saved over the
last session's until this run has had one (`QueueRestorePolicy.shouldSave`).
`RootGate` (behind the splash) and `ContentView` both call it; the phone's
views keep only UI-session work (friends, collection sync, hosted-playlist
polling, banners, sheets). Don't move playback start-up back into a view.

The Dev tab keeps its OWN separate smoke-test player on purpose; it retires
with the Dev tab.

### Error and empty states — show what Android shows

A repository's `Resource.Error` carries the user-facing message (the same text
Android shows). **The iOS bridge must never drop it.** It used to: the
container's flows kept only `Resource.Success`, so a failed load left a screen
spinning forever or showing a misleading empty state ("Set your Last.fm
username" for every History failure).

- **Flows** (`criticsPicksFlow`, `freshDropsFlow`, `concertsFlow`) go
  through `forDisplay()`: each list
  as it lands, and the `Resource.Error` itself (Swift: `v as? ResourceError`,
  `.message`) when the load failed with nothing to show.
- **Suspend loaders** (`loadTop*`, `loadRecentTracks`, `getFriendTop*`,
  `getFriendRecentTracks`, `getArtistEvents`) are `@Throws` and throw
  `IosLoadException` with the repository's message; Swift reads it with
  `pcLoadErrorMessage(error)` (nil for any other error). The 24 h top-list cache
  still answers when a refresh fails.
- **Both follow the shared `keepDataOnError` rule** (`model/Resource.kt`,
  Android's view models use it too): a failed refresh never replaces a list
  that's on screen; the error shows only when there's nothing to show.
- **Words come from the shared `UiMessages`** (`shared/.../ui/UiMessages.kt`):
  empty states, "Try again" / "Retry", "Album not found", the MusicBrainz
  throttle line, the playlist-delete warning, the ListenBrainz invalid-token
  message. Android reads the same constants, so change a message there, once.
  A playback message lives beside its rule (`APPLE_MUSIC_SIGN_IN_MESSAGE`,
  `PLAY_START_FAILED_MESSAGE` in `PlayFailure.kt`).
- **Views:** `PCErrorState` and `PCEmptyState` in `Theme.swift`, desktop's
  `states.js` drawn from the shared `StateSpec` (Android's `ErrorState` /
  `EmptyState`): an icon in a soft circle, the message as the title, an
  optional hint as the body, and actions (`PCStateAction`, the first filled).
  An empty state's icon is an `AppIcon` (Music by default); an error's is the
  warning in the danger colour, with "Try again". Try again on a curated screen
  calls `load(force: true)` (Concerts: `retry()`), which starts over even inside
  `RevalidatingWatch`'s interval.

Where iOS shows these: Fresh Drops, Critical
Darlings, Concerts (the repository's message with Try again, as Android), History
and a friend's profile (per tab: `couldntReach(service)` with Try again on every tab, as Android),
an artist's On Tour tab, Album ("Album not found"), Search (the MusicBrainz
throttle line instead of "No results"), Home's Pop of the Tops half
("Couldn’t load Pop of the Tops" with Try again, rather than the provider's message),
a Home tap whose tracks couldn't load ("Could not load <name>", from the shared
`HomeQueues`), Settings (an invalid ListenBrainz token is refused, not saved), Sync
now (the run's notices after a successful sync), deleting a playlist Apple
Music can't delete (a banner; the playlists list and the playlist screen use
the same `DeletePlaylistSheet`, which also deletes the copies on the services
the playlist syncs with, each a toggle, as Android deletes with sync), DJ chat with no AI key ("No AI providers
configured"), and a track only Apple Music could play while the app may not use
Apple Music (the sign-in message, an "Open Settings" action, stops on the track).

**The Recommendations page draws the shared page, nothing else.**
`RecommendationsScreen.swift` watches its session's page
(`IosRecommendationsSession.watch()`: `IosRecPage`, the blocks already in
`recommendationPageLayout`'s order, the same Android draws) and shows its states
(loading, not configured, failed, empty) from `status`, with `RecommendationCopy`'s
words. A song's tap builds its queue then (`session.songQueue`) and its menu
reads the one track (`session.songTrack`), both under the session's filter.
Other taps go to the container (`recommendationsWeeklyQueue`,
`recommendationsServicePlaylist`, `recommendationsListenerPlay`,
`followListener`, the shared `albumQueue`), messages show as the coordinator's
`notice`, and the Connect buttons open Settings on the plugin's sheet through
the `pcOpenPluginSettings` environment action (`SettingsView(initialService:)`).
Card text on a filled surface uses `PC.onAccent`, and every word comes from
`RecommendationCopy` or `UiMessages`. The bridge is `IosRecommendationsPage.kt` (flat DTOs: `IosRecPage` and its
blocks, rows, cards and listeners, so no Kotlin sealed type reaches Swift). No
rules live in Swift: which rows show under the filter, the previews, See all /
Show less, the skeletons and the states are `RecommendationPageView.kt` and
`recommendationPageLayout`; an open row's grid uses the shared
`recommendationGridColumns`. Add a rule there and draw it.

**The page keeps its place.** While the user is at the top, it stays pinned
there as blocks arrive (`RecScrollTopKey` tracks the offset; the first block is
scrolled to again when the blocks' keys, the shared `RecommendationPageBlock.key`,
change), so a late row doesn't push the content down; Android's page does the
same. The session (the picked source filter, the open rows) belongs to the
screen: `RecommendationsModel` makes its own `IosRecommendationsSession`
(`IosContainer.makeRecommendationsSession()`), so a new screen starts at All with
every row closed, back from a pushed screen it comes back as it was, a second
Recommendations screen (from Now Playing's "Playing from") doesn't touch the
first one's, and pull-to-refresh and Try again reload without resetting it.

**A recommended playlist opens in `ServicePlaylistView`** (`PCRoute.servicePlaylist`,
Android's `ServicePlaylistScreen`): "Recommended by <service>", Play, and Save,
which calls `IosContainer.saveServicePlaylist(url, name, coverArt)` (the shared
`ServicePlaylistSaver`, #865): kept updated from its link, with the card's cover,
under the shared `recommendedPlaylistKey`, so a second Save opens the first copy.
The card's long-press menu offers the same save as **Save to Playlists**, first,
without opening the view; its notice has an Open action (`parachord://playlist/<id>`,
which `navPlaylist` opens as the saved playlist when one has that id, else as a
weekly playlist). It never throws: a failure comes back with its message, while a
double tap while saving is ignored. Its header shows the card's cover, else the lookup's own
(`IosRecQueueResult.cover`), else a 2x2 mosaic: Home's tile mosaic for that link
(`IosContainer.servicePlaylistMixMosaic`), then Home's rule over the loaded tracks
(`servicePlaylistMosaic`, shared `ServicePlaylistArt.kt`), as
Android's. Now Playing's "Playing from" returns to it through `pcRouteForContext`
(`playbackContextDestination`). A Listener who isn't a saved friend opens as an
unsaved profile, and `FriendProfileScreen`'s Follow calls `followProfile`.

**Keychain items must be readable after first unlock.** A CarPlay launch can
happen with the phone locked, and iOS's default accessibility
(`kSecAttrAccessibleWhenUnlocked`) hides the sign-in tokens then.
`IosSecureTokenStore` therefore writes `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`
and migrates older items once (`keychain_accessibility_v2`); until the migration
is done, reads and writes go through a legacy instance, all under one lock.
Details in the class's KDoc.

---

## JavaScriptCore (.axe plugin host)

The runtime split: **Kotlin owns lifecycle, Swift owns polyfills.**

- **`IosJsRuntime`** (Kotlin) does init/evaluate/teardown + the exception
  handler. It exposes `nativeContext: JSContext?` for Swift.
- **Kotlin/Native's JSC bindings DON'T expose** `JSContext.setObject(_:forKeyedSubscript:)`
  or `JSValue.setValue(_:forProperty:)` — there's no Kotlin-visible way
  to attach a Kotlin lambda as a JS callable. Attach callables FROM SWIFT
  (`JsPolyfills` in `ContentView.swift`): `ctx.setObject(block, forKeyedSubscript: "name" as NSString)`
  where `block` is `@convention(block) (...) -> ...`.
- **`@convention(block)` closures fire synchronously on JS's evaluate
  thread.** `JSContext` is thread-bound to its creation thread (main).
  Any async work (URLSession) must `await MainActor.run { … }` before
  calling back into JS, and SwiftUI state mutations need `Task { @MainActor in … }`.
- **JSC has no `window`.** Browser-style polyfills (`window.fetch`,
  `window.storage`) must prepend
  `if (typeof window === 'undefined') { globalThis.window = globalThis; }`
  so `.axe` plugins ported from the Android WebView host work unmodified.
- **JSC has no `URL` or `URLSearchParams` either** (WebCore APIs, like
  `DOMParser`). `IosJsRuntime` installs a WHATWG-style polyfill
  (`JsUrlPolyfill`, tested in JSC by `JsUrlPolyfillTest`) before anything
  else runs. Without it a plug-in's `new URL(...)` threw, and a `try` around
  it read the page as "not a URL": every Amazon album lookup failed as "not
  reachable". `DOMParser` is still missing (Bandcamp's page lookups fail).
- Match Android's `bootstrap.html` Promise/Response shape byte-for-byte
  so plugins don't need per-platform forks.
- **The plug-in host (`this.host`) comes from `BOOTSTRAP_JS`'s `plugin-host-supplier`
  block**, the same text as Android's `bootstrap.html` (a test compares them):
  `IosJsRuntime` builds the loader with `new ResolverLoader({ host: window.__parachordHostSupplier })`,
  and `openExternal` and `saveConfig` are Swift callables on `NativeBridge` (`JsPolyfills`).
  `saveConfig` forwards to `IosContainer.pluginSaveConfig`, the shared
  `PluginConfigJsCalls` / `PluginConfigSaver` (#905): Plex keeps its sign-in that way. See
  `docs/agents/plugins-axe.md` → "The plug-in host contract".
- Storage polyfill enforces the same allowlist as Android
  (`parachord.*` / `plugin.*` key prefixes only).

### Resolving tracks via `.axe` on iOS (the iOS-is-.axe-only consequences)

iOS has **no native resolvers** — every source resolves by running the
`.axe` plugin's `resolve()` in JSC. Android's native-first strategy means
its `applemusic`/`spotify`/`soundcloud` `.axe` `resolve()` paths **never run
there**, so several gaps only surface on iOS:

- **`PluginManager.resolve` returns `[object Promise]` on JSC.** It reads a
  bare `(async()=>…)()` synchronously. Use the `window.__resolveResults[key]`
  poll pattern (`IosResolverCoordinator.resolveOne`). For **concurrent
  fan-out** use a UNIQUE key per call — a single shared global
  (`__lastPluginResult`) gets clobbered when resolves overlap. Unique keys let
  the `async{}` fan-out interleave on the one JSC run loop.
- **`.axe` plugins expect host-provided globals that live nowhere in the
  `.axe` or `resolver-loader.js`.** `applemusic.axe` calls
  `window.iTunesRateLimiter.fetch(url)` for its no-auth iTunes Search. The
  desktop/Android hosts define it; iOS must too (added to `BOOTSTRAP_JS` as a
  passthrough; throttling happens a layer up in `IosTrackResolverCache`). If a
  `.axe` errors with "undefined is not an object (evaluating 'window.X')", X is
  a missing host global — add it.
- **`setTimeout` / `clearTimeout` are host globals too** (#606). JSC has no
  timers; `listenbrainz.axe` waits between retries with one. `BOOTSTRAP_JS`
  defines them over `NativeBridge.setTimeout(id, ms)`, which Swift attaches
  (`DispatchQueue.main.asyncAfter`, then `window.__timerFire(id)` on the
  context's thread).
- **Plugin requests carry Parachord's User-Agent** unless the plugin sets one
  (`performFetch`); plugins now call `api.listenbrainz.org`, and MetaBrainz
  blocks clients that don't identify themselves.
- **The Apple Music hooks are host globals too.** `applemusic.axe` calls
  `window.appleMusicSearchWithMusicKit` / `appleMusicLookupSong` /
  `appleMusicLookupAlbum` / `appleMusicLookupPlaylist` before iTunes (whose
  Search lags new releases). `BOOTSTRAP_JS` defines them (ported from
  Android's `bootstrap.html`) on `NativeBridge.appleMusicCatalogGet`, which
  Swift attaches and forwards to `IosContainer.appleMusicCatalogGet` → shared
  `AppleMusicCatalog`. The developer token never enters JS; the callback gets
  the body as a string and `__amCatalog` parses it.
- **ID-based resolvers return NO top-level `url`.** `applemusic.axe` returns
  `{appleMusicId, previewUrl, appleMusicUrl}`; `spotify.axe` a URI. Android's
  `AxeResolveResult` required `url` (it only runs url-based bandcamp/youtube
  `.axe`). Accept a source with EITHER a playable `url` OR a routable ID, and
  map the extra fields (`previewUrl`, `appleMusicUrl`, `soundcloudUrl`, …).
- **Most resolvers need a connection.** With no tokens: soundcloud "No token,
  skipping", spotify silent, localfiles "not available". **Apple Music needs
  its Music User Token too** (Settings → Plug-ins → Apple Music → Connect): its
  catalog search is native (the shared `AppleMusicCatalogResolver`, which
  Android uses too; no `.axe`) and returns nothing without the token (#327),
  logging "Apple Music resolution skipped: no Music User Token" once. Bandcamp needs nothing.
- **`NativeBridge.log` uses `NSLog`, not `print`** so `.axe` / resolver-loader
  `console.log` is captured by `xcrun simctl log stream`. Filter with a
  predicate like `eventMessage CONTAINS "plugin:"`. `print` output does NOT
  reliably reach os_log.
- **The `NativeBridge` installer MUST be set at app STARTUP** (`AppBootstrap.start()`),
  not just in the Dev tab. `IosJsRuntime.initialize()` only loads
  `resolver-loader.js` + the plugins when `nativeBridgeInstaller` is present;
  otherwise it stands up a bare JSContext with no `window.__resolverLoader`.
  `initialize()` is **idempotent** — if any production resolution
  (a playlist's `resolveInBackground`, a tap's on-the-fly `resolveSources`)
  runs before the installer is set, the host initializes plugin-less and stays
  broken for the whole session (no badges, nothing resolves, taps flash then
  fail). Symptom of regressing this: resolution works only after visiting the
  Dev tab. Keep the installer as `AppBootstrap`'s first step, before anything resolves.

### Running `.axe` async on iOS — poll, don't reimplement (DJ chat + dynamic models)

**RULE: don't natively reimplement what an `.axe` already does — ask first.** This bit us on dynamic AI models (#223): a native per-provider `listModels` (OpenAI/Anthropic/Gemini HTTP) got written when `chatgpt.axe`/`gemini.axe` already had `listModels`, and was reverted. The `.axe`/marketplace is the source of truth (portability, marketplace updates, one place for desktop + both mobile platforms). The ONLY legitimate native iOS layer is the GLUE that *runs* the `.axe` in JavaScriptCore — never a reimplementation of the plugin's logic. See root `CLAUDE.md` → Common Mistakes #6.

- **Any async `.axe` function returns `[object Promise]` on JSC if read synchronously** (same gotcha as `resolve` — a bare `(async()=>…)()` doesn't await). Use the SAME `window.__resolveResults['<unique-key>']` poll as `IosResolverRuntime.resolveOne`. **The AI calls are the shared `PluginManager`'s** (its `pollAsync`, #398): `aiChat`, `aiGenerate` and `listModels` there, so iOS and Android run one implementation — the old `IosResolverRuntime.listModels`/`aiModels`/`aiModelDefault` copies were deleted. Model choices come from `PluginManager.modelChoices` (a `dynamic-select` asks the plug-in's `listModels` with the config it has and falls back to its `fallbackOptions`; a static `select` shows its curated `options`), the seed from `PluginManager.modelDefault` (any `model` field's `default`). The Settings picker seeds `stored || pluginDefault` (`app.js:59532`).
- **DJ chat tool execution bridges Kotlin → the Swift coordinator via lambdas.** `IosDjToolExecutor` (iosMain) does search/resolve in Kotlin (the shared `ResolverSearch`, `IosContainer.resolverSearch`, the person's streaming services in their order, as on Android and desktop) and delegates the playback verbs to `IosChatPlaybackBridge` closures that Swift sets at app start (`IosContainer.bindChatPlayback(...)`), fire-and-forget on `@MainActor` (like the scrobble/spinoff bridges). Pool/queue tracks are metadata-only and resolve on-the-fly at play time. The `ChatContextProvider` playback snapshot is PUSHED from Swift (`updateChatPlaybackSnapshot`) so the Kotlin side never reads `@MainActor` state cross-thread.

### Queue advance on iOS — the shared policy

`QueuePlaybackCoordinator` moves the queue through one `advance(_ trigger: AdvanceTrigger)` that follows the shared `advanceAction` (`docs/agents/playback-and-handlers.md` → "Queue advance and repeat"). `skipNext` is `advance(.nextPressed)` and a track end is `advance(.trackEnded)`; Listen Along owns an ended track first, then a spinoff pool, then the queue and repeat mode decide. The Swift `RepeatMode` enum and `originalQueue` are gone: repeat is `QueuePlaybackCoordinator.repeatMode`, of the shared `RepeatMode` type; repeat all wraps the queue through `QueueManager.wrapToStart` (so added tracks come round), and Next on the last track wraps under repeat all. Only this queue's tracks wrap: history from before a Clear queue or a new queue (`setQueue` keeps it, and puts the track it replaced on top, #605) and spinoff pool tracks stay reachable by Previous and Next but never wrap (the shared `QueueManager` keeps each track's lap flag in history, Up Next and the current track). The coordinator only reports a pool track starting (`poolTrackStarting` → shared `QueueManager.poolTrackStarted(current:)`, from `advanceSpinoff` and `beginRadio`); the shared `QueueManager` keeps the seed in the lap and the pool tracks out (`docs/agents/playback-and-handlers.md` → "Queue advance and repeat"). Unlike Android, a radio link keeps the user's queue suspended under it, so the track that was playing is its seed and the queue resumes after the station. An unplayable last track wraps too, but only when a track has played (`.played`) since the queue was set, restored or last wrapped (`playedSinceWrap`), so a queue where nothing plays stops. At the end of the queue with repeat off the cleared track goes to history (`QueueManager.pushToHistory`), so Previous goes back to it. During Listen Along the session takes the end of its own song first (`onTrackFinished`), so repeat never replays or wraps it, and repeat can't be changed (`repeatAllowed`). Don't add a Swift-side copy of any of this.

A track with nothing resolved yet (no cache entry, or an empty one — or after filtering out resolvers in `fallbackSession.excludedResolvers` from pre-play failures) plays at once from the Spotify / Apple Music IDs it carries when `IosContainer.storedIdRoute` gives eligible sources (the shared `SourceReselection` rule, as Android's cold start, #452 / #587; empty when a service the user ranks above those IDs could play, `storedIdPlaysAtOnce`), and `IosTrackResolverCache.resolve` fills the cache in the background; otherwise `playTrack` waits for `resolveSourcesReportExcluding` (passing `fallbackSession.excludedResolvers`) as before. The Now Playing deck (`availableResolvers`) and a forced pick use `SourceReselection.switchableSources` / `sourceForSwitch`: sources that can play, one per resolver, in the user's order. A track that started from a local file with no other source asks the resolvers once per session (`IosTrackResolverCache.fillLocalPlay`, from `playTrack`'s `.played` branch, the shared `LocalPlayFill`, #769), so the deck can offer what they find; the background sweep still skips local files.

A track with no playable source or an exhausted pre-play source failure follows the shared `SourceFallbackSession` rule, as on Android (`docs/agents/playback-and-handlers.md` → "Queue advance and repeat" → "A track with no source: one rule on both apps" and "Pre-play terminal source fallback and fast fail"): `playTrack`'s `.noPlayableSource` branch first runs one live re-resolve excluding all accumulated failed resolvers (`PlaybackRouter.onSourceTriedFailure` + `fallbackSession.excludedResolvers`) when `fallbackSession.shouldLiveReResolve(online:)` is true (live re-resolve runs for retryable failures, never embed/DRM/sign-out refusals); if nothing plays, `fallbackSession.classifyExhausted(online:trackTitle:)` asks `noSourceFailure` or `terminalSourceFailure` (offline, settings errors, or resolvers that couldn't answer record `START_FAILED`; online exhausted pre-play failures record `SOURCE_FAILED`), then, after the iOS-only cases (Listen Along, Apple Music not authorized, Spotify or an embed tapped in the car), the shared `unplayableTrackOutcome`, which decides stop or skip, the message (`unreachableStreamServerMessage` / `checkPluginSettingsMessage` / `PLAY_START_FAILED_MESSAGE` / `PLAY_NO_SOURCE_MESSAGE`) and the car's stop (`UnplayableTrackOutcome.Stop` / `.Skip`). A tapped track with no source or an exhausted pre-play failure stops for Play; during an advance or a spinoff, online `NO_SOURCE`, `EMBED_REFUSED`, and `SOURCE_FAILED` skip through `advance(.skippedUnplayable)`. `START_FAILED` stops on the track, advancing or not. Previous on a track no engine holds measures from its slot (`positionForPrevious`) and past 3 s restarts it without playing (`restartedFromTop`); see "Now Playing and remote commands" → "Play on a track no engine holds starts it".

### Spinoff + Listen Along on iOS — coordinator-level, not a queue swap

Model + cross-platform details live in `docs/agents/spinoff-listen-along-scrobbling.md` → "Spinoff + Listen Along". iOS specifics: the spinoff pool + `spinoffMode` + `preSpinoffContext` live on `QueuePlaybackCoordinator` (ContentView.swift) — `beginSpinoff`/`advanceSpinoff`/`exitSpinoff`; `skipNext` + `autoAdvance` check the pool BEFORE the queue. The pool and the availability check come from the shared `buildSpinoffPool` / `checkSpinoffAvailable` (#534; the similar-artists fallback is described in `docs/agents/spinoff-listen-along-scrobbling.md`) through `IosContainer.spinoffPool` / `spinoffAvailable`. `spinoffPool` is `@Throws` and throws `SpinoffFetchFailedException` when the similar-tracks request itself failed, so `SpinoffController` can tell `lastFetchFailed` from `lastEmptySeed`; Radio Mode B catches it too. The words are the shared `PlaybackMessages` (Android's). A radio link's pool refills from its `refill=` URL through the shared `PoolRefiller` (`IosContainer.makeSpinoffRefiller()`) when fewer than 3 tracks are left once the next one is taken (checked after `advanceSpinoff` removes it, as on Android); a refill that lands after its station ended is dropped. A radio link ends a running spinoff (`exitSpinoff`) before `beginRadio`, so the radio saves the context from before it. The refill is skipped unless `spinoffNeedsRefill`, and a late one is dropped by a generation counter (`spinoffGeneration`). The next 3 pool tracks are resolved ahead (`spinoffTracksToPreresolve`), and shuffle is refused during a spinoff or Listen Along (shared `shuffleAllowed`; `setShuffle` refuses it, a radio link acks `SHUFFLE_UNAVAILABLE`). Starting a spinoff posts the shared "Spinning off of …" notice, and `resolveRadio` starts a radio's artist seed at the first of its first 5 tracks that resolves (`firstPlayableIndex`), refusing the link with `noPlayableSimilarTracks` when none does. Listen Along keeps its OWN suspension (in the shared `ListenAlongHost`); the two never co-exist (starting Listen Along calls `exitSpinoff`; `beginSpinoff` / `beginRadio` report `.spinoffStarted` through `onUserAction`, which ends a session silently, once the pool exists, and never save a Listen Along context as `preSpinoffContext`). The chat/spinoff/listen-along screens slide in as **trailing-edge drawers** (`.transition(.move(edge: .trailing))` + a left-edge swipe-to-close zone in the RootView ZStack), NOT bottom covers — matches Android's right-slide. **The Spinoff icon is the fork** (`Assets.xcassets/SpinoffFork`, Android's `ParachordIcons.Spinoff` / `ic_auto_spinoff.xml`, desktop's icon; `SpinoffForkActive` is the fork cut out of a disc, for CarPlay). Both are template SVGs with preserved vector data, so they tint and scale (13–22 pt on the phone, CarPlay's 20 pt buttons). `sparkles` is Shuffleupagus's icon, not Spinoff's.

**Listen Along on iOS** (the rules and the host logic are shared: `ListenAlongSession` and `ListenAlongHost`, Android uses the same host; `docs/agents/spinoff-listen-along-scrobbling.md` → "Spinoff + Listen Along"). `ListenAlongController` keeps the 15 s poll loop (`IosContainer.pollListenAlong`; a thrown poll counts as `Failed`), the observable `friend` / `friendIsAhead` / `suspendedQueue`, and a small `ListenAlongPlatform` (an `NSObject`, since a Swift type conforming to a Kotlin interface needs one) over the coordinator: the session's tracks play with `setQueue([track], context: listen-along)`, its messages are the coordinator's `notice`, the queue comes back with `setQueue` or, paused, `setQueuePaused`. The coordinator reports through `onTrackFinished` (our song ended; true means don't advance), `onTrackUnplayable` (no notice, no skip), `onUserAction` (the shared `UserPlaybackAction`: `.skip` from `skipNext` / `skipPrevious`, `.playSomethingElse` from any `setQueue` with another context, `.pause` / `.resume` from `togglePlayPause` and the embed pages' remote commands, `.spinoffStarted` from `beginSpinoff` / `beginRadio`) and `onTrackStarting`; `playRequestCount` tells a hook that answered from one that started a play. When the session waits for a poll after its song ended or couldn't play, the track is held (`holdEndedTrack` / `holdForListener`): its engine is paused but the keepalive and the embeds' audio hold stay, and Play does nothing (the host answers the resume; `heldForListener` covers it too) until the friend's next track plays or the session ends (`releaseListenerHold`, after which Play loads the track again). A radio link ends a session silently; a `play` link goes through `setQueue`, so it ends it as playing something else. **Known limits:** a pause sent as a remote command (AirPods ear detection) counts as the user's pause, a pause made outside Parachord (an audio route change) doesn't, and a song held on the AVPlayer engine (a local file or direct stream) has no background keep-alive.

### Tracklist resolution: visibility-scoped, top-down, globally bounded

Every list screen that shows resolver badges MUST submit its tracks the same
way — this is the desktop `ResolutionScheduler` model (parachord-desktop
`app.js` ~L1126) ported into `IosTrackResolverCache`. Three invariants,
learned the hard way (each caused a Spotify 429 abuse window or a visible
bug):

- **Visibility-scoped, not whole-list.** Resolve per *visible row* via the
  row's `.onAppear`, NOT a bulk `resolveInBackground(allTracks)` on load.
  Bursting a 50-track playlist fired ~50 Spotify + ~50 iTunes searches at
  once and tripped the shared-`client_id` abuse window (mobile #177 tracks
  the Android side; iOS `PlaylistDetailView` is the reference fix).
- **Top-down, not `onAppear` order.** Submit with `cache.resolve(req,
  order: index)` where `order` is the row index. The cache drains a priority
  queue LOWEST-order-first, so badges fill from the top of the page down —
  SwiftUI's `onAppear` firing order is NOT top-down, so relying on it fills
  bottom-up.
- **One global concurrency cap.** `IosTrackResolverCache` has a SHARED worker
  pool (`cap = 3`). Do not reintroduce a per-call task group — that lets N
  rows run N concurrent resolves and defeats both the JSC-context bound and
  the rate-limit protection.

A cached row whose entry lacks an active resolver asks just that resolver
again when the row appears (`resolveSingleResolver`, merged in). How long it
waits depends on why it's missing (#566): a resolver that answered "no match"
waits 30 minutes, one that couldn't answer (offline, a Spotify cooldown, a
plugin that threw, timed out or wasn't loaded yet, #873) waits 2, 4, 8 … 60 minutes (shared
`ResolverRetry`). The full resolve reports both (`resolveSourcesReport` →
`ResolveReport.missed` / `.failed`), and `resolveSingleResolver` throws for a
resolver that couldn't answer, so Swift catches it rather than reading a nil.

While a row's lookups run, the cache keeps how many services they're asking (`looking`, #922): a full resolve the shared `TrackRowRules.servicesAsked`, a single-resolver merge one, a played local track's fill the full count, each cleared when its task ends. `PCTrackRow` reads `lookingCount` and, once it shows icons, draws up to three grey squares after them, only in the room they leave (`TrackRowRules.lookingSquares`, given the icon count), one VoiceOver element, "Finding more sources…". It's never stored with the sources.

When Library / Search / other list screens land, wire them the same way
(`.onAppear { resolve(req, order: index) }`); don't bulk-submit and don't
drop the index. Search does: its rules (two characters, the 300 ms debounce,
library tracks + albums, covers for rows without one) come from the shared
`SearchSession` (#590, see `docs/agents/resolvers-and-metadata.md`), but its rows resolve here,
as they appear, where Android resolves the remote tracks once their search
finishes.

### The disk cache is schema-VERSIONED — bump on any `ResolvedSource` shape change

`IosTrackResolverCache` persists its resolved-source map to disk
(`resolver-cache-v<N>.json`) and reuses it on launch **before** re-resolving, so
a stale entry is reused verbatim and NEVER re-resolves on its own. That's the
whole point (kills repeat Spotify/iTunes searches that re-arm the shared-key
abuse window) — but it means a cached entry written before a `ResolvedSource`
field was added keeps the old, field-less shape forever. This shipped a real
bug: entries cached before `ResolvedSource.isrc` landed (commit `ccea230`) had
`isrc=null`, were reused without re-resolving, so an Apple-Music-streamed track
reached scrobble with no ISRC and its Achordion submit silently skipped.

**The fix + the rule:** the version lives in the FILENAME
(`private static let cacheSchemaVersion`), so a bump makes the prior file
unreadable (we never open it) and `purgeStaleCacheFiles()` deletes it →
every track re-resolves once into the new file. **Bump `cacheSchemaVersion`
whenever a `ResolvedSource` field change makes OLD cached entries semantically
wrong to reuse** (a new field the downstream pipeline now depends on). It's at
v2 as of the ISRC work. Android has NO equivalent problem — it re-derives ISRC
from fresh resolution every play (`reselectBestSource` / `resolveOnTheFly`),
never from a persisted blob, so this is an iOS-only discipline.

---

## UIKit / CoreGraphics (mosaic, etc.)

- **`UIImage.jpegData(compressionQuality:)` is NOT bound** in K/N's UIKit
  bindings. Use the global C function `UIImageJPEGRepresentation(image, quality)`
  — it returns the same `NSData?`.
- **Pin `UIGraphicsImageRendererFormat.scale = 1.0`** to match Android's
  exact pixel output (e.g. mosaic 600×600). The default takes
  `mainScreen.scale`, so a 2× device produces a 1200×1200 file — sharper
  but inconsistent with Android and 4× the disk cache.
- **`ByteArray` → `NSData`**: `usePinned { NSData.create(bytes: $0.addressOf(0), length: size.toULong()) }`.
- Any cinterop / NSData path needs `@OptIn(ExperimentalForeignApi::class)`
  at file scope.
- **A stored absolute path into the app container goes stale.** iOS can move
  the data container (a new UUID in the path) across launches, reinstalls and
  updates; the files move, the stored path doesn't. Playlist mosaics are saved
  as absolute `file://…/playlist_mosaics/<id>.jpg` URLs, so the mosaic check
  (`ImageEnrichmentService.refreshPlaylistMosaic`) looks for the file: a missing
  file whose name exists in today's mosaic directory gets its row re-pointed,
  otherwise the mosaic is built again (`PlaylistMosaicPaths`). Readers that can
  run before the launch pass (`pcCover`, CarPlay) map the URL through
  `IosContainer.playlistArtworkUrl(stored:)`. Imported local files avoid the
  problem with a container-relative `pcfile://` marker instead.
- **A playlist mosaic follows its tracks.** Its URL carries `?v=<fingerprint>`
  of the covers it was built from (the first four distinct track covers). The
  check rebuilds it when the playlist's covers no longer match: at launch
  (`regeneratePlaylistMosaics`) and after any track write
  (`PlaylistTrackDao.changes` → `watchTrackChanges`, 2 s after the last write).
  A new `v` also makes `PCImageStore` load the rewritten file. Shared with
  Android; see `docs/agents/library-home-and-discover.md` → "Playlist Mosaics".

---

## Code signing / deploy

- Paid Apple Developer account; bundle id `com.parachord.ios` (distinct
  from Android's `com.parachord.android`). Year-long cert — no 7-day
  refresh.
- First-time provisioning needs a physical device connected (Personal
  teams can't generate a profile from nothing — "Communication with
  Apple failed" until a device is seen). Connect iPad/iPhone, unlock,
  Developer Mode on, then the profile generates.
---

## Apple Music developer token — embedded at build time

The `Embed Apple Music developer token` build phase on the Parachord target
runs `scripts/embed-apple-music-token.sh`, which calls the repo's single
signer (`scripts/apple-music-token.py --ensure`) and stamps the current token
into the BUILT `Info.plist`. You do NOT hand-paste it into
`Secrets.xcconfig` before a release any more.

- **It stamps the built plist, not an xcconfig, on purpose.** xcconfig values
  are resolved before any build phase runs, so a phase cannot feed one.
  Writing `$TARGET_BUILD_DIR/$INFOPLIST_PATH` after "Process Info.plist" and
  before code signing is the supported injection point — and it's why a token
  rotated during a build still reaches that build.
- **`--ensure`, not `--print`:** rotation happens only inside the 30-day
  renewal window, so ordinary builds reuse the existing token instead of
  churning `Info.plist` on every compile.
- **Fail-soft:** no `.p8` configured (outside contributor, CI without the key)
  warns and keeps whatever `Secrets.xcconfig` supplied. A metadata token must
  never break the build. Verified by building with both the `.p8` config and
  `Secrets.xcconfig` removed: `BUILD SUCCEEDED` with a warning.
- **Don't add a second JWT signer here.** One script serves both platforms;
  a second implementation is exactly the drift this replaced.

---

## TestFlight / App Store distribution

```bash
/Users/jherskowitz/.../iosApp/scripts/testflight.sh            # archive + export .ipa
/Users/jherskowitz/.../iosApp/scripts/testflight.sh --upload   # + upload (needs ASC API key)
```

**Always invoke the script by ABSOLUTE path.** The Bash tool's cwd does not
reliably persist between calls (same rule as the `xcodebuild -project` one
above); a relative `./iosApp/scripts/testflight.sh` resolved against `iosApp/`
and died with exit 127.

> **Every build is published to Organizer automatically — and that is
> load-bearing.** The script archives into `iosApp/build/testflight/`, which is
> OUTSIDE `~/Library/Developer/Xcode/Archives`, the only directory Organizer
> reads. It therefore copies each finished archive there as
> `Parachord <version> (<build>).xcarchive`, before the export, so a failed
> command-line export still leaves the build in Organizer (0.2 (9), Nov 2026:
> the CLI export failed with "No Accounts" and a cached App Store profile
> without CarPlay Audio; Organizer's Distribute App signs it with Xcode's
> account and a fresh profile). **Do not remove that copy step:**
> without it a build is invisible in Organizer, and "select the latest archive
> → Distribute App" silently ships whatever older build IS listed. That is
> what happened to build 0.1 (4) in Sept 2026 — the fix was verifiably in the
> `.ipa`, but Organizer's newest archive was 0.1 (2) from August, so August
> is what went out. Still **confirm the build number** in Organizer before
> distributing; uploading the `.ipa` via Transporter or `--upload` avoids the
> ambiguity entirely.

`ExportOptions.plist` is `method = app-store-connect` — that names the SERVICE,
not "release to the App Store." Uploading a build only makes it available in the
TestFlight tab; an App Store release is a separate, explicit submission. There is
no TestFlight-only upload pipeline.

**Local success proves NOTHING about uploadability.** `ARCHIVE SUCCEEDED` +
`EXPORT SUCCEEDED` + a valid `codesign -v` all passed on two archives that Apple's
server-side validator then rejected. Distribution defects surface only at upload.
Both bugs below were also **invisible on the simulator**, which is why the Share
Extension shipped broken for so long — verify distribution changes by uploading.

### Trap 1 — `PlugIns` is RESERVED; never name a bundled folder that case-folds to it

The bundled `.axe` resource folder used to be `Resources/plugins`. iOS puts app
extensions in `PlugIns/`, and **the macOS build filesystem is case-INSENSITIVE**,
so `plugins` and `PlugIns` became ONE directory: `ShareExtension.appex` got swept
into the resources folder and the archive had **no `PlugIns/` at all**. App Store
validation rejected it (90680 / 90354 / 90171), and on a real (case-sensitive)
device iOS could never have registered the extension — so sharing a link into
Parachord would silently do nothing.

Fixed by renaming to **`Resources/axe-plugins`** (+ `pbxproj` file-ref path +
both `PluginFileAccess.ios.kt` `pathForResource("axe-plugins")` calls). The
plugin CACHE dir stays `<AppSupport>/plugins` — it's outside the bundle, so it
can't collide, and renaming it would orphan every downloaded plugin update.

### Trap 2 — the ShareExtension target is `GENERATE_INFOPLIST_FILE = NO`

Unlike the app target, the extension uses a hand-written
`INFOPLIST_FILE = ShareExtension/Info.plist`. In that mode Xcode **synthesizes
nothing** — it only expands `$(...)` variables — so every required key must be
declared explicitly. The plist (authored by the `xcodeproj` gem when the target
was added, #17) omitted them, and validation rejected the build: 90360 (missing
`CFBundleExecutable`) plus 90171, which reports the extension's binary as a
forbidden "standalone executable" precisely BECAUSE no `CFBundleExecutable`
claims it.

Required keys now present: `CFBundleExecutable = $(EXECUTABLE_NAME)`,
`CFBundleInfoDictionaryVersion`, `CFBundleVersion = $(CURRENT_PROJECT_VERSION)`,
`CFBundleShortVersionString = $(MARKETING_VERSION)`.

**`MARKETING_VERSION` + `CURRENT_PROJECT_VERSION` are mirrored onto BOTH
ShareExtension build configs** in `project.pbxproj` — they were app-target-only,
so those `$(...)` refs would have expanded to EMPTY strings (trading one
validation error for another). Apple also requires the extension's version to
MATCH the containing app's. **Bumping the version means editing all four configs
(app Debug/Release + extension Debug/Release).**

### Version / build numbers

`MARKETING_VERSION = 0.1`. `CURRENT_PROJECT_VERSION` is the build number, bumped
per shipped TestFlight build (0.1 (1) → 0.1 (2) → …). Each upload App Store
Connect *accepts* needs a unique, increasing build number — but a build rejected
at validation is never accepted, so the same number can be reused after a fix.
Bumping means editing **all four configs** (app + extension, Debug + Release).

### Bumping the iOS build must NOT ride the Android release pipeline

**iOS TestFlight builds are cut LOCALLY** (`scripts/testflight.sh` → Xcode
Organizer / `--upload`). They do not go through CI at all, and the iOS build
number (`CURRENT_PROJECT_VERSION`, in `project.pbxproj`) is **completely separate**
from the Android `versionCode` (in `app/build.gradle.kts`). Do not conflate them.

**The workflow: bump on a BRANCH, ship from the branch, don't merge just for the bump.**
```
git checkout -b chore/ios-testflight-build-N main
# bump CURRENT_PROJECT_VERSION in all four configs, commit
scripts/testflight.sh            # archive + export, upload via Organizer
```
Merging the bump into `main` is optional book-keeping — it is NOT required to
ship to TestFlight, and it's easy to over-worry about. Here's what actually
happens, verified against `.github/workflows/build.yml`:

- **Push to `main` (e.g. merging a PR)** → the "Build Release" workflow runs
  `assembleRelease`/`bundleRelease` and uploads the APK+AAB as **14-day CI
  artifacts only**. It does **NOT** publish a GitHub Release and does **NOT**
  upload to Play Console — both are gated `if: startsWith(github.ref, 'refs/tags/v')`.
- So merging an iOS-only bump to `main` is **harmless** — no Android publish, no
  duplicate-`versionCode` Play rejection. Its only cost is one ~15–20 min CI build
  producing throwaway artifacts. (Earlier worry that it would "republish Android at
  the same versionCode" was wrong — Play upload is tag-gated, not push-gated.)
- **Android is published only by a `v*` tag**, and every such tag must carry a
  freshly-bumped Android `versionCode`. That's the real duplicate-`versionCode`
  rule — it lives at Android *tag-release* time and has nothing to do with iOS
  build bumps.

Net: keep iOS build bumps on a branch so `main`'s CI isn't churned by
TestFlight-only changes, ship TestFlight from that branch, and fold the bump into
`main` whenever it's convenient (or alongside other work) — never tag `v*` for an
iOS-only change.

### Tagging an iOS build: `ios-<version>-<build>`

Every TestFlight build is tagged `ios-<version>-<build>` (`ios-0.3.0-11`) on the
commit it was archived from: the build-bump branch's tip. `scripts/testflight.sh`
does it after a successful archive and pushes the tag (`--no-tag` skips it), so
git records what each TestFlight build was made from, separate from Android's
`v…` release tags.

- **Never a `v` prefix.** `v…` tags start the Android release workflow, which
  publishes to Google Play. That workflow only runs for `v<major>.<minor>.<patch>…`
  (`.github/workflows/build.yml`), so an `ios-…` tag can't start it.
- **The build number is in the name** because several builds of one version go
  to TestFlight, and each needs its own tag.
- **The script won't tag a dirty tree** (the tag couldn't say what was built) and
  won't move a tag that already names another commit (bump the build number
  instead). Either case warns and leaves the archive as it is.
- **Tag by hand** only when the script couldn't:
  `git tag -a ios-0.3.0-11 -m "iOS TestFlight 0.3.0 (11)" <commit> && git push origin ios-0.3.0-11`.
---

## Deep links & Universal Links (`parachord://` + `https://parachord.com`)

The dispatch chain: `RootView.handleDeepLink` (parachord://) and
`handleUniversalLink` (https) → `IosContainer.parseDeepLink` /
`resolveUniversalLink` (shared `DeepLinkParser`) → `resolveComplexDeepLink` for
protocol play/playlist/radio. `parachord://` is registered as a custom scheme;
`https://parachord.com` + `go.parachord.com` work via Associated Domains (#124).

- **SwiftUI's App lifecycle delivers Universal Links through `.onOpenURL` — NOT
  `.onContinueUserActivity`.** The tapped `https://…` arrives at `.onOpenURL` as
  the raw https URL. So `.onOpenURL` MUST dispatch by scheme:
  ```swift
  .onOpenURL { url in
      if url.scheme == "parachord" { handleDeepLink(url) } else { handleUniversalLink(url) }
  }
  ```
  This bit us (parachord-mobile#280, fix `e062292`): `handleDeepLink` led with
  `guard url.scheme == "parachord" else { return }`, so the https UL was silently
  dropped — every HTTPS playlist link was a no-op while `parachord://` worked.
  `.onContinueUserActivity(NSUserActivityTypeBrowsingWeb)` is kept as
  belt-and-suspenders but does NOT fire in this lifecycle. **Symptom of regressing
  this: app foregrounds from an `https://parachord.com/...` tap but nothing happens,
  no toast.** That is a handler-wiring bug, NOT an AASA/entitlement failure — if the
  app foregrounds, association already worked.

- **Universal Links can only be tested on a REAL device** (the sim is unreliable),
  and only from a tapped link in Notes/Messages — **NOT** Safari's address bar
  (Safari ignores UL from the bar), and there's no programmatic open
  (`devicectl` has no open-url; `simctl openurl` is sim + custom-scheme only).
- **`devicectl install` OVER an existing app does NOT re-fetch the AASA** — iOS
  keeps the prior association state. **Delete + reinstall** to force a fresh AASA
  fetch before testing UL (matches the MusicKit "delete to clear cache" rule).
- **Device logs without root:** `log collect --device` needs root (won't work);
  use `idevicesyslog` (Homebrew, no root). Run it as a *managed* background
  command (no inner `&` — that detaches and dies); filter with `-m <string>` or
  grep the captured file. The app's own `NSLog`/`Log` lines show as
  `Parachord[pid]`; the playback handoff shows as SpringBoard
  `FBSystemService … open "com.spotify.client"` (Spotify Connect) when a track plays.
- **`play/playlist?url=<provider>` routing** lives in the shared
  `classifyPlaylistUrl` + `ProviderPlaylistResolver` (parachord#930 / #932 port);
  Achordion/Spotify/Apple work, SoundCloud is unsupported (#281). Spotify
  *editorial* (`37i9…`) playlists return empty from the Web API for third-party apps,
  so `ProviderPlaylistResolver` falls back to the **auth-free embed page**
  (`open.spotify.com/embed/playlist/<id>` → `__NEXT_DATA__` JSON, #286). The Web-API
  path is gated on a Spotify connection but the embed fallback is NOT — public/editorial
  playlists open even with Spotify disconnected. The embed `uri` (`spotify:track:<id>`)
  is carried onto each track as a `spotifyId` hint so a Spotify source is verified
  without a search.

### Share Extension — handling Spotify/Apple links shared INTO the app (#17)

iOS can't intercept `open.spotify.com`/`music.apple.com` link TAPS (you can't
out-verify another domain's Universal Links; the `spotify:` scheme collides with
Spotify). The only mechanism is a **Share Extension** (`iosApp/ShareExtension/`, bundle
id `com.parachord.ios.share`). It's a **headless pass-through**: extracts the shared URL
(a `public.url` attachment, or a URL inside shared `public.plain-text`), filters to
Spotify/Apple hosts, and opens the host app via `parachord://external?url=<encoded>`
by walking the responder chain to `UIApplication.open` (extensions have no
`UIApplication.shared`). It does NOT link `Shared.framework` (stays light).

- Host side: `RootView.handleDeepLink` special-cases `host == "external"` →
  `IosContainer.resolveExternalLink`, which classifies via the shared `ExternalUrlParser`
  and reuses existing resolvers (playlist → `resolveProviderPlaylist`; album →
  `resolveBy{Spotify,AppleMusic}`; track → `getTrack`/`lookup` with the id as a hint;
  artist → nav). Returns an `IosComplexLink` the view dispatches (`play` / `navArtist`).
- **Device signing:** the extension needs its own App ID (`com.parachord.ios.share`)
  provisioned — automatic signing + `-allowProvisioningUpdates` should auto-register it
  on the first device build (same flavor as the associated-domains capability, #124).
  Simulator unaffected (extensions run in the sim share sheet — test from Safari/Notes,
  or simulate the hand-off directly: `simctl openurl booted "parachord://external?url=…"`).
- Activation rule is broad (any single web URL) + host-filtered in `ShareViewController`;
  narrowing via an `NSExtensionActivationRule` predicate is a follow-up.
---

## MusicKit / Apple Music playback (the full saga — verified on-device)

**Connected means the Music User Token**, as on desktop (its plugin declares
`requiresAuth`) and Android. Settings → Plug-ins → Apple Music → Connect
stores it; the Sync tab's Apple Music toggle gets it the same way.
Without it, nothing offers Apple Music:

- **Resolution:** the native catalog search returns null (#327).
- **A stored Apple Music id:** `IosContainer.resolveSources` drops the hint (#533). Otherwise it would become a 1.0 source, rank first and prompt for MusicKit authorization at play time.
- **Settings:** Apple Music `requiresConnection`, so it sits under Disabled with "Connect to enable". Connecting from either place adds it to `active_resolvers` in canonical order (`enableResolverAfterConnect` for the Sync tab).

**Disconnect** (the Apple Music sheet) clears the token. It removes Apple Music from the active resolvers and drops its cached sources (`IosTrackResolverCache.resolverRemoved`). As on Android, it also takes Apple Music out of the enabled sync providers, keeping synced items and links. The app can't revoke the MusicKit permission itself; that's in iOS Settings › Privacy & Security › Media & Apple Music.

Apple Music *playback* (`ApplicationMusicPlayer`) is the hard part. It took
many rounds. The complete, correct procedure:

1. **MusicKit is NOT a code-signing entitlement.** Do NOT hand-write a
   `Parachord.entitlements` with `com.apple.developer.musickit` — it's not a
   valid provisionable entitlement and automatic signing rejects it
   ("Entitlement … not found … should be removed"). It's also NOT in Xcode's
   "+ Capability" picker. (Both dead ends were tried.)
2. **MusicKit is an App Service on the App ID**, enabled at the developer
   portal: developer.apple.com → Identifiers → `com.parachord.ios` → the
   **App Services** tab (NOT the Capabilities tab — that's the trap that wastes
   time) → check **MusicKit** → Save.
3. **The explicit App ID must exist.** Automatic signing uses an `XC Wildcard`
   (`*`) profile when the app has no entitlements forcing an explicit App ID,
   so `com.parachord.ios` may not exist as an identifier until you create it
   (or a device build creates it). The wildcard is harmless once an explicit
   match exists.
4. **`NSAppleMusicUsageDescription`** must be in Info.plist (it is).
5. **Developer token 404 = stale profile + cached error.** After enabling the
   App Service, `MusicCatalogResourceRequest` / `ApplicationMusicPlayer` still
   404 (`developerTokenRequestFailed`, "com.parachord.ios … not registered as a
   valid client identifier") until BOTH:
   - **Delete the app from the device** — iOS caches the token *failure*
     ("Updated MusicKit tokens cache with new error"); a rebuild-over-install
     does NOT clear it. Deleting does.
   - **Regenerate the provisioning profile** — toggle "Automatically manage
     signing" OFF/ON, Clean Build Folder, rebuild. (Apple's token service can
     also lag 15–30 min after enabling the service.)
   The success signal: the `developerTokenRequestFailed` flood vanishes from
   the console and `api.music.apple.com` requests return 200.
6. **Deleting the app also clears the MusicKit AUTHORIZATION grant.** Symptom:
   tokens work (no 404s) but tapping a track "skips all the way down the
   playlist" with no audio — because the router's
   `guard MusicAuthorization.currentStatus == .authorized` fails. Fix is in
   `PlaybackRouter`: it now calls `MusicAuthorization.request()` on the first
   Apple Music play (`notDetermined → prompt`), so a fresh install prompts and
   plays without the Dev tab. Don't regress this to a status-only check.
   Denied or restricted access skips the source; if nothing else plays,
   playback stops on the track with Android's "Sign in to Apple Music to play
   this track" (`APPLE_MUSIC_SIGN_IN_MESSAGE`) and an "Open Settings" action
   (the permission is the app's own iOS Settings page), and Play retries.
7. **Catalog playback needs an active Apple Music subscription** on the
   device's Apple ID. Tokens + auth working but still no audio ⇒ subscription.

---

## Apple Music developer token (JWT) — rotation

This is a **different token** from the playback token above. The playback
token (`ApplicationMusicPlayer`) is minted on-device from the MusicKit App
Service. The token here is a hand-generated **ES256 JWT** (`exp` ≤ 6 months)
that populates `AppConfig.appleMusicDeveloperToken`, used by the shared
`AppleMusicArtistProvider` (a catalog gap-filler for **artist images** in the
metadata cascade — NOT playback). Like Spotify's metadata, it's asked only
while the Apple Music plug-in is on, i.e. in `active_resolvers` (shared
`metadataProvidersOff`, #701, desktop parachord#1466), so on iOS its artist
images need Apple Music connected.

- **iOS source:** `iosApp/Parachord/Secrets.xcconfig`
  (`APPLE_MUSIC_DEVELOPER_TOKEN`, gitignored) → `Info.plist`
  `AppleMusicDeveloperToken = $(APPLE_MUSIC_DEVELOPER_TOKEN)` →
  `IosContainer.plist("AppleMusicDeveloperToken")`.
- **Android source:** `local.properties:APPLE_MUSIC_DEVELOPER_TOKEN` (the same
  JWT). **Both files hold the same value and must BOTH be updated on every
  rotation** — forget one and that platform's Apple Music artist images go
  blank with no error (`isAvailable()` checks `isNotBlank()`, never `exp`, so
  an expired token fails silently per-request).
- **Rotation today:** paste the new JWT into BOTH `Secrets.xcconfig` and
  Android `local.properties`.
- **Planned fix:** mint the JWT at build time from the `.p8` (already used for
  Mac builds) so it never drifts or expires unexpectedly —
  [parachord-mobile#186](https://github.com/Parachord/parachord-mobile/issues/186).

---

## Spotify Connect playback (`IosSpotifyConnect` in `ContentView.swift`)

**The canonical spec is `docs/agents/playback-and-handlers.md` → "Spotify Connect — Device Wake &
Playback" + root `CLAUDE.md` Common Mistakes #19–#31. Treat it as the spec, not as
background reading.** That section is hard-won from real Android incidents;
the iOS flow MUST conform. (It didn't at first — a loose by-eye port shipped
an 18s ungated `getDevices` poll that flooded a rate-limited account and kept
Spotify's rolling abuse window hot for hours. Don't repeat that.)

Conformance checklist (audited 2026-06-07):

- **Honor the rate-limit cooldown before ANY Connect call.** Device/playback
  endpoints (`getDevices`, `startPlayback`, `pausePlayback`, …) are ungated by
  design. `play()` calls `spotifyClient.rateLimitRemainingMs()` first and bails
  when > 0; `resolveLocalDevice`'s poll loop re-checks and bails mid-wait.
  **Never poll Spotify during an abuse window** — it re-arms the cooldown and it
  never clears (`docs/agents/resolvers-and-metadata.md` → "Spotify Rate-Limit Gate").
- **Device poll bounds:** 300ms interval, ~12s deadline (the launch-path
  value — `spotify://` is iOS's launch-intent equivalent), ~1.5s wake settle.
  Not a flat unconditional 18s.
- **Self-select THIS device** (`isLocalRealDevice`: name + Smartphone/Tablet
  type), never an active *remote* phantom. Always wake on the local path,
  except in the car: there it never wakes, never shows the picker and fails at
  once if the phone's device isn't listed (see "Playback in the car").
- **The play is the track's album + an offset, never bare `uris`.** Spotify's
  Android app plays nothing for a bare `uris` play (`docs/agents/playback-and-handlers.md`), so
  `startPlayback` asks `IosContainer.spotifyPlayRequest` (shared
  `SpotifyPlayRequests`) for the body, the same one Android sends. Whether
  Spotify's iOS app had the same failure wasn't checked. **Known gap:** Spotify
  plays on into the album when our track ends and Parachord can't reach the Web
  API to start the next one or pause. Android then pauses Spotify with a media
  key (`docs/agents/playback-and-handlers.md`, "When Parachord can't reach Spotify"); iOS has no way
  to send another app a key.
- **A paused track resumed outside Parachord** (Spotify's app, another Connect
  device; #666) is noticed: after a user pause (`spotifyUserPausedAt`, set by
  `togglePlayPause`), `checkSpotifyResumedElsewhere` asks Spotify every 5 s
  from the Spotify loop, skipped during a cooldown, and when Spotify plays our
  track again (`IosSpotifyConnect.playingTrackId` or the id it was relinked
  from, the shared `SpotifyResumeWatch`) it sets `spotifyPlaying`, so the
  button shows Pause and `checkSpotifyEnd` moves the queue on. Without it the
  track stayed "paused" and never advanced. Not checked on a device: with
  the app suspended in the background while paused, the check waits until
  it runs again.
- **Single-pass**, single 502 retry after 1s; **cold-device verification**
  (2 polls × 500ms via `getPlaybackStateOrNull`); persist the **synthetic**
  `localDeviceId`, never the real id.
- **Deferred (low-risk on iOS today, no device picker yet):** granular
  404/hard-fail preference cleanup, and warm-path handling of a non-local
  preferred device. Do them when the picker lands.
- **Spotify writes/sync are now gated (shared, #176 — DONE).** `saveTracks`,
  `removeTracks`, `createPlaylist`, `replacePlaylistTracks`, follow, etc. route
  through `SpotifyClient.gatedSend`, so a 429 on a write arms the same persisted
  cooldown a read does. iOS inherits this for free. Only the interactive
  playback PUTs + `getDevices` stay ungated (they consult `rateLimitRemainingMs()`).

**Cooldown is now an ESCALATING circuit breaker, not a flat 1 h (shared, #182).**
The shared `RateLimitGate` doubles the cooldown on each consecutive 429
(SpotifyClient: 1h→2h→4h→6h cap; resets on the first clean response). Rationale:
Spotify's abuse ban outlasts a flat 1 h, so a flat cooldown re-pokes on every
lapse and never clears (observed 12+ h on a quiet network). iOS inherits this —
just don't add a *second*, shorter local cooldown that would undercut it.

**Mirror the resolver rules (shared spec, #182) in `IosResolverCoordinator`:**
when a track already has a `spotifyId`, verify it via `getTrack` (returns the
source + artwork) and **do NOT also fire a Spotify search** — that doubled
Spotify volume per cached track on Android. And on a 429 during verify, **keep
the known Spotify ID as a source** (don't drop it) so the badge doesn't vanish
across a list. Full rule: `docs/agents/resolvers-and-metadata.md` → "Spotify Rate-Limit Gate — Abuse-Ban
Remediation".

**Last.fm `guardedGet` (shared, #183).** If Last.fm artist/charts/friends come
back empty on iOS, it's almost certainly the `apply(build)` receiver-binding bug
(a bare `crossinline build()` inside the Ktor `get {}` drops every param). Fixed
in `LastFmClient`; guarded by `LastFmClientParamsTest`. See `/CLAUDE.md` KMP
rules #12.

### Why iOS can't silently wake Spotify like Android (don't re-litigate)

Recurring question: "Android wakes Spotify silently — why can't iOS just do
what Android does?" It **cannot**, and not because we missed a trick:

- **Android's silent wake is an OS broadcast, not a Connect call.**
  `SpotifyPlaybackHandler.ensureSpotifyRunning()` sends a targeted
  `KEYCODE_MEDIA_PLAY` media-button **broadcast** to `com.spotify.music`
  (`sendBroadcast(Intent(ACTION_MEDIA_BUTTON).setPackage(...))`), which wakes
  Spotify's background `MediaBrowserService` with no UI. The Connect Web API
  (`startPlayback?device_id=…`) only runs **afterward**, once Spotify has
  registered as a device.
- **"Call Connect with its own device ID" can't wake a cold Spotify.**
  Chicken-and-egg: `startPlayback`/`transfer` can only target a device already
  in `GET /me/player/devices`. A killed Spotify isn't in that list, so there's
  no id to call, and the Web API has no "wake device X" endpoint. That's
  exactly *why* Android needs the broadcast first.
- **iOS forbids the broadcast.** App sandboxing blocks sending a media-button
  (or any targeted IPC) into another app's background service — there is no iOS
  equivalent of `sendBroadcast(setPackage("com.spotify.music"))`. The only
  inter-app mechanism is the URL scheme (`spotify://` / `spotify:track:<id>`),
  which **foregrounds** Spotify. The SDK's `authorizeAndPlayURI` foregrounds it
  too. So **there is no silent cold-wake on iOS by any path.**

**Resulting iOS contract:** silent when Spotify is already a live Connect
device (warm path controls it via Web API); one unavoidable foreground when
Spotify is cold (URL-scheme wake → poll → `startPlayback`, made reliable by the
background-task assertion in `resolveLocalDevice`). This is the best achievable;
the SDK does not improve the cold case. See
`docs/plans/2026-06-08-ios-spotify-app-remote-design.md` §0.

---

## Background playback / audio session (#322) — the Android port

Playback stopping when the app backgrounds (Spotify OR Apple Music) traced to a
single root cause: `IosAVPlayer.init()` did `setActive(true)` on a **non-mixable
`.playback`** `AVAudioSession` at launch and never released it. There is ONE
`AVAudioSession` per process, so holding it active-but-silent (we produce no
audio for external engines) (a) interrupted Spotify the instant the app became
active (`otherAudioPlaying` flipped true→false on `DID_BECOME_ACTIVE` in the
trace), and (b) made iOS suspend the app ~30s after backgrounding (`INTERRUPTION
type=began` with no `type=ended`), freezing polling/auto-advance and pausing
`ApplicationMusicPlayer` (whose controller is our process).

The fix is a **direct port of Android's external-playback survival** (`docs/agents/playback-and-handlers.md`
"External Playback Background Survival"; `PlaybackController` +
`PlaybackService`):

- **Per-engine session ownership** (`IosAudioSession` in `ContentView.swift`) —
  the category *options* are the load-bearing part, and they DIFFER per engine:
  - Local AVPlayer audio → `.playback`, no options (we own the route; activated
    in `IosAVPlayer.play()`, released in `stop()` — NOT at launch).
  - **Apple Music → `.playback` + `.mixWithOthers`** (`configureForAppleMusic`).
    AM needs our keepalive to stay alive in the background (see below), but the
    keepalive `AVAudioEngine` and `ApplicationMusicPlayer` then share ONE process
    session. On a NON-mixable session those two fight and **AM stutters ~once a
    second** (confirmed on-device with a SINGLE keepalive — so it was NOT the
    doubling). `.mixWithOthers` makes our engine register as *secondary* so it
    stops fighting AM. Cost: MusicKit force-resets the session (`options 1→0`)
    once on the first background — a one-time brief drop, far better than a
    per-second stutter. **Configure mixable BEFORE `keepAlive.start()`** so the
    engine comes up secondary. (Tried non-mixable to avoid the one-time hiccup;
    it re-introduced the per-second stutter — don't.)
  - **Spotify → `.playback` + `.mixWithOthers`** (`configureForSpotify`) — the
    iOS analog of Android's `handleAudioFocus = false`. Spotify plays in its OWN
    app, so our (silent-keepalive) session must not interrupt it; this is also
    what stops Spotify dropping out when Parachord returns to the foreground.

  Both external engines end up on `.mixWithOthers` — kept as two functions only
  for the distinct `SESSION_CONFIG context=…` log tag.
- **Silent keepalive** (`IosExternalKeepAlive`) — **BOTH external engines**
  (Spotify AND Apple Music). The iOS port of Android's `res/raw/silence.wav`
  loop **AND its partial WakeLock / WiFi lock**. A code-generated zero-filled
  PCM buffer looped at volume 0 through `AVAudioEngine` keeps
  `UIBackgroundModes: audio` satisfied so the app stays alive; iOS grants an
  actively-playing app both CPU and network, so there's no separate
  wakelock/wifi-lock to port.
  - **Spotify** plays in a separate app → without our background audio iOS
    suspends us and `startSpotifyPolling` stops → no auto-advance.
  - **Apple Music** renders OUT OF PROCESS (`RemotePlayerService`), so from
    iOS's background-execution view our app isn't "producing audio" either —
    WITHOUT the keepalive it gets suspended, the `IosMusicKitPlayer` tick loop
    freezes, and the track only auto-advances when you next foreground (an early
    #322 trace showed a track sitting idle in the background, advancing only
    ~12s AFTER `DID_BECOME_ACTIVE`). So AM needs the keepalive too;
    `applyEngineHandoff` calls `keepAlive.start()` for BOTH `.spotify` and
    `.musicKit`. WITH it, the final trace confirmed AM auto-advances fully locked.
  - **The once-a-second AM stutter was the DOUBLED keepalive** (a second
    coordinator ran a second `AVAudioEngine` on the same session), NOT the
    keepalive itself — the `AppPlayback.shared` singleton makes that impossible.
    (If a SINGLE keepalive still stutters AM on its non-mixable session, the
    fallback is `.mixWithOthers` for AM too — the 4b6a6dd trace showed
    mix-with-others + keepalive auto-advanced without the per-second stutter, at
    the cost of a one-time hiccup when MusicKit resets the session on first
    background.)
  **Resilience is load-bearing:** unlike Android's FGS + wakelock, an
  `AVAudioEngine` is stopped by the system on audio-route/config changes and
  interruptions; if it isn't restarted the app is suspended and auto-advance
  dies. So the keepalive observes `AVAudioEngineConfigurationChange` and restarts
  the engine, and `resumeActiveEngine` re-arms it (+ re-activates the session)
  after interruptions. Started/stopped on engine handoff (`applyEngineHandoff`).

  **DANGER — never reconnect a RUNNING `AVAudioEngine` on the config-change
  path.** `engine.connect(...)` on a running engine itself posts an
  `AVAudioEngineConfigurationChange`, so "reconnect on every notification" feeds
  itself into a loop that fires many times a second, thrashes the shared audio
  route, and **distorts other apps' audio (Spotify) badly enough to wedge the
  audio daemon until a device reboot** (hit once, #322). The graph is therefore
  attached+connected exactly ONCE (`buildGraphIfNeeded`, on a stopped engine),
  and the config-change handler only calls `startEngineAndPlay()` **guarded on
  `!engine.isRunning`** — restart-when-stopped can't re-trigger itself. Same
  guard on `restart()`. Don't "simplify" these guards away.
- **Interruption monitor** (`IosAudioSessionMonitor`) — resumes the active engine
  on `.ended + .shouldResume` (phone-call recovery), re-arming the session +
  keepalive for the external engines. There must be exactly one
  `QueuePlaybackCoordinator` process-wide (via the `AppPlayback.shared` singleton,
  below), so only one monitor is installed. (`installLifecycleMonitor: false` on
  the Dev-tab coordinator is belt-and-suspenders; `DevSmokeTestView` is
  `#Preview`-only and doesn't run in the app anyway.)
  - *During bring-up this class (plus a `PCAUDIO:`/`PCSPOT:` `NSLog` trace across
    the session/keepalive/Spotify/AM paths) instrumented the whole flow; the trace
    was removed once it confirmed the fix. If you're re-debugging background
    playback, re-add temporary `NSLog`s at the same points — a **doubled** trace
    is the tell that a second coordinator went live.*

**One coordinator, always — `AppPlayback.shared`.** `ContentView` binds the
`AppPlayback.shared` singleton, NOT a fresh `AppPlayback()`. On iPad
(`UIApplicationSupportsMultipleScenes = true`) a second window scene — or a
SwiftUI `@State` re-init — otherwise constructs a *second* `AppPlayback` →
second coordinator → doubled audio-session monitor, a second keepalive engine,
and a second `IosMusicKitPlayer` poll loop poking the SHARED
`ApplicationMusicPlayer` (that second AM poll loop was a suspect for the
once-a-second AM stutter). Two audio pipelines can't co-exist; there is exactly
one playback engine per process.

Background **auto-advance** works the same way on both engines: the app stays
alive on the silent keepalive, the per-engine poll loop detects the track end
(Spotify: `checkSpotifyEnd` advances ~2s early via interpolation, so it doesn't
even need a Web-API resync mid-cooldown), and `autoAdvance` starts the next
track over the Web API / MusicKit — no foreground. The next-track Spotify
`startPlayback` is the warm path (device already active), so it stays silent.
The bring-up trace CONFIRMED (#322) the app stays alive for Spotify locked — 4+
minutes of poll ticks with the screen off — AND that **cross-service Spotify→AM
auto-advance runs fully locked** (AM started ~4 min into background with no
`DID_BECOME_ACTIVE` in the trace). So the keepalive works for a separate-app
(Spotify) context too, not just Apple Music.

**Next-track Apple Music `Song` pre-fetch (perf, #322).** `play(appleMusicId:)`
turns the `appleMusicId` string into a playable MusicKit `Song` via
`MusicCatalogResourceRequest<Song>` — a ~1.6s network round-trip that the queue's
resolver cache does NOT cover (it stores the `appleMusicId`, but a `Song` is an
iOS-only type it can't hold). So `QueuePlaybackCoordinator.prefetchNextIfNeeded`
(driven off the 1s engine-agnostic tick) warms the next queued track's `Song`
in the last 30 s (the shared `NextTrackPreparation.shouldPrepareNext` window,
Android's, #594) — and `play()` uses
the cached `Song` (`IosMusicKitPlayer.prefetchedSong`, keyed by id) to skip the
round-trip. Measured AM start dropped ~3.1s → ~2.3s. A catalog lookup is a plain
REST call that never touches `ApplicationMusicPlayer`, so pre-fetching mid-playback
can't disrupt the outgoing Spotify or AM stream (unlike Android's WebView
`preload()` caveat). One-shot per current track; fires only when the next track
routes to AM. The remaining ~2.3s (queue-set + DRM buffer) is a tracked follow-up
(#336: pre-`prepareToPlay` on Spotify→AM only, unsafe for AM→AM).

**Retry the warm `startPlayback` on a transient failure while locked.** With the
screen locked, the Ktor PUT for the next-track warm `startPlayback` intermittently
THROWS a network error (`status=-1`, alongside `nw_protocol …udp` churn) — the
device is still valid, it's just a lock-time network blip. `startPlayback` retries
`502`/`-1` up to 3×0.8s. **Do NOT let a transient warm failure fall through to the
cold path**: cold wake foregrounds Spotify via `spotify://`, which can't happen
while locked, so a warm auto-advance would stall (the old track's interpolated
`pos` keeps counting past `dur` while nothing new starts). The retry keeps it on
the warm path so the advance succeeds silently.

**Key files:** `iosApp/Parachord/ContentView.swift` (`IosAudioSession`,
`IosExternalKeepAlive`, `IosAudioSessionMonitor`, `IosAVPlayer.play/stop`,
`QueuePlaybackCoordinator.applyEngineHandoff/resumeActiveEngine`).

---

## SoundCloud through its widget (#495, desktop parachord#1209)

SoundCloud plays in SoundCloud's embeddable widget inside a hidden `WKWebView`
(`IosSoundCloudWidget`, `SoundCloudWidget.swift`), engine `.soundCloud` in
`PlaybackRouter` / `QueuePlaybackCoordinator`. The API no longer gives full
tracks, so this is the only way to play one. Cross-platform details (the
shared page, desktop's module, previews counted as refused) are in
`docs/agents/playback-and-handlers.md` → "SoundCloud — the Widget".

- **Which upload resolves is the plugin's choice.** Both apps resolve SoundCloud
  through `soundcloud.axe`'s `resolve` (#598), which skips preview-only tracks
  and uploaders whose name only contains the artist's (parachord#1307). A failed
  search throws, so it's retried rather than recorded as a miss; on a 401
  `IosResolverRuntime` refreshes the sign-in once and asks again.
- **The page is shared with Android, byte for byte.** `Resources/soundcloud-widget.html`
  and `Resources/soundcloud-widget-player.js` are copies of
  `app/src/main/assets/js/`; an Android unit test fails if they differ. Edit
  Android's and copy. iOS loads the page with `loadHTMLString` (https base URL)
  and inlines the module in place of its `<script src>`; events come back
  through the `soundCloudBridge` message handler.
- **WebKit has its OWN audio session, separate from the app's.** The widget's
  audio plays under `com.apple.WebKit` (the GPU process). When a track ends,
  WebKit releases that session, and with the screen locked iOS refuses to
  activate it again ("can't stop others because it is in the background and not
  the NowPlaying app"): the next track "starts" (position moves) but is SILENT.
  Our `IosExternalKeepAlive` can't prevent this — it holds the app's session,
  not WebKit's. Fix: the page's `scHoldAudio(true)` plays a silent looping
  `<audio>` so WebKit's session never goes idle between tracks; `stop()`
  releases it unless `keepAudioSession` (a refused track, where another
  SoundCloud track may follow). Verified on an iPad: locked auto-advance from
  one SoundCloud track to the next plays.
- **Background otherwise rides on the Apple Music setup**: mixable session
  (`IosAudioSession.configureForSoundCloud`) + the silent keepalive, so the
  coordinator stays alive for the widget's `finish` and auto-advance.
- **WebKit can't hold its media-playback process assertion** (third-party apps
  lack `com.apple.runningboard.assertions.webkit`; logged at every play). The
  keepalive + `scHoldAudio` were enough on-device; if locked playback ever stops
  mid-track, look there first.
- **Lock screen = WebKit's, driven by the page's Media Session.** WebKit
  publishes the now-playing info for the page that's playing (otherwise the
  page's `<title>`, "Parachord SoundCloud", no artwork) and takes the buttons
  itself: `MPNowPlayingInfoCenter` / `MPRemoteCommandCenter` from Swift are
  ignored for this engine (verified on an iPad: only the Media Session handlers
  fire). So `scNowPlaying` sets the action handlers that relay play / pause /
  seek / next / previous to the coordinator (`onRemoteCommand`, `onRemoteSeek`),
  and our own scripts (`EmbedNowPlaying`, injected from Swift: the page itself
  stays byte-identical) set `navigator.mediaSession.metadata` (title, artist,
  album, the cover: its http(s) URL, then a `data:` URL once the app has
  downloaded it, as for Bandcamp below) and the position state: on play, pause, seek or a
  new duration, and every 5 s from the widget's progress. Not checked on a
  device or in the simulator (no SoundCloud sign-in there): whether WebKit
  publishes this top-level session or the widget iframe's. **Known gap:** WebKit shows
  ±10 s skip buttons instead of next / previous; nulling the page's
  `seekforward`/`seekbackward` handlers and disabling the skip commands on
  `MPRemoteCommandCenter` both had no effect.
- **A refused source falls through** to the next ranked one in `PlaybackRouter`
  (`onRefused`); in the car with no phone window at all, a source
  that would have to create the page is refused (see "Playback in the car").
  `playTrack(advancing:)` decides between "Playing via X", a
  silent skip (queue advancing or spinoff), and the `Notice` banner with
  "Open in SoundCloud" (`RootView`).

## Bandcamp through its embed (#513, desktop parachord#1231)

Bandcamp plays in its embedded player as the top-level page of a hidden
`WKWebView` (`IosBandcampEmbed`, `BandcampEmbedPlayer.swift`), engine `.bandcamp`
in `PlaybackRouter` / `QueuePlaybackCoordinator`. Cross-platform details (the
URL and state rules, the shared tracker, why there's no bridge) are in
`docs/agents/playback-and-handlers.md` → "Bandcamp — the Embed".

- **No message handler on this view.** Bandcamp's scripts run at its top level.
  The poll asks `bcState()` from outside, and `Resources/bandcamp-embed-control.js`
  is a byte-for-byte copy of Android's and desktop's (an Android unit test fails
  if Android's and iOS's differ).
- **In a window, or it never plays.** A view in no window stays at 0:00 (tested
  on WebKit for #513), so it's added to the key window, at `alpha 0.01`. In the
  car with no phone window at all it refuses instead (see "Playback
  in the car"): each track is a new page, so there's never one to reuse.
- **The audio-session hold lives in SoundCloud's page, and runs unmuted for the
  whole track.** See "SoundCloud through its widget": WebKit releases its session
  when a track ends, and iOS won't reactivate it locked. Each Bandcamp track is a new
  page, so a hold inside it would die with it. So `IosSoundCloudWidget` plays
  `scHoldAudio`'s silent loop in that page, which stays loaded, in a separate
  WebContent process. **Don't try to quiet it mid-track; both were tried on an
  iPad and the next track went silent:** stopped and restarted near the track's end
  (iOS won't start it again locked), and muted (WebKit counts a muted element as
  silent and interrupts it when the page isn't visible, logged as
  `MediaElementSession::visibilityChanged` / `beginInterruption`). The page carries
  the track's info too (`mirrorNowPlaying`), and its buttons route by `activeEngine`.
- **While paused, the Bandcamp page runs its own silent loop** (`__pcHold`). With no
  audio, iOS suspends the page's process, which drops the lock screen to "Not
  Playing" and leaves play with nothing to wake (seen on an iPad). It's in the same
  page as the player and started last, so WebKit shows this page's info rather than
  the hold page's. It's an unattached `Audio`, so desktop's `bcAudio()` can't find it.
  **Known gap:** while paused, the lock screen's position reads 0:00, the loop's own
  position (the track resumes from the right place). Reporting the real position
  each poll only made it bounce.
- **Lock screen and CarPlay:** WebKit publishes Now Playing from a page's Media
  Session, and shows whichever page updated last: this one or SoundCloud's
  holding page. Fixed scripts set it, each given one JSON object
  (`EmbedNowPlaying`): the track's metadata (title, artist, album, the cover the
  phone shows) in both pages, and the position (play, pause, seek, every 5 s)
  only in this one. The cover goes in first as its http(s) URL, then, once the
  app has it (through `PCImageStore`, a download capped at 5 s), as a
  `data:image/jpeg` URL of at most 512 px, if the same track is still playing:
  WebKit's own fetch of a redirecting cover (coverartarchive → archive.org)
  was the fragile step. **Known gap (iOS 18.3 simulator):** CarPlay still shows
  no cover there. WebKit hands MediaRemote the cover as TIFF data, and the GPU
  process logs `[MRArtwork] Failed to determine dimensions for provided image
  data` on every CarPlay artwork request (`CarPlayTemplateUIHost`: "No available
  artwork received"), whatever the source URL. On iOS 26.5 `mediaremoted`
  reported the cover's size (1200×1200), so it may be 18.x only; not yet seen
  on a CarPlay screen on 26.x or a device. Sent to the holding page, the position made it
  report the track as paused and take the lock screen back on each update. As a
  track starts, the holding page often updates last, so for about 5 s (until
  WebKit updates this page by itself) Now Playing shows its 1-second loop
  (0:01 / -0:00); a seek to the current position didn't make WebKit update
  sooner. After a resume WebKit kept showing the track as paused until the
  element was seeked, so the poll seeks it to where it already is
  (`__pcResync`). The paused-state silent loop is dropped on resume, not just
  paused. Checked in the simulator through `mediaremoted`'s log, not on a
  CarPlay screen. With no bridge, the button handlers only queue the command
  in the page, and the poll collects it; `drainRemoteCommands` accepts only the
  known commands and a finite position.
- **Refused:** falls through to the next ranked source in `PlaybackRouter`, as
  SoundCloud's does.
- **`cacheSchemaVersion` was deliberately not bumped** for
  `ResolvedSource.bandcampTrackId`. A bump re-resolves every track at once, which
  can trip Spotify's abuse window, and a cached source with no id has its id
  looked up from its page. A custom-domain page can't be, and stays refused until
  that entry is resolved again.

## Now Playing and remote commands (`NowPlayingPublisher`)

The lock screen, Control Center, AirPods and CarPlay's Now Playing screen all
read `MPNowPlayingInfoCenter` and send their buttons through
`MPRemoteCommandCenter`. `NowPlayingPublisher.swift` is the only Swift code
that touches either. The primary `QueuePlaybackCoordinator` owns it (the Dev-tab
smoke-test coordinator, `installLifecycleMonitor: false`, has none, since the
command center is process-wide). `IosAVPlayer` no longer touches either; it
reports play, pause, seek and a known duration through `onNowPlayingChanged`.

- **Commands go to the coordinator**: play, pause, toggle, next, previous and
  scrub call `togglePlayPause` / `skipNext` / `skipPrevious` / `seek`, so they
  act on whichever engine is playing. They used to call the AVPlayer directly,
  so a stray play during Apple Music or Spotify reactivated the local,
  non-mixable session. The ±15 s skip commands are off: while they were on, the
  lock screen showed skip buttons instead of next / previous for local files.
  The remote commands used to be registered by the AVPlayer only, so the command
  set Apple Music's lock screen shows (it may now offer next / previous where it
  offered ±15 s) changed when they moved to the coordinator. Not checked on an
  iPad yet.
- **Who publishes the info**, per engine:
  - Local files and direct streams (`.avPlayer`): the publisher, with title,
    artist, album, duration, elapsed, rate and artwork (`pcTrackArt`, through
    `PCImageStore`). Nothing is published until the player has an item, nor
    while a new track is starting (`isStarting`), when `currentTrack` is already
    the new one but the old one is still playing.
  - Apple Music: `ApplicationMusicPlayer`, natively. The publisher leaves the
    info alone.
  - Spotify: Spotify's app. Parachord's session mixes with others, so iOS
    shows Spotify's Now Playing (the CarPlay design's decision).
  - SoundCloud and Bandcamp: WebKit, from the page's Media Session (see the two
    sections above); their buttons come back through the pages.
  For Spotify, SoundCloud and Bandcamp the publisher clears the app's own info,
  so a stale local track can't show if their publisher goes away.
- **The direct-URL fast path in `playTrack` runs `applyEngineHandoff` too.** It
  used to switch `activeEngine` to `.avPlayer` without stopping the previous
  engine, so a Bandcamp page kept playing under the next track and kept the
  lock screen. `activeEngine` flips only after the handoff and a cancellation
  check, so a newer start during the handoff still sees the engine that was
  playing.
- **Play on a track no engine holds starts it.** A queue restored paused at
  launch (or given back paused, `setQueuePaused`) shows its track but loads
  nothing, and so does a track stopped because nothing could play it (the
  car's Spotify and unplayable-run cases below, a tapped track an embed
  refused with nothing else to play it, a tapped track with no source, a track
  nothing could start because nothing could reach the network, a stream
  AVPlayer couldn't start or that failed while playing). Each leaves the
  shared `LoadOnPlay` in `loadOnPlay` (`RESTORED` or `FAILED`, built with the
  shared `failedLoad`, `docs/agents/playback-and-handlers.md` → "Play loads a track nothing holds"),
  and it applies only while its track is the current one (`loadOnPlayTarget`).
  `togglePlayPause` (the phone's button, the remote play / toggle commands,
  CarPlay, the embed pages' play) then runs `playTrack(…, fromLoadOnPlay: true)`
  at the slot's position (`seekOnceStarted`) instead of resuming whatever the
  active engine last held. While a slot is set, `currentTime` / `duration`
  show it, a seek moves it (clamped to the track's length) and Previous past
  3 s sets it to 0 (`setLoadOnPlayPosition`, which also saves the resume
  position); no engine is touched. **The source:** a slot keeps the resolver
  picked by hand on the Now Playing deck (`pickedResolver`, from `playingPick`),
  and the retry is forced to it unless the cache no longer holds that source,
  when it re-selects. A failed deck switch (a forced resolver that isn't a
  slot's retry, `deckSwitch`) still leaves the playback that was going on as it
  was (shared `failedSwitchKeepsPlayback`, Android's rule too) and shows the
  shared `PlaybackMessages.couldNotSwitchTo`. While a deck switch starts, the deck shows the pick
  (`pendingSourcePick`, through the shared `pickerShownResolver`, read only
  while `isStarting`), never stamped onto the track, so a failed switch goes
  back to the real source; the play buttons spin on `isStarting`. **The direct-URL shortcut** (a track's `sourceUrl` with no cache entry)
  is only for a track with no resolver (an XSPF location, a direct stream, a
  sample) or one AVPlayer plays itself (`PlaybackRouter.avPlayerResolvers`); a
  track that names a service carries that service's page as its URL and always
  goes through the resolver. It also takes an empty cache entry on Play on a
  stopped local-file or direct track (`emptyEntryIsNone`).

  Which failures stop on the track is the shared `failedPlayAwaitsLoad`
  (`shared/.../playback/PlayFailure.kt`, Android's rule too): only an embed's
  refusal or a track with no source (`NO_SOURCE`) while the queue advances or a
  spinoff runs is skipped. **Offline** (`START_FAILED`): `IosMusicKitPlayer.play` reports
  `.failed` when the catalog request or `ApplicationMusicPlayer.play()` throws
  (`.unavailable`, which lets the queue move on, is for not authorized, not in
  the catalog, or a subscription MusicKit says can't play catalog content), and
  both calls have a time limit (`MusicKitDeadline`, 20 s and 30 s; a timeout is
  `START_TIMED_OUT`, and a play that starts after its limit is paused). When
  nothing plays and an Apple Music start failed, `IosNetworkStatus`
  (`NWPathMonitor`, which also drives the "No internet connection" banner,
  `PCOfflineBanner`, after the shared 2 s delay) says the device has no network,
  or the play-time resolve couldn't answer (#566), `playTrack` stops on the
  track with `PLAY_START_FAILED_MESSAGE`, even while the queue advances or a
  spinoff runs: the next track would fail the same way, and the queue used to
  skip through to its end. A failed retry keeps the restored track's resume
  position. **AVPlayer failures** (`IosAVPlayer.onPlaybackFailed`, once per
  item, from the item's `.failed` status or `AVPlayerItemFailedToPlayToEndTime`)
  go to `avPlaybackFailed`, booked only against the play that loaded the item:
  each `load(tag:)` carries the play's number (`playRequestCount`, through
  `PlaybackRouter.avLoadTag` on the routed path), a failure from an earlier play
  is ignored, and the player reports only for the item still loaded. Without
  this, a slow URL that failed while the next track resolved left a slot on the
  next track, and Pause then restarted it. `startAVPlaybackWhenReady(tag:)` also bounds hung `.loading` items using `PlaybackTimeouts.shared.AV_PRE_PLAY_STALL_POLLS` × `AV_PRE_PLAY_POLL_INTERVAL_MS` (~8.1 s) via `IosAVPlayer.failStalledLoad(tag:)` (`NETWORK`). Before an item started (a dead link, a hung/unreachable server, a broken file, except on a manual `deckSwitch` or 401/403 settings refusal), `avPlaybackFailed` falls through via `playTrack(..., fallbackSession: ...)` (using `SourceFallbackSession.forNextHop()` + `recordPrePlayPlayerFailure`) to the next cached source or a live re-resolve excluding failed resolvers; if nothing else plays, `.noPlayableSource` skips while advancing online (`SOURCE_FAILED`) or stops on the track at the aimed-for position with `unreachableStreamServerMessage` / `PLAY_START_FAILED_MESSAGE`; a URL that fails as it loads (`avFailedLoad`) isn't then
  taken as played by the routed path (unless superseded by a fallback `playTrack`). After it started it stops on the track
  and Play resumes where it stopped, under the 5 s / 10 s rule, with `PLAY_START_FAILED_MESSAGE`. A play that
  starts clears any slot left on its track. Airplane Mode was
  checked on an iPad for an earlier version of this (Bandcamp and SoundCloud
  sources: a tapped track and Next each stopped on their track, and Play
  started it once the network was back). The Apple Music `.failed` path, and
  whether `play()` can hang offline, haven't been seen on a device. A restored track resumes where it was when the
  app last ran (#567): the 1 s tick saves the position on a pause and every
  15 s while playing (`savePositionIfDue`, shared `PlaybackResumePosition`, its
  own `persisted_queue_position` key; not while a slot is set, which saves its
  own), `restoreQueue` reads it for the same track id into a `RESTORED` slot,
  and the first play starts there. AVPlayer seeks before play, Apple Music
  sets `playbackTime` after `prepareToPlay`, and Spotify sends `position_ms`
  (#657), so the opening isn't heard first. Only an engine that can't
  (the SoundCloud and Bandcamp embeds) is sought once it plays
  (`seekOnceStarted`, up to 60 s; skipped when the engine that played
  is one of those three). Under 5 s in, or within 10 s of the end, it
  starts from the top.
- **Checking it in the simulator.** The lock screen can't be photographed with
  `simctl`, but `mediaremoted` logs what it publishes:
  `xcrun simctl spawn booted log stream --level debug --predicate 'process == "mediaremoted"'`
  and look for `setting nowPlayingItem` (title, artist, `artworkAvailable`),
  `setting supportedCommands` and `computedNowPlayingClient`. The app is one
  client (`com.parachord.ios`), WebKit another (`com.apple.WebKit.GPU/com.parachord.ios`),
  and WebKit's wins while it plays. The publisher itself logs `NOWPLAYING
  published …` on each change.

## Playback in the car (`CarPlaySession`)

`CarPlaySession.shared.isConnected` (`CarPlaySession.swift`) is set by the
CarPlay scene delegate (`connected()` / `disconnected()`). While it's true a few
rules change; with it false every path is the phone's.

- **SoundCloud and Bandcamp need a phone window.** Their web views live in the
  phone's key window, which should keep playing them with the phone locked or
  another app in front, as on the phone (seen in the simulator with Settings in
  front; **unverified on a locked device** for a fresh car tap after a Spotify or
  Apple Music play, when no `scHoldAudio` hold is running and iOS may refuse
  WebKit's audio session, so the track could "start" silent). Only when the car launched the app and the
  phone never showed it is there no phone window scene at all (iOS won't open
  one from the background); with the car connected and no connected phone
  window scene with a key window, `blocksEmbeds` is true:
  - Bandcamp loads a new page per track, so `IosBandcampEmbed.ensureWebView`
    always refuses (reason `page`).
  - SoundCloud refuses only when `IosSoundCloudWidget.ensurePage` would have to
    create the page. A page that already exists (kept alive by `scHoldAudio`)
    plays as on the phone, and if the widget can't start the track its own
    refusal timeout still moves on.
  A refusal sends the router to the next source as for any refused embed. With
  the app open on the phone both play as usual.
- **Spotify never opens the Spotify app.** `IosSpotifyConnect.play` shows no
  device picker, ignores a saved device, and uses only the phone's own Spotify
  device (`isLocalRealDevice`), already listed by `getDevices`. If it isn't
  listed, the source fails at once: no `spotify:` wake, no polling. The warm
  path is taken only when its cached device is the phone's own
  (`lastResolvedIsLocal`, set from `isLocalRealDevice` on the device that
  played, whichever path found it), so a remembered speaker at home, or another
  phone that a post-wake poll accepted, isn't used. A car play doesn't write
  the preferred device either.
- **A track only Spotify could play stops, it isn't skipped.** When the router
  tried Spotify (`onSpotifyFailed`) and nothing else played, `playTrack` halts
  the old engine, keeps the track on screen and sets `notice` to
  `CarMessages.OPEN_SPOTIFY_ON_PHONE` (Android Auto's wording, shared). Play
  retries it once Spotify is open. This applies even while the queue is
  advancing, so a Spotify-only playlist doesn't skip to its end.
- **A run of unplayable tracks stops.** When the car launched the app and the
  phone never showed it, a Bandcamp or SoundCloud-only playlist can't play a
  single track, and on a locked phone their fresh starts may fail too; the queue
  used to skip silently to its end. `CarUnplayableRun` (shared, Android Auto
  uses it too) counts tracks in a row the queue skipped because no source could
  play them. A track that starts, an explicit play (a tap, or Play on a stopped
  track; not the queue moving on) and a car connecting each start the run over:
  `failed(carWithoutPhone:connection:)` is given `CarPlaySession.connectionCount`
  and resets itself when it changes. While
  `phoneAppNotInFront` (car connected, Parachord not in front on the phone:
  locked, behind another app or never shown; wider than `blocksEmbeds`) the third
  (`CAR_UNPLAYABLE_RUN_LIMIT`) stops on that track, as the Spotify case does,
  with `CarMessages.OPEN_PARACHORD_ON_PHONE` ("Open Parachord on your phone to
  play these tracks"). Play retries it. A track tapped in the car whose
  SoundCloud or Bandcamp embed was refused for having no window (`page`) or
  didn't start (`unplayable`) gets the same message, not the phone's "only plays
  on its own site"; a `preview` refusal keeps SoundCloud's own message. With the
  car disconnected, or the phone app open, the queue skips on as on the phone.
- **Testing without a car.** Call `CarPlaySession.shared.connected()` from a
  temporary hook (never commit one), or open the CarPlay simulator. With the
  app behind another app, Bandcamp and SoundCloud play as on the phone; the
  refusal (`… car connected with no phone window, refusing`, then the next
  source) needs the car to launch the app with no phone window scene: quit the
  app, then open it from the CarPlay screen without touching the phone. With
  the app not in front, three tracks nothing could play stop with the car
  message.
  The Spotify rules need a device with Spotify installed.

## The CarPlay screens (`iosApp/Parachord/CarPlay/`)

CarPlay shows the same library as Android Auto: the root is a
`CPTabBarTemplate` of four tabs, Home, Recommendations, Collection and
Playlists, drawn from the shared `CarBrowse` root with desktop's tab icons
(shared `carTabIcon` / `carTabAppIcon`, rendered through `PCIcon`). Re-selecting
a tab refreshes it. Home is Collection Radio (when the collection has tracks), Jump back in, Made from your
listening, Your playlists, Fresh Drops, Critical Darlings and On air now; a
Home or Recommendations tile plays on tap, or, with Settings → CarPlay → "Tapping a
tile on Home or Recommendations" set to "Opens its page" (shared `CarHomeTileTap`,
`GeneralTab.carPlaySection`), a Home playlist, Recent Loves or an album opens its
page (an album you don't have lists the tracks it would play), and every
Recommendations tile opens one (an artist's page, an album you have, else the
tracks it would play); mixes and Collection Radio always play; the Playlists tab always opens a playlist;
Collection lists Collection Radio (when the collection has tracks), Artists, Albums, Tracks (Shuffle, then every
song A-Z) and Friends. Friends is the phone's Recently Active list (shared
`CollectionSort` `ACTIVE`: played something in the last 14 days, newest first),
plus anyone on air; each row's detail line is their service ("Last.fm",
"ListenBrainz", then the track while on air, and the username after the service
when two rows share a name, shared `carFriendListSubtitle`), with their avatar.
A friend's page offers Listen Along (while on air), Play recent listens and a
"Top tracks · This week" section ("Top tracks · This month" when their week was
empty, shared `carTopTracksTitle`); a cover found after the page was drawn shows
at once while the page is on screen (`CarBrowseTemplates` watches the shared `onChildrenChanged` through `IosContainer.watchCarChildrenChanges` and rebuilds that tab or pushed list). Playlists
lead with Loved Songs. Album and artist
pages are the same too. The rows, their order and caps, and what a tap plays all
come from the shared `CarBrowse` (`shared/.../car/CarBrowse.kt`), which Android
Auto renders too. The Swift side only draws it. Siri ("play X on Parachord", #932)
goes through the shared `CarVoice`, handled by `Siri/SiriKitPlay.swift` in the app
itself (no extension): `SiriAppDelegate` only hands Siri that handler and does no
start-up work. `SiriKitPlay.swift` forwards `INMediaSearch`'s `mediaName`,
`artistName`, `albumName`, `mediaType` (including `.genre`), `genreNames`,
`moodNames`, `sortOrder`, `reference` (`.my` / `.currentlyPlaying`), and
`releaseDate` year range (as non-boxed `Int32`, `0` = unset) to
`IosContainer.siriMatch`, and maps `CarVoiceKind.tracks` to `.station` (seeds
are verified via `findRequestedTrack` inside `CarVoice.play(match)`). When
Shuffleupagus couldn't answer (error, timeout, or 30-min quota/key backoff) and
normal search also misses, `IosSiriMatch.aiUnavailable` carries
`CarMessages.VOICE_AI_UNAVAILABLE` and `SiriKitPlay.swift` posts it to
`coordinator.notice` (`showInCar: true`, presented as a CarPlay alert by
`CarNowPlaying`) alongside `.unsupported(forReason: .serviceUnavailable)`.
Settings → CarPlay (`GeneralTab.carPlaySection`) also exposes the shared
Shuffleupagus voice-intent toggle (`car_voice_ai_intent`, default ON, copy from
`CarSettingsCopy`). Siri doesn't run in the simulator's CarPlay window, so test it on a
device. See `docs/agents/car-auto-carplay.md` → "Siri".

- **Scene.** `Info.plist` declares only the CarPlay role
  (`UISceneConfigurations` → `CPTemplateApplicationSceneSessionRoleApplication`
  → `$(PRODUCT_MODULE_NAME).CarPlaySceneDelegate`). The phone's window scene
  stays SwiftUI's `WindowGroup`, which needs no manifest entry; the phone app
  launches as before. On connect `CarPlaySceneDelegate` calls
  `CarPlaySession.shared.connected()`, starts `AppBootstrap.shared.start()` and
  sets the root list; on disconnect it calls `disconnected()`. The root is read
  from the database and doesn't wait for the bootstrap; a tap does. `CarPlaySceneDelegate`
  calls `IosContainer.warmCarContent()` after `AppBootstrap.shared.start()` while still
  connected (never on phone-only launches) so Recommendations, Home mixes/feeds, and
  friend activity warm on CarPlay launches and `carRecommendationRefreshSignals`
  / `carHomeRefreshSignals` feed `carChildrenChanges` whenever results, weekly mosaics,
  or Settings/plugin config updates land.
- **Lists** (`CarBrowseTemplates`). Rows come from `IosContainer.carChildren`
  (`CarBrowse.children`). Each run of rows with one `CarItem.group` ("Albums"
  on an artist page) is a `CPListSection` with that header, Android
  Auto's group-title hint. A row with no cover shows the symbol for the shared
  `carPlaceholderArt` (music, artist, playlist, play, shuffle), so a Play row
  (an album's Play, an artist's Play top 10 tracks) and a Shuffle row read as
  buttons. A browsable row pushes its children; a playable row
  calls `carPlayRequest` (`CarBrowse.playRequest`), then
  `AppPlayback.shared.coordinator.setQueue(…, shuffle:)` with a context from
  `carPlaybackContext` (the playlist, "Loved Songs" or "Collection Radio", so
  the phone's Now Playing names it and a Listen Along sees the takeover), and
  pushes `CPNowPlayingTemplate.shared` unless it's already on top. A null
  request (a stale id, or nothing to play) plays nothing and pushes nothing,
  but no longer goes unremarked: the row asks `IosContainer.carPlayMessage`
  (the shared `CarBrowse.tap` → `CarTap.Say` text — "Nothing by X to play" from
  the artist rule, `CarMessages.NOTHING_TO_PLAY` otherwise) and presents it as a
  `CPAlertTemplate`, so a tap the car can't satisfy says why (#937; Android
  shows the same text as a `Toast`). Only the latest tap plays: a
  new tap or a disconnect cancels one still waiting (a cold launch waits for
  the bootstrap), and the play is dropped if the car is gone by then. Rows
  beyond `CPListTemplate.maximumItemCount` are dropped; an empty list shows a
  disabled "Nothing here yet" row, and `IosContainer.warmCarContent()` refreshes
  `homeSources` on `configEpoch` changes and notifies `carRadioAvailabilityParents`
  when collection availability changes. That limit was 500 in the simulator, so a
  500-track playlist shows its Shuffle row and 499 tracks on CarPlay (Android
  Auto shows all 500).
- **Now Playing** (`CarNowPlaying`). Started by the scene delegate, it
  follows the coordinator once the bootstrap has made it, and stops on
  disconnect. CarPlay draws the track and transport from Now Playing info
  (`NowPlayingPublisher`, or WebKit / MusicKit / Spotify per engine); this adds:
  - **Buttons** from the shared `carNowPlayingButtons` (Android Auto's): the
    heart (`heart` / `heart.fill`) adds the playing track to the collection or
    removes it, as the phone's heart does; Spinoff uses the phone's Spinoff
    fork (`SpinoffFork`), the fork cut out of a filled disc while a spinoff runs
    (`SpinoffForkActive`) and already while its pool loads (15 s or more, with
    no other sign in the car that the tap took, #551), and calls
    `SpinoffController.toggle()`; a tap while the pool loads is ignored, and it's
    hidden when the track has nothing similar. No buttons while nothing plays or
    before the collection has answered. A heart tapped on the phone updates the
    car (`watchTrackInCollection`). Images are drawn at
    `CPNowPlayingButtonMaximumImageSize` (20×20 pt in the simulator) as templates.
  - **Source** (the shared `SOURCE` button, shown when the deck has two or more
    sources, `availableResolvers`): a "Play from" list of them in the user's
    order, the playing one marked; a tap calls `switchResolver` and pops back.
    Android Auto's button steps to the next source instead, since its custom
    actions can't open a list.
  - **Up Next** (`isUpNextButtonEnabled`): a list of the queue (title, artist,
    artwork through `CarArtwork`), refreshed while it's open; a tap calls
    `playFromQueue` and returns to Now Playing. During a spinoff or Listen Along
    it's "Your Queue" with disabled rows (Listen Along's suspended queue), as
    the phone dims it. A list's title can't change, so a spinoff that starts or
    ends while it's open swaps in a new list (pop + push, no animation). Its
    artwork loads stop once it's popped (`templateDidDisappear`, forwarded by
    `CarBrowseTemplates`, the interface controller's one delegate).
  - **Alerts:** a new `notice` shows as a `CPAlertTemplate` with OK, one at a
    time. It stays until the driver taps OK, or until a different notice
    replaces it: that alert is dismissed, then the new notice shows if it's
    one for the car. `notice` going nil doesn't dismiss it: the phone's banner
    clears `notice` after 3.5 s (8 s with an action), and the car alert must
    outlast that. OK clears the phone's banner too. A notice from before the car connected isn't shown, and
    `Notice.showInCar = false` ("Playing via X") stays on the phone, as Android
    Auto shows only errors.
  - **The heart acts only on the track whose state it shows**: a tap between a
    track change and the new track's collection answer does nothing. The track is
    told apart by the shared `SavedSongs.heartKey`, as every heart's watch is (#1013).
- **Artwork** (`CarArtwork`). Every row but a Play or Shuffle row loads its own picture (shared `carRowShowsOwnArtwork`: covers, artist photos, friends' avatars, Recommendations tiles). Loaded after the list shows, four at a time.
  Once the list is popped no new loads start; ones already in flight finish.
  http(s) and `file://` URLs go through `PCImageStore`, then a car-sized copy
  is kept in memory. A track whose own URL fails falls back to its resolved
  sources' art (`pcTrackArt`); anything else keeps an SF Symbol. Only a
  definite miss (a missing file, HTTP 404/410, data that isn't an image) is
  remembered for the session; a cover that failed offline or timed out is tried
  again next time. Playlist mosaics are absolute `file://` paths that go stale
  when the app container moves; a missing file is a miss, not an error.
- **Entitlement.** `com.apple.developer.carplay-audio` is in
  `Parachord.entitlements`, for simulator and device builds alike. Apple
  granted it, and it's enabled on the `com.parachord.ios` App ID (developer
  portal → Identifiers → Additional Capabilities → CarPlay Audio App).
  Automatic signing puts it in the provisioning profile; if a device build
  says the profile lacks it, refresh the profiles (Xcode → Settings → Accounts
  → Download Manual Profiles). The share extension doesn't need it.
- **Opening the CarPlay simulator.** Run the app in the iOS simulator, then in
  Simulator choose I/O → External Displays → CarPlay (bring Simulator to the
  front first: the item was greyed out with it in the background). To test a
  CarPlay-only launch, terminate the app first, then tap Parachord on the
  CarPlay screen; the app starts with no phone window.
- **Simulator workflow notes.**
  - **Use an iOS 18 simulator** (e.g. iPhone 16 Pro, iOS 18.3). The iOS 26.5
    simulator's CarPlay shell froze and ignored clicks. Xcode 26 won't build
    for an 18.3 destination, so build with this guide's 26.5 command, then
    `xcrun simctl install <18.3-udid> <…/Debug-iphonesimulator/Parachord.app>`
    — the 26.5-built app runs on the 18.3 simulator. (`generic/platform=iOS
    Simulator` fails: it also links x86_64, and `Shared.framework` is arm64.)
    A new simulator starts with an empty library; copy the app's data
    container (`xcrun simctl get_app_container <udid> com.parachord.ios data`,
    `Library/Application Support` + `Library/Preferences`) to bring one over.
  - **Screenshots:** `xcrun simctl io booted screenshot --display=external <file>`
    captures the CarPlay display headlessly (then `sips -Z 1400`).
  - **Reinstalling the app while CarPlay is connected** closes the app and the
    car returns to its home screen; open Parachord on the car screen again.
  - **A stuck CarPlay window** reconnects after I/O → External Displays →
    Disabled, then → CarPlay.
  - **Covers in Now Playing:** the iOS 18.3 simulator's WebKit can't use Media
    Session artwork ("Failed to determine dimensions"), so SoundCloud and
    Bandcamp covers don't show in CarPlay Now Playing there (see the known gap
    under Bandcamp).

## Plug-in switches and the account row (#707)

The Plug-ins sheet follows desktop's (`docs/agents/plugins-axe.md` → "Plug-in status, the
account row and the plug-in switches"). A music plug-in shows **Enable X**
(`active_resolvers`) and, while it's on, **Play from X**, **Use metadata from X**
and **Use recommendations from X**; a meta-service's own on/off (`disabled_plugins`)
is its "Enable X", with "Use recommendations from X" under it when it offers them.
Labels, hints and visibility come from `IosContainer.pluginSheet` (the shared
`PluginSwitch` rules, flattened to `IosPluginSheet`); `setPluginSwitch(kind:id:on:)`
writes the three lists. Signed out (#782, desktop parachord#1615: shared
`signedInMap` over `hostSignedIn` / `hostSignedOut`, which stay empty until
`loadAll` has read the tokens, `hostChecked`), Enable (`IosPluginSheet.enable`)
and the three are drawn `locked`, off, "Sign in to X first"; `switchRow`'s
binding ignores a set while locked. A plug-in that needs a sign-in
(`IosPluginSheet.accountFirst`) shows its account row and service section before
Enable. In the priority list an active signed-out plug-in (`signedOutOrder`) is
an unnumbered greyed row saying "Sign in" (`IosContainer.pluginTileOrder`).
The priority list numbers only the plug-ins that play
(`playingOrder`); one on but not playing (`ResolverPrefs.notPlaying`, from
`PluginStatusStore.notPlaying`) sits under them unnumbered with
`pluginTileStatus`'s line, keeping its `resolver_order` slot. Saving the order
also saves `resolver_order_memory`, and a re-enabled plug-in goes back where it
was ranked (`ResolverOrderMemory.insertRemembered`). Badges, the deck's sources,
greyed rows and selection (`resolverScoring`'s `getNotPlaying`) leave the list
out. The account row (status line, Sign in / Sign out) shows for a plugin with
`capabilities.status`: Amazon Music, which loads on iOS since the web-session
bridge landed (#779, "The webSession host bridge" below); its Sign in opens the
web-session sign-in sheet. iOS has no Widevine, so it plays Amazon's purchases
through the plug-in's plain stream (`getStreamUrl`, amazonmusic 1.23.0, desktop
parachord#1613; "Plug-ins played through getStreamUrl" below). An Amazon build
with no `getStreamUrl` is in the not-playing list with "Search and links only"
and a locked Play from (shared `hostCannotPlay`, `HostPlayback.IOS`). A purchases-only plan (`ownedOnly`,
#1494) keeps the plug-in numbered, with `pluginTileStatus`'s label in place of
"Connected"; entering it drops the resolver's saved sources
(`IosTrackResolverCache.clearResolver`, called by the shared
`PluginStatusStore` through `IosContainer.resolverSourcesClearer`, which
`AppBootstrap` sets; `docs/agents/plugins-axe.md` → "A plan that plays only what the
account owns").

A meta-service that edits its own settings in the sheet and answers a chat
(customllm, #398) does **not** use that `disabled_plugins` toggle: `usesAiSwitch`
picks desktop's `config.enabled` instead, drawn as `AiServiceSwitchRow`, which
reads the state when the row appears (`IosContainer.pluginAiSwitch`) and again
whenever the saved fields change (`pluginFieldFingerprint`) — a key just entered
unlocks it. A late read is dropped by a generation counter, since cancelling the
row's Swift `Task` doesn't cancel the Kotlin suspend behind it.

The sheet's generic field editor (`docs/agents/plugins-axe.md` → "Plugin settings") draws
each field by the shared `PluginFields.control`: a `Picker` for a closed list, a
free-text model id with its models as a `Menu` of suggestions when the manifest
allows custom, `.numberPad` for a number, password fields with Show/Hide. Its
model list comes from `IosContainer.pluginModelOptions` (the plug-in's
`listModels`, else its `fallbackOptions`); **Save awaits the save before
refetching** (`savePluginFieldsAwait`, then `loadModels()`) — refetching from a
fire-and-forget save listed models from the old base URL. The chat offers the
`.axe` AI plug-ins beside the native three (`IosContainer.aiChatProviders`, the
shared `AiPluginProviders`), re-read every time the screen opens, and sends
through the shared `AxeAiProvider` with the plug-in's own config.

Under the switches, while Enable is on, a music plug-in's sheet shows a
**Playback quality** line (`IosPluginSheet.qualityTitle` / `qualityDetail`, the
shared `PlaybackQualityLine` with `PlaybackPlatform.IOS`). On iOS it always says
who else sets it: Apple Music "Set in iOS Settings" (MusicKit's
`ApplicationMusicPlayer` follows Settings › Music › Audio Quality, not
`playback_quality`), Spotify "Set in the Spotify app", SoundCloud and Bandcamp
"Set by its player", Subsonic "Set by your server", local files "Plays the file
as it is". iOS has no Settings › Playback Quality section and no plugin DRM
engine, so nothing follows the tier and Now Playing shows no format badge yet; the
classification and label/badge rules (`carAudioFormatFor` / `CarAudioFormat`) are shared for when one lands.

## Plug-ins played through getStreamUrl (Subsonic, Amazon's purchases, #670)

The html5Stream engine on iOS (`docs/agents/plugins-axe.md` → "Plugin settings + the
html5Stream engine" and "A plain stream beside the pair"). All the rules are
shared; iOS supplies AVPlayer and the sheet.

- **Routing is by capability and method, never by id.** `PlaybackRouter`'s
  `playsThroughStreamUrl` case (`IosContainer.playsThroughStreamUrl`, shared
  `playsThroughStreamUrl(info, HostPlayback.IOS)`): an `html5Stream` plug-in,
  or a Widevine plug-in that also implements `getStreamUrl` (iOS has no
  Widevine engine). `IosContainer.pluginStream` asks the plug-in at play time
  (`PluginManager.requestStreamUrl`, the unique-key poll) and answers an
  `IosPluginStream`: `play` with the URL, `settings` (stops immediately without fallback with `checkPluginSettingsMessage`; `PlaybackRouter.playPluginStream` returns `.stop`), `startFailed` (falls through via `SourceFallbackSession.recordPluginStreamFailure` to other sources / live re-resolve excluding failed resolvers, stopping with `PLAY_START_FAILED_MESSAGE` or auto-skipping when advancing if nothing else plays), or
  `refused` (another source, else the plug-in's words; `refusedMessage`), or
  `notSignedIn`, which the router's `signInFirst(resolver, hasOther)` turns
  into the sign-in prompt when the shared `PluginSignInPrompt` would ask
  (`docs/agents/plugins-axe.md` → "A play refused as not signed in asks to sign in"; `RootView`'s
  alert, the coordinator's `askToSignIn`), else a refused source. With a later
  source from another plug-in (`hasOther`) nothing is asked: the plug-in leaves
  playback (`signedOutWithOtherSource`, `.moveOn`; `.retry` is its hiccup rule,
  once) and the played source's notice says "You’re signed out of X. Playing
  via Y." with Sign in (`signedOutFallbackNotice`, `Notice.signInResolver`).
  A tapped track whose only source is a signed-out plug-in asks to sign in from
  the `.noPlayableSource` branch (`signedOutTrackResolver`,
  `promptSignInForSignedOutTrack`). See `docs/agents/plugins-axe.md` → "A signed-out plug-in
  leaves playback".
- **The URL lives for one play.** It goes to `IosAVPlayer.load` and nowhere
  else: the track, the resolver cache and the saved queue carry only the
  placeholder (`subsonic:track:<id>`), and the log line is
  `PluginStreamUrl.redact`ed. `IosResolverRuntime.resolveOne` keeps url-less
  results under that placeholder and keeps a stream plug-in's `pluginFields`
  (Amazon's ASIN), which `pluginStreamTrackJson` hands back as
  `sources[<id>]`.
- **Failures.** A 401/403 recorded for the failed item
  (`IosAVPlayer.failedHttpStatus`, which for a plain URL only the stream
  cache's loader fills in) for an html5Stream plug-in shows
  `checkPluginSettingsMessage` without falling through; `JsPolyfills` (`pluginFetchSession`, `PlaybackTimeouts.shared`: 8 s request / 12 s resource) backs default `window.fetch` (including helper methods) so resolve/search/stream calls fail fast while `LONG_FETCH_METHODS` bind `window.__parachordFetchLong` to `longFetchSession` (60 s / 120 s) for AI, sync, recommendations, metadata, and concerts, and `startAVPlaybackWhenReady` bounds stalled `AVPlayerItem` loads to ~8.1 s (`failStalledLoad`), so unreachable servers fall through to other sources via `avPlaybackFailed` (`NETWORK` / `502`/`503`/`504`) and `PlaybackRouter.onSourceTriedFailure`.
- **A dead id heals (#980).** `IosContainer.pluginStream` probes the URL
  before it plays (html5Stream only) and re-asks the plug-in once per track
  and plug-in (`docs/agents/playback-and-handlers.md` → "A dead stream source
  heals"). `avPlaybackFailed` (item not started) maps the error with
  `iosStreamFailureKind` (an HTTP status through the shared
  `streamFailureKindForStatus`): `NSURLErrorDomain -1100` is gone, and so is
  CoreMedia's -12938 under it, 502/503/504 are network (skipping stale recovery and falling through directly), AVFoundation
  -11828 / -11829 is not audio, and -11850 is not audio when no status is
  known; with no stream cache a 403 looks like a 200 XML body and re-asks once.
  A recovery saves through `setStaleSourceSaver(cache:, currentTrack:)`
  (shared `RecoveredSourceSaver`: `IosTrackResolverCache.replace`, the rows,
  the queue, then the current track; `ContentView` then calls `syncSnapshot()`
  so Up Next and the persisted queue pick up the healed copies). `recoverStaleStream` runs only when online for `NOT_AUDIO` / `GONE`, and carries forward `fallbackSession` (`SourceFallbackSession`) if recovery finds nothing. The re-ask
  finishes and saves even if the play moved on meanwhile. The attempt lasts
  for the life of the app process. `playPluginStream` returns `.next` for a
  dead source with nothing new, so the router tries the next ranked source
  with no notice; the stale message shows only when none is left (and a live re-resolve excluding failed resolvers ran if needed). AVPlayer
  reaching playing clears the track's attempt. A failed deck switch keeps the playback, as for
  every source.
- **Settings.** A plug-in whose fields the app doesn't set up itself
  (`PluginUserConfig.usesGenericSettings`) gets `PluginFieldsSection`: its
  fields, Save, Test connection (`IosContainer.testPluginConnection`, the
  plug-in's own search). Passwords go to the Keychain; `PluginUserConfig`
  caches the configs in memory until a save. Unconfigured, its disabled row
  reads "Set up" (`SettingsViewModel.needsSetup`).
  Once configured it shows "Credentials saved" under the fields
  (`CREDENTIALS_SAVED`). A plug-in's own switches (`settings.switches`, #992:
  Subsonic's "Report plays to your server" and "Send the password itself")
  show as nested rows after its fields while it's on (`ownSwitchesSection`,
  `IosContainer.pluginSwitchRows` / `setPluginOwnSwitch`, the shared
  `PluginSwitches`); see `docs/agents/plugins-axe.md`. A plug-in with `capabilities.playlists` also gets a
  Playlists section (`PluginPlaylistsSection`, #872; `docs/agents/plugins-axe.md` → "A
  server's playlists in its sheet"): it asks the import question itself,
  since `RootView`'s import alert can't present over Settings.
- **`active_resolvers` must hold it.** iOS's coordinator asks only active
  resolvers, so `savePluginConfig` adds it when the save leaves it configured
  and removes it when the config is cleared (shared
  `activeResolversAfterConfig`), and `AppBootstrap` calls
  `seedConfiguredPluginResolvers` once the plug-ins have loaded (once per
  plug-in, `plugin_active_seeded_<id>`, so turning it off sticks).
- **Bundled.** `subsonic.axe` is in `Resources/axe-plugins/` (a folder
  reference, no pbxproj entry per file); `BundledPluginCopiesTest` fails if the
  two apps' bundles differ. Its `minAppVersion.ios` is 0.3.0, iOS's
  `MARKETING_VERSION` since this change. Its logo is `ServiceLogoSubsonic`;
  `pcResolverBadges`' fallback order puts it after `localfiles`.
- **`IosAVPlayer` is `@Observable`.** Now Playing reads its time, length and
  play state through the coordinator; #387 had moved the attribute onto
  `IosVolumeOffsets` (inserted between it and the class), so every AVPlayer
  play's button, bar and times sat still until something else redrew them.
- **Checked in the simulator** (iPhone 18 Pro, a Prime account): Pinegrove's
  "Overthrown" and "Size of the Moon" (purchases) play from Amazon Music on
  AVPlayer, and with Now Playing open the button, bar and times follow
  through Next and Previous, and scrubbing forward and back moves both the
  audio and the bar. **Not checked:** a real Subsonic server. Plain-http servers stay refused (`PluginStreamUrl.isPlayable`), so
  no local-network permission is needed.

## A plug-in's FairPlay HLS (#794, desktop #1627)

iOS plays a plug-in's DRM pair as FairPlay HLS (`docs/agents/plugins-axe.md` → "On iOS the same pair plays as FairPlay HLS"). Shared: the `__pcDrm` JS (asked with `hls-fairplay`), the reply parser, the outcome rules, the manifest retry, the plain-stream fallback. iOS supplies AVFoundation:

- **Router:** `PlaybackRouter`'s `playsThroughFairPlay` case, ahead of the stream case. `playFairPlay` opens the session (`IosContainer.openFairPlay`), loads the HLS on `IosAVPlayer.load(fairPlayURL:cookies:keys:…)` (the playlist's cookies as `AVURLAssetHTTPCookiesKey` on its host; other headers can't be sent and are logged by name) under a tag of its own (`-1`), and waits up to 30 s (`fairPlayStartTimeoutSec`) for a licence AND the item ready. It doesn't play: the coordinator starts it during the engine handoff, so the engine before it never plays over a failing start. On success `retag` hands the item to the play. A plan or sign-in refusal is a refused source (the sign-in prompt, #775); any other failure follows the shared `drmPlainStreamFallbackAllowed` flag (`allowPlainStreamFallback` carried from `IosContainer.openFairPlay` and `relayFairPlayLicense` through `IosFairPlayKeys.refused` and `PlaybackRouter.swift`), playing the plug-in's plain stream when allowed (`playPluginStream`) and skipping it on `budgetExpired`, plan refusal, sign-in refusal, or supersession, else moving to the next source.
- **Keys:** `IosFairPlayKeys` (`FairPlayKeys.swift`): an `AVContentKeySession` (`.fairPlayStreaming`) that builds the SPC with the plug-in's certificate (the `skd://` id as the content identifier, protocol version 1), relays it (`IosContainer.relayFairPlayLicense`, the plug-in's `relayLicense`) and hands the CKC to AVFoundation. Its `state` (waiting, licensed, refused, failed) is what the router waits on. Never logs the SPC, the CKC, the URL or a cookie.
- **The simulator has no FairPlay**: `AVContentKeySession(keySystem: .fairPlayStreaming)` throws an Objective-C exception there (Swift can't catch it; it crashed the app once). `AppBootstrap` sets `IosContainer.fairPlayAvailable` from `IosFairPlayKeys.isAvailable` (false in the simulator), and `iosPlaybackPaths` then leaves FairPlay out, so a plug-in's plain stream plays first, as before #794; `IosFairPlayKeys.init` also refuses there. Verify FairPlay on a device.
- **Quality:** FairPlay HLS is AAC only (256 / 128 / 48 kbps). The plug-in's sheet says "Up to 256 kbps AAC" (`PlaybackQualityLine.IOS_FAIRPLAY_TITLE`); the tier doesn't pick a variant yet.
- **Checked on an iPad (iPad14,8, 22 Nov 2026), Music Unlimited, amazonmusic 1.24.1:** a catalog track (Luke Combs, "Beer Never Broke My Heart") opened a FairPlay session, Amazon's licence server accepted the app's SPC (made with Amazon's certificate) and answered a CKC, and the track played from Amazon on AVPlayer with the lock screen's info. The first try met "Sign in and choose an Amazon Music profile" (`not-signed-in`): the sign-in prompt (#775) asked, and after signing in the track played again by itself. In the simulator a purchase plays its MP3 (`getStreamUrl`, 1.24.1 matches the bought copy on Unlimited). Scrubbing, Next / Previous and playback with the screen locked work on a FairPlay track.

## The webSession host bridge (#779)

`amazonmusic.axe` requires `this.host.webSession` (`docs/agents/plugins-axe.md` → "Web
sessions"). The engine is shared (`WebSessionHost`, `WebSessionBridge`); iOS
adds only the web view:

- **Kotlin owns the rules, Swift drives WebKit.** `IosWebSessionPlatform`
  (iosMain) implements the shared `WebSessionPlatform` over
  `IosWebSessionView`, a callback-style interface (no suspend functions
  implemented in Swift) that `WebSessionWebView.swift` conforms to. Budgets,
  the capture script (`WebSessionScripts.captureScript`, the same text as
  Android's), report parsing and the cookie rules (`WebSessionCookies`) stay in
  Kotlin.
- **Wiring:** `AppBootstrap` sets `IosContainer.webSessionView` before the
  plugins load; `IosContainer.webSessionBridge` builds the host on first use;
  `PluginManager(hostBridges = setOf("webSession"))` (no `widevine`).
  `JsPolyfills` attaches `NativeBridge.webSessionCall` / `webSessionDecide`,
  which forward to the shared `WebSessionJsCalls`; the JS side is the
  `web-session-bridge` block of `BOOTSTRAP_JS`, byte-identical to Android's
  (`PluginHostContractTest`).
- **The hidden page** is 1100×800 (a 0×0 app never fires its requests),
  inserted at the back of the active scene's key window, `alpha 0.01`, not
  touchable. `WebSessionWebView` calls `attachIfNeeded` in `ensureView`, `load`,
  `callAsync`, and on `UIScene.didActivateNotification` (preferring
  `.foregroundActive` scenes), wraps headless/background `load` calls in a
  `UIBackgroundTaskIdentifier` (`ParachordWebSessionLoad`), and exposes
  `cancelLoad()`, which `IosWebSessionPlatform.loadUrl` invokes on timeout or
  cancellation so background tasks never leak. `IosResolverRuntime` uses the
  shared `PluginManager.resolvePollAttempts` (15 s for `webSession` plugins,
  6 s otherwise).
- **The jar is the default `WKWebsiteDataStore`**, shared with the SoundCloud
  and Bandcamp pages: `clear()` deletes only the cookies `WebSessionCookies.under`
  picks for the declared domains. Never `removeData` on the whole store.
- **`pageFetch` is `callAsyncJavaScript`**, which awaits the fetch's promise,
  so the unique-key poll isn't needed there (JSC's plugin calls still need it).
- **The webSession `fetch` client** (`createWebSessionHttpClient`) runs the
  response-type guard; `useResponseTypeGuard { … }` now takes the session
  options, since `configureSession` is ignored with the guard's session.
- **Not checked:** a real Amazon sign-in or any discovery call against Amazon
  (no account in the simulator). Checked in the simulator: `amazonmusic` 1.23.0
  loads, its sheet shows the account row (the plugin's own status line) with
  Sign in, Sign in opens the sheet on Amazon's page, and closing it answers
  "Could not sign in to Amazon Music".

## Settings › Backup (the Swift side)

The tab is `BackupTab` in `iosApp/Parachord/BackupSettingsView.swift`, over
`IosContainer.backupExport` / `backupOpen` / `backupRestore` (which wrap
`shared/iosMain/.../IosBackup.kt` over the shared `BackupService`). Everything
that decides what a file holds, what it's called, how it's encrypted and what
the confirmation says is shared with Android — see `docs/agents/sharing-deeplinks-and-backup.md`,
"Backup & Restore". What's Swift's here:

- **The passphrase sheet** (`SecureField` twice for a backup, once to open one),
  with the shared copy and the shared minimum length (`BackupFormat`).
- **Files**: `.fileImporter` (`allowedContentTypes: [.data]`) copies the picked
  file into `tmp` while the security-scoped grant is live, then Kotlin reads it;
  `.fileExporter` with `BackupFileDocument` writes the backup where the person
  chooses (Kotlin stages it in `tmp` first and Swift deletes that copy).
- **`open()` keeps the bytes** in `IosBackup` between the passphrase and the
  confirmation, so the warning can state what the file holds before anything is
  written. `backupDiscardPending()` drops them when the sheet is cancelled.
- **After a restore the app is blocked.** `IosBackup.restartPending` goes true;
  `RootView` watches it, covers the app with `BackupRestoreCompleteCover`
  ("close and reopen Parachord"), and its three periodic loops (friend refresh,
  sync, hosted polling) return rather than writing the pre-restore library back
  over the restored rows. A fresh launch starts with the flag clear, so nothing
  is persisted. **iOS doesn't restart itself** — Android does (`AppRestart`) —
  and this is the one behavioural difference between the two tabs.
- The shell also drops the caches it owns: `IosTrackResolverCache.resetAll()`
  (the in-memory map too — it rewrites the whole blob on its next save, so
  deleting the file alone would let the old sources come back) and the
  `imgcache` / `localart` directories. The JSON caches in `Caches` are cleared
  by `IosBackupCaches`.
- The Kotlin bridge methods carry `@Throws(Throwable::class)` (enforced by
  `SwiftSuspendThrowsTest`), so Swift uses `try await` and shows the shared
  failure line.

## Loved tracks: Import, Push and Send (#861)

Every love provider's sheet (Last.fm, ListenBrainz, and a plug-in with its own
loves such as Subsonic's stars) draws `lovedTracksSection`: the shared
`loveRowsView` rows from `IosContainer.watchLoveRows` (Import loved tracks,
Push loves to X, Send N loved tracks to X), shown signed out too, since Import
needs only a username. Import calls `IosContainer.importLoves`, which starts the
run, or returns the shared question to ask first (an alert; the answer goes to
`answerLoveImport`), or posts why it can't start. Runs live on the shared
`LovesService` (`IosContainer.lovesService`), so closing Settings doesn't stop
them, and their results arrive through the pending notices. See `docs/agents/sync-and-playlists.md` →
"Loved tracks: push, Send and import through love providers". A plug-in's
`needs: serviceId` looks for the track's source in the server's library
(`librarySources`; the resolver cache lives in Swift), else the plug-in's search.
The Collection's Sync picker (a confirmation dialog, which holds no switches)
lists each love provider without library sync as a button, "Last.fm loves · On",
that flips its push or opens its settings while it can't push
(`IosContainer.loveSyncMenuRows`); ListenBrainz's "Configure what syncs" sheet
has the "Loved tracks" switch (`loveSyncSheetRow`, `ProviderSyncConfigSheet`).
Apple Music's favourites (step 4) are its plug-in's loves through the `musicKit`
host bridge: `IosJsRuntime`'s `musickit-bridge` block calls the Swift
`NativeBridge.appleMusicMusicKit` (in `JsPolyfills.installNativeBridge`), which
forwards to `IosContainer.appleMusicMusicKit` (the shared `MusicKitBridgeCalls`,
reading the Music User Token from the Keychain) and resumes
`window.__amMusicKitCallbacks[callbackId]` with the JSON answer. Its rows show in
Apple Music's sheet and its "Loved tracks" switch in Apple Music's "Configure
what syncs" sheet, like ListenBrainz's.

## Local files are the library, not loves (#705)

The Music-library scan (`MediaLibraryScanner.swift` → `IosContainer.addLocalTracks`)
and imported files (`addImportedFiles`) save through the shared
`LibraryRepository.addScannedLocalTracks`, so a file is listed in the
Collection's songs but isn't a love until the user hearts it (`tracks.inCollection`;
the column and a one-time cleanup run in `DriverFactory`'s `addColumnIfMissing`).
Home's Recent Loves use the shared `recentLoves` (undated loves last); loves Send and Import and
CarPlay's Loved Songs leave unloved files out. Removing a heart from a file keeps
its row. See `docs/agents/library-home-and-discover.md` → "Local files are the library, not loves".

The Collection tabs draw the shared merge (#713): `CollectionModel` watches
`IosContainer.watchCollectionTracks` / `watchCollectionAlbums` /
`watchCollectionArtists`, which read `CollectionRepository`. Albums and artists
arrive as the flat DTOs `IosCollectionAlbum` and `IosCollectionArtist`
(`shared/iosMain/.../IosCollection.kt`; `artworkUrl` / `imageUrl` is the stored
cover else the one looked up, `year` and `trackCount` are 0 for none, `rowId`
keys the card); each keeps the shared card internally, so Remove
(`removeCollectionAlbum`) and Play / Queue (`collectionAlbumQueue`) hand the DTO
back to Kotlin and copy no rule into Swift. The two tabs arrive already sorted
and filtered (shared `shownAlbumCards` / `shownArtistCards`): `CollectionModel`
hands the sorts and filter over with `setCollectionView` when they change, Kotlin
sorts off the main thread, and a cover found later re-attaches art without a
re-sort; `sortedAlbums` / `sortedArtists` are stored, never computed in a view,
and the tab counts come from `watchCollectionCounts`. iOS never wrote album rows, so
local albums now show on its Albums tab for the first time, and a card without
art asks for a cover or photo as it appears (`collectionAlbumShown` /
`collectionArtistShown`, memory only). The album menu on that tab offers
"Remove from Collection" (`pcAlbumContextMenu`'s `onRemove`), which hides a
local-only album. `MediaLibraryScanner` reads each file's album artist, disc
and track number and year (an imported file's from its AVAsset metadata) and
rescans scanned files once after the update (`rescanTagsOnce`, KvStore
`local_tags_rescan_713`, never prompting, and not while a scan or import is
running). The album page and an artist's
discography fall back to your files through the shared flows
(`albumDetailFlow`, `watchArtistAlbums`; the files are looked up beside the
providers, which are asked at once), `AppBootstrap` builds the Collection at
launch (`startCollection`), and `toggleAlbumCollection` returns the shared
`saveAlbumMessage` ("already in your collection" when nothing was saved, shown
as a notice) and removes through `CollectionRepository.removeAlbumNamed` (every
saved copy, and the files' album hidden).

## Home: drawn from the shared session

Home's rules (jump back in, sections, playlist freshness, history mixes,
getting started, setup, banners, concerts near you, the Ask prompt) are in
`shared/.../home/`. iOS draws the same `HomeSession` Android does. No rule
lives in Swift: the screens draw what the page says.

- **One session for the whole app.** `IosContainer.homeSession` is an
  `IosHomeSession` (`shared/iosMain/.../IosHomePage.kt`), built over the shared
  `RepositoryHomeSources` (the same inputs class Android's Koin binding builds).
  It flattens the shared `HomeState` into flat DTOs (`IosHomePage`, its tiles,
  cards, halves, concerts and getting-started steps) that `HomeModel.swift`
  watches. A return to Home or a tab switch finds the session warm, so its
  loads run under their own throttles (`onVisible`, `enteredHome`).
- **Unfinished contexts (#977).** `RecentContextsTracker` is started by `QueuePlaybackCoordinator`'s init (`IosContainer.startRecentContexts`, once the coordinator has the `QueueManager`) and records what you play; the shared `jumpBackInTiles` turns it into resumable tiles (`resume`, `UnsavedPlaylist`) and, with no unfinished playlist, a playlist tile for the one you last played (no resume), and a tile's Play goes through the shared `HomeQueues`. The tile's "n of m played" and "played 3h ago" lines are shared copy (`HomeCopy.playedOf`, `HomeCopy.lastPlayed`); Swift only draws them. Weekly contexts open through the shared `ContextDestination.Weekly`. The record is per device, not synced or backed up (`docs/agents/library-home-and-discover.md`).
- **The playback push.** Jump back in drops the tile that is playing, and
  getting started's step 3 needs to know a listen happened. The coordinator's 1 s
  tick calls `IosContainer.updateHomePlayback(context, isPlaying)` (`isPlaying`
  is playing, not paused or still starting).
- **What shows is a flag, not Swift logic.** `homeSectionVisibility` (shared,
  `HomeRows.kt`) decides which sections show; the DTO carries its flags
  (`showBanner`, `showJump`, `showMixes`, `showPlaylists`, `showAlbums`,
  `showConcerts`, `showAsk`) and `HomeScreen` only checks them. Don't add a
  "is this empty" test in a view.
- **Taps ask the session for a queue.** `tileQueue`, `mixQueue`,
  `playlistQueue`, `albumQueue`, `halfAlbumQueue` and `collectionRadio` return an
  `IosHomeQueue` (shared `HomeQueues`: tracks, context, shuffle, or a message).
  `HomeModel.play` hands it to `coordinator.setQueue`. **`shuffle == false`
  means keep the current shuffle setting**, so it is passed as `nil`, never as
  `false`. A queue with no tracks shows its message as a coordinator notice.
  A load that throws comes back as that message too ("Could not load <name>",
  `HomeQueue.Failed` from the shared `HomeQueues`); `IosHomeSession.run`'s own
  catch is only a last resort.
- **"Playing from" on a Home queue.** A Recent Loves queue (`loves`) opens the
  Collection tab on Songs sorted Recently Added for that visit, the path the
  Recent Loves tile takes (`collectionPendingTrackSort` →
  `CollectionModel.applyLinkTrackSort`); a Collection Radio queue
  (`collection`) opens Songs in the person's own sort. Both come from the shared
  `playbackContextDestination` (`ContextDestination.Collection`), read through
  `pcCollectionDestination`, as Android's Now Playing reads it.
- **The Ask example rephrases once per Home entry** (`HomeModel.enterHome`).
  A tab switch or a re-tap of Home builds a new `HomeScreen` and model, so it
  counts; Settings presented over Home and dismissed again doesn't.
- **Ask's field is held in `HomeModel`** (`AskField`), not in the view, so a
  return from a pushed page keeps what was typed. A sent prompt goes through
  `pcAskShuffleupagus` (`IosContainer.askShuffleupagus`), which queues it with
  `fromApp = true`, so `ChatScreen` sends it on open without the pre-fill a
  `parachord://chat` link gets.
- **Settings opens through `fullScreenCover(item:)`** in `RootView`, with a
  `SettingsDestination` (`service`, `tab`, both nil for the first page). Home
  reaches it through three environment actions: `pcOpenPluginSettings` (a
  plug-in's sheet), `pcOpenSettingsTab` (a shared `SettingsTab` name, such as
  Plug-Ins or Sync) and `pcOpenImport` (the import options). Presenting with an
  item, not a Bool plus separate state, is what makes Settings open on the
  values it was asked for.
- **Also live:** `DriverFactory`'s `addColumnIfMissing` adds
  `playlists.tracksChangedAt` and `lastChangeAdded` (stamped by the shared
  `PlaylistTrackDao`), and `IosContainer.historyMixesRepository` builds
  coverless mixes' mosaics with the album-art and artist-photo lookups
  (`historyMixMosaicCovers`), as Android's does.
- **Files:** `HomeScreen.swift` (the frame, routes, sections in order),
  `HomeModel.swift`, `HomeHeader.swift`, `HomeJumpBackIn.swift`,
  `HomeRows.swift`, `HomeLowerSections.swift`, `HomeGettingStarted.swift`.
  A weekly playlist (`PCRoute.playlist`) opens `PlaylistDetailView`. Its
  header comes from the recommendation sections
  (`IosContainer.watchWeeklyPlaylistHeader`, the shared `weeklyPlaylistHeader`)
  and fills in once the page carries the playlist; its tracks come from
  `WeeklyPlaylistsRepository.loadPlaylistTracks`; Save names the copy per
  week (`IosContainer.weeklySavedName`, the shared `weeklySavedName`).

See `docs/agents/library-home-and-discover.md` → "Home — the shared model, drawn on both apps".

## Scrobbler status: Last.fm unavailable, signed out (#718)

The rules are shared (`ScrobblerStatus`, `ScrobblerStatusNotices`, `FailedScrobbleQueue`; `docs/agents/spinoff-listen-along-scrobbling.md` → "A refused Last.fm key is 'unavailable'"). iOS draws two things:
- **Settings lines.** `SettingsModel.scrobblerStatus` (`IosScrobblerStatus`, watched through `IosContainer.watchScrobblerStatus`) holds Last.fm's line (`lastFmLine`: "Last.fm is unavailable…" for a refused key, "signed you out" for an invalid session) and ListenBrainz's ("signed you out" on a 401). Last.fm's sheet shows "Sign in again" instead of "Last.fm connected" only while `lastFmOffersSignIn` is true (session invalid, key working); a refused key shows the line alone. Signing in again calls `IosContainer.connectLastFm`, which retries the queued listens.
- **The banner.** `RootView` shows the first pending notice from `ScrobblerStatusNoticeModel` (`watchScrobblerStatusNotices`) above the playback notice. Each notice appears once per session, stays until dismissed (`dismissScrobblerStatusNotice`) and its button ("Open Last.fm" / "Open ListenBrainz") opens that plug-in's Settings sheet through the existing open-plug-in-settings path.

## A plug-in's library in the Collection (#872)

The shared `PluginLibraries` (`docs/agents/library-home-and-discover.md` → "A music server's library is one more feed") is held by `IosContainer` (`pluginLibraries`) and started with the plug-ins; the Collection tabs read its feed through `CollectionRepository`, so `CollectionModel` needs nothing of its own. Badges and play paths add the server's sources in `IosTrackResolverCache.cached(...)`: `resolvedOnly` is the resolvers' own answer, `cached` lays the library sources over it (`container.withLibrarySources`), and the library sources are never stored in `cache`, so they aren't saved or counted as resolved. `container.watchLibrarySources` tells the cache whether any track has one (`libraryHasAny`) and bumps `libraryRevision` so a view that read `cached` redraws; with none, a row never crosses into Kotlin for the overlay. `isResolving` stays about the resolvers. A played local track fills its other sources through `fillLocalPlay`, whose input is the shared `LocalPlayFill.fillInput`. Settings → the plug-in's sheet has the **Show my library in the Collection** switch (`library_off_resolvers`) and the Playlists section (`PluginPlaylistsSection`, described with the plug-in field editor above; `docs/agents/plugins-axe.md` → "A server's playlists in its sheet"). The section's state (the rows, the open import question with its link, the import in progress) is `PluginPlaylistsModel`, held by `PluginConfigSheet`, and its alerts hang off the sheet's `Form` (`PluginPlaylistsAlerts`): a `Form` tears down a section scrolled off screen, and dismissing the question handed focus back to a field at the top, so `@State` in the section lost the question's link and the first Snapshot imported nothing. Import drops the keyboard first. A library-only track's play resolves once, through `fillLocalPlay`, not also from `playTrack`.

## A playlist whose source is gone (#872)

A kept-updated link import whose source is gone becomes a snapshot and says so (`docs/agents/plugins-axe.md` → "A source that's gone makes it a snapshot"). The rule is the shared `PlaylistLinkUpdater.markGone`; `IosResolverRuntime.lookupPlaylist` reads the plug-in's `not-found` through the shared `pluginPlaylistLookupAnswer` (the poll script is the shared `pluginPlaylistLookupScript`), and `HostedXspfService` passes a 404 or 410 to it. The message waits in the shared `PendingNotices` (a background task often finds it; saved in KvStore under `pending_notices`, so it outlives the process) until `RootView` is active with no other notice up, then shows as the coordinator's notice (`IosContainer.watchPendingNotices` / `takePendingNotice`, `PendingNoticeModel`).

## The playlist page's sync line (#898)

`SavedPlaylistDetailView` draws `PlaylistSyncLineView` under the source line, in place of the old service badges (`docs/agents/sync-and-playlists.md` → "The playlist page's sync line"). Everything it shows comes from the shared `PlaylistSyncLine` through `IosContainer.playlistSyncLine` (`IosSyncLine`: the source, the mirrors, two-way, paused, the summary, each icon's and the row's menu as `IosSyncLineMenu` / `IosSyncLineItem`); Swift draws it and acts on an item's `actionId` (the shared `SyncLineAction` names). Each icon and the chevron are a SwiftUI `Menu` with the shared heading as its section; the icons wrap through `PCSyncLineFlow` and the chevron stays on the first line. "Stop syncing to X…" asks keep or delete on the page (the Sync sheet's same choice, `disablePlaylistChannel`, with Apple Music's heads-up), "Sync to X" calls `startPlaylistSync`, Keep local only `setPlaylistLocalOnly`, a source's or signed-out mirror's item opens its plug-in sheet through `pcOpenPluginSettings`, and "Open in X" opens the copy's page. `SavedPlaylistModel` reloads the line when the playlist row changes and when the Sync sheet closes.

## Playlist duplicates banner

`SavedPlaylistDetailView` shows a banner under the top bar (not while editing) when `SavedPlaylistModel.duplicateCount` > 0; it's recounted whenever the playlist or its tracks change, through `IosContainer.playlistDuplicateCount` (shared `PlaylistDuplicates`), never in Swift. The confirm alert and the "Removed N duplicate tracks" note use `PlaylistDuplicateCopy`; the removal is `IosContainer.removePlaylistDuplicates`. See `docs/agents/library-home-and-discover.md` → "Playlist duplicates — the banner".

## Ktor Darwin response-type guard (#368, KTOR-9807)

Every iOS `HttpClient(Darwin)` must call `engine { useResponseTypeGuard() }`
(`shared/src/iosMain/.../api/DarwinResponseGuard.kt`). Ktor's `DarwinTaskHandler`
casts the task's response `as NSHTTPURLResponse` in the `didReceiveData` and
`didCompleteWithError` callbacks, unchecked. A null or non-HTTP response throws
there, on a CFNetwork thread nothing can catch, and the app aborts (SIGABRT) —
TestFlight testers hit it opening the app after it sat locked overnight.

The guard runs the engine on our own `NSURLSession` whose delegate
(`ResponseTypeGuardDelegate`) checks the response type and forwards everything
else to Ktor's `KtorNSURLSessionDelegate` (Ktor's documented custom-delegate
path). A non-HTTP response cancels the task, or completes it with
`NSURLErrorBadServerResponse`, so the request fails like any network error.
`DarwinResponseGuardTest` (iosTest) reproduces the crash with a `file://` URL:
without the guard the test process dies with `NSURLResponse cannot be cast to
NSHTTPURLResponse`.

- **A new Darwin client without the guard brings the crash back.** Both today's
  clients have it (`createHttpClient`, `IosContainer.authHttpClient`).
- **`configureSession` and `handleChallenge` are ignored** with a
  preconfigured session; set session options inside `useResponseTypeGuard`.
- **A GET with Ktor's default empty body goes out with `Content-Length: 0`**
  on the Darwin engine (OkHttp drops it). Most servers don't care; Amazon's
  edge answers it with a bare `400 Bad Request` (`config.json`, #784). The
  web session's `fetch` sends `NoLengthBody` for a request with no body;
  do the same for any other Darwin request to a host that refuses it.
- **Remove the guard** once a Ktor release checks the cast. KTOR-9807 is open
  (triaged 2026-10-26); 3.6.1 still has both casts.

---

## iPad and landscape layout (`pcLayoutWidth`, `PCLayout`)

`RootView` measures the window's width (`onGeometryChange`) and hands it to every screen as the `pcLayoutWidth` environment value. Views size from it through `PCLayout` (`Theme.swift`), Swift's side of the shared `LayoutRules` (the rules and numbers are in `docs/DESIGN_SYSTEM.md` → Scales → Tablets and landscape; Android reads the same rules).

- **Rows:** `homeRowCardWidth(layoutWidth)` / `PCLayout.rowCardWidth`, passed to the card and its art. Home's halves go through `HomeHalvesLayout`, which puts them side by side when both fit three cards and sizes their cards.
- **Grids:** `PCLayout.columns(layoutWidth, …)`, never a fixed `GridItem` count. `PCSkeletonGrid` follows the same rule.
- **Readable width:** `.pcReadableWidth(gutter:centered:)` for text, forms, Settings and the Ask box; the mini player and tab bar stop at `PCLayout.barMax`; Now Playing's controls at `PCLayout.playerControlsMax`.
- **Now Playing:** a landscape iPad (regular in both size classes, wider than tall) takes the art-beside-controls layout a landscape phone uses (`sideBySide`, from the view's own measured size). The "Playing from" deck keeps its space while hidden (a new track starts with no resolver; showing and hiding it moved the controls), and its source list is a popover below the pill, not an overlay over the transport.
- **Track lists:** `.pcListColumn()` at a page's root centres every scroll view under it in a `LIST_MAX` column (`contentMargins`), with no change on a phone. Used by the playlist, album, recommended-playlist and Search pages.
- **The shell:** `RootView` measures the window's height too (`pcLayoutHeight`). On a landscape phone (`verticalSizeClass == .compact`) the mini player and tab bar share one row. The side drawer gets the measured safe-area insets (it runs to the edges, its content doesn't) and scrolls its rows. The chat keeps to the safe area (only its background ignores it), and on a wide screen it's a `CHAT_DRAWER_MAX` drawer over a scrim. The artist page's photo is `LayoutRules.heroHeight` tall.
- A sheet presented as a form sheet on iPad inherits the window's `pcLayoutWidth`, not its own narrower width; a sheet that lays out a grid should measure itself.

## What's intentionally deferred (don't "fix")

- Full Koin DI graph — `IosContainer` is hand-rolled on purpose.
- Auth providers on the shared `HttpClient`: Spotify (`SpotifyAuthTokenProvider`
  + `SpotifyTokenRefresher`) and ListenBrainz (`lbTokenProvider`) are wired.
  Every other realm returns null there; Apple Music, Last.fm, Libre.fm and
  SoundCloud carry their own credentials (`IosAppleMusicAuthProvider`, the
  scrobblers' session keys, `SoundCloudAuth`).
- **No resolver-id backfill onto library rows.** Android writes the ids a
  resolve finds back onto the track row (`TrackResolverCache.backfillResolverIds`).
  iOS has the SQLDelight database, a local-files scanner
  (`MediaLibraryScanner.swift`) and a persisted resolver cache
  (`IosTrackResolverCache`, the versioned `resolver-cache-v<N>.json`, see
  above), and that cache is what keeps a resolved track from searching again.
  The one path that writes ids onto rows is the cross-resolver enrichment
  (`BackgroundSync.handleEnrichment`, local files only). Don't add a second
  cache for ephemeral tracks: weekly playlists re-resolve each session on
  Android too, and the persisted Spotify cooldown is the safety net.
- `DevSmokeTestView` (the old phase 1–4 smoke tests, with its own player) is
  only reachable from its `#Preview`; it isn't a tab in the app.


## Volume Normalization (Settings → General)

The per-plug-in loudness trim sits on the General tab after the Playback section, with desktop's title and words. A row is enabled by `IosContainer.isResolverVolumeControllable` (shared `ResolverVolume.controllability` over the plug-in's capabilities, `embedVolumeApplies = false`): embedded pages (SoundCloud's widget, Bandcamp's embed) are off as "System vol" because WebKit ignores a media element's `volume` on iOS, Apple Music is off as "System vol" (`ApplicationMusicPlayer` has no volume), and Spotify is off as "Phone volume" (`ResolverVolume.playsAtPhoneVolume`: Spotify plays in its own app on the phone, which refuses a Connect volume), with `resolverVolumeDeviceTip`'s line under it. A slider move posts `IosVolumeOffsets.changed`; `QueuePlaybackCoordinator` applies it live (AVPlayer gain) after 250 ms of quiet. No Spotify Connect volume is sent.

## Stream cache (#974)

Opt-in (Settings → General → Stream Cache, off by default) disk cache for plug-in streams that `PlaybackRouter.playPluginStream` plays, for Subsonic and Amazon Music's plain purchase streams. Files: `iosApp/Parachord/StreamCacheLoader.swift` (an `AVAssetResourceLoaderDelegate` that writes the bytes under `Library/Caches/StreamCache`), `shared/src/iosMain/.../ios/IosStreamCache.kt` (`IosContainer.streamCache`, the Swift-facing bridge; `sweepOrphans()` at launch), and the shared `StreamCacheStore` / `StreamCacheIndex` and `PlaybackCacheRules` / `PlaybackCacheCopy` in `shared/src/commonMain/.../playback/`. The Settings section is `GeneralTab.streamCacheSection` with state in `SettingsViewModel`.

- **Off, no key, or any cache error: pass through.** With the cache off or no key (`PlaybackCacheRules.buildStreamCacheKey` returns null), the item is today's `AVPlayerItem(url:)`. An error mid-play passes the network through for the rest of the play; the cache never stops a track.
- **Three modes:** a server with byte ranges is cached piece by piece as it plays; one without ranges but with a known length is cached whole as it plays from the start and kept only if exactly that length arrives (a body that ends short is dropped and the play continues from the network; a play skipped part-way leaves nothing behind, `StreamCacheStore.end`); a stream of unknown length (typically a server-side transcode) is played directly and not cached (Android caches those). The HTTP decisions (the probe, `Content-Range` parsing, completeness, a range answer that doesn't start where asked, the retry delays) are the shared `StreamCacheRules`; the loader only moves bytes.
- **Short network drops are retried.** A lost connection, timeout, no internet or host unreachable on a fetch is retried 3 times over about 10 s (`StreamCacheRules.retryDelayMs`) before the request fails: a ranged piece resumes where its bytes stopped; a whole-file body (no ranges) starts again from 0 and skips what's on disk, and is dropped if the server's answer is no longer the same length. Errors handed to AVFoundation carry only their domain and code (URLSession's carry the URL).

- **Never cached:** Amazon FairPlay HLS (`load(fairPlayURL:)`).
- **No secrets on disk or in logs.** File names are `sha256Hex(key) + ".bin"`; log lines carry the first 8 characters of that and byte counts, no URL or key. A 401 or 403 fails the item with its status so the plug-in sign-in message still shows.
- **Saves data, not offline play:** every play still asks the plug-in for a stream URL.

## Offline Playback (shared `OfflinePlaylistManager`)

Generic offline playlists backed by the shared `OfflinePlaylistManager`, `SharedOfflineSourceProvider`, `OfflineRules`, `OfflineCopy`, and `OfflineDao` (`shared/src/commonMain/.../offline/`). Files: `shared/src/iosMain/.../ios/IosOfflineAudioIo.kt` (Ktor streaming downloads into `Application Support/OfflineAudio`, excluded from iCloud backup with `NSURLIsExcludedFromBackupKey = true` and `NSFileProtectionCompleteUntilFirstUserAuthentication`, atomic `.part` rename, AVPlayer-safe audio extensions inferred via `OfflineRules.extensionForResponse`), `shared/src/iosMain/.../ios/IosOfflineManager.kt` (`IosContainer.offlineManager`, `@Throws`-annotated Swift facade), started from `AppBootstrap.perform()` after wiring `offlineCachedSourcesLookup` (bridging `IosTrackResolverCache` on `Dispatchers.Main`) and `updateNetworkUnmetered(unmetered:)` (from `IosNetworkStatus.isUnmetered` via `NWPathMonitor` `!isExpensive && !isConstrained`).

- **No stream-cache double-caching:** `QueuePlaybackCoordinator.playTrack` (fast-path when offline or "Prefer downloaded tracks over playback priority" is ON, post-rank `pickPlayback`, and `.noPlayableSource` fallback) and `PlaybackRouter.playPluginStream` (defense-in-depth same-resolver guard) load verified `file://` URIs via `IosAVPlayer.load(..., cacheKey: nil)`, so downloaded tracks play straight from `AVPlayerItem(url:)` and never touch `StreamCacheLoader` or `IosStreamCache`.
- **UI & Settings:** `SettingsView` renders the host-managed nested **Allow offline downloads** switch (`sheet.offline`) for any active plugin declaring `capabilities.offline: true`, plus `GeneralTab.offlinePlaybackSection` (precedence toggle, **Download on Wi-Fi only** toggle, storage usage, "Remove all" confirmation). `SavedPlaylistDetailView` and `PlaylistsScreen` expose offline toggle, status/retry line, and download badge; `PlaylistDao.delete` clears `offline_playlists` in the same transaction and `OfflinePlaylistManager` prunes unreferenced files automatically.
