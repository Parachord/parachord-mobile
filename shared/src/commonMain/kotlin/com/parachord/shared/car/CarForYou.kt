package com.parachord.shared.car

import com.parachord.shared.recommendations.RecommendationItem
import com.parachord.shared.recommendations.RecommendationPageBlock
import com.parachord.shared.recommendations.RecommendationRow
import com.parachord.shared.recommendations.RecommendationType
import com.parachord.shared.recommendations.recommendationPageLayout
import com.parachord.shared.repository.RecommendationPageState

/** Card image shape for a car "For You" grid section. */
enum class CarForYouShape { SQUARE, CIRCLE }

/** One grid section in the car's "For You" tab (albums, artists, or playlists — no single-track rows). */
data class CarForYouSection(
    val row: RecommendationRow,
    val title: String,
    val shape: CarForYouShape,
    val items: List<RecommendationItem>,
)

/**
 * Projects the shared recommendations page into car-appropriate "For You"
 * sections: drops single-track (`SONG`) rows and items (picking a single song
 * is an unlikely in-car flow compared to albums, artists, and playlists),
 * chooses circular cards for artist sections and square cards for albums and
 * playlists, and keeps each shown section at a full card row instead of
 * dividing a tight [totalLimit] across a dozen 2-card rows. When [totalLimit]
 * cannot fit every section at a full row, trims the section count while
 * preserving the first artist section and first playlist section alongside the
 * leading album sections (in original order).
 */
fun carForYouSections(
    state: RecommendationPageState,
    totalLimit: Int = Int.MAX_VALUE,
    maxPerSection: Int = 8,
): List<CarForYouSection> {
    if (totalLimit <= 0 || maxPerSection <= 0) return emptyList()
    val raw = recommendationPageLayout(state, null, emptySet()).mapNotNull { block ->
        if (block !is RecommendationPageBlock.Row) return@mapNotNull null
        if (block.row.type == RecommendationType.SONG) return@mapNotNull null
        val items = block.view.items.filter { it.type != RecommendationType.SONG }
        if (items.isEmpty()) return@mapNotNull null
        val isArtists = block.row.type == RecommendationType.ARTIST ||
            items.all { it.type == RecommendationType.ARTIST }
        CarForYouSection(
            row = block.row,
            title = block.title.takeIf { it.isNotBlank() } ?: "For You",
            shape = if (isArtists) CarForYouShape.CIRCLE else CarForYouShape.SQUARE,
            items = items,
        )
    }
    if (raw.isEmpty()) return emptyList()
    val minRowSize = when {
        maxPerSection <= totalLimit / 2 -> maxPerSection
        else -> minOf(maxPerSection, 6)
    }.coerceAtLeast(1)
    val maxSections = (totalLimit / minRowSize).coerceAtLeast(1)
    val selected = selectDiverseSections(raw, maxSections)
    // Overflow-free fair share across the selected sections, capped at maxPerSection.
    val perSectionCap = (totalLimit / selected.size).coerceIn(1, maxPerSection)
    var remaining = totalLimit
    return buildList {
        for (section in selected) {
            if (remaining <= 0) break
            val take = minOf(perSectionCap, remaining, section.items.size)
            if (take > 0) {
                add(section.copy(items = section.items.take(take)))
                remaining -= take
            }
        }
    }
}

private fun selectDiverseSections(
    sections: List<CarForYouSection>,
    maxSections: Int,
): List<CarForYouSection> {
    if (sections.size <= maxSections) return sections
    val reserved = linkedSetOf(0)
    sections.indexOfFirst { it.shape == CarForYouShape.CIRCLE }
        .takeIf { it >= 0 && reserved.size < maxSections }
        ?.let { reserved += it }
    sections.indexOfFirst { section ->
        section.items.any { it.type == RecommendationType.PLAYLIST }
    }
        .takeIf { it >= 0 && reserved.size < maxSections }
        ?.let { reserved += it }
    for (i in sections.indices) {
        if (reserved.size >= maxSections) break
        reserved += i
    }
    return reserved.sorted().map { sections[it] }
}
