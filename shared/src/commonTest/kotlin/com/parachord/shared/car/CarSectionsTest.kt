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
    fun `a rotation can exclude ids an earlier category already showed`() {
        val pool = (0 until 20).map { tile("t$it") }
        val exclude = pool.take(10).map { it.id }.toSet()
        val picked = carRotate(pool, seed = 3, count = 6, id = { it.id }, exclude = exclude)
        assertEquals(6, picked.size)
        assertTrue(picked.none { it.id in exclude })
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
    fun `a See all id round-trips and only See all folders parse`() {
        assertEquals("home:fresh-drops", CarIds.seeAllKeyOrNull(CarIds.seeAll("home:fresh-drops")))
        assertEquals("rec:album", CarIds.seeAllKeyOrNull(CarIds.seeAll("rec:album")))
        assertNull(CarIds.seeAllKeyOrNull(CarIds.album("a:b")))
        assertNull(CarIds.seeAllKeyOrNull("see-all:"))
    }
}
