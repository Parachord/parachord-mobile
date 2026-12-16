package com.parachord.shared.home

import com.parachord.shared.model.Track
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.playback.QueueManager
import com.parachord.shared.playback.scrobbler.ScrobbleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Keeps [RecentContextsStore] current from playback (#977). Port of the effects in
 * desktop's `use-recent-contexts.js`:
 * - a track start, once per `contextKey#trackKey` and only while it plays (a restored
 *   queue that is only shown records nothing), with the tracks queued behind it;
 * - a listen (the scrobble threshold, scrobbling on or off) counts the track as played.
 * A track played next, outside its context, does neither.
 *
 * [scope] must run on the main thread: [QueueManager] is touched there on both apps.
 */
class RecentContextsTracker(
    private val playbackState: Flow<ScrobbleState>,
    private val queueManager: QueueManager,
    private val listened: Flow<Track>,
    private val store: RecentContextsStore,
    private val now: () -> Long = ::currentTimeMillis,
    private val scope: CoroutineScope,
) {
    private var jobs: List<Job> = emptyList()
    private var lastStartId: String? = null
    private var currentTrack: Track? = null

    /** Idempotent: cancels any prior observation. */
    fun start() {
        jobs.forEach { it.cancel() }
        jobs = listOf(
            scope.launch { playbackState.collect { onState(it) } },
            scope.launch { listened.collect { onListened(it) } },
        )
    }

    private suspend fun onState(state: ScrobbleState) {
        val track = state.currentTrack
        currentTrack = track
        if (!state.isPlaying || track == null || !queueManager.currentFromContext) return
        val context = queueManager.playbackContext ?: return
        val ctxKey = RecentContexts.contextKey(context, track) ?: return
        val trackKey = RecentContexts.trackKey(track) ?: return
        val id = "$ctxKey#$trackKey"
        if (lastStartId == id) return
        lastStartId = id
        // As desktop's hook: a repeat of the playing song later in the queue isn't "upcoming".
        val upcoming = queueManager.upcomingFromContext().filter { RecentContexts.trackKey(it) != trackKey }
        val at = now()
        store.update { RecentContexts.noteTrackStart(it, context, track, upcoming, at) }
    }

    private suspend fun onListened(track: Track) {
        val current = currentTrack ?: return
        if (current.id != track.id || !queueManager.currentFromContext) return
        val context = queueManager.playbackContext ?: return
        if (RecentContexts.contextKey(context, current) == null) return
        val at = now()
        store.update { RecentContexts.noteTrackPlayed(it, context, current, at) }
    }
}
