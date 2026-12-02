package com.parachord.android.playback

import com.parachord.shared.car.CarItemLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The browse content-style hints are the only thing that makes For You, Albums
 * and Artists grids on AAOS's Media Center, and the *playable* hint is the one a
 * folder of playable cards is drawn from — setting only the browsable hint left
 * For You a list with thumbnails (found on the emulator, then fixed).
 */
class CarLayoutExtrasTest {

    private fun hints(layout: CarItemLayout): Map<String, Int> = carLayoutHints(layout)

    @Test
    fun `a list folder carries no hints`() {
        assertTrue(hints(CarItemLayout.LIST).isEmpty())
    }

    @Test
    fun `a grid folder sets both the browsable and playable hint`() {
        val h = hints(CarItemLayout.GRID)
        assertEquals(2, h["android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"])
        assertEquals(2, h["android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"])
    }

    @Test
    fun `an icon grid sets the category grid value on both`() {
        val h = hints(CarItemLayout.ICON_GRID)
        assertEquals(4, h["android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"])
        assertEquals(4, h["android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"])
    }

    @Test
    fun `an item carries its section title and its own style`() {
        val h = carItemHints("Albums", CarItemLayout.GRID)
        assertEquals("Albums", h["android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"])
        assertEquals(2, h["android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT"])
        assertEquals(1, carItemHints(null, CarItemLayout.LIST)["android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT"])
    }

    @Test
    fun `an item with neither carries no per-item hints`() {
        assertTrue(carItemHints(null, null).isEmpty())
        assertTrue(carItemHints("  ", null).isEmpty())
    }
}
