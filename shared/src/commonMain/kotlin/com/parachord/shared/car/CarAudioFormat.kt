package com.parachord.shared.car

private const val SPATIAL_AUDIO_LARGE_ICON = "ic_car_spatial_audio_large"
private const val SPATIAL_AUDIO_SMALL_ICON = "ic_car_spatial_audio_small"

/**
 * Audio-format attribution for Now Playing on Android Auto and Android
 * Automotive OS ("Indicate audio format", Android for Cars).
 *
 * Pure and shared: Android maps this onto the currently playing `MediaItem`'s
 * `MediaMetadata.extras` (`KEY_IMMERSIVE_AUDIO`,
 * `KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI`,
 * `KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI`). iOS / CarPlay has no
 * equivalent `MPNowPlayingInfoCenter` format-attribution API.
 *
 * Browse-tree items intentionally carry no format indicator because a track's
 * stream format is only known once playback selects an audio track.
 */
enum class CarAudioFormat(
    /**
     * Whether the car should set `KEY_IMMERSIVE_AUDIO`
     * (`METADATA_VALUE_ATTRIBUTE_PRESENT`) so OEM audio processing does not
     * interfere with spatial/immersive playback. True for Dolby Atmos (E-AC-3
     * JOC / AC-4) and other spatial formats (MPEG-H); false for channel-based
     * Dolby Audio (AC-3 / plain E-AC-3) and stereo.
     */
    val isImmersive: Boolean,
    /** Drawable name for `KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI`, or null when none applies. */
    val largeIconName: String?,
    /** Drawable name for `KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI`, or null when none applies. */
    val smallIconName: String?,
) {
    /** Standard stereo, lossless, or unknown format — no car format extras. */
    NONE(
        isImmersive = false,
        largeIconName = null,
        smallIconName = null,
    ),

    /**
     * Dolby Atmos (E-AC-3 JOC / AC-4): sets `KEY_IMMERSIVE_AUDIO` and our
     * tintable Spatial Audio horizontal lockup and glyph.
     */
    DOLBY_ATMOS(
        isImmersive = true,
        largeIconName = SPATIAL_AUDIO_LARGE_ICON,
        smallIconName = SPATIAL_AUDIO_SMALL_ICON,
    ),

    /**
     * Dolby Audio (Dolby Digital AC-3 or non-JOC 5.1 Dolby Digital Plus
     * E-AC-3): channel-based surround rather than spatial audio, so it omits
     * `KEY_IMMERSIVE_AUDIO` and carries no Spatial Audio icon.
     */
    DOLBY_AUDIO(
        isImmersive = false,
        largeIconName = null,
        smallIconName = null,
    ),

    /**
     * Non-Dolby immersive audio (e.g. MPEG-H 3D Audio): sets
     * `KEY_IMMERSIVE_AUDIO` and our tintable Spatial Audio icons.
     */
    IMMERSIVE_OTHER(
        isImmersive = true,
        largeIconName = SPATIAL_AUDIO_LARGE_ICON,
        smallIconName = SPATIAL_AUDIO_SMALL_ICON,
    ),
    ;

    /** Whether any format-attribution extra should be added for this format. */
    val hasAttribution: Boolean
        get() = isImmersive || largeIconName != null || smallIconName != null

    /** Whether this format produces the exact same car attribution extras as [other]. */
    fun hasSameAttributionAs(other: CarAudioFormat): Boolean =
        isImmersive == other.isImmersive &&
            largeIconName == other.largeIconName &&
            smallIconName == other.smallIconName

    companion object {
        const val ICON_SPATIAL_AUDIO_LARGE = SPATIAL_AUDIO_LARGE_ICON
        const val ICON_SPATIAL_AUDIO_SMALL = SPATIAL_AUDIO_SMALL_ICON
    }
}

private fun String.matchesCodecPrefix(prefix: String): Boolean =
    this == prefix || startsWith("$prefix.")

/**
 * Classify the active player audio track for car Now Playing format attribution.
 *
 * - Dolby Atmos (`audio/eac3-joc`, `ec+3`, `audio/ac4`, `ac-4`) → [CarAudioFormat.DOLBY_ATMOS].
 *   Only explicit E-AC-3 JOC and AC-4 streams count as immersive/Atmos — plain
 *   5.1 `audio/eac3` / `ec-3` without JOC is channel-based surround, not
 *   spatial audio, so it classifies as [CarAudioFormat.DOLBY_AUDIO] even
 *   during a DRM session.
 * - Dolby Audio (`audio/eac3`, `ec-3`, `audio/ac3`, `ac-3`) → [CarAudioFormat.DOLBY_AUDIO].
 * - MPEG-H (`audio/mha1`, `audio/mhm1`, `mha*`, `mhm*`) → [CarAudioFormat.IMMERSIVE_OTHER].
 * - Everything else (FLAC, Opus, AAC, MP3, PCM, null) → [CarAudioFormat.NONE].
 */
fun carAudioFormatFor(
    codecs: String?,
    sampleMimeType: String?,
): CarAudioFormat {
    val mime = sampleMimeType?.trim()?.lowercase().orEmpty()
    val tokens = codecs
        ?.split(',')
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

    val isEac3Joc = mime == "audio/eac3-joc" || tokens.any { it.matchesCodecPrefix("ec+3") }
    val isAc4 = mime == "audio/ac4" || tokens.any { it.matchesCodecPrefix("ac-4") }
    if (isEac3Joc || isAc4) return CarAudioFormat.DOLBY_ATMOS

    val isEac3 = mime == "audio/eac3" || tokens.any { it.matchesCodecPrefix("ec-3") }
    val isAc3 = mime == "audio/ac3" || tokens.any { it.matchesCodecPrefix("ac-3") }
    if (isEac3 || isAc3) return CarAudioFormat.DOLBY_AUDIO

    val isMpegh = mime == "audio/mha1" || mime == "audio/mhm1" ||
        tokens.any { it.startsWith("mha") || it.startsWith("mhm") }
    if (isMpegh) return CarAudioFormat.IMMERSIVE_OTHER

    return CarAudioFormat.NONE
}

/**
 * The car Now Playing format attribution to publish for the current queue snapshot.
 *
 * Suppresses [playingFormat] to [CarAudioFormat.NONE] whenever the player's
 * audio format may not belong to the displayed track:
 * - no displayed track ([currentTrackId] is null);
 * - a play or source switch is still starting ([isStartingPlay] or [hasPendingSourcePick]);
 * - an external player (Spotify, Apple Music, SoundCloud, Bandcamp) is active ([isExternalPlayback]);
 * - ExoPlayer's loaded item does not match the displayed track ([playerMediaId] != [currentTrackId]).
 */
fun effectiveCarAudioFormat(
    playingFormat: CarAudioFormat,
    currentTrackId: String?,
    playerMediaId: String?,
    isStartingPlay: Boolean,
    hasPendingSourcePick: Boolean,
    isExternalPlayback: Boolean,
): CarAudioFormat {
    if (currentTrackId == null) return CarAudioFormat.NONE
    if (isStartingPlay || hasPendingSourcePick || isExternalPlayback) return CarAudioFormat.NONE
    if (playerMediaId != currentTrackId) return CarAudioFormat.NONE
    return playingFormat
}
