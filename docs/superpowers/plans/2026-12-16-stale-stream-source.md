# Stale Stream Source (#980) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A track whose saved `html5Stream` plug-in id is dead (a rescanned Navidrome library) plays the plug-in's current source, or silently falls through to the track's next source, on Android and iOS. The new id replaces the dead one everywhere it was saved.

**Architecture:** The rules, the HEAD probe, the attempt memory and the recovery orchestration live in `shared/commonMain`. Each platform supplies:
- its cache write;
- a mapping from its player's error to a `StreamFailureKind`;
- the call sites: before the stream URL reaches the player, and in the player-error path.

The no-new-source case reuses each app's refused-source fall-through, with no notice.

**Tech Stack:** Kotlin Multiplatform (Ktor, SQLDelight, Koin), Media3 ExoPlayer, Swift/AVPlayer.

**Spec:** `docs/superpowers/specs/2026-12-16-stale-stream-source-design.md`. Read it first. Desktop's reference is Parachord/parachord `bb79cb3`: `src/renderer/lib/stream-url-probe.js`, `src/renderer/lib/playback-helpers.js` (`sourceIdentity`, `replacesSavedSource`, `staleSourceAttemptKey`, `recoveredStreamSource`), and `src/renderer/hooks/use-playback-engine.js` (`reResolveStreamSource`, `recoverStaleStreamSource`, the probe at about line 2625).

## Global Constraints

- **Worktree:** every gradle command is `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/stale-stream-source && ./gradlew …`. Every file path includes `.worktrees/stale-stream-source/`.
- **`commonMain` rules:** no JVM-isms (`System.currentTimeMillis`, `ConcurrentHashMap`, `Dispatchers.IO`, `java.*`). Use `kotlinx.coroutines.sync.Mutex` for shared state.
- **Test names:** backtick names in `commonTest` contain no `, . ; : / < > [ ] ( ) \` (use ` — `).
- **iOS tests:** any task touching `shared/` also runs `:shared:iosSimulatorArm64Test`.
- **Credentials:** a stream URL (token, salt, password) never reaches a log line unredacted, never reaches disk, and is never stored on a track, row or cache entry. Log it only through `PluginStreamUrl.redact`.
- **Scope:** only `html5Stream` plug-ins are probed or recovered. DRM/Widevine/FairPlay streams and Amazon's plain-stream fallback (`drmPlainStreamPlugin`, `plainStreamItem`) are untouched.
- **Probe:** one `HEAD`, header `Cache-Control: no-store`, redirects followed, capped at **2000 ms**. Any exception or timeout is `UNKNOWN`. Rethrow `CancellationException`.
- **Message,** exact text: `The $serviceName server answered without audio. The track may have been removed from the server, or the server may have rescanned its library since this track was saved. If it keeps failing, check the server's details in Settings › Plug-Ins.`
- **No notice on fall-through.** When the plug-in has nothing new and another source plays, no toast or notice appears (no `PlaybackMessages.playingViaInstead`, no iOS `onRefused`). The message above shows only when nothing else plays.
- **Rewriting saved rows** touches only `tracks.sourceUrl` / `playlist_tracks.trackSourceUrl`. It never touches `locallyModified`, sync timestamps or any other column.
- **Library overlay:** `withLibrarySources` is unchanged (the cache keeps winning).
- **Copy:** American English, "track" not "song", `…` not `...`.
- **Commits** end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **A plug-in that answers the same dead id on every re-ask.** The track falls through to the next source once; there's no loop and no second re-ask in the session. Pinned by Task 3's `same id again is nothing new` and `used attempt skips the re-ask`.
2. **A server that refuses HEAD (405 / 501) or is slow (over 2 s).** It plays exactly as before. Pinned by Task 2's verdict table and timeout test.
3. **Offline.** No probe verdict, no recovery; the existing offline handling runs. Pinned by Task 3's `offline is never a recovery`.
4. **The same dead placeholder in several playlists and the Collection.** All of them are swapped. A different plug-in's row, or another placeholder, is untouched. Pinned by Task 4's tests.
5. **A row whose placeholder is dead while the cache already holds the new id** (Android). Play uses the cache's id. Pinned by Task 5's `trackIdFor prefers the cache`.

---

### Task 1: Shared rules (identity, replace, recovered, attempt key, outcome, message)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/resolver/SourceIdentity.kt`
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/StaleStreamRules.kt`
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/playback/PlayFailure.kt` (add the message next to `checkPluginSettingsMessage`)
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/resolver/SourceIdentityTest.kt`, `shared/src/commonTest/kotlin/com/parachord/shared/playback/StaleStreamRulesTest.kt`

**Interfaces (Produces):**
- `fun sourceIdentity(source: ResolvedSource?): String`
  - `""` for null or `noMatch`.
  - Otherwise the first non-blank of: `pluginTrackId`; the id from `parsePluginTrackUrl(url)`; `spotifyUri`; `spotifyId`; `appleMusicId`; `soundcloudId`; `bandcampTrackId`; `url`.
  - Failing all of those, `"$title|$artist|$album"` when the title isn't blank (null parts become `""`), else `""`. Check `ResolvedSource`'s exact title/artist/album field names in `ResolverModels.kt`.
- `fun replacesSavedSource(saved: ResolvedSource?, update: ResolvedSource?): Boolean`: desktop's rule (spec §2).
- `fun recoveredStreamSource(failed: ResolvedSource?, answered: ResolvedSource?): ResolvedSource?`
- `fun withReplacedSource(sources: List<ResolvedSource>, fresh: ResolvedSource): List<ResolvedSource>`: replaces the entry whose `resolver == fresh.resolver` when `replacesSavedSource(thatEntry, fresh)`, adds `fresh` when there's no entry, and otherwise returns `sources` unchanged. It doesn't re-rank; the caller does.
- `fun pluginTrackIdOf(source: ResolvedSource?, pluginId: String): String?`: `pluginTrackId`, else the id from `parsePluginTrackUrl(url)` when its resolver is `pluginId`.
- `fun staleSourceAttemptKey(trackId: String?, artist: String?, title: String?, pluginId: String?): String?`: `"$trackId|$pluginId"`, or null when any argument is blank.
- `enum class StreamFailureKind { NOT_AUDIO, GONE, AUTH, NETWORK, OTHER }`
- `fun recoversStaleSource(kind: StreamFailureKind, online: Boolean): Boolean`
- `sealed interface ReaskResult { data class Recovered(val source: ResolvedSource); data object NothingNew; data object CouldNotAsk }`
- `sealed interface StaleFailure { data class Replay(val source: ResolvedSource); data object NextSource; data object StartFailed }`
- `fun staleFailureFor(reask: ReaskResult?): StaleFailure`: null (attempt already used) → `NextSource`; `Recovered` → `Replay`; `NothingNew` → `NextSource`; `CouldNotAsk` → `StartFailed`.
- `fun staleStreamSourceMessage(serviceName: String): String`: the Global Constraints text.

- [ ] **Step 1: Write the failing tests.** Port desktop's `tests/renderer/stale-source-recovery.test.js` cases for identity, replace, recovered and the attempt key. At minimum:
  - `sourceIdentity(src(pluginTrackId = "a"))` is `"a"`.
  - `sourceIdentity(src(url = "subsonic:track:b"))` is `"b"`.
  - A `noMatch` source is `""`.
  - Title only: `"T||"`.
  - `replacesSavedSource(null, noMatch)` is `true`.
  - `replacesSavedSource(found("a"), noMatch)` is `false`.
  - `replacesSavedSource(noMatch, found("a"))` is `true`.
  - `replacesSavedSource(found("a"), found("a"))` is `false`.
  - `replacesSavedSource(found("a"), found("b"))` is `true`.
  - `recoveredStreamSource(found("a"), found("a"))` is null.
  - `recoveredStreamSource(found("a"), noMatch)` is null.
  - `recoveredStreamSource(found("a"), found("b"))` is `found("b")`.
  - `withReplacedSource`: replaces the matching resolver; keeps other resolvers in order; a `noMatch` update leaves a found source in place.
  - `staleSourceAttemptKey("t1", "A", "T", "subsonic")` is `"t1|subsonic"`; any blank argument gives null.
  - `recoversStaleSource`: `NOT_AUDIO` and `GONE` give true online and false offline (test name `offline is never a recovery`); `AUTH`, `NETWORK` and `OTHER` give false.
  - `staleFailureFor` maps all four inputs.
  - `staleStreamSourceMessage("Subsonic")` equals the exact Global Constraints text with "Subsonic".
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*SourceIdentityTest' --tests '*StaleStreamRulesTest'`. Expect a FAIL (unresolved references).
- [ ] **Step 3:** Implement the interfaces above.
- [ ] **Step 4:** Run the same command and expect PASS. Then run `./gradlew :shared:iosSimulatorArm64Test` and expect PASS.
- [ ] **Step 5:** Commit: `feat(shared): stale stream source rules (#980)`.

### Task 2: The stream URL probe and log redaction

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/StreamUrlProbe.kt`
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/api/SecretRedaction.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/StreamUrlProbeTest.kt`; add a case to SecretRedaction's existing test

**Interfaces (Produces):**
- `enum class StreamVerdict { AUDIO, GONE, UNKNOWN }`
- `fun streamVerdictForResponse(status: Int, contentType: String?): StreamVerdict`: spec §1, using the document pattern `^(?:text/|application/(?:xml|xhtml\+xml|json|problem\+json|html\+xml|html))`, case-insensitive.
- `class StreamUrlProbe(private val httpClient: HttpClient) { suspend fun verdict(url: String, timeoutMs: Long = 2_000): StreamVerdict }`

- [ ] **Step 1: Write the failing tests.**
  - The verdict table:
    - `(200, "application/xml; charset=UTF-8")` → `GONE` (the issue's response);
    - `(200, "text/html")` → `GONE`;
    - `(200, "application/json")` → `GONE`;
    - `(200, "audio/mpeg")`, `(200, "audio/flac")`, `(200, "video/mp4")`, `(200, "application/octet-stream")`, `(200, null)` and `(200, "*/*")` → `AUDIO`;
    - `(206, "audio/mpeg")` → `AUDIO`;
    - `(404, "text/html")` and `(410, null)` → `GONE`;
    - `(401, …)`, `(403, …)`, `(405, …)`, `(500, …)`, `(501, …)`, `(204, null)` and `(205, null)` → `UNKNOWN`.
  - The probe with a Ktor `MockEngine` (pattern: `shared/src/commonTest/.../repository/ChartsRepositoryCacheTest.kt`):
    - it sends `HttpMethod.Head` with `Cache-Control: no-store`;
    - an engine that throws → `UNKNOWN`;
    - an engine that delays 5 s with `timeoutMs = 100` → `UNKNOWN`;
    - 200 `application/xml` → `GONE`.
  - Redaction: `SecretRedaction.redactSecrets("https://h/rest/stream.view?u=me&t=abc&s=xyz&p=enc:6869&id=9")` contains none of `abc`, `xyz` or `enc:6869`, and keeps `id=9`.
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*StreamUrlProbeTest' --tests '*SecretRedaction*'` and expect a FAIL.
- [ ] **Step 3:** Implement. For redaction, add `"p"` and every name in `PluginStreamUrl`'s secret set that `SECRET_QUERY_PARAMS` lacks (`signature`, `key-pair-id`, `policy`, `coid`, the `x-amz-*` three) to `SECRET_QUERY_PARAMS`. Keep `PluginStreamUrl`'s own list as it is.
- [ ] **Step 4:** Run the same command, then `:shared:iosSimulatorArm64Test`. Expect PASS.
- [ ] **Step 5:** Commit: `feat(shared): HEAD probe for plug-in stream URLs (#980)`.

### Task 3: Attempt memory and the recovery orchestration

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/StaleStreamRecovery.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/playback/StaleStreamRecoveryTest.kt`

**Interfaces:**
- Consumes: Task 1 (all of it); Task 2 (`StreamUrlProbe`, `StreamVerdict`).
- Produces:
  - `class StaleSourceAttempts { suspend fun begin(key: String): Boolean; suspend fun markAsked(key: String); suspend fun clearTrack(trackId: String) }`. It uses a `Mutex` and a `MutableSet<String>`. `clearTrack` removes every key starting with `"$trackId|"`.
  - `sealed interface PreflightResult { data class Play(val url: String, val source: ResolvedSource?); data class Gone(val couldNotAsk: Boolean); data class NoUrlForFresh(val source: ResolvedSource) }`
  - `class StaleStreamRecovery(probe: StreamUrlProbe, attempts: StaleSourceAttempts, resolveSingle: suspend (pluginId: String, artist: String, title: String, album: String?) -> ResolvedSource?, saveRecovered: suspend (trackKey: String, failed: ResolvedSource?, fresh: ResolvedSource) -> Unit)`, with:
    - `val attempts: StaleSourceAttempts` (public, so the platforms call `clearTrack`);
    - `suspend fun reask(trackKey: String, failed: ResolvedSource?, pluginId: String, artist: String, title: String, album: String?): ReaskResult`: `resolveSingle`; a throw → `CouldNotAsk` (rethrow `CancellationException`; log without any URL); then `recoveredStreamSource`; non-null → `saveRecovered`, then `Recovered`; else `NothingNew`;
    - `suspend fun checkBeforePlay(url: String, trackKey: String, failed: ResolvedSource?, pluginId: String, trackId: String, artist: String, title: String, album: String?, streamUrlFor: suspend (ResolvedSource) -> String?): PreflightResult`;
    - `suspend fun onFailure(kind: StreamFailureKind, online: Boolean, trackKey: String, failed: ResolvedSource?, pluginId: String, trackId: String, artist: String, title: String, album: String?): StaleFailure?`: null when `!recoversStaleSource(kind, online)` or the key is null (the platform keeps its existing handling); `begin(key)` false → `staleFailureFor(null)`; else `staleFailureFor(reask(…))`.
  - `checkBeforePlay` in full:
    - a verdict other than `GONE` → `Play(url, failed)`;
    - `GONE` with a null key → `Gone(couldNotAsk = false)`;
    - `GONE` with `begin(key)` false (already used) → `Gone(false)`, with no re-ask;
    - otherwise run `reask`:
      - `Recovered(s)` → `streamUrlFor(s)`, which is `Play(newUrl, s)` when non-null and `PluginStreamUrl.isPlayable`, else `NoUrlForFresh(s)`;
      - `NothingNew` → `markAsked(key)`, then `Gone(false)`;
      - `CouldNotAsk` → `Gone(true)`.
    - `Recovered` does **not** clear the key: the platform's "is playing" hook clears it.

- [ ] **Step 1: Write the failing tests** with fakes (a `MockEngine` probe, a lambda `resolveSingle`, and a list recording `saveRecovered` calls):
  - `gone then a fresh id plays the fresh url` (and `saveRecovered` is called once with the failed and fresh sources);
  - `same id again is nothing new` (→ `Gone(false)`, no save);
  - `used attempt skips the re-ask` (a second `checkBeforePlay` for the same track → `Gone(false)`, with `resolveSingle` called once in total);
  - `clearTrack re-arms the attempt`;
  - `a plug-in that throws could not be asked` (→ `Gone(true)`);
  - `fresh source without a url` (→ `NoUrlForFresh`);
  - `unknown verdict plays the original url` (no re-ask);
  - `onFailure` with `NOT_AUDIO`, online, first time and fresh → `Replay`; second time → `NextSource`; `NETWORK` → null; offline → null.
- [ ] **Step 2:** Run `./gradlew :shared:testDebugUnitTest --tests '*StaleStreamRecoveryTest'` and expect a FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command, then `:shared:iosSimulatorArm64Test`. Expect PASS.
- [ ] **Step 5:** Commit: `feat(shared): stale stream recovery orchestration (#980)`.

### Task 4: Rewrite saved rows

**Files:**
- Modify: `shared/src/commonMain/sqldelight/com/parachord/shared/db/Track.sq`, `PlaylistTrack.sq`
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/db/dao/TrackDao.kt`, `PlaylistTrackDao.kt`
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/playback/SavedPluginSources.kt`
- Test: `app/src/test/java/com/parachord/android/db/ReplacePluginSourceUrlTest.kt` (JDBC driver, pattern: `PlaylistDeleteTracksTest.kt`)

**Interfaces (Produces):**
- `Track.sq`: `replacePluginSourceUrl: UPDATE tracks SET sourceUrl = :newUrl WHERE resolver = :resolver AND sourceUrl = :oldUrl;`
- `PlaylistTrack.sq`: `replacePluginTrackSourceUrl: UPDATE playlist_tracks SET trackSourceUrl = :newUrl WHERE trackResolver = :resolver AND trackSourceUrl = :oldUrl;`
- `suspend fun TrackDao.replacePluginSourceUrl(resolver: String, oldUrl: String, newUrl: String)` and `suspend fun PlaylistTrackDao.replacePluginTrackSourceUrl(…)`, both inside `withContext(Dispatchers.Default)` as the other DAO methods are.
- `class SavedPluginSources(private val trackDao: TrackDao, private val playlistTrackDao: PlaylistTrackDao) { suspend fun replace(pluginId: String, oldId: String, newId: String) }`: builds both URLs with `pluginTrackUrl`, calls both DAOs, and does nothing when `oldId == newId` or either is blank.

- [ ] **Step 1: Write the failing tests.**
  - Insert:
    - a Collection track with resolver `subsonic` and `subsonic:track:old`;
    - a second track with resolver `plex` and `plex:track:old`;
    - playlist rows in two playlists with `subsonic:track:old`;
    - one playlist row with `subsonic:track:other`.
  - After `SavedPluginSources.replace("subsonic", "old", "new")`:
    - both playlist rows and the Collection track read `subsonic:track:new`;
    - the plex track and the `other` row are unchanged;
    - every other column of the changed rows is unchanged (compare the full row before and after, except the URL).
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest --tests '*ReplacePluginSourceUrlTest'` and expect a FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command and `./gradlew :shared:iosSimulatorArm64Test`. Expect PASS.
- [ ] **Step 5:** Commit: `feat(shared): swap a dead plug-in placeholder on saved rows (#980)`.

### Task 5: Android cache, wiring and id order

**Files:**
- Modify: `app/src/main/java/com/parachord/android/resolver/TrackResolverCache.kt` (add `replaceSource`)
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/resolver/ResolverRetry.kt` (`merge`)
- Modify: `app/src/main/java/com/parachord/android/playback/handlers/PluginStreamHandler.kt` (`trackIdFor`)
- Modify: `app/src/main/java/com/parachord/android/di/AndroidModule.kt` (bindings)
- Test: `app/src/test/java/com/parachord/android/playback/handlers/PluginStreamHandlerTrackIdTest.kt`, the existing `ResolverRetry` test in `shared/src/commonTest`, `KoinModuleVerifyTest`

**Interfaces:**
- Consumes: Task 1 `withReplacedSource`, `pluginTrackIdOf`; Task 3 `StaleStreamRecovery`; Task 4 `SavedPluginSources`.
- Produces:
  - `suspend fun TrackResolverCache.replaceSource(key: String, fresh: ResolvedSource)`: `withReplacedSource`, then `resolverScoring.selectRanked`, then the existing `store(...)` path (which persists).
  - Koin `single { StreamUrlProbe(get()) }`, `single { StaleSourceAttempts() }`, and `single { SavedPluginSources(get(), get()) }`.
  - Koin `single { StaleStreamRecovery(...) }`:
    - `resolveSingle`: `coordinator.resolveSingle(resolverId = p, query = "$artist $title", targetTitle = title, targetArtist = artist, album = album)`, with `pluginManager.ensureInitialized()` first. This matches `IosResolverCoordinator.resolveSingle`.
    - `saveRecovered`: does three things:
      - calls `trackResolverCache.replaceSource(key, fresh)`;
      - calls `SavedPluginSources.replace(fresh.resolver, pluginTrackIdOf(failed, r), pluginTrackIdOf(fresh, r))` when both ids are known;
      - updates the queue: every `QueueManager` entry (and the current track) whose `resolver == r` and whose `sourceUrl` is the old placeholder gets the new placeholder. Use QueueManager's existing replace/update API; read `QueueManager` for it.
    - Use explicit `single { }`, never `singleOf` (CLAUDE.md #37). Use `Lazy` if `TrackResolverCache` ↔ playback creates a cycle.
- `ResolverRetry.merge`: for a resolver already in `existing`, use the retried source when `replacesSavedSource(existing, fresh)`; otherwise keep today's artwork-fill behavior.
- `trackIdFor`: the cache's `pluginTrackId` for the resolver first, then the row's placeholder.

- [ ] **Step 1: Write the failing tests.**
  - `trackIdFor prefers the cache`: the row is `subsonic:track:old`, the cache entry has `pluginTrackId = "new"`, and the result is `"new"`. With no cache entry, the row id is used.
  - `merge replaces a changed id` and `merge keeps the same id` (artwork still filled).
- [ ] **Step 2:** Run the tests and expect a FAIL.
- [ ] **Step 3:** Implement. If `trackIdFor` is private, make it `internal` and annotate it `@VisibleForTesting`.
- [ ] **Step 4:** Run `./gradlew :app:testDebugUnitTest --tests '*PluginStreamHandlerTrackIdTest' --tests '*KoinModuleVerifyTest' :shared:testDebugUnitTest --tests '*ResolverRetry*'` and expect PASS.
- [ ] **Step 5:** Commit: `feat(android): recovered sources replace the cache, rows and queue (#980)`.

### Task 6: Android check before play, and the silent fall-through

**Files:**
- Modify: `app/src/main/java/com/parachord/android/playback/handlers/PluginStreamHandler.kt` (`createMediaItem`)
- Modify: `app/src/main/java/com/parachord/android/playback/PlaybackController.kt` (the catch at about line 1906; a new `playAfterStaleSource`)
- Test: `app/src/test/java/com/parachord/android/playback/handlers/PluginStreamHandlerPreflightTest.kt`

**Interfaces:**
- Consumes: Task 3 `StaleStreamRecovery.checkBeforePlay`, `PreflightResult`; Task 1 `staleStreamSourceMessage`.
- Produces:
  - `class StaleStreamSourceException(val serviceName: String, val pluginId: String, val couldNotAsk: Boolean) : Exception()` in `PluginStreamHandler.kt`.
  - `private suspend fun PlaybackController.playAfterStaleSource(track: TrackEntity, e: StaleStreamSourceException, advancing: Boolean)`. Tasks 6 and 7 both call it:
    - `couldNotAsk` → START_FAILED, exactly as the `PluginStreamStartException` branch does, with `PLAY_START_FAILED_MESSAGE`;
    - otherwise `playFromOtherSource(track, excluded = e.pluginId, advancing)`, and on success do nothing more (**no toast**);
    - with no other source, `refusedSourceStopsOrSkips(track, staleStreamSourceMessage(e.serviceName), advancing)`.
  - Call `switchFailed(track, PlayFailure.EMBED_REFUSED)` first, as `playAfterEmbedRefused` does.

`createMediaItem`, after the `isPlayable` check, calls `checkBeforePlay`:
- `trackKey`: `trackKey(track.title, track.artist)`;
- `failed`: the `source` it already looked up;
- `pluginId`: the resolver;
- `streamUrlFor`: rebuilds `pluginStreamTrackJson` with `pluginTrackIdOf(fresh, resolver)` and `fresh`, then calls `pluginManager.getStreamUrl`, treating a throw as null.

Then:
- `Play(url, s)` → use that URL, and that source's id for the cache key and the media id;
- `Gone(c)` → throw `StaleStreamSourceException(plugin.name, resolver, c)`;
- `NoUrlForFresh` → throw `PluginStreamStartException(settingsMessage)`.

Log lines use `PluginStreamUrl.redact` only. `PlaybackController` catches `StaleStreamSourceException` beside the `PluginStreamStartException` catch and calls `playAfterStaleSource`.

- [ ] **Step 1: Write the failing tests** for `createMediaItem`, with a fake `StaleStreamRecovery`, or a real one over a `MockEngine` probe:
  - gone then fresh → the MediaItem URI is the fresh URL;
  - gone with nothing new → throws `StaleStreamSourceException` with `couldNotAsk = false`;
  - unknown → the original URL;
  - a DRM plain-stream play (`plainStreamItem`) never calls the probe.
- [ ] **Step 2:** Run the tests and expect a FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `./gradlew :app:testDebugUnitTest --tests '*PluginStreamHandler*' --tests '*KoinModuleVerifyTest'` and expect PASS.
- [ ] **Step 5:** Commit: `feat(android): check a plug-in stream before it plays (#980)`.

### Task 7: Android player-error recovery

**Files:**
- Modify: `app/src/main/java/com/parachord/android/playback/PlaybackController.kt` (`onPlayerError` html5Stream branch, about line 2456; play start at `playTrackInternalUnsafe`; the "is playing" listener)
- Create: `app/src/main/java/com/parachord/android/playback/StreamFailureKinds.kt`
- Test: `app/src/test/java/com/parachord/android/playback/StreamFailureKindsTest.kt`

**Interfaces:**
- Consumes: Task 3 `onFailure`, `attempts.clearTrack`; Task 6 `playAfterStaleSource`, `StaleStreamSourceException`.
- Produces: `fun streamFailureKind(error: PlaybackException): StreamFailureKind`:
  - `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED` or `ERROR_CODE_PARSING_CONTAINER_MALFORMED` → `NOT_AUDIO`;
  - `ERROR_CODE_IO_BAD_HTTP_STATUS` whose cause is `HttpDataSource.InvalidResponseCodeException` with `responseCode` 404 or 410 → `GONE`;
  - 401 or 403 → `AUTH`;
  - `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`, `ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT` or `ERROR_CODE_TIMEOUT` → `NETWORK`;
  - anything else → `OTHER`.

The controller records `currentPlayAdvancing: Pair<String /*track id*/, Boolean>?` (that is, `advancing || spinoffMode`) when `playTrackInternalUnsafe` starts a play.

In `onPlayerError`, html5Stream branch, before `onLocalPlayerFailed`, when the item never reached playing:
- call `recovery.onFailure(streamFailureKind(e), online = networkMonitor's current state, …)`, with `failed` = the cache's source for that resolver and track;
- `Replay(s)` → play the track again through the normal path (the cache, rows and queue are already updated by `saveRecovered`), with the recorded advancing flag, adding no history entry;
- `NextSource` → `playAfterStaleSource(track, StaleStreamSourceException(name, resolver, false), recordedAdvancing)`;
- `StartFailed` → the same call with `couldNotAsk = true`;
- null → the existing path, unchanged.

When ExoPlayer reports the current track playing (`onIsPlayingChanged(true)`), call `recovery.attempts.clearTrack(track.id)`, using the controller's scope.

- [ ] **Step 1: Write the failing test.** Run `streamFailureKind` over each mapped code, plus a 404 / 401 `InvalidResponseCodeException`.
- [ ] **Step 2:** Run it and expect a FAIL.
- [ ] **Step 3:** Implement the mapping and the controller wiring. Check supersede after the `onFailure` await: if `playsBegun` moved or the current track changed, return.
- [ ] **Step 4:** Run `./gradlew :app:testDebugUnitTest` (the full suite) and expect PASS.
- [ ] **Step 5:** Commit: `feat(android): recover a dead stream source after a player error (#980)`.

### Task 8: iOS shared side

**Files:**
- Modify: `shared/src/iosMain/kotlin/com/parachord/shared/ios/IosContainer.kt` (`IosPluginStream`, `pluginStream`, construction of the Task 2–4 objects, new functions below)
- Test: `shared/src/iosTest/kotlin/com/parachord/shared/ios/IosPluginStreamStaleTest.kt` (where the container can be exercised; otherwise test the pure kind mapping)

**Interfaces:**
- Consumes: Tasks 1–4.
- Produces:
  - `IosPluginStream.GONE = "gone"`, plus a new field `couldNotAsk: Boolean = false`. Also `freshPluginTrackId: String? = null`, set when a recovered source plays.
  - `pluginStream`, html5 only: after a `Play` outcome, calls `staleStreamRecovery.checkBeforePlay`.
    - `streamUrlFor` runs the existing request → parse → outcome path for the fresh source and returns the URL on `Play`, else null.
    - `Play(url, s)` → `IosPluginStream(PLAY, url, null, plugin.name, freshPluginTrackId = pluginTrackIdOf(s) if s != source)`.
    - `Gone(c)` → `IosPluginStream(GONE, null, staleStreamSourceMessage(plugin.name), plugin.name, couldNotAsk = c)`.
    - `NoUrlForFresh` → the existing `SETTINGS` result.
  - `fun setStaleSourceSaver(saver: (trackKey: String, fresh: ResolvedSource) -> Unit)`: Swift registers its cache replace and queue update. `saveRecovered` calls it on the main thread and also calls `SavedPluginSources.replace`.
  - `@Throws(Throwable::class) suspend fun staleStreamFailure(kind: String, online: Boolean, failed: ResolvedSource?, pluginId: String, trackId: String, artist: String, title: String, album: String?): String?`: returns `"replay"`, `"next"`, `"startFailed"` or null (`StaleFailure` flattened for Swift, CLAUDE.md bridging rule). `kind` is the `StreamFailureKind` name.
  - `fun staleStreamPlaying(trackId: String)`: calls `attempts.clearTrack` in the container's scope.
  - `fun replacedSources(sources: List<ResolvedSource>, fresh: ResolvedSource): List<ResolvedSource>`: `withReplacedSource`, then `selectRanked`. Swift's cache uses this.
  - `resolveSingle` here is `resolverCoordinator.resolveSingle(…)`, the same delegate as `resolveSingleResolver`.

- [ ] **Step 1: Write the failing test** for whatever is reachable without JavaScriptCore: at least `replacedSources` ranking and the `staleStreamFailure` flattening, through a `StaleStreamRecovery` built with fakes.
- [ ] **Step 2:** Run `./gradlew :shared:iosSimulatorArm64Test` and expect a FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `./gradlew :shared:iosSimulatorArm64Test :shared:testDebugUnitTest` and expect PASS.
- [ ] **Step 5:** Commit: `feat(ios): shared side of stale stream recovery (#980)`.

### Task 9: iOS Swift side

**Files:**
- Modify: `iosApp/Parachord/PlaybackRouter.swift` (`playPluginStream`)
- Modify: `iosApp/Parachord/ContentView.swift` (`onPluginStreamFailed` handler about line 3486; `avPlaybackFailed` about line 3819; `latestStart` / `playTrack`)
- Modify: `iosApp/Parachord/IosTrackResolverCache.swift` (`replace(key:source:)`)
- Modify: `iosApp/Parachord/IosAVPlayer.swift` (expose the failure's `NSError` domain and code, if it isn't already)

**Interfaces:**
- Consumes: Task 8.

The steps:
- **`playPluginStream`:**
  - `stream.kind == GONE` and `!stream.couldNotAsk` → **no** `onPluginStreamFailed` refusal. Instead call a new `onStaleSource?(stream.message!)` and return `.next`.
  - `couldNotAsk` → `onPluginStreamFailed(START_FAILED, PLAY_START_FAILED_MESSAGE, …)`, then `.next`.
  - `PLAY` with `freshPluginTrackId` → use it for `streamCache.keyFor(trackId:)`.
- **`ContentView`:**
  - `onStaleSource` stores `refusal.staleMessage` (first one wins).
  - When the router ends with no playable source and `refusal.staleMessage` is set and nothing else recorded a message, show it, using the same skip-while-advancing / stop rule as a refusal. Nothing is shown when another source played.
  - Register `setStaleSourceSaver` once at startup, writing through `IosTrackResolverCache.replace` and updating queue entries with the old placeholder.
- **`latestStart`** gains `advancing: Bool`, set in `playTrack`.
- **`avPlaybackFailed`, `started == false`, `container.isHtml5StreamResolver(loadedResolverId)`:** map to a kind:
  - `failedHttpStatus` 404/410 → `GONE`;
  - 401/403 → `AUTH`;
  - `AVFoundationErrorDomain` `-11828` (file format not recognized) or `-11829` (failed to parse) → `NOT_AUDIO`;
  - `NSURLErrorDomain` → `NETWORK`;
  - else `OTHER`.
  - Then call `staleStreamFailure`:
    - `"replay"` → `playTrack` the same track again (the cache is updated) with `latestStart.advancing`;
    - `"next"` → play the track again excluding that resolver (add `excludingResolver: String?` to the play path, filtering `ranked`), with `refusal.staleMessage` set;
    - `"startFailed"` → the existing failure path;
    - nil → the existing path.
  - Check `tag == playRequestCount` after the await.
- When AVPlayer reports playing, call `container.staleStreamPlaying(trackId:)`.

- [ ] **Step 1:** Implement.
- [ ] **Step 2:** Build: `xcodebuild build -project /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/stale-stream-source/iosApp/Parachord.xcodeproj -scheme Parachord -destination 'platform=iOS Simulator,name=iPhone 17 Pro,OS=26.5' -derivedDataPath /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/stale-stream-source/iosApp/build`. Expect `** BUILD SUCCEEDED **`.
- [ ] **Step 3:** Confirm the `-11828` / `-11829` mapping with a unit test of the mapping function, if one can be isolated (a pure `staleKind(status:domain:code:)` helper). The probe catches the common case either way.
- [ ] **Step 4:** Commit: `feat(ios): recover a dead stream source and fall through silently (#980)`.

### Task 10: Docs

**Files:**
- Modify: `docs/agents/playback-and-handlers.md`, `docs/agents/plugins-axe.md` ("Plugin Settings + `html5Stream`"), `docs/agents/resolvers-and-metadata.md`, `iosApp/AGENTS.md` (where it describes plug-in streams)

- [ ] **Step 1:** Run `grep -rn -i "html5Stream\|getStreamUrl\|pluginTrackId" --include='*.md' docs/agents iosApp/AGENTS.md README.md` and update every place that now describes old behavior. Cover:
  - the probe and its verdicts;
  - the one attempt per track and plug-in, cleared on play;
  - the replace rule (`replacesSavedSource`) in the cache, `ResolverRetry.merge`, rows and queue;
  - Android's `trackIdFor` order;
  - the silent fall-through and when the stale message shows;
  - the library overlay staying cache-first, and why.

  Write what's true now, not a changelog.
- [ ] **Step 2:** Run the full suites: `./gradlew :shared:testDebugUnitTest :shared:iosSimulatorArm64Test :app:testDebugUnitTest`. Expect PASS.
- [ ] **Step 3:** Commit: `docs: dead stream source recovery (#980)`.
