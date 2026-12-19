# Ask Shuffleupagus from the Car's Search (#996) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A row in the car's search sends the words to the person's AI provider and plays the 10-track mix it names.

**Architecture:** Shared code owns the row and where it goes, the one-off AI request, and what a tap does while the mix is built. Android's `PlaybackService` adds the row to its search results, keeps the music playing through the tap, and supplies play and message callbacks.

**Tech Stack:** Kotlin Multiplatform, coroutines, Koin, Media3.

**Spec:** `docs/superpowers/specs/2026-12-19-car-ask-shuffleupagus-design.md`. Read it first.

## Global Constraints

- **Worktree:** every gradle command is `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/car-ask && ./gradlew …`.
- **`commonMain`:** no JVM-only APIs; no `\p{N}` in a regex (use `LETTER_OR_NUMBER_CLASS`). Rethrow `CancellationException`.
- **Backtick test names in `commonTest`:** none of `, . ; : / < > [ ] ( ) \`.
- **Shared changes** also run `:shared:iosSimulatorArm64Test`.
- **Copy, exact:** row `Ask Shuffleupagus: “<query>”`; section `Shuffleupagus`; `Building your mix…`; `Couldn’t build a mix. Try again.`; `Set up an AI provider in Parachord on your phone`.
- **Limits:** 45 s for the whole mix; 3 track lookups at a time.
- **The AI only names tracks.** `queue_add` is the only tool offered, and its call is read, never run. Nothing is saved to the chat history.
- **Voice (`CarVoice`, `carVoicePlan`) is unchanged.**
- **No provider error text in the car, no credentials in logs:** log through `AiProviderErrors.redactSecrets`.
- **American English.** Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **A local file is playing when the row is tapped:** it keeps playing, with no silent gap (Task 4, `an Ask tap leaves the player alone`).
2. **The driver taps another tile whose tracks load slowly:** the mix must not start first (Task 3, `cancel drops the mix`; Task 4 calls it on every other tap and voice request).
3. **The driver pauses, then the mix arrives:** it's dropped, and "Building your mix…" doesn't stay on screen (Task 3, `a dropped mix clears the message`).
4. **Listen Along moves to the friend's next track while the mix is built:** that isn't the driver's doing, so the mix still plays (Task 4, `a Listen Along play is not a driver action`).
5. **The AI names the same track twice, or only tracks no service has:** repeats are dropped; no tracks at all is a failure with a message (Task 2).

## Files

| File | Job |
|---|---|
| `shared/.../car/CarAsk.kt` (new) | The row, its position, `CarMixRunner` |
| `shared/.../car/CarBrowse.kt`, `CarMessages.kt` | The id, section, icon choice, messages |
| `shared/.../ai/AiProviderChoice.kt` (new) | Which provider answers |
| `shared/.../ai/MixRequest.kt` (new) | Words in, tracks out |
| `shared/.../ai/ChatContextProvider.kt` | Shared prompt lines and mix context |
| `app/.../playback/PlaybackController.kt`, `ListenAlongManager.kt` | Counting the driver's actions |
| `app/.../playback/PlaybackService.kt`, `di/AndroidModule.kt` | Search results, the tap, wiring |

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
- `CarMessages.MIX_BUILDING`, `MIX_FAILED`, `MIX_NO_PROVIDER`
- `fun carAskRow(query: String, providerReady: Boolean): CarItem?`
- `fun carAskGoesFirst(query: String, results: List<String>): Boolean` (each result is its title, artist and album joined by spaces)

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
@Test fun `it goes last when a result covers every word`() {
    assertFalse(carAskGoesFirst("radiohead", listOf("Creep Radiohead Pablo Honey")))
    assertFalse(carAskGoesFirst("mazzy star among my swan", listOf("Disappear Mazzy Star Among My Swan")))
    assertFalse(carAskGoesFirst("BEYONCÉ!", listOf("Halo Beyonce")))
    assertFalse(carAskGoesFirst("radioh", listOf("Creep Radiohead")))   // still typing
}
@Test fun `it goes first when nothing does`() {
    assertTrue(carAskGoesFirst("something like radiohead", listOf("Creep Radiohead Pablo Honey")))
    assertTrue(carAskGoesFirst("rainy drive", listOf("Rainy Days", "Drive The Cars")))  // words split over two results
    assertTrue(carAskGoesFirst("air play", listOf("Airplane Player")))   // only the last word may be unfinished
    assertTrue(carAskGoesFirst("rainy drive", emptyList()))
}
```

Also add to `CarBrowseTest`: `isBrowseTreeId(CarIds.ask("jazz"))` is true.

- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*CarAskTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.** Reuse `SearchRanking`'s folding: make `asWords` `internal` and compare whole words from it. The drawable copies `ic_car_art_radio.xml`'s frame with the three `AppIcon.Sparkles` paths from `DesktopIcons.kt`. Swift: `case .sparkles: name = "sparkles"`.
- [ ] **Step 4:** Run the same test, then `*CarBrowseTest*`. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(car): the Ask Shuffleupagus search row (#996)`

---

### Task 2: The one-off mix request

**Files:**
- Create: `shared/.../ai/AiProviderChoice.kt`, `shared/.../ai/MixRequest.kt`
- Modify: `shared/.../ai/ChatContextProvider.kt`
- Test: `shared/src/commonTest/.../ai/AiProviderChoiceTest.kt`, `MixRequestTest.kt`; `ChatPromptLikeXTest` must pass unchanged

**Interfaces — Produces:**

```kotlin
class ChosenAiProvider(val provider: AiChatProvider, val config: AiProviderConfig)

/** The chat's picked provider if it's set up, else the first that is, else null. */
class AiProviderChoice(
    private val available: suspend () -> List<AiProviderInfo>,   // AiPluginProviders.providers(...)
    private val selectedId: suspend () -> String?,               // settingsStore.getSelectedChatProvider
    private val providerFor: (String) -> AiChatProvider?,        // native three, else an AxeAiProvider
    private val configFor: suspend (String) -> AiProviderConfig, // saved model, else pluginManager.modelDefault
) { suspend fun choose(): ChosenAiProvider? }

sealed interface MixResult {
    data class Mix(val tracks: List<Track>) : MixResult   // never empty
    data object NoProvider : MixResult
    data object Failed : MixResult
}

const val MIX_WAIT_MS = 45_000L
const val MIX_LOOKUPS_AT_ONCE = 3

class MixRequest(
    private val choose: suspend () -> ChosenAiProvider?,
    private val context: suspend () -> String,            // ChatContextProvider.mixContext
    private val findTrack: suspend (artist: String, title: String) -> TrackSearchResult?,
    private val waitMs: Long = MIX_WAIT_MS,
) { suspend fun build(words: String): MixResult }
```

On `ChatContextProvider`: `suspend fun mixContext(): String` (state, blocked recommendations, and the listening history behind its existing `getSendListeningHistory` check: the same block `buildSystemPrompt` puts in its prompt), and top-level `const val HOW_MANY_TRACKS_RULE` and `MUSIC_LIKE_X_RULE`, holding the two lines word for word and used by both prompts.

- [ ] **Step 1: Write the failing tests** with a fake `AiChatProvider` that records its calls.

`AiProviderChoiceTest`:
- `the chat's pick answers when it is set up`
- `otherwise the first one set up answers`
- `none set up is null`
- `a provider that has gone falls to the next one set up` (`providerFor` answers null)

`MixRequestTest` (`runTest`, virtual time):
- `the request offers only queue_add and the two rules`: `tools.map { it.name } == listOf("queue_add")`; the system message contains both constants and the context; the user message is the words exactly; `chat` is called once.
- `tracks play in the AI's order`: lookups finishing out of order still give A, B, C.
- `at most three lookups run at once`
- `missing and repeated tracks are left out`: requested A, B (not found), A again, C gives A, C.
- `a lookup that throws loses only its track`
- `no tool call is a failure`, `no track found is a failure`, `a provider that throws is a failure`: `MixResult.Failed`.
- `no provider set up`: `NoProvider`, and `context` is never called.
- `time running out keeps the tracks already found`: A found at once, B never answers; at 45 000 ms the result is `Mix([A])`.
- `time running out with nothing found is a failure`
- `cancellation is not a failure`: cancelling rethrows.

Add to `ChatPromptLikeXTest`'s file: `mixContext` has the listening history only when sharing it is on.

- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*MixRequestTest*' --tests '*AiProviderChoiceTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.**
  - System prompt: one line saying the person is driving and asked the car for music, to answer with exactly one `queue_add` call and no text; then the two rules; then the context.
  - Read the `tracks` of every `queue_add` call in the reply, in order. Ignore other calls.
  - One deadline covers the AI call and the lookups. Store each found track at its index as it arrives, so a timeout can keep them.
  - Repeats: same `normalizeStr` artist and title.
  - Turn a hit into a `Track` with the existing `carVoiceTrack`, giving it an id prefix parameter (`voice:` stays the default; the mix uses `mix:`).
- [ ] **Step 4:** Run the tests above plus `*ChatPromptLikeXTest*`. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(ai): a one-off mix request that only names tracks (#996)`

---

### Task 3: What a tap does while the mix is built

**Files:** Modify `shared/.../car/CarAsk.kt`. Test: `shared/src/commonTest/.../car/CarMixRunnerTest.kt`

**Interfaces — Consumes:** `MixResult`, `CarMessages.MIX_*`. **Produces:**

```kotlin
/** One mix at a time for the car. Used from one thread (Android: main). */
class CarMixRunner(
    private val scope: CoroutineScope,
    private val build: suspend (String) -> MixResult,
    /** Counts what the driver does; a change while building drops the mix. */
    private val userActions: () -> Int,
    private val play: suspend (CarPlayRequest) -> Unit,
    /** A message to show; null takes "Building your mix…" down. */
    private val say: (String?) -> Unit,
) {
    fun ask(query: String)
    fun cancel()
}
```

- [ ] **Step 1: Write the failing tests**
- `it says building then plays the mix`: messages `[MIX_BUILDING]`; played tracks from index 0, context `PlaybackContext("mix", "Shuffleupagus")`.
- `a failed mix says so`, `no provider says so`
- `the same words while building are ignored`: `build` runs once. After it finishes, asking again builds again.
- `other words replace the first mix`: only the second plays.
- `a driver action while building drops the mix`: nothing plays, no failure message.
- `a dropped mix clears the message`: last `say` is null, for a driver action and for `cancel()`.
- `cancel drops the mix`
- `a build that throws says it failed`
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*CarMixRunnerTest*'`. Expected: compile failure.
- [ ] **Step 3: Implement.** Read `userActions()` at `ask` and compare right before `play`. Check that no existing screen treats context type `mix` specially; if one does, use `shuffleupagus-mix` in both the code and the test.
- [ ] **Step 4:** Run it again, expected PASS. Then run both full shared suites: `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test`. Expected: no failures.
- [ ] **Step 5:** Commit: `feat(car): build one mix at a time and drop a late one (#996)`

---

### Task 4: Android

**Files:**
- Modify: `PlaybackController.kt`, `ListenAlongManager.kt`, `PlaybackService.kt`, `LoadOnPlay.kt` (comment only), `di/AndroidModule.kt`
- Modify: `docs/agents/car-auto-carplay.md`, `docs/agents/ai-and-dj-chat.md`
- Test: `app/src/test/.../playback/PlaybackControllerUserActionCountTest.kt` (on `PlaybackControllerFixture`), `CarAskTapTest.kt`; `KoinModuleVerifyTest`

**Interfaces — Produces:**
- `PlaybackController.userActionCount: Int` (private set): +1 wherever `onUserAction` is told of an action, and in `addToQueue`, `insertNext`, `moveInQueue`, `removeFromQueue`, `clearQueue`.
- `PlaybackController.asListenAlong(block: () -> Unit)`: actions inside it aren't counted. `ListenAlongManager`'s host wraps `play`, `restoreQueue`, `clearQueue` and `stopAndClear` in it.
- `internal fun <T> withAskRow(ask: T?, first: Boolean, rest: List<T>): List<T>`

- [ ] **Step 1: Write the failing tests**

`PlaybackControllerUserActionCountTest`:
- `play pause skip and previous count`
- `a queue edit counts`
- `a track ending and the next one starting does not count` (`skipNextInternal(AdvanceTrigger.TRACK_ENDED)`)
- `a Listen Along play is not a driver action`

`CarAskTapTest` (Robolectric, the real `ExternalPlaybackForwardingPlayer` over a mock `ExoPlayer`, as `ForwardingPlayerLoadOnPlayTest` does):
- `an Ask tap leaves the player alone`: after arming with `voiceEchoArming(MISS, mediaFollowsWithPlay = true, isPlaying = true)`, `setMediaItems`, `prepare` and `play` never reach the delegate.
- `the Ask row goes first or last`: `withAskRow`, and no row leaves the list as it was.

- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest --tests '*UserActionCount*' --tests '*CarAskTap*'`. Expected: compile failure.
- [ ] **Step 3: Implement.**
  - **Wiring:** Koin singles for `AiProviderChoice` and `MixRequest` with explicit `single { }`. `findTrack` is `findRequestedTrack` with `DjToolExecutor`'s local files and resolver search. The service makes the `CarMixRunner` with `serviceScope`.
  - **Search:** `onSearch` works out `providerReady` (a provider is available) beside its lookups, a failure counting as not ready, and caches the row and `carAskGoesFirst` with the results. The names passed in are every row it will list. The `catch` path keeps the row, first. `count` includes it. `onGetSearchResult` pages over `withAskRow(...)`.
  - **Tap:** in `onSetMediaItems` and `onAddMediaItems`, before the browse-tree branch, `CarIds.askQueryOrNull(firstId)`: arm the echo as a voice miss does (`mediaFollowsWithPlay` true for set, false for add), call `carMix.ask(query)`, answer `voiceUnchangedAnswer(...)` for set and an empty list for add. No `notePlayRequested()` here: the mix may fail.
  - **Play:** `notePlayRequested()`, `awaitConnected()`, then `playCarRequest(request)`.
  - **Message:** the browse tap's `CarTap.Say` code, pulled into one `sayInCar(text)` that both use. Null clears `playbackError` only if it's still `MIX_BUILDING`.
  - **Dropping:** `carMix.cancel()` at the start of every other browse tap and voice request.
- [ ] **Step 4:** Run the tests above and `*KoinModuleVerifyTest*`. Expected: PASS.
- [ ] **Step 5: Docs.** The car guide: the row, its position, the tap, the messages, and that voice never starts a mix. The AI guide: `MixRequest`, what it sends, and that the two prompt rules are constants.
- [ ] **Step 6:** Run `./gradlew :app:testDebugUnitTest :app:assembleDebug`, expected no failures, then the iOS simulator build (`iosApp/AGENTS.md`) for the Swift icon case.
- [ ] **Step 7:** Commit: `feat(car): ask Shuffleupagus from the car's search (#996)`

---

### Task 5: Try it in a car

No new files unless a check fails. Use the Android Auto and Android Automotive emulators already on this Mac. The person types any API key themselves.

- [ ] **Step 1: The row.** Search "radiohead" (row last), "something mellow for a rainy drive" (row first), and with no provider set up (no row).
- [ ] **Step 2: With music playing,** local and external. Tap the row: the music carries on, then the mix takes over. Record the seconds from tap to sound, three times.
- [ ] **Step 3: With nothing playing,** Parachord not on screen. If "Building your mix…" looks like an error, show only the toast for it and keep the error text for failures. If playback is refused after the wait, hold the foreground from the tap through the service's existing hold, released when the mix is dropped or fails.
- [ ] **Step 4: Dropping.** Pause while it builds, and tap another tile while it builds: no mix starts, and no message is left behind.
- [ ] **Step 5:** Any change here gets a test where one can catch it. Rerun `:app:testDebugUnitTest`, write the measured times and the outcome of step 3 into the spec's "To check while building" section, and commit.
