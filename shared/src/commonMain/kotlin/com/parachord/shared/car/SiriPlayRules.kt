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

/** Under [SIRI_FIND_WAIT_MS], so a search that hangs leaves time to look for a playlist. */
const val SIRI_SEARCH_WAIT_MS = 4_500L

/** One slow service is left out rather than holding up the ones that answered. */
const val SIRI_SOURCE_WAIT_MS = 3_500L

/** Timeout for Shuffleupagus voice intent interpretation inside Siri's find window. */
const val SIRI_VOICE_AI_WAIT_MS = 2_500L
