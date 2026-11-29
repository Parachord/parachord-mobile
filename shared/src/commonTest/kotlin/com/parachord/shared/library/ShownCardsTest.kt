package com.parachord.shared.library

import com.parachord.shared.model.Album
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Albums and Artists tabs as iOS draws them (#713 review 2). */
class ShownCardsTest {
    private fun card(title: String, art: String? = null) =
        CollectionAlbum(Album(id = "album-$title", title = title, artist = "A", artworkUrl = art), "a:$title", listOf("album-$title"), null, false)

    @Test
    fun `a found cover is attached without sorting again`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cards = MutableStateFlow(listOf(card("b"), card("a")))
        val sort = MutableStateFlow(AlbumSort.ALPHA_ASC)
        val query = MutableStateFlow("")
        val looked = MutableStateFlow<Map<String, String>>(emptyMap())
        var sorts = 0
        val shown = mutableListOf<List<ShownCard<CollectionAlbum>>>()
        shownCards(
            cards, sort, query, looked,
            order = { list, s, q -> sorts++; CollectionSort.albumCards(list, s, q) },
            art = CollectionArtLookup::albumCover,
            dispatcher = dispatcher,
        ).onEach { shown += it }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(1, sorts)
        assertEquals(listOf("a", "b"), shown.last().map { it.card.album.title })

        looked.value = mapOf(CollectionArtLookup.albumArtKey("a", "A") to "https://cover/a")
        runCurrent()
        assertEquals(1, sorts)
        assertEquals(listOf("https://cover/a", null), shown.last().map { it.art })

        query.value = "b"
        runCurrent()
        assertEquals(2, sorts)
        assertEquals(listOf("b"), shown.last().map { it.card.album.title })
    }

    @Test
    fun `two equal cards stay two rows`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = mutableListOf<List<ShownCard<CollectionAlbum>>>()
        shownAlbumCards(
            MutableStateFlow(listOf(card("a"), card("a"))), MutableStateFlow(AlbumSort.ALPHA_ASC),
            MutableStateFlow(""), MutableStateFlow(emptyMap()), dispatcher,
        ).onEach { shown += it }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(2, shown.last().size)
    }
}
