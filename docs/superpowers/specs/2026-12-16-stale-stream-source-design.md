# A dead stream source heals instead of failing forever (#980)

Port of desktop's fix, Parachord/parachord#1770 (desktop `bb79cb3`), to Android and iOS.

## Why

A self-hosted music server (Subsonic and Navidrome, later Plex or anything `html5Stream`) gives every song a new id when it rescans its library. The id saved on a track then names nothing.

`stream.view` still answers HTTP 200, but the body is an XML error document (`code 70, data not found`, `Content-Type: application/xml`). The player can't decode it, and the track fails every time it's played. Nothing on either app asks the plug-in again, so the dead id stays saved.

On desktop, a third of one user's cached sources and 19 of 25 sampled Collection rows were dead.

## How the apps behave today (main at `32adb5a7`)

- **No check before playing.**
  - Android passes the plug-in's URL straight to ExoPlayer (`PluginStreamHandler.createMediaItem`).
  - iOS passes it to AVPlayer (`PlaybackRouter.playPluginStream` → `IosContainer.pluginStream`).
- **The error path stops; it never re-resolves.**
  - Android: `PlaybackController.onPlayerError` → `onLocalPlayerFailed`.
  - iOS: `ContentView.avPlaybackFailed`.
  - Both stop on the track (`PlayFailure.PLAYER_ERROR` always stops). Play asks for the same dead id again.
- **A new id for a plug-in that already has a source is never taken.**
  - Android's `ResolverRetry.merge` keeps the existing source.
  - iOS's `IosTrackResolverCache` never re-asks a resolver that already has one.
  - `withLibrarySources` lets a cached source win over the plug-in's library row (kept; see §9).
- **Android reads the row's id first.** `PluginStreamHandler.trackIdFor` prefers the track's own `sourceUrl` placeholder (`subsonic:track:<id>`) over the source cache. iOS already prefers the cache's `pluginTrackId`.
- **Saved rows never change.** The `sourceUrl` of a Collection track and the `trackSourceUrl` of a playlist row keep the placeholder they were saved with. The id backfill only fills empty Spotify, Apple Music and SoundCloud ids.
- **No "advancing" flag outlives the play call.** Android's `advancing` is only a `playTrackInternal` parameter; iOS's `latestStart` doesn't record it.
- **Only one force-ask exists.** The shared `ResolverCoordinator.resolveSingle` asks one plug-in live with no cache. Only iOS calls it today.
- **No 24-hour re-check exists on mobile,** so desktop's change to `sourcesChangedOnRecheck` has nothing to port to.

## Goals

1. A track whose saved plug-in id is dead plays the plug-in's current source, usually without the person seeing a failure.
2. The new id replaces the dead one everywhere the app saved it, so the next play doesn't pay for the recovery again.
3. Android and iOS behave the same, with the decisions in `shared/commonMain`.
4. When there is no new source, the track plays from its next source, without a notice; if there is none, the person is told what happened (the new message), not "couldn't decode".

## Non-goals

- A periodic re-check of resolved sources (mobile has none; adding one is a separate change).
- An expiry for iOS's resolver cache (it has none; a separate change).
- Widevine and DRM streams, and Amazon's plain-stream fallback. Desktop skips its probe for `drmFallback`, and so do we. The probe and recovery apply only to `html5Stream` plug-ins.
- Plain `http://` servers (`PluginStreamUrl.isPlayable` stays https-only).

## Anti-goals

- **A wrong "gone" that costs every play a round trip.** "Gone" is only a verdict when the server clearly says so; anything unclear plays as before.
- **A loop.** A plug-in that answers a different id on every call must get one attempt per track and plug-in, not one per play.
- **A stream URL or credential reaching a log line or disk.** The probe's URL carries the plug-in's token and salt, so it gets the same handling as today's stream URL.

## Approaches considered

1. **Port all four parts, with the logic shared (chosen).** The probe, the recovery rules, the attempt memory, the source identity and the message live in `shared/commonMain`. Each platform adds only its error-code mapping, its cache write and the call sites. One implementation and one test suite: the CLAUDE.md rule, and the shape desktop's fix already has (pure helpers plus engine glue).
2. **Recovery in the error path only, no probe.** Smaller, but the person sees every dead track start, fail and restart. It also leans entirely on each platform's player reporting the XML body as a recognizable error, and that differs between ExoPlayer and AVPlayer. Rejected: the probe is what makes the fix invisible, and it's cheap (one HEAD, at most 2 s).
3. **Native recovery inside each platform's player layer.** Two copies of the same rules. Rejected by the shared-code rule.

## Design

### Shared (`shared/commonMain`)

**1. The verdict rule and the probe** (new `playback/StreamUrlProbe.kt`)

`streamVerdictForResponse(status: Int, contentType: String?): StreamVerdict` is a direct port of desktop's function, with `StreamVerdict` = `AUDIO`, `GONE` or `UNKNOWN`:

- 404 or 410 → `GONE`.
- Any status outside 2xx → `UNKNOWN`.
- 204 or 205 → `UNKNOWN`.
- Content type (before `;`, trimmed, lowercased) that is empty or `*/*` → `AUDIO`.
- `application/octet-stream` or `binary/octet-stream` → `AUDIO`.
- A document type → `GONE`. The pattern is desktop's `DOCUMENT_TYPE`: `^(?:text/|application/(?:xml|xhtml\+xml|json|problem\+json|html\+xml|html))`, case-insensitive. Desktop's source has `html+xml` with an unescaped `+`; the port escapes it, since the intent is the literal type. That's my call, and it's noted in the tests.
- Anything else → `AUDIO`.

`class StreamUrlProbe(httpClient: HttpClient)` has `suspend fun verdict(url: String, timeoutMs: Long = 2_000): StreamVerdict`:
- one `HEAD` with `Cache-Control: no-store`, following redirects;
- the whole call inside `withTimeoutOrNull(timeoutMs)`;
- never throws: any exception (offline, TLS, DNS) or a timeout is `UNKNOWN`. Rethrow `CancellationException`.

It uses the shared Ktor client (User-Agent included).

The URL is a credential, so nothing in the probe may log it unredacted. The shared client's debug `Logging` redacts only `SecretRedaction.SECRET_QUERY_PARAMS`, which lacks Subsonic's `p` (legacy password) and a few of `PluginStreamUrl`'s params. The builder adds `PluginStreamUrl`'s secret params to what `SecretRedaction` redacts. Adding to the shared list is safe, since it only hides more. A test pins that a probe URL's `t`, `s` and `p` values never appear in a log line.

**2. Source identity and the three rules** (new `resolver/SourceIdentity.kt`)

- `sourceIdentity(source: ResolvedSource?): String` is empty for null or `noMatch`.
  - Otherwise it's the first non-empty of: `pluginTrackId`, the id parsed from a `<resolver>:track:<id>` url (`parsePluginTrackUrl`), `spotifyUri`, `spotifyId`, `appleMusicId`, `soundcloudId`, `url`.
  - Failing all of those, it's `title|artist|album` when there's a title, else empty.
  - This mirrors desktop's `sourceBlockId` order, mapped to `ResolvedSource`'s fields.
- `replacesSavedSource(saved: ResolvedSource?, update: ResolvedSource?): Boolean` is a port of desktop's:
  - false when there's no update;
  - true when nothing is saved (a no-match answer included);
  - otherwise true only when the update has an identity and it differs from the saved one.
  - A no-match answer never replaces a real source. A real source does replace a saved no-match.
- `recoveredStreamSource(failed: ResolvedSource?, answered: ResolvedSource?): ResolvedSource?` returns the answer only when it's a found, non-`noMatch` source whose identity is non-empty and differs from the failed one.
- `staleSourceAttemptKey(trackId: String?, artist: String?, title: String?, pluginId: String?): String?` is `"<trackId>|<pluginId>"`, or null when any part is blank.

**3. The attempt memory** (new `playback/StaleStreamRecovery.kt`)

`class StaleSourceAttempts` is a `Mutex` plus a `MutableSet<String>`, held as a singleton per app for the process lifetime (desktop's "for the session"). It has:
- `suspend fun begin(key: String): Boolean`: false when the key is already present, else adds it and returns true;
- `suspend fun markAsked(key: String)`;
- `suspend fun clearTrack(trackId: String)`: removes every key starting `"$trackId|"`. Called when a track actually starts playing, so a later rescan can be recovered again.

**4. The recovery** (same file)

`class StaleStreamRecovery`, built with:
- `attempts: StaleSourceAttempts`;
- `resolveSingle: suspend (pluginId, artist, title, album) -> ResolvedSource?`: the shared `ResolverCoordinator.resolveSingle`, with no cache, asking that one plug-in;
- `saveRecovered: suspend (key: String, failed: ResolvedSource?, fresh: ResolvedSource) -> Unit`: the platform's cache write plus the row rewrite (below).

It has `suspend fun reask(trackKey: String, failed: ResolvedSource?, pluginId: String, artist: String, title: String, album: String?): ResolvedSource?`. This:
- calls `resolveSingle`;
- applies `recoveredStreamSource`;
- calls `saveRecovered` when there's a fresh source;
- returns the fresh source, or null.

A `resolveSingle` that throws (the plug-in couldn't answer) returns null and is logged without the URL. The caller tells "couldn't answer" from "no match" by a second return value: the builder returns a small sealed result, `Recovered(source)`, `NothingNew` or `CouldNotAsk`, so the platform can record `NO_SOURCE` versus `START_FAILED` (see Failure handling).

**5. The check before play** (same file)

`suspend fun checkBeforePlay(url, trackKey, failed, pluginId, artist, title, album, trackId, streamUrlFor: suspend (ResolvedSource) -> String?): PreflightResult`. It:
- runs the probe;
- on `GONE`:
  - runs `reask`;
  - on a fresh source, asks `streamUrlFor(fresh)` for its URL;
  - with no fresh source, marks the attempt key asked.

`PreflightResult` is one of:
- `Play(url, source)`: the original URL and source (verdict `AUDIO` or `UNKNOWN`), or the fresh ones;
- `Gone(couldNotAsk: Boolean)`: the server said the source is gone and the plug-in named nothing new (or couldn't be asked). Unlike desktop, which plays the dead URL anyway and lets the element's error report it, mobile never hands a URL it just judged gone to the player: the platform fails the play right here, with the outcome in "Failure handling". Same result, one fewer failed load, and the failure is classified in one place;
- `NoUrlForFresh(source)`: the plug-in named a new source but gave no URL. The dead URL must not be played; the platform treats this exactly as its existing "no stream URL" settings failure.

**6. The error classification** (same file)

`enum class StreamFailureKind { NOT_AUDIO, GONE, AUTH, NETWORK, OTHER }` and `fun recoversStaleSource(kind: StreamFailureKind, online: Boolean): Boolean = online && (kind == NOT_AUDIO || kind == GONE)`.

Each platform maps its player's error to a kind (below). The rule of which kinds recover lives here.

**7. The message** (`playback/PlayFailure.kt`, beside `checkPluginSettingsMessage`)

`fun staleStreamSourceMessage(serviceName: String): String` returns desktop's text, with the service name:

> The <Service> server answered without audio. The song may have been removed from the server, or the server may have rescanned its library since this track was saved. If it keeps failing, check the server's details in Settings › Plug-Ins.

Desktop says "song". Our copy rule says track, so the mobile text reads "The track may have been removed from the server". That's my call; desktop gets a note in the ticket question below.

**8. Saved rows** (`Track.sq`, `PlaylistTrack.sq` and their DAOs)

Two new queries, exposed on the DAOs and called from `saveRecovered`:
- `replacePluginSourceUrl`: `UPDATE tracks SET sourceUrl = :new WHERE resolver = :resolver AND sourceUrl = :old`;
- `replacePluginTrackSourceUrl`: the same on `playlist_tracks.trackSourceUrl` / `trackResolver`.

They swap exactly the dead placeholder (`pluginTrackUrl(pluginId, oldId)` → `pluginTrackUrl(pluginId, newId)`) and nothing else. They don't touch `locallyModified` or any sync timestamp: a plug-in id is local routing, not playlist content, and it must not trigger a push.

**9. The library overlay is unchanged.** `withLibrarySources` keeps letting a cached source win over the plug-in's library row. The library isn't fresher than a recovery: between its daily full reads (`PluginLibrary.FULL_EVERY_MS`) it only adds new rows to the old ones and serves the first row per resolver, so for up to a day after a rescan it can still hold the dead id. If the library won, it would override every recovery and each play would pay for it again. A cached dead id under a fresh library row is caught by the probe like any other.

### Android

- **`PluginStreamHandler.createMediaItem`** calls `checkBeforePlay` after `getStreamUrl` and the `isPlayable` check.
  - `streamUrlFor` rebuilds the track JSON with the fresh `pluginTrackId` and source and calls `pluginManager.getStreamUrl`.
  - `NoUrlForFresh` throws `PluginStreamStartException(settingsMessage)`, as a null URL does now.
  - The cache key (`PlaybackCacheRules.buildStreamCacheKey`) uses the id that actually plays.
- **`trackIdFor`** reads the cache's `pluginTrackId` for the resolver first, then the row's placeholder. This is iOS's order, and the cache is what a recovery updates. The track JSON's `trackId` and `pluginTrackId` come from the same source.
- **`TrackResolverCache`** gains `replaceSource(key, fresh)`. It replaces the entry for `fresh.resolver` in that key's list (using `replacesSavedSource`), re-ranks with `resolverScoring`, stores and persists.
  - `ResolverRetry.merge` adopts `replacesSavedSource` for a resolver it already holds, so a retried answer with a new id isn't dropped.
- **`saveRecovered`** (Koin-wired) does three things: `replaceSource`, the two row queries, and a rewrite of the queue's copies of the track (`QueueManager` entries with that track id get the new `sourceUrl`).
- **The player-error path** (`onPlayerError`, html5Stream branch, before `onLocalPlayerFailed`) maps the error:
  - `PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED` / `ERROR_CODE_PARSING_CONTAINER_MALFORMED` → `NOT_AUDIO`;
  - `ERROR_CODE_IO_BAD_HTTP_STATUS` with 404 or 410 → `GONE`;
  - 401 or 403 → `AUTH` (the existing settings message);
  - the network codes → `NETWORK`;
  - else `OTHER`.
  - It runs recovery only when the item hadn't started playing, `recoversStaleSource(kind, online)` holds, and `attempts.begin(key)` succeeds.
  - On a fresh source, it replays the track with the new source (no history entry; the failed play already wrote one).
- **The advancing flag:** `PlaybackController` records the current play's `advancing || spinoffMode` alongside the track id when the play starts (`playTrackInternalUnsafe`). The error path reads that stored value, never a live flag.
- **Resetting the attempt:** when ExoPlayer reports that the track is playing, `attempts.clearTrack(track.id)`.

### iOS

- **`IosContainer.pluginStream`**, for an `html5` plug-in only, calls `checkBeforePlay` after a `Play` outcome. `streamUrlFor` is the existing `requestStreamUrl` → `PluginStreamReplies.parse` → `pluginStreamOutcome` path for the fresh source. `NoUrlForFresh` returns `IosPluginStream(SETTINGS, …)`. `IosPluginStream` gains the fresh source (or its `pluginTrackId`) so Swift can update its cache and queue.
- **`IosTrackResolverCache.swift`** gains `replace(key:source:)` with the same rule (it calls a shared helper that takes the list and the fresh source and returns the re-ranked list). The forced re-ask goes through the shared `reask`, never through `pump`'s "already has a source" guard.
- **`saveRecovered`** has three parts:
  - the row queries run in shared Kotlin;
  - the cache replace and the queue copy run in Swift;
  - one Swift callback is passed in through `IosContainer`.
- **`avPlaybackFailed`** (`started == false`, html5Stream resolver) maps the error:
  - `failedHttpStatus` 404 or 410 → `GONE`;
  - 401 or 403 → `AUTH`;
  - an AVFoundation "file format not recognized" or "failed to parse" error → `NOT_AUDIO`;
  - otherwise `NETWORK` or `OTHER`.
  - The builder confirms which code AVPlayer gives a 200 XML body, using a local test server or a unit test of `IosAVPlayer.reportFailure`. The probe catches most cases first either way.
  - It then runs the same recovery as Android.
- **The advancing flag:** `latestStart` gains `advancing` (set in `playTrack`), and the error path reads it from there.
- **Resetting the attempt:** when AVPlayer starts playing a track, call `clearTrack`.

### Failure handling

**A dead source with nothing new is a refused source** (the person's choice, 2026-12-16; desktop doesn't fall back). It happens in three ways:
- the check before play returns `Gone`;
- the error path's recovery finds `NothingNew`;
- the error path sees a stale-kind failure (`recoversStaleSource` holds) whose attempt is already used.

All three are handled the way each app already handles a refused embed:
- **Android:** `playFromOtherSource(track, excluded = pluginId, advancing)`, with **no notice**. When nothing else can play it, the shared `unplayableTrackOutcome` with `PlayFailure.EMBED_REFUSED` and `refusedMessage = staleStreamSourceMessage(serviceName)`. That's skipped while advancing or in a spinoff, and stopped on otherwise. Same shape as `playAfterEmbedRefused`.
- **iOS:** `playPluginStream` returns `.next`, so `PlaybackRouter.play(ranked:)` tries the next ranked source, with **no notice** (no `onRefused` call). When no source is left, the existing no-playable-source outcome shows `staleStreamSourceMessage`.

The fall-through is silent on purpose (the person's call, 2026-12-16). Nobody picked the plug-in's source: the app plays the best available one by the person's priorities, and a source whose server no longer has the track simply isn't available. The embeds' "<Service> can't play this track here. Playing via X." notice (`PlaybackMessages.playingViaInstead`) is not used. The log line records that the server's copy was gone (redacted, no URL). The stale message appears only when nothing else plays.

The rule that `NothingNew` and an already-used stale attempt both mean "refused, try the next source" is one shared function, so both apps call it rather than each deciding.

The dead source stays in the cache. Its attempt is spent for the session, so a later play costs one HEAD (`Gone`, no re-ask) and then falls through. Dropping it could bring it back on the next resolve if the plug-in's search still lists the old id.

`CouldNotAsk` (the plug-in threw or timed out) is not a refusal: `START_FAILED` stops on the track with the generic message, as today.

Offline is never a recovery: `recoversStaleSource` is false, and the existing offline handling runs.

A recovery that succeeds shows no message.

A play superseded while the probe or the re-ask is running is abandoned. Each platform already has a supersede check (Android `playsBegun` / the generation in `playTrackInternal`; iOS `playRequestCount`); the builder checks it after each await, as desktop does.

## Tests

- **Shared (JVM and `iosSimulatorArm64Test`)**, ported from desktop's `tests/renderer/stream-url-probe.test.js` and `stale-source-recovery.test.js`:
  - the verdict table, including the issue's exact response: 200 with `application/xml` → `GONE`; `audio/mpeg`, `application/octet-stream` and no type → `AUDIO`; 404 / 410 → `GONE`; 401 / 403 / 405 / 501 / 500 / 204 → `UNKNOWN`;
  - the probe with a Ktor `MockEngine`: a timeout and an exception are `UNKNOWN`; the request is a HEAD;
  - `sourceIdentity`, `replacesSavedSource` (no-match never replaces, a real source replaces a miss, the same id is no change) and `recoveredStreamSource` (the same id again → null);
  - the attempt key and memory: one attempt, cleared on play;
  - `checkBeforePlay` with fakes: gone → fresh URL; gone and nothing new → `Gone` and the key marked asked; gone with the key already asked → `Gone` with no re-ask; gone and fresh but no URL → `NoUrlForFresh`; unknown → the original URL;
  - the shared refused rule: `NothingNew` and a used stale attempt are refusals, `CouldNotAsk` is not;
    - the redaction of `t`, `s` and `p`;
  - the row queries swapping only the matching placeholder.
- **Android unit:** `trackIdFor` reading the cache first; the error-code mapping; `ResolverRetry.merge` replacing a changed id; `KoinModuleVerifyTest` stays green.
- **iOS:** the Swift build in the simulator; the error mapping where it can be unit-tested in Kotlin.

## Docs to update in the same change

- `docs/agents/playback-and-handlers.md`: the probe and recovery, under playback routing for html5Stream.
- `docs/agents/plugins-axe.md`: "Plugin Settings + `html5Stream`".
- `docs/agents/resolvers-and-metadata.md`: the replace rule and the force re-ask.
- `iosApp/AGENTS.md`, where it describes plug-in streams.

## Verification the issue asks for

On a device: rescan a Navidrome library, then play a track saved before the rescan. It should play without a visible failure, and a second play should use the new id with no probe re-ask. We have no Navidrome server, so this waits for someone who does. theli-ua reported the desktop bug, so the PR asks them. The tests use the issue's exact response.

## Left to the builder

- Exact file placement within the named packages, and the names of the sealed results.
- How each platform passes "online" into `recoversStaleSource` (Android `NetworkMonitor`, iOS its existing reachability check).
- The AVFoundation error codes for `NOT_AUDIO` (confirm by test).

## Desktop follow-up to ask about

Three possible desktop tickets:
- whether desktop's `DOCUMENT_TYPE` `html+xml` should escape its `+`;
- the "song" wording in the new message (our copy rule says track);
- falling through to the track's next source when the plug-in has nothing new (mobile does; desktop skips or stops).

I'll ask before filing any.
