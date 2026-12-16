package com.parachord.shared.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackCacheTest {

    @Test
    fun defaultsAreDisabledAnd250Mb() {
        assertFalse(DEFAULT_EXOPLAYER_CACHE_ENABLED)
        assertEquals(PlaybackCacheLimitPreset.MB_250, PlaybackCacheLimitPreset.DEFAULT)
        assertEquals(250L * 1024L * 1024L, PlaybackCacheLimitPreset.DEFAULT.bytes)
        val settings = PlaybackCacheSettings()
        assertFalse(settings.enabled)
        assertEquals(250L * 1024L * 1024L, settings.maxBytes)
    }

    @Test
    fun presetNormalizationMapsMissingAndNearestValues() {
        assertEquals(PlaybackCacheLimitPreset.MB_250, PlaybackCacheLimitPreset.fromBytes(null))
        assertEquals(PlaybackCacheLimitPreset.MB_250, PlaybackCacheLimitPreset.fromBytes(0L))
        assertEquals(PlaybackCacheLimitPreset.MB_100, PlaybackCacheLimitPreset.fromBytes(100L * 1024L * 1024L))
        assertEquals(PlaybackCacheLimitPreset.GB_1, PlaybackCacheLimitPreset.fromBytes(1024L * 1024L * 1024L))
        assertEquals(PlaybackCacheLimitPreset.GB_2, PlaybackCacheLimitPreset.fromBytes(3L * 1024L * 1024L * 1024L))
    }

    @Test
    fun onlySubsonicAndAmazonAreSupportedResolvers() {
        assertTrue(PlaybackCacheRules.isResolverSupported("subsonic"))
        assertTrue(PlaybackCacheRules.isResolverSupported("Subsonic"))
        assertTrue(PlaybackCacheRules.isResolverSupported("amazonmusic"))
        assertTrue(PlaybackCacheRules.isResolverSupported("AmazonMusic"))

        assertFalse(PlaybackCacheRules.isResolverSupported(null))
        assertFalse(PlaybackCacheRules.isResolverSupported("spotify"))
        assertFalse(PlaybackCacheRules.isResolverSupported("applemusic"))
        assertFalse(PlaybackCacheRules.isResolverSupported("localfiles"))
        assertFalse(PlaybackCacheRules.isResolverSupported("direct"))
        assertFalse(PlaybackCacheRules.isResolverSupported("plex"))
    }

    @Test
    fun subsonicCacheKeyStripsSaltAndTokenAcrossPlays() {
        val play1 = "https://Music.Example.com:443/rest/stream.view?u=alice&t=aaaa1111&s=salt1&v=1.16.1&c=parachord&id=tr42&maxBitRate=0"
        val play2 = "https://music.example.com:443/rest/stream.view?u=alice&t=bbbb2222&s=salt2&v=1.16.1&c=parachord&id=tr42&maxBitRate=0"

        val key1 = PlaybackCacheRules.buildSubsonicCacheKey(play1, "tr42")
        val key2 = PlaybackCacheRules.buildSubsonicCacheKey(play2, "tr42")

        assertEquals(key1, key2)
        assertTrue(PlaybackCacheRules.isSupportedCacheKey(key1))
        assertFalse(key1.contains("salt1"))
        assertFalse(key1.contains("aaaa1111"))
        assertFalse(key1.contains("alice"))
        assertTrue(key1.contains("id=tr42"))
        assertTrue(key1.contains("maxBitRate=0"))

        val otherServer = PlaybackCacheRules.buildSubsonicCacheKey(
            "https://other.example.com/rest/stream.view?u=alice&t=ccc&s=ddd&id=tr42&maxBitRate=0",
            "tr42",
        )
        assertNotEquals(key1, otherServer)

        val otherBitrate = PlaybackCacheRules.buildSubsonicCacheKey(
            "https://music.example.com:443/rest/stream.view?u=alice&t=ccc&s=ddd&id=tr42&maxBitRate=320",
            "tr42",
        )
        assertNotEquals(key1, otherBitrate)
    }

    @Test
    fun amazonDashAndStreamKeysStripEphemeralSignatures() {
        val dash1 = "https://d123.cloudfront.net/audio/track1_flac.mp4?r=31a82e17-45f4-424b-9256-8d3e7069e40c&rs=NA&mt=US&ql=UHD_48&Expires=1700000000&Signature=abc&Key-Pair-Id=APK1"
        val dash2 = "https://d123.cloudfront.net/audio/track1_flac.mp4?r=98d1b557-f02d-4465-8d69-39c6a3a4360d&rs=NA&mt=US&ql=UHD_48&Expires=1700009999&Signature=xyz&Key-Pair-Id=APK2"
        val dashOtherVariant = "https://d123.cloudfront.net/audio/track1_opus.mp4?r=98d1b557-f02d-4465-8d69-39c6a3a4360d&rs=NA&mt=US&ql=SD_HIGH&Expires=1700009999&Signature=xyz&Key-Pair-Id=APK2"

        val k1 = PlaybackCacheRules.buildAmazonDashSegmentCacheKey(dash1)
        val k2 = PlaybackCacheRules.buildAmazonDashSegmentCacheKey(dash2)
        val kOther = PlaybackCacheRules.buildAmazonDashSegmentCacheKey(dashOtherVariant)

        assertEquals(k1, k2)
        assertNotEquals(k1, kOther)
        assertTrue(PlaybackCacheRules.isSupportedCacheKey(k1))
        assertFalse(k1.contains("Signature="))
        assertFalse(k1.contains("Expires="))
        assertFalse(k1.contains("31a82e17"))
        assertTrue(k1.contains("ql=UHD_48"))

        val stream1 = "https://s3.amazonaws.com/bucket/song.mp3?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=deadbeef"
        val stream2 = "https://s3.amazonaws.com/bucket/song.mp3?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=cafebabe"
        assertEquals(
            PlaybackCacheRules.buildAmazonStreamCacheKey(stream1),
            PlaybackCacheRules.buildAmazonStreamCacheKey(stream2),
        )
    }

    @Test
    fun unsupportedCacheKeysAreRejected() {
        assertFalse(PlaybackCacheRules.isSupportedCacheKey(null))
        assertFalse(PlaybackCacheRules.isSupportedCacheKey(""))
        assertFalse(PlaybackCacheRules.isSupportedCacheKey("https://example.com/song.mp3"))
        assertFalse(PlaybackCacheRules.isSupportedCacheKey("content://media/external/audio/media/1"))
    }

    @Test
    fun streamCacheKeyDispatchesByResolverAndStripsUserinfo() {
        val subUrl = "https://alice:supersecret@Music.Example.com/rest/stream.view?u=alice&t=tok&s=salt&id=tr9"
        val subKey = PlaybackCacheRules.buildStreamCacheKey("subsonic", subUrl, "tr9")
        assertEquals("pcache:subsonic:https://music.example.com/rest/stream.view?id=tr9", subKey)
        assertFalse(subKey!!.contains("supersecret"))
        assertFalse(subKey.contains("alice"))

        val amzUrl = "https://user:pass@d1.cloudfront.net/track.mp3?Signature=sig1&Expires=123"
        val amzKey = PlaybackCacheRules.buildStreamCacheKey("amazonmusic", amzUrl)
        assertEquals("pcache:amazonmusic:stream:https://d1.cloudfront.net/track.mp3", amzKey)
        assertFalse(amzKey!!.contains("pass"))

        assertNull(PlaybackCacheRules.buildStreamCacheKey("bandcamp", "https://t4.bcbits.com/stream/123"))
        assertNull(PlaybackCacheRules.buildStreamCacheKey(null, "https://example.com/a.mp3"))

        val sanitized = PlaybackCacheRules.sanitizeFallbackKey(subUrl)
        assertEquals("https://music.example.com/rest/stream.view?id=tr9", sanitized)
    }

    @Test
    fun copyAndByteFormattingMatchDesignRules() {
        assertFalse(PlaybackCacheCopy.DESCRIPTION.contains("resolver", ignoreCase = true))
        assertTrue(PlaybackCacheCopy.DESCRIPTION.contains("Subsonic"))
        assertTrue(PlaybackCacheCopy.DESCRIPTION.contains("Amazon Music"))

        assertEquals("0 MB", PlaybackCacheCopy.formatBytes(0L))
        assertEquals("512 KB", PlaybackCacheCopy.formatBytes(512L * 1024L))
        assertEquals("125 MB", PlaybackCacheCopy.formatBytes(125L * 1024L * 1024L))
        assertEquals("1.5 GB", PlaybackCacheCopy.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("0 MB of 250 MB", PlaybackCacheCopy.usageSummary(0L, PlaybackCacheLimitPreset.MB_250.bytes))
    }
}
