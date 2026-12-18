package com.parachord.shared.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarAudioFormatTest {

    private val knownDrawables = setOf(
        "ic_auto_source_amazonmusic",
        "ic_auto_source_localfiles",
        "ic_auto_source_plex",
        "ic_auto_source_spotify",
        "ic_auto_source_subsonic",
        "ic_car_fmt_amazonmusic_atmos",
        "ic_car_fmt_amazonmusic_uhd",
        "ic_car_fmt_amazonmusic_hd",
        "ic_car_fmt_amazonmusic_sd",
        "ic_car_fmt_amazonmusic_ld",
        "ic_car_fmt_localfiles_spatial",
        "ic_car_fmt_plex_sd",
        "ic_car_fmt_subsonic_uhd",
        "ic_car_fmt_subsonic_hd",
        "ic_car_fmt_subsonic_ld",
        // Demonstrates an arbitrary html5Stream / .axe plug-in gets badges without any list in shared code.
        "ic_auto_source_navidrome",
        "ic_car_fmt_navidrome_uhd",
        "ic_auto_source_custom_axe",
        "ic_car_fmt_custom_axe_uhd",
    )

    private val hasDrawable: (String) -> Boolean = { it in knownDrawables }

    @Test
    fun `dolby atmos carries immersive flag, label, badge, and spatial audio icons`() {
        val f = CarAudioFormat.DOLBY_ATMOS
        assertTrue(f.isImmersive)
        assertTrue(f.hasAttribution)
        assertEquals("atmos", f.qualityKey)
        assertEquals("Dolby Atmos", f.displayLabel)
        assertEquals("ATMOS", f.badgeCode)
        assertEquals("ic_car_fmt_quality_atmos", f.largeIconName)
        assertEquals("ic_car_fmt_quality_atmos", f.badgeIconName)
        assertEquals("ic_car_spatial_audio_small", f.smallIconName)
    }

    @Test
    fun `dolby audio carries neither immersive flag nor icons`() {
        val f = CarAudioFormat.DOLBY_AUDIO
        assertFalse(f.isImmersive)
        assertFalse(f.hasAttribution)
        assertNull(f.qualityKey)
        assertNull(f.displayLabel)
        assertNull(f.badgeCode)
        assertNull(f.largeIconName)
        assertNull(f.smallIconName)
    }

    @Test
    fun `non dolby immersive sets immersive flag, label, badge, and spatial audio icons`() {
        val f = CarAudioFormat.IMMERSIVE_OTHER
        assertTrue(f.isImmersive)
        assertTrue(f.hasAttribution)
        assertEquals("spatial", f.qualityKey)
        assertEquals("Spatial", f.displayLabel)
        assertEquals("SPATIAL", f.badgeCode)
        assertEquals("ic_car_fmt_quality_spatial", f.largeIconName)
        assertEquals("ic_car_fmt_quality_spatial", f.badgeIconName)
        assertEquals("ic_car_spatial_audio_small", f.smallIconName)
    }

    @Test
    fun `settings tiers carry quality icons, labels, and badges without immersive flag`() {
        assertFalse(CarAudioFormat.TIER_UHD.isImmersive)
        assertTrue(CarAudioFormat.TIER_UHD.hasAttribution)
        assertEquals("uhd", CarAudioFormat.TIER_UHD.qualityKey)
        assertEquals("Ultra HD", CarAudioFormat.TIER_UHD.displayLabel)
        assertEquals("UHD", CarAudioFormat.TIER_UHD.badgeCode)
        assertEquals("ic_car_fmt_quality_uhd", CarAudioFormat.TIER_UHD.largeIconName)
        assertEquals("ic_car_fmt_small_uhd", CarAudioFormat.TIER_UHD.smallIconName)

        assertFalse(CarAudioFormat.TIER_HD.isImmersive)
        assertTrue(CarAudioFormat.TIER_HD.hasAttribution)
        assertEquals("hd", CarAudioFormat.TIER_HD.qualityKey)
        assertEquals("High", CarAudioFormat.TIER_HD.displayLabel)
        assertEquals("HD", CarAudioFormat.TIER_HD.badgeCode)
        assertEquals("ic_car_fmt_quality_hd", CarAudioFormat.TIER_HD.largeIconName)
        assertEquals("ic_car_fmt_small_hd", CarAudioFormat.TIER_HD.smallIconName)

        assertFalse(CarAudioFormat.TIER_STANDARD.isImmersive)
        assertTrue(CarAudioFormat.TIER_STANDARD.hasAttribution)
        assertEquals("sd", CarAudioFormat.TIER_STANDARD.qualityKey)
        assertEquals("Standard", CarAudioFormat.TIER_STANDARD.displayLabel)
        assertEquals("SD", CarAudioFormat.TIER_STANDARD.badgeCode)
        assertEquals("ic_car_fmt_quality_sd", CarAudioFormat.TIER_STANDARD.largeIconName)
        assertEquals("ic_car_fmt_small_sd", CarAudioFormat.TIER_STANDARD.smallIconName)

        assertFalse(CarAudioFormat.TIER_SAVER.isImmersive)
        assertTrue(CarAudioFormat.TIER_SAVER.hasAttribution)
        assertEquals("ld", CarAudioFormat.TIER_SAVER.qualityKey)
        assertEquals("Data saver", CarAudioFormat.TIER_SAVER.displayLabel)
        assertEquals("LD", CarAudioFormat.TIER_SAVER.badgeCode)
        assertEquals("ic_car_fmt_quality_ld", CarAudioFormat.TIER_SAVER.largeIconName)
        assertEquals("ic_car_fmt_small_ld", CarAudioFormat.TIER_SAVER.smallIconName)
    }

    @Test
    fun `none carries no attribution`() {
        val f = CarAudioFormat.NONE
        assertFalse(f.isImmersive)
        assertFalse(f.hasAttribution)
        assertNull(f.qualityKey)
        assertNull(f.displayLabel)
        assertNull(f.badgeCode)
        assertNull(f.largeIconName)
        assertNull(f.smallIconName)
    }

    @Test
    fun `attribution equality compares immersive flag and icon names`() {
        assertFalse(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.IMMERSIVE_OTHER))
        assertTrue(CarAudioFormat.DOLBY_AUDIO.hasSameAttributionAs(CarAudioFormat.NONE))
        assertFalse(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.DOLBY_AUDIO))
        assertFalse(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.NONE))
        assertFalse(CarAudioFormat.TIER_UHD.hasSameAttributionAs(CarAudioFormat.TIER_HD))
        assertFalse(CarAudioFormat.TIER_HD.hasSameAttributionAs(CarAudioFormat.TIER_STANDARD))
        assertFalse(CarAudioFormat.TIER_STANDARD.hasSameAttributionAs(CarAudioFormat.TIER_SAVER))
        assertFalse(CarAudioFormat.TIER_UHD.hasSameAttributionAs(CarAudioFormat.NONE))
    }

    @Test
    fun `eac3 joc and ec plus 3 classify as dolby atmos`() {
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("ec+3", "audio/eac3-joc"))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("ec+3", null))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor(null, "audio/eac3-joc"))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("ec-3", "audio/eac3-joc"))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor(" EC+3 ", "AUDIO/EAC3"))
    }

    @Test
    fun `ac4 classifies as dolby atmos`() {
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("ac-4.02.02.00", "audio/ac4"))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("ac-4", null))
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor(null, "audio/ac4"))
    }

    @Test
    fun `plain eac3 without joc classifies as non immersive dolby audio`() {
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor("ec-3", "audio/eac3"))
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor("ec-3", null))
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor(null, "audio/eac3"))
    }

    @Test
    fun `ac3 classifies as non immersive dolby audio`() {
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor("ac-3", "audio/ac3"))
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor("ac-3", null))
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor(null, "audio/ac3"))
    }

    @Test
    fun `mpegh classifies as non dolby immersive`() {
        assertEquals(CarAudioFormat.IMMERSIVE_OTHER, carAudioFormatFor("mha1.0x0e", "audio/mha1"))
        assertEquals(CarAudioFormat.IMMERSIVE_OTHER, carAudioFormatFor("mhm1.0x0e", "audio/mhm1"))
        assertEquals(CarAudioFormat.IMMERSIVE_OTHER, carAudioFormatFor(null, "audio/mha1"))
    }

    @Test
    fun `comma separated codec list still detects dolby audio or atmos`() {
        assertEquals(CarAudioFormat.DOLBY_ATMOS, carAudioFormatFor("avc1.640028, ec+3", null))
        assertEquals(CarAudioFormat.DOLBY_AUDIO, carAudioFormatFor("avc1.640028, ac-3", null))
    }

    @Test
    fun `lossless formats classify as TIER_UHD`() {
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor("flac", "audio/flac"))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor("alac", "audio/alac"))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor(null, "audio/raw"))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor(null, "audio/wav"))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor("pcm_s16le", null))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor(null, "audio/dsf"))
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor("mlp", "audio/true-hd"))
    }

    @Test
    fun `lossy formats follow PlaybackQualityTier ceilings and emit NONE when bitrate unknown`() {
        // Unknown / invalid bitrate → NONE (no badge)
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("opus", "audio/opus"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, "audio/mpeg"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, "audio/mpeg", bitrate = 0))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, "audio/mpeg", bitrate = -1))

        // Saver ≤ 100 kbps
        assertEquals(CarAudioFormat.TIER_SAVER, carAudioFormatFor("opus", "audio/opus", bitrate = 53_000))
        assertEquals(CarAudioFormat.TIER_SAVER, carAudioFormatFor("opus", "audio/opus", bitrate = 100_000))

        // Standard ≤ 200 kbps
        assertEquals(CarAudioFormat.TIER_STANDARD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm", bitrate = 100_001))
        assertEquals(CarAudioFormat.TIER_STANDARD, carAudioFormatFor(null, "audio/mpeg", bitrate = 128_000))
        assertEquals(CarAudioFormat.TIER_STANDARD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm", bitrate = 200_000))

        // High ≤ 500 kbps
        assertEquals(CarAudioFormat.TIER_HD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm", bitrate = 200_001))
        assertEquals(CarAudioFormat.TIER_HD, carAudioFormatFor("vorbis", "audio/vorbis", bitrate = 320_000))
        assertEquals(CarAudioFormat.TIER_HD, carAudioFormatFor("opus", "audio/opus", bitrate = 500_000))

        // > 500 kbps → Ultra HD
        assertEquals(CarAudioFormat.TIER_UHD, carAudioFormatFor("opus", "audio/opus", bitrate = 512_000))
    }

    @Test
    fun `unknown and empty formats classify as none`() {
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, null))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("", ""))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, null, bitrate = 320_000))
    }

    @Test
    fun `sources with drawables show composite quality lockup or source glyph and trim subtitle`() {
        val atmos = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_ATMOS, hasDrawable)
        assertTrue(atmos.isImmersive)
        assertTrue(atmos.showsSourceIcon)
        assertEquals("ic_car_fmt_amazonmusic_atmos", atmos.largeIconName)
        assertEquals("ic_car_spatial_audio_small", atmos.smallIconName)

        val spatial = carNowPlayingFormatFor("localfiles", CarAudioFormat.IMMERSIVE_OTHER, hasDrawable)
        assertTrue(spatial.isImmersive)
        assertTrue(spatial.showsSourceIcon)
        assertEquals("ic_car_fmt_localfiles_spatial", spatial.largeIconName)
        assertEquals("ic_car_spatial_audio_small", spatial.smallIconName)

        val uhd = carNowPlayingFormatFor("subsonic", CarAudioFormat.TIER_UHD, hasDrawable)
        assertFalse(uhd.isImmersive)
        assertTrue(uhd.showsSourceIcon)
        assertEquals("ic_car_fmt_subsonic_uhd", uhd.largeIconName)
        assertEquals("ic_auto_source_subsonic", uhd.smallIconName)

        val hd = carNowPlayingFormatFor("subsonic", CarAudioFormat.TIER_HD, hasDrawable)
        assertEquals("ic_car_fmt_subsonic_hd", hd.largeIconName)
        assertEquals("ic_auto_source_subsonic", hd.smallIconName)

        val standard = carNowPlayingFormatFor("plex", CarAudioFormat.TIER_STANDARD, hasDrawable)
        assertEquals("ic_car_fmt_plex_sd", standard.largeIconName)
        assertEquals("ic_auto_source_plex", standard.smallIconName)

        val saver = carNowPlayingFormatFor("subsonic", CarAudioFormat.TIER_SAVER, hasDrawable)
        assertEquals("ic_car_fmt_subsonic_ld", saver.largeIconName)
        assertEquals("ic_auto_source_subsonic", saver.smallIconName)

        // New html5Stream / .axe plug-in gets attribution without any hardcoded service list.
        val navidrome = carNowPlayingFormatFor("navidrome", CarAudioFormat.TIER_UHD, hasDrawable)
        assertTrue(navidrome.showsSourceIcon)
        assertEquals("ic_car_fmt_navidrome_uhd", navidrome.largeIconName)
        assertEquals("ic_auto_source_navidrome", navidrome.smallIconName)

        // Before format detection, on unknown lossy bitrate, or for plain Dolby Audio: source glyph only.
        val initial = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.NONE, hasDrawable)
        assertFalse(initial.isImmersive)
        assertTrue(initial.showsSourceIcon)
        assertEquals("ic_auto_source_amazonmusic", initial.largeIconName)
        assertEquals("ic_auto_source_amazonmusic", initial.smallIconName)

        val dolbyAudio = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_AUDIO, hasDrawable)
        assertFalse(dolbyAudio.isImmersive)
        assertTrue(dolbyAudio.showsSourceIcon)
        assertEquals("ic_auto_source_amazonmusic", dolbyAudio.largeIconName)
        assertEquals("ic_auto_source_amazonmusic", dolbyAudio.smallIconName)

        // External source (effectiveCarAudioFormat supplies NONE): source glyph without quality badge.
        val spotify = carNowPlayingFormatFor("spotify", CarAudioFormat.NONE, hasDrawable)
        assertFalse(spotify.isImmersive)
        assertTrue(spotify.showsSourceIcon)
        assertTrue(spotify.hasAttribution)
        assertEquals("ic_auto_source_spotify", spotify.largeIconName)
        assertEquals("ic_auto_source_spotify", spotify.smallIconName)
    }

    @Test
    fun `resolvers without bundled icons fall back to quality icon and keep source subtitle`() {
        val uhd = carNowPlayingFormatFor("custom-axe", CarAudioFormat.TIER_UHD, hasDrawable)
        assertFalse(uhd.isImmersive)
        assertFalse(uhd.showsSourceIcon)
        assertTrue(uhd.hasAttribution)
        assertEquals("ic_car_fmt_quality_uhd", uhd.largeIconName)
        assertEquals("ic_car_fmt_small_uhd", uhd.smallIconName)

        // Even an html5Stream plugin without icons still gets the quality badge and keeps its name in subtitle.
        val unlistedHtml5 = carNowPlayingFormatFor("jellyfin", CarAudioFormat.TIER_HD, hasDrawable)
        assertFalse(unlistedHtml5.showsSourceIcon)
        assertEquals("ic_car_fmt_quality_hd", unlistedHtml5.largeIconName)
        assertEquals("ic_car_fmt_small_hd", unlistedHtml5.smallIconName)

        val underscorePlugin = carNowPlayingFormatFor("custom_axe", CarAudioFormat.TIER_UHD, hasDrawable)
        assertTrue(underscorePlugin.showsSourceIcon)
        assertEquals("ic_car_fmt_custom_axe_uhd", underscorePlugin.largeIconName)
        assertEquals("ic_auto_source_custom_axe", underscorePlugin.smallIconName)

        val atmos = carNowPlayingFormatFor(null, CarAudioFormat.DOLBY_ATMOS, hasDrawable)
        assertTrue(atmos.isImmersive)
        assertFalse(atmos.showsSourceIcon)
        assertEquals("ic_car_fmt_quality_atmos", atmos.largeIconName)
        assertEquals("ic_car_spatial_audio_small", atmos.smallIconName)

        val none = carNowPlayingFormatFor("custom-axe", CarAudioFormat.NONE, hasDrawable)
        assertFalse(none.hasAttribution)
        assertFalse(none.showsSourceIcon)
        assertNull(none.largeIconName)
        assertNull(none.smallIconName)
    }

    @Test
    fun `car now playing format attribution equality compares immersive and icon names`() {
        val amazonInit = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.NONE, hasDrawable)
        val amazonUhd = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.TIER_UHD, hasDrawable)
        val amazonAtmos = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_ATMOS, hasDrawable)
        assertFalse(amazonInit.hasSameAttributionAs(amazonUhd))
        assertFalse(amazonUhd.hasSameAttributionAs(amazonAtmos))
        assertTrue(amazonInit.hasSameAttributionAs(carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_AUDIO, hasDrawable)))
    }

    @Test
    fun `effective format passes through only when player item matches active non external track`() {
        assertEquals(
            CarAudioFormat.DOLBY_ATMOS,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_ATMOS,
                currentTrackId = "track-1",
                playerMediaId = "track-1",
                isStartingPlay = false,
                hasPendingSourcePick = false,
                isExternalPlayback = false,
            ),
        )
        assertEquals(
            CarAudioFormat.NONE,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_ATMOS,
                currentTrackId = null,
                playerMediaId = "track-1",
                isStartingPlay = false,
                hasPendingSourcePick = false,
                isExternalPlayback = false,
            ),
        )
        assertEquals(
            CarAudioFormat.NONE,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_ATMOS,
                currentTrackId = "track-2",
                playerMediaId = "track-1",
                isStartingPlay = false,
                hasPendingSourcePick = false,
                isExternalPlayback = false,
            ),
        )
        assertEquals(
            CarAudioFormat.NONE,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_ATMOS,
                currentTrackId = "track-1",
                playerMediaId = "track-1",
                isStartingPlay = true,
                hasPendingSourcePick = false,
                isExternalPlayback = false,
            ),
        )
        assertEquals(
            CarAudioFormat.NONE,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_ATMOS,
                currentTrackId = "track-1",
                playerMediaId = "track-1",
                isStartingPlay = false,
                hasPendingSourcePick = true,
                isExternalPlayback = false,
            ),
        )
        assertEquals(
            CarAudioFormat.NONE,
            effectiveCarAudioFormat(
                playingFormat = CarAudioFormat.DOLBY_AUDIO,
                currentTrackId = "track-1",
                playerMediaId = "track-1",
                isStartingPlay = false,
                hasPendingSourcePick = false,
                isExternalPlayback = true,
            ),
        )
    }
}
