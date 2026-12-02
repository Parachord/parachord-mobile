# Car tabs: Home, Recommendations, Collection, Playlists — design

Date: 2026-12-02. Follows #929 (the car browse tree). iOS voice follow-up: #932.

## Intent

The car's top level should read like the phone app. #929 put Home's rows and the
Recommendations page together under one "For You" tab and gave Albums and Artists
their own tabs; the phone has Home, Recommendations and Collection as separate
places. This change makes the car match the phone, adds Friends, and lets Android
users start music by voice.

## What gets built

**Root tabs (four, the most a car shows):** Home, Recommendations, Collection,
Playlists, with the phone's page icons (shared `PageIcon`): Home = House,
Recommendations = Radar, Collection = Library, Playlists = ListMusic. For You,
the Albums tab and the Artists tab go.

**Home** — the phone's Home rows that #929 already serves, in this order:
1. Collection Radio (the radio tile)
2. Jump back in
3. Made from your listening (Recent Loves, then the mixes)
4. Your playlists, freshest first (Home's `freshestPlaylists`, 6) — new in the car
5. Fresh Drops
6. Critical Darlings
7. On air now (unchanged: a tap starts Listen Along)

**Recommendations** — the recommendation tiles that were in For You
(`carForYouTiles`: albums, artists, playlists you might love, grouped by type,
same budgets). No source filter, no Listeners row.

**Collection** — a list:
1. Collection Radio (plays everything shuffled)
2. Artists › (today's Artists list and artist pages)
3. Albums › (today's Albums list and album pages)
4. Tracks › — new: Shuffle first, then the Collection's merged songs A-Z
   (`CollectionRepository` songs, same fallback as Collection Radio), capped;
   a tap plays from that song through the list.
5. Friends › — new: every saved friend A-Z with their avatar (avatar
   placeholder otherwise); a friend on air shows what they're playing under the
   name. A tap opens the friend's page.

**A friend's page** — new:
- Listen Along (only while they're on air; same action as On air now)
- Play recent listens (`FriendsRepository.getFriendRecentTracks`)
- their top tracks, each playable (`FriendsRepository.listenerTopTracks`)

**Playlists** — unchanged: Loved Songs first, then playlists freshest first.

**Voice (Android Auto and Android Automotive).** "Hey Google, play X on
Parachord" arrives as a play request whose item has no media id and a
`requestMetadata.searchQuery`. Today it's ignored. Now:
- a query: search with the app's resolver search (the same shared search the DJ's
  `play` tool uses, `ResolverSearch` + `selectBestMatch`), play the best track
  match; if the words name an artist or an album better than a track, play that
  artist's top tracks or that album. The rule that picks between them lives in
  shared code, so CarPlay's Siri (#932) reuses it.
- no query ("play Parachord"): resume what's queued; with nothing queued, start
  Collection Radio.
- nothing found: play nothing and say so through the car's error message.
- Android Automotive also gets the `MEDIA_PLAY_FROM_SEARCH` declaration if a
  device check shows the Assistant needs it.

## Constraints

- Shared code first: the tree, ids, groups and the voice pick live in
  `com.parachord.shared.car`; CarPlay gets the same tabs, Collection list, Tracks,
  Friends and friend page in this change (it renders `CarBrowse` already). Only
  voice is Android-only, tracked in #932.
- Ids stay stable keys, never positions (CLAUDE.md car rules). Old For You ids
  (`for-you:…`) can still arrive from a car's cache: keep them playable.
- Docs: CLAUDE.md's car section and `iosApp/AGENTS.md` describe the new tree.

## Approaches

One sensible way: extend the shared `CarBrowse` tree (already the single source
for both cars) with the new tab ids, the Collection list, Tracks, Friends and the
friend page, and add the voice handling to `PlaybackService`'s play path calling
a shared pick. Keeping For You and adding tabs beside it was ruled out (four tabs
max); a separate voice search path outside the shared search was ruled out
(the two cars would answer the same words differently).

## Left to the builder

Caps for Tracks and Friends, the exact section titles, how the voice pick scores
artist vs album vs track, and whether AAOS needs the manifest declaration
(check on the Desktop Head Unit / an emulator).
