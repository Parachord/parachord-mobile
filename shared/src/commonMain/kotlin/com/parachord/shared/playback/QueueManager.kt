package com.parachord.shared.playback

import com.parachord.shared.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Immutable snapshot of the queue state, exposed to UI via StateFlow.
 *
 * It also carries everything the saved queue needs (history, the lap and
 * from-the-play flags, the unshuffled order), built by [QueueManager] on the
 * thread that changed the queue. Read the queue from another thread only
 * through this: Android saves the queue from a background thread, and reading
 * the manager's own lists there threw ConcurrentModificationException (or
 * read history and its flags at different sizes).
 */
data class QueueSnapshot(
    val upNext: List<Track> = emptyList(),
    val playbackContext: PlaybackContext? = null,
    val shuffleEnabled: Boolean = false,
    /** Play history, oldest first. */
    val history: List<Track> = emptyList(),
    /** Whether each [history] entry belongs to the repeat-all lap. */
    val historyInLap: List<Boolean> = emptyList(),
    /** Whether each [history] entry came from the play (#977). */
    val historyFromContext: List<Boolean> = emptyList(),
    /** Whether each [upNext] entry belongs to the repeat-all lap. */
    val upNextInLap: List<Boolean> = emptyList(),
    /** Whether each [upNext] entry came from the play (#977). */
    val upNextFromContext: List<Boolean> = emptyList(),
    /** The unshuffled order, while shuffle holds one. */
    val originalOrder: List<Track>? = null,
    val currentIsPoolTrack: Boolean = false,
    val currentInLap: Boolean = true,
    val currentFromContext: Boolean = true,
)

/**
 * Manages the playback queue, mirroring the desktop app's queue logic.
 *
 * Key design: the current track is NOT in the queue. The queue (`upNext`)
 * contains only upcoming tracks. A separate `playHistory` stack enables
 * back-navigation.
 *
 * **The repeat-all lap.** Every track this class holds (each history entry,
 * each Up Next entry, the current track) records whether it belongs to the
 * current queue, the lap that repeat all ([wrapToStart]) wraps. Out of the lap:
 * history from before a cleared queue ([clearQueue]) and spinoff pool tracks.
 * Previous and Next move tracks between history, the current track and Up Next
 * and keep their flag, so every track stays reachable and an out-of-lap track
 * never wraps.
 *
 * The spinoff pool plays outside this class, so the platforms report when a
 * pool track starts ([poolTrackStarted]); every other play goes through a
 * method here. The track playing when a pool track first starts (the seed)
 * goes to history with its own flag; a pool track is out of the lap.
 *
 * All mutations emit a new [QueueSnapshot] via [snapshot].
 */
class QueueManager {

    /**
     * A track, whether it belongs to the current queue (the repeat-all lap), and
     * whether it came from the play itself ([fromContext]: the playlist, album
     * or mix that was played, not a track added or played next, #977).
     */
    private class Entry(val track: Track, val inLap: Boolean, val fromContext: Boolean)

    private val upNext = mutableListOf<Entry>()
    private val playHistory = mutableListOf<Entry>()
    private var originalOrder: List<Track>? = null
    private var _playbackContext: PlaybackContext? = null
    private var _shuffleEnabled = false
    private var _currentIsPoolTrack = false
    private var _currentInLap = true
    private var _currentFromContext = true

    /**
     * The current track was pulled from the spinoff pool (see [poolTrackStarted]).
     * False after any play that goes through this class. Read for persistence.
     */
    val currentIsPoolTrack: Boolean get() = _currentIsPoolTrack

    /** The current track belongs to the lap. Read for persistence. */
    val currentInLap: Boolean get() = _currentInLap

    /** The current track came from the play, not from Add to queue or Play next. Read for persistence. */
    val currentFromContext: Boolean get() = _currentFromContext

    private val _snapshot = MutableStateFlow(QueueSnapshot())
    val snapshot: StateFlow<QueueSnapshot> = _snapshot.asStateFlow()

    /** The track that's about to play came from [entry] (or from outside, in the lap). */
    private fun becomeCurrent(entry: Entry?) {
        _currentInLap = entry?.inLap ?: true
        _currentFromContext = entry?.fromContext ?: true
        _currentIsPoolTrack = false
    }

    /**
     * The track this class last made current, and the one it replaced (#602).
     * A platform shows a new track only once its play has started, so a second
     * Next or Previous pressed while the first track is still starting hands in
     * the track on screen, which this class already moved. [outgoingFor] then
     * uses [madeCurrent] instead, or the old track went into Up Next (or
     * history) twice.
     */
    private var madeCurrent: Track? = null
    private var madeCurrentReplaced: Track? = null

    private fun handOut(track: Track?, replaced: Track?) {
        madeCurrent = track
        madeCurrentReplaced = replaced
    }

    /**
     * The track that's really current, given [shown], the platform's current
     * track: [madeCurrent] while [shown] is still the track it replaced (its
     * play hasn't shown it yet), else [shown]. Nothing shown is taken as
     * nothing current.
     */
    private fun outgoingFor(shown: Track?): Track? {
        val made = madeCurrent ?: return shown
        if (shown == null) return null
        return if (shown.id != made.id && shown.id == madeCurrentReplaced?.id) made else shown
    }

    /** Push the outgoing current track to history with its flag. */
    private fun pushCurrent(currentTrack: Track?) {
        currentTrack?.let { playHistory.add(Entry(it, _currentInLap, _currentFromContext)) }
        trimHistory()
    }

    /**
     * A play from outside the queue's order is replacing [outgoing] with
     * [next] (#605): [outgoing] goes to history, out of the lap, so Previous
     * reaches it but repeat all doesn't wrap it. Nothing when it's the same
     * track played again.
     */
    private fun leaveForNewPlay(outgoing: Track?, next: Track?) {
        if (outgoing == null || outgoing.id == next?.id) return
        playHistory.add(Entry(outgoing, inLap = false, fromContext = false))
        trimHistory()
    }

    /** History is no longer this queue's: Previous still reaches it, repeat all doesn't wrap it. */
    private fun leaveLap() {
        for (i in playHistory.indices) {
            if (playHistory[i].inLap) playHistory[i] = Entry(playHistory[i].track, inLap = false, fromContext = false)
        }
    }

    /**
     * Keep history at most [MAX_HISTORY] entries, dropping the oldest from
     * earlier queues first. It outlives each queue (#605) and is saved with
     * it, so it would otherwise grow without end. The current lap is never
     * trimmed, so repeat all always has it.
     */
    private fun trimHistory() {
        var excess = playHistory.size - MAX_HISTORY
        var i = 0
        while (excess > 0 && i < playHistory.size) {
            if (!playHistory[i].inLap) {
                playHistory.removeAt(i)
                excess--
            } else {
                i++
            }
        }
    }

    /**
     * Set a new queue from a collection of tracks.
     *
     * Splits the track at [startIndex] out as the return value (to be played;
     * [PLAY_ALL_START] when no track was picked),
     * and puts everything after it into [upNext]. If shuffle is enabled,
     * shuffles upNext and saves original order.
     *
     * The earlier history stays, out of the new queue's lap: Previous still
     * reaches it, repeat all doesn't wrap it (#605). [outgoing], the track
     * the new queue replaces, goes on top of it.
     *
     * @return The track at [startIndex] to play immediately.
     */
    fun setQueue(
        tracks: List<Track>,
        startIndex: Int,
        context: PlaybackContext? = null,
        shuffle: Boolean = false,
        outgoing: Track? = null,
    ): Track? {
        // No track picked (PLAY_ALL_START) and shuffling: start anywhere and
        // queue every other track, before it as well as after. Otherwise the
        // start track and what follows it (no track picked: the first).
        val anywhere = startIndex == PLAY_ALL_START && shuffle
        val start = when {
            anywhere -> shufflePlayStartIndex(tracks.size)
            startIndex == PLAY_ALL_START -> 0
            else -> startIndex
        }
        if (tracks.isEmpty() || start !in tracks.indices) return null

        val trackToPlay = tracks[start]
        val remaining = (
            if (anywhere) tracks.filterIndexed { i, _ -> i != start }
            else tracks.subList(start + 1, tracks.size)
        ).toMutableList()

        val leaving = outgoing?.let { outgoingFor(it) }
        leaveLap()
        leaveForNewPlay(leaving, trackToPlay)
        becomeCurrent(null)
        handOut(trackToPlay, leaving)
        _playbackContext = context
        _shuffleEnabled = shuffle

        if (shuffle && remaining.size > 1) {
            originalOrder = remaining.toList()
            remaining.shuffle()
        } else {
            originalOrder = null
        }

        upNext.clear()
        remaining.forEach { upNext.add(Entry(it, inLap = true, fromContext = true)) }
        emitSnapshot()
        return trackToPlay
    }

    /** Append tracks to the end of the queue. */
    fun addToQueue(tracks: List<Track>) {
        tracks.forEach { upNext.add(Entry(it, inLap = true, fromContext = false)) }
        emitSnapshot()
    }

    /** Insert tracks at the front of the queue (play next). */
    fun insertNext(tracks: List<Track>) {
        upNext.addAll(0, tracks.map { Entry(it, inLap = true, fromContext = false) })
        emitSnapshot()
    }

    /**
     * Advance to the next track.
     * Pushes [currentTrack] onto play history and pops the first item from upNext.
     *
     * @return The next track, or null if queue is empty.
     */
    fun skipNext(currentTrack: Track?): Track? {
        if (upNext.isEmpty()) return null
        val leaving = outgoingFor(currentTrack)
        pushCurrent(leaving)
        val next = upNext.removeAt(0)
        becomeCurrent(next)
        handOut(next.track, leaving)
        emitSnapshot()
        return next.track
    }

    /**
     * A spinoff pool track is starting; [current] is the track playing now
     * (null when nothing is, e.g. a radio link that cleared the queue first).
     * When the current track isn't a pool track (the spinoff's seed, a tapped
     * track, a track reached with Previous) it goes to history with its flag,
     * so Previous reaches it; later pool tracks push nothing. The pool track
     * itself is out of the lap.
     */
    fun poolTrackStarted(current: Track?) {
        if (!_currentIsPoolTrack) pushCurrent(outgoingFor(current))
        // The pool track is the platform's, not handed out here.
        handOut(null, null)
        _currentIsPoolTrack = true
        _currentInLap = false
        _currentFromContext = false
        emitSnapshot()
    }

    /**
     * Go back to the previous track.
     * Pops from play history and pushes [currentTrack] to the front of upNext,
     * both keeping their flag.
     *
     * @return The previous track, or null if history is empty.
     */
    fun skipPrevious(currentTrack: Track?): Track? {
        if (playHistory.isEmpty()) return null
        val leaving = outgoingFor(currentTrack)
        leaving?.let { upNext.add(0, Entry(it, _currentInLap, _currentFromContext)) }
        val previous = playHistory.removeAt(playHistory.lastIndex)
        becomeCurrent(previous)
        handOut(previous.track, leaving)
        emitSnapshot()
        return previous.track
    }

    /**
     * Put [track] on top of play history without touching Up Next. Used when the
     * queue runs out and playback stops on the last track, which is then cleared:
     * Previous must still go back to it, not to the track before it.
     */
    fun pushToHistory(track: Track) {
        pushCurrent(outgoingFor(track))
        becomeCurrent(null)
        handOut(null, null)
        emitSnapshot()
    }

    /** True when there is a track in Up Next. */
    val hasNext: Boolean get() = upNext.isNotEmpty()

    /** True when there is a track in play history. */
    val hasPrevious: Boolean get() = playHistory.isNotEmpty()

    /**
     * Repeat-all wrap: gather the lap (history, [currentTrack] if any, and Up
     * Next, in that order, leaving out every track that isn't in the lap),
     * return the first to play and queue the rest. With shuffle on, the whole
     * set is shuffled first and [originalOrder] is the rest in played order.
     * History is cleared; context and shuffle flag are kept.
     *
     * @return The track to play, or null if there was nothing to wrap.
     */
    fun wrapToStart(currentTrack: Track?): Track? {
        val leaving = outgoingFor(currentTrack)
        val all = buildList {
            playHistory.forEach { if (it.inLap) add(it) }
            if (_currentInLap) leaving?.let { add(Entry(it, inLap = true, fromContext = _currentFromContext)) }
            upNext.forEach { if (it.inLap) add(it) }
        }
        if (all.isEmpty()) return null

        val ordered = if (_shuffleEnabled) all.shuffled() else all
        val first = ordered.first()
        val rest = ordered.drop(1)

        playHistory.clear()
        becomeCurrent(first)
        handOut(first.track, leaving)
        upNext.clear()
        rest.forEach { upNext.add(Entry(it.track, inLap = true, fromContext = it.fromContext)) }
        originalOrder = if (_shuffleEnabled && rest.size > 1) all.filter { it !== first }.map { it.track } else null
        emitSnapshot()
        return first.track
    }

    /**
     * User tapped a track in the queue UI.
     * Pushes [currentTrack] to history, removes everything before [index] in upNext,
     * pops the item at [index] and returns it.
     */
    fun playFromQueue(index: Int, currentTrack: Track?): Track? {
        if (index !in upNext.indices) return null
        val leaving = outgoingFor(currentTrack)
        pushCurrent(leaving)
        val entry = upNext[index]
        val remaining = upNext.subList(index + 1, upNext.size).toList()
        upNext.clear()
        upNext.addAll(remaining)
        becomeCurrent(entry)
        handOut(entry.track, leaving)
        emitSnapshot()
        return entry.track
    }

    /** Drag-to-reorder: move a track from one position to another. */
    fun moveInQueue(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (fromIndex !in upNext.indices || toIndex !in upNext.indices) return
        val item = upNext.removeAt(fromIndex)
        upNext.add(toIndex, item)
        emitSnapshot()
    }

    /** Remove a single track from the queue. */
    fun removeFromQueue(index: Int) {
        if (index !in upNext.indices) return
        upNext.removeAt(index)
        emitSnapshot()
    }

    /**
     * Clear the queue. Resets shuffle state and context, but preserves play
     * history for Previous; that history is no longer this queue's, so repeat
     * all won't wrap into it. The current track counts as the new queue's.
     *
     * For a single-track play ([outgoing] replaced by [next]), the outgoing
     * track goes on top of history, out of the lap, so Previous reaches it
     * (#605). Without them (the Clear queue button) the current track stays.
     */
    fun clearQueue(outgoing: Track? = null, next: Track? = null) {
        val leaving = outgoing?.let { outgoingFor(it) }
        upNext.clear()
        becomeCurrent(null)
        leaveLap()
        leaveForNewPlay(leaving, next)
        handOut(next, leaving)
        originalOrder = null
        _playbackContext = null
        emitSnapshot()
    }

    /**
     * Toggle shuffle mode.
     * ON: save current upNext order, shuffle it (Fisher-Yates).
     * OFF: restore original order, removing items that were already played.
     * Each track keeps its lap flag.
     */
    fun toggleShuffle(): Boolean {
        _shuffleEnabled = !_shuffleEnabled
        if (_shuffleEnabled) {
            if (upNext.size > 1) {
                originalOrder = upNext.map { it.track }
                upNext.shuffle()
            }
        } else {
            val original = originalOrder
            if (original != null) {
                val pending = upNext.toMutableList()
                val restored = original.mapNotNull { track ->
                    val i = pending.indexOfFirst { it.track.id == track.id }
                    if (i >= 0) pending.removeAt(i) else null
                }
                upNext.clear()
                upNext.addAll(restored)
                originalOrder = null
            }
        }
        emitSnapshot()
        return _shuffleEnabled
    }

    val shuffleEnabled: Boolean get() = _shuffleEnabled
    val playbackContext: PlaybackContext? get() = _playbackContext

    /** Set the playback context without changing the queue contents. */
    fun setContext(context: PlaybackContext?) {
        _playbackContext = context
        emitSnapshot()
    }

    // The persistence views below read the published snapshot, never the live
    // lists, so they are safe from any thread.

    /** Play history, for persistence. */
    val history: List<Track> get() = _snapshot.value.history

    /** Whether each [history] entry belongs to the lap, for persistence. */
    val historyInQueue: List<Boolean> get() = _snapshot.value.historyInLap

    /** Whether each Up Next entry belongs to the lap, for persistence. */
    val upNextInLap: List<Boolean> get() = _snapshot.value.upNextInLap

    /** Whether each [history] entry came from the play, for persistence. */
    val historyFromContext: List<Boolean> get() = _snapshot.value.historyFromContext

    /** Whether each Up Next entry came from the play, for persistence. */
    val upNextFromContext: List<Boolean> get() = _snapshot.value.upNextFromContext

    /** The Up Next tracks that came from the play, in order (not Add to queue or Play next). */
    fun upcomingFromContext(): List<Track> = upNext.filter { it.fromContext }.map { it.track }

    /** The unshuffled order, for persistence. */
    val savedOriginalOrder: List<Track>? get() = _snapshot.value.originalOrder

    /**
     * Restore full queue state from persistence.
     * Called once on startup when persist-queue setting is enabled.
     * [restoredHistoryInQueue] and [restoredUpNextInLap] pair with
     * [restoredHistory] and [restoredUpNext]; a missing list or entry (an older
     * saved queue) counts as in the lap. [restoredHistoryFromContext],
     * [restoredUpNextFromContext] and [restoredCurrentFromContext] say the same of
     * whether each track came from the play; missing counts as from it. [restoredCurrentInLap] and
     * [restoredCurrentIsPoolTrack] describe the restored current track. A Listen Along
     * [context] isn't restored (no session runs after a restart).
     */
    fun restoreState(
        restoredUpNext: List<Track>,
        restoredHistory: List<Track>,
        restoredOriginalOrder: List<Track>?,
        context: PlaybackContext?,
        shuffle: Boolean,
        restoredHistoryInQueue: List<Boolean>? = null,
        restoredCurrentIsPoolTrack: Boolean = false,
        restoredUpNextInLap: List<Boolean>? = null,
        restoredCurrentInLap: Boolean = !restoredCurrentIsPoolTrack,
        restoredHistoryFromContext: List<Boolean>? = null,
        restoredUpNextFromContext: List<Boolean>? = null,
        restoredCurrentFromContext: Boolean = true,
    ) {
        _currentFromContext = restoredCurrentFromContext
        _currentIsPoolTrack = restoredCurrentIsPoolTrack
        _currentInLap = restoredCurrentInLap && !restoredCurrentIsPoolTrack
        handOut(null, null)
        upNext.clear()
        restoredUpNext.forEachIndexed { i, track ->
            upNext.add(
                Entry(
                    track,
                    restoredUpNextInLap?.getOrNull(i) ?: true,
                    restoredUpNextFromContext?.getOrNull(i) ?: true,
                ),
            )
        }
        playHistory.clear()
        restoredHistory.forEachIndexed { i, track ->
            playHistory.add(
                Entry(
                    track,
                    restoredHistoryInQueue?.getOrNull(i) ?: true,
                    restoredHistoryFromContext?.getOrNull(i) ?: true,
                ),
            )
        }
        originalOrder = restoredOriginalOrder
        // No Listen Along session survives a restart, so its context doesn't either:
        // left on, repeat would stay refused and Now Playing's Next disabled.
        _playbackContext = context?.takeUnless { it.type == LISTEN_ALONG_CONTEXT }
        _shuffleEnabled = shuffle
        emitSnapshot()
    }

    /**
     * Swaps each queued track for [transform]'s answer: Up Next, history, the
     * unshuffled order and the track last made current. [transform] returns
     * the same instance for a track it leaves alone. Used when a plug-in names
     * a new id for a track (#980), so the queue's copies stop carrying the
     * dead one.
     */
    fun replaceTracks(transform: (Track) -> Track) {
        var changed = false
        fun swap(entries: MutableList<Entry>) {
            for (i in entries.indices) {
                val e = entries[i]
                val t = transform(e.track)
                if (t !== e.track) {
                    entries[i] = Entry(t, e.inLap, e.fromContext)
                    changed = true
                }
            }
        }
        swap(upNext)
        swap(playHistory)
        originalOrder?.let { order ->
            val mapped = order.map(transform)
            if (mapped.indices.any { mapped[it] !== order[it] }) {
                originalOrder = mapped
                changed = true
            }
        }
        madeCurrent = madeCurrent?.let(transform)
        madeCurrentReplaced = madeCurrentReplaced?.let(transform)
        if (changed) emitSnapshot()
    }

    private fun emitSnapshot() {
        _snapshot.value = QueueSnapshot(
            upNext = upNext.map { it.track },
            playbackContext = _playbackContext,
            shuffleEnabled = _shuffleEnabled,
            history = playHistory.map { it.track },
            historyInLap = playHistory.map { it.inLap },
            historyFromContext = playHistory.map { it.fromContext },
            upNextInLap = upNext.map { it.inLap },
            upNextFromContext = upNext.map { it.fromContext },
            originalOrder = originalOrder?.toList(),
            currentIsPoolTrack = _currentIsPoolTrack,
            currentInLap = _currentInLap,
            currentFromContext = _currentFromContext,
        )
    }

    companion object {
        /** The most history entries kept ([trimHistory]). */
        const val MAX_HISTORY = 200
    }

}
