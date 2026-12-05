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
    fun `stereo lossless and unknown formats classify as none`() {
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("flac", "audio/flac"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("opus", "audio/opus"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("mp4a.40.2", "audio/mp4a-latm"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, "audio/mpeg"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, "audio/raw"))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor(null, null))
        assertEquals(CarAudioFormat.NONE, carAudioFormatFor("", ""))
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
