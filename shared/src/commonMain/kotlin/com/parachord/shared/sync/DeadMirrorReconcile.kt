package com.parachord.shared.sync

/**
 * Pure decision logic for safely reconciling "is this mirror gone?" during a
 * playlist pull. Absence from a provider's just-fetched list is NOT proof a
 * mirror was deleted — the fetch may have been partial (a mid-pagination
 * timeout, an API truncation), and acting on that would mass-delete live
 * playlists. Every destructive action (row removal OR chip/link detach) is
 * therefore gated on a targeted existence PROBE that returns an explicit 404.
 *
 * Mirrors the codebase's pure-function pattern ([PlaylistMerge],
 * [computeNwayPropagationPlan], NwaySourceAuthority) so the dangerous logic is
 * unit-testable without a live provider or DB.
 *
 * A 404 isn't proof on its own either: an outage can answer 404 for every
 * playlist. So it counts only while the service is answering, which means one
 * playlist from its own list ([controlFor]) has to exist when asked for
 * (#1009, desktop parachord#1719 `serviceIsAnswering`).
 */
object DeadMirrorReconcile {

    /**
     * Of [localExternalIds] (mirrors we currently track for one provider), the
     * ones ABSENT from [bulkRemoteIds] (the provider's just-fetched list). These
     * are SUSPECTS only — absence alone is not proof; each must be probe-confirmed
     * before any destructive action.
     */
    fun suspectedGone(localExternalIds: Set<String>, bulkRemoteIds: Set<String>): Set<String> =
        localExternalIds - bulkRemoteIds

    /**
     * Of [suspected] mirrors, the ones the service answered [RemotePresence.Gone]
     * for. A missing entry, Exists or Unknown never counts: a transient or
     * unavailable probe must not lead to a removal. Not yet proof: see [confirmedGone].
     */
    fun answeredGone(suspected: Set<String>, probe: Map<String, RemotePresence>): Set<String> =
        suspected.filter { probe[it] == RemotePresence.Gone }.toSet()

    /**
     * The playlist from the service's own list ([listed]) to ask about before a 404
     * is believed. One the user owns when there is one: Spotify answers 404 for its
     * own editorial and algorithmic playlists, though it lists them. Null when the
     * list is empty, and then nothing is confirmed. Desktop trusts an empty list,
     * because it only marks a copy; here the copy is detached, so an empty answer
     * during an outage would cost every one of them.
     */
    fun controlFor(listed: Collection<SyncedPlaylist>): String? =
        (listed.firstOrNull { it.isOwned } ?: listed.firstOrNull())?.spotifyId

    /**
     * The mirrors to act on: [answeredGone], only when the [control] playlist
     * clearly exists. [control] null means there was nothing to ask about.
     */
    fun confirmedGone(answeredGone: Set<String>, control: RemotePresence?): Set<String> =
        if (control == RemotePresence.Exists) answeredGone else emptySet()

    /**
     * The per-playlist channel-override to WRITE when detaching a dead
     * [deadProvider] mirror: the playlist's current EFFECTIVE channels minus the
     * dead provider.
     *
     * [effectiveChannels] MUST be the override-aware effective set (override ?:
     * prefix+links), e.g. `getPlaylistMirrors(id).keys`. Seeding from the
     * EFFECTIVE set is deliberate and load-bearing in BOTH directions:
     *  - it preserves every OTHER still-live mirror (a bare link-derived set
     *    could silently drop a mode-default Spotify/AM mirror — the
     *    channel-override-is-an-allowlist rule); AND
     *  - it RESPECTS an existing override, so detaching never re-enables a
     *    provider the user had turned off. (Seeding from the raw links instead
     *    would resurrect user-disabled providers — the opposite bug.)
     *
     * May return empty — when the dead mirror was the playlist's only enabled
     * provider, the result is "syncs with nothing" (now purely local). Callers
     * MUST still WRITE the empty set (it persists via a sentinel that round-trips
     * as emptySet, NOT null); falling back to null would let the stale id-prefix
     * or a lingering link resurrect the chip.
     */
    fun overrideAfterDetach(effectiveChannels: Set<String>, deadProvider: String): Set<String> =
        effectiveChannels - deadProvider
}

/** What a service said when asked whether one playlist exists. */
enum class RemotePresence {
    /** It served the playlist. */
    Exists,

    /** It answered 404 for the playlist itself. */
    Gone,

    /** It couldn't say: an error, a rate limit, no sign-in, or no way to check. */
    Unknown;

    companion object {
        fun fromStatus(status: Int): RemotePresence = when (status) {
            in 200..299 -> Exists
            404 -> Gone
            else -> Unknown
        }
    }
}
