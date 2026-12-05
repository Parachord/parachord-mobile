# iOS Tech Stack & Port Reference

> Part of the Parachord Mobile development guide. See [CLAUDE.md](../../CLAUDE.md) for core principles, build/worktree rules, KMP rules, common mistakes, and the full domain index.
>
> **Covers:** Android-to-iOS equivalent tech stack table, iOS playback routing summary, theming notes, and architecture notes. For the full live iOS development guide, read [iosApp/AGENTS.md](../../iosApp/AGENTS.md).

## Tech Stack (iOS) — Port Reference

| Android | iOS Equivalent | Notes |
|---------|---------------|-------|
| Kotlin | Swift | Use Swift concurrency (async/await, actors) instead of coroutines |
| Jetpack Compose | SwiftUI | Declarative UI; use `@Observable` (iOS 17+) or `ObservableObject` |
| Material 3 | Custom design system | No Material 3 on iOS — build custom components matching the desktop palette |
| ExoPlayer (Media3) | AVFoundation (AVPlayer) | AVPlayer handles both local files and HTTP streams |
| Spotify App Remote SDK | Spotify iOS SDK (SpotifyiOS) | Same concept — controls Spotify app externally. Uses `SPTAppRemote` |
| Room | SwiftData (iOS 17+) or Core Data | SwiftData is simpler; Core Data if supporting iOS 16 |
| Jetpack DataStore | UserDefaults / `@AppStorage` | For simple prefs use `@AppStorage`; for complex data use a JSON file in App Support |
| Hilt (DI) | Swift `Environment` / manual DI | SwiftUI `@Environment` for view-layer DI; protocol-based DI for services |
| OkHttp + Retrofit | URLSession + async/await | Use `URLSession.shared.data(from:)` with Swift concurrency. Consider Alamofire only if needed |
| Coil | AsyncImage (SwiftUI) / Kingfisher | SwiftUI has built-in `AsyncImage`; use Kingfisher or SDWebImage for caching/placeholders |
| Navigation Compose | NavigationStack (iOS 16+) | Type-safe navigation with `NavigationPath` |
| ViewModel | `@Observable` class | In SwiftUI, observable classes replace ViewModels. No `viewModelScope` — use Swift `Task` |

### iOS Playback Routing

- **Spotify** → Spotify iOS SDK (`SPTAppRemote`). Requires Spotify app installed. Auth via `SPTConfiguration` with redirect URI.
- **SoundCloud** → SoundCloud's widget in a hidden `WKWebView` (`IosSoundCloudWidget`, #495); the API no longer gives full tracks
- **Local files** → `AVPlayer` with local file URL from Files app or imported media
- **Direct streams** → `AVPlayer` with HTTP(S) URL
- **A plugin's `getStreamUrl` stream** (Subsonic's `html5Stream`; Amazon Music's purchases) → `AVPlayer` with the URL the plugin builds at play time (#670)
- **Apple Music** → Use MusicKit framework (`ApplicationMusicPlayer.shared`). Requires MusicKit entitlement + user authorization.

**Key AVPlayer considerations:**
- Use `AVAudioSession.sharedInstance()` — configure category `.playback` for background audio
- Register for `AVPlayerItem.Status` observation via Combine or KVO to detect playback readiness
- Handle interruptions (phone calls) via `AVAudioSession.interruptionNotification`
- For gapless playback, use `AVQueuePlayer` with preloaded `AVPlayerItem` instances
- Set `nowPlayingInfo` on `MPNowPlayingInfoCenter.default()` for lock screen controls
- Register `MPRemoteCommandCenter` handlers for play/pause/next/previous

### iOS Design & Theming Notes

SwiftUI color definitions to match the desktop palette:

```swift
// Light theme
static let backgroundPrimary = Color(hex: "#ffffff")
static let backgroundSecondary = Color(hex: "#f9fafb")
static let backgroundInset = Color(hex: "#f3f4f6")
static let textPrimary = Color(hex: "#111827")
static let textSecondary = Color(hex: "#6b7280")
static let accentPurple = Color(hex: "#7c3aed")

// Dark theme
static let darkBackgroundPrimary = Color(hex: "#161616")
static let darkBackgroundSecondary = Color(hex: "#1e1e1e")
static let darkBackgroundElevated = Color(hex: "#252525")
static let darkTextPrimary = Color(hex: "#f3f4f6")
static let darkAccentPurple = Color(hex: "#a78bfa")
```

- Use `@Environment(\.colorScheme)` to switch between light/dark palettes
- **Do NOT use system accent color or tintColor.** Always use the explicit purple values above.
- Corner radius: 8pt for cards (same as Android 8dp), `clipShape(Circle())` for circular elements
- iOS has no `dp` — use `pt` which is equivalent (1dp ≈ 1pt on standard screens)
- For a standalone play button, use `.clipShape(Circle())` with purple background + white SF Symbol `play.fill`; over art, `PCArtPlayButton`

### iOS-Specific Architecture Notes

- **Concurrency:** Replace Kotlin coroutines with Swift `async/await` and `Task`. Use `@MainActor` for UI updates. Use `AsyncStream` for reactive data flows (replaces Kotlin `Flow`).
- **Metadata providers:** Same cascading pattern. Each provider is a Swift protocol conformance. Use `TaskGroup` for parallel provider lookups, then merge results.
- **Resolver scoring:** Port `ResolverScoring` logic directly — it's pure math, straightforward to translate.
- **.axe resolvers:** Use `JavaScriptCore` (JSC) framework for running embedded JS. JSC is built into iOS — no WebView needed. Alternatively, port resolvers to native Swift.
- **Error handling:** Use Swift `Result` type or throwing functions. Map to domain-specific error enums.
- **Networking:** URLSession natively supports `async/await` in Swift. No need for a wrapper library in most cases.
- **Background audio:** Add `UIBackgroundModes: audio` to Info.plist. Configure `AVAudioSession` before playback begins.
