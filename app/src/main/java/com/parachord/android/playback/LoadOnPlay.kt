package com.parachord.android.playback

/** How a play ended with nothing playing: shared with iOS (`shared/.../playback/PlayFailure.kt`). */
typealias PlayFailure = com.parachord.shared.playback.PlayFailure

/** How the controller stops what was playing before a track that can't play ([failedTrackStop]). */
internal enum class FailedTrackStop {
    /**
     * Stop the external handler, its polling and its end-of-track detection,
     * but keep external mode, the silent keep-alive loop and the foreground:
     * the queue skips on, and a play started from the background (screen off,
     * the car) can't take the foreground back once it's gone. The next
     * track's route takes it over; the end of the queue gives it up.
     */
    KEEP_EXTERNAL_FOREGROUND,

    /** Stop the external handler and leave external mode and the foreground: playback stops on the track. */
    LEAVE_EXTERNAL,

    /** Stop and clear ExoPlayer, so the previous item can't end (and advance the queue) or report its position. */
    CLEAR_LOCAL_PLAYER,
}

/**
 * [FailedTrackStop] for a track that can't play: [isExternal] when an external
 * handler (Spotify, Apple Music, an embed) was playing before it, [autoSkip]
 * when the queue skips past it ([com.parachord.shared.playback.failedPlayAwaitsLoad] false),
 * [followed] when a listener drives the track and plays its next one
 * ([PlaybackController.drivesTrack], Listen Along): both keep the foreground,
 * so the next track can start with the screen off.
 */
internal fun failedTrackStop(isExternal: Boolean, autoSkip: Boolean, followed: Boolean = false): FailedTrackStop = when {
    !isExternal -> FailedTrackStop.CLEAR_LOCAL_PLAYER
    autoSkip || followed -> FailedTrackStop.KEEP_EXTERNAL_FOREGROUND
    else -> FailedTrackStop.LEAVE_EXTERNAL
}

/**
 * Play or Pause does nothing while the queue is about to skip past the track
 * on screen ([pendingTrackId], the track [PlaybackController]'s 600 ms
 * auto-skip is waiting on): playing it again would re-play a track that
 * can't play, and the skip would then start the next one without it.
 */
internal fun autoSkipPendingFor(pendingTrackId: String?, currentTrackId: String?): Boolean =
    pendingTrackId != null && pendingTrackId == currentTrackId

/**
 * Whether a play that ended with [failure] (null: it started) marks the
 * queue as played (`playedSinceWrap`). Only for the queue it belongs to: a
 * new queue set while it was in flight ([queueAtStart] != [queueNow]) hasn't
 * played anything yet.
 */
internal fun playMarksQueuePlayed(completed: Boolean, failure: PlayFailure?, queueAtStart: Int, queueNow: Int): Boolean =
    completed && failure == null && queueAtStart == queueNow

/**
 * Whether the foreground a play took as it started ([shouldPromoteAtPlayStart])
 * stays for the next track when nothing played: only when the queue skips past
 * this track ([skipPendingForTrack]) and no external playback owns the
 * foreground. Released here, the next track would have to promote from the
 * background, which Android refuses with the screen off.
 */
internal fun keepsForegroundForAutoSkip(skipPendingForTrack: Boolean, externalPlayback: Boolean): Boolean =
    skipPendingForTrack && !externalPlayback

/**
 * Whether the media session's play or pause goes to
 * [PlaybackController.togglePlayPause] (an external engine plays) instead of
 * ExoPlayer: only when the session's player is in external mode AND the
 * controller plays externally. The external-mode flag reaches the session's
 * player by an intent, after the controller has switched, so for a moment
 * the two can disagree. When they did (external mode still on, the
 * controller already local: a local track played after an external one),
 * the controller's own `ctrl.play()` came back as a session play, went to
 * togglePlayPause, whose local branch called `ctrl.play()` again, on the
 * main thread, until the app stopped responding (seen on a Pixel 9a, Nov
 * 2026). togglePlayPause calls the session's play or pause only on its local
 * branch, so routing by the controller's state too can't loop. With external
 * mode still off for a moment after the controller went external, the play
 * reaches ExoPlayer, which is what starts the silent loop. The seek twin is
 * [sessionSeekGoesToController] (#607).
 */
internal fun sessionPlayPauseGoesToController(sessionExternalMode: Boolean, controllerExternal: Boolean): Boolean =
    sessionExternalMode && controllerExternal

/**
 * Whether the media session's seek goes to [PlaybackController.seekTo]
 * ([controllerExternal]: an external engine plays; [loadPending]: the track
 * waits for Play to load it, so the seek moves where Play starts) instead of
 * ExoPlayer. Decided by the controller's own state, never the session
 * player's external flag: when the two disagreed (external mode left on
 * after a failed track), the controller sent its seek to the session, which
 * sent it back, forever (#607).
 */
internal fun sessionSeekGoesToController(controllerExternal: Boolean, loadPending: Boolean): Boolean =
    controllerExternal || loadPending

/**
 * Whether a play that ended with [failure] leaves its track for Play to load
 * again ([com.parachord.shared.playback.failedPlayAwaitsLoad]), or, when the
 * car stopped the queue on it instead of skipping it ([stoppedByCar]: the
 * third unplayable track in a row in Android Auto with no Parachord screen
 * showing), always: playback stops on that track, and Play tries it again.
 */
internal fun failedPlayAwaitsLoadAfterCarStop(
    failure: PlayFailure,
    advancing: Boolean,
    spinoffMode: Boolean,
    stoppedByCar: Boolean,
): Boolean = stoppedByCar || com.parachord.shared.playback.failedPlayAwaitsLoad(failure, advancing, spinoffMode)

/**
 * Whether a play() is Media3's echo after a voice miss and should start nothing:
 * inside the window, and from a known external controller (the car or assistant).
 * Parachord's own MediaController (a local track advancing, an engine hand-off) and
 * a caller nobody can identify are never swallowed.
 */
internal fun voiceMissSwallowsPlay(nowMs: Long, untilMs: Long, fromExternalController: Boolean): Boolean =
    fromExternalController && nowMs < untilMs

/** A controller is external only when the session names it and it isn't this app's own. */
internal fun callerIsExternal(controllerPackage: String?, ownPackage: String): Boolean =
    controllerPackage != null && controllerPackage != ownPackage

/** What a voice request on the media session came to, for [voiceEchoArming]. */
internal enum class VoiceAnswerKind { PLAY, RESUME, MISS }

/**
 * What to ignore of the sequence Media3 runs after answering a voice request
 * (MediaSessionLegacyStub: set the answered items, prepare if idle, seek to the
 * default position if ended, then play).
 *
 * [ignoreItems]: the items, prepare and seek of that sequence change nothing.
 * Whatever is answered, Media3 sets it on the session's player, and anything but
 * a hit must leave ExoPlayer as it is (the forwarding player's items are the car's
 * queue snapshot, never something ExoPlayer should hold: an external track would
 * lose its silent loop, a local track would get the whole queue as its playlist).
 * [swallowPlay]: the play that ends it starts nothing: after a miss or not-ready,
 * and after a resume while something already plays (the external play/pause
 * toggle would otherwise pause it).
 *
 * Only on the play-from-search path ([mediaFollowsWithPlay], onSetMediaItems):
 * onAddMediaItems is answered with an add and no play, so a Play after it is the
 * person's. A hit arms nothing: its placeholder and play are the real start.
 */
internal data class VoiceEchoArming(val ignoreItems: Boolean, val swallowPlay: Boolean)

internal fun voiceEchoArming(kind: VoiceAnswerKind, mediaFollowsWithPlay: Boolean, isPlaying: Boolean): VoiceEchoArming =
    when {
        !mediaFollowsWithPlay -> VoiceEchoArming(ignoreItems = false, swallowPlay = false)
        kind == VoiceAnswerKind.PLAY -> VoiceEchoArming(ignoreItems = false, swallowPlay = false)
        kind == VoiceAnswerKind.RESUME -> VoiceEchoArming(ignoreItems = true, swallowPlay = isPlaying)
        else -> VoiceEchoArming(ignoreItems = true, swallowPlay = true)
    }
