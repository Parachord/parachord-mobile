# A plug-in's library in the Collection, and its playlists (#872)

Parity with desktop Parachord/parachord#1515 (steps #1691, #1692, #1693, #1694).
Issue: Parachord/parachord-mobile#872 and its two comments.

## Why

A person who keeps their music on a server (Navidrome or another Subsonic server,
Jellyfin through Subfin, later Plex) wants that music in Parachord's Collection
next to what they saved on streaming services and the files on the phone,
without importing or hearting 20,000 tracks. Desktop shipped this in 0.9.15;
mobile has to match it so the two show the same Collection and neither corrupts
the shared remote state.

## The invariant

**A row that's in the Collection only because a server has it is never saved.**
It is never written to the `tracks`, `albums` or `artists` tables, never hearted,
never followed, and no library sync, love push or scrobble backfill ever sends
it. Only the person's own heart, follow or save saves it, through the paths that
exist today. If this breaks, a server library becomes thousands of saved tracks,
the next push sends them to Spotify, Apple Music, ListenBrainz and Last.fm, and
desktop pulls them back (the #705 failure, at server scale).

## Goals

- **Phase 1, Subsonic (does all the host work).** A plug-in that declares
  `capabilities.library` and implements `getLibrary` gets its library into the
  Collection's Songs, Albums and Artists on Android and iOS, merged with saved
  music and local files as one more feed of #713's merge. Subsonic 0.5.0, already
  bundled on both apps, is the first.
- A "Show my library in the Collection" switch in the plug-in's sheet.
- A cache so the rows show at startup and while the server is off, refreshed with
  desktop's timing.
- Library rows never set off the library-wide resolve.
- **Server playlists.** A plug-in that declares `capabilities.playlists` lists its
  playlists in its sheet with Import buttons; an import is an ordinary playlist
  link import, including Subsonic's `subsonic:playlist:<id>` links.
- **A kept-updated playlist whose source is gone becomes a snapshot** (desktop's
  `isSourceGone`), which mobile doesn't have yet.
- **Phase 2, Plex.** Lift Plex's `capabilities.mobile: false` and verify Plex end
  to end on both phones. No host code should be needed beyond phase 1.

## Non-goals

- Server stars or favorites becoming loves (desktop #1559, mobile #861).
- Scrobbling plays back to the server (#728).
- Server covers: the server's cover URLs carry its token, so covers come from the
  normal album-art pipeline only.
- Background refresh while the app isn't running (desktop doesn't either).

## Anti-goals (a failure even if it works)

- Any server row in a saved table or a push payload.
- A server outage that empties the Collection.
- A credential (password, token, salt, server-token cover URL) in the cache file,
  the resolver cache, a log line or a saved playlist's cover.
- A search per server track on every service.

## Approaches considered

- **A. A cache file beside the database, never in it (chosen).** Rows live in
  memory and in a JSON cache per plug-in, the Collection merge reads them as a
  feed, and each server track's source is added to the track's sources from an in-memory overlay. "Never saved"
  holds by construction because every sync and push reads the `tracks` table. A
  straight port of desktop's `plugin-library.js`. Cost: a 50k-track library is a
  ~20 MB file read at startup off the main thread, and the merge grows.
- **B. A separate database table.** Cheaper memory for huge libraries; costs a
  migration on both apps and drifts from desktop. Worth it only for libraries of
  hundreds of thousands of tracks.
- **C. The `tracks` table with `inCollection = 0`.** Ruled out: every sync, push,
  sweep and count reads that table, so keeping server rows out of all of them is
  a guard that would drift.

## Design

### Shared (commonMain), a port of desktop's `src/renderer/lib/plugin-library.js`

New file `shared/.../library/PluginLibrary.kt`, with its tests porting
`tests/renderer/plugin-library.test.js` as vectors:

- `libraryRow(pluginId, item): Track?`: desktop's `libraryRow` as a `Track`:
  title, artist, album (`""` when missing), album artist (falls back to artist,
  stored in `fileAlbumArtist` like a local file's tag), track and disc numbers,
  duration (seconds → ms), year, `addedAt` (seconds → ms) as the row's date,
  `resolver = pluginId`, the plug-in's id field and placeholder URL as a Subsonic
  search result has them (`pluginTrackId`, `pluginTrackUrl`), no artwork. Null
  when title, artist, source or `source.id` is missing. The row's id is
  namespaced, `library:<pluginId>:<source.id>`, so two plug-ins can't collide.
  The source record is kept (minus `albumArt`) as the plug-in's
  `ResolvedSource.pluginFields`, so play hands the plug-in what its search would.
- `applyLibraryPage(rows, pageRows, replace)`, `refreshPlan(entry, now, configKey,
  force)` (6 h incremental with `since = readAt / 1000`, 24 h full, full on a
  config change or `force`), `configKey(config)` (djb2 of the config serialized
  with sorted keys, base 36; desktop's exact output for the same config, checked
  by a vector), `showsLibrary(...)` (capability, active, switch not off,
  configured, `signedIn != false`), `readLibrary(...)` (walks the cursor, at most
  500 pages, throws when any page throws or the cap is hit).
- `ResolvedSource.fromLibrary: Boolean` (default false). A server row's source
  has `confidence = 1.0` and `fromLibrary = true`.

### The host: `PluginLibraries` (shared, both apps)

One app-wide class owns each plug-in's cached library:

- **Cache:** one JSON file per plug-in (`plugin_library_<id>.json`, through the
  `cacheRead` / `cacheWrite` lambda pattern the Discover caches use), holding
  `{ rows, configKey, fullAt, readAt }`. Read once at startup, off the main
  thread. Written after each successful read. Never holds a credential: rows
  carry no URLs but placeholders, and `configKey` is a hash. (Desktop keeps one
  key for all plug-ins; one file each means a refresh rewrites only its own.)
- **Refresh runs** when the cache has loaded and the plug-ins are loaded, when
  the set of shown plug-ins changes or a plug-in's config is saved, and on a
  30-minute tick while the app is running. `refreshPlan` decides whether a run
  reads. One read per plug-in at a time. A read that throws keeps the cached
  rows, logs (redacted), and waits for the next tick.
- **Shown feeds:** a `StateFlow<List<LibraryFeed>>`, one per plug-in for which
  `showsLibrary` holds, in the person's resolver order. Switching off, disabling
  or signing out removes that plug-in's feed but keeps its cache, so turning it
  back on shows the rows at once. `getLibrary` is called through the resolver
  loader with the unique-key poll, like `getStreamUrl`.
- **Which plug-ins count as on** comes from each platform through the shared
  `pluginIsOn` they already use for recommendations (Android: the off-lists plus
  the connection check; iOS: the active-resolver list), so `PluginLibraries` takes
  it as a lambda. Configured is `PluginManager.isPluginConfigured`; when it can't
  answer (the runtime isn't ready), no read runs and the cached rows keep showing.
- **Sources: a library overlay, not the resolver cache.** `PluginLibraries` keeps
  an in-memory index, song key (artist + title, `normalizeStr`) → that song's
  library sources, rebuilt from the rows after each read and at startup. It is
  never written into `TrackResolverCache` / `IosTrackResolverCache`: a 50k library
  would evict everything else from their 8,000-entry, 7-day caches, and a seeded
  entry would look resolved so the row would never find its Spotify or Apple Music
  source. Instead the places that read a track's sources add the overlay's:
  the badges (`ResolverBadges` input on both apps), `SourceReselection` /
  `reselectBestSource` / iOS `playTrack`'s routing, and the source switcher. A
  row on screen still resolves normally, and its found sources sit beside the
  library one.

### The Collection merge

`CollectionRepository` takes the shown feeds as one more input: the feeds become
`[localfiles, <server feeds in resolver order>]` into `mergeLibraryFeeds`, so a
song that's saved, on the phone and on the server is one row. Everything that
reads the merged lists gets server rows for free: the three tabs and their
counts, Search's Library rows and Library albums, album and artist pages'
fallback to your files (`LocalAlbumPage` now covers server albums too),
Collection Radio on the phone and in the cars. A server-only album's "Remove
from Collection" hides it through `HiddenLocalAlbums`, as for local-only albums.
The rebuild-time test grows a case with a large server feed (100k saved and
local tracks plus a 50k server feed, under the existing CI budget, timing
printed); a server feed only changes after a read, so it doesn't add rebuilds.

**A server-only row in the rest of the app** (my call, desktop's behaviour):
it's an ordinary `Track` whose `resolver` and plug-in id make it playable with
no cache at all (the queue, the saved queue, a cold start in the car), as a
Subsonic search result is today. The person's own heart saves it through
`addToCollection` like any track; that saved row is theirs and syncs and pushes
like any love (a service push finds it by search, ListenBrainz needs its MBID).
Add to playlist and scrobbling treat it like any track.

### The resolve gate

Desktop treats a source with `fromLibrary` like a local file. On mobile:
- The idle background sweep and cross-resolver enrichment read only the
  database, so they never see server rows; a test pins that.
- Rows on screen resolve to every source, as local tracks do (visibility-scoped).
- `LocalPlayFill` (a local track that plays finds its other sources) applies to a
  `fromLibrary` source too.
- Nothing submits the whole server library to the resolver.

### Settings

- **"Show my library in the Collection"**, a nested switch under Enable in the
  plug-in's sheet on both apps, chosen by `capabilities.library`, never by id.
  Stored as `library_off_resolvers` (on unless listed). Its state is a port of
  desktop's `librarySwitchState` in `plugin-switch.js`: off and locked when the
  plug-in is signed out (#782), like the other nested switches.
- **Playlists section**, chosen by `capabilities.playlists`: `getPlaylists(config)`
  lists `{ id, title, trackCount, url }`; each row shows its track count and an
  Import button that reads Imported once a saved playlist has that `sourceUrl`.
  Import runs the existing link import (`PlaylistUrlImporter`) with its "Keep it
  updated or snapshot?" question on both apps. Imported is the importer's
  existing `isImported` (the stored, cleaned `sourceUrl`). A failed read shows Try
  again. The section shows only while the plug-in is on and configured. Words come
  from shared copy. No deep-link or intent filter claims `subsonic:` links: they
  only come from this list.

### Playlist links that aren't https

The resolver loader (desktop's, byte for byte) already matches
`subsonic:playlist:*`. The mobile import path must not refuse a link because it
isn't `https` before asking the registry: a link a plug-in claims goes to its
`lookupPlaylist`; only links no plug-in claims go to the XSPF path, which keeps
its https-only check. `cleanPlaylistLink` and `linkImportKey` must handle the
scheme. Tests cover `subsonic:playlist:<id>` end to end through the importer.

### A source that's gone

Port desktop's `isSourceGone` / `hostedStatusIsGone` / `goneSnapshotMessage`
(`playlist-update-mode.js`): when a kept-updated playlist's refresh gets a
lookup error with `reason: 'not-found'` (a hosted XSPF: HTTP 404 or 410), the
playlist becomes a snapshot (`autoUpdate = false`), keeps its tracks, and the
person is told once. Any other failure keeps it updated and keeps its tracks.
It applies to every refresh: the hosted-XSPF poller, the hourly service-link
refresh and Check now. "Told once" needs no flag: the playlist stops being
kept updated, so the next refresh never asks. The message is desktop's
`goneSnapshotMessage`, through each app's existing notice. The plug-in host
must carry the thrown `reason` through the unique-key poll to Kotlin (check how
both bootstraps serialize a `lookupPlaylist` throw today; add `reason` if it's
dropped).

### Versions

Bundled Subsonic 0.5.0 already declares `library` and `playlists` with this
contract. No `minAppVersion` floor is needed for it: an older app ignores
capabilities it doesn't know.

### Phase 2: Plex

Its own PR after phase 1 lands. Plex 0.4.0 needs no host bridge.

- Desktop's `plugins-src/plex`: set `capabilities.mobile` to true and add
  `minAppVersion` floors for the first app versions with phase 1. This is a
  desktop-repo change, made only with the person's go-ahead.
- Check on both phones: Plex sign-in (its plex.tv PIN flow through
  `openExternal`), server and library choice, `getLibrary`, playing a track (the
  `html5Stream` URL must be https: plex.direct addresses are; a plain-http LAN
  address would be refused by `PluginStreamUrl.isPlayable`, which stays https
  only; such a server's tracks show the existing "Check Plex's settings" failure),
  and playlists.
- Bundle `plex.axe` on both apps if it should work offline at first launch;
  otherwise it arrives through marketplace sync.

## Done means

- With Subsonic set up, the Collection's Songs, Albums and Artists show the
  server's tracks with the Subsonic icon, merged with saved music and local
  files, on Android and iOS.
- A test shows the saved tables and every push payload are unchanged after a
  library read.
- Switch off, plug-in off or signed out: the rows go, nothing saved changes, and
  switching back on shows them at once from the cache.
- Server off: the cached rows still show.
- Library rows don't set off the sweep or enrichment.
- Subsonic playlists list in its sheet and import, kept updated or as a snapshot;
  a deleted server playlist turns a kept-updated copy into a snapshot.
- Phase 2: the same with Plex on both phones.
- CLAUDE.md, `iosApp/AGENTS.md` and the README describe it.

## Left to the builder

File and class names beyond those above, the cache's exact JSON shape, how the
30-minute tick is scheduled on each platform, the Settings layout details within
the sheet's existing pattern, and the copy wording (matching desktop's where it
has words).
