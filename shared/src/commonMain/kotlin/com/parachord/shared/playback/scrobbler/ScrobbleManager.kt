package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.AchordionClient
import com.parachord.shared.api.SubmitTrackLinksRequest
import com.parachord.shared.api.TrackLink
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.model.Track
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.concurrent.Volatile
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Minimal playback snapshot the scrobble threshold logic needs. Decouples the
 * shared [ScrobbleManager] from each platform's playback-state holder — Android
 * maps `PlaybackStateHolder.state` into this; iOS maps its queue coordinator.
 * `position` / `duration` are milliseconds (the manager converts to seconds).
 */
data class ScrobbleState(
    val currentTrack: Track?,
    val isPlaying: Boolean,
    val position: Long,
    val duration: Long,
)

/**
 * Dispatches scrobble events to all enabled scrobblers (#193, KMP-shared so iOS
 * scrobbles through the same instances as Android). Mirrors the desktop's
 * scrobble-manager.js.
 *
 * Scrobbling rules (Last.fm / ListenBrainz spec):
 * - Send "now playing" when a track starts.
 * - Send "scrobble" after max(30s, min(duration/2, 240s)).
 * - Only scrobble once per track play.
 * - Passing the threshold also emits [listened], with scrobbling on or off (#977).
 *
 * Two platform-coupled concerns are forwarded as constructor params:
 *  - [playbackStateFlow] — the platform's playback state mapped to [ScrobbleState].
 *  - [dispatchToPlugins] — fire-and-forget hand-off to the JS-side
 *    `window.scrobbleManager` registry (achordion telemetry). Android wires the
 *    WebView/JsBridge + resolver-cache source-map here; iOS supplies its own
 *    (PluginManager) or a no-op. Kept off the shared path because building the
 *    desktop-shaped `sources` JSON depends on each platform's resolver cache.
 *
 * [achordionClient] is the NATIVE Achordion track-links submit (#215). On scrobble
 * the manager POSTs the track's streaming links to Achordion directly, so the
 * link-cache pre-warm does NOT depend on the achordion `.axe` JS plugin being
 * synced + registered + dispatched (that JS path is fragile + opaque on mobile —
 * see [dispatchToPlugins]). Mirrors ShareManager's submit gates. Nullable so tests
 * and platforms without a configured bearer token can omit it.
 */
class ScrobbleManager(
    private val settingsStore: SettingsStore,
    private val playbackStateFlow: Flow<ScrobbleState>,
    private val scrobblers: Set<Scrobbler>,
    private val trackDao: TrackDao,
    private val mbidEnrichment: MbidEnrichmentService,
    private val dispatchToPlugins: (eventName: String, track: Track) -> Unit = { _, _ -> },
    private val achordionClient: AchordionClient? = null,
    /**
     * All resolved sources for a played track, from the platform resolver cache.
     * Lets the native Achordion submit send EVERY high-confidence per-service link
     * (Spotify / Apple Music / SoundCloud / Bandcamp …), not just the flat-field
     * trio carried on the [Track] (#276). Returns empty on a cache miss, in which
     * case [submitToAchordion] falls back to the flat fields. Synchronous: both
     * platforms back it with an in-memory cache (and iOS bridges a Swift closure).
     */
    private val resolvedSourcesFor: (Track) -> List<ResolvedSource> = { emptyList() },
    /** How long the scrobble-time MBID lookup may hold a listen ([MBID_LOOKUP_BUDGET_MS]). */
    private val mbidLookupBudgetMs: Long = MBID_LOOKUP_BUDGET_MS,
    /**
     * The listens a scrobbler didn't take, sent later (#718). Retried at
     * [startObserving] (desktop's launch pass), after a scrobble to that
     * scrobbler goes through, and after signing in to it ([retryQueued]).
     */
    private val failedQueue: FailedScrobbleQueue? = null,
    /**
     * Which services turned down the sign-in (#718). Not Last.fm: its refused
     * key or session is `LastFmStatus`'s. Null leaves it unrecorded.
     */
    private val signInNotices: ScrobblerSignInNotices? = null,
) {
    companion object {
        private const val TAG = "ScrobbleManager"

        /**
         * The scrobble-time MBID lookup runs before any scrobbler is asked, so
         * a mapper that never answers held every scrobble (and the now-playing
         * ping) for the HTTP client's 60 s. After this the listen goes out with
         * the identity already on the track (desktop parachord#1669).
         */
        const val MBID_LOOKUP_BUDGET_MS = 5_000L
    }

    // The observe loop below is a long-lived fire-and-forget launch running the
    // full processPlaybackState → refreshTrackMbids → dispatch chain. An uncaught
    // exception there (e.g. a network throw from the MBID/canonical-name lookup)
    // would otherwise abort the process on a handler-less scope — SIGABRT on
    // Kotlin/Native, default-handler crash on Android. Scrobbling is best-effort;
    // log and keep the app alive.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "Scrobble coroutine failed (ignored): ${e.message}", e)
            },
    )
    private var observeJob: Job? = null
    private val scrobblersById: Map<String, Scrobbler> = scrobblers.associateBy { it.id }

    // Track state for scrobble threshold logic.
    @Volatile private var currentTrackId: String? = null
    @Volatile private var nowPlayingSent = false
    // Whether the now-playing we sent carried a real (engine) duration. If the
    // first now-playing went out before the engine reported a duration, we
    // re-send once when it becomes known so LB gets a correct playing-now TTL (#347).
    @Volatile private var nowPlayingDurationSent = false
    @Volatile private var scrobbleSubmitted = false
    @Volatile private var trackStartTimestamp: Long = 0

    private val _listened = MutableSharedFlow<Track>(extraBufferCapacity = 16)

    /**
     * A track passed the scrobble threshold, whether or not scrobbling is on
     * (desktop's `addListenedListener`, #977). Fires once per play, before the
     * scrobble goes out. A continued scrobbled listen ([continueScrobbledListen])
     * does not fire it again.
     */
    val listened: SharedFlow<Track> = _listened.asSharedFlow()

    /**
     * Start observing playback state and scrobbling when enabled. Idempotent —
     * cancels any prior observation. Called once after wiring (Android:
     * PlaybackController.connect; iOS: container init).
     */
    fun startObserving() {
        retryQueued()
        observeJob?.cancel()
        observeJob = scope.launch {
            combine(playbackStateFlow, settingsStore.scrobblingEnabled) { state, enabled ->
                Pair(state, enabled)
            }.collectLatest { (state, enabled) ->
                processPlaybackState(state, enabled)
            }
        }
    }

    /**
     * Send the queued listens for [scrobblerId], or for every scrobbler (#718).
     * Called after a sign-in to that service is saved. Fire-and-forget.
     */
    fun retryQueued(scrobblerId: String? = null) {
        // A new sign-in to that service ends its rejected state.
        scrobblerId?.let { signInNotices?.clear(it) }
        val queue = failedQueue ?: return
        scope.launch { queue.retry(scrobblersById, only = scrobblerId) }
    }

    /**
     * Whether [trackId] is the track playing and its listen was counted (#657): its
     * scrobble was submitted, or, with scrobbling off, the listen was reported
     * and marked as submitted (#977).
     */
    fun hasScrobbled(trackId: String): Boolean = currentTrackId == trackId && scrobbleSubmitted

    /**
     * [trackId] is about to resume a listen that was already scrobbled (a
     * restored track, #657, desktop's `continuesScrobbled`): count it as
     * submitted, so the threshold, passed again at once, doesn't scrobble it a
     * second time. Now Playing still goes out.
     */
    fun continueScrobbledListen(trackId: String) {
        currentTrackId = trackId
        nowPlayingSent = false
        nowPlayingDurationSent = false
        scrobbleSubmitted = true
        trackStartTimestamp = currentTimeMillis() / 1000
    }

    /**
     * Track changes and the threshold run whether or not [scrobblingEnabled];
     * only Now Playing and the scrobble itself need it on.
     */
    private suspend fun processPlaybackState(state: ScrobbleState, scrobblingEnabled: Boolean) {
        val track = state.currentTrack ?: return

        // The actual playing-source (engine) duration in ms, or null when the
        // engine hasn't reported it yet. This — NOT the metadata track.duration —
        // is what we submit (#347).
        val engineDurationMs = state.duration.takeIf { it > 0 }

        // New track started.
        if (track.id != currentTrackId) {
            currentTrackId = track.id
            nowPlayingSent = false
            nowPlayingDurationSent = false
            scrobbleSubmitted = false
            trackStartTimestamp = currentTimeMillis() / 1000

            if (scrobblingEnabled && state.isPlaying) dispatchNowPlaying(track, engineDurationMs)
            return
        }

        // Track is playing — send now playing if not yet sent, or re-send ONCE
        // when the engine duration first becomes known (it can lag the track
        // change) so LB gets a correct playing-now TTL instead of a duration-less
        // (or default-TTL) entry.
        if (scrobblingEnabled && state.isPlaying && !nowPlayingSent) {
            dispatchNowPlaying(track, engineDurationMs)
        } else if (scrobblingEnabled && state.isPlaying && !nowPlayingDurationSent && engineDurationMs != null) {
            dispatchNowPlaying(track, engineDurationMs)
        }

        // Check scrobble threshold.
        if (state.isPlaying && !scrobbleSubmitted && state.duration > 0) {
            val positionSeconds = state.position / 1000
            val durationSeconds = state.duration / 1000
            if (positionSeconds >= scrobbleThreshold(durationSeconds)) {
                scrobbleSubmitted = true
                _listened.tryEmit(track)
                // state.duration > 0 here, so this is the reliable engine duration.
                if (scrobblingEnabled) dispatchScrobble(track, trackStartTimestamp, state.duration)
            }
        }
    }

    /** Per Last.fm / ListenBrainz spec: scrobble after max(30s, min(duration/2, 240s)). */
    private fun scrobbleThreshold(durationSeconds: Long): Long =
        maxOf(30L, minOf(durationSeconds / 2, 240L))

    /**
     * Re-read the track from the DB to pick up MBIDs enriched in the background,
     * then apply canonical name fallback from the MBID mapper cache. Falls back
     * to the original track if it's ephemeral (not in the DB).
     */
    private suspend fun refreshTrackMbids(track: Track): Track {
        var dbTrack = if (track.recordingMbid != null) track else {
            try { trackDao.getById(track.id) ?: track } catch (_: Exception) { track }
        }
        // ISRC is never persisted to the DB row (carried only on the live,
        // resolver-merged track), so re-attach it after the DB re-read above —
        // otherwise the ISRC→MBID fallback here AND ListenBrainzScrobbler's own
        // fallback downstream (it reads off the returned enrichedTrack) would see
        // null for every in-DB track, defeating the fallback for the common case.
        if (dbTrack.isrc.isNullOrBlank() && !track.isrc.isNullOrBlank()) {
            dbTrack = dbTrack.copy(isrc = track.isrc)
        }
        // Same rationale as ISRC: the PLAYED-source attribution lives on the live,
        // resolver-merged track, not the DB row. The DB re-read above carries the
        // PERSISTED resolver/streaming IDs, which can be a different (top-ranked)
        // source than the one that actually streamed this session — so re-attach
        // the live values. Without this, a DB-backed Apple-Music play with a
        // Spotify cross-match scrobbles with origin_url/music_service = Spotify
        // (#260) and never carries the real Apple Music origin (#276). Prefer the
        // live value, fall back to the DB's when the live track lacks it; MBIDs +
        // canonical names still come from the DB/mapper below.
        track.resolver?.takeIf { it.isNotBlank() }?.let { dbTrack = dbTrack.copy(resolver = it) }
        if (!track.spotifyId.isNullOrBlank()) dbTrack = dbTrack.copy(spotifyId = track.spotifyId)
        if (!track.appleMusicId.isNullOrBlank()) dbTrack = dbTrack.copy(appleMusicId = track.appleMusicId)
        if (!track.soundcloudId.isNullOrBlank()) dbTrack = dbTrack.copy(soundcloudId = track.soundcloudId)
        // Still no recording MBID — resolve it now via the mapper. Android enriches
        // at playback start (PlaybackController.enrichInBackground) so the MBID is
        // usually cached by scrobble time; iOS has no such hook, and ephemeral
        // tracks (recommendations, weekly playlists) are never in the DB. Without an
        // MBID the scrobble payload, achordion's tier-2 submit (it reads track.mbid
        // off the dispatched JSON), and the native Achordion submit (#215) are all
        // recording-keyed and skip. getRecordingMbid hits the cache when already
        // enriched (cheap on Android) and returns null for genuinely unmappable
        // tracks (correctly leaving them un-submitted).
        // The release and artist too (#853): ListenBrainz pins the listen to
        // its release only with release_mbid, which desktop sends.
        if (dbTrack.recordingMbid.isNullOrBlank() || dbTrack.releaseMbid.isNullOrBlank()) {
            val found = try {
                withTimeoutOrNull(mbidLookupBudgetMs) {
                    mbidEnrichment.lookupRecordingMbid(dbTrack.artist, dbTrack.title, dbTrack.isrc)
                } as? com.parachord.shared.metadata.RecordingMbidLookup.Found
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            if (found != null) dbTrack = withLookedUpMbids(dbTrack, found)
        }
        val canonical = mbidEnrichment.getCanonicalNames(dbTrack.artist, dbTrack.title)
        return if (canonical != null) {
            dbTrack.copy(artist = canonical.first, title = canonical.second)
        } else {
            dbTrack
        }
    }

    /** Dispatch "now playing" to all enabled scrobblers and JS plugins.
     *  [durationMs] is the engine duration in ms (or null if not yet known). */
    private suspend fun dispatchNowPlaying(track: Track, durationMs: Long?) {
        nowPlayingSent = true
        nowPlayingDurationSent = durationMs != null
        val enrichedTrack = refreshTrackMbids(track)
        for (scrobbler in scrobblers) {
            scope.launch {
                try {
                    if (scrobbler.isEnabled()) scrobbler.sendNowPlaying(enrichedTrack, durationMs)
                } catch (e: Exception) {
                    if (isExpectedScrobblerFailure(e)) {
                        Log.w(TAG, "${scrobbler.displayName}: now playing failed: ${e.message}")
                    } else {
                        Log.e(TAG, "${scrobbler.displayName}: now playing failed", e)
                    }
                }
            }
        }
        dispatchToPlugins("updateNowPlaying", enrichedTrack)
    }

    /** Dispatch scrobble to all enabled scrobblers and JS plugins.
     *  [durationMs] is the engine duration in ms. */
    private suspend fun dispatchScrobble(track: Track, timestamp: Long, durationMs: Long?) {
        val enrichedTrack = refreshTrackMbids(track)
        for (scrobbler in scrobblers) {
            scope.launch {
                try {
                    if (!scrobbler.isEnabled()) return@launch
                    scrobbler.submitScrobble(enrichedTrack, timestamp, durationMs)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Every failure is queued (desktop's submitScrobble), a
                    // rejected sign-in too: the queue holds it until it works.
                    Log.e(TAG, "${scrobbler.displayName}: scrobble failed, queued for retry: ${e.message}")
                    // ListenBrainz's held failure is a turned down sign-in.
                    // Last.fm's is LastFmStatus's; Libre.fm shares Last.fm's
                    // reply codes (a refused key is not a sign-out), so neither
                    // is marked here.
                    if (e is ScrobbleSubmitException && e.holds && scrobbler.id == "listenbrainz") {
                        signInNotices?.markRejected(scrobbler.id)
                    }
                    failedQueue?.add(scrobbler.id, enrichedTrack, timestamp, durationMs, e.message)
                    return@launch
                }
                signInNotices?.clear(scrobbler.id)
                // It went through: send what was waiting for this scrobbler
                // (desktop parachord#1696). The pass calls submitScrobble itself,
                // so its own sends never start another one.
                val queue = failedQueue ?: return@launch
                if (queue.count(scrobbler.id) > 0) queue.retry(scrobblersById, only = scrobbler.id)
            }
        }
        dispatchToPlugins("scrobble", enrichedTrack)
        submitToAchordion(enrichedTrack)
    }

    /**
     * Native Achordion track-links submit on scrobble (#215). Pre-warms Achordion's
     * per-service link cache so a later share resolves "Listen on Spotify/Apple
     * Music/SoundCloud" immediately instead of an empty page. Runs natively, so it
     * works on both platforms regardless of whether the achordion `.axe` JS plugin
     * is loaded/registered (the [dispatchToPlugins] route depends on that and is
     * fragile + invisible on mobile). Mirrors ShareManager's link-building + gates.
     *
     * [AchordionClient.submitTrackLinks] internally handles the bearer-token gate,
     * the per-session MBID dedup, the empty-MBID / empty-links gates, and the 401
     * kill-switch — so this only builds the payload and fires it fire-and-forget.
     */
    private fun submitToAchordion(track: Track) {
        val client = achordionClient
        if (client == null) {
            Log.d(TAG, "Achordion: no client configured — skip '${track.title}'")
            return
        }
        val mbid = track.recordingMbid?.takeIf { it.isNotBlank() }
        val isrc = track.isrc?.takeIf { it.isNotBlank() }
        // Prefer the FULL resolved-source set so the submit carries every
        // high-confidence per-service link (incl. Bandcamp), matching desktop's
        // buildLinks (#276). The flat single-id fields are only a cache-miss
        // fallback — they can't represent Bandcamp/YouTube or per-source confidence.
        val links = achordionLinksForTrack(track, resolvedSourcesFor(track))
        // Boundary instrumentation (#215): one line per scrobble shows the native
        // path was REACHED + WHY it did/didn't submit, so "wired but no links" is
        // distinguishable from "stale build / not wired". Fires before the gates.
        Log.d(
            TAG,
            "Achordion submit candidate '${track.title}': mbid=${mbid ?: "null"} isrc=${isrc ?: "null"} links=${links.size} " +
                "(spotify=${!track.spotifyId.isNullOrBlank()} am=${!track.appleMusicId.isNullOrBlank()} sc=${!track.soundcloudId.isNullOrBlank()})",
        )
        // #216: an ISRC is a valid key too — submit ISRC-only tracks (no MBID yet,
        // e.g. during a mapper outage); the server derives the MBID from the ISRC.
        if ((mbid == null && isrc == null) || links.isEmpty()) return
        scope.launch {
            try {
                val result = client.submitTrackLinks(
                    SubmitTrackLinksRequest(
                        mbid = mbid,
                        isrc = isrc,
                        links = links,
                        trackName = track.title,
                        artistName = track.artist,
                        albumName = track.album,
                    )
                )
                Log.d(TAG, "Achordion submit for '${track.title}' (mbid=${mbid ?: "null"}, isrc=${isrc ?: "null"}, ${links.size} links): $result")
            } catch (e: Exception) {
                Log.w(TAG, "Achordion submit failed for '${track.title}': ${e.message}")
            }
        }
    }
}
