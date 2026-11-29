package com.parachord.shared.ios

import com.parachord.shared.library.CollectionAlbum
import com.parachord.shared.library.CollectionArtLookup
import com.parachord.shared.library.CollectionArtist

/**
 * One card on iOS's Albums tab (#713): the shared [CollectionAlbum], flattened.
 * [artworkUrl] is the card's own cover, else one looked up for it this session
 * ([CollectionArtLookup]). [rowId] is unique per card (an album key can be
 * shared by a saved card and its id differs), for SwiftUI's `ForEach`. The
 * card itself stays in Kotlin for sorting, Remove, Play and Queue.
 */
class IosCollectionAlbum internal constructor(
    internal val card: CollectionAlbum,
    val artworkUrl: String?,
) {
    val id: String get() = card.album.id
    val title: String get() = card.album.title
    val artist: String get() = card.album.artist
    val year: Int get() = card.album.year ?: 0
    val trackCount: Int get() = card.album.trackCount ?: 0
    val addedAt: Long get() = card.album.addedAt
    val isSaved: Boolean get() = card.isSaved
    val isLocal: Boolean get() = card.isLocal
    val key: String? get() = card.key
    val rowId: String get() = "${card.key}|${card.album.id}"
}

/**
 * One card on iOS's Artists tab (#713): the shared [CollectionArtist],
 * flattened. [isLocal] is an artist known only from files, who shows
 * unfollowed. [imageUrl] is the card's own photo, else one looked up for it.
 */
class IosCollectionArtist internal constructor(
    internal val card: CollectionArtist,
    val imageUrl: String?,
) {
    val id: String get() = card.artist.id
    val name: String get() = card.artist.name
    val trackCount: Int get() = card.trackCount ?: 0
    val isLocal: Boolean get() = card.isLocal
    val key: String get() = card.key
}

/** The Albums and Artists tabs' counts (every card, before the filter). */
data class IosCollectionCounts(val albums: Int, val artists: Int)
