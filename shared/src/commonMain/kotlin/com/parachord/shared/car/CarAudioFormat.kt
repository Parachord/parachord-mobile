package com.parachord.shared.car

private const val SPATIAL_AUDIO_LARGE_ICON = "ic_car_spatial_audio_large"
private const val SPATIAL_AUDIO_SMALL_ICON = "ic_car_spatial_audio_small"
private const val QUALITY_HD_LARGE_ICON = "ic_car_fmt_quality_hd"
private const val QUALITY_HD_SMALL_ICON = "ic_car_fmt_small_hd"
private const val QUALITY_SD_LARGE_ICON = "ic_car_fmt_quality_sd"
private const val QUALITY_SD_SMALL_ICON = "ic_car_fmt_small_sd"
private const val QUALITY_LD_LARGE_ICON = "ic_car_fmt_quality_ld"
private const val QUALITY_LD_SMALL_ICON = "ic_car_fmt_small_ld"

/** Bitrate cutoff below which lossy ExoPlayer audio is classified as [CarAudioFormat.LD]. */
private const val LOW_BITRATE_THRESHOLD_BPS = 160_000

/**
 * Audio-format attribution for Now Playing on Android Auto and Android
 * Automotive OS ("Indicate audio format", Android for Cars).
 *
 * Pure and shared: Android combines this with the playing source's resolver
 * via [carNowPlayingFormatFor] and maps the resulting [CarNowPlayingFormat]
 * onto the currently playing `MediaItem`'s `MediaMetadata.extras`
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
    /** Quality-only drawable name for `KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI`, or null when none applies. */
    val largeIconName: String?,
    /** Quality-only drawable name for `KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI`, or null when none applies. */
    val smallIconName: String?,
) {
    /** Unknown format — no car quality badge. */
    NONE(
        isImmersive = false,
        largeIconName = null,
        smallIconName = null,
    ),

    /**
     * Dolby Atmos (E-AC-3 JOC / AC-4): sets `KEY_IMMERSIVE_AUDIO` and our
     * tintable Spatial Audio / Atmos indicator.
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

    /** Lossless PCM / FLAC / ALAC / DSD / TrueHD audio. */
    HD(
        isImmersive = false,
        largeIconName = QUALITY_HD_LARGE_ICON,
        smallIconName = QUALITY_HD_SMALL_ICON,
    ),

    /** Standard lossy audio (MP3, AAC, Opus, Vorbis >= 160 kbps or bitrate unknown). */
    SD(
        isImmersive = false,
        largeIconName = QUALITY_SD_LARGE_ICON,
        smallIconName = QUALITY_SD_SMALL_ICON,
    ),

    /** Low-bitrate lossy audio (< 160 kbps). */
    LD(
        isImmersive = false,
        largeIconName = QUALITY_LD_LARGE_ICON,
        smallIconName = QUALITY_LD_SMALL_ICON,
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

        /** Resolvers that have a monochrome car vector icon (`ic_auto_source_<id>` & `ic_car_fmt_<id>`). */
        val CAR_ICON_SOURCES: Set<String> = setOf(
            "amazonmusic",
            "applemusic",
            "bandcamp",
            "localfiles",
            "plex",
            "soundcloud",
            "spotify",
            "subsonic",
            "youtube",
        )

        /** ExoPlayer-backed sources that have composite `ic_car_fmt_<id>_<quality>` lockups. */
        val EXO_QUALITY_SOURCES: Set<String> = setOf(
            "amazonmusic",
            "localfiles",
            "plex",
            "subsonic",
        )
    }
}

/**
 * Resolve the car's Now Playing `ContentFormatView` icons and immersive flag
 * from the playing [resolver] and ExoPlayer [audioFormat].
 *
 * - Known ExoPlayer sources (`amazonmusic`, `localfiles`, `subsonic`, `plex`)
 *   with a detected format show `[Source Icon] + [ATMOS / SPATIAL / HD / SD / LD]`
 *   in the large slot, and either the Spatial Audio glyph (when immersive) or the
 *   source glyph in the small slot. Before format detection (or for plain
 *   non-JOC Dolby Audio), they show `[Source Icon] + <Service Name>`.
 * - Known external / non-ExoPlayer sources (`spotify`, `applemusic`,
 *   `soundcloud`, `bandcamp`, `youtube`) show `[Source Icon] + <Service Name>`
 *   in the large slot and the source glyph in the small slot.
 * - Unknown or null resolvers fall back to the quality-only icon when
 *   [audioFormat] has one, and set [CarNowPlayingFormat.showsSourceIcon] = false
 *   so [carNowPlayingSubtitle] keeps `"Playing from <Source>"`.
 */
fun carNowPlayingFormatFor(
    resolver: String?,
    audioFormat: CarAudioFormat,
): CarNowPlayingFormat {
    val src = resolver?.trim()?.lowercase()?.takeIf { it in CarNowPlayingFormat.CAR_ICON_SOURCES }
        ?: return CarNowPlayingFormat(
            isImmersive = audioFormat.isImmersive,
            largeIconName = audioFormat.largeIconName,
            smallIconName = audioFormat.smallIconName,
            showsSourceIcon = false,
        )

    val supportsQualityLockup = src in CarNowPlayingFormat.EXO_QUALITY_SOURCES
    val largeIconName = if (supportsQualityLockup) {
        when (audioFormat) {
            CarAudioFormat.DOLBY_ATMOS -> "ic_car_fmt_${src}_atmos"
            CarAudioFormat.IMMERSIVE_OTHER -> "ic_car_fmt_${src}_spatial"
            CarAudioFormat.HD -> "ic_car_fmt_${src}_hd"
            CarAudioFormat.SD -> "ic_car_fmt_${src}_sd"
            CarAudioFormat.LD -> "ic_car_fmt_${src}_ld"
            CarAudioFormat.NONE, CarAudioFormat.DOLBY_AUDIO -> "ic_car_fmt_$src"
        }
    } else {
        "ic_car_fmt_$src"
    }
    val smallIconName = if (audioFormat.isImmersive) {
        CarAudioFormat.ICON_SPATIAL_AUDIO_SMALL
    } else {
        "ic_auto_source_$src"
    }
    return CarNowPlayingFormat(
        isImmersive = audioFormat.isImmersive,
        largeIconName = largeIconName,
        smallIconName = smallIconName,
        showsSourceIcon = true,
    )
}

private fun String.matchesCodecPrefix(prefix: String): Boolean =
    this == prefix || startsWith("$prefix.") || startsWith("${prefix}_")

private val LOSSLESS_MIME_TYPES: Set<String> = setOf(
    "audio/flac",
    "audio/alac",
    "audio/raw",
    "audio/wav",
    "audio/x-wav",
    "audio/aiff",
    "audio/x-aiff",
    "audio/ape",
    "audio/x-ape",
    "audio/wv",
    "audio/x-wv",
    "audio/dsd",
    "audio/x-dsd",
    "audio/dsf",
    "audio/dff",
    "audio/true-hd",
)

private val LOSSLESS_CODEC_PREFIXES: List<String> = listOf(
    "flac",
    "alac",
    "pcm",
    "lpcm",
    "ipcm",
    "fpcm",
    "mlp",
)

private val LOSSY_MIME_TYPES: Set<String> = setOf(
    "audio/mpeg",
    "audio/mp3",
    "audio/mp4a-latm",
    "audio/aac",
    "audio/aacp",
    "audio/opus",
    "audio/vorbis",
    "audio/ogg",
    "audio/x-ms-wma",
    "audio/amr",
    "audio/3gpp",
)

private val LOSSY_CODEC_PREFIXES: List<String> = listOf(
    "mp4a",
    "aac",
    "mp3",
    "opus",
    "vorbis",
    "wma",
)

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
 * - Lossless (`audio/flac`, `audio/alac`, `audio/raw`, `audio/wav`, DSD, etc.) → [CarAudioFormat.HD].
 * - Lossy compressed (`audio/mpeg`, `mp4a.*`, `opus`, `vorbis`, etc.):
 *   [CarAudioFormat.LD] when [bitrate] is known (`> 0`) and `< 160_000` bps,
 *   otherwise [CarAudioFormat.SD].
 * - Unknown / empty → [CarAudioFormat.NONE].
 */
fun carAudioFormatFor(
    codecs: String?,
    sampleMimeType: String?,
    bitrate: Int? = null,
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

    val isLossless = mime in LOSSLESS_MIME_TYPES ||
        tokens.any { token -> LOSSLESS_CODEC_PREFIXES.any { token.matchesCodecPrefix(it) } }
    if (isLossless) return CarAudioFormat.HD

    val isLossy = mime in LOSSY_MIME_TYPES ||
        tokens.any { token -> LOSSY_CODEC_PREFIXES.any { token.matchesCodecPrefix(it) } }
    if (isLossy) {
        return if (bitrate != null && bitrate in 1 until LOW_BITRATE_THRESHOLD_BPS) {
            CarAudioFormat.LD
        } else {
            CarAudioFormat.SD
        }
    }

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
