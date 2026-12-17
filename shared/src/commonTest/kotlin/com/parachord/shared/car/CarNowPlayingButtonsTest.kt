package com.parachord.shared.car

import kotlin.test.Test
import kotlin.test.assertEquals

class CarNowPlayingButtonsTest {

    @Test
    fun `nothing playing shows no buttons`() {
        assertEquals(
            emptyList<CarNowPlayingButton>(),
            carNowPlayingButtons(loved = null, spinoffMode = false, spinoffAvailable = true),
        )
    }

    @Test
    fun `spinoff sits to the right of the heart`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.SPINOFF),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = true),
        )
        assertEquals(
            listOf(CarNowPlayingButton.UNLOVE, CarNowPlayingButton.SPINOFF),
            carNowPlayingButtons(loved = true, spinoffMode = false, spinoffAvailable = true),
        )
    }

    @Test
    fun `an unchecked track still offers spinoff — as the phone's button does`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.SPINOFF),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = null),
        )
    }

    @Test
    fun `no similar tracks hides the spinoff button`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = false),
        )
    }

    @Test
    fun `a running spinoff offers to end it whatever the availability`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.END_SPINOFF),
            carNowPlayingButtons(loved = false, spinoffMode = true, spinoffAvailable = false),
        )
    }

    @Test
    fun `a spinoff still building its pool already shows as running — issue 551`() {
        assertEquals(
            listOf(CarNowPlayingButton.UNLOVE, CarNowPlayingButton.END_SPINOFF),
            carNowPlayingButtons(loved = true, spinoffMode = false, spinoffAvailable = true, spinoffLoading = true),
        )
    }

    @Test
    fun `the source button shows only when another source can play`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.SPINOFF, CarNowPlayingButton.SOURCE),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = true, switchableSources = 2),
        )
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.SPINOFF),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = true, switchableSources = 1),
        )
        assertEquals(emptyList<CarNowPlayingButton>(), carNowPlayingButtons(loved = null, spinoffMode = false, spinoffAvailable = true, switchableSources = 3))
    }

    @Test
    fun `the source button steps to the next source and round again`() {
        val order = listOf("applemusic", "spotify", "subsonic")
        assertEquals("spotify", carNextSource(order, "applemusic"))
        assertEquals("subsonic", carNextSource(order, "spotify"))
        assertEquals("applemusic", carNextSource(order, "subsonic"))
        // A source that isn't playable any more moves to the first.
        assertEquals("applemusic", carNextSource(order, "localfiles"))
        assertEquals(null, carNextSource(listOf("spotify"), "spotify"))
        assertEquals(null, carNextSource(emptyList(), null))
    }

    @Test
    fun `the source line names the playing service`() {
        assertEquals("Playing from Apple Music", carSourceLabel("applemusic"))
        assertEquals(null, carSourceLabel(null))
        assertEquals(null, carSourceLabel(""))
    }

    @Test
    fun `shuffle sits after the heart and spinoff — lit while on — left out when it can't change`() {
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.SPINOFF, CarNowPlayingButton.SHUFFLE_ON),
            carNowPlayingButtons(loved = false, spinoffMode = false, spinoffAvailable = true, shuffle = true),
        )
        assertEquals(
            listOf(CarNowPlayingButton.UNLOVE, CarNowPlayingButton.SPINOFF, CarNowPlayingButton.SHUFFLE_OFF),
            carNowPlayingButtons(loved = true, spinoffMode = false, spinoffAvailable = true, shuffle = false),
        )
        assertEquals(
            listOf(CarNowPlayingButton.LOVE, CarNowPlayingButton.END_SPINOFF),
            carNowPlayingButtons(loved = false, spinoffMode = true, spinoffAvailable = true, shuffle = null),
        )
    }

    @Test
    fun `the subtitle carries where it plays from`() {
        assertEquals("22-20s · Playing from Spotify", carNowPlayingSubtitle("22-20s", "spotify"))
        assertEquals("22-20s", carNowPlayingSubtitle("22-20s", null))
        assertEquals("Playing from Spotify", carNowPlayingSubtitle("", "spotify"))
    }

    @Test
    fun `the subtitle omits playing from when the source icon is shown`() {
        assertEquals("22-20s", carNowPlayingSubtitle("22-20s", "spotify", sourceIconShown = true))
        assertEquals(null, carNowPlayingSubtitle("", "spotify", sourceIconShown = true))
        assertEquals(null, carNowPlayingSubtitle(null, "spotify", sourceIconShown = true))
        assertEquals("22-20s · Playing from Custom", carNowPlayingSubtitle("22-20s", "custom", sourceIconShown = false))
    }
}
