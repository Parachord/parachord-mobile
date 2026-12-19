package com.parachord.shared.car

import com.parachord.shared.playback.PLAY_ALL_START

/** What Siri's play request does to the queue (#932). */
enum class SiriPlayAction { RESUME, KEEP_PLAYING, PLAY_NOW, PLAY_NEXT, PLAY_LAST }

/**
 * [next] and [last] ("play X next", "play X after this") join the queue only when
 * something is current; with nothing queued they'd sit there silently, so they play.
 */
fun siriPlayAction(
    kind: CarVoiceKind,
    next: Boolean,
    last: Boolean,
    hasCurrentTrack: Boolean,
    isPlaying: Boolean,
): SiriPlayAction = when {
    !hasCurrentTrack -> SiriPlayAction.PLAY_NOW
    kind == CarVoiceKind.RESUME -> if (isPlaying) SiriPlayAction.KEEP_PLAYING else SiriPlayAction.RESUME
    next -> SiriPlayAction.PLAY_NEXT
    last -> SiriPlayAction.PLAY_LAST
    else -> SiriPlayAction.PLAY_NOW
}

/** "Shuffle X": shuffled from a random track, as a Shuffle button does. Otherwise [request] as it is. */
fun siriShuffled(request: CarPlayRequest, shuffle: Boolean): CarPlayRequest =
    if (shuffle) request.copy(startIndex = PLAY_ALL_START, shuffle = true) else request

/** Siri gives up after about 10 seconds, and starting the app may take 4 of them. */
const val SIRI_FIND_WAIT_MS = 5_000L
