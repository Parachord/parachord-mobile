package com.parachord.shared.car

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * A car category shows at most this many tiles before its **See all** tile, which
 * opens a folder listing the rest (Media Center draws no horizontal rows, so a
 * browsable tile is the only "expand" the browse protocol has).
 */
const val CAR_SECTION_TILES = 6

/** The most a See all folder lists. */
const val CAR_SEE_ALL_CAP = 200

/** Hours per rotation step. */
const val CAR_ROTATION_HOURS = 3

/**
 * The seed a category's sample is drawn with: the **local day of month** and the
 * 3-hour step of the day (`dayOfMonth * 8 + hour / 3`).
 *
 * It changes every [CAR_ROTATION_HOURS] hours, differs from day to day, and comes
 * round again on the same day of a later month. Derived from the clock alone:
 * there is no stored cursor, so nothing to migrate, sync or back up, and every
 * car host reading the tree inside the same window sees the same order.
 */
fun carRotationSeed(
    now: Instant = Clock.System.now(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long {
    val local = now.toLocalDateTime(zone)
    return local.dayOfMonth.toLong() * 8 + (local.hour / CAR_ROTATION_HOURS).toLong()
}

/**
 * FNV-1a over the string's chars. Ours rather than `String.hashCode()` so the
 * order is identical on the JVM and on Kotlin/Native: a car must draw the same
 * sample that Android Auto and CarPlay do.
 */
internal fun fnv1a(text: String): Long {
    var hash = -3750763034362895579L // 14695981039346656037, as a signed Long
    for (char in text) {
        hash = hash xor char.code.toLong()
        hash *= 1099511628211L
    }
    // FNV-1a's last-byte avalanche is weak: two seeds one character apart can keep
    // the same order. MurmurHash3's 64-bit finalizer scatters them (the rotation
    // only ever changes the tail of the string, the seed).
    hash = hash xor (hash ushr 33)
    hash *= -49064778989728563L
    hash = hash xor (hash ushr 33)
    hash *= -4265267296055464877L
    hash = hash xor (hash ushr 33)
    return hash
}

/**
 * [items] in this rotation's order: those whose id is not in [exclude], ordered by
 * `fnv1a("<id>#<seed>")`, at most [count].
 *
 * Deterministic for a seed and *stable* (equal hashes keep the pool's order), so a
 * screen never reshuffles between two reads inside one window, and the next window
 * gives a different sample. Not called at all when the pool fits: permuting a
 * complete list is only noise.
 */
internal fun <T> carRotate(
    items: List<T>,
    seed: Long,
    count: Int,
    id: (T) -> String,
    exclude: Set<String> = emptySet(),
): List<T> = items.asSequence()
    .filterNot { id(it) in exclude }
    .sortedBy { fnv1a("${id(it)}#$seed") }
    .take(count)
    .toList()

/** Stable keys for the categories that can expand, used in a See all folder's id. */
object CarSectionKeys {
    const val HOME_JUMP = "home:jump"
    const val HOME_MIXES = "home:mixes"
    const val HOME_PLAYLISTS = "home:playlists"
    const val HOME_FRESH_DROPS = "home:fresh-drops"
    const val HOME_CRITICAL_DARLINGS = "home:critical-darlings"
    const val HOME_ON_AIR = "home:on-air"
    const val REC_ALBUM = "rec:album"
    const val REC_ARTIST = "rec:artist"
    const val REC_PLAYLIST = "rec:playlist"
    const val REC_SONG = "rec:song"
}

/**
 * One category of a tab, before it is sampled: everything it could show, its
 * section title, and the tiles that must always stay first ([pinned] — Collection
 * Radio, Recent Loves — never rotated, never replaced by a See all tile).
 */
internal data class CarSection(
    val key: String,
    val title: String,
    val items: List<CarItem>,
    val pinned: List<CarItem> = emptyList(),
    /** Overrides the group title the items carry; null keeps each item's own. */
    val group: String? = null,
    /** How the expanded list is drawn: the same shape the category had. */
    val layout: CarItemLayout = CarItemLayout.GRID,
)

/**
 * [section] as the car shows it: its pinned tiles, then a rotated sample of
 * [count] (or everything, in pool order, when the pool already fits), then a
 * See all tile when there is more.
 *
 * [used] carries the ids shown by earlier sections of the same tab, so one album
 * can't be the only tile of two categories; it is updated in place.
 */
internal fun carSectionItems(
    section: CarSection,
    seed: Long,
    used: MutableSet<String>,
    count: Int = CAR_SECTION_TILES,
): List<CarItem> {
    val group = section.group
    val pinned = if (group == null) section.pinned else section.pinned.map { it.copy(group = group) }
    used += pinned.map { it.id }
    val pool = section.items.distinctBy { it.id }.filterNot { it.id in used }
    val shown = if (pool.size <= count) pool else carRotate(pool, seed, count, id = { it.id })
    used += shown.map { it.id }
    val titled = if (group == null) shown else shown.map { it.copy(group = group) }
    if (pool.size <= count) return pinned + titled
    return pinned + titled + seeAllItem(section, pool.size)
}

/** The tile that opens a category's full list. */
internal fun seeAllItem(section: CarSection, total: Int): CarItem = CarItem(
    id = CarIds.seeAll(section.key),
    title = "See all",
    subtitle = com.parachord.shared.format.countOf(total, "item"),
    artworkUrl = null,
    album = null,
    isBrowsable = true,
    isPlayable = false,
    kind = CarItemKind.FOLDER,
    group = section.group ?: section.title,
    // A car picks a folder's child layout from the *tile it tapped*, so the hint
    // has to be here, not only on the folder's own item() answer.
    layout = section.layout,
)
