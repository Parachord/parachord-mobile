# Jump back in: albums in progress from listening history (#1034 phase one)

## Intent
Jump back in only knows what this device played, so an album started on desktop (or in Spotify's own app) isn't offered on the phone or in the car. Idea from theli-ua: start an album at your desk, get in the car, press the tile, carry on. ListenBrainz (else Last.fm) already records the listening, so read it.

## Goals
- Jump back in's album tile can offer an album partway through on another device or app, and Play resumes at the next track.
- Shared code only (`shared/commonMain`), so Android, iOS, Android Auto and CarPlay all get it from the existing `jumpBackInTiles` / `HomeQueues` path.

## Non-goals
- Playlists and mixes. Listens don't record which playlist they came from (phase two, via Achordion, jherskowitz/achordion#133).
- Syncing this device's record anywhere.
- Desktop: it gets the same rule through Parachord/parachord#1811.

## Anti-goals
- A playlist or radio that happens to play two tracks of one album must not produce an album tile.
- No extra MusicBrainz traffic on the 1 req/s queue beyond what the album lookup already does, and no request per listen.
- Nothing slows Home: the fetch never blocks a render.

## The rule (decided with the user)
An album is in progress when, in the newest-first listen history:
- the newest **run** of consecutive listens from one album (same normalized album title and artist) has **at least 2 listens**;
- those listens, oldest to newest, sit at **increasing positions** in the album's track list (gaps allowed: 1 → 3 counts, 5 → 2 doesn't);
- the newest listen is within `RecentContexts.MAX_AGE_MS` (14 days).

Positions come from the same track list Play loads, `MetadataService.loadAlbumTrackList(title, artist)`, so `played` and `resumeKey` use that list's `RecentContexts.trackKey`s and `resumeTracks` matches them exactly. Listens match tracks by normalized title (the album is already fixed). A listen that matches no track breaks the run.

The entry: `key` = `contextKey` of `PlaybackContext(ALBUM_CONTEXT, title, artist)`; `context` the same; `lastPlayedAt` = the newest listen's time; `total` = track-list size; `played` = the matched tracks' keys; `resumeKey` = the track after the furthest played (null after the last track, so the existing finished rule applies, as does the 90% rule); `nextKey` = the one after that. If ListenBrainz's playing-now track belongs to the album at a later position, the resume point is that track instead.

## Merging into the record
Merge into `RecentContextsStore` (so the local tracker carries the entry on as the user plays here):
- no local entry for the key: add it;
- a local entry newer than the remote one: keep it, adding the remote `played` keys;
- a remote entry newer than the local one: the remote resume point, `lastPlayedAt` and `nextKey` win; `played` is the union, unless the local entry was finished, in which case the remote one replaces it (played again elsewhere starts afresh, as `noteTrackStart` does).

This device's own plays come back through ListenBrainz too; the merge is idempotent for them.

## When it runs
On `HomeSession.onVisible` and when the car builds its Home rows, at most once every 5 minutes, in the background. Sources: ListenBrainz `getRecentListens(username, count = 50)` + `getPlayingNow` when a ListenBrainz username is set; otherwise Last.fm `user.getRecentTracks` when a Last.fm username is set; otherwise nothing. At most 3 candidate albums are looked up per run (the album lookup is cached). A failed request changes nothing.

## Approaches considered
- **Listens + the app's own album lookup (chosen):** the resume point matches what Play loads; the lookup is cached and already used by the tile.
- Listens + a direct MusicBrainz release lookup by `release_mbid`: exact release, but a second track-list source that may not match what Play loads, and more traffic on the 1 req/s queue.
- Derive entries at render time without storing: no merge, but the tile flickers until the fetch finishes, and local plays wouldn't carry the remote progress on.

## Left to the builder
File and class names; where the 5-minute throttle lives; the `LbListen` / Last.fm mapping into one listen shape; the docs (`docs/agents/library-home-and-discover.md` → "Unfinished contexts", `iosApp/AGENTS.md` if it describes Jump back in).
