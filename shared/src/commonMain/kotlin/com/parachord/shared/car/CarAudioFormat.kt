package com.parachord.shared.car

import com.parachord.shared.playback.drm.PlaybackQualityTier
import com.parachord.shared.playback.drm.badgeCode
import com.parachord.shared.playback.drm.badgeIconName
import com.parachord.shared.playback.drm.forStream
import com.parachord.shared.playback.drm.isDolbyAtmosStream
import com.parachord.shared.playback.drm.isDolbyAudioStream
import com.parachord.shared.playback.drm.isImmersiveOtherStream
import com.parachord.shared.playback.drm.title

private const val SPATIAL_AUDIO_SMALL_ICON = "ic_car_spatial_audio_small"
private const val QUALITY_ATMOS_LARGE_ICON = "ic_car_fmt_quality_atmos"
private const val QUALITY_SPATIAL_LARGE_ICON = "ic_car_fmt_quality_spatial"
private const val QUALITY_UHD_LARGE_ICON = "ic_car_fmt_quality_uhd"
private const val QUALITY_UHD_SMALL_ICON = "ic_car_fmt_small_uhd"
private const val QUALITY_HD_LARGE_ICON = "ic_car_fmt_quality_hd"
private const val QUALITY_HD_SMALL_ICON = "ic_car_fmt_small_hd"
private const val QUALITY_SD_LARGE_ICON = "ic_car_fmt_quality_sd"
private const val QUALITY_SD_SMALL_ICON = "ic_car_fmt_small_sd"
private const val QUALITY_LD_LARGE_ICON = "ic_car_fmt_quality_ld"
private const val QUALITY_LD_SMALL_ICON = "ic_car_fmt_small_ld"

/**
 * Audio-format attribution for Now Playing across Car (Android Auto and Android
 * Automotive OS "Indicate audio format") and Phone.
 *
 * Pure and shared: classification delegates to Settings' [PlaybackQualityTier]
 * scale ([PlaybackQualityTier.forStream]) plus separate spatial/surround
 * detection (`isDolbyAtmosStream`, `isImmersiveOtherStream`, `isDolbyAudioStream`).
 * Each attributed format carries a consistent [displayLabel] (e.g. `"Ultra"`,
 * `"Standard"`, `"Dolby Atmos"`) and [badgeCode] (`"UHD"`, `"HD"`, `"SD"`, `"LD"`,
 * `"ATMOS"`, `"SPATIAL"`) paired across Settings, Phone Now Playing (badge only
 * inside the source selector), and Car.
 * Android combines this with the playing source's resolver via
 * [carNowPlayingFormatFor] and maps the resulting [CarNowPlayingFormat] onto
 * the currently playing `MediaItem`'s `MediaMetadata.extras`
 * (`KEY_IMMERSIVE_AUDIO`, `KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI`,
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
     * Dolby Audio (AC-3 / plain E-AC-3), lossless stereo, and lossy stereo.
     */
    val isImmersive: Boolean,
    /** Drawable suffix for composite source+quality icons (null when none applies). */
    val qualityKey: String?,
    /** Quality-only drawable name for `KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI` and Phone UI badges, or null when none applies. */
    val largeIconName: String?,
    /** Quality-only drawable name for `KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI`, or null when none applies. */
    val smallIconName: String?,
    /** Human-readable text label used in Settings and accessibility descriptions, or null when none applies. */
    val displayLabel: String?,
    /** Short graphical badge code (`UHD`, `HD`, `SD`, `LD`, `ATMOS`, `SPATIAL`), or null when none applies. */
    val badgeCode: String?,
) {
    /** Unknown format or unknown lossy bitrate — no quality badge. */
    NONE(
        isImmersive = false,
        qualityKey = null,
        largeIconName = null,
        smallIconName = null,
        displayLabel = null,
        badgeCode = null,
    ),

    /**
     * Dolby Atmos (E-AC-3 JOC / AC-4): sets `KEY_IMMERSIVE_AUDIO` and our
     * tintable Spatial Audio / Atmos indicator.
     */
    DOLBY_ATMOS(
        isImmersive = true,
        qualityKey = "atmos",
        largeIconName = QUALITY_ATMOS_LARGE_ICON,
        smallIconName = SPATIAL_AUDIO_SMALL_ICON,
        displayLabel = "Dolby Atmos",
        badgeCode = "ATMOS",
    ),

    /**
     * Dolby Audio (Dolby Digital AC-3 or non-JOC 5.1 Dolby Digital Plus
     * E-AC-3): channel-based surround rather than spatial audio, so it omits
     * `KEY_IMMERSIVE_AUDIO` and carries no Spatial Audio icon.
     */
    DOLBY_AUDIO(
        isImmersive = false,
        qualityKey = null,
        largeIconName = null,
        smallIconName = null,
        displayLabel = null,
        badgeCode = null,
    ),

    /**
     * Non-Dolby immersive audio (e.g. MPEG-H 3D Audio): sets
     * `KEY_IMMERSIVE_AUDIO` and our tintable Spatial Audio icons.
     */
    IMMERSIVE_OTHER(
        isImmersive = true,
        qualityKey = "spatial",
        largeIconName = QUALITY_SPATIAL_LARGE_ICON,
        smallIconName = SPATIAL_AUDIO_SMALL_ICON,
        displayLabel = "Spatial",
        badgeCode = "SPATIAL",
    ),

    /** [PlaybackQualityTier.MAX] (`Ultra` / `UHD`): lossless audio (or > 500 kbps). */
    TIER_UHD(
        isImmersive = false,
        qualityKey = "uhd",
        largeIconName = PlaybackQualityTier.MAX.badgeIconName,
        smallIconName = QUALITY_UHD_SMALL_ICON,
        displayLabel = PlaybackQualityTier.MAX.title,
        badgeCode = PlaybackQualityTier.MAX.badgeCode,
    ),

    /** [PlaybackQualityTier.HIGH] (`High` / `HD`): lossy audio ≤ 500 kbps. */
    TIER_HD(
        isImmersive = false,
        qualityKey = "hd",
        largeIconName = PlaybackQualityTier.HIGH.badgeIconName,
        smallIconName = QUALITY_HD_SMALL_ICON,
        displayLabel = PlaybackQualityTier.HIGH.title,
        badgeCode = PlaybackQualityTier.HIGH.badgeCode,
    ),

    /** [PlaybackQualityTier.STANDARD] (`Standard` / `SD`): lossy audio ≤ 200 kbps. */
    TIER_STANDARD(
        isImmersive = false,
        qualityKey = "sd",
        largeIconName = PlaybackQualityTier.STANDARD.badgeIconName,
        smallIconName = QUALITY_SD_SMALL_ICON,
        displayLabel = PlaybackQualityTier.STANDARD.title,
        badgeCode = PlaybackQualityTier.STANDARD.badgeCode,
    ),

    /** [PlaybackQualityTier.SAVER] (`Low` / `LD`): lossy audio ≤ 100 kbps. */
    TIER_SAVER(
        isImmersive = false,
        qualityKey = "ld",
        largeIconName = PlaybackQualityTier.SAVER.badgeIconName,
        smallIconName = QUALITY_LD_SMALL_ICON,
        displayLabel = PlaybackQualityTier.SAVER.title,
        badgeCode = PlaybackQualityTier.SAVER.badgeCode,
    ),
    ;

    /** Quality-only graphical badge drawable name for Phone UI and Car fallbacks. */
    val badgeIconName: String?
        get() = largeIconName

    /** Whether any format-attribution extra should be added for this format. */
    val hasAttribution: Boolean
        get() = isImmersive || largeIconName != null || smallIconName != null

    /** Whether this format produces the exact same car attribution extras as [other]. */
    fun hasSameAttributionAs(other: CarAudioFormat): Boolean =
        isImmersive == other.isImmersive &&
            largeIconName == other.largeIconName &&
            smallIconName == other.smallIconName

    companion object {
        const val ICON_SPATIAL_AUDIO_SMALL = SPATIAL_AUDIO_SMALL_ICON
        const val ICON_QUALITY_ATMOS_LARGE = QUALITY_ATMOS_LARGE_ICON
        const val ICON_QUALITY_SPATIAL_LARGE = QUALITY_SPATIAL_LARGE_ICON
        const val ICON_QUALITY_UHD_LARGE = QUALITY_UHD_LARGE_ICON
        const val ICON_QUALITY_UHD_SMALL = QUALITY_UHD_SMALL_ICON
        const val ICON_QUALITY_HD_LARGE = QUALITY_HD_LARGE_ICON
        const val ICON_QUALITY_HD_SMALL = QUALITY_HD_SMALL_ICON
        const val ICON_QUALITY_SD_LARGE = QUALITY_SD_LARGE_ICON
        const val ICON_QUALITY_SD_SMALL = QUALITY_SD_SMALL_ICON
        const val ICON_QUALITY_LD_LARGE = QUALITY_LD_LARGE_ICON
        const val ICON_QUALITY_LD_SMALL = QUALITY_LD_SMALL_ICON
    }
}

/**
 * Combined Now Playing format attribution for the car: pairs the playing
 * source's icon with the active ExoPlayer quality badge (when known) for
 * `ContentFormatView` (`KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI` /
 * `SMALL_ICON_URI`) plus `KEY_IMMERSIVE_AUDIO` for spatial audio.
 */
data class CarNowPlayingFormat(
    val isImmersive: Boolean = false,
    val largeIconName: String? = null,
    val smallIconName: String? = null,
    /**
     * True when the icon already depicts the playing source, so
     * [carNowPlayingSubtitle] trims `"Playing from <Source>"` back to just the
     * artist name.
     */
    val showsSourceIcon: Boolean = false,
) {
    /** Whether any format-attribution extra should be added for this format. */
    val hasAttribution: Boolean
        get() = isImmersive || largeIconName != null || smallIconName != null

    /** Whether this format produces the exact same car attribution extras as [other]. */
    fun hasSameAttributionAs(other: CarNowPlayingFormat): Boolean =
        isImmersive == other.isImmersive &&
            largeIconName == other.largeIconName &&
            smallIconName == other.smallIconName

    companion object {
        val NONE = CarNowPlayingFormat()
    }
}

/**
 * Resolve the car's Now Playing `ContentFormatView` icons and immersive flag
 * from the playing [resolver], ExoPlayer [audioFormat], and [hasDrawable]
 * (checking whether a generated `ic_car_fmt_*` / `ic_auto_source_*` vector
 * exists in the host app, without hardcoding any service lists here).
 *
 * - When [audioFormat] has a badge/immersive key and `ic_car_fmt_<src>_<key>`
 *   exists, returns that `[Source Icon] + [Badge]` composite icon in the large
 *   slot (and `ic_car_spatial_audio_small` when immersive, else
 *   `ic_auto_source_<src>`) with [CarNowPlayingFormat.showsSourceIcon] = true.
 * - When [audioFormat] carries no badge (external playback, before format
 *   detection, unknown bitrate, or plain non-JOC Dolby Audio) and
 *   `ic_auto_source_<src>` exists, shows the monochrome source glyph in both
 *   slots with [CarNowPlayingFormat.showsSourceIcon] = true.
 * - When no icon exists for [resolver] (null, or a custom `.axe` / `html5Stream`
 *   plug-in without a bundled icon), falls back to the quality-only badge
 *   when [audioFormat] has one and sets [CarNowPlayingFormat.showsSourceIcon]
 *   = false so [carNowPlayingSubtitle] keeps `"Playing from <Source>"`.
 */
fun carNowPlayingFormatFor(
    resolver: String?,
    audioFormat: CarAudioFormat,
    hasDrawable: (String) -> Boolean = { false },
): CarNowPlayingFormat {
    val src = resolver
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }

    if (src != null) {
        val sourceIcon = "ic_auto_source_$src".takeIf(hasDrawable)
        val key = audioFormat.qualityKey
        if (key != null) {
            val composite = "ic_car_fmt_${src}_$key"
            if (hasDrawable(composite)) {
                val small = when {
                    audioFormat.isImmersive -> CarAudioFormat.ICON_SPATIAL_AUDIO_SMALL
                    sourceIcon != null -> sourceIcon
                    else -> audioFormat.smallIconName
                }
                return CarNowPlayingFormat(
                    isImmersive = audioFormat.isImmersive,
                    largeIconName = composite,
                    smallIconName = small,
                    showsSourceIcon = true,
                )
            }
        } else if (sourceIcon != null) {
            return CarNowPlayingFormat(
                isImmersive = false,
                largeIconName = sourceIcon,
                smallIconName = sourceIcon,
                showsSourceIcon = true,
            )
        }
    }

    return CarNowPlayingFormat(
        isImmersive = audioFormat.isImmersive,
        largeIconName = audioFormat.largeIconName,
        smallIconName = audioFormat.smallIconName,
        showsSourceIcon = false,
    )
}

/**
 * Classify the active player audio track for car Now Playing format attribution:
 * - Dolby Atmos (`audio/eac3-joc`, `ec+3`, `audio/ac4`, `ac-4`) → [CarAudioFormat.DOLBY_ATMOS]
 * - Dolby Audio (`audio/eac3`, `ec-3`, `audio/ac3`, `ac-3`) → [CarAudioFormat.DOLBY_AUDIO]
 * - MPEG-H (`audio/mha1`, `audio/mhm1`, `mha*`, `mhm*`) → [CarAudioFormat.IMMERSIVE_OTHER]
 * - Otherwise delegates to [PlaybackQualityTier.forStream] (`UHD`, `HD`, `SD`, `LD`),
 *   returning [CarAudioFormat.NONE] when the bitrate is unknown or format is unrecognized.
 */
fun carAudioFormatFor(
    codecs: String?,
    sampleMimeType: String?,
    bitrate: Int? = null,
): CarAudioFormat {
    if (isDolbyAtmosStream(codecs, sampleMimeType)) return CarAudioFormat.DOLBY_ATMOS
    if (isDolbyAudioStream(codecs, sampleMimeType)) return CarAudioFormat.DOLBY_AUDIO
    if (isImmersiveOtherStream(codecs, sampleMimeType)) return CarAudioFormat.IMMERSIVE_OTHER

    return when (PlaybackQualityTier.forStream(codecs, sampleMimeType, bitrate)) {
        PlaybackQualityTier.MAX -> CarAudioFormat.TIER_UHD
        PlaybackQualityTier.HIGH -> CarAudioFormat.TIER_HD
        PlaybackQualityTier.STANDARD -> CarAudioFormat.TIER_STANDARD
        PlaybackQualityTier.SAVER -> CarAudioFormat.TIER_SAVER
        null -> CarAudioFormat.NONE
    }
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
