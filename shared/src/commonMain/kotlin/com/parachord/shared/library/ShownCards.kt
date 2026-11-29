package com.parachord.shared.library

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/** One card as a tab shows it: the card and its cover or photo ([CollectionArtLookup]). */
class ShownCard<C>(val card: C, val art: String?)

/**
 * A Collection tab's cards as shown (#713 review 2): sorted and filtered once
 * per change of [cards], [sort] or [query], off the main thread, then each
 * card's art from [looked] attached by position. A cover or photo that turns
 * up only re-attaches art; it never sorts again, and equal cards stay
 * separate rows. iOS watches this; Android's view model combines the same
 * three inputs and draws art from [looked] in its cards.
 */
fun <C, S> shownCards(
    cards: Flow<List<C>>,
    sort: Flow<S>,
    query: Flow<String>,
    looked: Flow<Map<String, String>>,
    order: (List<C>, S, String) -> List<C>,
    art: (C, Map<String, String>) -> String?,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Flow<List<ShownCard<C>>> =
    combine(cards, sort, query) { c, s, q -> order(c, s, q) }
        .flowOn(dispatcher)
        .combine(looked) { sorted, l -> sorted.map { ShownCard(it, art(it, l)) } }
        .flowOn(dispatcher)

/** The Albums tab: [CollectionSort.albumCards] and each card's cover. */
fun shownAlbumCards(
    cards: Flow<List<CollectionAlbum>>,
    sort: Flow<AlbumSort>,
    query: Flow<String>,
    looked: Flow<Map<String, String>>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Flow<List<ShownCard<CollectionAlbum>>> =
    shownCards(cards, sort, query, looked, CollectionSort::albumCards, CollectionArtLookup::albumCover, dispatcher)

/** The Artists tab: [CollectionSort.artistCards] and each card's photo. */
fun shownArtistCards(
    cards: Flow<List<CollectionArtist>>,
    sort: Flow<ArtistSort>,
    query: Flow<String>,
    looked: Flow<Map<String, String>>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): Flow<List<ShownCard<CollectionArtist>>> =
    shownCards(cards, sort, query, looked, CollectionSort::artistCards, CollectionArtLookup::artistPhoto, dispatcher)
