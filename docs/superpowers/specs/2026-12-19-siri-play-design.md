# Siri plays music on Parachord (#932)

Status: approved 2026-12-19, with the route changed to SiriKit the same day after the
proof on an iPad.

## Why

Android Auto and Android Automotive answer "play X on Parachord". An iPhone in
CarPlay can't, and in a car voice is the safest way to ask. The same words
should play the same music on both.

## Approaches

| | Reaches | Trade-off |
|---|---|---|
| **SiriKit (`INPlayMediaIntent`), the issue's plan** (chosen) | iOS 17+ | Apple's older route; needs the Siri capability on the App ID |
| App Intents `.audio.playAudio` + Media Intents `AudioSearch` (first choice) | iOS 27+, and probably only with Siri AI | Apple's newer route; couldn't be tested |
| Both | Everyone above | Twice the Siri code and testing |

**Now chosen: SiriKit.** J first picked App Intents, expecting most people to be on
the latest iOS soon. On the test iPad (iPadOS 27.2.1) the older Siri never called
it, and Siri AI is a separate beta behind a waitlist. SiriKit worked there the same
day. The App Intents proof is kept on the local branch `wip/siri-app-intents`.

## Goals

- "Play X on Parachord": an artist's top songs, an album, a song, or one of the
  user's playlists by name.
- "Play Parachord": carries on with what's queued, else Collection Radio.
- Works wherever Siri does: CarPlay, a locked phone, AirPods.
- A miss says so. It never plays something unrelated.
- Android's voice play gains the same playlist lookup.

## Not included

- The App Intents route. Look at it again once Siri AI can be tested.
- Adding to the library, liking a song, stations, Siri's on-screen context,
  Spotlight indexing, and links ("play that playlist Glow sent me").
- Asking Shuffleupagus by voice (#996).

## How it works

1. Siri launches the app in the background if needed and gives its app delegate an
   `INPlayMediaIntent`: a name, sometimes an artist, album and kind, and whether it's
   "my" music. The app handles it itself; there's no extension.
2. **Resolve.** Wait for `AppBootstrap.start()`, ask the shared rules what the request
   means, and return **one** `INMediaItem`. One, so Siri doesn't stop to ask which.
3. **Handle.** Siri gives that item back. Build the queue and hand it to
   `AppPlayback.shared.coordinator.setQueue`, the path a CarPlay tap uses. Sources
   are picked by the user's own order, as everywhere.
4. **Answer once there's sound**, or after 6 seconds, holding a background task until
   the music starts. Without that, iOS suspends an app Siri just launched, and nothing
   plays.

What Siri sends (seen on the iPad):

| Said | Name | Artist | Kind |
|---|---|---|---|
| "play Radiohead" | Radiohead | | unknown |
| "play Karma Police by Radiohead" | Karma police | Radiohead | unknown |
| "play my Daily Brew playlist" | daily brew | | playlist, "my" |
| "play Parachord" | **Parachord** | | unknown |

### Shared (`shared/.../car/CarVoice.kt`)

- Finding and playing are one step today. Split them: `match(request)` returns
  what the words mean (kind, names, playlist id); `play(match)` returns the
  `CarPlayRequest`. `answer` becomes the two together, so Android behaves as now.
- A match turns into a stable string id and back, because Siri hands back only
  the item's id. A song's id holds its title and artist, so playing it needs no
  second search.
- If a matched artist or album has nothing to play, it falls back to the song, as
  Android does now.
- **Siri's fields.** A shared function turns them into the request `CarVoice` already
  takes: a name with an artist is that song, or that album when the kind says so; the
  app's own name, or nothing, means "just play".
- **Playlists.** When Siri says it's a playlist, or the words end in "playlist" (strip
  that and a leading "my" or "the"), look for a playlist with that exact normalized
  name first. Otherwise a playlist is used only when no artist, album or song matches
  the words exactly, so "play 1989" is still the album.

### iOS (`iosApp/Parachord/Siri/`)

- An app delegate that hands `INPlayMediaIntent` to one handler. The handler only
  translates between Apple's types and the shared match.
- `INIntentsSupported`, `INSupportedMediaCategories` (music), `NSSiriUsageDescription`
  and the `com.apple.developer.siri` entitlement.
- The app doesn't ask for Siri permission at launch; Siri asks the first time it's
  needed. If testing shows it doesn't, ask from Settings instead.
- "Shuffle" sets the queue's shuffle. "Play next" and "play last" add to the
  queue, as the track menu does. Repeat uses the app's repeat mode.
- `IosContainer` exposes the match and the play, marked `@Throws`.
- A miss tells Siri the item isn't available, and Siri says so in its own words: this
  route doesn't let the app choose them. Not ready yet is "service unavailable".

## Limits and risks

- **Proof: passed** on the M2 iPad Air, iPadOS 27.2.1, 2026-12-19.
  - App open or in the background: music within about 3 seconds.
  - App fully closed: 3.6 seconds to load the plug-ins, music 10 to 12 seconds after
    Siri launched it. The answer took 8.4 seconds. Siri is said to give up at about
    10, so there isn't much to spare.
  - Not yet tried: a locked iPad, as far as we know.
- **Permission.** The entitlement was in the build, and Siri access was already
  allowed on the test iPad, so the first-time prompt hasn't been seen.
- **Siri picks another app.** One request that may not have included "on Parachord"
  got a Spotify permission prompt and never reached us. Siri chooses the app.
- **Voice test of the finished build, 2026-12-19 (iPad, iPadOS 27.2.1).** All worked: an
  artist, "X by Y", an album, "my X playlist", "play Parachord" while playing and while
  paused, "shuffle X", "play X next", a made-up name (a miss), with the iPad locked, and
  with the app closed. Siri's own player shows the title and cover but no artist.
  Sending the track with the answer, and sending it before the answer, changed nothing.
  Spotify's plays show none either, so it's Siri's player, not ours.
- **Siri AI.** Whether it still uses this route isn't known. Try it when J is off the
  waitlist.
- **Locked phone.** SoundCloud and Bandcamp need a phone window. With none, the
  existing CarPlay rule moves on to another source.
- **CarPlay itself** needs a physical iPhone: the other app found the simulator
  can't test Siri. The iPad covers everything but the car.

## Tests

- Shared: each kind of match, each id there and back, the playlist rules
  (including "1989"), the artist-with-nothing fallback, and Android's existing
  voice tests unchanged. Run on the JVM and iOS.
- By voice on the iPad: an artist, an album, a song "by" someone, a playlist,
  "play Parachord" with and without a queue, a miss, shuffle, locked, and with
  the app closed.

## Docs to update

`docs/agents/car-auto-carplay.md`, `iosApp/AGENTS.md`, `README.md`.

## Desktop

Desktop has no voice play, so there's no parity ticket.
