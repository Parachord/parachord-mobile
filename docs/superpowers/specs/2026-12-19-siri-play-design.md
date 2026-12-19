# Siri plays music on Parachord (#932)

Status: approved 2026-12-19.

## Why

Android Auto and Android Automotive answer "play X on Parachord". An iPhone in
CarPlay can't, and in a car voice is the safest way to ask. The same words
should play the same music on both.

## Approaches

| | Reaches | Trade-off |
|---|---|---|
| SiriKit (`INPlayMediaIntent`), the issue's plan | iOS 17+ | Apple's older route; needs the Siri capability on the App ID |
| **App Intents `.audio.playAudio` + Media Intents `AudioSearch`** (chosen) | iOS 27+ | Nothing for older iOS; the route Apple documents for Siri AI |
| Both | iOS 17+ | Twice the Siri code and testing |

Chosen by J: there are few iOS users yet, and most will be on the latest iOS by
the time there are many.

## Goals

- "Play X on Parachord": an artist's top songs, an album, a song, or one of the
  user's playlists by name.
- "Play Parachord": carries on with what's queued, else Collection Radio.
- Works wherever Siri does: CarPlay, a locked phone, AirPods.
- A miss says so. It never plays something unrelated.
- Android's voice play gains the same playlist lookup.

## Not included

- iOS 26 and earlier. The app still runs on iOS 17; the Siri code is
  `@available(iOS 27.0, *)`.
- Adding to the library, liking a song, stations, Siri's on-screen context,
  Spotlight indexing, and links ("play that playlist Glow sent me").
- Custom Siri actions and skills. Apple's Siri AI Developer Preview limits those
  to development builds and internal testers; built-in schemas such as
  `playAudio` are not limited.
- Asking Shuffleupagus by voice (#996).

## How it works

1. Siri calls our `IntentValueQuery` with an `AudioSearch`: the words, or
   `.unspecified` for "play Parachord".
2. The query awaits `AppBootstrap.start()`, asks the shared rules what the words
   mean, and returns **one** item: artist, album, song, playlist or station. One,
   so Siri doesn't stop to ask which.
3. Siri calls our play intent with that item. It builds the queue and hands it to
   `AppPlayback.shared.coordinator.setQueue`, the path a CarPlay tap uses.
   Sources are picked by the user's own order, as everywhere.

### Shared (`shared/.../car/CarVoice.kt`)

- Finding and playing are one step today. Split them: `match(request)` returns
  what the words mean (kind, names, playlist id); `play(match)` returns the
  `CarPlayRequest`. `answer` becomes the two together, so Android behaves as now.
- A match turns into a stable string id and back, because Siri hands back only
  the item's id. A song's id holds its title and artist, so playing it needs no
  second search.
- If a matched artist or album has nothing to play, it falls back to the song, as
  Android does now.
- **Playlists.** If the words end in "playlist", strip that and a leading "my" or
  "the", and look for a playlist with that exact normalized name first. Without
  the word "playlist", a playlist is used only when no artist, album or song
  matches the words exactly, so "play 1989" is still the album.

### iOS (`iosApp/Parachord/Siri/`)

- Entities for the five kinds, the query, and the play intent
  (`AudioPlaybackIntent`, assistant-only so Shortcuts doesn't list a duplicate).
  They only translate between Apple's types and the shared match.
- "Shuffle" sets the queue's shuffle. "Play next" and "play last" add to the
  queue, as the track menu does. Repeat uses the app's repeat mode.
- `IosContainer` exposes the match and the play, marked `@Throws`.
- The messages are the shared `CarMessages.NOTHING_FOUND_FOR_VOICE` and
  `VOICE_NOT_READY`.

## Limits and risks

- **Proof first.** The first task is a minimal version on the M2 iPad Air: one
  spoken request that plays one fixed artist. If Siri doesn't reach it, stop and
  come back with the findings. What's known so far: the code compiles against
  our iOS 17 minimum, and another music app reports this route working on an
  iPhone 17 Pro with iOS 27.0.1 (WXYC/wxyc-ios-64#1159).
- **Permissions.** Apple's pages for this route don't mention the Siri
  capability or a permission prompt. The proof confirms whether either is needed.
- **Which iPhones.** Apple ties Siri AI to devices that support Apple
  Intelligence. Whether an older iPhone on iOS 27 gets this is not known.
- **Cold start.** Siri may give up before the plug-ins finish loading. Measure it
  in the proof.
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
