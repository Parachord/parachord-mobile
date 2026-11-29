# Collection merge (local + saved) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Both apps' Collection shows saved music and local files as one deduplicated list of songs, albums and artists, built in shared code and never saved (#713, desktop parachord#1532 / #1691).

**Architecture:** A pure shared port of desktop's `local-albums.js` (`CollectionLibrary`) plus a shared repository (`CollectionRepository`) that feeds it the DAO flows, the local-file feed and a persisted hidden-album list, and exposes merged flows. Both apps' Collection screens, Search's Library section, album card play/queue, Home's "has music" check and Collection Radio (phone and car) read those flows. Scanners store four new file tags; Android stops writing album rows.

**Tech Stack:** Kotlin Multiplatform (SQLDelight, Koin, kotlinx.coroutines), Jetpack Compose, SwiftUI.

**Spec:** `docs/superpowers/specs/2026-11-29-collection-local-merge-design.md`

## Global Constraints

- Desktop's `src/renderer/lib/local-albums.js` is the reference (`git -C /Users/jherskowitz/Development/parachord/parachord-desktop show origin/main:src/renderer/lib/local-albums.js`); its tests (`tests/renderer/local-albums.test.js`, `tests/renderer/library-feeds.test.js`) are the vectors. Any rule that differs needs a comment saying why.
- All rules in `shared/commonMain`. `app/` and `iosApp/` only map the merged lists onto their screens.
- Identity: `normalizeStr` (ResolverModels), `SyncTrackMatch.albumKey`, `SyncTrackMatch.isPlaceholderAlbum`. Album identity `"<normalizeStr(artist)>:<albumKey(title)>"`, null when either side folds to nothing. Placeholder album titles also: "Unknown Album", "Unknown", "No Album" (folded). Placeholder artists: "Various Artists", "Various", "Unknown Artist", "Unknown".
- Showing is not saving: no derived row is ever inserted into `tracks` (as `inCollection = 1`), `albums` or `artists`, nor sent by sync or love push.
- KvStore key for hidden albums: `collection_hidden_local_albums` (JSON array of album keys).
- New `tracks` columns (nullable): `fileAlbumArtist TEXT`, `discNumber INTEGER`, `trackNumber INTEGER`, `year INTEGER`. Ruling: a new name, not `Track.albumArtist`, because that field has its own meaning (#839, the album's artist on a compilation track, not stored).
- Album card ids: `collectionAlbumId(title, artist) = "album-${title.hashCode()}-${artist.hashCode()}"` (the existing formula, now in one shared function).
- commonMain rules (CLAUDE.md "KMP / shared/commonMain rules"): no JVM APIs, no `\p{N}` regex, no `,` `.` `;` `:` `/` `<` `>` `[` `]` `(` `)` `\` in backtick test names. Run `./gradlew :shared:testDebugUnitTest` and `./gradlew :shared:iosSimulatorArm64Test` for shared changes.
- Koin: explicit `single { … }`; `KoinModuleVerifyTest` stays green.
- Gradle from the worktree: `cd /Users/jherskowitz/Development/parachord/parachord-android/.worktrees/collection-merge && ./gradlew …`.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. No pushing.

## Review Focus

1. **A hearted file whose song is also saved from a service** gives one Songs row with the saved record's id and heart true (Task 1 test).
2. **Removing a saved album that also has files** removes every saved copy and hides the local copy, so it doesn't reappear (Task 3 test).
3. **A file with no album tag or "Unknown Album"** lists on Songs but makes no album card (Task 1 test).
4. **A 100,000-track library** rebuilds in under 1 s on the JVM (Task 3 test, time printed).
5. **Hiding a local album, then saving it** clears the hide (Task 3 test).

---

### Task 1: The pure merge (`CollectionLibrary`)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/library/CollectionLibrary.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/library/CollectionLibraryTest.kt`

**Interfaces:**
- Produces (all pure, no I/O):
  - `data class LibraryFeed(val id: String, val tracks: List<Track>)`
  - `data class CollectionAlbum(val album: Album, val key: String?, val savedIds: List<String>, val tracks: List<Track>?, val isLocal: Boolean)` — `isSaved = savedIds.isNotEmpty()` (a property).
  - `data class CollectionArtist(val artist: Artist, val key: String, val trackCount: Int?, val isLocal: Boolean)` — `isLocal` true only for a local-only artist.
  - `object CollectionLibrary` with: `albumIdentity(artist: String?, title: String?): String?`, `isJunkAlbumTitle(track: Track): Boolean`, `trackAlbumKey(track: Track): String?`, `mergeLibraryFeeds(feeds: List<LibraryFeed>): List<Track>`, `mergeSongs(library: List<Track>, saved: List<Track>): List<Track>`, `deriveLocalAlbums(library: List<Track>): List<CollectionAlbum>`, `mergeAlbums(saved: List<Album>, local: List<CollectionAlbum>, hiddenKeys: Set<String>, songs: List<Track>): List<CollectionAlbum>`, `deriveLocalArtists(library: List<Track>): List<CollectionArtist>`, `mergeArtists(saved: List<Artist>, local: List<CollectionArtist>): List<CollectionArtist>`, `savedAlbumIdsFor(album: Album, saved: List<Album>, savedIds: List<String> = emptyList()): List<String>`, `findSavedAlbumCopy(album: Album, saved: List<Album>): Album?`, `planAlbumRemoval(album: CollectionAlbum, localKeys: Set<String>, saved: List<Album>): AlbumRemovalPlan` (`data class AlbumRemovalPlan(val hideKey: String?, val unsaveIds: List<String>)`), `collectionAlbumId(title: String, artist: String): String`.
- Track fields read: `fileAlbumArtist` (Task 2 adds it; this task adds the four fields to `Track` with null defaults so Task 1 compiles), `discNumber`, `trackNumber`, `year`, `addedAt` (stands for desktop's `indexedAt`).

- [ ] **Step 1: Add the four nullable fields to `Track`** (`fileAlbumArtist: String? = null`, `discNumber: Int? = null`, `trackNumber: Int? = null`, `year: Int? = null`), last in the constructor, so existing call sites compile. (Columns and scanners come in Task 2.)
- [ ] **Step 2: Write failing tests**, porting each case of desktop's `local-albums.test.js` and `library-feeds.test.js` that applies (grouping and ids, the suffix rule "X" = "X - EP", placeholders, a local + saved copy as one card with the union of tracks, two saved copies as one card and which copy the card shows, saved records unchanged, local-only artist/album/song not saved, hide and unhide, the removal plan, `findSavedAlbumCopy` both directions, feeds: one feed returns its own list, empty feeds, a song in two feeds merges, unmatched rows keep order, the album rule, each row matches once). Plus mobile's own:
  - hearted-file case (Review Focus 1): saved list holds a Spotify row "X" and the hearted file row "X" (same `inCollection = true`); library holds the file row. `mergeSongs` returns one "X" row whose id is the Spotify row's.
  - a hearted file with no saved twin: one row, the file's.
  - Review Focus 3: a file with album "Unknown Album", and one with no album, appear in `mergeSongs` and produce no `deriveLocalAlbums` entry.
  - a compilation: three files with `fileAlbumArtist = "Various Artists"`, different track artists, one album → one card whose artist is "Various Artists", tracks ordered by `discNumber` then `trackNumber`.
- [ ] **Step 3: Run** `./gradlew :shared:testDebugUnitTest --tests '*CollectionLibraryTest'` → FAIL.
- [ ] **Step 4: Implement.** A port of desktop's functions on `Track` / `Album` / `Artist`. `mergeSongs` matches the saved rows that aren't scanned files first (as desktop), then folds each saved scanned-file row (a hearted file) into a saved row already matched to that same file, so the file never makes a second row. Key each row once per call (a local map, not a global cache). `deriveLocalAlbums`: group by `trackAlbumKey`, artist `fileAlbumArtist ?: artist`, year/art from the first track that has one, `addedAt` the earliest. `CollectionAlbum.album` for a local card is `Album(id = collectionAlbumId(title, artist), title, artist, artworkUrl, year, trackCount, addedAt)`.
- [ ] **Step 5: Run** the test, then `:shared:iosSimulatorArm64Test` → PASS.
- [ ] **Step 6: Commit** `Collection: the shared merge of local and saved music (#713)`.

### Task 2: File tags in the database and both scanners

**Files:**
- Modify: `shared/src/commonMain/sqldelight/com/parachord/shared/db/Track.sq` (four columns in `CREATE TABLE`, and in every query/insert that lists columns), the `TrackDao` mapping, `app/.../di/AndroidModule.kt` (add-column at bind time, like `isrc`), `shared/src/iosMain/.../db/DriverFactory.ios.kt` (`addColumnIfMissing` × 4)
- Modify: `app/.../data/scanner/MediaScanner.kt` (read `ALBUM_ARTIST`, `TRACK` → disc = TRACK / 1000, track = TRACK % 1000 with 0 → null, `YEAR`), `iosApp/Parachord/MediaLibraryScanner.swift` (`albumArtist`, `discNumber`, `albumTrackNumber`, `releaseDate` year; 0 → nil)
- Modify: `LibraryRepository.addScannedLocalTracks` so a rescan writes the new fields onto existing rows.
- Add: a once-per-install rescan flag (KvStore `local_tags_rescan_713`) that triggers each app's existing scan after the update. Android: where `MediaScanner.scan()` is already started; iOS: `AppBootstrap` or wherever `addLocalTracks` runs.
- Test: `shared/src/commonTest/.../db/TrackTagColumnsTest.kt` (or the existing DAO test style) and an Android unit test for the TRACK split.

**Interfaces:**
- Produces: the four fields persisted and read back by `TrackDao` on both apps.

- [ ] **Step 1: Write failing tests:** a `Track` with the four fields round-trips through `TrackDao` (insert, `getAll`); `MediaStoreTrackNumber.split(3005)` → disc 3, track 5; `split(7)` → disc null, track 7; `split(0)` → null, null (put the split in shared code so iOS's tests cover it too, `shared/.../library/FileTags.kt`).
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** the columns, bind-time migration on both apps, DAO mapping, both scanners and the one-time rescan.
- [ ] **Step 4: Run** `:shared:testDebugUnitTest :app:testDebugUnitTest :shared:iosSimulatorArm64Test` → PASS, and the iOS simulator build (`iosApp/AGENTS.md` command with this worktree's absolute `-project` path).
- [ ] **Step 5: Commit** `Local files: store album artist, disc, track and year (#713)`.

### Task 3: The shared repository, removal, saving and the migration

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/library/CollectionRepository.kt`
- Modify: `LibraryRepository.kt` (`addAlbumToCollection` uses `findSavedAlbumCopy` and unhides; un-hearting a merged song also clears a matching hearted file's `inCollection`), `SharedModule.kt` / `AndroidModule.kt` / `IosContainer.kt` wiring, `app/.../data/scanner/MediaScanner.kt` (stop writing album rows), Android migration at bind time deleting `albums` rows with id `LIKE 'local-album-%'` once (KvStore flag `local_album_rows_dropped_713`)
- Modify: `shared/.../car/CarBrowse.kt` / `daoCarLibrarySource`: Collection Radio plays `CollectionRepository.songs` (merged) instead of every track row.
- Test: `shared/src/commonTest/.../library/CollectionRepositoryTest.kt` (fake DAOs / in-memory flows, as other repository tests), `CarBrowse` test update.

**Interfaces:**
- Consumes: Task 1's `CollectionLibrary`.
- Produces: `class CollectionRepository(tracks: Flow<List<Track>>, albums: Flow<List<Album>>, artists: Flow<List<Artist>>, kv: KvStore, libraryRepository: LibraryRepository, scope: CoroutineScope)` with `val songs: StateFlow<List<Track>>`, `val albums: StateFlow<List<CollectionAlbum>>`, `val artists: StateFlow<List<CollectionArtist>>`, `suspend fun removeAlbum(album: CollectionAlbum)` (runs `planAlbumRemoval`: hide, then `deleteAlbumWithSync` for each saved id), `suspend fun hideLocalAlbum(key: String)`, `suspend fun unhideLocalAlbum(key: String)`, `fun localAlbumFor(title: String, artist: String): CollectionAlbum?` (for Task 6). The library feed is the scanned-file rows (`isScannedLocalFile`); saved songs are `inCollection` rows. Rebuilds run on `Dispatchers.Default`, debounced 100 ms.

- [ ] **Step 1: Write failing tests:** merged flows from fake inputs; Review Focus 2 (`removeAlbum` on a saved+local card deletes every saved copy and adds the hide key; a local-only card only hides); Review Focus 5 (hide, then `addAlbumToCollection` for that album removes the key); saving "X" while "X - EP" is saved writes nothing; un-hearting the merged hearted-file row clears the file's `inCollection`; Review Focus 4 (100,000 synthetic tracks, 20 % with a saved twin, rebuild under 1 s; print the time); Collection Radio plays the merged list (one track per song).
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement**, including the Android album-row migration and stopping the scanner's album writes.
- [ ] **Step 4: Run** `:shared:testDebugUnitTest :app:testDebugUnitTest :shared:iosSimulatorArm64Test` → PASS (includes `KoinModuleVerifyTest`).
- [ ] **Step 5: Commit** `Collection: one shared repository for the merged lists (#713)`.

### Task 4: Android screens

**Files:**
- Modify: `app/.../ui/screens/library/LibraryViewModel.kt` and `LibraryScreen.kt` (Songs, Albums, Artists from `CollectionRepository`; `CollectionSort` over the merged items; album card heart = `isSaved`; the Collection tab's album menu offers Remove, which calls `removeAlbum`, also on an unsaved local-only card; play/queue an album card from `CollectionAlbum.tracks` when present, else the existing lookup), the collection counts, `app/.../ui/screens/search/SearchViewModel.kt` / `shared/.../search/SearchSession.kt` (Library rows and Library albums from the merged lists), Home's "has music" check (`RepositoryHomeSources` or wherever it reads track/playlist counts)
- Modify (only if needed for the menu): `app/.../ui/components/AlbumContextMenu.kt`: an optional `onRemoveFromCollection` used only by the Collection tab; other screens unchanged.
- Test: view-model tests where the logic is non-trivial (the menu choice reads `isSaved`/`isLocal` through a shared function if any rule is needed).

- [ ] **Step 1: Write failing tests** for any rule added (e.g. which menu item an album card offers: `CollectionLibrary.albumMenuOffersRemove(album)` in shared if needed).
- [ ] **Step 2: Implement** the screens' reads and the menu.
- [ ] **Step 3: Run** `:app:testDebugUnitTest` → PASS; `./gradlew installDebug` on the Pixel if connected: Collection's Songs shows a saved+local song once, a local album shows unhearted, Remove hides it.
- [ ] **Step 4: Commit** `Android: the Collection shows local and saved music as one (#713)`.

### Task 5: iOS screens

**Files:**
- Modify: `shared/src/iosMain/.../ios/IosContainer.kt` (`watchCollectionTracks/Albums/Artists` read `CollectionRepository`; flat DTOs for `CollectionAlbum` / `CollectionArtist`: id, title, artist, artworkUrl, year, trackCount, addedAt, isSaved, isLocal, key; `removeCollectionAlbum(key or id)`; album card play/queue from the card's tracks)
- Modify: `iosApp/Parachord/CollectionView.swift` (the three lists, the album heart, the Remove item on the Collection tab's album menu, play/queue), Search's Library rows on iOS (through the shared `SearchSession` change in Task 4 if it lives there), Home's check through the shared sources.

- [ ] **Step 1: Implement** the bridge and the views. No rule in Swift.
- [ ] **Step 2: Run** `:shared:iosSimulatorArm64Test` and the simulator build → BUILD SUCCEEDED; in the simulator, the Collection lists still render.
- [ ] **Step 3: Commit** `iOS: the Collection shows local and saved music as one (#713)`.

### Task 6: Album and artist page fallbacks

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/library/LocalAlbumPage.kt`
- Modify: Android `AlbumViewModel.kt`, `ArtistViewModel.kt`; iOS `IosContainer.albumDetailFlow` and the artist page's discography path (`IosContainer` / `DetailScreens.swift`).
- Test: `shared/src/commonTest/.../library/LocalAlbumPageTest.kt`

**Interfaces:**
- Consumes: `CollectionRepository.localAlbumFor`, `CollectionRepository.albums`.
- Produces: `fun providerAlbumAccepted(requestedTitle: String, providerTitle: String?): Boolean` (same `albumKey`), `fun localAlbumDetail(album: CollectionAlbum): AlbumDetail` (tracks in disc/track order, the files' cover and year), `fun localArtistAlbums(artist: String, albums: List<CollectionAlbum>): List<CollectionAlbum>` (normalized-name match).

- [ ] **Step 1: Write failing tests:** a provider result titled "Test Band Live" for local album "Local Album One" is refused; one titled "Local Album One - EP" is accepted; `localAlbumDetail` orders disc 2 track 1 after disc 1 track 9; `localArtistAlbums` finds "Pinegrove" for "pinegrove".
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** the shared functions; wire both apps: when the album has local files and the provider answer isn't accepted or is empty, show `localAlbumDetail`; an artist the providers can't find shows `localArtistAlbums` instead of "Artist not found".
- [ ] **Step 4: Run** the shared suites, `:app:testDebugUnitTest`, the iOS simulator build → PASS.
- [ ] **Step 5: Commit** `Album and artist pages open from your files when the services can't (#713)`.

### Task 7: Docs

**Files:** `CLAUDE.md` (the "Local files are the library, not loves" section, including its "Not changed" note about local album rows, which is no longer true; the Collection sorts and Search Library notes if they describe old behaviour; the car's Collection Radio line), `iosApp/AGENTS.md` ("Local files are the library, not loves"), README if it lists Collection behaviour.

- [ ] **Step 1:** `grep -rn -i "local album\|local-album\|Collection Radio\|library albums" CLAUDE.md iosApp/AGENTS.md README.md` and fix every line that now describes old behaviour, writing what is true now.
- [ ] **Step 2: Commit** `Docs: the Collection merge (#713)`.
