package com.parachord.shared.car

/** Wording the car surfaces (Android Auto, CarPlay) show, kept in one place. */
object CarMessages {
    const val OPEN_SPOTIFY_ON_PHONE = "Open Spotify on your phone to play this"

    /**
     * CarPlay: Bandcamp and SoundCloud need the phone app open. Shown when
     * [CAR_UNPLAYABLE_RUN_LIMIT] tracks in a row had no source that could play
     * in the car (playback stops instead of running through the queue), and
     * when a tapped track's embed was refused for having no phone window.
     */
    const val OPEN_PARACHORD_ON_PHONE = "Open Parachord on your phone to play these tracks"

    /**
     * A browse tap that has nothing to play: an album or playlist that emptied, an
     * artist no service and no album of theirs could answer for, a row whose item
     * is gone. Shown by the car UI, so a tap is never silent.
     */
    const val NOTHING_TO_PLAY = "Nothing to play here"

    /** The one button on a car message that needs dismissing (CarPlay's alert). */
    const val DISMISS = "OK"

    /** A voice request ("play X on Parachord") whose music couldn't be found. */
    const val NOTHING_FOUND_FOR_VOICE = "Couldn’t find that in your music services."

    /** A category's tile that opens its full list (desktop's "See all"). */
    const val SEE_ALL = "See all"

    /** A voice request the app couldn't answer yet: still starting, offline, or a slow search. Not a "not found". */
    const val VOICE_NOT_READY = "Parachord is still starting. Try again in a moment."

    /** Car browse tree when no library music, local folder, or account-backed service is configured. */
    const val SETUP_REQUIRED = "Sign in or add music in Settings"

    /** Action label for the AAOS / Android Auto setup-error resolution button. */
    const val OPEN_SETTINGS = "Open Settings"

    /** Shown when Collection Radio is tapped on an empty library (e.g., from a cached row or voice). */
    const val EMPTY_LIBRARY_RADIO = "No music in your library yet. Open Settings to sign in or add music."
}
