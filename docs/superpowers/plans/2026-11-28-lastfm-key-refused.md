# Last.fm refused key + failed-scrobble queue Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A refused Last.fm key is reported as "Last.fm unavailable" instead of an empty answer, failed scrobbles on every service are queued and sent later, and the person is told once, on both apps (#718).

**Architecture:** One pure classifier and one status holder in `shared/commonMain`. `LastFmClient` applies them to every Last.fm reply (never Libre.fm's). A shared persisted queue in `ScrobbleManager` holds failed scrobbles for every scrobbler. Each app only draws the status: a line in its Last.fm settings section and one snackbar per session.

**Tech Stack:** Kotlin Multiplatform (Ktor, kotlinx.serialization, KvStore), Jetpack Compose (Android), SwiftUI (iOS).

**Spec:** `docs/superpowers/specs/2026-11-28-lastfm-key-refused-design.md`

## Global Constraints

- All logic in `shared/commonMain`. `app/` and `iosApp/` only draw `LastFmStatus` and call the shared retry after sign-in.
- Error codes: `29` rate-limited (also HTTP 429); `10`, `26` key refused; `9` session invalid; `6`, `17` are answers (unchanged handling); any other `error` or non-2xx is a failure.
- Session invalid needs 3 consecutive `9`s on signed calls (desktop's `AUTH_ERROR_THRESHOLD`); a signed call that works resets the count; a new sign-in clears it.
- Queue rules (desktop `scrobbler-loader.js`): KvStore key `scrobble_failed_queue`; max 500 items, oldest dropped; an item older than 14 days is dropped; dropped after 10 attempts; a sign-in rejection or a refused key holds the item without counting an attempt and stops that scrobbler's pass; a scrobbler that isn't enabled keeps its items.
- Retry triggers: `ScrobbleManager.startObserving()`, after a scrobble to that scrobbler succeeds, and after signing in to it (Android `OAuthManager.handleLastFmCallback` / Libre.fm and ListenBrainz connects; iOS `IosContainer.connectLastFm` and the other connects).
- Libre.fm uses `LastFmClient` with its own `apiUrl`: its replies never change `LastFmStatus`.
- Copy, exact (`LastFmCopy`):
  - `KEY_REFUSED`: "Last.fm turned down Parachord’s API key, so Last.fm is unavailable for now. Your scrobbles are saved and will be sent once it works again."
  - `SESSION_INVALID`: "Last.fm signed you out. Sign in again to keep scrobbling. Your scrobbles are saved."
- Never log an API key, session key, `api_sig` or a request body.
- Any change touching `commonMain` runs `./gradlew :shared:testDebugUnitTest` and `./gradlew :shared:iosSimulatorArm64Test`. Test names: no `,` `.` `;` `:` `/` `<` `>` `[` `]` `(` `)` `\` inside backtick names.
- `KoinModuleVerifyTest` must stay green: bind new classes with explicit `single { … }`, never `singleOf` on a class with defaulted constructor params.

## Review Focus

1. **A Libre.fm reply carrying error 10** must not mark Last.fm's key refused (Task 2 test).
2. **A scrobble that fails with a network exception** (no Last.fm reply at all) must be queued, the same as a refused one (Task 4 test).
3. **Two retry passes started together** (startup plus a success) must not send one item twice (Task 4 test: concurrent `retry` calls, one send per item).
4. **`artist.getsimilar` answering error 6** must still be "nothing found", not unavailable, because Spinoff's fallback depends on it (Task 2 test).
5. **A queue blob that won't decode** (old shape, corrupt) is treated as empty and overwritten on the next write, never a crash (Task 4 test).

---

### Task 1: Classifier, status holder, exceptions, copy

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/api/LastFmReply.kt`
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/api/LastFmStatus.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/api/LastFmReplyTest.kt`, `LastFmStatusTest.kt`

**Interfaces:**
- Produces:
  - `enum class LastFmReplyClass { OK, RATE_LIMITED, KEY_REFUSED, SESSION_INVALID, FAILED }`
  - `fun classifyLastFmReply(status: Int, body: String?): LastFmReplyClass`: OK for 2xx with no `error`, or `error` 6 or 17.
  - `class LastFmUnavailableException : Exception` (message = `LastFmCopy.KEY_REFUSED`), `class LastFmSessionInvalidException : Exception`, `class LastFmRequestFailedException(val status: Int, val code: Int?) : Exception`
  - `class LastFmStatus(nowMs: () -> Long = ::currentTimeMillis)` with `val keyRefused: StateFlow<Boolean>`, `val sessionInvalid: StateFlow<Boolean>`, `fun record(reply: LastFmReplyClass, signed: Boolean)`, `fun signedIn()`, `fun takeNotice(): String?` (returns the copy for the current state the first time that state is entered this session, else null).
  - `object LastFmCopy { const val KEY_REFUSED; const val SESSION_INVALID }`

- [ ] **Step 1: Write failing tests**
  - `classifyLastFmReply`: `(200, {"error":10})` → KEY_REFUSED; `26` → KEY_REFUSED; `29` → RATE_LIMITED; `(429, null)` → RATE_LIMITED; `9` → SESSION_INVALID; `6` → OK; `17` (403 body) → OK; `(200, {"artist":{}})` → OK; `(500, "<html>")` → FAILED; `(200, {"error":8})` → FAILED; `(200, "not json")` → OK only when status is 2xx and no `"error"` key parses (decide: unparseable 2xx → OK, let the decoder fail as today).
  - `LastFmStatus`: KEY_REFUSED sets `keyRefused`; next OK clears it; two SESSION_INVALID signed then one OK leaves `sessionInvalid` false; three signed in a row sets it; SESSION_INVALID on an unsigned read never counts; `signedIn()` clears it; `takeNotice()` returns `KEY_REFUSED` once, null on the second call while still refused, and again after a clear and a new refusal.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests '*LastFmReplyTest' --tests '*LastFmStatusTest'` → FAIL (unresolved).
- [ ] **Step 3: Implement** the two files. Parse `error` with `Json.parseToJsonElement` as `isLastFmHiddenListening` does.
- [ ] **Step 4: Run** the same command → PASS.
- [ ] **Step 5: Commit** `Last.fm: classify every reply, hold the key and session status (#718)`.

### Task 2: Apply the classifier in `LastFmClient`

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/api/LastFmClient.kt` (`guardedGet`, `postSigned`, `updateNowPlaying`, `scrobble`, `loveTrack`, constructor)
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/di/SharedModule.kt` (line ~81), `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosContainer.kt` (`lastFmClient`, ~l.2082)
- Modify callers of `updateNowPlaying` / `scrobble` / `loveTrack` return values: `LastFmScrobbler.kt`, `LibreFmScrobbler.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/api/LastFmClientRefusalTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces: `class LastFmClient(httpClient: HttpClient, status: LastFmStatus = LastFmStatus())`; `val status: LastFmStatus`. GETs throw `LastFmUnavailableException` (10/26), `LastFmRateLimitedException` (29, after arming the gate as a 429 does), `LastFmRequestFailedException` (FAILED). `updateNowPlaying`, `scrobble` and `loveTrack` return `Unit` and throw the same, plus `LastFmSessionInvalidException` for 9. Status is recorded only when the request URL is `BASE_URL`.

- [ ] **Step 1: Write failing tests** (MockEngine, as `LastFmClientParamsTest`):
  - `getSimilarTracks` answered `{"error":10}` throws `LastFmUnavailableException` and `status.keyRefused` is true; the next answered 200 clears it.
  - `getSimilarArtists` answered `{"error":6,...}` returns the decoded response with `error == 6` (Review Focus 4).
  - `{"error":29}` on 200 throws `LastFmRateLimitedException`, and an immediate second call throws it without a request (gate armed).
  - `scrobble(..., apiUrl = "https://libre.fm/2.0/")` answered `{"error":10}` throws but leaves `status.keyRefused` false (Review Focus 1).
  - `scrobble` answered `{"error":9}` three times sets `status.sessionInvalid`.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests '*LastFmClientRefusalTest'` → FAIL.
- [ ] **Step 3: Implement.** In `guardedGet`, after `gate.handleResponse`, read the body once, classify, record (unsigned), throw per class, then run `inspect` and decode for OK. `postSigned` does the same (signed) and returns Unit. For 29 on a 200, arm the gate through `handleResponse(response, isRateLimited = { true })` before throwing. Wire one `LastFmStatus` instance: SharedModule `single { LastFmStatus() }` and `single { LastFmClient(get(), get()) }`; iOS `val lastFmStatus by lazy { LastFmStatus() }` passed into `lastFmClient`. Update the two scrobblers to the Unit return (no `ok` checks; their throws now propagate).
- [ ] **Step 4: Run** the test, then `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest` → PASS (fix any test that relied on the Boolean return).
- [ ] **Step 5: Commit** `Last.fm: a refused key throws, never an empty answer (#718)`.

### Task 3: Scrobblers report failure

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/scrobbler/{Scrobbler,ListenBrainzScrobbler,LastFmScrobbler,LibreFmScrobbler}.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/scrobbler/ScrobblerFailureTest.kt`

**Interfaces:**
- Produces: in `Scrobbler.kt`, `class ScrobbleSubmitException(val holds: Boolean, message: String, cause: Throwable? = null) : Exception`. `submitScrobble` throws it when the service didn't take the listen: `holds = true` for a rejected sign-in (ListenBrainz 401; Last.fm/Libre.fm `LastFmSessionInvalidException`) or a refused key (`LastFmUnavailableException`); `holds = false` for anything else (network, 5xx, `false` from `submitListens`). A scrobbler with no credentials still returns silently.

- [ ] **Step 1: Write failing tests**: each scrobbler with a client answering failure throws `ScrobbleSubmitException` with the right `holds`; a network exception from the engine gives `holds = false`; no credentials returns without throwing.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests '*ScrobblerFailureTest'` → FAIL.
- [ ] **Step 3: Implement.** For ListenBrainz, check how `submitListens` reports a 401 (read it); if it only returns Boolean, add a status-carrying variant rather than guessing.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `Scrobblers: say when a listen didn't go through (#718)`.

### Task 4: The failed-scrobble queue

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/scrobbler/FailedScrobbleQueue.kt`
- Modify: `ScrobbleManager.kt` (`dispatchScrobble`, `startObserving`, a public `retryQueued(scrobblerId: String? = null)`), `app/.../di/AndroidModule.kt` (~l.479), `IosContainer.kt` (~l.3287)
- Modify: sign-in completions: `app/.../auth/OAuthManager.kt#handleLastFmCallback`, the Android Libre.fm and ListenBrainz connect paths in `SettingsViewModel`, `IosContainer.connectLastFm` and the iOS Libre.fm / ListenBrainz connects. Each calls `scrobbleManager.retryQueued(id)` after a successful save; `connectLastFm` / `handleLastFmCallback` also call `lastFmClient.status.signedIn()`.
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/scrobbler/FailedScrobbleQueueTest.kt`

**Interfaces:**
- Produces:
  - `@Serializable data class QueuedScrobble(scrobblerId: String, title: String, artist: String, album: String?, durationMs: Long?, recordingMbid: String?, releaseMbid: String?, artistMbids: List<String>, isrc: String?, timestamp: Long, error: String?, attempts: Int, queuedAt: Long)` (the track's identity only, never the whole track).
  - `class FailedScrobbleQueue(load: suspend () -> String?, save: suspend (String) -> Unit, nowMs: () -> Long = ::currentTimeMillis)` with `suspend fun add(scrobblerId: String, track: Track, timestamp: Long, durationMs: Long?, error: String?)`, `suspend fun retry(scrobblers: Map<String, Scrobbler>, only: String? = null): Int` (sent count), `suspend fun count(scrobblerId: String? = null): Int`. One `Mutex` around every read-change-write.
  - `ScrobbleManager(…, failedQueue: FailedScrobbleQueue? = null)`; `fun retryQueued(scrobblerId: String? = null)` launches on its scope.

- [ ] **Step 1: Write failing tests** (fake scrobbler, in-memory load/save, injected clock):
  - add then retry sends the item once and empties the queue;
  - the 501st add drops the oldest;
  - an item queued 14 days ago is dropped without sending;
  - an item failing with `holds = false` 10 times is dropped; with `holds = true` it's kept with `attempts` unchanged and the rest of that scrobbler's items aren't tried in that pass;
  - a scrobbler whose `isEnabled()` is false keeps its items;
  - `retry(only = "lastfm")` leaves ListenBrainz's items untouched;
  - two `retry` calls launched together send each item exactly once (Review Focus 3);
  - load returning `"garbage"` is an empty queue and the next `add` saves a valid list (Review Focus 5);
  - `ScrobbleManager`: a scrobbler throwing a plain `IOException` from `submitScrobble` gets its listen queued (Review Focus 2); a successful submit to X runs `retry(only = X)` when X has items; the retry pass's own sends don't start another pass.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests '*FailedScrobbleQueueTest'` → FAIL.
- [ ] **Step 3: Implement.** Retry submits with the stored timestamp and `durationMs`, rebuilding a minimal `Track` from the stored fields. Wire load/save to `KvStore` key `scrobble_failed_queue` on both platforms (pass `failedQueue` explicitly in both `ScrobbleManager(...)` constructions).
- [ ] **Step 4: Run** the test, then `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest :shared:iosSimulatorArm64Test` → PASS (includes `KoinModuleVerifyTest`).
- [ ] **Step 5: Commit** `Scrobbling: queue a failed listen and send it later, on every service (#718)`.

### Task 4b: ListenBrainz sign-in rejection notice

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/scrobbler/ScrobblerSignInNotices.kt`
- Modify: `ListenBrainzScrobbler.kt`, `ScrobbleManager.kt` or the queue (whichever sees the result), the ListenBrainz token-save paths on both apps (Android `SettingsViewModel`, iOS `IosContainer`), `SharedModule.kt` / `AndroidModule.kt` / `IosContainer.kt` wiring
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/scrobbler/ScrobblerSignInNoticesTest.kt`

**Interfaces:**
- Consumes: Task 3's `ScrobbleSubmitException(holds = true)` from ListenBrainz on a 401.
- Produces: `class ScrobblerSignInNotices` with `val rejected: StateFlow<Set<String>>` (scrobbler ids whose sign-in the service turned down), `fun markRejected(scrobblerId: String)`, `fun clear(scrobblerId: String)`, `fun takeNotice(scrobblerId: String): String?` (the copy the first time per id per session, else null). `object ScrobblerSignInCopy { fun signedOut(displayName: String): String }` = "<Name> signed you out. Sign in again to keep scrobbling. Your scrobbles are saved." (ListenBrainz: "ListenBrainz signed you out. Sign in again to keep scrobbling. Your scrobbles are saved.").
- Used only for ListenBrainz here; Last.fm keeps `LastFmStatus.sessionInvalid` (three 9s rule).

- [ ] **Step 1: Write failing tests**: a ListenBrainz 401 on submit marks `listenbrainz` rejected; a later successful submit clears it; saving a new token clears it; `takeNotice("listenbrainz")` returns the copy once per session (null after a clear and a second rejection, the same ruling as Task 1); the exact copy.
- [ ] **Step 2: Run** the test → FAIL.
- [ ] **Step 3: Implement** and wire one instance per platform (explicit `single { … }`).
- [ ] **Step 4: Run** `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest :shared:iosSimulatorArm64Test` → PASS.
- [ ] **Step 5: Commit** `ListenBrainz: say when it turned down the sign-in (#718)`.

### Task 5: Callers treat "unavailable" as a failure, never as empty

**Files (audit each; change only where needed):** `shared/.../repository/{FriendsRepository,FreshDropsRepository,ConcertArtistSeed,HistoryRepository,ChartsRepository}.kt`, `shared/.../playback/{SpinoffSeed,SpinoffPool}.kt`, `shared/.../metadata/LastFmProvider.kt`, `app/.../data/repository/ChartsRepository.kt`, `app/.../playback/PlaybackController.kt`, `IosContainer.kt` (its direct `lastFmClient` calls).

**Interfaces:**
- Consumes: Task 2's exceptions.

- [ ] **Step 1: Audit.** For each call site, check what a thrown `LastFmUnavailableException` / `LastFmRequestFailedException` becomes. Correct: it reaches an existing failure path (keep the last answer, `ResolveReport.failed`, `ArtistImageChain` "didn't answer", Spinoff's "Failed to fetch similar tracks", `ListenAlongPoll.Failed`). Wrong: it's caught and turned into an empty list that is cached or saved (a miss TTL, `TopListsCache` write, `cacheWrite`). Record the verdict per file in the task report.
- [ ] **Step 2: Write a failing test for each wrong one** asserting nothing is written to its cache when the client throws `LastFmUnavailableException`. `FriendsRepository.refreshAllActivity`: a refused key stops the cycle's remaining Last.fm calls, as `LastFmRateLimitedException` does (test: one request, then none for the rest of the friends).
- [ ] **Step 3: Fix** each wrong site so the exception reaches its failure path.
- [ ] **Step 4: Run** `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest` → PASS.
- [ ] **Step 5: Commit** `Last.fm: an unavailable answer keeps what was shown (#718)`.

### Task 6: Android: say it

**Files:**
- Modify: `app/.../ui/screens/settings/SettingsScreen.kt` (`LastFmConfig`, ~l.2604), `SettingsViewModel.kt`
- Modify: `app/.../ui/MainViewModel.kt` (once-per-session snackbar through the app's existing notice path, `PlaybackController.showNotice(PlaybackNotice(LastFmCopy.KEY_REFUSED))` or the snackbar MainViewModel already uses)

**Interfaces:**
- Consumes: `LastFmClient.status` (inject `LastFmStatus` from Koin).

- [ ] **Step 1:** `SettingsViewModel` exposes `lastFmKeyRefused` and `lastFmSessionInvalid` from `LastFmStatus`. `LastFmConfig` shows `LastFmCopy.KEY_REFUSED` in the warning colour token while refused, and `LastFmCopy.SESSION_INVALID` with the existing Connect button while invalid.
- [ ] **Step 2:** `MainViewModel` collects `keyRefused` and `sessionInvalid`; on each `true`, calls `status.takeNotice()` and shows it when non-null, persistent until dismissed, with an "Open Last.fm" action opening the Last.fm plug-in settings (desktop parachord#1696). It also collects `ScrobblerSignInNotices.rejected` and shows `takeNotice("listenbrainz")` the same way with "Open ListenBrainz". The ListenBrainz settings section shows the copy while rejected.
- [ ] **Step 3: Run** `./gradlew :app:testDebugUnitTest` and `./gradlew installDebug`; on the device, check the settings section draws with no status (nothing new shows).
- [ ] **Step 4: Commit** `Android: say when Last.fm is unavailable (#718)`.

### Task 7: iOS: say it

**Files:**
- Modify: `shared/src/iosMain/.../ios/IosContainer.kt` (expose `watchLastFmStatus(onChange: (keyRefused: Boolean, sessionInvalid: Boolean) -> Unit)` with a FlowWatcher, and `takeLastFmNotice(): String?`)
- Modify: `iosApp/Parachord/SettingsView.swift` (`lastFmSection`, ~l.1385), the root notice path that `RootView` / the coordinator already uses for notices

- [ ] **Step 1:** `SettingsViewModel` (Swift) watches the status; `lastFmSection` shows the same two lines as Android in `PC`'s warning colour.
- [ ] **Step 2:** The root watches it too and shows `takeLastFmNotice()` through the existing notice, persistent until dismissed, with an "Open Last.fm" action (desktop parachord#1696). Same for ListenBrainz through `ScrobblerSignInNotices` ("Open ListenBrainz"), and its settings section shows the copy while rejected.
- [ ] **Step 3: Build** for the simulator (the iOS build command in `iosApp/AGENTS.md`) → succeeds; open Settings › Plug-Ins › Last.fm, nothing new shows.
- [ ] **Step 4: Commit** `iOS: say when Last.fm is unavailable (#718)`.

### Task 8: Docs

**Files:** `CLAUDE.md` (Scrobbling section: the classifier, `LastFmStatus`, the queue rules and retry triggers), `iosApp/AGENTS.md` (the settings line and notice), `RELEASE_NOTES.md` only if this branch already carries it (it doesn't; skip).

- [ ] **Step 1:** Run `grep -rn -i "last.fm\|scrobble" --include='*.md' CLAUDE.md iosApp/AGENTS.md README.md` and fix every line that now describes old behaviour (e.g. any claim that a failed scrobble is dropped).
- [ ] **Step 2: Commit** `Docs: Last.fm refusals and the scrobble queue (#718)`.
