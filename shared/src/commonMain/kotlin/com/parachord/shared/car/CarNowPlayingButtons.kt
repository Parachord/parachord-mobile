package com.parachord.shared.car

/** A custom button on a car's now-playing screen. */
enum class CarNowPlayingButton {
    LOVE, UNLOVE, SPINOFF, END_SPINOFF,

    /**
     * The playing source, offered only when the track has another source that
     * can play. Android Auto's tap moves to the next one ([carNextSource]): a
     * custom action there can't open a list. CarPlay's opens the list of sources.
     */
    SOURCE,
}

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
    /** How many sources can play the track (`SourceReselection.switchableSources`). */
    switchableSources: Int = 0,
): List<CarNowPlayingButton> {
    if (loved == null) return emptyList()
    val heart = if (loved) CarNowPlayingButton.UNLOVE else CarNowPlayingButton.LOVE
    val spinoff = when {
        spinoffMode || spinoffLoading -> CarNowPlayingButton.END_SPINOFF
        spinoffAvailable == false -> null
        else -> CarNowPlayingButton.SPINOFF
    }
    val source = if (switchableSources >= 2) CarNowPlayingButton.SOURCE else null
    return listOfNotNull(heart, spinoff, source)
}

/**
 * The source the car's Source button moves to: the one after [current] in
 * [switchable] (the playable sources' resolvers, in the user's order), round
 * to the first. A [current] not in the list moves to the first. Null when
 * there's nothing else to move to.
 */
fun carNextSource(switchable: List<String>, current: String?): String? {
    if (switchable.size < 2) return null
    val index = switchable.indexOf(current)
    return switchable[(index + 1) % switchable.size]
}

/**
 * The playing source as a line under the artist on a car's Now Playing
 * ("Playing from Apple Music"), where the car has no room for a Source button (Android Auto:
 * three slots, and Shuffle needs one). Null when nothing names the source.
 */
fun carSourceLabel(resolver: String?): String? =
    resolver?.takeIf { it.isNotBlank() }?.let { "Playing from ${com.parachord.shared.playback.resolverDisplayName(it)}" }
