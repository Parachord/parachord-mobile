package com.parachord.shared.car

/**
 * What a tile on the car's Home does when tapped (Settings → Auto on Android,
 * Settings → CarPlay on iOS). Android Auto, Android Automotive and CarPlay all
 * read it through [CarBrowse].
 */
enum class CarHomeTileTap(val key: String) {
    /** Every tile plays at once. */
    PLAY("play"),

    /**
     * A tile the car has a page for opens it: a playlist, Recent Loves (the
     * Loved Songs list) and an album that's in the Collection. Tiles with no
     * page in the car (mixes, Collection Radio, a Fresh Drops or Critical
     * Darlings album you don't have, Listen Along) still play.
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
    const val HOME_TILES_TITLE = "Tapping a Home tile"
    const val HOME_TILES_HINT =
        "Mixes, Collection Radio and albums you don’t have always play."

    fun label(tap: CarHomeTileTap): String = when (tap) {
        CarHomeTileTap.PLAY -> "Plays it"
        CarHomeTileTap.OPEN -> "Opens its page"
    }

    fun detail(tap: CarHomeTileTap): String = when (tap) {
        CarHomeTileTap.PLAY -> "Tiles start playing right away"
        CarHomeTileTap.OPEN -> "Playlists, Recent Loves and your albums open their track list"
    }
}
