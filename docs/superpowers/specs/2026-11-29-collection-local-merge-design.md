# Collection: local and saved music as one list, every row with every source (#713)

Desktop: Parachord/parachord#1532 (PR #1534) and #1691 (library feeds). Desktop's `src/renderer/lib/local-albums.js` is the reference; port it, with its tests as vectors.

## Why

The Collection shows the user's music. Today both apps read the `tracks`, `albums` and `artists` tables straight into the Songs, Albums and Artists tabs, with no merging:
- A song the user saved and also has as a file shows twice.
- Android writes a `local-album-N` row for every scanned album, so local albums look saved (a filled heart), the #705 mistake for albums. iOS writes no album rows, so on iOS local albums don't appear at all. The two apps show the same library differently.
- No scanner writes artist rows, so an artist known only from files isn't on the Artists tab.
- The album page reads only MusicBrainz and the services, never the files, so a home recording opens someone else's album or nothing.

Desktop fixed all of this in #1532: the Collection is built on every change from the saved records plus the local library, and **showing is not saving**. #872 (a plug-in's library, Plex first) adds more libraries to the same merge, so the merge takes a list of library feeds (#1691) from the start.

## Goals

1. **Songs.** One row per song. A saved song with a matching local file is one row: the saved record (its id, love state, sync sources) with the file's source added. Matching is library sync's rule (`SyncTrackMatch`): the same artist and title through `normalizeStr`, and compatible albums (the same album without a store's " - Single" / " - EP", or a placeholder on either side; an exact album match preferred). A library row matches at most one saved row. Unmatched rows show as they are.
2. **Albums.** One card per album:
   - Local tracks group by album artist (else track artist) and album title, identity `"<normalized artist>:<albumKey(title)>"` (desktop's `albumIdentity`).
   - Saved copies of one album ("X" and "X - EP" by one artist) are one card, and a local album that's also saved joins it. Display only: no saved record is rewritten.
   - The card is the saved copy without a store suffix, else the earliest saved (`pickCardCopy`); its cover and year come from the first copy that has one, else the files. `savedIds` lists every saved copy it stands for.
   - A merged card's tracks are the union of its copies' saved songs and its files, one row per song with every source, in disc and track order.
   - Albums with no title or a placeholder title ("Unknown Album", "Unknown", "No Album", "Single", a service's name) stay off the tab; their tracks still list on Songs.
3. **Artists.** The saved artists, plus each local artist who isn't saved (by id or normalized name): a file's album artist, else its track artist, skipping "Various Artists", "Various", "Unknown Artist", "Unknown". A local-only artist shows unfollowed.
4. **Showing is not saving.** Nothing derived from files is ever written as a saved row, hearted, followed, sent by library sync or love push. Only the user's own heart, follow or save saves it; undoing that leaves it listed, unsaved.
5. **Removing.**
   - A local-only album: "Remove from Collection" hides it. Its album key joins a persisted list (`collection_hidden_local_albums`, desktop's key); no row is written or deleted, nothing is tombstoned, no service is called; the files stay.
   - A saved album that also has files: every saved copy is removed with today's semantics, and its local copy is hidden, or it would come straight back.
   - Saving the album again clears the hide.
   - Artists can't be hidden.
   - Songs: unchanged (#705/#706: removing a heart from a scanned file keeps its row).
6. **Saving recognises a copy.** Saving an album checks for a saved copy with the same identity (`findSavedAlbumCopy`). "X" while "X - EP" is saved, or the reverse, writes nothing and says it's already in the collection. Another edition (different album title) still saves.
7. **The album page.**
   - When the album has local files, a provider result is accepted only if its title is the album's own (same `albumKey`). Otherwise, and when the providers find nothing, the page opens from the files: their tracks, disc and track order, the files' cover and year.
   - Desktop does this through the local-files plug-in's catalog; mobile has no such plug-in, so it uses the merged library directly.
8. **The artist page.** An artist no service knows (metadata finds nothing) opens on their local albums instead of "Artist not found".
9. **One merge, with feeds.**
   - The library side is a list of feeds, each `{id, tracks}`; today only local files.
   - `mergeLibraryFeeds` makes them one list: a song in two feeds is one row, the first feed's row with the other's sources added and its cover and length filling gaps; a row matches at most once; rows within one feed stay apart. With one feed it returns that feed's list unchanged.
   - #872 adds a feed and nothing else.
10. **Both apps, from shared code.** All rules in `shared/commonMain`. Android's Collection tabs and iOS's Collection screen draw the same merged lists.

## Non-goals

- A plug-in's library (#872).
- Library sync's own matching (`SyncTrackMatch.match`): unchanged.
- Love push and loves: unchanged (#705).
- Resolution: unchanged. Visible rows already resolve every source, local files included; the background sweep already skips local files (desktop's enrichment gate). A merged row's sources come from `TrackResolverCache` by title and artist, so a song that is saved and local shows both without new code.

## Anti-goals

- A local-only album, artist or song ending up in a sync push, love push, or saved table.
- Two apps showing one library differently.
- The Collection re-folding 100,000 names on every small change, so scrolling stutters.

## Data and storage

- **Saved tracks:** `tracks` rows with `inCollection = 1`.
- **Local library:** scanned or imported file rows (`resolver = localfiles`, id `local-` or `fileimport-`), whatever their `inCollection`. A hearted file is in both lists and merges with itself into one row.
- **Saved albums:** the `albums` table, minus scanner rows. Android's `MediaScanner` stops writing album rows. A one-time migration (Android only; iOS never wrote them) deletes rows whose id starts `local-album-`, marked done with a KvStore flag. A user's own save always uses the `album-<hash>-<hash>` id, so every `local-album-` row is a scanner row.
- **Saved artists:** the `artists` table (no scanner writes it).
- **Hidden local albums:** KvStore `collection_hidden_local_albums`, a JSON list of album keys, read with the collection.
- **Album ids:** derived cards use the existing formula `album-${title.hashCode()}-${artist.hashCode()}`, moved into one shared function, since eight view models build it by hand.
- **File tags (decided):** both scanners read and store each file's **album artist, disc number, track number and year**, as `isrc` is stored (#238): four nullable `tracks` columns, added at bind time on both apps (Android `AndroidModule`, iOS `DriverFactory`'s `addColumnIfMissing`). Android reads MediaStore's `ALBUM_ARTIST`, `TRACK` (disc × 1000 + track) and `YEAR`; iOS reads `MPMediaItem`'s `albumArtist`, `discNumber`, `albumTrackNumber` and `releaseDate`'s year. Each app rescans its files once after the update, so existing rows get the tags. Local albums group by album artist, else track artist; their tracks order by disc then track; the year comes from the files. This is settled now because it decides every local album's identity key, which the hidden list and card ids depend on.

## Approaches

1. **Build the lists in shared code from what's stored (chosen).** Port `local-albums.js` and the feed merge to a shared `CollectionLibrary`, fed by the DAO flows and the hidden list, and expose the merged songs, albums and artists as flows both apps draw. Matches desktop's rule; nothing derived is ever persisted.
2. **Store the merge in the database** with a library-only flag on albums and artists. Rejected: schema changes on both apps, drift from the files, and the sync leak this rule exists to stop.
3. **Merge in SQL.** Rejected: SQL can't fold "X" with "X - EP" or match across case and accents (why Search's Library section is matched in Kotlin).

## Constraints

- Desktop is the reference. A rule that differs from `local-albums.js` needs a reason in the code. Port desktop's tests (`tests/renderer/local-albums.test.js`, `library-feeds.test.js`) as shared vectors.
- Both apps in the same change. Each platform only maps the merged lists into its existing screens.
- Use the existing identity helpers (`normalizeStr`, `SyncTrackMatch.albumKey`, `isPlaceholderAlbum`); move them into one shared identity file if both callers need them.
- Performance: the merge runs off the main thread on change, with each row's keys computed once per rebuild. At 100,000 tracks a rebuild must stay well under a second on the JVM test bench (state the measured time in the PR). The ASCII fast path that `LibraryTrackSearch` uses is the model.
- Docs: CLAUDE.md's "Local files are the library, not loves" section, the "Not changed" note about local album rows, and `iosApp/AGENTS.md`.

## Calls made after the builder check

These were open in the first draft; each is the designer's call, marked so it can be checked:
- **Every Collection reader uses the merged lists**, as on desktop: the three tabs, Search's Library rows and Library albums, the collection counts, Home's "has music" check, play and queue on an album card (from the card's tracks, not an `albumId` lookup), and Collection Radio on the phone and in the car (`CarBrowse`). The car's Loved Tracks stays loves only.
- **The Collection tab's album menu** on an unsaved local-only card offers "Remove from Collection", which hides it (desktop's `collection-album` menu). Other screens' album menus are unchanged.
- **A hearted file with a saved service copy of the same song** is one row, keeping the saved record's id and heart. Un-hearting that row removes the saved copy as today and also clears the file's `inCollection`, so the row doesn't stay hearted. (On mobile a hearted file is both a saved row and a library row; desktop never has that case, so this adds test vectors of our own: the saved service row is matched first, then the file row folds in.)
- **A merged row is a plain `Track`**: the saved record. Its source badges come from `TrackResolverCache` by title and artist, so the file's source shows with no new field. Which source plays still follows the resolver order. `mergeLibraryFeeds` merges rows by keeping the first feed's `Track`, filling its cover and length from the other.

## Left to the builder

- Where the merged flows live (a new `CollectionLibrary` repository class or functions on `LibraryRepository`), as long as both apps read the same one.
- The album-page and artist-page fallbacks' exact wiring on each platform.
- How a merged album card's menu reaches every saved copy for removal (`savedIds`).
