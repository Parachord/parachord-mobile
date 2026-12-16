package com.parachord.shared.car

/** A custom button on a car's now-playing screen. */
enum class CarNowPlayingButton {
    LOVE, UNLOVE, SPINOFF, END_SPINOFF,

    /**
     * Shuffle, off or on (Android Auto draws no shuffle of its own for us).
     * Left out while shuffle can't change (a spinoff or Listen Along,
     * `shuffleAllowed`). CarPlay leaves it out: its Now Playing has its own.
     */
    SHUFFLE_OFF, SHUFFLE_ON,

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
    /** Shuffle's state, or null to leave the button out (CarPlay, or shuffle can't change now). */
    shuffle: Boolean? = null,
): List<CarNowPlayingButton> {
    if (loved == null) return emptyList()
    val heart = if (loved) CarNowPlayingButton.UNLOVE else CarNowPlayingButton.LOVE
    val spinoff = when {
        spinoffMode || spinoffLoading -> CarNowPlayingButton.END_SPINOFF
        spinoffAvailable == false -> null
        else -> CarNowPlayingButton.SPINOFF
    }
    val source = if (switchableSources >= 2) CarNowPlayingButton.SOURCE else null
    val shuffleButton = shuffle?.let { if (it) CarNowPlayingButton.SHUFFLE_ON else CarNowPlayingButton.SHUFFLE_OFF }
    return listOfNotNull(heart, spinoff, shuffleButton, source)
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

/**
 * Now Playing's subtitle in a car that draws only a title and a subtitle
 * (Android Auto): the artist, then where it plays from ("22-20s · Playing from
 * Spotify") when no source icon is already shown in `ContentFormatView`. When
 * [sourceIconShown] is true, the source label is omitted so only the artist is
 * shown.
 */
fun carNowPlayingSubtitle(
    artist: String?,
    resolver: String?,
    sourceIconShown: Boolean = false,
): String? {
    val source = if (sourceIconShown) null else carSourceLabel(resolver)
    val name = artist?.takeIf { it.isNotBlank() }
    return when {
        name != null && source != null -> "$name · $source"
        else -> name ?: source
    }
}
