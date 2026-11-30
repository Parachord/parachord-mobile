# A plug-in's library in the Collection (#872) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A music server plug-in's library (Subsonic first) shows in the Collection on Android and iOS, never saved; its playlists import from its settings sheet; a kept-updated playlist whose source is gone becomes a snapshot. Plex follows as phase 2.

**Architecture:** A shared port of desktop's `plugin-library.js` builds rows from `getLibrary` pages. A shared `PluginLibraries` host keeps each plug-in's rows in a JSON cache file, refreshes them on desktop's timing, and exposes (a) the shown feeds, which `CollectionRepository` merges after local files, and (b) an in-memory source overlay that the badge and play paths add to a track's resolver-cache sources. Nothing touches the `tracks` / `albums` / `artists` tables.

**Tech Stack:** Kotlin Multiplatform (commonMain, iosMain), Compose (Android), SwiftUI (iOS), kotlinx.serialization, coroutines/Flow, Koin.

**Spec:** `docs/superpowers/specs/2026-11-30-plugin-library-design.md` (read it first). Desktop references: `src/renderer/lib/plugin-library.js`, `src/renderer/lib/plugin-switch.js` (`librarySwitchState`), `src/renderer/lib/playlist-update-mode.js` (`isSourceGone`, `hostedStatusIsGone`, `goneSnapshotMessage`), `src/renderer/components/plugin-extras.js` (`PluginPlaylists`), tests `tests/renderer/plugin-library.test.js`, `tests/renderer/gone-source-snapshot.test.js`. Read with `gh api repos/Parachord/parachord/contents/<path> -q .content | base64 -d`.

## Global Constraints

- **Never saved:** no code in this plan writes a library row to the `tracks`, `albums` or `artists` tables, hearts, follows or pushes it. `PluginLibraries` takes no DAO.
- Every piece of logic both apps need lives in `shared/commonMain`; platform code only wires, draws and stores files.
- Capability names, never plug-in ids: `capabilities["library"]`, `capabilities["playlists"]`.
- Timings: incremental read every **6 h** (`since = floor(readAt / 1000)`), full read every **24 h**, refresh tick every **30 min** while the app runs, at most **500** pages per read.
- Row id: `library:<pluginId>:<source.id>`. Cache file: `plugin_library_<pluginId>.json` (Android `filesDir`, iOS `IosFileCache`). Switch list key: `library_off_resolvers` (on unless listed).
- Switch label "Show my library in the Collection"; hints: on "Its songs, albums and artists, shown but not saved", off "Your library is left out of the Collection"; signed out uses the existing `signedOutState`.
- Playlists copy (desktop's): section "Playlists", hint "Import a playlist from {name}. You choose whether it’s kept updated."; error "Couldn’t read the playlists on {name}" / "Check that {name} is reachable, then try again." / button "Try again"; empty "No playlists on {name} yet."; rows: title, hint `countOf(trackCount, "track")`, button "Import" / "Imported".
- Gone copy: `“{title}” is no longer on {service}, so it’s now a snapshot. Its tracks are kept.`; with no service, `at its link` replaces `on {service}`.
- Never log or cache a credential: no password, token, salt or server cover URL in a row, a source, a cache file or a log line.
- `commonMain` rules from CLAUDE.md "KMP / shared/commonMain rules" (no JVM APIs; no `,` in commonTest backtick names). Run `./gradlew :shared:iosSimulatorArm64Test` for any shared change.
- Copy rules: curly quotes and apostrophes, "track" not "song", no raw errors.

## Review Focus

1. A full read that answers an empty library (the server really has none) replaces the cached rows with none; a read that throws keeps the old rows. (Task 3)
2. A cursor that never ends stops after 500 pages, throws, and the cache keeps its last good rows. (Task 1, Task 3)
3. The plug-in's config changes (another server): the next run is a full read that replaces every row; the old server's rows are gone after it. (Task 3)
4. A source record carrying a credential (a field whose value `PluginStreamUrl.redact` changes, or `albumArt`) never reaches a row, the overlay or the cache file. (Task 1)
5. The app is killed mid-read: the cache file still holds the previous complete read (written only after success). (Task 3)

---

### Task 1: The shared library rules (port of `plugin-library.js`)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/library/PluginLibrary.kt`
- Modify: `shared/src/commonMain/kotlin/com/parachord/shared/resolver/ResolverModels.kt` (add `ResolvedSource.fromLibrary`)
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/library/PluginLibraryTest.kt`

**Interfaces:**
- Produces:
  - `ResolvedSource.fromLibrary: Boolean = false` (last param, `@Serializable` default).
  - `@Serializable data class LibraryRow(val track: Track, val source: ResolvedSource)`
  - `@Serializable data class LibraryCacheEntry(val rows: List<LibraryRow> = emptyList(), val configKey: String = "", val fullAt: Long = 0, val readAt: Long = 0)`
  - `data class LibraryReadPlan(val full: Boolean, val since: Long?)`
  - `data class LibraryPage(val items: List<JsonObject>, val next: String?)`; `fun parseLibraryPage(json: String): LibraryPage`
  - `object PluginLibrary` with `INCREMENTAL_EVERY_MS = 6 * 3_600_000L`, `FULL_EVERY_MS = 24 * 3_600_000L`, `MAX_PAGES = 500`, and:
    - `fun libraryRow(pluginId: String, item: JsonObject): LibraryRow?`
    - `fun applyLibraryPage(rows: List<LibraryRow>, page: List<LibraryRow>, replace: Boolean = false): List<LibraryRow>`
    - `fun refreshPlan(entry: LibraryCacheEntry?, now: Long, configKey: String, force: Boolean = false): LibraryReadPlan?`
    - `fun configKey(config: JsonObject): String`
    - `fun showsLibrary(plugin: PluginInfo, active: Boolean, libraryOff: Boolean, configured: Boolean, signedIn: Boolean?): Boolean`
    - `suspend fun readLibrary(pluginId: String, plan: LibraryReadPlan, previous: List<LibraryRow>, fetchPage: suspend (since: Long?, cursor: String?) -> LibraryPage, maxPages: Int = MAX_PAGES): List<LibraryRow>`

- [ ] **Step 1: Write the failing tests** (port each case of desktop's `plugin-library.test.js`, plus these):

```kotlin
@Test fun `libraryRow builds a never-saved Subsonic row`() {
    val row = PluginLibrary.libraryRow("subsonic", item(title = "Roads", artist = "Portishead", album = "Dummy",
        albumArtist = null, trackNumber = 3, discNumber = null, duration = 305, year = 1994, addedAt = 1_700_000_000,
        source = """{"id":"42","subsonicId":"42","subsonicServer":"https://music.example.com","albumArt":"https://x/?t=abc&s=def"}"""))!!
    assertEquals("library:subsonic:42", row.track.id)
    assertEquals(false, row.track.inCollection)
    assertEquals("subsonic", row.track.resolver)
    assertEquals("subsonic:track:42", row.track.sourceUrl)
    assertEquals("Portishead", row.track.fileAlbumArtist)      // albumArtist falls back to artist
    assertEquals(1, row.track.discNumber)
    assertEquals(305_000L, row.track.duration)
    assertEquals(1_700_000_000_000L, row.track.addedAt)
    assertNull(row.track.artworkUrl)
    assertEquals(1.0, row.source.confidence); assertTrue(row.source.fromLibrary)
    assertEquals("42", row.source.pluginTrackId)
    assertFalse(row.source.pluginFields.orEmpty().containsKey("albumArt"))
}
@Test fun `libraryRow drops a source field that carries a credential`()   // a field whose value PluginStreamUrl.redact changes is left out of pluginFields
@Test fun `libraryRow is null without title artist source or source id`()
@Test fun `configKey matches desktop`() {
    assertEquals("1tqntet", PluginLibrary.configKey(json("""{"serverUrl":"https://music.example.com","username":"jo","password":"pw"}""")))
    assertEquals("3hn1f", PluginLibrary.configKey(json("{}")))
    assertEquals("1k4etzn", PluginLibrary.configKey(json("""{"b":[1,{"z":null,"a":"x"}],"a":true}""")))
}
@Test fun `refreshPlan reads what is new after 6 hours`() {
    assertEquals(LibraryReadPlan(full = false, since = 1), PluginLibrary.refreshPlan(entry(configKey = "k", fullAt = 1000, readAt = 1000), now = 1000 + 6 * 3_600_000L, configKey = "k"))
}
// plus: null entry / force / changed key / fullAt 24 h old → full; under 6 h → null
@Test fun `readLibrary stops after maxPages and throws`()
@Test fun `readLibrary rethrows a page failure`()
@Test fun `applyLibraryPage updates by id and appends without mutating`()
```

- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "com.parachord.shared.library.PluginLibraryTest"`. Expected: FAIL (unresolved references).

- [ ] **Step 3: Implement `PluginLibrary.kt` and add `fromLibrary`.** `configKey` must reproduce desktop byte for byte: serialize with sorted keys exactly as JS `JSON.stringify` (integers without `.0`, `null` for missing), then djb2 `h = ((h * 33) xor c) and 0xFFFFFFFF` from 5381 over UTF-16 code units, `toString(36)`. `pluginFields` comes from the existing `pluginResultFields(sourceJson)` minus `albumArt` minus any value where `PluginStreamUrl.redact(value) != value`; `pluginTrackId` from the existing `pluginTrackId(sourceJson, pluginId)`, falling back to `source.id`.

- [ ] **Step 4: Run** the same command, then `./gradlew :shared:iosSimulatorArm64Test --tests "com.parachord.shared.library.PluginLibraryTest"`. Expected: PASS on both.

- [ ] **Step 5: Commit** `feat(shared): port desktop's plugin-library rules (#872)`.

### Task 2: Plug-in calls, the switch and its setting

**Files:**
- Modify: `shared/.../plugin/PluginManager.kt` (near `getStreamUrl`, line ~889, and `recommendationResolvers`, line ~687)
- Modify: `shared/.../settings/SettingsStore.kt` (beside `RECOMMENDATIONS_OFF_RESOLVERS`, lines ~114 and ~1253)
- Modify: `shared/.../plugin/PluginSwitch.kt` (beside `recommendationsSwitchState`, line ~136)
- Test: `shared/src/commonTest/.../plugin/PluginSwitchTest.kt` (extend), `shared/src/commonTest/.../settings/` (extend the existing off-list test if any)

**Interfaces:**
- Produces:
  - `fun PluginManager.libraryPlugins(): List<PluginInfo>` (loaded plug-ins with `capabilities["library"] == true`)
  - `suspend fun PluginManager.getLibraryPage(resolverId: String, since: Long?, cursor: String?): String` — the `getStreamUrl` poll pattern calling `r.getLibrary(r.config || {}, { since, cursor })`, `throwOnFailure = true`, `attempts` sized for 60 s (new `LIBRARY_POLL_ATTEMPTS`); returns the page JSON.
  - `fun PluginManager.playlistPlugins(): List<PluginInfo>`; `suspend fun PluginManager.getPlaylists(resolverId: String): String` (same pattern, `r.getPlaylists(r.config || {})`, throws on failure).
  - `SettingsStore.LIBRARY_OFF_RESOLVERS = "library_off_resolvers"`, `getLibraryOffResolvers(): Set<String>`, `setLibraryOffResolvers(ids)`, `getLibraryOffResolversFlow(): Flow<Set<String>>` (copy the recommendations trio; toggling uses the existing `setPluginSwitchOn(key, id, on)`).
  - `librarySwitchLabel = "Show my library in the Collection"`; `fun librarySwitchState(plugin: PluginInfo, active: Boolean, libraryOff: Boolean, signedIn: Boolean? = null): PluginSwitchState` (desktop's rule and hints, see Global Constraints).

- [ ] **Step 1: Write failing tests** for `librarySwitchState`: hidden without the capability or when inactive; on → checked, hint "Its songs, albums and artists, shown but not saved"; off → unchecked, "Your library is left out of the Collection"; `signedIn = false` → unchecked, disabled, `signInFirstHint`.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "*PluginSwitchTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement** the switch, the settings trio and the four `PluginManager` functions.
- [ ] **Step 4: Run** the test again and `./gradlew :shared:iosSimulatorArm64Test --tests "*PluginSwitchTest*"`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(shared): library and playlists plug-in calls, the library switch (#872)`.

### Task 3: `PluginLibraries`, the host (cache, refresh, feeds, overlay)

**Files:**
- Create: `shared/src/commonMain/kotlin/com/parachord/shared/library/PluginLibraries.kt`
- Test: `shared/src/commonTest/kotlin/com/parachord/shared/library/PluginLibrariesTest.kt`

**Interfaces:**
- Consumes: Task 1 (`PluginLibrary`, `LibraryRow`, `LibraryCacheEntry`, `LibraryPage`), Task 2 (`getLibraryOffResolversFlow`).
- Produces:

```kotlin
class PluginLibraries(
    libraryPlugins: () -> List<PluginInfo>,                 // PluginManager.libraryPlugins
    pluginsChanged: Flow<List<PluginInfo>>,                 // PluginManager.plugins
    libraryOff: Flow<Set<String>>,                          // SettingsStore.getLibraryOffResolversFlow()
    resolverOrder: Flow<List<String>>,                      // SettingsStore.getResolverOrderFlow()
    isOn: suspend (PluginInfo) -> Boolean,                  // the platform's pluginIsOn
    isConfigured: suspend (String) -> Boolean?,             // PluginManager.isPluginConfiguredOrNull
    signedIn: (String) -> Boolean?,                         // PluginStatusStore's signedIn for the id, null if unknown
    config: suspend (String) -> JsonObject,                 // the config the plug-in gets (resolverConfigProvider)
    fetchPage: suspend (pluginId: String, since: Long?, cursor: String?) -> String,   // PluginManager.getLibraryPage
    cacheRead: suspend (pluginId: String) -> String?,
    cacheWrite: suspend (pluginId: String, json: String) -> Unit,
    scope: CoroutineScope,
    now: () -> Long = ::currentTimeMillis,
) {
    val feeds: StateFlow<List<LibraryFeed>>                 // shown plug-ins only, in resolver order
    val sourceIndex: StateFlow<Map<String, List<ResolvedSource>>>   // libraryTrackKey(title, artist) → library sources of shown plug-ins
    fun start()                                             // load caches, then refresh; 30-min tick; re-run on plugins/off-list/config change
    suspend fun refresh(force: Boolean = false)
    fun configChanged(pluginId: String)                     // called after a plug-in config save → refresh that plug-in
    fun sourcesFor(title: String, artist: String): List<ResolvedSource>
}
fun libraryTrackKey(title: String, artist: String): String = "${title.lowercase().trim()}|${artist.lowercase().trim()}"
fun withLibrarySources(cached: List<ResolvedSource>?, library: List<ResolvedSource>): List<ResolvedSource>?  // adds library sources whose resolver isn't already in `cached`; null when both empty
```

One read per plug-in at a time (a `Mutex` per id). A read that throws keeps the entry and logs a redacted line. An entry is written only after a read completes. A plug-in that stops showing (switch off, off, signed out, unconfigured) leaves `feeds` and `sourceIndex` but keeps its cache entry in memory and on disk. When `isConfigured` answers null, no read runs.

- [ ] **Step 1: Write failing tests** with fakes (no DAO in sight):
  - `cached rows show at start before any read` (cacheRead returns an entry; `feeds` holds its rows after `start`).
  - `a failed read keeps the cached rows` (fetchPage throws).
  - `a full read of an empty library empties the rows` (one page, no items, next null).
  - `a changed config forces a full read that replaces every row`.
  - `the switch off removes the feed but keeps the cache, and on shows it at once without a read`.
  - `signed out or not configured hides the feed; unknown configured skips the read`.
  - `the cache file is written only after a complete read` (a read that fails on page 2 writes nothing).
  - `feeds follow resolver order`.
  - `sourcesFor returns the library source with fromLibrary and confidence 1`.
  - `withLibrarySources keeps a cached source of the same resolver and adds the rest`.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "*PluginLibrariesTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement** `PluginLibraries` (use `runTest` virtual time for the tick in tests; inject `now`).
- [ ] **Step 4: Run** the JVM and `iosSimulatorArm64Test` runs of the test. Expected: PASS.
- [ ] **Step 5: Commit** `feat(shared): PluginLibraries keeps a plug-in's library, never saved (#872)`.

### Task 4: The Collection merge takes the server feeds

**Files:**
- Modify: `shared/.../library/CollectionRepository.kt` (constructor ~48/58, `combine` at ~102, `Inputs` ~127, `rebuild` ~124, `build` ~247/259)
- Modify: `shared/.../library/LocalAlbumPage.kt` only if a server album needs anything beyond what `albumPageFiles` / `artistPageAlbums` already give (they read the merged snapshot, so likely nothing)
- Test: `shared/src/commonTest/.../library/CollectionRepositoryTest.kt`

**Interfaces:**
- Consumes: Task 3 `PluginLibraries.feeds`.
- Produces: `CollectionRepository(..., libraryFeeds: Flow<List<LibraryFeed>> = flowOf(emptyList()))` on both constructors; `companion internal fun build(tracks, albums, artists, hidden, feeds: List<LibraryFeed> = emptyList()): Snapshot`, which passes `listOf(LibraryFeed(LOCAL_FILES_FEED, libraryRows)) + feeds` to `mergeLibraryFeeds`; the `rebuild` hook takes the feeds as a fifth argument.

- [ ] **Step 1: Write failing tests:**
  - `a server-only song album and artist show in the Collection`.
  - `a song saved, on the phone and on the server is one row`.
  - `a server-only album removed from the Collection is hidden` (through `removeAlbum`, `HiddenLocalAlbums`).
  - `a library read changes nothing saved` (a fake `LibraryRepository` / DAO flows; after feeds change, no delete or write was called and the saved lists are equal).
  - Extend `a rebuild of 100000 tracks stays under a second` with a 50,000-row server feed (rename the test `a rebuild of 100000 tracks and a 50000-track server stays under budget`).
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "*CollectionRepositoryTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement** the feed input (add it to the `combine`; the debounce stays 100 ms).
- [ ] **Step 4: Run** the JVM and iOS runs. Expected: PASS, budget test prints its time.
- [ ] **Step 5: Commit** `feat(shared): the Collection merges a plug-in's library feed (#872)`.

### Task 5: Android wiring

**Files:**
- Modify: `app/.../di/AndroidModule.kt` (a `single { PluginLibraries(...) }`; pass `libraryFeeds = get<PluginLibraries>().feeds` to the `CollectionRepository` at ~960; cache lambdas with `CacheFiles` on `File(context.filesDir, "plugin_library_$id.json")`; `isOn = { androidPluginIsOn(settings, it.id, false, needsAccount(it)) }`)
- Modify: `app/.../app/ParachordApplication.kt` (start `PluginLibraries` beside the eager `CollectionRepository`)
- Modify: `app/.../resolver/TrackResolverCache.kt` (`trackKey` delegates to `libraryTrackKey`; the public `trackSources` becomes `combine(_trackSources, libraries.sourceIndex)` merged with `withLibrarySources`, also feeding `trackBadges`; `getSources` merges too; `resolveInBackground`'s "already resolved" check and the saved file keep reading `_trackSources` only)
- Modify: `shared/.../resolver/LocalPlayFill.kt` (`shouldFill(playingResolver, cached, playingFromLibrary: Boolean = false)`: library counts as local) and its Android caller in `PlaybackController` (`fillLocalTrackSources`)
- Modify: `app/.../ui/screens/settings/SettingsScreen.kt` (`PluginConfigSheet` ~1328: a `PluginSwitchRow` for `librarySwitchState` after the recommendations row ~1526) and `SettingsViewModel.kt` (`libraryOffResolvers` StateFlow + setter like ~577/614; call `PluginLibraries.configChanged(id)` after a plug-in config save)
- Test: `app/src/test/.../resolver/TrackResolverCacheLibraryTest.kt`, `shared/.../resolver/LocalPlayFillTest.kt` (extend), `app/src/test/.../di/KoinModuleVerifyTest` (must stay green)

- [ ] **Step 1: Write failing tests:** a library source shows in `trackResolvers` for its key; `resolveInBackground` still resolves a track whose only source is a library one; the saved `track_sources_cache.json` never contains a `fromLibrary` source; `shouldFill` is true for a library play with no other playable source.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests "*TrackResolverCacheLibraryTest*" :shared:testDebugUnitTest --tests "*LocalPlayFillTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement** the wiring, the overlay merge and the switch row.
- [ ] **Step 4: Run** `./gradlew :app:testDebugUnitTest` (all, incl. `KoinModuleVerifyTest`). Expected: PASS. Then `cd <worktree> && ./gradlew installDebug` on the Pixel: with Subsonic configured, the Collection shows the server's songs with the Subsonic icon; toggling the switch hides and shows them at once.
- [ ] **Step 5: Commit** `feat(android): a plug-in's library in the Collection (#872)`.

### Task 6: iOS wiring

**Files:**
- Modify: `shared/src/iosMain/.../ios/IosContainer.kt` (`pluginLibraries` lazily built like `collectionRepository` ~571, `IosFileCache` with `"plugin_library_$id.json"`, `isOn = { iosPluginIsOn(it.id, false, needsAccount(it)) }`; pass its feeds to `collectionRepository`; `startCollection()` also starts it; `fun librarySources(artist: String, title: String): List<ResolvedSource>`; `IosPluginSwitchLists` gains `libraryOff`; `pluginSheet` gains `library = librarySwitchState(...)` and `libraryLabel`; `setPluginSwitch` gains a `"library"` arm; config save calls `configChanged`)
- Modify: `iosApp/Parachord/IosTrackResolverCache.swift` (`cached(artist:title:album:)` returns `withLibrarySources(cache[key], container.librarySources(...))`; `fillLocalPlay` passes `playingFromLibrary`)
- Modify: `iosApp/Parachord/SettingsView.swift` (`enableSections` ~1102: a nested `switchRow` for the library switch calling `model.setPluginSwitch("library", …)`; `switchLists` default gains `libraryOff: []`)
- Test: `shared/src/iosTest/` only if an iosMain function gets logic (keep logic in commonMain)

- [ ] **Step 1: Build check before changes:** `./gradlew :shared:linkDebugFrameworkIosSimulatorArm64` succeeds.
- [ ] **Step 2: Implement** the container, cache and settings changes.
- [ ] **Step 3: Build** the app for the simulator (`iosApp/AGENTS.md` build workflow). Expected: builds clean.
- [ ] **Step 4: Verify in the simulator** with a Subsonic server configured (or the demo server the plug-in docs name): Collection shows the server's songs, albums and artists with the Subsonic icon; the switch hides and shows them; a server track plays.
- [ ] **Step 5: Commit** `feat(ios): a plug-in's library in the Collection (#872)`.

### Task 7: A server's playlists in its sheet

**Files:**
- Create: `shared/.../playlist/PluginPlaylists.kt` (model + copy), test `shared/src/commonTest/.../playlist/PluginPlaylistsTest.kt`
- Modify: `shared/.../playlist/PlaylistUrlImporter.kt` (only if a test shows `subsonic:playlist:<id>` fails `cleanPlaylistLink` / `linkImportKey` / the registry path)
- Modify: Android `SettingsScreen.kt` + `SettingsViewModel.kt`; iOS `IosContainer.kt` + `SettingsView.swift`

**Interfaces:**
- Consumes: Task 2 `getPlaylists`, `playlistPlugins`; existing `PlaylistUrlImporter.importQuestion` / `importFromUrl` / `isImported`.
- Produces:
  - `@Serializable data class PluginPlaylist(val id: String, val title: String, val trackCount: Int? = null, val url: String)`; `fun parsePluginPlaylists(json: String): List<PluginPlaylist>` (drops entries without a url or title).
  - `sealed interface PluginPlaylistsState { Loading; Failed; Ready(items: List<PluginPlaylistRow>) }`, `data class PluginPlaylistRow(val playlist: PluginPlaylist, val hint: String?, val imported: Boolean)`.
  - `object PluginPlaylistsCopy` with the Global Constraints strings (`SECTION`, `hint(name)`, `failedTitle(name)`, `failedHint(name)`, `TRY_AGAIN`, `empty(name)`, `IMPORT`, `IMPORTED`, `importLabel(title)`, `importedLabel(title)`).
  - `suspend fun loadPluginPlaylists(pluginId: String, getPlaylists: suspend (String) -> String, isImported: suspend (String) -> Boolean): PluginPlaylistsState`
- The section shows only while the plug-in is on and configured and declares `playlists`. Import runs the app's existing import flow for a link (the "Keep it updated / Snapshot" question, then the import). After an import the row reads Imported.

- [ ] **Step 1: Write failing tests:** parse drops bad entries; `Ready` rows carry `countOf` hints ("1 track", "12 tracks") and `imported` from `isImported`; a throwing `getPlaylists` gives `Failed`; `subsonic:playlist:7` goes through `PlaylistUrlImporter.importFromUrl` to the registry lookup (fake `pluginLookupPlaylistJson`) and is saved with `sourceUrl = "subsonic:playlist:7"`, and `isImported("subsonic:playlist:7")` is then true.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "*PluginPlaylistsTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement** the shared pieces, then each sheet's Playlists section (Android composable beside `PluginFieldsConfig`; iOS a `Section` in `PluginConfigSheet` after the field editor). Check the import entry points (`MainViewModel.importPlaylistLink`, iOS `PlaylistImporter` / `IosContainer.importPlaylistFromUrl`) accept a non-http link; remove any http-only guard on that path only.
- [ ] **Step 4: Run** the JVM and iOS shared tests, `./gradlew :app:testDebugUnitTest`, and build iOS. On a device or simulator with Subsonic: the sheet lists playlists, Import asks keep updated or snapshot, and the row then reads Imported.
- [ ] **Step 5: Commit** `feat: import a server's playlists from its plug-in sheet (#872)`.

### Task 8: A playlist whose source is gone becomes a snapshot

**Files:**
- Modify: `shared/.../playlist/PlaylistUpdateMode.kt` (add `isSourceGone`, `hostedStatusIsGone`, `goneSnapshotMessage`)
- Create: `class PlaylistSourceGoneException(val serviceName: String?) : Exception(...)` in `shared/.../playlist/PlaylistUrlImporter.kt`
- Modify: `shared/.../plugin/PluginManager.kt` `lookupPlaylist` (~552) and `shared/iosMain/.../IosResolverRuntime.kt` `lookupPlaylist`: the poll's catch writes `'error:reason:' + e.reason + ':' + e.message` when `e.reason` is set; a `not-found` reason throws `PlaylistSourceGoneException`; other errors keep returning null
- Modify: `shared/.../deeplink/ProviderPlaylistResolver.kt` (let `PlaylistSourceGoneException` through any catch)
- Modify: `shared/.../deeplink/PublicPlaylistFetch.kt` (`PlaylistFetchException(message, val status: Int? = null)`, set in `fetchOnce`)
- Modify: `shared/.../playlist/PlaylistLinkUpdater.kt` (`check` / `perform` / `refreshDueServiceLinks`: a gone source → `saveAutoUpdate(id, false)` and `notify(goneSnapshotMessage(...))`; new constructor param `notify: (String) -> Unit = {}`), `shared/.../playlist/HostedXspfService.kt` (`poll`: a `PlaylistFetchException` with `hostedStatusIsGone(status)` → same, through a `markGone: suspend (Playlist) -> Unit` param), `app/.../playlist/HostedPlaylistPoller.kt` (its own fetch: same rule)
- Wire `notify` on Android (`PlaybackController.showNotice`) and iOS (the coordinator notice `ServicePlaylistSaver` uses)
- Test: `shared/src/commonTest/.../playlist/GoneSourceSnapshotTest.kt` (port desktop's `gone-source-snapshot.test.js`)

- [ ] **Step 1: Write failing tests:** `goneSnapshotMessage("Mix", "Subsonic")` and `goneSnapshotMessage("Mix", null)` match the Global Constraints copy; `hostedStatusIsGone` true for 404 and 410, false for 500; a kept-updated service-link playlist whose lookup throws `PlaylistSourceGoneException` becomes `autoUpdate = false`, keeps its tracks and notifies once; any other failure leaves it kept updated; a hosted XSPF answering 410 becomes a snapshot; Check now on a gone source returns the gone message.
- [ ] **Step 2: Run** `./gradlew :shared:testDebugUnitTest --tests "*GoneSourceSnapshotTest*"`. Expected: FAIL.
- [ ] **Step 3: Implement.** Keep `PlaylistHostContractTest`-style byte-identical checks green if the poll's JS string lives in a shared block.
- [ ] **Step 4: Run** `./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest` and the iOS shared tests. Expected: PASS.
- [ ] **Step 5: Commit** `feat: a kept-updated playlist whose source is gone becomes a snapshot (#872)`.

### Task 9: Docs

**Files:** `CLAUDE.md` (the "Local files are the library" / Collection section: the plug-in feed, `PluginLibraries`, the overlay, the switch, playlists; the playlist-link section: gone → snapshot), `iosApp/AGENTS.md`, `README.md` feature list.

- [ ] **Step 1:** `grep -rn -i "library feed\|LibraryFeed\|plug-in's library\|keep it updated" --include='*.md' .` and update every place that now describes old behaviour, as CLAUDE.md requires.
- [ ] **Step 2: Commit** `docs: a plug-in's library and playlists, gone sources (#872)`.

---

## Phase 2: Plex (its own PR, after phase 1 merges)

1. With the person's go-ahead, change desktop's `plugins-src/plex/manifest.json`: `capabilities.mobile: true` and `minAppVersion` `android` / `ios` set to the first app versions carrying phase 1; bump the plug-in version; `node scripts/build-axes.js`; open the desktop PR.
2. After the marketplace has it, check on the Pixel and the iOS simulator: Plex sign-in (plex.tv PIN through `openExternal`), server and library choice, the Collection shows Plex tracks with the Plex icon, a Plex track plays (plex.direct https), playlists list and import. A plain-http server's tracks show "Check Plex's settings".
3. Decide with the person whether to bundle `plex.axe` on both apps (`BundledPluginCopiesTest` keeps the copies identical); otherwise it arrives through marketplace sync.
4. Update the docs' "Plex first" wording.
