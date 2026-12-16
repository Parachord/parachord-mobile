# iOS Stream Cache Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give iOS the same opt-in stream cache Android got in #971. It covers Subsonic and Amazon purchases: pieces are cached as they play, and a server that won't send byte ranges is cached whole.

**Architecture:**
- **Shared logic** (`shared/commonMain`): `StreamCacheIndex` is pure piece bookkeeping. `StreamCacheStore` is the coordinator, with eviction, settings, usage and a saved index.
- **iOS bridge** (`shared/iosMain`): `IosStreamCache` does the index and file I/O, and is the Swift-facing API.
- **Swift:** an `AVAssetResourceLoaderDelegate` (`StreamCacheLoader`) serves AVPlayer from disk or the network. Wiring goes in `IosAVPlayer.load` and `PlaybackRouter.playPluginStream`, plus a Settings section.
- **Android** keeps Media3's `SimpleCache`. It only gets the setting renames.

**Tech Stack:** Kotlin Multiplatform (commonMain, iosMain, kotlinx.serialization, coroutines), Swift/SwiftUI, AVFoundation (`AVAssetResourceLoader`), `URLSession`, `FileHandle`.

**Spec:** `docs/superpowers/specs/2026-12-16-ios-stream-cache-design.md` (approved). Issue #974; Android original #971.

## Global Constraints

- **Off by default.** Presets 100 MB, 250 MB (default), 500 MB, 1 GB and 2 GB, from `PlaybackCacheLimitPreset`. Text from `PlaybackCacheCopy`; don't write new strings.
- **What is cached:** only plays from `PlaybackRouter.playPluginStream` for which `PlaybackCacheRules.buildStreamCacheKey(resolver, url, trackId)` returns a key. Amazon FairPlay (`load(fairPlayURL:)`) is never cached.
- **Credentials:** no credential and no full stream URL ever goes into a file, a file name, the index or a log line. File names are `sha256Hex(key) + ".bin"` (`shared/.../playlist/Sha256.kt`).
- **The cache never stops a track playing.** Any cache error passes the network through for the rest of the play. With the cache off, playback is byte-for-byte today's `AVPlayerItem(url:)`.
- **Setting renames are in code only.** The stored keys stay `"exoplayer_cache_enabled"` and `"exoplayer_cache_max_bytes"`.
- **commonMain rules:**
  - no `java.*`, no `Dispatchers.IO`, no `System.currentTimeMillis()` (use `com.parachord.shared.platform.currentTimeMillis()`);
  - no commas or `. ; : / < > [ ] ( ) \` in backtick test names (use ` — `).
- **Every gradle command starts with** `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/ios-stream-cache &&`.
- **A new Swift file needs 4 pbxproj entries.** `grep -c "StreamCacheLoader.swift" iosApp/Parachord.xcodeproj/project.pbxproj` must print `4` (`iosApp/AGENTS.md` → pbxproj).
- **Grep:** `shared/.../settings/SettingsStore.kt` holds a literal NUL character, so search it with `grep -a`.
- **Copy and design:** American English; "…" not "..."; colors from `PC` tokens only.

## Review Focus

1. **Clear, or switching the cache off, while a cached track plays.**
   - Expected: the track keeps playing (from the network) and nothing stale is written back afterward.
   - Test: `clearWhileActiveIgnoresLateWrites` (Task 3).
2. **A single track bigger than the limit.**
   - Expected: it isn't evicted while it plays, and it is evicted when the play ends.
   - Test: `activeKeyIsNeverEvicted — then evicted after end` (Task 3).
3. **A data file iOS purged, with its index entry still there.**
   - Expected: treated as not cached, re-fetched, the entry dropped. Never a failed play.
   - Test: `discardRemovesEntryAndDeletesFile` (Task 3), plus the loader's read-error path (Task 5).
4. **Overlapping and repeated requests** (AVPlayer issues several at once).
   - Expected: ranges merge with no double counting of size.
   - Test: `recordWrittenMergesOverlapsWithoutDoubleCounting` (Task 2).
5. **A 401 or 403 from the server through the loader.**
   - Expected: the same "check plug-in settings" message as today (`IosAVPlayer.failedHttpStatus`).
   - Covered by Task 5 Step 4 and the Task 7 manual check.

---

### Task 1: Neutral names for the cache settings

**Files:**
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/settings/SettingsStore.kt` (the `EXOPLAYER_CACHE_*` constants and five members; use `grep -a`).
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/PlaybackCache.kt` (`DEFAULT_EXOPLAYER_CACHE_ENABLED`, and the KDoc, which now says "both apps").
- Modify: `app/src/main/java/com/parachord/android/playback/cache/ExoPlayerStreamCache.kt`.
- Modify: `app/src/main/java/com/parachord/android/ui/screens/settings/SettingsViewModel.kt`.
- Modify: `app/src/test/java/com/parachord/android/playback/cache/ExoPlayerStreamCacheTest.kt`.
- Move/rename the test: `shared/src/commonTest/.../settings/SettingsStoreExoPlayerCacheTest.kt` → `SettingsStoreStreamCacheTest.kt`.

**Interfaces:**
- Produces: `SettingsStore.streamCacheEnabled: Flow<Boolean>`, `SettingsStore.streamCacheMaxBytes: Flow<Long>`, `suspend fun getStreamCacheSettings(): PlaybackCacheSettings`, `suspend fun setStreamCacheEnabled(enabled: Boolean)`, `suspend fun setStreamCacheMaxBytes(maxBytes: Long)`.
- Constants: `SettingsStore.STREAM_CACHE_ENABLED = "exoplayer_cache_enabled"`, `SettingsStore.STREAM_CACHE_MAX_BYTES = "exoplayer_cache_max_bytes"`, and `DEFAULT_STREAM_CACHE_ENABLED = false` in `PlaybackCache.kt`.

- [ ] **Step 1:** Rename the test file and class to `SettingsStoreStreamCacheTest`, calling the new names. Add `storedKeysAreUnchanged`, which writes through `setStreamCacheEnabled(true)` and `setStreamCacheMaxBytes(PlaybackCacheLimitPreset.GB_1.bytes)`, then asserts the raw `KvStore` holds `true` under `"exoplayer_cache_enabled"` and `1073741824` under `"exoplayer_cache_max_bytes"`.
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests "*SettingsStoreStreamCacheTest*"`. Expected: it fails to compile (the new names don't exist yet).
- [ ] **Step 3:** Rename the members and constants in `SettingsStore.kt` and `PlaybackCache.kt`, then update every caller listed above. Keep the string values.
- [ ] **Step 4:** Run `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest`. Expected: PASS, and `grep -arn "exoPlayerCache\|ExoPlayerCache\|EXOPLAYER_CACHE" shared/src app/src` finds nothing (the class `ExoPlayerStreamCache` keeps its name; it is Android's ExoPlayer cache).
- [ ] **Step 5:** Commit: `refactor(cache): neutral names for the stream cache settings`.

### Task 2: `StreamCacheIndex` (shared, pure)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/StreamCacheIndex.kt`.
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/StreamCacheIndexTest.kt`.

**Interfaces (Produces):**

```kotlin
enum class StreamCacheMode { RANGED, SEQUENTIAL }

/** Half-open byte span [start, end). */
@Serializable data class ByteSpan(val start: Long, val end: Long)

@Serializable data class StreamCacheEntry(
    val totalLength: Long? = null,
    val contentType: String? = null,
    val mode: StreamCacheMode? = null,
    /** SEQUENTIAL only: true once the whole body arrived. */
    val complete: Boolean = false,
    val spans: List<ByteSpan> = emptyList(),   // sorted, merged
    val lastUsed: Long = 0L,
)

/** One piece of a requested range: on disk or to fetch. */
data class StreamCachePiece(val start: Long, val end: Long, val onDisk: Boolean)

class StreamCacheIndex(entries: Map<String, StreamCacheEntry> = emptyMap()) {
    fun entry(key: String): StreamCacheEntry?
    fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece>
    fun recordWritten(key: String, start: Long, end: Long)
    fun setInfo(key: String, totalLength: Long?, contentType: String?, mode: StreamCacheMode)
    fun recordComplete(key: String, totalLength: Long, contentType: String?)
    fun isServable(key: String): Boolean
    fun touch(key: String, now: Long)
    fun evictionsFor(limitBytes: Long, active: Set<String>): List<String>
    fun remove(key: String)
    fun clear()
    fun totalBytes(): Long
    fun keys(): Set<String>
    fun encode(): String
    companion object { fun decode(json: String?): StreamCacheIndex }  // null/corrupt → empty
}
```

**Rules:**
- `plan` clamps the request to `totalLength` when that is known.
- A SEQUENTIAL entry that isn't `complete` is never servable: `plan` returns one fetch piece for the whole request.
- `entry size` = the sum of the span lengths.

- [ ] **Step 1: Write the failing tests** in `StreamCacheIndexTest`:
  - `planOnEmptyIsOneFetchPiece`: `plan("k", 0, 100)` == `[Piece(0,100,false)]`.
  - `planSplitsAroundStoredSpans`: after `recordWritten("k",10,20)` and `recordWritten("k",40,50)`, `plan("k",0,60)` == `[(0,10,false),(10,20,true),(20,40,false),(40,50,true),(50,60,false)]`.
  - `planClampsToTotalLength`: `setInfo("k",30,"audio/mpeg",RANGED)`, then `plan("k",20,100)` == `[(20,30,false)]`.
  - `recordWrittenMergesOverlapsWithoutDoubleCounting`: write (0,10), (5,15) and (15,20), then (0,20) again. Expect `entry("k")!!.spans == [ByteSpan(0,20)]` and `totalBytes() == 20`.
  - `partialSequentialIsNeverServed`: `setInfo("k",null,null,SEQUENTIAL)` and `recordWritten("k",0,50)`. Then `isServable("k") == false`, and `plan("k",0,50) == [(0,50,false)]`.
  - `completeSequentialIsServed`: the same writes, then `recordComplete("k",50,"audio/mpeg")`. Then `isServable` is true and `plan("k",0,50) == [(0,50,true)]`.
  - `evictionsAreOldestFirstUntilUnderLimit`: three 100-byte keys touched at times 1, 2 and 3. `evictionsFor(150, emptySet())` == the keys touched at 1 and 2, in that order.
  - `activeKeysAreNeverEvicted`: the same setup with the oldest key in `active`. It is not in the result.
  - `encodeDecodeRoundTrips`, and `decodeOfCorruptJsonIsEmpty`: `decode("{nope")` and `decode(null)` both have `totalBytes() == 0`.
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests "*StreamCacheIndexTest*"`. Expected: it fails to compile.
- [ ] **Step 3:** Implement `StreamCacheIndex` as specified. Spans are a sorted list, merged on insert (adjacent or overlapping spans join). `@Serializable` uses a private `Json { ignoreUnknownKeys = true }`.
- [ ] **Step 4:** Run the same tests. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(cache): shared StreamCacheIndex for piece-by-piece caching (#974)`.

### Task 3: `StreamCacheStore` (shared coordinator)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/StreamCacheStore.kt`.
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/StreamCacheStoreTest.kt` (a fake `StreamCacheIo` that records calls).

**Interfaces:**
- Consumes: Task 1's settings and Task 2's index.
- Produces:

```kotlin
interface StreamCacheIo {
    suspend fun readIndex(): String?
    suspend fun writeIndex(json: String)
    suspend fun deleteFile(name: String)
    suspend fun clearFiles()
}

data class StreamCacheStart(val totalLength: Long?, val contentType: String?, val mode: StreamCacheMode?, val fileName: String)

class StreamCacheStore(
    private val settings: SettingsStore,
    private val io: StreamCacheIo,
    private val scope: CoroutineScope,
    private val now: () -> Long = { currentTimeMillis() },
) {
    val usageBytes: StateFlow<Long>
    val enabled: StateFlow<Boolean>
    val maxBytes: StateFlow<Long>
    suspend fun keyFor(resolver: String?, url: String, trackId: String?): String?   // null when off / unsupported
    suspend fun begin(key: String): StreamCacheStart       // loads index once, touches, marks active, drops a partial-sequential entry (and its file)
    suspend fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece>
    suspend fun recordWritten(key: String, start: Long, end: Long)
    suspend fun setInfo(key: String, totalLength: Long?, contentType: String?, mode: StreamCacheMode)
    suspend fun recordComplete(key: String, totalLength: Long, contentType: String?)
    suspend fun discard(key: String)                       // remove the entry and delete its file
    suspend fun end(key: String)                           // unmark active, evict to the limit, save
    suspend fun clear()                                    // index cleared, clearFiles(), usage 0
    suspend fun setEnabled(on: Boolean)
    suspend fun setMaxBytes(bytes: Long)                   // saves, evicts at once
    fun fileName(key: String): String = sha256Hex(key) + ".bin"
}
```

- **Concurrency:** a `Mutex` guards the index. Every write updates `usageBytes`.
- **Saving the index:** debounced 2 s through `scope`, and immediately on `end`, `clear` and `setMaxBytes`.
- **Clear and writes in flight:** `clear()` bumps a generation number. A `recordWritten` / `setInfo` / `recordComplete` for a key that was begun before the clear is ignored.

- [ ] **Step 1: Write the failing tests:**
  - `keyForIsNullWhenOff`: the setting is off, so `keyFor("subsonic", url, "42") == null`.
  - `keyForIsSharedKeyWhenOn`: on, it equals `PlaybackCacheRules.buildStreamCacheKey("subsonic", url, "42")`; it is null for `"spotify"`.
  - `fileNameHasNoKeyText`: `fileName(key)` matches `^[0-9a-f]{64}\.bin$`.
  - `activeKeyIsNeverEvicted — then evicted after end`: limit 100 MB. `begin("big")`, then `recordWritten("big", 0, 150 MiB)`. The file is not deleted. After `end("big")`, `io.deleted` contains `fileName("big")`.
  - `setMaxBytesTrimsAtOnce`: two inactive 200 MiB entries, then `setMaxBytes(MB_250)`. The oldest is deleted, and `usageBytes.value == 200 MiB`.
  - `clearWhileActiveIgnoresLateWrites`: `begin("k")`, `clear()`, then `recordWritten("k",0,10)`. `usageBytes.value == 0`, and `io.cleared == 1`.
  - `discardRemovesEntryAndDeletesFile`.
  - `beginDropsPartialSequential`: an entry set SEQUENTIAL with 50 bytes and not complete. `begin` deletes its file and returns `mode = SEQUENTIAL` (remembered) and `totalLength == null`.
  - `indexIsRestoredFromIo`: `readIndex` returns a saved index, so `begin` returns its `totalLength` and `contentType`.
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests "*StreamCacheStoreTest*"` (use `runTest` and a `TestScope`). Expected: it fails to compile.
- [ ] **Step 3:** Implement `StreamCacheStore`. It collects `settings.streamCacheEnabled` and `streamCacheMaxBytes` into `enabled` and `maxBytes` in `scope`. Turning it off doesn't clear the cache (Android doesn't either).
- [ ] **Step 4:** Run `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test`. Expected: PASS.
- [ ] **Step 5:** Commit: `feat(cache): shared StreamCacheStore — eviction, settings, saved index (#974)`.

### Task 4: iOS bridge `IosStreamCache` (iosMain)

**Files:**
- Create: `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosStreamCache.kt`.
- Modify: `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosContainer.kt` (add `val streamCache: IosStreamCache by lazy { … }` beside `settingsStore`).

**Interfaces:**
- Consumes: Task 3.
- Produces, Swift-facing (all `@Throws(Throwable::class)` suspends bridge as `async throws`; `Long` arrives as `Int64`):

```kotlin
class IosStreamCache(store: StreamCacheStore) {
    val directoryPath: String                                   // Library/Caches/StreamCache, created on first use
    suspend fun keyFor(resolver: String, url: String, trackId: String): String?
    suspend fun begin(key: String): StreamCacheStart
    fun filePath(fileName: String): String
    suspend fun plan(key: String, offset: Long, length: Long): List<StreamCachePiece>
    suspend fun recordWritten(key: String, start: Long, end: Long)
    suspend fun setInfo(key: String, totalLength: Long, contentType: String?, sequential: Boolean)  // totalLength -1 = unknown
    suspend fun recordComplete(key: String, totalLength: Long, contentType: String?)
    suspend fun discard(key: String)
    suspend fun end(key: String)
    suspend fun clear()
    suspend fun setEnabled(on: Boolean)
    suspend fun setMaxBytes(bytes: Long)
    fun usageText(): String                                     // PlaybackCacheCopy.usageSummary(usage, max)
    fun watch(onChange: () -> Unit): Closeable                  // fires on enabled / maxBytes / usage changes
}
```

**Implementation notes:**
- `StreamCacheIo` is implemented with `NSFileManager` and `NSString.writeToFile` / `stringWithContentsOfFile`. The index is `index.json` in `directoryPath`.
- `clearFiles` deletes and recreates the folder.
- Follow the existing `watch`/`Closeable` pattern in `IosContainer` (search `Closeable` there) rather than a new one.

- [ ] **Step 1:** Implement it, then run `./gradlew :shared:compileKotlinIosSimulatorArm64 :shared:iosSimulatorArm64Test`. Expected: BUILD SUCCESSFUL and the tests pass.
- [ ] **Step 2:** Commit: `feat(ios): IosStreamCache bridge (#974)`.

### Task 5: `StreamCacheLoader` and player wiring (Swift)

**Files:**
- Create: `iosApp/Parachord/StreamCacheLoader.swift`, with its 4 pbxproj entries.
- Modify: `iosApp/Parachord/ContentView.swift`:
  - `IosAVPlayer.load(url:…)` gains `cacheKey: String? = nil`;
  - keep a `streamCacheLoader` beside `fairPlayKeys`, dropped in `teardown()`, which calls its `finish()`;
  - `failedHttpStatus` prefers `streamCacheLoader?.lastHttpStatus`.
- Modify: `iosApp/Parachord/PlaybackRouter.swift`, `playPluginStream`. Before `avPlayer.load`, set `let key = try? await container.streamCache.keyFor(resolver: source.resolver, url: url, trackId: trackId)` and pass `cacheKey: key`. Then `load` uses the loader only when the key isn't nil. `load(fairPlayURL:)` is unchanged.

**Interfaces:** Consumes Task 4. Produces:

```swift
final class StreamCacheLoader: NSObject, AVAssetResourceLoaderDelegate {
    init(realURL: URL, key: String, cache: IosStreamCache)
    func makeAsset() -> AVURLAsset          // URL "pcstream://<UUID>", delegate on a private serial queue
    private(set) var lastHttpStatus: Int    // last non-2xx from the real server, 0 if none
    func finish()                           // cancel tasks, close the file, cache.end(key)
}
```

**Behavior (spec → "iOS"):**
- **Start.** `begin(key)` runs once. Its `StreamCacheStart` gives the content information when the total length and type are known (`isByteRangeAccessSupported = true`, the UTI from `UTType(mimeType:)?.identifier ?? "public.mp3"`).
- **Unknown mode: probe.** The first request is a GET with `Range: bytes=0-` (not `0-1`, so a server without ranges streams the body we need anyway).
  - `206` with `Content-Range` → `setInfo(RANGED)`, and the response is used as a ranged fetch.
  - Otherwise → `setInfo(SEQUENTIAL)`, and the same body feeds whole-file mode.
- **RANGED data requests.**
  - Call `plan`. Read `onDisk` pieces with `FileHandle(forReadingFrom:)` at their offset, and respond.
  - Fetch the rest with `URLSession` data tasks (`Range: bytes=a-(b-1)`), stream each chunk to `respond(with:)`, `seek` + `write` it to the file, and on each chunk's success `recordWritten`.
  - A cancelled `AVAssetResourceLoadingRequest` cancels its task.
- **SEQUENTIAL (first play).**
  - One body read from 0, appended to the file. A counter tracks bytes arrived; pending requests are answered as their bytes arrive.
  - At the end of the body: `recordComplete(total, type)`.
  - On a cancel or error before the end: nothing is recorded; the next `begin` drops the partial file.
- **SEQUENTIAL, complete:** served from disk like RANGED (`plan` returns all `onDisk`).
- **Errors.**
  - A file read or write error, or a read on a missing file → `discard(key)`, then the loader switches to pass-through: each request is fetched from the network without writing.
  - An HTTP status ≥ 400 → set `lastHttpStatus`, and `finishLoading(with:)` an `NSError` (domain `"StreamCache"`, code = the status). Then the existing 401/403 handling at `ContentView.swift:3831` reads it through `failedHttpStatus`.
- **Logging:** `NSLog` only the key's hash prefix and byte counts, never the URL or key.

- [ ] **Step 1:** Write `StreamCacheLoader.swift` and register it (4 pbxproj entries; check the count).
- [ ] **Step 2:** Wire `IosAVPlayer.load` and `playPluginStream` as above.
- [ ] **Step 3:** Build: `cd iosApp && xcodebuild -project Parachord.xcodeproj -scheme Parachord -destination 'platform=iOS Simulator,name=iPhone 17' build` (the simulator workflow in `iosApp/AGENTS.md`). Expected: `** BUILD SUCCEEDED **`.
- [ ] **Step 4 (Review Focus 5):** In code, confirm the 401/403 path. A loader-failed item makes `failedHttpStatus` return `lastHttpStatus`, and the queue check at `ContentView.swift:3831` gives the plug-in-settings message. Check it manually in Task 7.
- [ ] **Step 5:** Commit: `feat(ios): cache plug-in streams piece by piece through AVAssetResourceLoader (#974)`.

### Task 6: Settings → General → Stream Cache (Swift) and docs

**Files:**
- Modify: `iosApp/Parachord/SettingsView.swift`, `GeneralTab`. Add `streamCacheSection` after `volumeNormalizationSection`, in the same style: `label(PlaybackCacheCopy.SECTION_TITLE)`, then the description at 12 pt `PC.fg3`.
  - The enable switch (`ENABLE_LABEL` / `ENABLE_HINT`), with the same switch-row look as "Remember queue".
  - The size presets as a `Picker` over `PlaybackCacheLimitPreset.ORDERED`, labeled `SIZE_LIMIT_TITLE`, at `.opacity(0.5)` and disabled when off.
  - A `USAGE_TITLE` row showing `streamCache.usageText()`.
  - A `CLEAR_ACTION` button, disabled when usage is 0, which shows `CLEARED_TOAST` with the app's existing toast if there is one (search `toast` in SettingsView), else nothing.
  - State goes in `SettingsViewModel`: `streamCacheEnabled`, `streamCacheMaxBytes`, `streamCacheUsage`, refreshed through `IosStreamCache.watch`.
- Modify: `docs/agents/playback-and-handlers.md`. The stream-cache section covers both apps: on iOS, `StreamCacheLoader` with `StreamCacheStore`/`StreamCacheIndex`, whole-file mode, and "saves data, not offline play".
- Modify: `iosApp/AGENTS.md`. Add a short "Stream cache (#974)" section naming the files and the pass-through rules.
- Modify: `README.md`. The stream-cache line names both apps.
- Modify: `shared/.../playback/PlaybackCache.kt`. Its KDoc now says both apps.

- [ ] **Step 1:** Build the section and its view-model state.
- [ ] **Step 2:** Build as in Task 5 Step 3. Expected: `** BUILD SUCCEEDED **`.
- [ ] **Step 3:** Check the docs: `grep -rn -i "stream cache" --include='*.md' . | grep -v docs/superpowers` describes no Android-only behavior.
- [ ] **Step 4:** Commit: `feat(ios): Stream Cache settings; docs for both apps (#974)`.

### Task 7: Verify in the simulator and open the PR

- [ ] **Step 1:** Run all tests: `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test :app:testDebugUnitTest`. Expected: PASS.
- [ ] **Step 2: Simulator** (the iOS simulator tool; `attach` first). Set up Subsonic against `https://demo.navidrome.org` (user and password `demo`), and turn the cache on at 250 MB.
  1. Play a track to the end, then play it again. The second play makes no requests for the cached bytes (log byte counts show "disk"), and usage shows about the file's size.
  2. Seek back into a played part: served from disk. Seek forward: only the new range is fetched.
  3. Force a converted stream (temporarily `format=mp3&maxBitRate=128` in the plug-in's stream settings, or a demo track the server converts). The first play works. After a full play the second comes from disk; after a play stopped halfway, nothing is kept (usage unchanged).
  4. Clear while a track plays: it keeps playing, and usage reads `0 MB` afterward.
  5. Turn the cache off and play: nothing new under `Library/Caches/StreamCache`.
  6. Lock the screen during a cached play: playback continues, with lock-screen info.
  7. A wrong Subsonic password: the "check plug-in settings" message shows (Review Focus 5).
  8. `grep -r "demo" <app container>/Library/Caches/StreamCache` and the simulator log for the token: no matches.
- [ ] **Step 3:** Push and open a PR against `main` that links #974 and #971. It states that it saves data and isn't for offline play, that FairPlay is out of scope (#972), and the test results.
