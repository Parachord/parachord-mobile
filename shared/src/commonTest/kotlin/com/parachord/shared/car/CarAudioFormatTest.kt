package com.parachord.shared.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarAudioFormatTest {

    @Test
    fun `dolby atmos carries immersive flag and spatial audio icons`() {
        val f = CarAudioFormat.DOLBY_ATMOS
        assertTrue(f.isImmersive)
        assertTrue(f.hasAttribution)
        assertEquals("ic_car_spatial_audio_large", f.largeIconName)
        assertEquals("ic_car_spatial_audio_small", f.smallIconName)
    }

    @Test
    fun `dolby audio carries neither immersive flag nor icons`() {
        val f = CarAudioFormat.DOLBY_AUDIO
        assertFalse(f.isImmersive)
        assertFalse(f.hasAttribution)
        assertNull(f.largeIconName)
        assertNull(f.smallIconName)
    }

    @Test
    fun `non dolby immersive sets immersive flag and spatial audio icons`() {
        val f = CarAudioFormat.IMMERSIVE_OTHER
        assertTrue(f.isImmersive)
        assertTrue(f.hasAttribution)
        assertEquals("ic_car_spatial_audio_large", f.largeIconName)
        assertEquals("ic_car_spatial_audio_small", f.smallIconName)
    }

    @Test
    fun `hd sd and ld carry quality icons without immersive flag`() {
        assertFalse(CarAudioFormat.HD.isImmersive)
        assertTrue(CarAudioFormat.HD.hasAttribution)
        assertEquals("ic_car_fmt_quality_hd", CarAudioFormat.HD.largeIconName)
        assertEquals("ic_car_fmt_small_hd", CarAudioFormat.HD.smallIconName)

        assertFalse(CarAudioFormat.SD.isImmersive)
        assertTrue(CarAudioFormat.SD.hasAttribution)
        assertEquals("ic_car_fmt_quality_sd", CarAudioFormat.SD.largeIconName)
        assertEquals("ic_car_fmt_small_sd", CarAudioFormat.SD.smallIconName)

        assertFalse(CarAudioFormat.LD.isImmersive)
        assertTrue(CarAudioFormat.LD.hasAttribution)
        assertEquals("ic_car_fmt_quality_ld", CarAudioFormat.LD.largeIconName)
        assertEquals("ic_car_fmt_small_ld", CarAudioFormat.LD.smallIconName)
    }

    @Test
    fun `none carries no attribution`() {
        val f = CarAudioFormat.NONE
        assertFalse(f.isImmersive)
        assertFalse(f.hasAttribution)
        assertNull(f.largeIconName)
        assertNull(f.smallIconName)
    }

    @Test
    fun `attribution equality groups spatial formats together and non spatial formats together`() {
        assertTrue(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.IMMERSIVE_OTHER))
        assertTrue(CarAudioFormat.DOLBY_AUDIO.hasSameAttributionAs(CarAudioFormat.NONE))
        assertFalse(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.DOLBY_AUDIO))
        assertFalse(CarAudioFormat.DOLBY_ATMOS.hasSameAttributionAs(CarAudioFormat.NONE))
        assertFalse(CarAudioFormat.HD.hasSameAttributionAs(CarAudioFormat.SD))
        assertFalse(CarAudioFormat.SD.hasSameAttributionAs(CarAudioFormat.LD))
        assertFalse(CarAudioFormat.HD.hasSameAttributionAs(CarAudioFormat.NONE))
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
    fun `lossless formats classify as hd`() {
        assertEquals(CarAudioFormat.HD, carAudioFormatFor("flac", "audio/flac"))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor("alac", "audio/alac"))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor(null, "audio/raw"))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor(null, "audio/wav"))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor("pcm_s16le", null))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor(null, "audio/dsf"))
        assertEquals(CarAudioFormat.HD, carAudioFormatFor("mlp", "audio/true-hd"))
    }

    @Test
    fun `lossy formats classify as sd or ld by bitrate`() {
        assertEquals(CarAudioFormat.SD, carAudioFormatFor("opus", "audio/opus"))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm"))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor(null, "audio/mpeg"))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor("vorbis", "audio/vorbis", bitrate = 320_000))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm", bitrate = 160_000))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor(null, "audio/mpeg", bitrate = 0))
        assertEquals(CarAudioFormat.SD, carAudioFormatFor(null, "audio/mpeg", bitrate = -1))
        assertEquals(CarAudioFormat.LD, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm", bitrate = 159_999))
        assertEquals(CarAudioFormat.LD, carAudioFormatFor(null, "audio/mpeg", bitrate = 128_000))
        assertEquals(CarAudioFormat.LD, carAudioFormatFor("opus", "audio/opus", bitrate = 96_000))
    }

    @Test
    fun `unknown and empty formats classify as none`() {
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, null))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("", ""))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("avc1.640028", "video/mp4"))
    }

    @Test
    fun `exoplayer sources with detected quality show composite icon and trim subtitle`() {
        val atmos = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_ATMOS)
        assertTrue(atmos.isImmersive)
        assertTrue(atmos.showsSourceIcon)
        assertEquals("ic_car_fmt_amazonmusic_atmos", atmos.largeIconName)
        assertEquals("ic_car_spatial_audio_small", atmos.smallIconName)

        val spatial = carNowPlayingFormatFor("localfiles", CarAudioFormat.IMMERSIVE_OTHER)
        assertTrue(spatial.isImmersive)
        assertTrue(spatial.showsSourceIcon)
        assertEquals("ic_car_fmt_localfiles_spatial", spatial.largeIconName)
        assertEquals("ic_car_spatial_audio_small", spatial.smallIconName)

        val hd = carNowPlayingFormatFor("subsonic", CarAudioFormat.HD)
        assertFalse(hd.isImmersive)
        assertTrue(hd.showsSourceIcon)
        assertEquals("ic_car_fmt_subsonic_hd", hd.largeIconName)
        assertEquals("ic_auto_source_subsonic", hd.smallIconName)

        val sd = carNowPlayingFormatFor("plex", CarAudioFormat.SD)
        assertEquals("ic_car_fmt_plex_sd", sd.largeIconName)
        assertEquals("ic_auto_source_plex", sd.smallIconName)

        val ld = carNowPlayingFormatFor("subsonic", CarAudioFormat.LD)
        assertEquals("ic_car_fmt_subsonic_ld", ld.largeIconName)
        assertEquals("ic_auto_source_subsonic", ld.smallIconName)

        val initial = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.NONE)
        assertFalse(initial.isImmersive)
        assertTrue(initial.showsSourceIcon)
        assertEquals("ic_car_fmt_amazonmusic", initial.largeIconName)
        assertEquals("ic_auto_source_amazonmusic", initial.smallIconName)

        val dolbyAudio = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_AUDIO)
        assertFalse(dolbyAudio.isImmersive)
        assertTrue(dolbyAudio.showsSourceIcon)
        assertEquals("ic_car_fmt_amazonmusic", dolbyAudio.largeIconName)
        assertEquals("ic_auto_source_amazonmusic", dolbyAudio.smallIconName)
    }

    @Test
    fun `external sources show service icon without quality badge and trim subtitle`() {
        for (src in listOf("spotify", "applemusic", "soundcloud", "bandcamp", "youtube")) {
            val fmt = carNowPlayingFormatFor(src, CarAudioFormat.NONE)
            assertFalse(fmt.isImmersive)
            assertTrue(fmt.showsSourceIcon)
            assertTrue(fmt.hasAttribution)
            assertEquals("ic_car_fmt_$src", fmt.largeIconName)
            assertEquals("ic_auto_source_$src", fmt.smallIconName)

            val evenIfQualityPassed = carNowPlayingFormatFor(src, CarAudioFormat.HD)
            assertEquals("ic_car_fmt_$src", evenIfQualityPassed.largeIconName)
            assertEquals("ic_auto_source_$src", evenIfQualityPassed.smallIconName)
        }
    }

    @Test
    fun `unknown or null resolvers fall back to quality icon and keep source subtitle`() {
        val hd = carNowPlayingFormatFor("custom-axe", CarAudioFormat.HD)
        assertFalse(hd.isImmersive)
        assertFalse(hd.showsSourceIcon)
        assertTrue(hd.hasAttribution)
        assertEquals("ic_car_fmt_quality_hd", hd.largeIconName)
        assertEquals("ic_car_fmt_small_hd", hd.smallIconName)

        val atmos = carNowPlayingFormatFor(null, CarAudioFormat.DOLBY_ATMOS)
        assertTrue(atmos.isImmersive)
        assertFalse(atmos.showsSourceIcon)
        assertEquals("ic_car_spatial_audio_large", atmos.largeIconName)
        assertEquals("ic_car_spatial_audio_small", atmos.smallIconName)

        val none = carNowPlayingFormatFor("custom-axe", CarAudioFormat.NONE)
        assertFalse(none.hasAttribution)
        assertFalse(none.showsSourceIcon)
        assertNull(none.largeIconName)
        assertNull(none.smallIconName)
    }

    @Test
    fun `car now playing format attribution equality compares immersive and icon names`() {
        val amazonInit = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.NONE)
        val amazonHd = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.HD)
        val amazonAtmos = carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_ATMOS)
        assertFalse(amazonInit.hasSameAttributionAs(amazonHd))
        assertFalse(amazonHd.hasSameAttributionAs(amazonAtmos))
        assertTrue(amazonInit.hasSameAttributionAs(carNowPlayingFormatFor("amazonmusic", CarAudioFormat.DOLBY_AUDIO)))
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
