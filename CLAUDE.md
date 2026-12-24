# Parachord Android — Development Guide

## Core Principle

**Always match the desktop app's approach.** The desktop Parachord app (Electron + React 18 + Tailwind) at https://github.com/Parachord/parachord is the source of truth. Before implementing any feature, check how the desktop app does it first. We spent a lot of time refining those approaches and should not reinvent anything.

**When told a feature should "work like desktop":** Do not make assumptions or do a partial implementation. Study the desktop implementation in detail first — read the relevant code in `app.js`, understand the data flow, the UI, the settings, and the edge cases. Ask follow-up questions if anything is unclear. The goal is feature parity, not a rough approximation. Half-implementations that miss settings, toggles, or data sources the desktop includes are worse than no implementation.

Desktop app structure: single `app.js` (~57,700 lines), `.axe` resolver plugins, `index.html` with CSS design tokens.

**Build every feature for both mobile platforms, as shared code.** When adding a capability or feature, implement it for Android AND iOS in the same change, never one platform only, and never two separate implementations of the same logic. Put the logic in `shared/commonMain` (models, rules, decisions, parsing, API clients) and keep each platform layer to what genuinely can't be shared: UI, the playback engine, OS integration. Where something must exist per platform (a page a WebView hosts, a bundled script), keep one source of truth and check the copies stay identical (e.g. the SoundCloud widget page, #495, guarded by a unit test). If one platform truly can't do it yet, say so in the PR and file the follow-up; don't leave the gap silent.

**Every review checks that as much as possible is shared code.** This holds for our own PRs and contributors' alike, and for plans and issues as well as code. For each piece of logic a change puts in `app/` or `iosApp/` (or `shared/iosMain` / `androidMain`), ask whether the other platform needs the same decision. That includes a rule, a threshold, a message, parsing, a state machine, or which source or engine to pick. If it does, the logic belongs in `shared/commonMain` and the platform should only call it. Flag it in the review even when the other platform hasn't been built yet: it's cheaper to move now than to write the second copy later. Also check the other side:
- When a change adds shared code, is every platform-side piece the other app will need listed in the PR or its follow-up issue? Bundled copies, settings, gating lists and icons are easy to miss.
- Does any platform code duplicate something already in `shared/`?

Example: the Subsonic review (#671 / #670) found the shared engine sound, but iOS's plan missed `active_resolvers` gating, the bundled `.axe` and the resolver order.

**When a fix or behavior change may apply to desktop too, ask whether to file a desktop ticket.** Parity runs both ways: a bug fixed here often exists in the same code path on desktop, and a behavior change here leaves the platforms apart unless desktop follows. Whenever you fix a bug or change behavior, check whether desktop has the same code or the same gap (read `app.js`, not memory). If it might, ask the user whether to write a ticket on [Parachord/parachord](https://github.com/Parachord/parachord/issues) before you finish. Don't file one without asking. A good ticket names the desktop code path, what mobile changed and why, and links the mobile PR. Examples: the N-way missingStreak gate (#469 → desktop parachord#1163), and the ListenBrainz friend Top Albums artwork, where desktop runs one MusicBrainz search per album but the stats payload already carries `caa_release_mbid`.

**When a change materially alters how a feature works, update its documentation in the same change.** A material change is one a reader of the docs would get wrong without the update: what the feature does, the rules it follows, the services it calls, its limits, or what the user sees. Before you finish, search for the feature's name and the code you changed (`grep -rn -i "<feature>" --include='*.md' .`), then fix every place that now describes old behavior. That means the relevant domain guide in `docs/agents/` (or this file's section if it lives here), `iosApp/AGENTS.md`, the README feature list, and KDoc or comments next to the changed code. Write what is true now, not a changelog. Leave dated plans and design records in `docs/plans/` and `docs/design/` as they are, since they record what was intended at the time. Example: the Spinoff similar-artists fallback (#535) updated `docs/agents/spinoff-listen-along-scrobbling.md`, the iOS guide and the README together.

## Domain Guides — Read Before Editing

Detailed architecture rules and feature specs are split into focused guides under `docs/agents/` so this root file stays small. **Before changing code in any area below, read its guide first.** When adding or materially changing a feature, update the matching guide in the same change.

| Area / When to Read | Guide | Key Sections |
|---|---|---|
| Resolvers, metadata providers, scoring, enrichment, API rate limits (`resolver/`, `metadata/`, `enrichment/`, `SpotifyClient`, `MusicKitCatalogLimiter`) | [docs/agents/resolvers-and-metadata.md](docs/agents/resolvers-and-metadata.md) | Metadata Providers Cascade, Resolver Scoring, `ResolverCoordinator`, On-the-fly Resolution, Pipeline Rules, Badges, MBID / ISRC / Mapper Enrichment, Cross-Resolver Enrichment, Apple Music Throttle & Search, Spotify Rate-Limit Gate |
| Playback, queue advance/repeat, streaming handlers, background survival (`playback/`, `handlers/`, `PlaybackController`, `QueueManager`) | [docs/agents/playback-and-handlers.md](docs/agents/playback-and-handlers.md) | Volume Offsets, Playback Routing, Queue Advance & Repeat, SoundCloud Widget & Sign-In, Bandcamp Embed, Spotify Connect, Apple Music Polling, External Playback Background Survival |
| Spinoff, Listen Along, Scrobbling (`playback/scrobbler/`, `SpinoffSession`, `ListenAlong*`) | [docs/agents/spinoff-listen-along-scrobbling.md](docs/agents/spinoff-listen-along-scrobbling.md) | Spinoff + Listen Along Queue Model, Scrobbling Shared Stack (KMP) |
| `.axe` plugins, JS bridge, Subsonic (`html5Stream`), Amazon Music (Widevine), plugin marketplace (`plugin/`, `bridge/`, `assets/plugins/`) | [docs/agents/plugins-axe.md](docs/agents/plugins-axe.md) | `.axe` Plugin System, Plugin Settings + `html5Stream`, Widevine Playback, Extensibility Principle, Plugin Marketplace & `.axe` Repo Sync |
| Sync engine, playlists, tombstones, XSPF, loved tracks (`sync/`, `SyncEngine`, `ListenBrainz`, `Xspf`) | [docs/agents/sync-and-playlists.md](docs/agents/sync-and-playlists.md) | Playlist Sync Duplicate Prevention, Track, Album and Artist Remove Tombstones, Multi-Provider Sync (Apple Music + Spotify), N-way Multimaster Reconcile, ListenBrainz Sync Contract, Hosted XSPF, Loved Tracks |
| CarPlay, Android Auto, Android Automotive OS (`shared/.../car/`, `automotiveRelease`, `CarConnections`) | [docs/agents/car-auto-carplay.md](docs/agents/car-auto-carplay.md) | CarPlay / Android Auto / Android Automotive Shared Car Logic |
| Local files library, Collection, Home, Discover, Weekly playlists, Concerts / On Tour, Announcements (`home/`, `library/`, `concerts/`, `MediaScanner`) | [docs/agents/library-home-and-discover.md](docs/agents/library-home-and-discover.md) | Local Files Library, Local Artwork & Playlist Mosaics, Home Shared Model, Weekly Playlists, Playlist Freshness & Duplicates, History Mixes, Album/Artist Menus, `CatalogQueues`, Collection Checks & Sorts, Singleton Caching, Concerts & On Tour, In-App Announcements |
| Sharing, deep links, friends, backup & restore (`deeplink/`, `share/`, `FriendsRepository`, `backup/`) | [docs/agents/sharing-deeplinks-and-backup.md](docs/agents/sharing-deeplinks-and-backup.md) | Outbound Sharing (Achordion + Smart Links), Deep Link Handling (Spotify Branch.io & URL Resolution), Friend Follow / Unfollow, Backup & Restore |
| DJ Chat (Shuffleupagus), AI providers, AI recommendations (`ai/`, `DjTool*`) | [docs/agents/ai-and-dj-chat.md](docs/agents/ai-and-dj-chat.md) | DJ Chat / Shuffleupagus, AI Provider Integration Learnings (Timeouts, JSON Parsing, Tool Message Ordering, Stale-While-Revalidate Caching, Prompts, Key AI Files) |
| OAuth, security posture, secret redaction, User-Agent, MusicBrainz throttle, Apple Music JWT rotation (`auth/`, `SecretRedaction`, `apple-music-token.py`) | [docs/agents/security-and-auth.md](docs/agents/security-and-auth.md) | OAuth Architecture (PKCE), Security Posture, Secret Redaction, User-Agent & MusicBrainz Throttle, Apple Music Developer Token |
| Android-to-iOS tech stack port reference table | [docs/agents/ios-port-reference.md](docs/agents/ios-port-reference.md) | Tech Stack (iOS) Port Reference, iOS Playback Routing & Theming Notes |
| Full iOS app guide (`iosApp/`, `shared/src/iosMain/`, Xcode `pbxproj`, Swift bridging, JSC, simulator builds) | [iosApp/AGENTS.md](iosApp/AGENTS.md) | Live iOS architecture, bridging rules, CarPlay scene, build & TestFlight workflows |
| Full visual design system (tokens, colors, icons, components, responsive layout, copy) | [docs/DESIGN_SYSTEM.md](docs/DESIGN_SYSTEM.md) | Design tokens, component contracts, scales, accessibility |

## Design System & Theming

**The full design system is [docs/DESIGN_SYSTEM.md](docs/DESIGN_SYSTEM.md)**: tokens, page and service colours, scales, the shared components (section titles, filter chips, source icons, cards, states), Home, copy and accessibility. It translates desktop's rules (desktop `CLAUDE.md` "Design system: don't let it drift", #1380) to Compose and SwiftUI; when desktop changes a rule, change it there in the same piece of work. Where the apps stand against it: [docs/plans/2026-11-15-mobile-design-audit.md](docs/plans/2026-11-15-mobile-design-audit.md). The rules most often broken:
- **White text never sits on the theme accent** (`#a78bfa` in dark). Filled buttons, selected chips and standalone Play buttons use the fixed fill accent `#7c3aed` in both themes (a play button over art is desktop's white disc with on-art ink, `ArtPlayButton` / `PCArtPlayButton`) (Android `FillAccent`, iOS `PC.fillAccent`; Android's dark `onPrimary` is dark for the same reason).
- **Token values live once, in `shared/.../ui/DesignTokens.kt`**; `Color.kt` and `Theme.swift` only convert them. No colour literals outside the theme files, and success / warning / error are always the tokens.
- **Icons are desktop's.** Desktop's icon set and service logos are copied into shared code (`shared/.../ui/icons/DesktopIcons.kt`, generated by `scripts/sync-desktop-icons.js`; never edit it) and drawn by Android's `ParachordIcon` / `serviceLogoVector` and iOS's `PCIcon` / `PCServiceLogo`. The exception is a short list of system actions (back, share, more/overflow, close, search), which keep the platform's icon (`docs/DESIGN_SYSTEM.md` → Icons). Otherwise no Material icons, SF Symbols, text glyphs or pasted paths in new code; an icon desktop lacks is added on desktop first.
- **A service's colour is its plugin's manifest `color`**, through the shared `ServiceColors` (Android `serviceColor(id)`, iOS `ResolverColor.solid(id)`), never a hand-copied hex.
- **A page hero is one shared component per platform** (Android `PageHero`, iOS `PCPageHero`, rules in the shared `PageHero`): the ten pages with a hero (Search's in desktop's neutral grey) draw it in place of a top bar, in the page's gradient and pattern, with its line under the title.
- **One component per job, on each platform, and every screen uses it** (#761). If desktop has a component for it (section title, filter chips, page hero, track row, album / playlist / artist card, avatar, listener, status pill, empty and error states, menus), each app has exactly one, and its rules live in `shared/.../ui/`. `docs/DESIGN_SYSTEM.md` → Components has the table of names. Never build or restyle one on a screen; if you'd write a second copy, extract the first. Section titles and filter chips are styled as desktop's `SectionHeader` (20 / 700, text-primary, "See all" in the destination page's colour) and `FilterChips`.
- **Every track list draws the one track row** (Android `TrackRow`, iOS `PCTrackRow`, rules in the shared `TrackRowRules`, #760): desktop's columns, the source icons then the duration as the last column, durations lined up; the length falls back to a resolved source's, never "0:00"; each icon plays its source; a row nothing can play is dimmed. Never build a track row on a screen (`docs/DESIGN_SYSTEM.md` → TrackRow).
- **Stay on the scales**: type 11 · 12 · 13 · 14 · 16 · 20 · 24 · 28 · 48, 4-point spacing, radius 4 · 6 · 8 · 10 · 12 · 16 · full.
- **Size rows, grids and wide content from the window, never a fixed count** (shared `LayoutRules`; `docs/DESIGN_SYSTEM.md` → Scales → Tablets and landscape). A phone in portrait keeps its sizes; an iPad, a tablet or landscape fills its width: row cards grow (`rowCardWidth`), grids add columns (`gridColumns`), text and bars stop at a readable width. Android: `ui/components/AdaptiveLayout.kt`; iOS: `pcLayoutWidth` + `PCLayout`.
- **Copy**: plugin / service / source (never "resolver" in UI), track not song, "…" not "...", one plural helper, "Try again", no raw error messages.

### Brand Colors

The desktop uses **purple as the primary accent color**, not blue.

**Light theme:**
- Background: `#ffffff` (primary), `#f9fafb` (secondary), `#f3f4f6` (inset)
- Text: `#111827` (primary), `#4b5563` (secondary), `#6b7280` (tertiary)
- Borders: `#e5e7eb` (default), `#f3f4f6` (light)
- Accent: `#7c3aed` (purple, primary), with alpha variants
- Status: success `#10b981`, warning `#f59e0b`, error `#ef4444` for dots and icons; status text and fills have their own tokens (`docs/DESIGN_SYSTEM.md`)

**Dark theme:**
- Background: `#161616` (primary), `#1e1e1e` (secondary), `#252525` (elevated)
- Text: `#f3f4f6` (primary), `#9ca3af` (secondary), `#8b8f97` (tertiary)
- Accent: `#a78bfa` (lighter purple for contrast)

These are desktop's design-audit values (parachord#1393), held once in `shared/.../ui/DesignTokens.kt`.

**Brand color (icon background):** `#273441`

### Service Colors

A service's colour is its plugin's manifest `color` (Spotify `#1DB954`, Apple Music `#FA243C`, Bandcamp `#629AA9`, SoundCloud `#FF5500`, Subsonic `#14b8a6`, Local Files `#6366f1`, …; the full table is in `docs/DESIGN_SYSTEM.md`). Source icons are the service's logo on a square of that colour.

### Typography

System font stack: `-apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, 'Helvetica Neue'`

On Android, use the system default (Roboto) — this naturally matches.

### Component Styling Conventions

- **Cards/containers:** 10dp cards with 6dp art inside, 8dp buttons, rows and menus, subtle press states
- **Buttons:** Primary = fill accent `#7c3aed` + white text (both themes). Secondary = outline. Icon buttons = rounded-full
- **Inputs:** Border with purple focus ring
- **Spacing:** 4dp increment system (8, 12, 16dp common)
- **Shadows:** Subtle — small, medium, large levels. Don't over-shadow
- **Transitions:** Smooth color/opacity transitions on interactive elements
- **Text colors:** Primary for titles, secondary (gray) for artist names/metadata, purple for interactive/active states
- **Play button:** standalone, rounded-full, fill accent `#7c3aed` background, white icon; over art, a white disc with an on-art ink (`#111827`) triangle (`ArtPlayButton`)

### Dark Mode

The desktop supports dark/light mode toggle. Android should follow system theme by default, matching Material 3 conventions but using the desktop's color palette — not Material You dynamic colors.

**Theme toggle:** The app supports manual dark/light/system selection via settings (`MainViewModel.themeMode`). The resolved `darkTheme` boolean is passed to `ParachordTheme(darkTheme = darkTheme)` in `ParachordActivity`. This means `isSystemInDarkTheme()` does NOT reflect the app's actual theme — it only checks the Android system setting.

**Always use `ParachordTheme.isDark` instead of `isSystemInDarkTheme()`.** `ParachordTheme` provides `LocalIsDarkTheme` via `CompositionLocalProvider`, accessible as `ParachordTheme.isDark`. This respects the user's in-app toggle. The only places that should call `isSystemInDarkTheme()` are `Theme.kt` (default parameter) and `ParachordActivity` (system fallback for "auto" mode).

## Build & Deploy

- **Build + install to device:** `./gradlew installDebug` (NOT `assembleDebug`, which only builds the APK without installing)
- **After installing, force-stop the app** — Android keeps the old process alive with old code in memory. Either swipe away from recents or run: `adb shell am force-stop com.parachord.android.debug` (debug builds get a `.debug` suffix per the `applicationIdSuffix` in `app/build.gradle.kts`; targeting `com.parachord.android` silently no-ops on a debug install and you'll keep seeing the old code)
- **If code changes aren't reflected on device**, Android may cache optimized dex from a prior install. Do a full uninstall/reinstall: `adb uninstall com.parachord.android && adb install app/build/outputs/apk/debug/app-debug.apk` (clears app data)
- **Clean build if all else fails:** `./gradlew clean installDebug`
- **Release tags:** Android releases are `v<major>.<minor>.<patch>` tags (the "Release vX" commit on main, then the tag; the tag's CI run publishes to Google Play). The same run also builds the Android Automotive bundle (`bundleAutomotiveRelease`, `parachord-<tag>-automotive.aab` on the GitHub Release) and `publishBundle` uploads it to the Play Console's Android Automotive OS closed testing track (`AUTOMOTIVE_PLAY_TRACK` in `app/build.gradle.kts`, an `automotive:`-prefixed track name; the "List Play tracks" workflow lists the API names). A prerelease tag uploads no car bundle. That build type is the release build with `app/src/automotiveRelease/AndroidManifest.xml` over it (the automotive feature required, declared only there: Play refuses a phone bundle that declares it, even as optional, beside Android Auto's metadata, `CarManifestTest`; `com.android.automotive` declared, Android Auto's `com.google.android.gms.car.application` removed, `.ui.MainActivity` launcher alias removed so the car bundle ships zero `LAUNCHER` activities, `android:appCategory="audio"` inherited from `src/main`, screen orientation, Wi-Fi and camera optional), the same package and signing, and version code 1,000,000 + the phone's × 10 + `AUTOMOTIVE_BUILD` (`automotiveVersionCode`; 0.9.13's code 27 gives 1000270), so it's always higher than the phone's. Play burns a version code once anything with it is uploaded, even to a draft that's discarded, so a car build that must go up again before the next phone release raises `AUTOMOTIVE_BUILD` (0–9), back to 0 at the next phone release. `playConfigs` sends it to that track rather than the phone's. iOS TestFlight builds are tagged `ios-<version>-<build>` by `iosApp/scripts/testflight.sh` on the build branch's commit; never give an iOS build a `v` tag (`iosApp/AGENTS.md` → "Tagging an iOS build").
- **adb path** (not in shell PATH by default): `/Users/jherskowitz/Library/Android/sdk/platform-tools/adb`

### Working in a git worktree (`.worktrees/<branch>/`) — MANDATORY rules

This project uses git worktrees for in-progress branches. Cost: every cwd-sensitive command requires explicit attention. Skipping these checks burns hours of debugging "why aren't my changes deploying?" — multiple confirmed instances on this codebase, May 2026. **The general agent guidance to "avoid `cd` and use absolute paths" does NOT apply when the workspace is a worktree** — it's actively dangerous, because `./gradlew` resolves the project from cwd.

**Rule 1 — Every gradle (or any project-rooted) command MUST cd into the worktree first.**

```bash
cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/<branch> && ./gradlew installDebug
```

Do NOT rely on the Bash tool's "working directory persists between commands" behavior — empirically, it does not reliably hold across multi-call sessions in this environment. Re-`cd` on every gradle invocation. The 30-character prefix is cheap; silently building the wrong tree is not. If you need to run several commands in the worktree, chain them with `&&` in a single Bash call rather than relying on persistence.

**Alternative if `cd` is genuinely impossible:** `./gradlew --project-dir <worktree-path> <task>` — explicitly tells gradle which project to build. Equivalent safety, slightly more verbose.

**Rule 2 — Verify the APK was actually rebuilt before claiming success.**

The output of `./gradlew installDebug` reports `<N> actionable tasks: <X> executed, <Y> up-to-date`. After source edits:
- `1 executed, 57 up-to-date` ⇒ **only `installDebug` ran**, gradle thinks nothing else changed. Almost always means it's building from the wrong project root (your edits are in a different worktree). **STOP. Do not trust this build.**
- `<5 executed` after non-trivial source edits ⇒ suspicious. Investigate.
- `<full-count> executed` (e.g. `58 executed`) on a small edit ⇒ also suspicious — may indicate the build is on a different worktree where gradle's cache is cold.

Cross-check the APK file mtime:

```bash
ls -la <worktree>/app/build/outputs/apk/debug/app-debug.apk
```

If mtime is older than your most recent source edit, the build did not include your changes regardless of what gradle's exit code said.

**Rule 3 — Warning paths in gradle output are diagnostic.**

Gradle prints compile warnings as `file:///<absolute-path>/...`. Scan one or two:
- `file:///.../parachord-android/.worktrees/<branch>/app/...` ⇒ correct (worktree)
- `file:///.../parachord-android/app/...` (no `.worktrees/`) ⇒ wrong (main repo) — your build is going to the wrong tree

This is the fastest tell that you ran gradle from the wrong dir. Look at it on every build.

**Rule 4 — UI-visible state is NOT a signal that fresh code deployed.**

DB columns persist across APK reinstalls (SQLite lives in app data, untouched by `installDebug`). DataStore / SharedPreferences also persist. So if some piece of UI is reading from a previously-populated DB column or a cached pref, it will display correctly even if the APK has zero current code. **"Feature X is visible on the device" is consistent with both "new code deployed" and "old data still in DB."**

To verify a build deployed, choose a signal the new code is *required* to actively produce:
- A new logcat tag/string that didn't exist before (`adb logcat | grep <new-string>`)
- A behavior change observable only when the new code runs (a new badge appearing, a previously-broken interaction working)
- Process PID change (`adb shell pidof <package>`) confirming the install restarted the process — but this only confirms restart, not that the APK contents changed

Do NOT use as deployment confirmation:
- Cached UI state (artwork loading, persisted preferences, DB-row-derived chips)
- Logs from before the install timestamp
- Anything that worked under the previous build too

**Rule 5 — Edit tool paths are absolute and route to where you point them.**

The Edit/Write tools take absolute paths. If you're working in a worktree, every `file_path` argument must include `.worktrees/<branch>/`. A path missing that prefix writes to the main repo's working tree — which gradle (run from main) will then build, but if anyone else is running gradle from the worktree, they won't see the edit. Always start file paths with `/Users/.../parachord-android/.worktrees/<branch>/...` when the active branch lives in a worktree.

## Tech Stack (Android)

- **Language:** Kotlin (KMP shared module for cross-platform business logic)
- **UI:** Jetpack Compose + Material 3
- **Playback:** ExoPlayer (Media3) for local/stream, Spotify Web API (Connect) for Spotify, MusicKit JS WebView for Apple Music
- **Database:** SQLDelight (KMP, replaced Room in April 2026)
- **Preferences:** Jetpack DataStore (non-sensitive prefs) + EncryptedSharedPreferences via `SecureTokenStore` (OAuth tokens, API keys — AES-256-GCM backed by Android Keystore)
- **DI:** Koin (KMP, replaced Hilt in April 2026)
- **Networking:** Ktor `HttpClient` (all API calls — shared between Android + iOS). OkHttp engine on Android (Darwin on iOS). Retrofit was fully dropped (April 2026). OkHttp standalone is still used by scrobblers, AI .axe wrappers, OAuth flows, and the JS bridge.
- **Image loading:** Coil 2
- **Spotify:** Web API only — Spotify App Remote SDK and Spotify Auth SDK were removed (April 2026). All Spotify interaction is via the Connect HTTP API.

## Key Files

| Area | Files |
|------|-------|
| Resolver scoring | `shared/.../resolver/ResolverScoring.kt` |
| Resolver orchestration | `shared/.../resolver/{ResolverCoordinator,ResolverRuntime,ResolverGating}.kt` (shared fan-out / gating / re-score / rank), `app/.../resolver/{ResolverManager,AndroidResolverRuntime}.kt` (Android hints + native runtime), `shared/iosMain/.../{IosResolverCoordinator,IosResolverRuntime}.kt` (iOS delegate + native runtime) |
| Resolver cache | `resolver/TrackResolverCache.kt` |
| Playback routing | `playback/PlaybackRouter.kt`, `PlaybackController.kt`; Play on a stopped track: `shared/.../playback/{LoadOnPlay,PlayFailure}.kt`, `app/.../playback/LoadOnPlay.kt`; Android Auto connection: `app/.../playback/{CarConnections,CarConnectionState}.kt` |
| Metadata cascade | `data/metadata/MetadataService.kt`, `*Provider.kt` |
| MBID enrichment | `shared/.../metadata/MbidEnrichmentService.kt` (typealias shim in `data/metadata/`), `shared/.../api/ListenBrainzClient.kt` (`mbidMapperLookup`) |
| Image enrichment | `shared/.../metadata/ImageEnrichmentService.kt` (typealias shim in `data/metadata/`); platform-specific 2x2 mosaic via `composeMosaicAndroid` lambda; mosaics follow their tracks and survive iOS container moves (`PlaylistMosaicPaths`, see "Playlist Mosaics — Follow the Tracks") |
| Scrobbling | `shared/.../playback/scrobbler/{ScrobbleManager,Scrobbler,ListenBrainzScrobbler,LastFmScrobbler,LibreFmScrobbler,LbSourceEnrichment,ScrobblePluginDispatch}.kt` (KMP-shared, #193; app-side `playback/scrobbler/*` are typealias shims). Android JS dispatch: `playback/JsScrobblePluginDispatcher.kt`. Last.fm signing: `shared/.../api/LastFmSigning.kt` |
| Local file scanning | `data/scanner/MediaScanner.kt` |
| Collection merge (#713) | `shared/.../library/{CollectionLibrary,CollectionRepository,HiddenLocalAlbums,CollectionArtLookup,LocalAlbumPage,FileTags,LocalTagsRescan}.kt` |
| Playback handlers | `playback/handlers/SpotifyPlaybackHandler.kt`, `AppleMusicPlaybackHandler.kt`, `SoundCloudPlaybackHandler.kt` + `SoundCloudWidgetBridge.kt` (`assets/js/soundcloud-widget.html`), `BandcampPlaybackHandler.kt` + `BandcampEmbedBridge.kt` (`assets/js/bandcamp-embed-control.js`) |
| Apple Music bridge | `playback/handlers/MusicKitWebBridge.kt`, `assets/js/musickit-bridge.html` |
| Settings/defaults | `shared/.../settings/SettingsStore.kt` (typealias shim in `data/store/`); `shared/.../store/KvStore.kt` + `KvStoreFactory` (Android: SharedPreferences, iOS: NSUserDefaults) |
| Theme | `ui/theme/Theme.kt` |
| Shared UI components | `ui/components/AlbumContextMenu.kt`, `ui/components/ArtistContextMenu.kt`, `ui/components/TrackContextMenu.kt`, `ui/components/TrackRow.kt`, `ui/components/ResolverIcon.kt` |
| Home | `shared/.../home/` (`HomeSession`, `HomeState`, `HomeSources`, `RepositoryHomeSources`, `HomeModel`, `HomePlaylists`, `HistoryMixes`, `HomeLower`, `GettingStarted*`, `ConcertsNearYou`, `ConcertArtistImages`, `JumpTileArtLookup`), `ui/screens/home/` (`HomeViewModel`, `HomeScreen`, `HomeHeader`, `HomeJumpBackIn`, `HomeRows`, `HomeLowerSections`, `HomeGettingStarted`) |
| Home (queues, iOS bridge) | `shared/.../home/{HomeQueues,HomeRows}.kt` (what a tap plays; `homeSectionVisibility`), `shared/iosMain/.../ios/IosHomePage.kt` (`IosHomeSession`, the DTOs), `IosContainer.{homeSession,homeSources,updateHomePlayback}`, `iosApp/Parachord/{HomeScreen,HomeModel,HomeHeader,HomeJumpBackIn,HomeRows,HomeLowerSections,HomeGettingStarted}.swift` |
| Weekly playlists | `shared/.../recommendations/WeeklyPlaylistHeader.kt` (the header), `shared/.../repository/WeeklyPlaylistsRepository.kt` (tracks by id), `ui/screens/playlists/WeeklyPlaylistScreen.kt`, `WeeklyPlaylistViewModel.kt`, iOS `PlaylistDetailView.swift` |
| Home (shared model) | `shared/.../home/{HomeModel,HomePlaylists,PlaylistFreshness,HistoryMixes,GettingStarted,HomeSetup,HomeBanners,ConcertsNearYou}.kt`, `shared/.../format/TimeAgo.kt`, `shared/.../repository/HistoryMixesRepository.kt`, `shared/.../deeplink/ChatPrompt.kt` |
| Concerts / On Tour | `data/repository/ConcertsRepository.kt`, `data/api/TicketmasterApi.kt`, `data/api/SeatGeekApi.kt`, `ui/screens/discover/ConcertsScreen.kt` |
| .axe plugin system | `shared/.../plugin/JsRuntime.kt`, `shared/.../plugin/PluginManager.kt`, `shared/.../plugin/PluginSyncService.kt`, `shared/.../plugin/PluginFileAccess.kt` |
| JS bridge | `bridge/JsBridge.kt`, `bridge/NativeBridge.kt`, `assets/js/bootstrap.html`, `assets/js/resolver-loader.js` |
| .axe AI wrapper | `ai/providers/AxeAiProvider.kt` |
| .axe scrobbler wrapper | `playback/scrobbler/AxeScrobbler.kt` |
| Bundled plugins | `assets/plugins/*.axe` (19 files) |
| OAuth | `auth/OAuthManager.kt`, `auth/OAuthRedirectActivity.kt` |
| Secure token storage | `shared/.../store/SecureTokenStore.kt` (interface), `AndroidSecureTokenStore` (EncryptedSharedPreferences via Keystore), `IosSecureTokenStore` (Keychain via multiplatform-settings) |
| Activity tracking | `app/CurrentActivityHolder.kt` |
| Security policy | `SECURITY.md` |
| KMP shared module | `shared/src/commonMain/kotlin/com/parachord/shared/` — models, API clients (Ktor), DI, DB (SQLDelight), plugins, resolver, metadata, AI orchestration + providers, playback queue, sync engine + providers, repositories (all 9), settings, deeplink, config, platform abstractions |
| KMP iOS actuals | `shared/src/iosMain/kotlin/com/parachord/shared/` — `Platform.ios.kt`, `DriverFactory.ios.kt`, `HttpClientFactory.ios.kt`, `PluginFileAccess.ios.kt`, `KvStoreFactory.kt`, `IosSecureTokenStore.kt` |
| DI module | `di/AndroidModule.kt` (Koin — ~200 bindings replacing 4 Hilt modules) |
| Security configs | `res/xml/network_security_config.xml`, `res/xml/data_extraction_rules.xml` |

## KMP Shared Module

The `:shared` module (`shared/`) contains Kotlin Multiplatform code shared between Android and a future iOS app. The `:app` module depends on `:shared`.

**Status (April 29, 2026): KMP migration is feature-complete.** All business logic lives in `shared/commonMain/`. Both `iosArm64` and `iosSimulatorArm64` compile green. iOS just needs a Swift app shell — repositories, AI, sync, resolvers, etc. are all callable from `import shared`.

**What lives in shared/commonMain:**
- Platform abstractions: `Log`, `randomUUID()`, `currentTimeMillis()` (expect/actual in androidMain/iosMain)
- Models: `Track`, `Album`, `Artist`, `Playlist`, `PlaylistTrack`, `Friend`, `ChatMessage`, `SearchHistory`, `SyncSource` + charts/history/recommendation models, `AiAlbumSuggestion`/`AiArtistSuggestion`, `RecommendedTrack`/`RecommendedArtist`
- API clients (Ktor): Spotify, Last.fm, MusicBrainz, AppleMusic, Ticketmaster, SeatGeek, ListenBrainz, Discogs, Wikipedia, SmartLinks. Single shared `HttpClient` with 60s `requestTimeoutMillis`, `OAuthRefreshPlugin` for 401-driven token refresh, `User-Agent` injection. Retrofit fully dropped from `:app`.
- Database: SQLDelight `.sq` files matching the old Room v12 schema (9 tables). SQLDelight is the live database; Room was removed. DAOs (`TrackDao`, `AlbumDao`, etc.) are concrete shared classes wrapping `*Queries`.
- DI: Koin `sharedModule` with Ktor client + DAO + repository bindings
- Plugin system: `JsRuntime` interface, `PluginManager`, `PluginSyncService`, `PluginFileAccess` (expect/actual)
- All 9 repositories: `ChartsRepository`, `ConcertsRepository`, `CriticalDarlingsRepository`, `FreshDropsRepository`, `FriendsRepository`, `HistoryRepository`, `LibraryRepository`, `RecommendationsRepository`, `WeeklyPlaylistsRepository`. App-side files are typealias shims.
- Sync engine: `SyncEngine`, `SyncProvider` interface, `SpotifySyncProvider`, `AppleMusicSyncProvider`, multi-provider iteration, three-layer dedup, four-piece mirror propagation rules.
- Metadata enrichment: `MbidEnrichmentService` (Mapper cache via `cacheRead`/`cacheWrite` lambdas), `ImageEnrichmentService` (mosaic composite via platform `composeMosaic` lambda).
- AI orchestration: `AiChatService`, `AiRecommendationService`, `ChatContextProvider`, `ChatCardEnricher`. System prompts and tool-call protocol live in shared.
- AI providers (Ktor): `ChatGptProvider`, `ClaudeProvider`, `GeminiProvider`. Identical wire formats and prompt handling on both platforms.
- AI tool surface: `DjToolDefinitions` (schemas), `DjToolExecutor` interface (single-method dispatch).
- Settings: `SettingsStore` backed by `KvStore` (multiplatform-settings) + `SecureTokenStore` (encrypted tokens).
- Business logic: `ResolverScoring`, `ResolverModels`, `MetadataService`, `MetadataProvider` interface, `QueueManager`, `DeepLinkAction`, `PlaybackEngine` interface, `AppConfig`.

**iOS actuals (`shared/iosMain/`):**
- `Platform.ios.kt` — `Log` (NSLog), `randomUUID` (NSUUID), `currentTimeMillis` (NSDate)
- `DriverFactory.ios.kt` — SQLDelight Native driver
- `HttpClientFactory.ios.kt` — Ktor Darwin engine
- `PluginFileAccess.ios.kt` — `NSBundle` (bundled) + `NSApplicationSupportDirectory/plugins/` (cached)
- `KvStoreFactory.kt` — `NSUserDefaults` suite (`parachord_kmp_prefs`)
- `IosSecureTokenStore.kt` — Keychain via multiplatform-settings `KeychainSettings` (service `com.parachord.tokens`)

**What stays in :app (genuinely Android-only):**
- All Compose UI (~82 files), Android `ViewModel`s + `viewModelScope`
- Media3 stack: `PlaybackService`/`MediaSessionService`, `PlaybackController`, `PlaybackRouter`
- `SpotifyPlaybackHandler`, `AppleMusicPlaybackHandler` (`MusicKitWebBridge`), `SoundCloudPlaybackHandler`
- `JsBridge` (WebView), `NativeBridge`, `MediaScanner` (ContentResolver), `NetworkMonitor` (ConnectivityManager)
- `OAuthManager`, `OAuthRedirectActivity` (Custom Tabs), `CurrentActivityHolder`
- `PluginSyncService` (WorkManager scheduling — the underlying sync runs in shared)
- The Android `DjToolExecutor` concrete class (dispatches into `PlaybackController`); the interface lives in shared
- Entity files → typealiases to shared models (`TrackEntity = Track`, etc.)
- The `composeMosaicAndroid` function (Coil + Bitmap) forwarded into the shared `ImageEnrichmentService`

**Bridge pattern:** App-module files that were moved to shared become thin typealiases (e.g., `typealias TrackEntity = com.parachord.shared.model.Track`). This preserves all existing imports across the app without mass-renaming. The typealiases live in the original packages: `data/db/entity/`, `data/repository/`, `data/metadata/`, `ai/`, `ai/providers/`, `ai/tools/`, `plugin/`, `deeplink/`.

**Lambda forwarding pattern:** When a shared class needs platform-specific resources (file I/O, image decoding, MBID lookups), the shared signature takes a `suspend (...) -> X` lambda and the platform-specific Koin binding wires the closure. Examples:
- `cacheRead`/`cacheWrite: suspend () -> String?` for disk caches (`CriticalDarlingsRepository`, `RecommendationsRepository`, `FreshDropsRepository`, `ChartsRepository`, `LibraryRepository`, `MbidEnrichmentService`, `AiRecommendationService`). Every Discover card's repository saves its last answer this way, so a failed request shows the last list rather than an empty card (`ChartsRepository` joined them for #570: Apple's chart feed timing out at launch left Home's Pop of the Tops card empty).
- `composeMosaic: suspend (playlistId, urls) -> String?` for the Coil-based 2x2 mosaic in `ImageEnrichmentService`.
- `getPlaybackSnapshot: suspend () -> ChatPlaybackSnapshot` for `ChatContextProvider` reading from `PlaybackStateHolder`.
- `mbidEnrichTrack`/`mbidEnrichBatch` in `LibraryRepository` (kept for symmetry; `MbidEnrichmentService` is now itself shared).

## Common Mistakes to Avoid

### Key Security & Rate-Limit Rules

Always-on guardrails (full rationale, test coverage, and Apple Music JWT rotation details live in [docs/agents/security-and-auth.md](docs/agents/security-and-auth.md)):

- **No credential reaches a log line.** Add any new secret header or query parameter name once in `SecretRedaction`; HTTP logging stays `LogLevel.NONE` in release (`AppConfig.isDebug` false).
- **Never add secrets to `BuildConfig` expecting confidentiality.** This repo is open source; use per-user BYO credentials for anything confidential.
- **Global User-Agent is required, and its contact URL must resolve (HTTP 200).** Build every client's UA from the shared `parachordUserAgent` (`https://parachord.com`) and inherit the global OkHttp interceptor (`client.newBuilder()`).
- **MusicBrainz is throttled to 1 req/sec, serialized (`Semaphore(1)` + 1100 ms gap).** Never widen concurrency or undo `RateLimitGate.awaitRequestGap`.
- **Never enable Ktor `HttpRequestRetry`'s status-based retry on the shared client.** `installSharedPlugins` retries transport failures only (`retryIf { _, _ -> false }`) — retrying 503 triples requests against a throttled MusicBrainz.

### Both Platforms

1. **Don't assume provider responsibilities.** MusicBrainz handles discography/tracklists. Last.fm handles bios/images. Check the desktop first.
2. **Don't use `sources.firstOrNull()` / `sources.first`.** Always use `ResolverScoring.selectBest()` (or its iOS equivalent) for source selection.
3. **Don't skip the resolver pipeline.** Even if you have a direct URL, route through `ResolverManager` → `ResolverScoring` → `PlaybackRouter` to maintain consistent behavior.
4. **Don't use blue as the accent color.** The brand accent is purple (`#7c3aed` light / `#a78bfa` dark).
5. **Don't return or select sources below the confidence floor.** `ResolverScoring.selectBest()` filters out sources with confidence < `MIN_CONFIDENCE_THRESHOLD` (0.60). `scoreConfidence()` returns 0.95 ONLY when BOTH title AND artist substring-match — single-axis matches (wrong artist, or wrong title) collapse to 0.50 so the floor filters them. This mirrors desktop's `validateResolvedTrack` two-stage gate exactly: validation pass + priority sort. A title-only match (e.g., a different artist's "Mariana") must NOT win against a correct local file just because applemusic has higher priority. If porting to iOS, replicate this gate.
6. **Don't natively reimplement `.axe` plugin functionality — ASK FIRST.** The `.axe`/marketplace plugin is the cross-platform source of truth: portability, marketplace updates, "one place for everyone." If a plugin already provides something — `resolve`, `listModels`, the model `options`/`fallbackOptions`/`default`, scrobble, AI chat — **call the plugin, don't write a native Kotlin/Swift equivalent.** A native reimplementation forks behavior and goes stale (we shipped a native per-provider `listModels` when `chatgpt.axe`/`gemini.axe` already had one — #223; it was reverted). **Before writing any native reimplementation of `.axe` logic, STOP and check with the user, with a concrete reason** (e.g. the `.axe` genuinely can't do it on this platform). The ONE legitimate native layer is the host GLUE that *runs* the `.axe` (e.g. iOS's JavaScriptCore unique-key polling for async `.axe` calls, the `NativeBridge` fetch polyfill) — never a reimplementation of the plugin's own logic. **Corollary (dispatch side): don't hardwire per-service hosts/logic into a feature** (`when (host) { "open.spotify.com" -> … }`) — route through the resolver registry (`findResolverForUrl` + `lookupPlaylist`/`resolve`/…) so new service plugins drop in with zero feature code. See "Extensibility principle — abstract over the plugin registry" in [docs/agents/plugins-axe.md](docs/agents/plugins-axe.md).

### KMP / shared/commonMain rules

When writing or editing code in `shared/src/commonMain/`, the JVM stdlib is NOT available — only Kotlin stdlib + Kotlin/Native bridges + the dependencies declared in `shared/build.gradle.kts`. These JVM-isms compile fine on Android then break the iOS build:

1. **Don't use `System.currentTimeMillis()`.** Use the shared `com.parachord.shared.platform.currentTimeMillis()` expect (which delegates to `System.currentTimeMillis()` on Android and `NSDate().timeIntervalSince1970 * 1000` on iOS).
2. **Don't use `java.util.UUID.randomUUID().toString()`.** Use the shared `com.parachord.shared.platform.randomUUID()` expect.
3. **Don't use `@Volatile` without an import.** The default-resolved `kotlin.jvm.Volatile` is JVM-only. Add `import kotlin.concurrent.Volatile` (the KMP version).
4. **Don't use `Map<K,V>.toSortedMap()`.** It returns `java.util.TreeMap` and doesn't exist on Native. Use `.entries.sortedBy { it.key }` instead.
5. **Don't use `java.util.concurrent.ConcurrentHashMap` / `newKeySet()`.** Replace with `kotlinx.coroutines.sync.Mutex` + a plain `MutableMap` / `MutableSet` (suspend lock around access). The 5 enrichment + repository moves all follow this pattern.
6. **Don't use `Dispatchers.IO`.** commonMain only has `Default` and `Main`. The shared DAOs already wrap their queries in `withContext(Dispatchers.Default)`, and Ktor is async by default — most call sites can just drop the `withContext(Dispatchers.IO)` wrapper.
7. **Don't use `SecurityException`, `IOException`, `IllegalThreadStateException`, etc.** Stick to Kotlin's `IllegalArgumentException` / `IllegalStateException` / generic `Exception`. The exception type rarely matters — callers usually catch `Exception` anyway.
8. **Don't use `java.io.File` / `java.text.SimpleDateFormat` / `java.util.Date` / `java.util.Locale`.** For dates, use `kotlinx-datetime` (`Clock.System.todayIn`, `LocalDate`, `DateTimeUnit`). For file I/O, see the lambda forwarding pattern below.
9. **Lambda forwarding for platform-specific resources.** When a shared class needs file I/O, image decoding, MBID lookups, or anything else that's platform-tied, the shared signature takes a `suspend (...) -> X` lambda and the platform-specific Koin binding wires the closure. See the "Lambda forwarding pattern" section under "KMP Shared Module" for examples (`cacheRead`/`cacheWrite`, `composeMosaic`, `getPlaybackSnapshot`, etc.).
10. **Use `internal` sparingly across modules.** `internal` in `shared/commonMain` means visible within the `:shared` module. Code in `:app` (different Gradle module) can't see internals. If a helper needs to be tested from `:app` tests, make it `public` (or move the test into shared).
11. **Don't name a Swift-facing model property `description`** (or `hash`, `debugDescription` — any `NSObject` member). On the iOS side a Kotlin `description` property is shadowed by ObjC's `NSObject.description`, so Swift reads back the data-class `toString()` instead of the field value — a silent mis-render, not a compile error. Use `summary` / `blurb` / `text`. This applies to any `data class` in `shared/` (commonMain or iosMain) that Swift consumes. Shipped + fixed once on the iOS Discover screen.
12. **Don't call a `crossinline` builder lambda bare inside a Ktor request block — bind its receiver with `apply()`.** `LastFmClient.guardedGet` built each request as `httpClient.get(BASE_URL) { build(); parameter("format","json") }` where `build: crossinline HttpRequestBuilder.() -> Unit`. A bare `build()` does **not** bind its receiver to the `get` builder, so it silently no-ops — every Last.fm request went out with only `format=json` and **no** `method`/`artist`/`api_key`, Last.fm returned 400 error 6, and every Last.fm call (artist top tracks/info, charts, friends, recent tracks) came back **empty**. Fails identically on JVM (Android) and Native (iOS); was latent + invisible on Android because Spotify supplied the same metadata. Fix: `httpClient.get(BASE_URL) { apply(build); … }`. Regression guard: `LastFmClientParamsTest`. (June 2026, #183.) General lesson: when a request-builder lambda's params silently vanish, suspect an unbound receiver.
13. **Kotlin/Native's `Regex` rejects `\p{N}` — and a throwing top-level val poisons the whole FILE.** The JVM accepts every Unicode class; Native accepts `\p{L}`, `\p{M}`, `\p{Nd}`, `\p{Lu}`, `\p{IsL}` but throws `PatternSyntaxException: No such character class` on `\p{N}` and `\p{IsAlphabetic}`. Use the shared `LETTER_OR_NUMBER_CLASS` (`\p{L}\p{Nd}\p{Nl}\p{No}`, `ResolverModels.kt`) — N is exactly Nd ∪ Nl ∪ No. The failure mode is the dangerous part: a top-level `val X = Regex(...)` that throws during Native file initialization makes EVERY function in that file throw `FileFailedToInitializeException` (a Kotlin `Error`) — in #404 that would have taken down `scoreConfidence`/`validateIsrc`/`selectBestMatch` on iOS while all 1,300+ JVM tests stayed green. **Any change touching regex classes, Unicode, or string normalization in `commonMain` must run `./gradlew :shared:iosSimulatorArm64Test`** — the JVM suite cannot see this class of bug. CI now runs it too (`.github/workflows/ios-tests.yml`, on every PR/push touching `shared/**` or build config) — but run it locally before pushing; CI is the backstop, not the first look.
14. **No `,` (or `. ; : / < > [ ] ( ) \`) inside backtick test names in `commonTest`.** Legal on the JVM, a compile error on Kotlin/Native — and one bad name fails the ENTIRE `compileTestKotlinIosSimulatorArm64`, silently disabling every shared test on iOS. Five such names (#370, #387) kept the iOS suite dark for ~5 weeks until #404. Use ` — ` instead of `, `.

> **iOS app guide:** everything iOS-specific — Xcode `project.pbxproj` mechanics, the full set of KMP→Swift bridging gotchas (primitive `Double` bridges directly with no `.doubleValue`; big initializers overwhelm Swift's type-checker in closures; flatten nested response types to DTOs; `FlowWatcher` for collecting Flows), JavaScriptCore polyfill split (Kotlin owns lifecycle, Swift attaches callables), CoreGraphics/UIKit (`UIImageJPEGRepresentation`, `format.scale = 1.0`), and the simulator build/screenshot workflow — lives in **`iosApp/AGENTS.md`**. Read it before touching `iosApp/` or `shared/src/iosMain/`.

### Android-Specific

5. **Don't double URL-decode.** Jetpack Navigation already decodes URI path segments. Use `Uri.encode()` for encoding (not `URLEncoder.encode()` which uses `+` for spaces).
6. **Don't play unresolved tracks without on-the-fly resolution.** Ephemeral tracks (weekly playlists, recommendations, DJ chat results) have no `resolver`, `sourceUrl`, or streaming IDs when first created — they're just metadata (title/artist/album). `PlaybackController.playTrackInternal` will resolve them on-the-fly if needed, but for best UX call `TrackResolverCache.resolveInBackground()` when tracks are loaded so resolver badges appear and playback starts faster.
7. **Don't use grids for horizontally-scrollable content on mobile.** Desktop's multi-column grids don't work on narrow screens — use `LazyRow` carousels with fixed-width cards instead. Home's rows and halves use this pattern (140 dp cards, `RecCardWidth`).
8. **Ephemeral playlists need their own screen and ViewModel.** Weekly playlists from ListenBrainz are not stored in Room — they use `WeeklyPlaylistScreen`/`WeeklyPlaylistViewModel` with a "Save" button (matching desktop's ephemeral playlist pattern). Don't try to reuse `PlaylistDetailScreen` which expects a Room-backed `PlaylistEntity`.
9. **Don't use `isSystemInDarkTheme()` in composables.** The app has a manual dark/light/system toggle. `isSystemInDarkTheme()` only checks the Android system setting, not the app preference. Use `ParachordTheme.isDark` instead, which reads from `LocalIsDarkTheme` provided by `ParachordTheme`. See the Dark Mode section above.
10. **Don't block the Apple Music polling loop.** Never call `withContext` on a suspend function that awaits a network response (like `MusicKitWebBridge.evaluate()` / `preload()`) inline in `startAppleMusicStatePolling()`. This freezes position updates and the safety-net auto-advance check. Use `scope.launch` (fire-and-forget) for any async work that doesn't need its result in the same loop iteration.
11. **Don't use inconsistent null defaults in filter/count pairs.** When counting items by a nullable field and filtering by it, both operations must normalize nulls the same way. E.g., `groupBy { it.type?.lowercase() ?: "album" }` counts null as "album", but `filter { it.type?.lowercase() == "album" }` excludes null. Use `((it.type?.lowercase()) ?: "album")` in both places.
12. **Don't call `router.stopExternalPlayback()` before `playTrackInternal()` in advance paths.** The async `stop()` races with the new `play()` — MusicKit's deferred stop arrives after the new track starts, pausing it. `handler.play()` replaces the queue directly for same-handler transitions. See "External Playback Background Survival" section.
13. **Don't call `ctrl.stop()` during external→external transitions.** Stopping ExoPlayer triggers `MediaSessionService` auto-demotion from foreground. Skip `stop()`/`prepare()` when `wasAlreadyExternal` is true — just update metadata with `setMediaItems()`.
14. **Don't call `WebView.onResume()`/`resumeTimers()` from Activity lifecycle callbacks.** These can block the main thread when the Chromium renderer is suspending, causing a background ANR. Call `keepAlive()` from `MusicKitWebBridge.play()` instead (runs in foreground before each track).
15. **Don't use `LAYER_TYPE_HARDWARE` on the MusicKit WebView.** The headless WebView doesn't render visually; hardware acceleration causes GPU context teardown on screen-off that disrupts audio. Use `LAYER_TYPE_NONE`.
16. **Don't call `MusicKitWebBridge.preload()` during active playback.** The catalog API request through the same MusicKit JS instance disrupts the active audio stream. Pre-resolve the Apple Music ID only; skip the actual `preload()` call.
17. **Don't run end-detection on stale Apple Music poll data.** When `pollPlaybackState()` times out (Main thread deferred in Doze), cached `isPlaying` may be stale. Only check `isOurTrackDone()` when the poll succeeded.
18. **Don't fire Spotify's stale-position watchdog during poll failures.** If API polls are failing (Doze network delays), position won't update — but that doesn't mean the track stopped. Only trigger the 15s stale-position watchdog when polls answer: no failures AND a poll answered within 3 s (`staleWatchdogFires`). A request on a cut network hangs 30 s without counting as a failure.
19. **Don't use the Spotify launch intent as the primary wake strategy.** It opens Spotify's activity, which is jarring UX. Use the media button broadcast (invisible) first; only fall back to the launch intent after 2s if the broadcast fails (Spotify fully killed). Do NOT immediately bring our app back to front after launching — this causes Android to deprioritize Spotify before it can initialize and register as a Connect device.
20. **Don't assume `deviceVerified` means Spotify is running locally.** Remote devices (TVs, computers) appear in the Spotify API without local Spotify running. `resolveLocalDevice()` must always call `ensureSpotifyRunning()` when the user picks "This device", regardless of `deviceVerified`.
23. **Don't save the resolved Spotify device ID as the preferred device when the user picks "This device".** The real device ID changes between Spotify sessions (process restarts). Save `LOCAL_DEVICE_ID` instead so the preference survives cold starts. The `resolveLocalDevice()` function resolves the real ID at play time.
24. **Don't use a short timeout after launching Spotify from a killed state.** Cold-launching Spotify takes ~5-6s to register as a Connect device (process start + auth + server registration). Extend the polling deadline to 12s when the launch intent fallback fires.
21. **Don't use compounding retry layers for Spotify playback.** The old `playWithRetry(3) × attemptPlay 502 retries(3) × verification(5 polls)` compounded to 27.5s worst case. Use a single-pass flow: one `attemptPlay()` with a single 502 retry and 2 quick verification polls.
22. **Don't require preferred Spotify devices to be active.** An inactive but present device just needs a transfer. Only show the device picker when the preferred device is completely absent from the API response (device removed/renamed).
25. **Don't use synchronous `NativeBridge.fetch()` for .axe plugin HTTP requests.** Synchronous fetch blocks the WebView JS thread, preventing concurrent plugin execution (e.g., Bandcamp search blocks while YouTube fetch hangs). Use `NativeBridge.fetchAsync()` with a callback pattern instead — HTTP runs on `Dispatchers.IO`, result injected back via `evaluateJavascript()`.
26. **Don't use JS template literals (backticks) to pass .axe JSON to `evaluateJavascript`.** Backticks and `$` in the embedded JS code break the template string. Use Base64-encoding: `atob('${base64}')` in JS to decode.
27. **Don't use async IIFE with `evaluateJavascript`.** It returns a `Promise` object (`{}`) not the resolved value. Use a callback pattern: store result in `window.__lastPluginResult`, then read it in a second `evaluate()` call.
28. **Don't manage audio focus explicitly during external playback.** Chromium's WebView has its own `AudioFocusDelegate`. Our explicit `requestAudioFocus()` competed with it, causing `AUDIOFOCUS_LOSS` → we paused MusicKit → stopped playback mid-song. Let Chromium handle it for WebView audio; Spotify handles its own.
29. **Don't use `catch (e: Exception)` in coroutine loops that should be cancellable.** `CancellationException` extends `Exception` in Kotlin. A generic catch swallows it, letting the loop continue through every iteration after cancellation (20 phantom "failed" logs in microseconds). Always `catch (e: CancellationException) { throw e }` before the generic catch, or use `catch (e: Exception) { if (e is CancellationException) throw e; ... }`.
30. **Don't call `transferPlayback()` before `startPlayback()` for Spotify.** The separate transfer activates the device, which causes Spotify to auto-resume its last track for ~270ms before our `startPlayback` replaces it. `startPlayback` with `device_id` activates inactive devices automatically — the transfer is redundant and causes an audible blip.
31. **Don't fire `startPlayback` with a cached Spotify device ID without verifying it first.** Spotify device IDs change when Spotify's process restarts. Call `getDevices()` first, check the cached ID is still in the list. If stale, clear `lastResolvedLocalId` and `deviceVerified` and fall through to the normal wake flow. Without this, stale IDs return 404 and the full flow (including the visible launch intent) fires needlessly.
32. **Don't create per-API OkHttpClients without the User-Agent interceptor.** The shared `OkHttpClient` in `AndroidModule.kt` has a global `User-Agent: Parachord/<version>` interceptor. MusicBrainz specifically blocks the default `okhttp/4.x.y` UA with HTTP 403. If you need a per-API client (e.g., different timeout), use `client.newBuilder().addInterceptor(...)` to inherit the UA interceptor.
33. **Don't use JS `if` statements inside `MusicKitWebBridge.evaluate()`.** The `evaluate()` wrapper wraps the script as `var p = $script;` — an `if` statement is not a valid JS expression. Use IIFE: `(function() { if (...) ...; return true; })()` or the Base64 approach from PluginManager.
34. **Don't use nested `hapticClickable` / `clickable` modifiers in LazyColumn items.** When the list updates progressively (e.g., Fresh Drops emitting new results every 5 artists), closures in LazyColumn items can fire with stale-captured data, navigating to the wrong item. Use a single click target per row.
35. **Don't call `MutableList.removeFirst()` / `removeLast()`.** JDK 21 added native `List.removeFirst()` methods, and Kotlin 2.0+ compiles the call to the JVM method instead of the old stdlib extension. Android's runtime (API ≤ 35) has no such method, so the call throws `NoSuchMethodError` at runtime. Use `removeAt(0)` / `removeAt(lastIndex)` instead. Unit tests catch this on JDK 17 too — the same bytecode resolves through the JDK interface.
36. **Unit tests need `testOptions.unitTests.isReturnDefaultValues = true`.** Otherwise any production code that calls `Log.d`, `Uri.parse`, or any other `android.*` method from under test throws `RuntimeException: Method ... not mocked`. This is set in `app/build.gradle.kts` — don't remove it. If you legitimately need an Android stub to return something other than the default, mock the specific call in that test.
37. **Don't bind a class with a defaulted or lambda constructor parameter with `singleOf(::X)`.** `singleOf` resolves every constructor parameter from the graph and ignores Kotlin defaults, so a missing type (a `() -> Long` clock, an optional cache) crashes the app at launch (bc47c23, #305). Use an explicit `single { X(get(), …) }` so the default applies. `KoinModuleVerifyTest` builds the real graph and resolves every definition, so it fails on this; keep it passing. It also fails on a **dependency cycle** (A needs B needs … needs A, which Koin resolves until the stack overflows): #500 made `OAuthManager` → `SoundCloudAuth` → `HttpClient` → `OAuthTokenRefresher` → `OAuthManager`, and every Android launch crashed (#503). Break a cycle with a `Lazy<X>` constructor parameter (`lazy { get<X>() }` in the binding) on the side that only needs X after startup.
38. **Don't rely on `MediaSession.Callback.onDisconnected` to know the car left.** Media3 1.5.1 never calls it for a legacy `MediaBrowserCompat` connection, which Android Auto may use, so a controller tracked from `onConnect` can outlive the car. Check Android Auto's own car-connection provider at the moment it matters (`CarConnections.confirmed`), and let it only veto.
39. **Don't drop a pending auto-skip on a request that plays nothing.** The 600 ms skip past an unplayable track (`scheduleAutoSkip`) is dropped only when another play began (`playsBegun`) or is starting, or the track changed. Dropping it on a request that started nothing (Previous restarting the track) leaves the queue stopped on a track that can't play, with the play-start foreground still held.
40. **Don't let Media3 demote between two tracks, and don't drop a held foreground before a local play from the background.** Media3 takes the service out of the foreground at a local track's `STATE_ENDED`; nothing started afterwards by the queue can take it back with the app not visible (#614). Keep it at the end (`foregroundKeeper` → `keepForegroundAtLocalTrackEnd`), and hand it to Media3 once ExoPlayer plays (no `ACTION_EXTERNAL_PLAYBACK_STOP` first). See "A local track's end keeps the foreground".
41. **Route the session's play and pause by the controller's state too.** `ExternalPlaybackForwardingPlayer.externalMode` arrives by an intent and lags the controller. Routing play/pause to `togglePlayPause` on `externalMode` alone sent the controller's own `ctrl.play()` (a local track after an external one) back to `togglePlayPause`, whose local branch called `ctrl.play()` again, synchronously on the main thread: an ANR on a Pixel 9a (Nov 2026). `sessionPlayPauseGoesToController(externalMode, controller.isExternalPlaybackActive)`, plus a re-entrancy backstop, as `ownsSessionSeek` does for seeks (#607).

### iOS-Specific

6. **Don't use SwiftUI `.tint()` or `.accentColor()` globally.** These override with system blue. Set explicit purple on each interactive element.
7. **Don't forget `AVAudioSession` configuration.** Call `setCategory(.playback)` before any `AVPlayer.play()` — otherwise audio won't play when the app is backgrounded or the device is silenced.
8. **Don't use `NavigationView`.** It's deprecated. Use `NavigationStack` (iOS 16+).
9. **Don't percent-encode URLs manually.** Use `URL(string:)` which handles encoding. For query parameters, use `URLComponents` with `URLQueryItem`.
10. **Don't block the main actor.** Network calls and metadata lookups must run in a `Task` or detached context. Use `@MainActor` only for UI state updates.
11. **Don't use `Timer` for playback progress.** Use `AVPlayer.addPeriodicTimeObserver(forInterval:queue:using:)` instead — it's synchronized with the audio clock.
12. **Don't forget to handle Spotify SDK auth flow.** The iOS SDK requires handling the redirect URL in `SceneDelegate.scene(_:openURLContexts:)` or via `.onOpenURL` in SwiftUI.
