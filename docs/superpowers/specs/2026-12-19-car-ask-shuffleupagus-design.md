# Ask Shuffleupagus from the car's search (#996)

Status: waiting for approval.

## Why

In a car you often want a mood, not a song: "something mellow for a rainy drive". Shuffleupagus can do that on the phone, but the car has no chat, and a car app can't add one. The car's own search box is the one place a driver can already give us words.

## What the driver sees

Searching "something mellow for a rainy drive":

```
Ask Shuffleupagus: “something mellow for a rainy drive”      <- tap: builds and plays a mix
Rainy Days            (artist)
Rainy Drive           (song)
...
```

Searching "radiohead": today's results, with the Ask row last.

- The row shows only when an AI provider is set up.
- Only a tap starts a mix. Voice requests ("play X on Parachord") stay exactly as they are.
- What's playing carries on while the mix is built. The mix then replaces the queue.

## Goals

1. One tap from a car search to a 10-track mix, on Android Auto and Android Automotive.
2. A tap always answers: a mix, or a message saying why not.
3. The rules are shared code, so CarPlay can use them later through Siri (#932).

## Non-goals

- Voice starting a mix.
- CarPlay: it has no search box for audio apps, so nothing changes there now.
- A conversation in the car, or the request showing up in the phone's chat.
- Streaming or partial mixes (play the first track while the rest are found). Worth doing later if the wait proves too long.

## Anti-goals

- Cutting off the music for a mix that then fails.
- A late mix replacing something the driver picked in the meantime.
- The AI doing anything but naming tracks.
- A second copy of the AI provider, prompt or track-matching code.

## Approaches considered

1. **A one-off request that returns a list of tracks (chosen).** Nothing is saved to the chat, the AI can't act, and the app decides when to play. Costs a small new shared class.
2. **Send it through the phone's chat.** Less new code, but old conversations would affect the mix, the AI could create playlists or block artists, and `queue_add` clears the queue and plays by itself, so a late mix couldn't be dropped.

## Design

### The row (`shared/.../car/`)

- `CarIds.ask(query)` carries the words in the id, so a tap works even after another search or a restart. `CarBrowse.isBrowseTreeId` accepts it.
- Title: `Ask Shuffleupagus: “<query>”`. Its own section, "Shuffleupagus". Playable, not browsable. Icon: the one the app uses for Shuffleupagus.
- **Position:** last when some result covers the words, otherwise first. A result covers them when every word searched for is in its title, artist or album (accents, case and punctuation ignored; the last word may be unfinished, since some cars search while typing). So "radiohead" and "mazzy star among my swan" are covered, but "something like radiohead" isn't, although it names an artist.
- A misspelled name can put the row first, above the right results. Accepted: the results are still there.
- A blank search gets no row. A search that fails or finds nothing still gets one.

### Building the mix (`shared/.../ai/`)

A new `MixRequest` class: words in; tracks, or a reason for failure, out.

- **Provider:** the one picked in the chat, else the first one set up, including `.axe` AI plug-ins. Its model is the chosen one, else the plug-in's default. This choice is written once in shared code. Moving the two chat screens onto it is not part of this change.
- **Prompt:** the chat's HOW MANY TRACKS and MUSIC LIKE X lines, moved to constants both prompts read, so they stay word for word the same as desktop's. Plus what's playing (for "something like this"), the blocked recommendations, and the listening history only if the person shares it with AI.
- **Tool:** the existing `queue_add` definition is the only one offered. We read its track list and never run it. A reply without a tool call counts as a failure.
- **Finding the tracks:** the chat's own matching (`findRequestedTrack`), three at a time, kept in the AI's order. Tracks that aren't found are left out, as are repeats.
- **Time limit:** 45 seconds in all. If it runs out while tracks are being looked up, the ones already found are played.

The result plays through `playCarRequest` like any other car queue, so each track's source follows the person's own source order.

### After the tap (Android, `PlaybackService`)

- **Music keeps playing.** An ordinary tap loads a silent track at once, and Media3 then presses play. For this row both are ignored, using what a voice miss already does (`VoiceEchoArming`). Paused music stays paused.
- **Dropping a late mix.** A newer tap, voice request, play, pause, skip or queue change by the driver drops it. The song simply ending doesn't. A second tap on the same row while it's building is ignored; a tap on an Ask row with other words replaces the first.
- **Messages** (shared `CarMessages`), shown the way car messages are today: a toast, plus the car's own error text if nothing is playing.

| When | Message |
|---|---|
| Tap | Building your mix… |
| No tracks, a failed request or out of time | Couldn’t build a mix. Try again. |
| No provider by the time of the tap | Set up an AI provider in Parachord on your phone |

- The provider's own error text is never shown in the car. It's logged without credentials, as the chat does.

## Privacy

A tap sends the words to the AI provider the person set up, with the same extra context the chat sends. Searching alone sends nothing to it.

## To check while building

1. **"Building your mix…" with nothing playing.** The car's message channel is an error state, which may look wrong for progress. Check on an Android Auto and an Automotive emulator. If it does, use the toast alone.
2. **Starting playback after the wait.** With nothing playing, Android may refuse to start playback up to 45 seconds after the tap. If so, hold the foreground from the tap, as a play start does.
3. **How long it really takes**, on Gemini at least. If it's often near 45 seconds, revisit the limit.

Not something we can check here: whether Play's car reviewers object to an AI-backed search result. Read their current policy before the next car release.

## Tests

- Shared: row shown or hidden, its position (the examples above), the id round trip, provider choice, only `queue_add` offered and never run, order kept, missing and repeated tracks dropped, time limit with and without tracks found, history left out unless shared. Run on the JVM and the iOS simulator.
- Android: music isn't cut off, a late mix is dropped for each driver action and kept when a song ends, each message.
- By hand: one real search and mix on each car emulator.

## Docs

`docs/agents/car-auto-carplay.md` and `docs/agents/ai-and-dj-chat.md`. No desktop ticket: desktop has no car search, and the prompt wording doesn't change.
