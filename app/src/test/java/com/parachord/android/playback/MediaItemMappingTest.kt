package com.parachord.android.playback

import android.app.Application
import androidx.media3.common.MediaMetadata
import com.parachord.shared.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MediaItemMappingTest {

    @Test fun `toAutoMediaItem populates metadata fields`() {
        val track = Track(
            id = "track-1",
            title = "Title",
            artist = "Artist",
            album = "Album",
            artworkUrl = "https://example.com/art.jpg",
            sourceUrl = "https://example.com/audio.mp3",
        )
        val item = track.toAutoMediaItem()
        assertEquals("track-1", item.mediaId)
        assertEquals("Title", item.mediaMetadata.title)
        assertEquals("Artist", item.mediaMetadata.artist)
        assertEquals("Album", item.mediaMetadata.albumTitle)
        assertEquals(MediaMetadata.MEDIA_TYPE_MUSIC, item.mediaMetadata.mediaType)
        assertEquals(true, item.mediaMetadata.isPlayable)
        assertEquals(false, item.mediaMetadata.isBrowsable)
        assertEquals("https://example.com/art.jpg", item.mediaMetadata.artworkUri.toString())
    }

    @Test fun `toAutoMediaItem omits artwork when null`() {
        val track = Track(id = "t", title = "T", artist = "A", album = "B", artworkUrl = null)
        val item = track.toAutoMediaItem()
        assertNull(item.mediaMetadata.artworkUri)
    }

    @Test fun `toAutoMediaItem maps artwork URL through custom mapper`() {
        val track = Track(
            id = "t",
            title = "T",
            artist = "A",
            album = "B",
            artworkUrl = "https://example.com/art.jpg",
        )
        val item = track.toAutoMediaItem(
            artworkUriMapper = { url -> MediaArtworkProvider.uriFor("com.parachord.android", url) },
        )
        val expected = MediaArtworkProvider.uriFor("com.parachord.android", "https://example.com/art.jpg")
        assertEquals(expected, item.mediaMetadata.artworkUri)
        assertEquals("content", item.mediaMetadata.artworkUri?.scheme)
    }

    @Test fun `toAutoMediaItem sets immersive flag and Spatial Audio icon URIs for Dolby Atmos`() {
        val pkg = "com.parachord.android.debug"
        val track = Track(id = "t", title = "T", artist = "A", album = "B")
        val item = track.toAutoMediaItem(
            audioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
            packageName = pkg,
        )
        val extras = item.mediaMetadata.extras!!
        assertEquals(1L, extras.getLong(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_quality_atmos",
            extras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
            extras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )
    }

    @Test fun `toAutoMediaItem sets no format extras for non-spatial Dolby Audio`() {
        val pkg = "com.parachord.android.debug"
        val track = Track(id = "t", title = "T", artist = "A", album = "B")
        val item = track.toAutoMediaItem(
            audioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_AUDIO,
            packageName = pkg,
        )
        assertNull(item.mediaMetadata.extras)
    }

    @Test fun `toAutoMediaItem sets immersive flag and Spatial Audio icons for non-Dolby immersive`() {
        val pkg = "com.parachord.android.debug"
        val track = Track(id = "t", title = "T", artist = "A", album = "B")
        val item = track.toAutoMediaItem(
            audioFormat = com.parachord.shared.car.CarAudioFormat.IMMERSIVE_OTHER,
            packageName = pkg,
        )
        val extras = item.mediaMetadata.extras!!
        assertEquals(1L, extras.getLong(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_quality_spatial",
            extras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
            extras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )
    }

    @Test fun `toAutoMediaItem sets no format extras for NONE`() {
        val track = Track(id = "t", title = "T", artist = "A", album = "B")
        val item = track.toAutoMediaItem(audioFormat = com.parachord.shared.car.CarAudioFormat.NONE)
        assertNull(item.mediaMetadata.extras)
    }

    @Test fun `toAutoMediaItem sets quality icons without immersive flag for PlaybackQualityTier levels`() {
        val pkg = "com.parachord.android.debug"
        val track = Track(id = "t", title = "T", artist = "A", album = "B")
        for ((fmt, quality, expectedSmall) in listOf(
            Triple(com.parachord.shared.car.CarAudioFormat.TIER_UHD, "uhd", "android.resource://$pkg/drawable/ic_car_fmt_small_uhd"),
            Triple(com.parachord.shared.car.CarAudioFormat.TIER_HD, "hd", "android.resource://$pkg/drawable/ic_car_fmt_small_hd"),
            Triple(com.parachord.shared.car.CarAudioFormat.TIER_STANDARD, "sd", "android.resource://$pkg/drawable/ic_car_fmt_small_sd"),
            Triple(com.parachord.shared.car.CarAudioFormat.TIER_SAVER, "ld", "android.resource://$pkg/drawable/ic_car_fmt_small_ld"),
        )) {
            val item = track.toAutoMediaItem(audioFormat = fmt, packageName = pkg)
            val extras = item.mediaMetadata.extras!!
            assertEquals(false, extras.containsKey(KEY_IMMERSIVE_AUDIO))
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_fmt_quality_$quality",
                extras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
            )
            assertEquals(
                expectedSmall,
                extras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
            )
        }
    }

    @Test fun `toAutoMediaItem maps composite source and quality format extras via dynamic resource lookup`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val pkg = ctx.packageName
        val hasDrawable: (String) -> Boolean = { name -> carFormatDrawableExists(ctx.resources, pkg, name) }
        val track = Track(id = "t", title = "T", artist = "A", album = "B")

        val amazonUhd = track.toAutoMediaItem(
            carFormat = com.parachord.shared.car.carNowPlayingFormatFor(
                "amazonmusic",
                com.parachord.shared.car.CarAudioFormat.TIER_UHD,
                hasDrawable,
            ),
            packageName = pkg,
            hasFormatDrawable = hasDrawable,
        )
        val uhdExtras = amazonUhd.mediaMetadata.extras!!
        assertEquals(false, uhdExtras.containsKey(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_amazonmusic_uhd",
            uhdExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_amazonmusic",
            uhdExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )

        val amazonAtmos = track.toAutoMediaItem(
            carFormat = com.parachord.shared.car.carNowPlayingFormatFor(
                "amazonmusic",
                com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
                hasDrawable,
            ),
            packageName = pkg,
            hasFormatDrawable = hasDrawable,
        )
        val atmosExtras = amazonAtmos.mediaMetadata.extras!!
        assertEquals(1L, atmosExtras.getLong(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_amazonmusic_atmos",
            atmosExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
            atmosExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )

        val spotify = track.toAutoMediaItem(
            carFormat = com.parachord.shared.car.carNowPlayingFormatFor(
                "spotify",
                com.parachord.shared.car.CarAudioFormat.NONE,
                hasDrawable,
            ),
            packageName = pkg,
            hasFormatDrawable = hasDrawable,
        )
        val spotifyExtras = spotify.mediaMetadata.extras!!
        assertEquals(false, spotifyExtras.containsKey(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_spotify",
            spotifyExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_spotify",
            spotifyExtras.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )
    }

    @Test fun `all car format and source vector drawables resolve and inflate cleanly`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val drawableNames = com.parachord.android.R.drawable::class.java.fields
            .map { it.name }
            .filter {
                it.startsWith("ic_car_spatial_audio_") ||
                    it.startsWith("ic_car_fmt_") ||
                    it.startsWith("ic_auto_source_")
            }
        org.junit.Assert.assertTrue("Expected generated ic_car_fmt_* drawables", drawableNames.any { it.startsWith("ic_car_fmt_") })
        for (name in drawableNames) {
            org.junit.Assert.assertTrue(
                "carFormatDrawableExists returned false for $name",
                carFormatDrawableExists(ctx.resources, ctx.packageName, name),
            )
            val resId = ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
            org.junit.Assert.assertTrue("Zero resId for $name", resId != 0)
            org.junit.Assert.assertNotNull("Failed to inflate drawable $name", ctx.getDrawable(resId))
        }
    }

    @Test fun `browse rows carry no format attribution extras`() {
        val row = com.parachord.shared.car.CarItem(
            id = "track:1",
            title = "Song",
            subtitle = "Artist",
            artworkUrl = null,
            album = "Album",
            isBrowsable = false,
            isPlayable = true,
            kind = com.parachord.shared.car.CarItemKind.TRACK,
        )
        val extras = carItemMediaItem(row, "com.parachord.android.debug") { null }.mediaMetadata.extras
        assertEquals(false, extras?.containsKey(KEY_IMMERSIVE_AUDIO) ?: false)
        assertEquals(false, extras?.containsKey(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI) ?: false)
        assertEquals(false, extras?.containsKey(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI) ?: false)
        assertEquals(
            false,
            extras?.containsKey("androidx.car.app.mediaextensions.KEY_TINTABLE_INDICATOR_ICON_URI_LIST") ?: false,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarRowMetadataTest {
    private fun friendRow() = com.parachord.shared.car.CarItem(
        id = "friend:adam", title = "Adam Reyer", subtitle = "Last.fm",
        artworkUrl = "https://lastfm-img.freetls.fastly.net/i/u/300x300/a.png",
        album = null, isBrowsable = true, isPlayable = false,
        kind = com.parachord.shared.car.CarItemKind.FOLDER,
    )

    // Media3 builds the legacy description Android Auto draws from title, artist, album… and
    // reads `subtitle` only with a display title, so a row's second line has to be the artist.
    @Test fun `a Friends row carries its service line as the artist the car draws`() {
        val md = MediaMetadata.Builder().setCarRowText(friendRow()).build()
        assertEquals("Adam Reyer", md.title)
        assertEquals("Last.fm", md.subtitle)
        assertEquals("Last.fm", md.artist)
    }

    @Test fun `a row with no second line sets no artist`() {
        val md = MediaMetadata.Builder().setCarRowText(friendRow().copy(subtitle = null)).build()
        assertNull(md.artist)
    }

    @Test fun `a folder row shows its own picture`() {
        org.junit.Assert.assertTrue(com.parachord.shared.car.carRowShowsOwnArtwork(com.parachord.shared.car.CarItemKind.FOLDER))
        org.junit.Assert.assertTrue(com.parachord.shared.car.carRowShowsOwnArtwork(com.parachord.shared.car.CarItemKind.ARTIST))
    }
}

/** The Friends folder's rows, from the shared tree through the service's real mapping. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarFriendsMediaItemTest {
    private val pkg = "com.parachord.android.debug"
    private val avatar = "https://lastfm-img.freetls.fastly.net/i/u/300x300/adam.png"

    private fun browse() = com.parachord.shared.car.CarBrowse(
        object : com.parachord.shared.car.CarLibrarySource {
            override suspend fun playlists() = emptyList<com.parachord.shared.model.Playlist>()
            override suspend fun playlist(id: String): com.parachord.shared.model.Playlist? = null
            override suspend fun playlistTracks(playlistId: String) = emptyList<com.parachord.shared.model.PlaylistTrack>()
            override suspend fun collectionTracks() = emptyList<Track>()
            override suspend fun songs() = emptyList<Track>()
            override suspend fun collectionRadioTracks() = emptyList<Track>()
            override fun toTrack(row: com.parachord.shared.model.PlaylistTrack) = Track(id = "x", title = "", artist = "")
        },
        friends = {
            listOf(
                com.parachord.shared.model.Friend(
                    id = "adam", username = "adamreyer", service = "lastfm", displayName = "Adam Reyer",
                    addedAt = 0, avatarUrl = avatar,
                    cachedTrackTimestamp = System.currentTimeMillis() / 1000 - 3_600,
                ),
            )
        },
    )

    @Test fun `a Friends row reaches the car with its service line and avatar`() {
        val row = kotlinx.coroutines.runBlocking { browse().children(com.parachord.shared.car.CarIds.FRIENDS) }.single()
        val md = carItemMediaItem(row, pkg) { MediaArtworkProvider.uriFor(pkg, it) }.mediaMetadata
        assertEquals("Adam Reyer", md.title)
        assertEquals("Last.fm", md.artist)
        val placeholder = MediaArtworkProvider.uriFor(pkg, MediaArtworkProvider.placeholderUrl("ic_car_art_artist"))
        org.junit.Assert.assertNotNull(md.artworkUri)
        assertEquals(MediaArtworkProvider.uriFor(pkg, avatar), md.artworkUri)
        org.junit.Assert.assertNotEquals(placeholder, md.artworkUri)
    }

    @Test fun `a Friends row with no avatar gets the artist placeholder`() {
        val row = kotlinx.coroutines.runBlocking { browse().children(com.parachord.shared.car.CarIds.FRIENDS) }.single()
            .copy(artworkUrl = null)
        val md = carItemMediaItem(row, pkg) { MediaArtworkProvider.uriFor(pkg, it) }.mediaMetadata
        assertEquals(MediaArtworkProvider.uriFor(pkg, MediaArtworkProvider.placeholderUrl("ic_car_art_artist")), md.artworkUri)
    }
}
