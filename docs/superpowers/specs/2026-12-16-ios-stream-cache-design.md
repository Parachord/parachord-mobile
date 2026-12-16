# iOS stream cache (#974) — design

## Intent

Android has an opt-in stream cache (#971): Settings → General → **Stream Cache**. When it's on, the parts of a Subsonic or Amazon Music track that have been played are kept on the device. Replays and seeks into those parts then come from disk, not the network. iOS gets the same feature, built as far as possible from the shared code #971 added. It's parity work: the same setting, the same services, the same limits, the same words.

## Goals

- **One shared feature.** The same opt-in switch, size presets (100 MB, 250 MB default, 500 MB, 1 GB, 2 GB), usage readout and **Clear** as Android, with the text from the shared `PlaybackCacheCopy`. It's off by default.
- **Which tracks are cached.** iOS caches tracks played through a plug-in's `getStreamUrl` whose service is cacheable (`PlaybackCacheRules.isResolverSupported`). That means Subsonic, plus Amazon Music purchases, which play as plain MP3 on iOS.
- **Pieces are cached as they play.** A track that's partly played keeps the part that was heard. A seek into that part is served from disk, and no byte is fetched twice.
- **The cache key is the shared, credential-free one** (`PlaybackCacheRules.buildStreamCacheKey(resolver, url, trackId)`). No credential, and no full stream URL, is ever written to disk, a file name or a log line.
- **The size limit holds.** When the cache passes its limit, whole tracks are evicted, least recently used first. A lower limit trims the cache at once.
- **Servers that won't send byte ranges are cached too** (parity with Android's `CacheDataSource`; the user chose this). That covers a converted stream, such as a server forcing MP3 at 128k, or any response without `Content-Range`. It is cached whole as it plays from the start, and kept only if it plays to the end.

## Non-goals

- **Amazon catalog tracks (FairPlay HLS).** AVPlayer won't send protected HLS through a resource loader. They need `AVAssetDownloadURLSession` with persistent keys, which belongs to #972.
- Local files, the Spotify and Apple Music apps, SoundCloud, Bandcamp and anything else not played through `getStreamUrl`.
- Prefetching or downloading ahead of playback. Only what AVPlayer asks for is cached.
- **Offline play.** Each play still asks the plug-in for a fresh stream address (`getStreamUrl`) and passes today's no-network rules. So the cache saves data and makes replays and seeks faster, but it doesn't make a track play with no connection. Android works the same way. The docs say so.
- The plug-in-declared cacheability in #975. This change reads the same `PlaybackCacheRules` Android does, so #975 later changes both apps at once.

## Anti-goals (a failure even if it works)

- **A credential on disk or in a log.** Subsonic's `u`/`t`/`s`/`p`/`apiKey`, Amazon's signatures, or `user:pass@`.
- **A cache problem that stops a track playing.** Any read error, write error, full disk or corrupt index must fall back to the network for that request. The next play may skip the cache for that track; it must never fail.
- **Playback that changes when the cache is off.** With the switch off, a track goes to `AVPlayerItem(url:)` exactly as today.
- **Background, lock-screen or car playback that gets worse.** For example, the resource loader stalling when the app is backgrounded.

## Constraints

- **Shared logic goes in `shared/commonMain`.** That covers the piece bookkeeping, eviction and key rules (CLAUDE.md: build both platforms as shared code). Swift keeps only the AVFoundation glue and file and network I/O. iOS has no XCTest target, so `commonTest` (run on the iOS simulator by `:shared:iosSimulatorArm64Test`) is where the logic is tested.
- The commonMain rules apply: no `java.*`, no `Dispatchers.IO`, no `System.currentTimeMillis()`, and no commas in backtick test names.
- **The settings are renamed in code only.** #971's `exoPlayerCacheEnabled` / `exoPlayerCacheMaxBytes` / `getExoPlayerCacheSettings` / `setExoPlayerCache*` and `DEFAULT_EXOPLAYER_CACHE_ENABLED` become neutral names: `streamCache…`, `DEFAULT_STREAM_CACHE_ENABLED`. The stored keys (`exoplayer_cache_enabled`, `exoplayer_cache_max_bytes`) stay, so Android users keep their settings. Android's callers are updated in the same change. *(My call; the user agreed to it.)*
- `PlaybackRouter.playPluginStream`'s rule still holds: the stream URL lives for this play only and is never logged. The real URL stays in memory in the loader for the life of the item.

## Approaches considered

1. **Cache pieces as they play (picked).** AVPlayer gets an `AVURLAsset` on a private scheme, and an `AVAssetResourceLoaderDelegate` answers its byte-range requests. A range that's on disk is served from disk. Otherwise it's fetched from the real URL with `URLSession`, streamed to AVPlayer and written to disk on the way through. Like Android's `SimpleCache`: partial plays and seeks are cached and nothing is fetched twice. It's the most code.
2. **Cache whole files.** Play from the network as today, download the file alongside, and play from `file://` next time. Simpler, but the first play uses the data twice, a skipped track is never cached, and seeks on the first play gain nothing.
3. **A third-party caching library.** Saves writing the range bookkeeping, but adds a dependency the project doesn't have and wouldn't use the shared key rules.

The user picked 1. `AVAssetDownloadURLSession` was ruled out because it handles only HLS, and Subsonic and Amazon purchases are progressive files.

## Design

### Shared (`shared/src/commonMain/.../playback/`)

**`StreamCacheIndex`** is pure logic over a serializable model, with no I/O. It holds, per cache key:
- the file's total length, if known;
- the content type the server sent;
- the byte ranges stored, as sorted, merged half-open intervals;
- the last-used time;
- the on-disk size, which is the sum of the stored ranges.

It answers:
- **`plan(key, offset, length)`**: split a requested range into the parts that are on disk and the parts to fetch, in order.
- **`recordWritten(key, range)`**: merge a range in after a successful write.
- **`startSequential(key)`**, **`recordComplete(key, length, type)`** and **`isServable(key)`**: whole-file mode. A `partial-sequential` entry is never served, and is dropped at the next `plan`.
- **`mode(key)`**: `RANGED`, `SEQUENTIAL` or unknown, so a later play skips the probe.
- **`setInfo(key, totalLength, contentType)`**: record what the server reported.
- **`touch(key, now)`**: mark a track used.
- **`evictionsFor(limitBytes)`**: the keys to delete, oldest first, until the total is at or under the limit. A key in use right now is never evicted; the caller passes the active keys.
- **`remove(key)`**, **`clear()`** and **`totalBytes()`**.
- **`encode()` / `decode()`**: JSON through kotlinx.serialization, so the index survives restarts. A decode failure means an empty index, and the files are then cleared.

All of this is tested in `commonTest`:
- range merging and overlap;
- `plan` on empty, partial and full coverage;
- a requested length past the end of the file;
- LRU order, and keys in use being protected;
- the whole-file states: a partial entry is never served, a complete one is served, and a partial one is dropped on the next play;
- round-tripping, and a corrupt index being treated as empty.

**`StreamCacheStore`** is the coordinator, also in shared. It owns one `StreamCacheIndex` behind a `Mutex`, the enabled flag and limit (collected from `SettingsStore`), and a usage `StateFlow`. It calls platform I/O through lambdas, following the lambda-forwarding pattern:
- `readIndex`, `writeIndex`;
- `deleteFile(key)`, `clearFiles()`.

It decides:
- whether a play is cached (enabled, and `PlaybackCacheRules.buildStreamCacheKey` returns a key);
- what to evict after a write or a limit change;
- when to save the index (debounced, and on a limit change, a clear, or the app moving to the background).

Files are named by a hash of the cache key, never the key itself.

Android keeps Media3's `SimpleCache`. `StreamCacheIndex` and `StreamCacheStore` are used only by iOS today, but they hold no iOS code, and they're where Android's rules would go if it ever dropped `SimpleCache`.

### iOS (Swift, `iosApp/Parachord/`)

- **`StreamCacheLoader`** (new) is the `AVAssetResourceLoaderDelegate` for one item. It's created by `IosAVPlayer.load(url:…, cacheKey:)` when `StreamCacheStore` says the play is cached. The asset URL is `pcstream://<opaque id>`, an id private to that item. The delegate keeps the real URL in memory.
  - **Content information request:** taken from the index if a total length and type are known. Otherwise it does a ranged GET of `bytes=0-1`, reads `Content-Range` (the total) and `Content-Type` (mapped to a UTI), and records them.
  - **Data request:** asks `plan` for the requested range. Pieces on disk are read from the track's sparse file and handed to `respond(with:)`. Missing pieces are fetched with `URLSession` (`Range: bytes=a-b`), streamed to `respond(with:)` as they arrive, and written to the file at their offset. On a complete write it calls `recordWritten`. A cancelled request cancels its fetch and keeps what was written.
  - **No ranges (whole-file mode):** the first response decides. A `200` rather than `206`, no `Content-Range`, or an unknown length switches the item to whole-file mode.
    - The loader reads the body once, from offset 0. It answers AVPlayer's requests from what has arrived (a request beyond that waits for it) and appends each part to the file.
    - When the body ends, `recordComplete` marks the entry complete. Until then the index holds it as `partial-sequential`, which is never served and is deleted at the next play.
    - A later play of a complete entry is served from disk with ranges, like any other.
    - On the first play, a seek past what has arrived waits for the read to get there. That's how AVPlayer already behaves on such a server.
    - The index records whether a key is ranged or whole-file, so later plays skip the probe.
  - **Errors:** a disk error, an unreadable index, or a network error partway through a write stops caching for that item. The loader passes the network through for the rest of the play, and the partial data isn't recorded. The track always plays.
- **The data files** are one sparse file per key in `Library/Caches/StreamCache/`, named by the key hash, written with `FileHandle` at offsets. The index is `index.json` in the same folder. `Caches` can be purged by iOS; a missing file with an index entry is treated as a miss, and the entry is dropped.
- **`PlaybackRouter.playPluginStream`** passes `source.resolver` and `trackId` to `avPlayer.load`. `IosAVPlayer.load` asks `IosContainer.streamCacheKey(resolver, url, trackId)`, which returns nil when the cache is off, or the service isn't cacheable. With a key it builds the `pcstream` asset. Otherwise it builds `AVPlayerItem(url:)` as today.
- **Settings → General** gets a **Stream Cache** section from `PlaybackCacheCopy`: the description, the enable switch, size presets as a picker (dimmed when off), "X of Y" usage, and **Clear** (enabled when usage > 0). It's backed by `IosContainer`/`SettingsViewModel` calls into `StreamCacheStore`, in the house style of the existing General sections (`switchRow`, `PC` tokens).

### Shared iOS bridge (`IosContainer`)

These are flattened, Swift-friendly calls into `StreamCacheStore`:
- `streamCacheKey(resolver, url, trackId): String?`;
- `streamCachePlan` / `streamCacheRecordWritten` / `streamCacheInfo` / `streamCacheSetInfo`, or a small `IosStreamCache` facade;
- `streamCacheFilePath(key)`;
- `markStreamCacheFailed(key)`;
- the settings getters, setters and flows;
- `clearStreamCache()`.

`Long` ranges pass as `Int64`.

## Left to the builder

- The exact facade shape between `StreamCacheStore` and Swift (one `IosStreamCache` class or `IosContainer` methods), following `iosApp/AGENTS.md`'s bridging rules.
- How the content type maps to a UTI. `UTType(mimeType:)`, defaulting to `public.mp3`, is enough.
- The index save debounce interval and the fetch chunk size.
- Where the pieces load in `IosAVPlayer` (the new `load` parameter versus a separate method).

## Checking it

- `:shared:testDebugUnitTest` and `:shared:iosSimulatorArm64Test` pass, with the new `StreamCacheIndex` / `StreamCacheStore` tests. `:app:testDebugUnitTest` and the Android build pass after the rename.
- **iOS simulator, against a Subsonic server** (a public Navidrome demo):
  - With the cache on, a played track replays with no network requests for the cached range.
  - A seek back into a played part is served from disk.
  - A seek forward fetches only the new range.
  - Usage updates, and Clear empties the folder and resets usage.
  - With the cache off, nothing is written and playback is as before.
  - A converted stream (`format=mp3&maxBitRate=128`, which the demo serves without ranges) plays as today on its first play. After one full play, its second play comes from disk. A first play stopped halfway leaves nothing cached.
- Lock-screen and background playback of a cached track work.
- `grep` of the cache folder and the device log for the Subsonic user and token finds nothing.
- Docs:
  - `docs/agents/playback-and-handlers.md`: the stream cache section now covers iOS;
  - `iosApp/AGENTS.md`: a new section;
  - the README feature line drops "Android".
