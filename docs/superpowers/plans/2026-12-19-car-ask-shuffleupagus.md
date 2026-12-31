# Ask Shuffleupagus from the Car's Search (#996) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A row in the car's search sends the words to Shuffleupagus through #1054's voice request and plays its answer.

**Example:** a driver types "something mellow for a rainy drive" into Android Auto's search. The first row reads `Ask Shuffleupagus: “something mellow for a rainy drive”`, above the usual artist, album and song results. Nothing happens until it's tapped. On a tap, the car shows "Asking Shuffleupagus…" while the current music keeps playing; then the mix Shuffleupagus names (checked against the person's services) replaces the queue and plays. The row doesn't open into anything.

**Architecture:** Shared code owns the row and where it goes, a tap entry point on `CarVoice` with longer limits, and what a tap does while Shuffleupagus answers. Android's `PlaybackService` adds the row to its search results, keeps the music playing through the tap, and supplies play and message callbacks.

**Tech Stack:** Kotlin Multiplatform, coroutines, Koin, Media3.

**Spec:** `docs/superpowers/specs/2026-12-19-car-ask-shuffleupagus-design.md` (revised 2026-12-31). Read it first.

## Global Constraints

- **Worktree:** every gradle command is `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/car-ask && ./gradlew …`, with `-Dorg.gradle.jvmargs="-Xmx6g -XX:MaxMetaspaceSize=1g"`.
- **`commonMain`:** no JVM-only APIs; no `\p{N}` in a regex (use `LETTER_OR_NUMBER_CLASS`). Rethrow `CancellationException`.
- **Backtick test names in `commonTest`:** none of `, . ; : / < > [ ] ( ) \`.
- **Shared changes** also run `:shared:iosSimulatorArm64Test`, separately from the JVM suites.
- **Copy, exact:** row `Ask Shuffleupagus: “<query>”`; section `Shuffleupagus`; `Asking Shuffleupagus…`; `Shuffleupagus couldn’t find that. Try again.`; `Set up an AI provider in Parachord on your phone`. The AI-unavailable message is #1054's `CarMessages.VOICE_AI_UNAVAILABLE`, not a new one.
- **Limits:** `CAR_ASK_AI_WAIT_MS = 30_000L` for the AI's reply, `CAR_ASK_WAIT_MS = 45_000L` for the whole tap. Voice keeps each platform's interpreter limit (Android `CAR_VOICE_AI_WAIT_MS` 8 s, Siri `SIRI_VOICE_AI_WAIT_MS` 2.5 s) and `CAR_VOICE_ANSWER_WAIT_MS` (23 s).
- **One request:** the tap uses the same `CarVoiceIntentInterpreter` instance as voice (so one 30-minute pause), its prompt, `ActiveAiProvider` and `resolveTrackSeeds`. No second AI request, prompt or provider choice.
- **Voice behavior is unchanged** apart from the interpreter taking its limit per call.
- **No provider error text in the car, no credentials in logs.**
- **American English.** Commits end with `Co-Authored-By: AI`.

## Review Focus

1. **Something is playing when the row is tapped, local or streamed:** it keeps playing, with no silent gap (a local file is the hardest case, since an ordinary tap loads a silent track into the same player) (Task 4, `an Ask tap leaves the player alone`).
2. **The driver taps another tile whose tracks load slowly:** the answer must not start first (Task 3, `cancel drops the answer`; Task 4 calls it on every other tap and voice request).
3. **The driver pauses, then the answer arrives:** it's dropped, and "Asking Shuffleupagus…" doesn't stay on screen (Task 3, `a dropped answer clears the message`).
4. **A voice request fails with a quota error, then the driver taps the row:** the tap answers at once with the AI-unavailable message, without asking the provider again (Task 2, `a tap during the pause answers at once`).
5. **Voice requests after the tap's longer limit exists:** voice still uses the interpreter's own limit, so Siri keeps 2.5 s and Android 8 s (Task 2, `voice keeps its own limit`).

## Files

| File | Job |
|---|---|
| `shared/.../car/CarAsk.kt` (new) | The row, its position, `CarAskRunner` |
| `shared/.../car/CarBrowse.kt`, `CarMessages.kt` | The id, section, icon choice, messages |
| `shared/.../car/CarVoiceAiIntent.kt` | Per-call limit and setting skip on `interpret` |
| `shared/.../car/CarVoice.kt` | `ask`, the tap entry point |
| `app/.../playback/PlaybackController.kt`, `ListenAlongManager.kt` | Counting the driver's actions |
| `app/.../playback/PlaybackService.kt`, `di/AndroidModule.kt`, `shared/iosMain/.../IosContainer.kt` | Search results, the tap, wiring |

---

### Task 1: The row and where it goes

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/car/CarAsk.kt`
- Modify: `CarBrowse.kt` (`CarIds`, `CarGroups`, `isBrowseTreeId`, `CarArt`, `carPlaceholderArt`), `CarMessages.kt`
- Modify: `app/.../playback/MediaItemMapping.kt` (`carArtDrawable`), `iosApp/Parachord/CarPlay/CarArtwork.swift` (the `carPlaceholderArt` switch)
- Create: `app/src/main/res/drawable/ic_car_art_sparkles.xml`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/car/CarAskTest.kt`

**Interfaces — Produces:**
- `CarIds.ask(query: String): String`, `CarIds.askQueryOrNull(id: String): String?`
- `CarGroups.SHUFFLEUPAGUS = "Shuffleupagus"`, `CarArt.SPARKLES`
- `CarMessages.ASK_WORKING`, `ASK_NOT_FOUND`, `ASK_NO_PROVIDER`
- `fun carAskRow(query: String, providerReady: Boolean): CarItem?`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun `the id carries the words`() {
    val q = "songs: like \"Creep\" 100% / мир"
    assertEquals(q, CarIds.askQueryOrNull(CarIds.ask(q)))
    assertNull(CarIds.askQueryOrNull(CarIds.artistNamed("Ask")))
}
@Test fun `the row is a playable action in its own section`() {
    val row = carAskRow("  rainy drive ", providerReady = true)!!
    assertEquals("Ask Shuffleupagus: “rainy drive”", row.title)
    assertEquals(CarIds.ask("rainy drive"), row.id)
    assertTrue(row.isPlayable); assertFalse(row.isBrowsable)
    assertEquals(CarItemKind.ACTION, row.kind)
    assertEquals(CarGroups.SHUFFLEUPAGUS, row.group)
    assertEquals(CarArt.SPARKLES, carPlaceholderArt(row))
}
@Test fun `no row without a provider or without words`() {
    assertNull(carAskRow("jazz", providerReady = false))
    assertNull(carAskRow("  ", providerReady = true))
}
```

Also add to `CarBrowseTest`: `isBrowseTreeId(CarIds.ask("jazz"))` is true.

- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*CarAskTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.** The drawable copies `ic_car_art_radio.xml`'s frame with the three `AppIcon.Sparkles` paths from `DesktopIcons.kt`. Swift: `case .sparkles: name = "sparkles"`.
- [ ] **Step 4:** Run the same test, then `*CarBrowseTest*`. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(car): the Ask Shuffleupagus search row (#996)`

---

### Task 2: A tap entry point on #1054's request

**Files:**
- Modify: `shared/.../car/CarVoiceAiIntent.kt`, `shared/.../car/CarVoice.kt`, `app/.../di/AndroidModule.kt` and `shared/iosMain/.../ios/IosContainer.kt` (the `interpretIntent` wiring only)
- Test: `shared/src/commonTest/.../car/CarVoiceAskTest.kt` (new), additions to `CarVoiceAiIntentTest`; `CarVoiceTest` and `CarVoiceMatchTest` must pass unchanged apart from their fake interpreter's new parameters

**Interfaces — Produces:**

```kotlin
const val CAR_ASK_AI_WAIT_MS = 30_000L
const val CAR_ASK_WAIT_MS = 45_000L

// CarVoiceIntentInterpreter
suspend fun interpret(
    input: CarVoiceIntentInput,
    timeoutMs: Long? = null,              // null: the constructor's (voice); the tap passes CAR_ASK_AI_WAIT_MS
    ignoreSetting: Boolean = false,       // true only for a tap
): CarVoiceIntentOutcome

// CarVoice
suspend fun ask(words: String, currentTrack: Track? = null): CarVoiceAnswer
```

`CarVoice`'s `interpretIntent` parameter becomes `suspend (CarVoiceIntentInput, Long?, Boolean) -> CarVoiceIntentOutcome`; voice passes `null, false`; both wirings keep passing `interpreter::interpret`.

- [ ] **Step 1: Write the failing tests** with a fake interpreter lambda that records its limit and flag, under `runTest` virtual time.

`CarVoiceAskTest`:
- `a tap always asks the AI`: `ask("radiohead")` calls the interpreter once, though `shouldAskUpFront` is false for those words, and no deterministic search lambda runs.
- `a tap uses the tap limits`: the recorded limit is `CAR_ASK_AI_WAIT_MS` and the flag is true; an interpreter answering at 29 000 ms still plays.
- `voice keeps its own limit`: `answer(...)` and `match(...)` record a null limit and the flag false.
- `a tap that runs out of time is not found`: nothing answered by 45 000 ms gives `NotFound` (not `NotReady`).
- `a tap the AI cannot answer`: `Unavailable` gives `AiUnavailable`, with no search.
- `nothing found is not found`: `NoMatch`, and a tracks answer whose seeds `findRequestedTrack` all misses, give `NotFound`; a match's `fallback` is not played.
- `a tap plays the AI's answer`: a tracks answer plays the found tracks in the AI's order; an album answer plays the album.

`CarVoiceAiIntentTest`:
- `ignoreSetting asks even with voice turned off`
- `a per-call limit overrides the constructor's`
- `no per-call limit keeps the constructor's`: an interpreter built with 2 500 ms gives up at 2 500 ms when called with `timeoutMs = null`
- `a tap during the pause answers at once`: after a 429 on one call, the next call with `ignoreSetting = true` returns `Unavailable` without calling the provider.

- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*CarVoiceAskTest*' --tests '*CarVoiceAiIntentTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.** `ask` builds `CarVoiceRequest.Words(words, CarVoiceHints(rawUtterance = words))`, goes straight to `askAi` with the tap's limit and flag (pass them in rather than reading `answerWaitMs`), plays a match through the existing `play(match.copy(fallback = null))`, and wraps it all in `withTimeoutOrNull(CAR_ASK_WAIT_MS) ?: CarVoiceAnswer.NotFound`. It never calls `findDeterministic`. Handle `NotReadyException` as `answer` does.
- [ ] **Step 4:** Run the tests above plus `*CarVoiceTest*` and `*CarVoiceMatchTest*`. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(car): a tap entry point on Shuffleupagus voice requests (#996)`

---

### Task 3: What a tap does while Shuffleupagus answers

**Files:** Modify `shared/.../car/CarAsk.kt`. Test: `shared/src/commonTest/.../car/CarAskRunnerTest.kt`

**Interfaces — Consumes:** `CarVoice.ask`, `CarVoiceAnswer`, `CarMessages.ASK_*`, `CarMessages.VOICE_AI_UNAVAILABLE`. **Produces:**

```kotlin
/** One car ask at a time. Used from one thread (Android: main). */
class CarAskRunner(
    private val scope: CoroutineScope,
    private val providerReady: suspend () -> Boolean,
    private val ask: suspend (String) -> CarVoiceAnswer,
    /** Counts what the driver does; a change while asking drops the answer. */
    private val userActions: () -> Int,
    private val play: suspend (CarPlayRequest) -> Unit,
    /** A message to show; null takes "Asking Shuffleupagus…" down. */
    private val say: (String?) -> Unit,
) {
    fun ask(query: String)
    fun cancel()
}
```

- [ ] **Step 1: Write the failing tests**
- `it says asking then plays the answer`: messages `[ASK_WORKING]`, then `play` gets the answer's request unchanged.
- `each failure says its message`: `NotFound` and `NotReady` say `ASK_NOT_FOUND`; `AiUnavailable` says `VOICE_AI_UNAVAILABLE`; `providerReady` false says `ASK_NO_PROVIDER` and never calls `ask`.
- `the same words while asking are ignored`: `ask` runs once. After it finishes, asking again asks again.
- `other words replace the first ask`: only the second plays.
- `a driver action while asking drops the answer`: nothing plays, no failure message.
- `a dropped answer clears the message`: last `say` is null, for a driver action and for `cancel()`.
- `cancel drops the answer`
- `an ask that throws says not found`
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*CarAskRunnerTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.** Read `userActions()` at `ask` and compare right before `play`.
- [ ] **Step 4:** Run it again, expected PASS. Then `./gradlew :shared:testDebugUnitTest`, then `./gradlew :shared:iosSimulatorArm64Test`. Expected: no failures.
- [ ] **Step 5:** Commit: `feat(car): one Shuffleupagus ask at a time, dropping a late one (#996)`

---

### Task 4: Android

**Files:**
- Modify: `PlaybackController.kt`, `ListenAlongManager.kt`, `PlaybackService.kt`, `LoadOnPlay.kt` (comment only), `di/AndroidModule.kt`
- Modify: `docs/agents/car-auto-carplay.md`, `docs/agents/ai-and-dj-chat.md`
- Test: `app/src/test/.../playback/PlaybackControllerUserActionCountTest.kt` (on `PlaybackControllerFixture`), `CarAskTapTest.kt`; `KoinModuleVerifyTest`

**Interfaces — Produces:**
- `PlaybackController.userActionCount: Int` (private set): +1 wherever `onUserAction` is told of an action, and in `addToQueue`, `insertNext`, `moveInQueue`, `removeFromQueue`, `clearQueue`.
- `PlaybackController.asListenAlong(block: () -> Unit)`: actions inside it aren't counted. `ListenAlongManager`'s host wraps `play`, `restoreQueue`, `clearQueue` and `stopAndClear` in it.
- `internal fun <T> withAskRow(ask: T?, rest: List<T>): List<T>`

- [ ] **Step 1: Write the failing tests**

`PlaybackControllerUserActionCountTest`:
- `play pause skip and previous count`
- `a queue edit counts`
- `a track ending and the next one starting does not count` (`skipNextInternal(AdvanceTrigger.TRACK_ENDED)`)
- `a Listen Along play is not a driver action`

`CarAskTapTest` (Robolectric, the real `ExternalPlaybackForwardingPlayer` over a mock `ExoPlayer`, as `ForwardingPlayerLoadOnPlayTest` does):
- `an Ask tap leaves the player alone`: after arming with `voiceEchoArming(MISS, mediaFollowsWithPlay = true, isPlaying = true)`, `setMediaItems`, `prepare` and `play` never reach the delegate.
- `the Ask row goes first`: `withAskRow`, and no row leaves the list as it was.
- `a newer search replaces an older one`: a slow search for "ra" finishing after "radiohead" leaves the cached row asking about "radiohead".

- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest --tests '*UserActionCount*' --tests '*CarAskTap*'`. Expected: compile failure.
- [ ] **Step 3: Implement.**
  - **Wiring:** the service makes the `CarAskRunner` with `serviceScope`, `providerReady = activeAiProvider::hasConfiguredProvider`, and `ask = { carVoice.ask(it, currentTrack) }`.
  - **Search:** `onSearch` cancels the search before it (keep its `Job`), works out `providerReady` beside its lookups, a failure counting as not ready, and caches the row with the results. The `catch` path keeps the row. `count` includes it. `onGetSearchResult` pages over `withAskRow(...)`.
  - **Tap:** in `onSetMediaItems` and `onAddMediaItems`, before the browse-tree branch, `CarIds.askQueryOrNull(firstId)`: arm the echo as a voice miss does (`mediaFollowsWithPlay` true for set, false for add), call `carAsk.ask(query)`, answer `voiceUnchangedAnswer(...)` for set and an empty list for add. No `notePlayRequested()` here: the ask may fail.
  - **Play:** `notePlayRequested()`, `awaitConnected()`, then `playCarRequest(request)`.
  - **Message:** the browse tap's `CarTap.Say` code, pulled into one `sayInCar(text)` that both use. It keeps the last `Toast` and cancels it before showing a new one, and on null. Null clears `playbackError` only if it's still `ASK_WORKING`.
  - **Dropping:** `carAsk.cancel()` at the start of every other browse tap and voice request.
- [ ] **Step 4:** Run the tests above and `*KoinModuleVerifyTest*`. Expected: PASS.
- [ ] **Step 5: Docs.** The car guide: the row, its position, the tap, its limits, the messages, and that it shares voice's request and pause but not voice's setting. The AI guide: the tap as a second caller of `CarVoiceIntentInterpreter`, with its per-call limit.
- [ ] **Step 6:** Run `./gradlew :app:testDebugUnitTest :app:assembleDebug`, expected no failures, then the iOS simulator build (`iosApp/AGENTS.md`) for the Swift icon case and the `interpretIntent` wiring.
- [ ] **Step 7:** Commit: `feat(car): ask Shuffleupagus from the car's search (#996)`

---

### Task 5: Try it in a car

No new files unless a check fails. Use the Android Auto and Android Automotive emulators already on this Mac. The person types any API key themselves.

- [ ] **Step 1: The row.** Search "radiohead" and "something mellow for a rainy drive" (row first both times), type a search letter by letter (the row ends with the full words), and with no provider set up (no row).
- [ ] **Step 2: With music playing,** local and external. Tap the row: the music carries on, then the answer takes over. Record the seconds from tap to sound, three times.
- [ ] **Step 3: With nothing playing,** Parachord not on screen. If "Asking Shuffleupagus…" looks like an error, show only the toast for it and keep the error text for failures. If playback is refused after the wait, hold the foreground from the tap through the service's existing hold, released when the answer is dropped or fails.
- [ ] **Step 4: Dropping.** Pause while it asks, and tap another tile while it asks: nothing starts, and no message is left behind.
- [ ] **Step 5: Messages during the pause.** With the provider paused after a quota error, tap the row: the error replaces "Asking Shuffleupagus…" at once.
- [ ] **Step 6:** Any change here gets a test where one can catch it. Rerun `:app:testDebugUnitTest`, write the measured times and the outcome of step 3 into the spec's "To check while building" section, and commit.
