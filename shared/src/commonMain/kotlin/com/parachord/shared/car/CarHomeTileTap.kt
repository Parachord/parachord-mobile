package com.parachord.shared.car

/**
 * What a tile on the car's Home or Recommendations does when tapped (Settings → Auto on Android,
 * Settings → CarPlay on iOS). Android Auto, Android Automotive and CarPlay all
 * read it through [CarBrowse].
 */
enum class CarHomeTileTap(val key: String) {
    /** Every tile plays at once. */
    PLAY("play"),

    /**
     * A tile the car has a page for opens it. On Home: a playlist, Recent Loves
     * (the Loved Songs list), an album that's in the Collection, and any other
     * album the tracks it would play; mixes, Collection Radio and On air now
     * (Listen Along) still play. On Recommendations every tile opens: an artist
     * their artist page, an album in the Collection its album page, and any other
     * album or playlist the tracks it would play.
     */
    OPEN("open");

    companion object {
        val DEFAULT = PLAY

        /** The stored key's value; the default for none or an unknown one. */
        fun fromKey(key: String?): CarHomeTileTap = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** Settings' words for [CarHomeTileTap], the same on both apps. */
object CarSettingsCopy {
    /** The Settings section's title: "Auto" on Android, "CarPlay" on iOS. */
    const val SECTION_ANDROID = "Auto"
    const val SECTION_IOS = "CarPlay"
    const val HOME_TILES_TITLE = "Tapping a tile on Home or Recommendations"
    const val HOME_TILES_HINT =
        "Mixes and Collection Radio always play."
    const val VOICE_AI_TITLE = "Use Shuffleupagus for voice requests"
    const val VOICE_AI_HINT =
        "Interprets natural-language requests, moods, and typos using your configured AI plugin."

    fun label(tap: CarHomeTileTap): String = when (tap) {
        CarHomeTileTap.PLAY -> "Plays it"
        CarHomeTileTap.OPEN -> "Opens its page"
    }

    fun detail(tap: CarHomeTileTap): String = when (tap) {
        CarHomeTileTap.PLAY -> "Tiles start playing right away"
        CarHomeTileTap.OPEN -> "Playlists, albums and artists open their page"
    }
}

/**
 * The car lists a change of [CarHomeTileTap] alters, for the car to read again:
 * Home, Recommendations and each of their See all folders. Android's
 * `PlaybackService` and iOS's `IosContainer.setCarHomeTileTap` both send these.
 */
val carTileTapParents: List<String>
    get() = listOf(CarIds.HOME, CarIds.RECOMMENDATIONS) + listOf(
        CarSectionKeys.HOME_JUMP, CarSectionKeys.HOME_MIXES, CarSectionKeys.HOME_PLAYLISTS,
        CarSectionKeys.HOME_FRESH_DROPS, CarSectionKeys.HOME_CRITICAL_DARLINGS, CarSectionKeys.HOME_ON_AIR,
        CarSectionKeys.REC_ALBUM, CarSectionKeys.REC_ARTIST, CarSectionKeys.REC_PLAYLIST,
    ).map(CarIds::seeAll)
