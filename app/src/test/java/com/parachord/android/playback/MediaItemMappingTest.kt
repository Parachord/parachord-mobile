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
        org.junit.Assert.assertTrue(carRowShowsOwnArtwork(com.parachord.shared.car.CarItemKind.FOLDER))
        org.junit.Assert.assertTrue(carRowShowsOwnArtwork(com.parachord.shared.car.CarItemKind.ARTIST))
    }
}
