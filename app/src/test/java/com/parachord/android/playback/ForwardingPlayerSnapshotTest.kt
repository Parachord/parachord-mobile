package com.parachord.android.playback

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.parachord.shared.model.Track
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ForwardingPlayerSnapshotTest {

    private fun track(id: String) = Track(id = id, title = id, artist = "A", album = "B")

    @Test fun `getCurrentTimeline reflects last updateQueueSnapshot call`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(
            currentTrack = track("c1"),
            upNext = listOf(track("u1"), track("u2")),
        )
        val timeline = wrapper.currentTimeline
        assertEquals(3, timeline.windowCount)
        val window = Timeline.Window()
        timeline.getWindow(0, window)
        assertEquals("c1#0", window.uid)
        timeline.getWindow(1, window)
        assertEquals("u1#1", window.uid)
    }

    @Test fun `getCurrentMediaItemIndex is always 0 when current track present`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("current"), listOf(track("a"), track("b")))
        assertEquals(0, wrapper.currentMediaItemIndex)
    }

    @Test fun `hasNextMediaItem reflects upNext non-empty`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("c"), upNext = emptyList())
        assertEquals(false, wrapper.hasNextMediaItem())

        wrapper.updateQueueSnapshot(track("c"), upNext = listOf(track("u1")))
        assertEquals(true, wrapper.hasNextMediaItem())
    }

    @Test fun `hasPreviousMediaItem returns false in v1`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))
        assertEquals(false, wrapper.hasPreviousMediaItem())
    }

    @Test fun `seekTo with index larger than 0 routes to playFromQueue with offset`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1"), track("u2")))

        wrapper.seekTo(2, 0L)
        verify { controller.playFromQueue(1) }
    }

    @Test fun `seekTo with index 0 does not invoke playFromQueue`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))

        wrapper.seekTo(0, 5_000L)
        verify(exactly = 0) { controller.playFromQueue(any()) }
    }

    @Test fun `moveMediaItem subtracts 1 from indices when routing to controller`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1"), track("u2"), track("u3")))

        wrapper.moveMediaItem(/* fromIndex = */ 3, /* newIndex = */ 1)
        verify { controller.moveInQueue(2, 0) }
    }

    @Test fun `removeMediaItem subtracts 1 when routing to controller`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1"), track("u2")))

        wrapper.removeMediaItem(/* index = */ 2)
        verify { controller.removeFromQueue(1) }
    }

    @Test fun `updateQueueSnapshot fires onTimelineChanged on registered external listeners`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val timelineSlot = slot<Timeline>()
        val reasonSlot = slot<Int>()
        val listener = mockk<Player.Listener>(relaxed = true) {
            every { onTimelineChanged(capture(timelineSlot), capture(reasonSlot)) } returns Unit
        }
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))

        verify { listener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) }
        assertEquals(2, timelineSlot.captured.windowCount)
    }

    @Test fun `current track change fires onMediaItemTransition`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val itemSlot = slot<MediaItem?>()
        val listener = mockk<Player.Listener>(relaxed = true) {
            every { onMediaItemTransition(captureNullable(itemSlot), any()) } returns Unit
        }
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("first"), emptyList())
        wrapper.updateQueueSnapshot(track("second"), emptyList())

        verify(exactly = 2) { listener.onMediaItemTransition(any(), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
    }

    /**
     * Android Auto's now-playing card reads the session MediaMetadata, which
     * Media3 derives from Player.getMediaMetadata() — NOT getCurrentMediaItem().
     * Without overriding getMediaMetadata, the wrapper delegated to the ExoPlayer
     * (the silence/placeholder item), so the card showed the cold-start
     * placeholder (the playlist name) until the next track or app foreground
     * refreshed the delegate. getMediaMetadata must reflect the snapshot's
     * current track.
     */
    @Test fun `getMediaMetadata reflects current track from updateQueueSnapshot`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("Talkback"), emptyList())

        assertEquals("Talkback", wrapper.mediaMetadata.title)
    }

    /**
     * A current-track change must fire onMediaMetadataChanged so Media3 re-reads
     * getMediaMetadata() and pushes the new metadata to Auto. Firing only
     * onMediaItemTransition is insufficient — the session's PlayerInfo metadata
     * field updates on EVENT_MEDIA_METADATA_CHANGED.
     */
    @Test fun `current track change fires onMediaMetadataChanged`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("first"), emptyList())
        wrapper.updateQueueSnapshot(track("second"), emptyList())

        verify(exactly = 2) { listener.onMediaMetadataChanged(any()) }
    }

    /**
     * Artwork often lands after the track starts (PlaybackController's
     * enrichArtworkIfMissing updates currentTrack in place, same id). The card
     * only refreshes on onMediaMetadataChanged, so a metadata-only change must
     * fire it, or Auto shows the track with no cover until the next track (#448).
     */
    @Test fun `artwork arriving for the current track fires onMediaMetadataChanged`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), emptyList())
        wrapper.updateQueueSnapshot(track("c").copy(artworkUrl = "https://example.com/cover.jpg"), emptyList())

        verify(exactly = 1) { listener.onMediaItemTransition(any(), any()) }
        verify { listener.onMediaMetadataChanged(match { it.artworkUri?.toString() == "https://example.com/cover.jpg" }) }
    }

    /**
     * Spatial Audio formats (Dolby Atmos, MPEG-H) carry Now Playing format
     * attribution extras on the playing item only (never queued items), while
     * non-spatial Dolby Audio and stereo omit them; attribution transitions on
     * the same track still tell the session: Media3's MediaMetadata.equals
     * leaves extras out.
     */
    @Test fun `Spatial Audio labels the playing item for the car and clears for non-spatial formats`() {
        val pkg = "com.parachord.android.debug"
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(
            delegate,
            controller,
            PlaybackStateHolder(),
            packageName = pkg,
        )
        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))
        assertEquals(0L, wrapper.mediaMetadata.extras?.getLong(KEY_IMMERSIVE_AUDIO) ?: 0L)
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI))

        // Dolby Atmos: KEY_IMMERSIVE_AUDIO + Spatial Audio large & small icons.
        wrapper.updateQueueSnapshot(
            track("c"),
            listOf(track("u1")),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS,
        )
        assertEquals(1L, wrapper.mediaMetadata.extras?.getLong(KEY_IMMERSIVE_AUDIO))
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_quality_atmos",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )
        assertNull("only the playing item is labelled", wrapper.getMediaItemAt(1).mediaMetadata.extras)
        verify {
            listener.onMediaMetadataChanged(
                match {
                    it.extras?.getLong(KEY_IMMERSIVE_AUDIO) == 1L &&
                        it.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI) ==
                        "android.resource://$pkg/drawable/ic_car_fmt_quality_atmos"
                },
            )
        }

        // Dolby Audio (AC-3 / non-JOC E-AC-3): non-spatial, so clears KEY_IMMERSIVE_AUDIO and icons.
        wrapper.updateQueueSnapshot(
            track("c"),
            listOf(track("u1")),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_AUDIO,
        )
        assertEquals(
            "Dolby Audio must not set KEY_IMMERSIVE_AUDIO",
            false,
            wrapper.mediaMetadata.extras?.containsKey(KEY_IMMERSIVE_AUDIO) ?: false,
        )
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI))

        // Transitioning from DOLBY_AUDIO to NONE keeps identical (absent) attribution — no redundant callback.
        wrapper.updateQueueSnapshot(
            track("c"),
            listOf(track("u1")),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.NONE,
        )
        assertEquals(
            "the label stays absent",
            false,
            wrapper.mediaMetadata.extras?.containsKey(KEY_IMMERSIVE_AUDIO) ?: false,
        )
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
        assertNull(wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI))
        // 1 (initial track) + 2 (null-extras flush + Atmos) + 2 (null-extras flush + Dolby Audio clear).
        // NONE after DOLBY_AUDIO has identical attribution and emits no callback.
        verify(exactly = 5) { listener.onMediaMetadataChanged(any()) }
    }

    @Test fun `extras-only audio format transition propagates through real Media3 MediaSessionLegacyStub`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val pkg = ctx.packageName
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.canAdvertiseSession() } returns true
        every { delegate.applicationLooper } returns android.os.Looper.getMainLooper()
        every { delegate.playbackState } returns Player.STATE_IDLE
        every { delegate.currentAdGroupIndex } returns C.INDEX_UNSET
        every { delegate.currentAdIndexInAdGroup } returns C.INDEX_UNSET
        every { delegate.duration } returns C.TIME_UNSET
        every { delegate.contentDuration } returns C.TIME_UNSET
        every { delegate.currentLiveOffset } returns C.TIME_UNSET
        every { delegate.currentTimeline } returns Timeline.EMPTY
        every { delegate.availableCommands } returns Player.Commands.Builder().addAllCommands().build()
        every { delegate.isCommandAvailable(any()) } returns true
        every { delegate.playbackParameters } returns androidx.media3.common.PlaybackParameters.DEFAULT
        every { delegate.audioAttributes } returns androidx.media3.common.AudioAttributes.DEFAULT
        every { delegate.deviceInfo } returns androidx.media3.common.DeviceInfo.UNKNOWN
        every { delegate.videoSize } returns androidx.media3.common.VideoSize.UNKNOWN
        every { delegate.currentCues } returns androidx.media3.common.text.CueGroup.EMPTY_TIME_ZERO
        every { delegate.currentTracks } returns androidx.media3.common.Tracks.EMPTY
        every { delegate.mediaMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
        every { delegate.playlistMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
        every { delegate.trackSelectionParameters } returns androidx.media3.common.TrackSelectionParameters.DEFAULT_WITHOUT_CONTEXT

        val controller = mockk<PlaybackController>(relaxed = true)
        val hasDrawable: (String) -> Boolean = { name -> carFormatDrawableExists(ctx.resources, pkg, name) }
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(
            delegate,
            controller,
            PlaybackStateHolder(),
            packageName = pkg,
            hasFormatDrawable = hasDrawable,
        )
        val session = androidx.media3.session.MediaSession.Builder(ctx, wrapper)
            .setId("test-atmos-legacy-stub")
            .build()
        // Robolectric's ShadowMediaSession does not bridge android.media.session.MediaSession
        // metadata back to MediaController.getMetadata() (which MediaControllerCompat delegates
        // to on API 21+), so inspect the MediaMetadataCompat stored by MediaSessionLegacyStub
        // directly on MediaSessionCompat's MediaSessionImplApi21.mMetadata.
        fun publishedLegacyMetadata(): android.media.MediaMetadata? {
            val getCompat = androidx.media3.session.MediaSession::class.java
                .getDeclaredMethod("getSessionCompat")
                .apply { isAccessible = true }
            val compat = getCompat.invoke(session)
            val mImplField = compat.javaClass.getDeclaredField("mImpl").apply { isAccessible = true }
            val impl = mImplField.get(compat)!!
            // mMetadata lives on MediaSessionImplApi21 (superclass of Api28/Api29 impls).
            var cls: Class<*>? = impl.javaClass
            while (cls != null) {
                try {
                    val field = cls.getDeclaredField("mMetadata").apply { isAccessible = true }
                    val compatMeta = field.get(impl) ?: return null
                    val getFwk = compatMeta.javaClass.getMethod("getMediaMetadata")
                    return getFwk.invoke(compatMeta) as? android.media.MediaMetadata
                } catch (_: NoSuchFieldException) {
                    cls = cls.superclass
                }
            }
            return null
        }
        try {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val t = Track(id = "t1", title = "Spatial Song", artist = "Björk", album = "Vespertine", duration = 240_000L)

            // 1. Initial publish while audioFormat is NONE: `artistLink` already makes `extras` non-null.
            wrapper.updateQueueSnapshot(t, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.NONE)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val initialMeta = publishedLegacyMetadata()!!
            assertEquals("artist-named:Björk", initialMeta.getString(KEY_SUBTITLE_LINK_MEDIA_ID))
            assertEquals(0L, initialMeta.getLong(KEY_IMMERSIVE_AUDIO))
            assertNull(initialMeta.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))

            // 2. ExoPlayer selects E-AC-3 JOC: only `extras` changes (non-null -> non-null).
            // Media3's MediaSessionLegacyStub must still publish the updated platform MediaMetadata.
            wrapper.updateQueueSnapshot(t, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val atmosMeta = publishedLegacyMetadata()!!
            assertEquals(1L, atmosMeta.getLong(KEY_IMMERSIVE_AUDIO))
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_fmt_quality_atmos",
                atmosMeta.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
            )
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
                atmosMeta.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
            )
            assertEquals("artist-named:Björk", atmosMeta.getString(KEY_SUBTITLE_LINK_MEDIA_ID))

            // 3. Clearing attribution back to NONE (still same track, non-null extras with artistLink)
            // must also propagate and remove KEY_IMMERSIVE_AUDIO and icon URIs.
            wrapper.updateQueueSnapshot(t, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.NONE)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val clearedMeta = publishedLegacyMetadata()!!
            assertEquals(0L, clearedMeta.getLong(KEY_IMMERSIVE_AUDIO))
            assertNull(clearedMeta.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
            assertNull(clearedMeta.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI))
            assertEquals("artist-named:Björk", clearedMeta.getString(KEY_SUBTITLE_LINK_MEDIA_ID))

            // 4. Known ExoPlayer source (amazonmusic): transitions from NONE -> TIER_UHD -> DOLBY_ATMOS
            // keep subtitle trimmed to just the artist and update ContentFormatView icon URIs
            // through MediaSessionLegacyStub even though extras remain non-null throughout.
            val amazonTrack = Track(
                id = "t-amz",
                title = "Lossless Song",
                artist = "Björk",
                album = "Vespertine",
                duration = 240_000L,
                resolver = "amazonmusic",
            )
            wrapper.updateQueueSnapshot(amazonTrack, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.NONE)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val amzInitial = publishedLegacyMetadata()!!
            assertEquals(
                "android.resource://$pkg/drawable/ic_auto_source_amazonmusic",
                amzInitial.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
            )
            assertEquals(
                "android.resource://$pkg/drawable/ic_auto_source_amazonmusic",
                amzInitial.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
            )

            wrapper.updateQueueSnapshot(amazonTrack, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.TIER_UHD)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val amzUhd = publishedLegacyMetadata()!!
            assertEquals(0L, amzUhd.getLong(KEY_IMMERSIVE_AUDIO))
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_fmt_amazonmusic_uhd",
                amzUhd.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
            )
            assertEquals(
                "android.resource://$pkg/drawable/ic_auto_source_amazonmusic",
                amzUhd.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
            )

            wrapper.updateQueueSnapshot(amazonTrack, emptyList(), currentAudioFormat = com.parachord.shared.car.CarAudioFormat.DOLBY_ATMOS)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val amzAtmos = publishedLegacyMetadata()!!
            assertEquals(1L, amzAtmos.getLong(KEY_IMMERSIVE_AUDIO))
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_fmt_amazonmusic_atmos",
                amzAtmos.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
            )
            assertEquals(
                "android.resource://$pkg/drawable/ic_car_spatial_audio_small",
                amzAtmos.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
            )
        } finally {
            session.release()
        }
    }

    @Test fun `source-backed and fallback tracks set ContentFormatView icons and trim subtitle accordingly`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val pkg = ctx.packageName
        val hasDrawable: (String) -> Boolean = { name -> carFormatDrawableExists(ctx.resources, pkg, name) }
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(
            delegate,
            controller,
            PlaybackStateHolder(),
            packageName = pkg,
            hasFormatDrawable = hasDrawable,
        )

        // External source (Spotify): source glyph + trimmed subtitle ("Artist", no "Playing from Spotify").
        wrapper.updateQueueSnapshot(
            track("s").copy(artist = "The Strokes", resolver = "spotify"),
            emptyList(),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.NONE,
        )
        assertEquals("The Strokes", wrapper.mediaMetadata.subtitle)
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_spotify",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_spotify",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )

        // ExoPlayer source (Subsonic): composite quality lockups + trimmed subtitle.
        wrapper.updateQueueSnapshot(
            track("sub").copy(artist = "Boards of Canada", resolver = "subsonic"),
            emptyList(),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.TIER_SAVER,
        )
        assertEquals("Boards of Canada", wrapper.mediaMetadata.subtitle)
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_subsonic_ld",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_auto_source_subsonic",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )

        // Unknown custom resolver: keeps "Playing from <Source>" subtitle and uses quality-only fallback icon.
        wrapper.updateQueueSnapshot(
            track("cust").copy(artist = "Autechre", resolver = "CustomRadio"),
            emptyList(),
            currentAudioFormat = com.parachord.shared.car.CarAudioFormat.TIER_UHD,
        )
        assertEquals("Autechre · Playing from CustomRadio", wrapper.mediaMetadata.subtitle)
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_quality_uhd",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI),
        )
        assertEquals(
            "android.resource://$pkg/drawable/ic_car_fmt_small_uhd",
            wrapper.mediaMetadata.extras?.getString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI),
        )
    }

    /**
     * A track that couldn't start (#446: Spotify can't be opened from the
     * background) is reported as the player's error, so Android Auto shows the
     * message instead of spinning; clearing it restores the normal state.
     */
    @Test fun `syncErrorOverrides reports the error to Auto and clears it`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        every { delegate.playerError } returns null
        every { delegate.playbackState } returns Player.STATE_READY
        every { delegate.isPlaying } returns true
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        stateHolder.update { copy(currentTrack = track("c")) }
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.externalMode = true
        wrapper.updateQueueSnapshot(track("c"), emptyList())
        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        val err = androidx.media3.common.PlaybackException(
            "Open Spotify on your phone to play this",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_REMOTE_ERROR,
        )
        wrapper.syncErrorOverrides(playerError = err, setupError = null)
        assertEquals("Open Spotify on your phone to play this", wrapper.playerError?.message)
        assertEquals(Player.STATE_IDLE, wrapper.playbackState)
        assertFalse(wrapper.isPlaying)
        verify { listener.onPlayerError(match { it.message == "Open Spotify on your phone to play this" }) }

        wrapper.syncErrorOverrides(playerError = null, setupError = null)
        assertNull(wrapper.playerError)
        assertEquals(Player.STATE_READY, wrapper.playbackState)
        verify { listener.onPlayerErrorChanged(null) }
    }

    @Test fun `syncErrorOverrides forces IDLE and not playing on non-external setup error`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        every { delegate.playerError } returns null
        every { delegate.playbackState } returns Player.STATE_READY
        every { delegate.isPlaying } returns true
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.externalMode = false
        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        val authErr = androidx.media3.common.PlaybackException(
            "Sign in or add music in Settings",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED,
        )
        val staleErr = androidx.media3.common.PlaybackException(
            "No music in your library yet. Open Settings to sign in or add music.",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED,
        )
        wrapper.syncErrorOverrides(playerError = staleErr, setupError = null)
        assertEquals(Player.STATE_IDLE, wrapper.playbackState)
        assertFalse(wrapper.isPlaying)
        assertTrue(wrapper.isShowingSetupResolvedError(staleErr.message!!))

        // Switching straight to setup error emits once, never null in between.
        wrapper.syncErrorOverrides(playerError = null, setupError = authErr)
        assertEquals(authErr.message, wrapper.playerError?.message)
        verify(exactly = 0) { listener.onPlayerErrorChanged(null) }

        // Clearing both restores local player state.
        wrapper.syncErrorOverrides(playerError = null, setupError = null)
        assertNull(wrapper.playerError)
        assertEquals(Player.STATE_READY, wrapper.playbackState)
        assertTrue(wrapper.isPlaying)
    }

    @Test fun `an upNext-only change does not fire onMediaMetadataChanged`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), emptyList())
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))

        verify(exactly = 1) { listener.onMediaMetadataChanged(any()) }
    }

    /**
     * publishMetadataRefresh re-fires onMediaMetadataChanged without a track
     * change, so Auto re-reads getDuration() when external polling reports the
     * real duration ~1s after a track starts.
     */
    @Test fun `publishMetadataRefresh fires onMediaMetadataChanged for current track`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("Talkback"), emptyList())

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.publishMetadataRefresh()

        verify { listener.onMediaMetadataChanged(match { it.title == "Talkback" }) }
    }

    @Test fun `empty snapshot reports zero count and null current item`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(currentTrack = null, upNext = emptyList())
        assertEquals(0, wrapper.mediaItemCount)
        assertNull(wrapper.currentMediaItem)
        assertEquals(C.INDEX_UNSET, wrapper.currentMediaItemIndex)
    }

    @Test fun `null current with non-empty upNext emits empty timeline (Auto IPC crash regression)`() {
        // Regression test for the in-car dispatch crash:
        //   FATAL EXCEPTION: java.lang.IndexOutOfBoundsException: Index -1 out of bounds for length 2644
        //       at com.parachord.android.playback.QueueTimeline.getWindow(QueueTimeline.kt:65)
        //       at androidx.media3.session.PlayerInfo.getCurrentMediaItem(PlayerInfo.java:782)
        //
        // Race window when a browse-tree action dispatches: QueueManager.snapshot
        // emits with upNext populated before PlaybackStateHolder.currentTrack
        // lands (~30-100ms gap while the routed handler starts playback).
        // Without this guard, the snapshot would have items.size = 2644 but
        // currentMediaItemIndex = INDEX_UNSET. Media3 IPCs that inconsistent
        // state to Auto's controller, which then calls timeline.getWindow(-1)
        // and crashes the controller process.
        //
        // Invariant: items.isEmpty() iff currentTrack == null.
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(
            currentTrack = null,
            upNext = listOf(track("u1"), track("u2"), track("u3")),
        )

        // Without the fix: mediaItemCount = 3 + currentMediaItemIndex = -1 → crash.
        // With the fix: empty timeline, consistent state.
        assertEquals(0, wrapper.mediaItemCount)
        assertEquals(C.INDEX_UNSET, wrapper.currentMediaItemIndex)
        assertNull(wrapper.currentMediaItem)
        assertEquals(0, wrapper.currentTimeline.windowCount)
    }

    @Test fun `upNext becomes visible once currentTrack lands`() {
        // Continuation of the race-window scenario: first snapshot has
        // upNext but no current (gets suppressed), then a follow-up snapshot
        // with both current AND upNext should expose the full queue.
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        // First emission: upNext only — should be suppressed
        wrapper.updateQueueSnapshot(currentTrack = null, upNext = listOf(track("u1"), track("u2")))
        assertEquals(0, wrapper.mediaItemCount)

        // Second emission: current + upNext arrives — should be visible
        wrapper.updateQueueSnapshot(currentTrack = track("current"), upNext = listOf(track("u1"), track("u2")))
        assertEquals(3, wrapper.mediaItemCount)
        assertEquals(0, wrapper.currentMediaItemIndex)
        assertEquals("current", wrapper.currentMediaItem?.mediaId)
    }

    @Test fun `current to null transition fires onMediaItemTransition with null item`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), emptyList())  // current: c → c (was null)
        wrapper.updateQueueSnapshot(currentTrack = null, upNext = emptyList())  // current: c → null

        verify(exactly = 2) { listener.onMediaItemTransition(any(), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
    }

    @Test fun `getMediaItemAt returns the right item for valid index`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1"), track("u2")))
        assertEquals("c", wrapper.getMediaItemAt(0).mediaId)
        assertEquals("u1", wrapper.getMediaItemAt(1).mediaId)
        assertEquals("u2", wrapper.getMediaItemAt(2).mediaId)
    }

    @Test fun `addMediaItems is a no-op (snapshot unchanged)`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))
        val countBefore = wrapper.mediaItemCount

        wrapper.addMediaItems(0, listOf(track("new").toAutoMediaItem()))

        assertEquals(countBefore, wrapper.mediaItemCount)  // snapshot didn't change
    }

    @Test fun `addListener after updateQueueSnapshot does NOT replay last event`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))

        val lateListener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(lateListener)

        // No replay: lateListener has not seen the previous snapshot.
        verify(exactly = 0) { lateListener.onTimelineChanged(any(), any()) }
        verify(exactly = 0) { lateListener.onMediaItemTransition(any(), any()) }

        // Next snapshot does fire on the late listener.
        wrapper.updateQueueSnapshot(track("c2"), emptyList())
        verify(exactly = 1) { lateListener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) }
        verify(exactly = 1) { lateListener.onMediaItemTransition(any(), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
    }

    @Test fun `delegate isPlayingChanged is forwarded to external listeners`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val forwarderSlot = slot<Player.Listener>()
        every { delegate.addListener(capture(forwarderSlot)) } returns Unit
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val external = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(external)
        // Wrapper installed the internal forwarder on delegate. Simulate a
        // delegate-side state change.
        forwarderSlot.captured.onIsPlayingChanged(true)
        verify { external.onIsPlayingChanged(true) }
    }

    @Test fun `delegate timeline events are NOT forwarded to external listeners`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val forwarderSlot = slot<Player.Listener>()
        every { delegate.addListener(capture(forwarderSlot)) } returns Unit
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val external = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(external)
        // The wrapper installs an internal delegateForwarder on the delegate
        // (NOT the external listener itself). That forwarder re-emits a
        // curated subset of non-timeline events to externalListeners and
        // drops `onTimelineChanged` / `onMediaItemTransition` from the
        // delegate.
        //
        // This test pins THE bug fix: if a future change brings back the
        // "forward everything" behavior, the delegate's single-item
        // silence-loop timeline leaks into Auto and the Up Next list goes
        // empty after every track transition.
        val fakeTimeline = mockk<Timeline>(relaxed = true)
        val fakeItem = track("delegate-item").toAutoMediaItem()
        forwarderSlot.captured.onTimelineChanged(fakeTimeline, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
        forwarderSlot.captured.onMediaItemTransition(fakeItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        verify(exactly = 0) { external.onTimelineChanged(any(), any()) }
        verify(exactly = 0) { external.onMediaItemTransition(any(), any()) }
    }

    @Test fun `silence-loop timeline reload does not clobber synthetic queue snapshot`() {
        // Regression test for the queue-disappears-after-track-transition
        // bug: delegate fires onTimelineChanged when the underlying
        // ExoPlayer's silence-loop or single-track MediaItem is replaced,
        // and that event must NOT propagate to Auto. The wrapper's
        // synthetic timeline (built from the real QueueManager) must
        // remain the only timeline Auto sees.
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val forwarderSlot = slot<Player.Listener>()
        every { delegate.addListener(capture(forwarderSlot)) } returns Unit
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        // First register a no-op listener to trigger the delegateForwarder
        // install (otherwise forwarderSlot stays empty).
        wrapper.addListener(mockk(relaxed = true))
        // Build a 3-track synthetic queue.
        wrapper.updateQueueSnapshot(track("current"), listOf(track("u1"), track("u2")))
        assertEquals(3, wrapper.currentTimeline.windowCount)
        // Now register the listener we care about — AFTER the snapshot,
        // so its onTimelineChanged invocation count starts at 0 even
        // though synthetic events already fired for the first listener.
        val external = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(external)
        // Simulate a silence-loop reload firing from the delegate.
        // (Timeline argument identity is irrelevant — what matters is
        // whether any external listener sees the event AT ALL.)
        val silenceLoopTimeline = mockk<Timeline>(relaxed = true)
        forwarderSlot.captured.onTimelineChanged(
            silenceLoopTimeline,
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE,
        )
        // Synthetic queue must still be the wrapper's reported timeline.
        assertEquals(3, wrapper.currentTimeline.windowCount)
        // External listener must not have received the silence-loop event.
        // (any() to avoid Timeline.equals() pulling unmocked getWindowCount.)
        verify(exactly = 0) { external.onTimelineChanged(any(), any()) }
    }

    @Test fun `getMediaItemAt out of bounds throws`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.updateQueueSnapshot(track("c"), listOf(track("u1")))
        // Pin Media3-conformant behavior: out-of-bounds throws (matches Timeline.getWindow contract).
        try {
            wrapper.getMediaItemAt(2)
            org.junit.Assert.fail("expected IndexOutOfBoundsException")
        } catch (e: IndexOutOfBoundsException) {
            // expected
        }
    }

    @Test fun `external-mode duration is TIME_UNSET when stateHolder duration is zero`() {
        // Regression test for the 10:00 progress-bar leak (issue #111).
        // The silence WAV is exactly 10 minutes; if we fell through to
        // super.getDuration() during external mode while the real
        // duration hasn't been populated yet, Auto would display 600_000ms.
        // We return TIME_UNSET instead so Auto shows an indeterminate bar.
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        every { delegate.duration } returns 600_000L  // silence WAV
        every { delegate.contentDuration } returns 600_000L
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.externalMode = true

        // stateHolder.duration is 0 by default — real duration not yet known.
        assertEquals(C.TIME_UNSET, wrapper.duration)
        assertEquals(C.TIME_UNSET, wrapper.contentDuration)
    }

    @Test fun `external-mode duration reflects stateHolder when populated`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        every { delegate.duration } returns 600_000L
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)
        wrapper.externalMode = true

        stateHolder.update { copy(duration = 245_000L) }
        assertEquals(245_000L, wrapper.duration)
        assertEquals(245_000L, wrapper.contentDuration)
    }

    @Test fun `same current track does not re-fire onMediaItemTransition`() {
        val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { delegate.currentTimeline } returns Timeline.EMPTY
        val controller = mockk<PlaybackController>(relaxed = true)
        val stateHolder = PlaybackStateHolder()
        val wrapper = PlaybackService.ExternalPlaybackForwardingPlayer(delegate, controller, stateHolder)

        val listener = mockk<Player.Listener>(relaxed = true)
        wrapper.addListener(listener)

        wrapper.updateQueueSnapshot(track("c"), listOf(track("a")))
        wrapper.updateQueueSnapshot(track("c"), listOf(track("a"), track("b")))

        verify(exactly = 1) { listener.onMediaItemTransition(any(), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
    }
}
