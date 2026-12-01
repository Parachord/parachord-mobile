package com.parachord.shared.car

/** A custom button on a car's now-playing screen. */
enum class CarNowPlayingButton { LOVE, UNLOVE, SPINOFF, END_SPINOFF }

/**
 * Which custom buttons to show, left to right: the heart, then Spinoff.
 *
 * [loved] is null when nothing is playing, and then there are no buttons.
 * Spinoff follows the phone's Now Playing button: offered unless the
 * availability check found nothing similar ([spinoffAvailable] false), and
 * while a spinoff runs it ends it. Unlike the phone, an unavailable Spinoff is
 * hidden, not dimmed: car screens don't reliably draw a disabled button.
 *
 * While the pool is being built ([spinoffLoading], 15 s or more) Spinoff
 * already shows as running: the car has no other sign that the tap took, and
 * an unchanged button read as a tap that did nothing (#551). A tap then is
 * ignored, as it is on the phone.
 */
fun carNowPlayingButtons(
    loved: Boolean?,
    spinoffMode: Boolean,
    spinoffAvailable: Boolean?,
    spinoffLoading: Boolean = false,
): List<CarNowPlayingButton> {
    if (loved == null) return emptyList()
    val heart = if (loved) CarNowPlayingButton.UNLOVE else CarNowPlayingButton.LOVE
    val spinoff = when {
        spinoffMode || spinoffLoading -> CarNowPlayingButton.END_SPINOFF
        spinoffAvailable == false -> null
        else -> CarNowPlayingButton.SPINOFF
    }
    return listOfNotNull(heart, spinoff)
}

/**
 * Header title for a car's Now Playing screen when the host renders metadata
 * from the media session (CAL API 8+ `MediaPlaybackTemplate`): appends the
 * track's quality label (`"Dolby Atmos"`, `"Lossless"`, from shared
 * `qualityLabel`) when present so the driver sees the same quality badge the
 * phone's Now Playing screen shows.
 */
fun carNowPlayingTitle(qualityLabel: String?): String {
    val label = qualityLabel?.trim()?.takeIf { it.isNotEmpty() } ?: return "Now Playing"
    return "Now Playing · $label"
}

/**
 * Status line for a car Now Playing `PaneTemplate` (CAL API 6–7): playback
 * state, active source name, track quality label (`"Dolby Atmos"`,
 * `"Lossless"`), and Spinoff / Shuffle mode, separated by ` · `.
 */
fun carNowPlayingStatus(
    isPlaying: Boolean,
    showsLoading: Boolean,
    resolverName: String?,
    qualityLabel: String?,
    spinoffMode: Boolean,
    shuffleEnabled: Boolean,
): String = buildList {
    add(
        when {
            showsLoading -> "Loading…"
            isPlaying -> "Playing"
            else -> "Paused"
        },
    )
    resolverName?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
    qualityLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
    if (spinoffMode) add("Spinoff")
    else if (shuffleEnabled) add("Shuffle")
}.joinToString(" · ")
