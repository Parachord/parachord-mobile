package com.parachord.android.car

/**
 * Presentation mode for [com.parachord.android.ui.ParachordActivity].
 *
 * Google Play's Android Automotive OS Parked Experiences guideline (PE-1)
 * restricts a driving-time media app's own activities to setup, settings, and
 * sign-in while parked; native mobile/tablet browsing and playback screens are
 * not permitted on AAOS.
 */
internal enum class CarActivityMode {
    /** Phone/tablet: full navigation graph, bottom bar, mini player, drawer, chat. */
    FULL_APP,

    /** Android Automotive OS: parked Settings/Setup/Sign-in surface only. */
    SETTINGS_ONLY,
}

/**
 * Decides how [com.parachord.android.ui.ParachordActivity] presents itself.
 *
 * Gated on `PackageManager.FEATURE_AUTOMOTIVE` at runtime (matching
 * [CarLaunchActivity] and [CarDrivingExitGuard]) so debug/sideloaded builds on
 * AAOS head units and emulators match the Play `automotiveRelease` bundle.
 */
internal fun carActivityMode(automotive: Boolean): CarActivityMode =
    if (automotive) CarActivityMode.SETTINGS_ONLY else CarActivityMode.FULL_APP

/**
 * Whether [com.parachord.android.ui.ParachordActivity] should forward a
 * non-OAuth deep link into the phone app's navigation/confirmation pipeline.
 *
 * On AAOS (`SETTINGS_ONLY`), `parachord://auth/...` OAuth callbacks are still
 * handled directly by `OAuthManager`, while all other deep links are ignored so
 * non-settings screens and phone-only confirmation dialogs (Chat, Queue,
 * Playlist import) cannot open on a car display.
 */
internal fun shouldForwardNonAuthDeepLink(mode: CarActivityMode): Boolean =
    mode == CarActivityMode.FULL_APP

/**
 * Whether [com.parachord.android.ui.ParachordActivity] should finish right
 * after forwarding `MEDIA_PLAY_FROM_SEARCH` to `PlaybackService`.
 *
 * On AAOS, finishing returns the driver to Media Center instead of leaving the
 * parked Settings screen open behind a voice play request.
 */
internal fun shouldFinishAfterVoiceSearch(mode: CarActivityMode): Boolean =
    mode == CarActivityMode.SETTINGS_ONLY
