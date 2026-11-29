# Last.fm: a refused key is "unavailable", and no scrobble is lost (#718)

## Why

From 1 December 2026 a Last.fm API key works only while its owner has Last.fm Pro. Mobile ships one built-in key (`AppConfig.lastFmApiKey`) and has no user key, so desktop's switch to the built-in key (parachord#1540) has nothing to mirror here. What mobile needs is to fail well when that key is refused anyway (a lapse, a suspension).

Today both apps parse `{"error":10}` into the ordinary response type, so callers see an empty answer: empty charts, empty similar artists, empty friends' plays, some of them cached as results. And a scrobble that fails for any reason, offline included, is dropped: mobile has no retry queue.

## Goals

- Every Last.fm reply is classified in one shared place: ok, rate-limited (`29` or HTTP 429), key refused (`10`, `26`), session invalid (`9`), failed (any other error or non-2xx). Error `6` (not found) and `17` (hidden listening) stay answers: their callers already handle them.
- A refused key throws `LastFmUnavailableException`, never an empty answer, so nothing caches it as "nothing found". Callers that keep their last answer on a failure then show it.
- A rate-limit body (`29`) arms the gate's cooldown like an HTTP 429.
- A failed scrobble is queued and sent later, for every scrobbler (Last.fm, ListenBrainz, Libre.fm), with desktop's queue rules (`scrobbler-loader.js`): at most 500 items (oldest dropped), 14 days, 10 tries; a rejected sign-in keeps that service's items and stops its pass; a service that isn't signed in keeps its items.
- Retries run at launch (desktop), after a scrobble to that service goes through, and after signing in to it (desktop retries when a scrobbler registers). The second and third are mobile's, since a phone app runs for days.
- Session invalid: three `9`s in a row on signed calls (desktop's rule) mark Last.fm as needing a new sign-in; a signed call that works resets the count; signing in clears it. Mobile doesn't sign the user out itself.
- The user is told once per session (a snackbar), and the Last.fm settings section says so while it's true. Both clear on the first reply that works (key) or a new sign-in (session).

## Non-goals

- A user-supplied Last.fm key (desktop's Advanced keys). Mobile has none.
- Changing `lastfm.axe`: it already throws on every error but `6`.
- Love push retries (`LovesPushService` already leaves the idempotency key unwritten on a throw, so Backfill retries it).

## Anti-goals

- Libre.fm's replies (same client, its own URL) must never change Last.fm's status.
- A refused key must never write a cached miss or an empty cache entry.
- A retry must never send one listen twice (passes serialize; a retry's own success doesn't start another pass).

## Approaches

1. **Classify in `LastFmClient` (chosen).** `guardedGet` and `postSigned` read the body once, classify it, throw typed exceptions, and report to a shared `LastFmStatus`. Every caller gets the rule without changes beyond the audit.
2. Classify in each caller. Rejected: a dozen call sites, the drift desktop's single chooser exists to prevent.
3. A Ktor plugin on the shared `HttpClient`. Rejected: it can't throw domain exceptions per call cleanly, and Libre.fm shares the host's shape on another URL.

## Copy (shared, `LastFmCopy`)

- Key refused (snackbar and settings line): "Last.fm turned down Parachord’s API key, so Last.fm is unavailable for now. Your scrobbles are saved and will be sent once it works again."
- Session invalid (settings line): "Last.fm signed you out. Sign in again to keep scrobbling. Your scrobbles are saved."

## Left to the builder

- Exact exception class names beyond `LastFmUnavailableException`.
- Where each app's snackbar is raised from, provided it's once per session per state.
- Wording inside logs (never a key, session key or signature).

## Not code

The accounts owning the mobile and desktop keys need Last.fm Pro (or a partner exception) by 1 December.

## Added after desktop parachord#1696

- The notice stays until dismissed and carries an "Open Last.fm" action to the Last.fm settings.
- A ListenBrainz token the service turns down (401 on submit) is told the same way: "ListenBrainz signed you out. Sign in again to keep scrobbling. Your scrobbles are saved.", with "Open ListenBrainz", once per session, and a line in its settings section until a scrobble goes through or a new token is saved. Its scrobbles are held in the queue meanwhile.
