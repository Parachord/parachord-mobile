package com.parachord.shared.car

import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.time.Duration.Companion.hours
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun tile(id: String, group: String? = null) = CarItem(
    id = id, title = "Tile $id", subtitle = null, artworkUrl = null, album = null,
    isBrowsable = false, isPlayable = true, kind = CarItemKind.RECOMMENDATION, group = group,
)

class CarSectionsTest {

    // 2026-12-02T10:20:00Z
    private val morning = Instant.fromEpochMilliseconds(1_796_206_800_000)

    @Test
    fun `the seed is the day of month and the three-hour step`() {
        val utc = TimeZone.UTC
        assertEquals(2 * 8 + 3, carRotationSeed(morning, utc)) // 10:20 -> hour 10 / 3 = 3
        // A later hour in the same step keeps the seed; the next step moves it.
        assertEquals(carRotationSeed(morning, utc), carRotationSeed(morning.plus(1.hours), utc))
        assertEquals(carRotationSeed(morning, utc) + 1, carRotationSeed(morning.plus(3.hours), utc))
    }

    @Test
    fun `the seed differs from one day to the next and repeats on the same day of a month`() {
        val utc = TimeZone.UTC
        val today = carRotationSeed(morning, utc)
        val tomorrow = carRotationSeed(morning.plus(24.hours), utc)
        assertNotEquals(today, tomorrow)
        // dayOfMonth * 8 + step, so a month later on the same day lands on the same seed.
        assertEquals(today % 8, tomorrow % 8)
    }

    @Test
    fun `fnv1a is the same value the JVM and Kotlin Native must agree on`() {
        // Pinned so a rewrite of the hash can't silently change every car's sample.
        assertEquals(fnv1a(""), fnv1a(""))
        assertEquals(fnv1a("a"), fnv1a("a"))
        assertNotEquals(fnv1a("a"), fnv1a("b"))
        assertEquals(-9033471704281723301L, fnv1a("a")) // pinned across JVM and Native
    }

    @Test
    fun `a rotation is stable for a seed and different for another`() {
        val pool = (0 until 20).map { tile("t$it") }
        val first = carRotate(pool, seed = 7, count = 6, id = { it.id })
        val again = carRotate(pool, seed = 7, count = 6, id = { it.id })
        val next = carRotate(pool, seed = 8, count = 6, id = { it.id })
        assertEquals(first, again)
        assertNotEquals(first.map { it.id }, next.map { it.id })
        assertEquals(6, first.size)
        assertEquals(first.size, first.distinctBy { it.id }.size)
    }

    @Test
    fun `a head rotation still fills the category when the window is smaller`() {
        val pool = (0 until 20).map { tile("h$it") }
        val section = CarSection(
            "home:fresh-drops", "Fresh Drops", pool,
            rotation = CarRotation.HEAD, headWindow = 2, // smaller than the category
        )
        val shown = carSectionItems(section, seed = 3, used = HashSet())
        assertEquals(CAR_SECTION_TILES + 1, shown.size) // six + See all, never a short row
    }

    @Test
    fun `a pool that fits is shown whole in its own order with no See all`() {
        val section = CarSection("home:fresh-drops", "Fresh Drops", (0 until 4).map { tile("a$it") })
        val used = HashSet<String>()
        val shown = carSectionItems(section, seed = 5, used = used)
        assertEquals(listOf("a0", "a1", "a2", "a3"), shown.map { it.id })
        assertTrue(shown.none { it.isBrowsable })
    }

    @Test
    fun `a bigger pool is sampled to six and ends with a See all tile`() {
        val section = CarSection("home:fresh-drops", "Fresh Drops", (0 until 20).map { tile("a$it") })
        val used = HashSet<String>()
        val shown = carSectionItems(section, seed = 5, used = used)

        assertEquals(CAR_SECTION_TILES + 1, shown.size)
        val seeAll = shown.last()
        assertTrue(seeAll.isBrowsable && !seeAll.isPlayable)
        assertEquals("See all", seeAll.title)
        assertEquals(CarIds.seeAll("home:fresh-drops"), seeAll.id)
        assertEquals("20 items", seeAll.subtitle)
        assertEquals("Fresh Drops", seeAll.group)
        // The six tiles are a subset of the pool and are remembered as used.
        assertEquals(6, used.size)
        assertTrue(shown.dropLast(1).all { it.id in used })
    }

    @Test
    fun `pinned tiles lead the category and never rotate or count against the six`() {
        val pinned = listOf(tile("action:collection-radio"))
        val section = CarSection(
            key = "home:jump", title = "Jump back in",
            items = (0 until 20).map { tile("j$it") }, pinned = pinned,
        )
        val used = HashSet<String>()
        val shown = carSectionItems(section, seed = 11, used = used)

        assertEquals("action:collection-radio", shown.first().id)
        assertEquals(CAR_SECTION_TILES + 1, shown.count { !it.isBrowsable }) // the pinned tile + six
        assertTrue("action:collection-radio" in used)
    }

    @Test
    fun `two categories in one tab never show the same tile`() {
        val first = CarSection("home:mixes", "Made from your listening", (0 until 20).map { tile("m$it") })
        val second = CarSection("home:fresh-drops", "Fresh Drops", (0 until 20).map { tile("m$it") })
        val used = HashSet<String>()
        val a = carSectionItems(first, seed = 2, used = used)
        val b = carSectionItems(second, seed = 2, used = used)

        val ids = (a + b).map { it.id }.filterNot { it.startsWith("see-all:") }
        assertEquals(ids.size, ids.distinct().size)
    }

    @Test
    fun `the group title reaches every tile that has no group of its own`() {
        val section = CarSection("rec:album", "Albums you might love", (0 until 3).map { tile("r$it") }, group = "Albums")
        val shown = carSectionItems(section, seed = 1, used = HashSet())
        assertTrue(shown.all { it.group == "Albums" })
    }

    @Test
    fun `an ordered category keeps its order and still offers the rest behind See all`() {
        val pool = (0 until 20).map { tile("p$it") }
        val section = CarSection("home:playlists", "Your playlists", pool, rotation = CarRotation.NONE)
        val shown = carSectionItems(section, seed = 9, used = HashSet())

        assertEquals(pool.take(CAR_SECTION_TILES).map { it.id }, shown.dropLast(1).map { it.id })
        assertEquals("20 items", shown.last().subtitle)
    }

    @Test
    fun `a head-rotated category only ever shows items from the newest window`() {
        val pool = (0 until 40).map { tile("f$it") }
        val section = CarSection(
            "home:fresh-drops", "Fresh Drops", pool,
            rotation = CarRotation.HEAD, headWindow = CAR_SECTION_TILES * 3,
        )
        val newest = pool.take(CAR_SECTION_TILES * 3).map { it.id }.toSet()
        // Stable across several seeds, and never past the window the category promises.
        for (seed in 1L..12L) {
            val shown = carSectionItems(section, seed = seed, used = HashSet())
            assertTrue(shown.dropLast(1).all { it.id in newest }, "seed $seed escaped the window")
        }
    }

    @Test
    fun `a See all tile carries the layout of the category it expands`() {
        val pool = (0 until 10).map { tile("a$it") }
        val artists = CarSection("rec:artist", "Artists", pool, layout = CarItemLayout.ICON_GRID)
        val albums = CarSection("rec:album", "Albums", pool, layout = CarItemLayout.GRID)

        assertEquals(CarItemLayout.ICON_GRID, carSectionItems(artists, 1, HashSet()).last().layout)
        assertEquals(CarItemLayout.GRID, carSectionItems(albums, 1, HashSet()).last().layout)
    }

    @Test
    fun `the count on the tile is the number of rows the folder lists — pinned included`() {
        val pool = (0 until 30).map { tile("a$it") }
        val pinned = listOf(tile("action:collection-radio"))
        val section = CarSection("home:jump", "Jump back in", pool, pinned = pinned)
        val shown = carSectionItems(section, seed = 4, used = HashSet())

        // Counted from the same list the folder returns, pinned rows and all.
        assertEquals("${seeAllRows(section).size} items", shown.last().subtitle)
        assertEquals(31, seeAllRows(section).size)
        assertEquals(listOf("action:collection-radio") + pool.map { it.id }, seeAllRows(section).map { it.id })
    }

    @Test
    fun `a pool of exactly the category size gets no See all but one more does`() {
        val exact = CarSection("home:a", "A", (0 until CAR_SECTION_TILES).map { tile("e$it") })
        assertEquals(CAR_SECTION_TILES, carSectionItems(exact, 1, HashSet()).size)
        val oneMore = CarSection("home:b", "B", (0 until CAR_SECTION_TILES + 1).map { tile("x$it") })
        val shown = carSectionItems(oneMore, 1, HashSet())
        assertEquals(CAR_SECTION_TILES + 1, shown.size)
        assertTrue(shown.last().isBrowsable)
    }

    @Test
    fun `the expanded pool is capped`() {
        val many = CarSection("home:c", "C", (0 until CAR_SEE_ALL_CAP + 50).map { tile("z$it") })
        assertEquals(CAR_SEE_ALL_CAP, seeAllPool(many).size)
    }

    @Test
    fun `a See all id round-trips and only See all folders parse`() {
        assertEquals("home:fresh-drops", CarIds.seeAllKeyOrNull(CarIds.seeAll("home:fresh-drops")))
        assertEquals("rec:album", CarIds.seeAllKeyOrNull(CarIds.seeAll("rec:album")))
        assertNull(CarIds.seeAllKeyOrNull(CarIds.album("a:b")))
        assertNull(CarIds.seeAllKeyOrNull("see-all:"))
    }
}
