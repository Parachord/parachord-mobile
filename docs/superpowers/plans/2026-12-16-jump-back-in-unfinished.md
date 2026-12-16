# Jump back in: unfinished contexts Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Home's Jump back in offers the playlist, album or mix you started and didn't finish, on Android, iOS and the car, and Play resumes it. This is a port of desktop's Parachord/parachord#1769.

**Architecture:**
- A pure shared record, `RecentContexts`, ports desktop's `recent-contexts.js`.
- A shared tracker feeds it from playback. Track starts come from the playback state; "played" comes from a new `ScrobbleManager.listened` event that fires whether or not scrobbling is on.
- Queue entries gain a `fromContext` flag, so tracks added with Play Next or Add to Queue never count toward a context.
- `jumpBackInTiles` and `HomeQueues` read the record. Each platform only draws the new unsaved-playlist tile and routes its tap.

**Tech Stack:** Kotlin Multiplatform (`shared/commonMain`), kotlinx.serialization, kotlinx.coroutines, Koin (Android), `IosContainer` (iOS), Jetpack Compose, SwiftUI.

**Spec:** `docs/superpowers/specs/2026-12-16-jump-back-in-unfinished-design.md`

**Desktop source (read-only):** `/private/tmp/claude-501/s/048695305822/scratchpad/desk`. Desktop's merged code is the authority wherever the spec defers to it:
- `src/renderer/lib/recent-contexts.js`
- `tests/renderer/recent-contexts.test.js`
- `src/renderer/lib/home-model.js` (`jumpBackInTiles` and helpers, lines 76–310)
- `tests/renderer/home-model.test.js` ("unfinished contexts")
- `src/renderer/hooks/use-recent-contexts.js`
- `src/renderer/lib/playback-helpers.js:224` (`trackPositionKey`)

## Global Constraints

- **The worktree:** every gradle command runs as `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/jump-back-in-unfinished && ./gradlew …`.
- **`commonMain` stays free of JVM APIs:**
  - no `System.currentTimeMillis` (use `com.parachord.shared.platform.currentTimeMillis()`);
  - no `Dispatchers.IO`, no `java.*`;
  - `@Volatile` needs `import kotlin.concurrent.Volatile`.
- **Backtick test names in `commonTest`** contain none of `, . ; : / < > [ ] ( ) \`. Use ` — ` instead.
- **Run `:shared:iosSimulatorArm64Test`** as well as the JVM tests for every task that touches `shared/commonMain` (string normalization is involved).
- **Background scopes** need a `SupervisorJob()` and a `CoroutineExceptionHandler`. An uncaught exception in a handler-less scope aborts the iOS process.
- **Koin:** bind any class with a defaulted or lambda constructor parameter with an explicit `single { X(get(), …) }`, never `singleOf`. `KoinModuleVerifyTest` must stay green.
- **Desktop's values, verbatim:** `MAX_ENTRIES = 20`, `MAX_AGE_MS = 14 days`, `FINISHED_SHARE = 0.9`, and the store key `recent_play_contexts`.
- **Desktop's copy, verbatim:**
  - `Playlist · 12 of 40 played`
  - `Album · 5 of 11 played`
  - `Made from your listening · 4 of 50 played`

  The separator is ` · ` (U+00B7 with a space on each side).
- **Not synced and not backed up:** the record is never part of sync or Backup & Restore.
- **No credentials anywhere in the record.** It holds playlist links, ListenBrainz ids and track names only.
- **American English** in code, comments, docs and commits.
- **Never commit** `local.properties`, `iosApp/Parachord/Secrets.xcconfig` or `.superpowers/`.

## Review Focus

1. **A queue from before this change is restored at launch.** Every entry counts as from its context; nothing crashes and nothing is lost. *Pinned in Task 2.*
2. **Shuffle is on when a resumed tile plays.** It plays only the unplayed tracks, or all of them if none are left. *Pinned in Task 1 (`resumeTracks`) and Task 6.*
3. **Repeat all wraps the queue, or Previous returns to an earlier track.** A track keeps whether it came from the context. Play Next tracks still never count. *Pinned in Task 2.*
4. **A saved record is corrupt or from a future version.** It reads as empty and Home still renders. *Pinned in Task 4.*
5. **Scrobbling is switched off mid-track.** Listens still count, and nothing is scrobbled while it's off. *Pinned in Task 3.*

---

### Task 1: The shared record (`RecentContexts`)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/home/RecentContexts.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/RecentContextsTest.kt`

**Interfaces:**
- Consumes: `PlaybackContext(type, name, id)` and `SERVICE_PLAYLIST_CONTEXT` (`shared/.../playback/PlaybackContext.kt`); the `PLAYLIST_CONTEXT`, `MIX_CONTEXT` and `ALBUM_CONTEXT` constants (`HomeModel.kt`); `Track`.
- Produces:
  ```kotlin
  @Serializable data class RecentContext(
      val key: String, val context: PlaybackContext, val lastPlayedAt: Long,
      val total: Int, val played: List<String>, val resumeKey: String? = null, val nextKey: String? = null)
  const val WEEKLY_JAM_CONTEXT = "weekly-jam"
  const val WEEKLY_EXPLORATION_CONTEXT = "weekly-exploration"
  object RecentContexts {
      const val MAX_ENTRIES = 20
      const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
      const val FINISHED_SHARE = 0.9
      fun contextKey(context: PlaybackContext?, track: Track? = null): String?
      fun trackKey(track: Track?): String?
      fun keyLink(key: String?): String?
      fun isFinished(entry: RecentContext): Boolean
      fun noteTrackStart(list: List<RecentContext>, context: PlaybackContext, track: Track, upcoming: List<Track>, now: Long): List<RecentContext>
      fun noteTrackPlayed(list: List<RecentContext>, context: PlaybackContext, track: Track, now: Long): List<RecentContext>
      fun pruneRecentContexts(list: List<RecentContext>, now: Long): List<RecentContext>
      fun unfinishedContexts(list: List<RecentContext>, now: Long): List<RecentContext>
      fun findRecentContext(list: List<RecentContext>, context: PlaybackContext, now: Long): RecentContext?
      fun resumeTracks(tracks: List<Track>, entry: RecentContext?, shuffle: Boolean): List<Track>
  }
  ```
  If the weekly constants already exist somewhere in `shared/`, reuse them rather than adding these.

- [ ] **Step 1: Write the failing tests**

  - **Desktop's cases:** port every test in desktop's `tests/renderer/recent-contexts.test.js` by its name and assertions, adapted to mobile's context shape. Test names follow the commonTest naming rule, e.g. `a playlist with an id is keyed by its id — without one by its name`.
  - **The spec's key table, one test per row:**
    ```kotlin
    contextKey(PlaybackContext("playlist", "Two", "p2")) == "playlist:p2"
    contextKey(PlaybackContext("playlist", "  Two  ")) == "playlist-name:two"   // whatever desktop's name cleaning gives
    contextKey(PlaybackContext("weekly-jam", "Week 50's Weekly Jams", "lb-1")) == "playlist-lb:lb-1"
    contextKey(PlaybackContext("weekly-jam", "Week 50's Weekly Jams")) == null
    contextKey(PlaybackContext("service-playlist", "Indie Mix", "https://open.spotify.com/playlist/xyz")) == "playlist-url:https://open.spotify.com/playlist/xyz"
    contextKey(PlaybackContext("mix", "Jams", "https://lb/m1")) == "playlist-url:https://lb/m1"
    contextKey(PlaybackContext("mix", "Jams", "m1")) == "mix:m1"
    contextKey(PlaybackContext("album", "Hotbox", "Hovvdy")) == "album:hovvdy|hotbox"   // through the normalizers
    contextKey(PlaybackContext("album", "Hotbox"), track(artist = "Hovvdy")) == "album:hovvdy|hotbox"
    contextKey(PlaybackContext("spinoff", "x", "y")) == null
    ```
    The exact normalized strings are whatever desktop's normalizers produce. Assert them against the same inputs desktop's tests use.
  - **The album artist fill:** `noteTrackStart` with an album context whose id is null stores `context.id == track.artist`.
  - **`trackKey`:** with no artist or no title, it falls back to desktop's `trackPositionKey` (the track id, else `artist|title|album`).

- [ ] **Step 2: Run them to confirm they fail**

  Run: `cd <worktree> && ./gradlew :shared:testDebugUnitTest --tests '*RecentContextsTest*'` (use `:shared:testDebugUnitTest` if `jvmTest` isn't a task here).
  Expected: compilation fails, because `RecentContexts` isn't defined.

- [ ] **Step 3: Implement `RecentContexts.kt`**

  Port `recent-contexts.js` function for function, with the mapping from the spec's table.
  - **Normalizers:** compare desktop's `normalizeArtistName` and `normalizeAlbumTitle` (in desktop's `album-catalog.js`) with `AlbumCatalog.normalizeArtistName` / `normalizeAlbumTitle` (`shared/.../metadata/AlbumCatalog.kt`) and `shared/.../resolver/AlbumTitle.kt`'s `normalizeAlbumTitle`. Use whichever matches desktop.
  - **Regexes:** no `\p{N}` or `\p{IsAlphabetic}` in any regex.
  - **The "is a link" check** (for mix ids) is `startsWith("https://", true) || startsWith("http://", true)`, as in `playbackContextDestination`.

- [ ] **Step 4: Run the tests**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*RecentContextsTest*' :shared:iosSimulatorArm64Test`
  Expected: PASS.

- [ ] **Step 5: Commit**

  `feat(home): port desktop's recent play contexts record (#977)`

---

### Task 2: Queue entries know whether they came from the play (`fromContext`)

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/QueueManager.kt`
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/QueuePersistence.kt` (`PersistedQueueState`)
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/QueuePersistenceStore.kt` (save and restore)
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/QueueManagerFromContextTest.kt`

**Interfaces:**
- Produces, on `QueueManager`:
  ```kotlin
  val currentFromContext: Boolean
  val historyFromContext: List<Boolean>
  val upNextFromContext: List<Boolean>
  fun upcomingFromContext(): List<Track>      // Up Next tracks with fromContext, in order
  fun restoreState(…existing params…,
      restoredHistoryFromContext: List<Boolean>? = null,
      restoredUpNextFromContext: List<Boolean>? = null,
      restoredCurrentFromContext: Boolean = true)
  ```
- Produces, on `PersistedQueueState`:
  ```kotlin
  val playHistoryFromContext: List<Boolean>? = null
  val upNextFromContext: List<Boolean>? = null
  val currentFromContext: Boolean = true
  ```

**The rules.** `Entry` becomes `Entry(track, inLap, fromContext)`, and a private `_currentFromContext` sits beside `_currentInLap`.
- **`setQueue`:** its Up Next entries and the start track (`_currentFromContext`) are true. `leaveLap()` and `leaveForNewPlay()` set false: that history belongs to the old play.
- **`addToQueue` / `insertNext`:** false.
- **Moving between history, current and Up Next** (`pushCurrent`, `previous`, `playFromQueue`, `becomeCurrent(entry)`) carries the entry's flag. `becomeCurrent(null)` sets true.
- **`toggleShuffle`, `moveInQueue`, `removeFromQueue`** keep each entry as it is.
- **`wrapToStart`** gathers entries rather than bare tracks, so the first track and every requeued track keep their `fromContext`.
- **A spinoff pool track** (`poolTrackStarted`) is false.
- **Restore:** a missing list, or a short one, counts as true.

- [ ] **Step 1: Write the failing tests**

  ```kotlin
  @Test fun `setQueue marks its tracks from the context`()              // currentFromContext == true, upNextFromContext all true
  @Test fun `play next and add to queue are not from the context`()   // insertNext + addToQueue → false; upcomingFromContext() excludes them, order kept
  @Test fun `next and previous carry the flag`()                       // advance onto an insertNext track → currentFromContext false; previous back → true
  @Test fun `the track a new queue replaces goes to history not from the new context`()  // setQueue(outgoing = X) → historyFromContext.last() == false
  @Test fun `repeat all keeps each track's flag`()                     // wrapToStart with one addToQueue track → its entry stays false
  @Test fun `shuffle and reorder keep each track's flag`()
  @Test fun `a queue saved before the flag restores as from the context`()  // restoreState without the new params → all true
  @Test fun `the flags survive a save and restore`()                   // QueuePersistenceCodec round trip of PersistedQueueState with mixed flags
  ```

- [ ] **Step 2: Run them to confirm they fail**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*QueueManagerFromContextTest*'`
  Expected: compilation fails, because the new members are missing.

- [ ] **Step 3: Implement the rules above**

  Change `QueueManager`, then `PersistedQueueState`, then `QueuePersistenceStore`'s save (beside `upNextInLap`, line ~81) and restore (beside `restoredUpNextInLap`, line ~143).

- [ ] **Step 4: Run the queue tests**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*QueueManager*' --tests '*QueuePersistence*' :shared:iosSimulatorArm64Test`
  Expected: PASS, with the existing queue tests unchanged.

- [ ] **Step 5: Commit**

  `feat(queue): mark which queued tracks came from the play (#977)`

---

### Task 3: `ScrobbleManager.listened`, whether or not scrobbling is on

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/scrobbler/ScrobbleManager.kt`
- Test: `app/src/test/java/com/parachord/android/playback/ScrobbleListenedTest.kt`. Build the manager the way `ScrobbleNowPlayingLifecycleTest.kt` does.

**Interfaces:**
- Produces: `val listened: SharedFlow<Track>` on `ScrobbleManager`. It is backed by `MutableSharedFlow<Track>(extraBufferCapacity = 16)` and fed with `tryEmit`.

**The rules.**
- `startObserving` no longer drops states while scrobbling is off. It passes `enabled` into `processPlaybackState(state, enabled)`.
- Track changes and the threshold run either way.
- Now Playing and `dispatchScrobble` go out only when `enabled` is true.
- When the threshold passes and `scrobbleSubmitted` is false:
  1. set `scrobbleSubmitted = true`;
  2. emit the track on `listened` (before the scrobble, as desktop does);
  3. then scrobble if `enabled`.
- `continueScrobbledListen` emits nothing.

- [ ] **Step 1: Write the failing tests**

  ```kotlin
  @Test fun `listened fires at the threshold with scrobbling on`()      // one emission; scrobbler got one scrobble
  @Test fun `listened fires at the threshold with scrobbling off and nothing is scrobbled`()
  @Test fun `listened fires once per play`()                            // more states past the threshold → still one emission
  @Test fun `a continued scrobbled listen does not fire listened`()     // continueScrobbledListen then states past the threshold → none
  @Test fun `turning scrobbling on after the threshold does not scrobble that play`()
  @Test fun `scrobbling switched off mid-track still counts the listen`()
  ```

- [ ] **Step 2: Run them to confirm they fail**

  Run: `./gradlew :app:testDebugUnitTest --tests '*ScrobbleListenedTest*'`
  Expected: compilation fails, because `listened` is missing.

- [ ] **Step 3: Implement the rules above**

- [ ] **Step 4: Run the scrobble tests**

  Run: `./gradlew :app:testDebugUnitTest --tests '*Scrobble*' :shared:iosSimulatorArm64Test`
  Expected: PASS, with the existing scrobble tests unchanged.

- [ ] **Step 5: Commit**

  `feat(scrobble): report listens whether or not scrobbling is on (#977)`

---

### Task 4: The store and the tracker, wired on both apps

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/home/RecentContextsStore.kt`
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/home/RecentContextsTracker.kt`
- Modify: `shared/.../settings/SettingsStore.kt`: add `const val RECENT_PLAY_CONTEXTS = "recent_play_contexts"` beside `PERSISTED_QUEUE_STATE`.
- Modify: `shared/.../backup/BackupRules.kt`: add it to `notBackedUpKeys`.
- Modify: `app/src/main/java/com/parachord/android/di/AndroidModule.kt` (bindings) and `app/.../playback/PlaybackController.kt:609` (start it beside `scrobbleManager.startObserving()`).
- Modify: `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosContainer.kt` (lazy properties; start it in `startScrobbling()`, line ~3822).
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/RecentContextsTrackerTest.kt`, plus the existing BackupRules test file.

**Interfaces:**
- Consumes:
  - `RecentContexts.*` (Task 1);
  - `QueueManager.playbackContext`, `currentFromContext` and `upcomingFromContext()` (Task 2);
  - `ScrobbleManager.listened` (Task 3);
  - `ScrobbleState` and `KvStore`.
- Produces:
  ```kotlin
  class RecentContextsStore(private val kv: KvStore, private val now: () -> Long = ::currentTimeMillis) {
      val entries: StateFlow<List<RecentContext>>
      suspend fun update(change: (List<RecentContext>) -> List<RecentContext>)
  }
  class RecentContextsTracker(
      private val playbackState: Flow<ScrobbleState>,
      private val queueManager: QueueManager,
      private val listened: Flow<Track>,
      private val store: RecentContextsStore,
      private val now: () -> Long = ::currentTimeMillis,
      private val scope: CoroutineScope,
  ) { fun start() }   // idempotent, like ScrobbleManager.startObserving
  ```

**The rules.**
- **The store:**
  - It loads once from `kv.getStringOrNull(SettingsStore.RECENT_PLAY_CONTEXTS)` and runs `pruneRecentContexts(…, now())`.
  - JSON that won't decode, or a list with bad entries, reads as empty or drops those entries (lenient `Json { ignoreUnknownKeys = true }`).
  - `update` runs under a `Mutex`, applies the change, then `pruneRecentContexts`, publishes, and saves with `kv.setString`.
- **The tracker:**
  - It collects on `Dispatchers.Main`, since `QueueManager` is touched from the main thread on both apps.
  - **Start:** a state that is playing, with a track, `currentFromContext` true, and a non-null `contextKey(queueManager.playbackContext, track)`. It is recorded once per `"$ctxKey#$trackKey"`, as desktop's hook does, as `noteTrackStart(…, upcoming = upcomingFromContext())`.
  - **Listened:** a track whose id is the current track's id (the last state seen), with `currentFromContext` true and a keyed context, becomes `noteTrackPlayed`.
- **Android:**
  - Bind `RecentContextsStore(get<SettingsStore>()'s KvStore or the bound KvStore)`. Use whichever `KvStore` instance `SettingsStore` uses, so the key lands in the backed-up store that `notBackedUpKeys` filters.
  - Bind `RecentContextsTracker` with `playbackState` mapped from `PlaybackStateHolder.state`, exactly as the `ScrobbleManager` binding maps it, and a `CoroutineScope(SupervisorJob() + Dispatchers.Main + handler)`.
- **iOS:** the same, with `scrobbleState` as `playbackState`.

- [ ] **Step 1: Write the failing tests**

  Drive them with a fake `KvStore` (look for an existing in-memory one in `commonTest`), a real `QueueManager`, `MutableStateFlow<ScrobbleState>` and `MutableSharedFlow<Track>`.
  ```kotlin
  @Test fun `a playing track from a playlist records a start with the tracks queued behind it`()
  @Test fun `a restored queue that is only shown records nothing`()        // isPlaying false
  @Test fun `a play next track records nothing and doesn't count`()        // insertNext track becomes current → no start; listened → no change
  @Test fun `a listen counts the track and moves the resume point`()
  @Test fun `the same track playing on records one start`()               // repeated states → one noteTrackStart
  @Test fun `the record survives a new store on the same kv`()            // persistence round trip
  @Test fun `a corrupt saved record reads as empty`()                     // kv holds "{not json" → entries == emptyList()
  ```
  In the BackupRules test: `assertFalse(BackupRules.isBackedUp(SettingsStore.RECENT_PLAY_CONTEXTS))`.

- [ ] **Step 2: Run them to confirm they fail**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*RecentContextsTracker*' --tests '*BackupRules*'`
  Expected: compilation fails, or the backup test fails.

- [ ] **Step 3: Implement the store and the tracker, then wire both apps as above**

- [ ] **Step 4: Run the tests and the Koin check**

  Run: `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test :app:testDebugUnitTest --tests '*KoinModuleVerifyTest*'`
  Expected: PASS.

- [ ] **Step 5: Commit**

  `feat(home): record unfinished play contexts on Android and iOS (#977)`

---

### Task 5: Jump back in picks unfinished contexts (shared model)

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/home/HomeModel.kt`:
  - `JumpTile`, `jumpBackInTiles`;
  - `jumpTileTitle`, `jumpCandidate`, `jumpTileContext`, `jumpTileKey`, `jumpTileArt`, `isActiveContext`.
- Modify: `shared/.../home/HomePage.kt` (`HomeCopy`).
- Modify: `shared/.../home/HomeSources.kt`, `RepositoryHomeSources.kt` and `HomeSession.kt` (line ~469).
- Modify: `shared/.../car/CarHome.kt` (line ~125) and `CarBrowse.kt` (line ~1120, the exhaustive `when`).
- Modify: the `RepositoryHomeSources` and `RepositoryCarHome` construction sites: `AndroidModule.kt:1112,1295` and `IosContainer.kt:2180,2841`.
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/JumpBackInUnfinishedTest.kt`

**Interfaces:**
- Consumes: `RecentContext`, `RecentContexts.*` (Task 1); `RecentContextsStore.entries` (Task 4).
- Produces:
  ```kotlin
  sealed class JumpTile {
      data class Playlist(val playlist: PlaylistModel, override val subtitle: String, val resume: RecentContext? = null)
      data class Loves(…unchanged…)
      data class Album(val album: LoveAlbum, val resume: RecentContext? = null)   // subtitle: resume → "Album · n of m played", else albumBehindLove
      data class Mix(val mix: HistoryMix, override val subtitle: String = HomeCopy.MIXES_TITLE, val resume: RecentContext? = null)
      /** An unsaved weekly or service playlist; [context] is the one it was played under. */
      data class UnsavedPlaylist(val context: PlaybackContext, val resume: RecentContext, override val subtitle: String)
  }
  sealed class JumpCandidate { …; data class Keyed(val key: String) }   // active when contextKey(ctx) == key
  fun HomeCopy.playedOf(prefix: String, played: Int, total: Int): String  // "$prefix · $played of $total played"
  fun jumpBackInTiles(playlists, loves, mixes, active, nowMs, recent: List<RecentContext> = emptyList()): List<JumpTile>
  // HomeSources
  val recentContexts: Flow<List<RecentContext>> get() = flowOf(emptyList())
  // RepositoryHomeSources and RepositoryCarHome gain a recent-contexts parameter:
  //   a Flow for the former, a () -> List<RecentContext> for the latter, both defaulting to empty.
  ```

**The rules.** Port desktop's `jumpBackInTiles` (`home-model.js` 76–310).
- **Order and cap:** playlist, loves, album, mix; at most 4.
- **Where each tile comes from:** each kind takes the newest unfinished entry (`unfinishedContexts(recent, nowMs)`) that isn't active, else today's fallback.
- **Active** means `isActiveContext` of the tile's candidate, or the entry's key equals `contextKey(active.playing)`.
- **Mixes:** an entry whose `keyLink` (or `mix:` id) matches a Home mix's `url` belongs to the mix tile. It is offered only while that mix is in `mixes`, and never as a playlist.
- **Playlist entries:**
  - `playlist:<id>` → the saved playlist with that id, or skip;
  - `playlist-name:` → the saved playlist with that exact name;
  - `weekly-*` with an id, or `service-playlist` → `UnsavedPlaylist`.
- **Album entries:** `LoveAlbum(album = context.name, artist = context.id.orEmpty(), trackTitle = "", mbid = null)`.
- **Subtitles:** `HomeCopy.playedOf("Playlist" | "Album" | HomeCopy.MIXES_TITLE, entry.played.size, entry.total)`.
- **`UnsavedPlaylist` in the helpers:**
  - title: `context.name`;
  - candidate: `Keyed(resume.key)`;
  - context: `context`;
  - key: `"unsaved:${resume.key}"`;
  - art: `JumpTileArt()` (the placeholder);
  - `CarBrowse`: `null`.

- [ ] **Step 1: Write the failing tests**

  Port every test in desktop's `home-model.test.js` "unfinished contexts" block whose case exists on mobile. That leaves out the "scraped" link-only playlist, since mobile contexts carry no `url`. Use the same names (commonTest rule) and values:
  ```kotlin
  @Test fun `the unfinished playlist beats the freshest — and says how far you got`()   // subtitle "Playlist · 12 of 40 played", resume == entry
  @Test fun `a playlist context with only a name finds its playlist by title`()
  @Test fun `an unfinished playlist that is gone or playing falls back`()
  @Test fun `the unfinished album beats the album behind your latest love`()           // "Album · 5 of 11 played"
  @Test fun `the unfinished mix beats the first mix if it is still among the mixes`()  // "Made from your listening · 4 of 50 played"
  @Test fun `an unsaved service playlist is offered`()                                 // service-playlist context → UnsavedPlaylist
  @Test fun `a ListenBrainz Weekly Jams played from Recommendations is offered too`()  // weekly-jam with id → UnsavedPlaylist
  @Test fun `a service playlist that is one of Home's mixes goes to the mix tile`()
  @Test fun `an unsaved playlist that is playing is left out`()
  @Test fun `with nothing unfinished the tiles are as before`()                        // recent = emptyList → today's output
  ```
  `HomeSessionTest` and the car tests must compile and pass unchanged.

- [ ] **Step 2: Run them to confirm they fail**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*JumpBackInUnfinishedTest*'`
  Expected: compilation fails.

- [ ] **Step 3: Implement the rules above, then pass the list through on both apps**

  - `HomeSession` combines `sources.recentContexts`.
  - `RepositoryHomeSources` exposes the store's `entries`.
  - `RepositoryCarHome` reads `store.entries.value`.

- [ ] **Step 4: Build and test both apps**

  Run: `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test :shared:compileKotlinIosSimulatorArm64 :app:compileDebugKotlin`
  Expected: PASS. Android's `HomeScreen` `when` will fail to compile until Task 7; add a temporary `is JumpTile.UnsavedPlaylist -> {}` branch there, and Task 7 replaces it.

- [ ] **Step 5: Commit**

  `feat(home): Jump back in offers unfinished playlists, albums and mixes (#977)`

---

### Task 6: Play resumes (`HomeQueues`)

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/home/HomeQueues.kt`
- Modify: the `HomeQueues` construction sites: `IosContainer.kt:2864`, plus Android's (find it with `grep -rn "HomeQueues(" app/src/main`).
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/HomeQueuesResumeTest.kt`

**Interfaces:**
- Consumes: `RecentContexts.resumeTracks` (Task 1); `JumpTile.*.resume` and `UnsavedPlaylist` (Task 5); `WeeklyPlaylistsRepository.loadPlaylistTracks(id)`; shared `weeklyTracks(WeeklyInfo, …)`.
- Produces, as new `HomeQueues` constructor parameters with defaults so existing tests compile:
  ```kotlin
  private val weeklyTracks: suspend (listenBrainzId: String) -> List<Track> = { emptyList() },
  private val shuffleOn: () -> Boolean = { false },
  ```

**The rules.**
- **Resumable tiles:** `tile()` applies `resumeTracks(tracks, tile.resume, shuffleOn())` for `Playlist`, `Album` and `Mix` before returning `HomeQueue.Play`. The context is unchanged.
- **`UnsavedPlaylist`:**
  - Load the tracks: weekly types use `weeklyTracks(context.id!!)`; `service-playlist` uses `mixTracks(context.id!!)`.
  - Apply `resumeTracks`.
  - Play under `tile.context`.
  - Nothing loaded gives `Failed(HomeCopy.couldNotLoad(context.name))`.
- **Wiring:**
  - `weeklyTracks` is `{ id -> weeklyTracks(WeeklyInfo(id, contextType = "", label = "", weekLabel = ""), repo.loadPlaylistTracks(id)) }`.
  - `shuffleOn` reads the queue's current shuffle setting (`QueueManager.shuffleEnabled`) on both apps.

- [ ] **Step 1: Write the failing tests**

  ```kotlin
  @Test fun `a resumed playlist plays from the resume point`()
  @Test fun `a resumed playlist with shuffle on plays only the unplayed tracks`()
  @Test fun `a resume point that has gone plays the whole playlist`()
  @Test fun `an unsaved weekly playlist loads by its ListenBrainz id and plays under its own context`()
  @Test fun `an unsaved service playlist loads by its link`()
  @Test fun `an unsaved playlist that loads nothing fails with could not load`()
  ```

- [ ] **Step 2: Run them to confirm they fail**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*HomeQueuesResumeTest*'`
  Expected: FAIL.

- [ ] **Step 3: Implement the rules above and wire both apps**

- [ ] **Step 4: Run the Home tests**

  Run: `./gradlew :shared:testDebugUnitTest --tests '*HomeQueues*' :shared:iosSimulatorArm64Test :app:compileDebugKotlin`
  Expected: PASS.

- [ ] **Step 5: Commit**

  `feat(home): Play on a Jump back in tile resumes where you stopped (#977)`

---

### Task 7: Android: the unsaved tile, and weekly contexts with their id

**Files:**
- Modify: `app/src/main/java/com/parachord/android/ui/screens/home/HomeScreen.kt` (`openTile`, line ~137).
- Modify: `app/src/main/java/com/parachord/android/ui/screens/home/HomeJumpBackIn.kt` and `HomeViewModel.kt:223`, wherever a `when (tile)` needs the new case.
- Modify: `app/src/main/java/com/parachord/android/ui/screens/playlists/WeeklyPlaylistViewModel.kt:172`.
- Audit: every Android site that builds a `weekly-*` or `service-playlist` context passes the reference in `id`:
  ```bash
  grep -rn "weekly-jam\|weekly-exploration\|SERVICE_PLAYLIST_CONTEXT\|contextType" app/src/main
  ```
- Test: the existing `WeeklyPlaylistViewModel` test, if there is one, else a new `WeeklyPlaylistContextTest` asserting the context.

**The rules.**
- **Opening an `UnsavedPlaylist`:**
  - weekly types go to `Routes.weeklyPlaylist(context.id, context.type)`;
  - `service-playlist` goes to the same service-playlist view that Now Playing's `ContextDestination.ServicePlaylist` opens (`onOpenServicePlaylist(url, name, …)`).
- **Its menu:** it has no context menu (desktop gives it none).
- **Drawing it:** the existing tile component, with title `jumpTileTitle`, the subtitle, and the placeholder art.
- **`playAll`** builds its context with `id = playlistId`, as shared `weeklyContext` does.

- [ ] **Step 1: Write the failing test**

  `playAll` builds `PlaybackContext(contextType, "<week>'s <label>", id = "<lb playlist id>")`.

- [ ] **Step 2: Run it to confirm it fails**

  Run: `./gradlew :app:testDebugUnitTest --tests '*Weekly*'`
  Expected: FAIL (the id is null).

- [ ] **Step 3: Implement the rules above, then fix any audit finding**

- [ ] **Step 4: Run the tests and install**

  Run: `./gradlew :app:testDebugUnitTest && ./gradlew installDebug`
  Expected: PASS. Check the warning paths contain `.worktrees/jump-back-in-unfinished`.

- [ ] **Step 5: Commit**

  `feat(android): show unsaved playlists in Jump back in and key weekly plays (#977)`

---

### Task 8: iOS: the unsaved tile

**Files:**
- Modify: `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosHomePage.kt`, the tile DTO at line ~398–410. Add `JUMP_KIND_UNSAVED_WEEKLY` and `JUMP_KIND_SERVICE_PLAYLIST`, with `targetId = context.id`, `targetName = context.name` and the context type. Also update the tile lookup at line ~711.
- Modify: `iosApp/Parachord/HomeJumpBackIn.swift` and `HomeScreen.swift`:
  - weekly opens `.playlist(id:title:contextType:)`;
  - service playlist opens the view Now Playing's `ServicePlaylist` destination opens.
- Audit: every iOS site that builds a `weekly-*` or `service-playlist` context passes the reference in `id`:
  ```bash
  grep -rn "weekly\|serviceplaylist\|service-playlist" iosApp/Parachord shared/src/iosMain
  ```
- Test: `shared/src/iosTest/kotlin/com/parachord/shared/ios/IosHomePageTest.kt`. Add a case that an `UnsavedPlaylist` tile flattens to the new kind, with its id, name and context type.

- [ ] **Step 1: Write the failing `IosHomePageTest` case**

- [ ] **Step 2: Run it to confirm it fails**

  Run: `./gradlew :shared:iosSimulatorArm64Test`
  Expected: FAIL.

- [ ] **Step 3: Implement the DTO, the Swift drawing and routing, and any audit fix**

  It has no context menu, and the art is the placeholder.

- [ ] **Step 4: Run the tests and build iOS for the simulator**

  - Run `./gradlew :shared:iosSimulatorArm64Test`.
  - Build the app for the simulator as `iosApp/AGENTS.md` describes (the worktree has `Secrets.xcconfig` copied in).
  - Expected: tests PASS and the build succeeds.

- [ ] **Step 5: Commit**

  `feat(ios): show unsaved playlists in Jump back in (#977)`

---

### Task 9: Docs, and a full check

**Files:**
- Modify: `docs/agents/library-home-and-discover.md`, in its Home Shared Model / Jump back in section. Describe:
  - the record;
  - its keys and the `fromContext` rule;
  - "listened" without scrobbling;
  - the tile rules;
  - resume;
  - not synced and not backed up.
- Modify: `docs/agents/spinoff-listen-along-scrobbling.md`: the `listened` event.
- Modify: `docs/agents/playback-and-handlers.md`: the queue's `fromContext` flag, beside the lap flag.
- Modify: `iosApp/AGENTS.md` and `README.md`, wherever they describe Jump back in. Find those places with:
  ```bash
  grep -rn -i "jump back in" --include='*.md' .
  ```
  Leave `docs/plans/`, `docs/design/` and `docs/superpowers/` alone.

- [ ] **Step 1: Update the docs above**

  Write what is true now, and keep the KDoc on the changed code consistent with them.

- [ ] **Step 2: Run the full suites**

  Run:
  ```bash
  ./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test :app:testDebugUnitTest
  ```
  Expected: all PASS.

- [ ] **Step 3: Commit**

  `docs: Jump back in resumes unfinished contexts (#977)`
