# Ask Shuffleupagus from the car's search (#996)

Status: approved, then revised on 2026-12-31 to build on #1054.

## Why

In a car you often want a mood, not a song: "something mellow for a rainy drive". Since #1054, voice can ask Shuffleupagus for that ("play something mellow on Parachord"). Typing in the car's search box still can't: search only lists artists, albums and songs. The search box is the one place besides voice where a driver gives us words, and some drivers type rather than talk (or the car's voice assistant mishears them).

## What the driver sees

Searching "something mellow for a rainy drive":

```
Ask Shuffleupagus: “something mellow for a rainy drive”      <- tap: Shuffleupagus answers and it plays
Rainy Days            (artist)
Rainy Drive           (song)
...
```

Searching "radiohead": the Ask row, then today's results.

- The row shows only when an AI provider is set up.
- What's playing carries on while Shuffleupagus answers. Its answer then replaces the queue.
- The answer is whatever #1054's request returns: usually a list of tracks (a mix), sometimes an album, an artist, a song or one of the driver's playlists.

## Goals

1. One tap from a car search to Shuffleupagus's answer playing, on Android Auto and Android Automotive.
2. A tap always answers: music, or a message saying why not.
3. The tap and voice share one AI request, one prompt, one pause after quota errors and one track check (#1054's).

## Non-goals

- CarPlay: it has no search box for audio apps. Siri already reaches the same request through #1054.
- A conversation in the car, or the request showing up in the phone's chat.
- Streaming or partial mixes (play the first track while the rest are found). Worth doing later if the wait proves too long.

## Anti-goals

- Cutting off the music for an answer that then fails.
- A late answer replacing something the driver picked in the meantime.
- The AI doing anything but naming music.
- A second AI request, prompt, provider choice or track-matching path for the car.

## Approaches considered

1. **#1054's voice request, with longer limits for a tap (chosen).** The tap sends the words through `CarVoiceIntentInterpreter` and `CarVoice`'s answer path. Voice and the tap can't drift apart, and the tap inherits the 30-minute pause, the AI-unavailable message and `findRequestedTrack` checking. The answer may be an album or artist rather than a mix, which suits a tap. Cost: the request sends less context than the original #996 design planned (no blocked recommendations, no listening history); adding those for voice and the tap is #1056.
2. **A separate mix request offering the chat's `queue_add` tool** (the original #996 design). Always a 10-track mix, but a second AI request and prompt in the car that can drift from voice's.
3. **Send it through the phone's chat.** Old conversations would affect the answer, the AI could create playlists or block artists, and `queue_add` plays by itself, so a late answer couldn't be dropped.

## Design

### The row (`shared/.../car/`)

- `CarIds.ask(query)` carries the words in the id, so a tap works even after another search or a restart. `CarBrowse.isBrowseTreeId` accepts it.
- Title: `Ask Shuffleupagus: “<query>”`. Its own section, "Shuffleupagus". Playable, not browsable. Icon: the one the app uses for Shuffleupagus.
- **Position:** always first, so the driver finds it in the same place on every search. A rule that moved it below results that already match the words was considered and dropped: nothing on screen would explain why it moved (theli's review on #1057). The cost is one row above the results for a plain name like "radiohead".
- **One row**, answered by the provider the chat uses (`ActiveAiProvider`), as Shuffleupagus is everywhere else in the app. A row per configured provider was considered and dropped: it doesn't match how the app picks a provider, and on a car screen each extra row pushes results out of sight.
- A blank search gets no row. A search that fails or finds nothing still gets one.
- **Shown when** `ActiveAiProvider.hasConfiguredProvider()` is true. The "Use Shuffleupagus for voice requests" setting doesn't hide it: that setting is about voice, and tapping the row is an explicit ask. (My call.)

### Asking (`shared/.../car/`, building on #1054)

- **Search while typing:** some cars send a new search on every keystroke. A newer search cancels the one before it, so a slow search for "ra" can't leave the row asking about "ra" after "radiohead".
- **Entry point:** a new `CarVoice.ask(words, currentTrack)` builds a `CarVoiceRequest.Words` from the words, always asks the AI (no `shouldAskUpFront` check, no deterministic search first), and returns the same `CarVoiceAnswer` that `answer` does. If the AI names nothing that's found, it's a miss: no fallback to ordinary search, and a match's `fallback` is removed before it's played, since the driver can already tap those results.
- **Provider and pause:** `ActiveAiProvider` and the interpreter's 30-minute pause after quota, billing, key or missing-model errors, unchanged. A tap during the pause answers at once with the AI-unavailable message.
- **The voice setting:** `interpret` gains a way to skip its `isEnabled` check, used only by the tap.
- **Limits:** a tap gets 30 s for the AI's reply (`CAR_ASK_AI_WAIT_MS`) and 45 s in all (`CAR_ASK_WAIT_MS`), against voice's 8 s and 23 s (`CAR_VOICE_ANSWER_WAIT_MS`). The interpreter takes an optional limit per call: the tap passes its own, and voice passes none, so each platform keeps its constructor limit (Android 8 s, Siri 2.5 s to fit Siri's 5 s window). Voice and the tap share one interpreter and one pause. Track seeds are checked as #1054 does (`resolveTrackSeeds`, four at a time).
- **Prompt context:** #1054's, unchanged: the words, voice hints (empty for a tap), playlist names and what's playing. Blocked recommendations and listening history are a follow-up for voice and the tap together (#1056). The prompt's rules (`AiPromptRules`) don't change.

The answer plays through `playCarRequest` like any other car queue, so each track's source follows the person's own source order. The queue keeps #1054's playback context (type `voice`, named for the answer). The type isn't shown anywhere: the car and phone show "Playing from: <answer's name>", and the context isn't a page to open.

### After the tap (Android, `PlaybackService`)

- **Music keeps playing,** local or streamed. An ordinary tap loads a silent track at once, and Media3 then presses play. For this row both are ignored, using what a voice miss already does (`VoiceEchoArming`). Paused music stays paused.
- **Dropping a late answer.** A newer tap, voice request, play, pause, skip or queue change by the driver drops it. The song simply ending doesn't, and neither does Listen Along moving to the friend's next track. A second tap on the same row while it's working is ignored; a tap on an Ask row with other words replaces the first.
- **Messages** (shared `CarMessages`), shown the way car messages are today: a toast, plus the car's own error text if nothing is playing.

| When | Message |
|---|---|
| Tap | Asking Shuffleupagus… |
| Shuffleupagus answered but nothing it named was found, or the 45 s ran out | Shuffleupagus couldn’t find that. Try again. |
| The AI failed or is paused (`AiUnavailable`) | #1054's `VOICE_AI_UNAVAILABLE`: Shuffleupagus couldn’t answer. Check your AI settings. |
| No provider by the time of the tap | Set up an AI provider in Parachord on your phone |

- A new message replaces the one before it at once, so "Asking Shuffleupagus…" never lingers in front of an answer or error that follows it.
- The provider's own error text is never shown in the car. It's logged without credentials, as #1054 does.

## Privacy

A tap sends the words to the AI provider the person set up, with what's playing and their playlist names: the same as a voice request. Searching alone sends nothing to the AI.

## To check while building

1. **"Asking Shuffleupagus…" with nothing playing.** The car's message channel is an error state, which may look wrong for progress. Check on an Android Auto and an Automotive emulator. If it does, use the toast alone.
2. **Starting playback after the wait.** With nothing playing, Android may refuse to start playback up to 45 seconds after the tap. If so, hold the foreground from the tap, as a play start does.
3. **How long it really takes**, on Gemini at least. If it's often near the limits, revisit them.

Not something we can check here: whether Play's car reviewers object to an AI-backed search result. Read their current policy before the next car release.

## Tests

- Shared: row shown or hidden, the id round trip; `ask` always asks the AI, ignores the voice setting, uses the tap limits, returns a miss without searching when the AI names nothing found, and answers at once during the pause; voice still uses its own limits and setting. Run on the JVM and the iOS simulator.
- Android: music isn't cut off, a late answer is dropped for each driver action and kept when a song ends or Listen Along moves on, a newer search replaces an older one, each message.
- By hand: one real search and answer on each car emulator.

## Docs

`docs/agents/car-auto-carplay.md` and `docs/agents/ai-and-dj-chat.md` (the tap and its longer limits). No desktop ticket: desktop has no car search, and the prompt rules don't change.
