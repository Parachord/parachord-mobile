# Jump back in: albums from listening history — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Jump back in's album tile offers an album partway through on another device or app, worked out from ListenBrainz (else Last.fm) listens, and Play resumes at the next track.

**Architecture:** A pure rule (`ListenedAlbums`) turns recent listens plus the album's track list into `RecentContext` entries and merges them into the existing record. A refresher (`ListenedAlbumsRefresher`) fetches listens at most every 5 minutes, in the background, when Home comes on screen or the car builds its Home rows, and writes through `RecentContextsStore`. Tiles, Play and the car need no change: they already read the record.

**Tech Stack:** Kotlin Multiplatform (`shared/commonMain`), kotlinx.coroutines, kotlin.test; Koin on Android, `IosContainer` on iOS.

**Spec:** `docs/superpowers/specs/2026-12-22-jump-back-in-listens-design.md`

## Global Constraints

- All logic in `shared/src/commonMain/kotlin/com/parachord/shared/home/`; platforms only wire it.
- Rule: newest run of consecutive listens from one album (normalized title + artist), **at least 2 listens**, at **increasing positions** in the album's track list (gaps allowed), newest within `RecentContexts.MAX_AGE_MS`.
- Track list = `MetadataService.loadAlbumTrackList(title, artist)`; `played` / `resumeKey` / `nextKey` are that list's `RecentContexts.trackKey`s.
- Listens match tracks by normalized title (`AlbumCatalog.normalizeAlbumTitle`-style cleaning for titles is fine; use the same cleaning on both sides).
- At most **3** candidate albums looked up per refresh; refresh at most every **5 minutes** (`REFRESH_INTERVAL_MS = 300_000`); ListenBrainz `count = 50`, Last.fm `limit = 50`.
- Source order: ListenBrainz when a ListenBrainz username is set, else Last.fm when a Last.fm username and `AppConfig.lastFmApiKey` are set, else nothing.
- A failed request changes nothing. Never block Home or the car's rows on the fetch.
- KMP rules: no `System.currentTimeMillis`, no `Dispatchers.IO`, no `,` in backtick test names; catch `CancellationException` and rethrow before generic catches.
- Koin: bind new classes with `single { … }`, never `singleOf`.

## Review Focus

1. **Compilations and featured artists:** a listen's artist "A feat. B" on an album by "A" must still group with the album's other listens — group by album title + the run's first listen's artist normalized with `AlbumCatalog.normalizeArtistName`, and match tracks by title only (Task 1 test `featured artist listen stays in the run`).
2. **Same album played twice in a row from the top** (1, 2, 3, then 1, 2): the run must stop at the order break, so progress is the newest play-through (Task 1 test `restart from the top starts a new run`).
3. **Listens with no album name** (Last.fm scrobbles often lack one): they break a run and never form one (Task 1 test `listen without album breaks the run`).
4. **This device's own plays coming back through ListenBrainz:** merging them twice must not change the record (Task 1 test `merge is idempotent`).
5. **A finished local entry and older remote listens of the same album:** must stay finished, not reopen (Task 1 test `older remote listens don't reopen a finished album`).

---

### Task 1: The rule and the merge (`ListenedAlbums`)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/home/ListenedAlbums.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/ListenedAlbumsTest.kt`

**Interfaces:**
- Produces:
  - `data class HistoryListen(val artist: String, val title: String, val album: String?, val listenedAt: Long)` (epoch **ms**)
  - `data class ListenHistory(val listens: List<HistoryListen>, val playingNow: HistoryListen?)` (listens newest first)
  - `data class AlbumRun(val title: String, val artist: String, val listens: List<HistoryListen>)` (newest first)
  - `object ListenedAlbums`:
    - `fun candidates(listens: List<HistoryListen>, now: Long, max: Int = 3): List<AlbumRun>` — runs of ≥ 2 consecutive same-album listens, newest run first, distinct albums, newest listen within `MAX_AGE_MS`. Order isn't checked here (no track list yet).
    - `fun entryFor(run: AlbumRun, tracks: List<TrackSearchResult>, playingNow: HistoryListen?): RecentContext?` — null when fewer than 2 of the run's listens (taken from the newest backwards while positions keep decreasing) match tracks in increasing order.
    - `fun merge(list: List<RecentContext>, remote: RecentContext, now: Long): List<RecentContext>`

- [ ] **Step 1: Write the failing tests** (track list `t1..t6` by artist "A" on album "Road"; listens at `now - k*60_000`)

```kotlin
@Test fun `two listens in order make an entry`() // t2 then t3 → played=[t2,t3] keys, resumeKey=t4 key, nextKey=t5 key, total=6, context=(album,"Road","A"), lastPlayedAt=newest listen
@Test fun `gaps in order still count`() // t1 then t3 → entry, resumeKey t4
@Test fun `out of order is not an album`() // t5 then t2 → entryFor == null
@Test fun `a single listen is not an album`() // candidates == empty
@Test fun `two albums alternating make no run`() // Road t1, Other x1, Road t2 → candidates == empty
@Test fun `listen without album breaks the run`() // t1(album null), t2, t3 → run has 2 listens; t1(null) alone never forms one
@Test fun `featured artist listen stays in the run`() // t2 by "A feat. B", t3 by "A" → one run, entry with 2 played
@Test fun `restart from the top starts a new run`() // t1,t2,t3,t1,t2 (oldest→newest) → played=[t1,t2], resumeKey t3
@Test fun `last track played leaves no resume point`() // t5,t6 → resumeKey == null (so RecentContexts.isFinished is true)
@Test fun `playing now later in the album is the resume point`() // t2,t3 + playingNow t5 → resumeKey t5 key, nextKey t6 key
@Test fun `older than fourteen days is ignored`() // newest listen now - MAX_AGE_MS - 1 → candidates empty
@Test fun `at most three candidates`() // 4 distinct albums with runs → 3, newest first
@Test fun `merge adds a missing entry`()
@Test fun `merge keeps a newer local entry and adds remote plays`() // played = union, resume/lastPlayedAt local
@Test fun `merge takes a newer remote resume point`() // resumeKey/nextKey/lastPlayedAt remote, played union
@Test fun `newer remote replaces a finished local entry`()
@Test fun `older remote listens don't reopen a finished album`()
@Test fun `merge is idempotent`() // merge(merge(l,r),r) == merge(l,r)
```

- [ ] **Step 2: Run to verify they fail**

Run: `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/jbi-listens && ./gradlew :shared:testDebugUnitTest --tests '*ListenedAlbumsTest*'`
Expected: FAIL (compilation: `ListenedAlbums` not defined)

- [ ] **Step 3: Implement `ListenedAlbums.kt`**

Key = `RecentContexts.contextKey(PlaybackContext(ALBUM_CONTEXT, title, artist))`. `played` keeps track-list order. Merge returns `RecentContexts.pruneRecentContexts(...)`.

- [ ] **Step 4: Run tests, then the iOS suite** (string normalization in commonMain)

Run: `./gradlew :shared:testDebugUnitTest --tests '*ListenedAlbumsTest*' && ./gradlew :shared:iosSimulatorArm64Test --tests '*ListenedAlbumsTest*'`
Expected: PASS both

- [ ] **Step 5: Commit** — `feat(home): work out albums in progress from listens (#1034)`

### Task 2: Fetching and refreshing (`ListenedAlbumsRefresher`)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/home/ListenedAlbumsRefresher.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/home/ListenedAlbumsRefresherTest.kt`

**Interfaces:**
- Consumes: Task 1's types; `RecentContextsStore.update`.
- Produces:
  - `class ListenedAlbumsRefresher(history: suspend () -> ListenHistory?, trackList: suspend (title: String, artist: String) -> List<TrackSearchResult>?, store: RecentContextsStore, scope: CoroutineScope, now: () -> Long = ::currentTimeMillis)`
    - `suspend fun refresh()` — no-op within `REFRESH_INTERVAL_MS` of the last attempt (success or failure); one at a time (Mutex, `tryLock` → return).
    - `fun refreshInBackground()` — `scope.launch { refresh() }`.
    - `companion object { const val REFRESH_INTERVAL_MS = 300_000L }`
  - Top-level `suspend fun listenHistory(settings: SettingsStore, listenBrainz: ListenBrainzClient, lastFm: LastFmClient, lastFmApiKey: String): ListenHistory?` — null when no source or the request failed.
  - Mappers `LbListen.toHistoryListen()` (`listenedAt` seconds → ms) and `LfmUserRecentTrack.toHistoryListen()` (`date.uts` seconds → ms; the `@attr nowplaying="true"` entry becomes `playingNow`, not a listen).

- [ ] **Step 1: Write the failing tests** (fake lambdas, `RecentContextsStore(MapSettings-backed KvStore, now = { NOW })`, `runTest` + `UnconfinedTestDispatcher`)

```kotlin
@Test fun `refresh writes an album in progress to the store`()
@Test fun `a second refresh within five minutes fetches nothing`() // history called once
@Test fun `refresh after five minutes fetches again`()
@Test fun `a failed fetch changes nothing`() // history returns null / throws → store unchanged, no crash
@Test fun `track list failure skips that album only`()
@Test fun `looks up at most three albums`() // trackList call count ≤ 3
@Test fun `listenbrainz seconds become milliseconds`()
@Test fun `lastfm now playing is not a listen`()
```

- [ ] **Step 2: Run to verify they fail** — `./gradlew :shared:testDebugUnitTest --tests '*ListenedAlbumsRefresherTest*'`, Expected: FAIL (not defined)

- [ ] **Step 3: Implement.** For ListenBrainz, call `getRecentListensOrThrow(username, count = 50)` and `getPlayingNow(username)`; for Last.fm, `getUserRecentTracks(user, apiKey, limit = 50)` inside try/catch (rethrow `CancellationException`). Each candidate's `entryFor` result goes through `ListenedAlbums.merge` in one `store.update`.

- [ ] **Step 4: Run tests** — same command, Expected: PASS

- [ ] **Step 5: Commit** — `feat(home): refresh albums in progress from ListenBrainz or Last.fm (#1034)`

### Task 3: Wiring on both platforms, Home and car

**Files:**
- Modify: `shared/.../home/RepositoryHomeSources.kt` — new constructor param `listenedAlbums: ListenedAlbumsRefresher? = null`; `refresh()` also calls `listenedAlbums?.refreshInBackground()`.
- Modify: `shared/.../car/CarHome.kt` (`RepositoryCarHome`) — new param `refreshListened: () -> Unit = {}`, called at the start of `rows()`.
- Modify: `app/.../di/AndroidModule.kt` — `single { ListenedAlbumsRefresher(history = { listenHistory(get(), get(), get(), get<AppConfig>().lastFmApiKey) }, trackList = { t, a -> get<MetadataService>().loadAlbumTrackList(t, a)?.tracks }, store = get(), scope = <the app scope used by other shared singletons>) }`; pass it to `RepositoryHomeSources` and `{ get<ListenedAlbumsRefresher>().refreshInBackground() }` to `RepositoryCarHome`.
- Modify: `shared/src/iosMain/.../ios/IosContainer.kt` — the same, as a `by lazy` val on `appScope`.
- Test: `shared/src/commonTest/.../car/` existing `RepositoryCarHome` test file (find with `grep -rl RepositoryCarHome shared/src/commonTest`) and `app/src/test/.../KoinModuleVerifyTest`.

- [ ] **Step 1: Failing test** — `@Test fun \`building the car rows asks for a listen refresh\`()` (counter in `refreshListened` == 1 after `rows()`); and in the Home sources test, `refresh asks the listened albums refresher` if a test for `RepositoryHomeSources.refresh` exists, else skip that one and note it.
- [ ] **Step 2: Run to verify it fails** — `./gradlew :shared:testDebugUnitTest --tests '*CarHome*'`, Expected: FAIL
- [ ] **Step 3: Implement the params and the wiring.**
- [ ] **Step 4: Verify** — `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest --tests '*KoinModuleVerifyTest*' :shared:compileKotlinIosSimulatorArm64`, Expected: PASS / BUILD SUCCESSFUL
- [ ] **Step 5: Commit** — `feat(home): offer albums in progress from listens on Home and in the car (#1034)`

### Task 4: Docs and full verification

**Files:**
- Modify: `docs/agents/library-home-and-discover.md` → "Unfinished contexts": a bullet **"From listening history"** describing the rule, sources, 5-minute refresh, 3-lookup cap, merge, and that it covers listening on other devices and apps.
- Modify: `docs/agents/car-auto-carplay.md` if it describes where the car's Jump back in comes from (`grep -n -i "jump back in" docs/agents/car-auto-carplay.md iosApp/AGENTS.md README.md`), and `iosApp/AGENTS.md` likewise.

- [ ] **Step 1: Update the docs** (write what's true now).
- [ ] **Step 2: Full suites** — `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest :shared:iosSimulatorArm64Test`, Expected: BUILD SUCCESSFUL, no failures.
- [ ] **Step 3: Build iOS** — `xcodebuild -project <worktree>/iosApp/Parachord.xcodeproj -scheme Parachord -destination 'generic/platform=iOS Simulator' build` (absolute path), Expected: `** BUILD SUCCEEDED **`.
- [ ] **Step 4: Commit** — `docs: Jump back in albums from listening history (#1034)`
