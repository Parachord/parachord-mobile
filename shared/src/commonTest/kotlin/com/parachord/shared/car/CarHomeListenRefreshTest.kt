package com.parachord.shared.car

import com.parachord.shared.home.HomeQueues
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.playback.CatalogQueues
import com.parachord.shared.repository.HistoryMixesState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class CarHomeListenRefreshTest {
    @Test fun `building the car rows asks for a listen refresh`() = runTest {
        var asked = 0
        val home = RepositoryCarHome(
            playlists = { emptyList() },
            collectionTracks = { emptyList() },
            mixesSnapshot = { HistoryMixesState() },
            loadMixes = {},
            playing = { null },
            queues = HomeQueues(
                lovedTracks = { emptyList() },
                playlistTracks = { emptyList() },
                mixTracks = { emptyList() },
                catalogQueues = CatalogQueues(MetadataService(emptyList(), { emptySet() })),
                collectionRadio = { null },
            ),
            refreshListened = { asked++ },
            scope = backgroundScope,
        )
        home.rows()
        assertEquals(1, asked)
    }
}
