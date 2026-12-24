# Sharing, Deep Links, Friends & Backup

> Part of the Parachord Mobile development guide. See [CLAUDE.md](../../CLAUDE.md) for core principles, build/worktree rules, KMP rules, common mistakes, and the full domain index.
>
> **Covers:** Outbound sharing (Achordion + Smart Links), Spotify deep links, Friend Follow / Unfollow, and Settings Backup & Restore.

## Outbound Sharing (Achordion + Smart Links)

Long-press / overflow → Share fires the Android share sheet. Post-migration (v0.6.x+) the share URL depends on the entity type:

- **Track / album / artist** → Achordion entity URL (`https://achordion.xyz/<type>/<mbid>`) via `AchordionClient`. Mirrors desktop's `publishSmartLink` / `publishAlbumSmartLink` / `publishArtistSmartLink` in `parachord-desktop/app.js`.
- **Playlist** → `https://achordion.xyz/playlist/<lbMbid>`, keyed on the playlist's ListenBrainz mirror or id. A playlist with neither isn't shareable, and the person is told to sync it to ListenBrainz first.

**A playlist share asks ListenBrainz first (#527, desktop parachord#1265).** Mirrors are created private, so a link would only open for its owner, and one deleted since the last sync wouldn't open at all. `PlaylistShareCheck` (shared, a port of desktop's `playlistShareTarget`) asks `ListenBrainzClient.playlistStatus` with the owner's token, within 4 s: a 404 shows a message, `public: false` shows "Make this playlist public?", and anything unclear (offline, rate limited, slow, no token) shares anyway. Nothing goes public unless the person confirms; cancelling shares nothing. `setPlaylistPublic` reads the collaborators and re-sends them, because a ListenBrainz edit with an `extension` and no `collaborators` silently clears them; if they can't be read, nothing is edited.

Recipients on Slack / Discord / iMessage get a rich Open Graph preview — Achordion renders per-service "Listen on Spotify/Apple Music/SoundCloud" buttons after server-side link resolution.

**Track shares pre-warm Achordion's cache** via `POST /api/track-links/submit` so recipients see fully-resolved per-service links instead of an empty page on first load. Submit gates (all must hold):
1. `recordingMbid` is non-null.
2. At least one streaming source ID (`spotifyId`, `appleMusicId`, `soundcloudId`) is non-blank.
3. Per-session dedup by lowercase MBID — repeat shares of the same track don't re-submit.
4. Auth-failed kill-switch on 401 — flips off for the session so a bad bearer token doesn't spam the backend.

**Client attribution — every Achordion submit MUST send `X-Parachord-Client`.** Achordion records the submitting platform from this header (allowlist `desktop | android | ios`; absent/unknown → `"unknown"`, see its `lib/parachord-client.ts`). There are TWO submit paths and BOTH must send it: the `.axe` plugin fetch sets it from `window.__parachordClient` (`'android'` in `bootstrap.html`, `'ios'` in `IosJsRuntime`), and the **native** `AchordionClient.submitTrackLinks` sends it from `AppConfig.parachordClient` (set `"android"` in `AndroidModule`, `"ios"` in `IosContainer`). The native client originally sent only `Authorization`, so every native submit logged as `"unknown"` (parachord-mobile#237) even though the `.axe` path was attributed correctly. Omitted when blank (server defaults to `"unknown"` anyway). When wiring a new platform, set BOTH its `window.__parachordClient` and its `AppConfig.parachordClient`.

Album and artist shares call entity-link only — **no submit** (matches desktop; submits are recording-keyed).

**Fallback when MBID is missing or the entity-link API errors:** Achordion lookup URL patterns do server-side MusicBrainz search and 302 to the canonical entity page:
- Tracks: `https://achordion.xyz/recording/lookup?artist=&title=`
- Albums: `https://achordion.xyz/release-group/lookup?artist=&title=`
- Artists: `https://achordion.xyz/artist/lookup?name=`

**Bearer token** for Achordion comes from `AppConfig.achordionBearerToken` (BuildConfig field, sourced from `local.properties` or CI secret). Empty token short-circuits cleanly to lookup URLs without calling the API.

**Wiring:** `TrackContextMenuHost` auto-wires share for tracks (every screen that uses the host gets it for free). Album / Artist / Playlist context menus take an optional `onShare: (() -> Unit)?` parameter — every callsite passes it explicitly via `rememberShareAlbumLite`, `rememberShareArtist`, `rememberSharePlaylist`, or `rememberSharePlaylistById`. The "lite" variants skip the per-track URL map (deeplink fallback only) for screens like the artist discography where tracks aren't in scope. The two playlist helpers also host the "Make this playlist public?" prompt (`rememberPlaylistShareFlow`); iOS has `PlaylistShareFlow`.

**Key files:**
- `shared/.../api/AchordionClient.kt` — Ktor client (entity-link + submit)
- `shared/.../share/PlaylistShareCheck.kt` — what a playlist share should do
- `app/.../share/ShareManager.kt` — caller, parallel `coroutineScope` for track shares (entity-link + submit fire concurrently)
- `app/.../share/ShareSheet.kt` — `openShareSheet` + `rememberShareXxx` Composable helpers
- `app/.../ui/components/{Track,Album,Artist}ContextMenu.kt`, `app/.../ui/screens/playlists/PlaylistsScreen.kt` (PlaylistContextMenu)
- `parachord-desktop/plugins-src/achordion/implementation.js` — reference implementation (the desktop repo has no `.axe`; it's generated from `plugins-src/`)

## Deep Link Handling

### `parachord://playlist/<id>`

Opens the saved playlist with that id when there is one, else the id is taken as a ListenBrainz weekly playlist and opens the weekly page, on both apps (Android `DeepLinkViewModel` → `DeepLinkNavEvent.WeeklyPlaylist`, route type `Routes.WEEKLY_LINK_TYPE`; iOS `RootView.navPlaylist`). The weekly page then learns its kind from its header (`weeklyPlayType`, see `library-home-and-discover.md` → "Unfinished contexts").

### Spotify Branch.io Referrer Format

Spotify's link sharing wraps real URLs in a Branch.io referrer: `spotify://open?_branch_referrer=<gzip+base64 data>`. The compressed payload contains `$full_url=https://open.spotify.com/artist/xxx`. `DeepLinkHandler.parseSpotifyUri()` detects this format, decompresses via `GZIPInputStream(Base64.decode(...))`, extracts the `$full_url` parameter, and routes it through `parseSpotifyUrl()`.

### Spotify URL Resolution

Spotify URLs contain opaque IDs (`/artist/4Z8W4fKeB5YxbusRwVAqVK`) with no human-readable name. `ExternalLinkResolver.resolveSpotifyArtist()` calls `GET /v1/artists/{id}` to get the name, then navigates to the artist page. Requires a valid Spotify access token — if missing, shows a helpful error directing the user to connect Spotify in Settings.

## Friend Follow / Unfollow

`FriendsRepository.addFriend(...)` and `removeFriend(...)` both call into the source service to keep the follow graph consistent across Parachord clients (so a friend added on Android shows up on desktop's friends list and vice versa).

**Token source rule:** ListenBrainz follow / unfollow uses `SettingsStore.getListenBrainzToken()` — the same scrobbler-config token, NOT a separate meta-service token. Cross-platform consistency rule: both platforms must read from the same persistence key.

**Following someone you don't follow yet.** A Recommendations Listener (and any other person who isn't a saved friend) opens as an unsaved profile: the friend page's id is `unsavedFriendId(service, username)`, `FriendsRepository.profileFriend` builds the profile without saving it, and its Follow button calls `follow(service, username)`, which saves the friend and follows on ListenBrainz as above. iOS's profile (`FriendProfileScreen`) shows the same Follow button for an unsaved person, through `IosContainer.followProfile`; on success the saved friend replaces the unsaved one.

**Last.fm has no follow API.** Last.fm deprecated `user.addFriend` / `user.deleteFriend` in 2018 (returns `Method "user.addFriend" is deprecated`). Local-only add / remove. The Last.fm-side state is whatever's already in the user's Last.fm follows; we can't change it via the API.

**Removal stickiness — `deletedFriendKeys` allowlist.** Last.fm has no unfollow API, so a removed Last.fm friend would re-appear on the next `syncFriendsFromServices` cycle from the user's still-active Last.fm follows. `SettingsStore.deletedFriendKeys` (CSV-encoded `Set<String>` in `KvStore` under `DELETED_FRIEND_KEYS`) carries the allowlist. `removeFriend` adds `"<service>:<username.lowercase>"` to the set; `addFriend` removes it; `syncFriendsFromServices` checks before re-inserting. Applied to **BOTH services** (LB too — even though LB has a working unfollow, a user-removed friend shouldn't sneak back through any periodic re-sync path).

**A hidden Last.fm profile is a state, not an error (desktop parachord#1140).** With "Hide recent listening information" on, `user.getRecentTracks` answers 403 + error 17 to everyone but the owner (signing doesn't help; top tracks/artists/loved still answer). `LastFmClient.getUserRecentTracks` throws `LastFmHiddenListeningException` for it; `FriendsRepository` records `Friend.hidesListening` (the `friends.hidesListening` column, set on 403/17, cleared by the next successful fetch, written only on change). Friend cards show "Listening hidden" instead of a stale track, and the friend's Recent tab says why instead of "No recent listening activity".

**Last.fm refresh log-spam guard & cooldown.** Every 2-minute `refreshAllActivity` cycle fans out one `getUserRecentTracks` call per friend. It is serialized by a mutex and enforces a 30 s cooldown (`ACTIVITY_REFRESH_COOLDOWN_MS`, bypassed when `force = true`) so concurrent phone/tab/car warm-up callers don't double requests. With 60+ Last.fm friends, the rate-limit gate trips after a handful of calls and every remaining call throws `LastFmRateLimitedException` synchronously. A refused API key (`LastFmUnavailableException`, #718) fails every call the same way. Both are logged at debug, and `refreshAllActivity` tracks a per-cycle flag so the cycle's remaining Last.fm friends are skipped after the first one (one request, then none). Their cached tracks stay as they were. `refreshFriendActivity` (one friend: a profile, the Friends screen) never throws either; only the cycle's internal refresh rethrows them. ListenBrainz friends are unaffected (separate API + separate gate).

**Key files:** `shared/.../repository/FriendsRepository.kt#followOnService` / `unfollowOnService` / `syncFriendsFromServices` / `refreshAllActivity`, `shared/.../settings/SettingsStore.kt` (the `DELETED_FRIEND_KEYS` family).

## Backup & Restore (Settings › Backup)

One tab, two buttons, both through the system file picker, and **one file that holds
everything this app stores**. A backup is a single passphrase-encrypted,
compressed file; a restore replaces all of it, behind a confirmation that says
so plainly. The rules and the format are shared (`shared/.../backup/`), so a
file made on a phone restores on another phone and on an iPad; only the
encryption/compression primitives are platform code, and their test vectors
pin both to the same standard.

**What a backup holds** — every database table (`sqlite_master` is the list, not
code, so a table added later is carried without touching the exporter): the
collection, playlists and their tracks, friends, AI chats, search history, and
the whole sync state (links, sources, baselines, N-way tokens, the hydration
cache). Then every settings key with its type, every sign-in and API key
([`SecureTokenStore.keys`](../../shared/src/commonMain/kotlin/com/parachord/shared/store/SecureTokenStore.kt),
added for this), the song, album and artist removal tombstones (each kind its
own frame; an older build reads past the album and artist ones), and the downloaded `.axe`
plug-in updates. **The playback queue is deliberately left out** — it names
files and streams this device may not have (`BackupRules.notBackedUpKeys`).
Caches (resolver results, covers, charts, recommendations, a server's library)
are never in a file; a restore **clears** them (`BackupRules.derivedCacheFiles`,
Android `BackupCaches`, iOS `IosBackupCaches` plus the shell's image caches), or
the restored library would come back wearing the old one's artwork.

**The file.** `.pcbackup`, magic `PCBK`, one short header then frames
(`BackupFormat`). Each frame is zlib-compressed then encrypted with
AES-256-CTR and authenticated with HMAC-SHA256 over the frame name, both
length fields, the nonce and the ciphertext, under a key from
PBKDF2-HMAC-SHA256 (600,000 iterations, 16-byte salt, recorded in the file so a
higher future work factor still opens old files; a work factor above
`MAX_ITERATIONS` is refused, since no tag can police a number read before the
key exists, and a corrupt one would hang the open for hours). The frame's name is authenticated with it, so frames can't be
reordered or relabelled, and the last frame ("end") carries the frame and row
counts, so a dropped or duplicated frame is a refusal rather than a smaller
restore than the file holds. Desktop's migration plan
(`parachord/docs/plans/2026-06-28-legacy-to-nway-sync-migration.md`) wants the
same versioned JSON; the plain fixed layout is what it can adopt.

- **Android** uses JCE (`PBKDF2WithHmacSHA256`, `AES/CTR/NoPadding`, `HmacSHA256`)
  and `java.util.zip`. **iOS** uses CommonCrypto (`CCKeyDerivationPBKDF`,
  `CCCryptorCreateWithMode` in CTR mode, `CCHmac`, `CCRandomGenerateBytes`) and
  zlib's `compress2`/`uncompress2` — **not** Foundation's
  `NSData.compressedDataUsingAlgorithm`, whose "zlib" is a bare DEFLATE stream
  Android couldn't read. CommonCrypto as bridged into Kotlin/Native has no GCM,
  which is why the construction is encrypt-then-MAC.
- **`BackupArchiveTest` pins every primitive to its published vector** (RFC
  7914's PBKDF2, RFC 4231's HMAC, NIST SP 800-38A's CTR-AES-256) and inflates a
  zlib stream written by Android — that's what makes a file portable. It runs
  on the JVM and on iOS.

**A restore replaces, in this order:** validate the manifest (format version,
and refuse a *newer* database schema than this build's), then empty every table
and insert the file's rows **inside one SQLDelight transaction**
(`ParachordDb.transactionWithResult`, not a raw `BEGIN`, so it can't collide
with a transaction another thread holds on the same connection), then commit;
only after the commit do the settings, sign-ins, tombstones and plug-ins get
applied. Anything that fails before the commit rolls back and leaves the app as
it was — a truncated file, a wrong passphrase (caught by the first frame's MAC
before anything is touched) and a `db/<table>` this build doesn't have (its rows
would otherwise be dropped without a word). **After the commit it is no longer
all-or-nothing:** each later step is tried on its own and a failure comes back
as `BackupRestoreResult.incomplete`, shown as "your library was restored, but
not all of the settings could be saved", never as a failed restore.

**A restore is the one thing that writes over the running app**, so both apps
first stop what belongs to the library being replaced: the queue is emptied
and playback stops (Android `PlaybackController.stopAndClear` + `clearQueue`
before the service runs, iOS `QueuePlaybackCoordinator.stopAndClear` +
`clearQueue`) — clearing the queue alone left the old track playing and being
re-saved by `QueuePersistence`,
because `QueuePersistenceStore` would otherwise keep saving the old queue and
bring it back on the next launch. Android then restarts immediately; iOS can't
restart itself, so `IosBackup.restartPending` goes true, `RootView` dismisses
Settings and covers the app with `BackupRestoreCompleteCover` (an overlay, not a
second `fullScreenCover` — that one is ignored when Settings is already
presented) and its three periodic loops (friend refresh, sync, hosted polling)
return instead of writing the old in-memory library back over the restored rows.
Android's dialog offers "Later" too, and then the tab keeps saying to reopen.

**Settings a restore must not touch** (`BackupRules.keptKeys` / `keptPrefixes`):
one-time repair markers (`_migration_v1`, `migration_*`,
`local_album_rows_dropped_713`, `local_tags_rescan_713`, the purge markers,
`sync_data_version` — restoring an older one would re-run a repair over the
restored rows), the sync engine's mode (`sync_engine_mode`, `nway_enabled`,
`nway_propagate` — desktop's rule: a restore never switches engines), this
device's Spotify Connect id, and the persisted Spotify rate-limit cooldown
(another device's cooldown would silence Spotify here for hours).
Also kept: iOS's `plugin_active_seeded_<id>` (losing it re-seeds a plug-in the
person had turned off) and `keychain_accessibility_v2`.
`KvStore.replaceAll` writes the file's values key by key (so observers re-emit)
and removes what this device has that the file doesn't, except those keys. On
Android the restore's writes use `commit()`, not `apply()` — the app exits a
moment later and a queued write would go with it.

**A full restore is not a reliable undo for playlist damage that sync caused**
(#925). It puts the sync state back too — links, sources, baselines, tokens — so
the next sync pulls or merges the damaged remote copies straight back in. That
is why the backup tool is described as "everything this app stores", never as a
rollback; a real rollback for playlists needs the per-playlist restore #925
asks for, which reuses this file's reader and saves the playlist as a local
edit so the fix syncs out.

**After a restore the app has to start over.** A running process holds the
playback engine's track, each repository's lists and the plug-in manager's
configs, none of which a swap of the database can update. Android restarts
itself (`AppRestart`: a fresh task then exit); **iOS has no sanctioned way for
an app to restart**, so the tab says to close and reopen Parachord. This is the
platform difference to know about.

**Everything both apps show comes from `BackupCopy`** — every string, the
suggested file name (`suggestedFileName`), the passphrase rule
(`canUsePassphrase`), the backup's own date (`madeOn`) and the line for a failed
open or restore (`messageFor`, off typed reasons: `BackupPassphraseException`,
`BackupFileException.reason`). Neither app sniffs an exception's message.

**Where it lives:** `shared/.../backup/` (`BackupFormat`, `BackupArchive`,
`BackupCrypto` expect/actual, `BackupDatabase`, `BackupService`,
`BackupPluginFiles`, `BackupRules`, `BackupCopy` — every word), plus
`shared/.../store/KvSnapshot.kt` (`KvSnapshotter`, the typed whole-store read a
backup needs and `ObservableSettings` can't give). Android: `BackupSettingsTab`
+ `BackupViewModel` (`Settings › Backup`, `ActivityResultContracts.CreateDocument`
/ `OpenDocument`), `BackupCaches` and `AppRestart`. iOS: `BackupTab`
(`iosApp/Parachord/BackupSettingsView.swift`) over `IosBackup`
(`shared/iosMain`), `.fileExporter` / `.fileImporter`.
`BackupServiceRestoreTest` (`shared/src/androidUnitTest`) runs a whole export →
wipe → restore over a real SQLite database, and — being inside the module, where
the archive's writer is visible — forges the files a restore must refuse (a
dropped frame, a table this build lacks, a newer schema). It lives there rather
than in `:app` for that reason. `BackupSettingsTest` covers the settings
encoding, the page/column rules, the kept keys and the shared copy helpers;
`BackupArchiveTest` the format and the crypto vectors.
