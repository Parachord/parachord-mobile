# Jump back in: unfinished playlists, albums and mixes (#977)

## Intent

Home's Jump back in should offer the playlist, album or mix you started and didn't finish, and Play should pick up where you stopped. Today its tiles come only from what's new: the freshest playlist, recent loves, the album behind the latest love, and the first mix. Desktop added this in Parachord/parachord#1769 (issue #1768). Mobile follows it exactly, so that desktop and both apps choose the same tiles from the same library. If the record is synced later, entries keyed alike on every device will match.

The authority is desktop's merged code:
- `src/renderer/lib/recent-contexts.js` (the record)
- `src/renderer/lib/home-model.js` `jumpBackInTiles` (the tiles)
- `src/renderer/hooks/use-recent-contexts.js` (when the record is written)
- `tests/renderer/recent-contexts.test.js`

Issue #977 restates the rules and adds mobile's queue-entry flag. Where this document and desktop's code disagree, desktop's code wins.

## Goals

- **A shared record:** `shared/.../home/RecentContexts.kt` ports `recent-contexts.js` function for function, with desktop's test cases.
- **Fed from playback on both apps:** track starts and threshold listens update the record on Android and iOS. Scrobbling doesn't have to be on.
- **Desktop's tile rules:** Jump back in picks its playlist, album and mix tiles as desktop's `jumpBackInTiles` does. That covers the progress lines, the fallbacks, unsaved playlists and the mix rule.
- **Resume on Play:** a resumed tile plays from `resumeKey`; with shuffle on, it plays every track not yet played.
- **Shared code throughout.** Each app does only what it can't share: drawing the tile, and opening an unsaved playlist's page.

## Non-goals

- **No sync** of the record, and it isn't part of Backup & Restore (desktop keeps it on the device too).
- **No new copy, layout or icons** beyond desktop's lines: `Playlist · 12 of 40 played`, `Album · 5 of 11 played`, `Made from your listening · 3 of 25 played`.
- **No change to what Jump back in shows** when nothing is unfinished. It falls back exactly as today.

## Anti-goals

- **Never key by id where desktop keys by name, or the reverse.** Two devices would never match.
- **Never count a track the user added with Play Next or Add to Queue** as part of the playlist, album or mix.
- **Never let scrobbling's on/off switch change what's recorded,** or what's scrobbled when it is on.

## Design

### 1. The record (`shared/.../home/RecentContexts.kt`)

A pure port of `recent-contexts.js`:

```
@Serializable data class RecentContext(
    key: String, context: PlaybackContext, lastPlayedAt: Long,
    total: Int, played: List<String>, resumeKey: String?, nextKey: String?)
```

Functions, with desktop's semantics and the constants `MAX_ENTRIES = 20`, `MAX_AGE_MS = 14 days`, `FINISHED_SHARE = 0.9`:
- `contextKey(context, track?)`
- `trackKey(track)`
- `keyLink(key)`
- `noteTrackStart(list, context, track, upcoming, now)`
- `noteTrackPlayed(list, context, track, now)`
- `unfinishedContexts(list, now)`
- `findRecentContext(list, context, now)`
- `pruneRecentContexts(list, now)`
- `resumeTracks(tracks, entry, shuffle)`

`trackKey` falls back as desktop's does when the artist or title is missing: to the queue's position key (the track id, else `artist|title|album` lowercased). *(My call, from the builder check.)*

The normalizers are the shared `normalizeArtistName` and `normalizeAlbumTitle`. Check that they're the same as desktop's `album-catalog.js`, and pick between the two `normalizeAlbumTitle`s in `shared/` by that.

**Mapping mobile contexts to desktop's keys.** Mobile's `PlaybackContext` is `(type, name, id)`. It has no `playlist` reference, `url` or `artist` field; mobile keeps those values in `id`. `contextKey` reads them from there:

| Mobile context | Key |
|---|---|
| `playlist`, with an id | `playlist:<id>` |
| `playlist`, with no id | `playlist-name:<clean(name)>` |
| `weekly-jam` / `weekly-exploration`, id = ListenBrainz playlist id | `playlist-lb:<id>`. With no id: none, as on desktop, where a weekly context without a reference isn't kept. |
| `service-playlist` (mobile only; id = the playlist's link) | `playlist-url:<id>`. This is desktop's playlist context with a `sourceUrl` reference. |
| `mix`, id = link | `playlist-url:<id>` |
| `mix`, id not a link | `mix:<id>` |
| `album` (`CatalogQueues.albumContext`: name = title, id = artist) | `album:<normalizeArtistName(id ?: track.artist)>\|<normalizeAlbumTitle(name)>` |
| anything else | none |

`noteTrackStart` fills in an album context's missing artist the mobile way: it stores `id = track.artist` when `id` is null. The mapping table goes into the KDoc and into tests.

**Storage.** A small shared store (`RecentContextsStore`) keeps the list as JSON in `KvStore` under `recent_play_contexts`, behind a Mutex, and exposes it as a `StateFlow<List<RecentContext>>` for Home. A list that won't parse reads as empty.

### 2. Which queued tracks belong to the play (`QueueManager`)

`QueueManager.Entry` gains `fromContext: Boolean`, alongside `inLap`:
- `setQueue` (and the restore path) mark their tracks true.
- `addToQueue` and `insertNext` mark theirs false.
- Moving and removing entries keep the flag.
- The outgoing track that `setQueue` pushes into history is marked false. It belongs to the old queue's context, so Previous must not record it under the new one. *(My call, from the builder check.)*

`QueuePersistence` saves and restores it the way it does `inLap`. A saved queue from before this change restores with every entry true. That's what the queue was before anyone could tell.

QueueManager exposes what the tracker needs:
- whether the current track is from the context;
- the up-next tracks with `fromContext` true, in order.

### 3. "Listened" whether or not scrobbling is on (`ScrobbleManager`)

The manager always follows playback state and computes the threshold. The scrobbling switch then decides only whether Now Playing and scrobbles go out. When the threshold passes, the manager emits the track on a new `listened: SharedFlow<Track>`, whatever the switch says. This is desktop's `addListenedListener`.

A listen restored through `continueScrobbledListen` doesn't emit again. A track whose threshold passes while scrobbling is off isn't scrobbled if scrobbling is turned on later in the same play.

### 4. The tracker (`shared/.../home/RecentContextsTracker.kt`)

One per app. It's built in Koin on Android and in `IosContainer` on iOS. It takes:
- the same playback-state flow the scrobble manager gets (`ScrobbleState`);
- the `QueueManager`;
- `ScrobbleManager.listened`;
- the store.

**Start.** When the playing track changes and `isPlaying` is true, the current entry must be `fromContext` and the queue's context must have a key. If so, call `noteTrackStart(context, track, upcoming = up-next fromContext tracks)`. That happens once per track. A restored queue that is only shown isn't a start: it isn't playing.

**Listened.** For each `listened` track that is still current and `fromContext`, call `noteTrackPlayed(context, track)`.

The context is read from `QueueManager` at that moment.

### 5. The tiles (`HomeModel.jumpBackInTiles`)

`jumpBackInTiles` gains `recent: List<RecentContext>` and follows desktop's function:
- **Order:** playlist, loves, album, mix, at most four.
- **Unfinished first:** the newest unfinished entry of each kind that isn't playing or queued, checked by key and by `isActiveContext`. Otherwise the existing fallback.
- **Mixes:** an entry whose link is one of Home's mixes belongs to the mix tile, and is offered only while that mix is still on Home.
- **Playlist tile:** it finds its playlist as desktop's `playlistForEntry` does:
  - a saved playlist by id;
  - else an unsaved one by its reference, when it can load again: a weekly playlist by ListenBrainz id, a service playlist by link;
  - else, for a `playlist-name:` key, the saved playlist with that title.

  A `playlist` context with a link but no id and no reference (an extension-scraped playlist) is recorded but never offered.

`JumpTile.Playlist`, `JumpTile.Album` and `JumpTile.Mix` gain `resume: RecentContext?`. A new `JumpTile.UnsavedPlaylist(context, name, resume)` stands for an unsaved weekly or service playlist. It has no context menu, and opening it goes to the weekly playlist page or the service playlist page that "Playing from" already opens.

`HomeSession` (and `CarHome`, which calls the same function) passes the store's list.

### 6. Play resumes (`HomeQueues`)

- **Resume:** `HomeQueues.tile` applies `resumeTracks(tracks, tile.resume, shuffle)` before it returns `HomeQueue.Play`. `shuffle` is the current shuffle setting, from a new `shuffleOn: () -> Boolean` the platforms already have. This one path serves the phone's Home on both apps and the car.
- **Unsaved playlists:** `HomeQueues` learns to play `UnsavedPlaylist`. A weekly playlist loads by ListenBrainz id (`WeeklyPlaylistsRepository`). A service playlist loads by link through the same registry lookup a mix uses (`mixTracks(url)`). It plays under its own context (`weeklyContext` / `service-playlist`).

### 7. Fixes the port needs

- **Android's weekly playlist screen** (`WeeklyPlaylistViewModel.playAll`) starts its queue with no id. It should pass the playlist's id, as the shared `weeklyContext` does. Without the id the record can't key it.
- **Every play site that builds a weekly or service-playlist context** passes the reference in `id`. Check the iOS weekly page and the Android and iOS Recommendations cards.

## Approaches considered

1. **Chosen:** reuse the scrobble manager's threshold, add a queue-entry flag, and put everything in shared code with a small tracker. This matches desktop's hook, and both apps get it from one place.
2. **A separate watcher with its own threshold.** This avoids touching `ScrobbleManager`, but it duplicates the threshold and the "already counted" rule. The two would drift.
3. **Work from the context's track list rather than the live queue.** Proposed on #1769, and declined there: it breaks shuffle and removed tracks, and makes the record larger. See the PR discussion.

## Constraints

- Everything in `shared/commonMain` follows the KMP rules in CLAUDE.md: no JVM-isms, no commas in backtick test names in `commonTest`, and run `:shared:iosSimulatorArm64Test`.
- **Docs in the same change:** `docs/agents/library-home-and-discover.md` (Home Shared Model / Jump back in), `iosApp/AGENTS.md` where it describes Jump back in, and the KDoc next to the changed code.
- **No credentials in the record.** Keys hold playlist links and ListenBrainz ids, never auth query strings. A service playlist link carries none today; keep it that way.

## Left to the builder

- **Names and file layout** beyond the ones fixed above.
- **How the tracker is started and stopped** on each platform. Follow how `ScrobbleManager.startObserving` is wired.
- **The Android and iOS drawing of `UnsavedPlaylist`** (art, tap target), using the existing tile component.

## What a builder should check

- **The tests:** desktop's `recent-contexts.test.js` cases, ported. The key mapping table above. Tiles for every fallback, mix and unsaved case in desktop's `home-model.test.js` Jump back in section.
- **On both apps:**
  - Play part of a playlist and stop. Home shows `Playlist · n of m played`, and Play resumes on the next track.
  - With shuffle on, Play plays only the unplayed tracks.
  - A track added with Play Next doesn't change the count.
  - Finishing the playlist removes the tile.
