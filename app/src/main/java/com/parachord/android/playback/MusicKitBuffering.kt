package com.parachord.android.playback

/** What the app shows for one MusicKit JS state: playing, and whether it's buffering. */
data class MusicKitShownState(val isPlaying: Boolean, val isBuffering: Boolean)

/** MusicKit JS states it passes through on the way to playing: the buffer filling, a seek. */
private val MUSICKIT_TRANSIENT_STATES = setOf("loading", "stalled", "waiting", "seeking")

/**
 * What the play buttons show for MusicKit JS's [stateName], given whether the
 * last state that wasn't passing through ([MUSICKIT_TRANSIENT_STATES]) was playing.
 *
 * MusicKit reports `isPlaying` only in its `playing` state, so a stall or a
 * buffer refill (`stalled`, `waiting`), a load or a seek read as paused, and
 * the car's and the lock screen's button flipped Play, Pause, Play while the
 * track buffered. While it's on its way to playing (`loading` and `stalled`
 * only happen then, `waiting` and `seeking` when it was playing) it shows as
 * playing and buffering, which the session reports as buffering and the phone
 * draws as its spinner. A seek while paused stays paused.
 */
fun musicKitShownState(stateName: String, wasPlaying: Boolean): MusicKitShownState = when {
    stateName == "playing" -> MusicKitShownState(isPlaying = true, isBuffering = false)
    stateName == "loading" || stateName == "stalled" -> MusicKitShownState(isPlaying = true, isBuffering = true)
    stateName in MUSICKIT_TRANSIENT_STATES && wasPlaying -> MusicKitShownState(isPlaying = true, isBuffering = true)
    else -> MusicKitShownState(isPlaying = false, isBuffering = false)
}

/** Whether [stateName] is one MusicKit passes through, so it doesn't change what "was playing" means. */
fun isMusicKitTransientState(stateName: String): Boolean = stateName in MUSICKIT_TRANSIENT_STATES
