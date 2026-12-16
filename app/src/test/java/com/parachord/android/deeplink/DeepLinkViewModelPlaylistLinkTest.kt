package com.parachord.android.deeplink

import android.net.Uri
import com.parachord.android.data.db.dao.PlaylistDao
import com.parachord.shared.deeplink.DeepLinkAction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * `parachord://playlist/<id>` opens a saved playlist's page when one has that id, and the
 * weekly page otherwise (a ListenBrainz weekly playlist, as iOS's navPlaylist does, #977).
 */
class DeepLinkViewModelPlaylistLinkTest {

    private val testDispatcher = StandardTestDispatcher()
    private val deepLinkHandler = mockk<DeepLinkHandler>()
    private val playlistDao = mockk<PlaylistDao>()
    private val uri = mockk<Uri>()

    @Before
    fun setUp() { Dispatchers.setMain(testDispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    private fun viewModel() = DeepLinkViewModel(
        deepLinkHandler = deepLinkHandler,
        externalLinkResolver = mockk(relaxed = true),
        playbackController = mockk(relaxed = true),
        playbackStateHolder = mockk(relaxed = true),
        queueManager = mockk(relaxed = true),
        resolverManager = mockk(relaxed = true),
        resolverScoring = mockk(relaxed = true),
        playlistImportManager = mockk(relaxed = true),
        chatService = mockk(relaxed = true),
        protocolPlayHandler = mockk(relaxed = true),
        protocolPlayTeardown = mockk(relaxed = true),
        playRadioDispatcher = mockk(relaxed = true),
        listenAlongDispatcher = mockk(relaxed = true),
        friendsRepository = mockk(relaxed = true),
        pluginManager = mockk(relaxed = true),
        trackResolverCache = mockk(relaxed = true),
        lockedLinkNotifier = mockk(relaxed = true),
        playlistDao = playlistDao,
    )

    private suspend fun kotlinx.coroutines.test.TestScope.open(id: String): DeepLinkNavEvent {
        every { deepLinkHandler.parse(uri) } returns DeepLinkAction.NavigatePlaylist(id)
        val vm = viewModel()
        vm.handleUri(uri)
        advanceUntilIdle()
        return vm.navEvents.first()
    }

    @Test
    fun `a saved playlist's id opens its page`() = runTest(testDispatcher) {
        coEvery { playlistDao.getById("saved-1") } returns mockk(relaxed = true)
        assertEquals(DeepLinkNavEvent.Playlist("saved-1"), open("saved-1"))
    }

    @Test
    fun `any other id opens the weekly page`() = runTest(testDispatcher) {
        coEvery { playlistDao.getById("lb-1") } returns null
        assertEquals(DeepLinkNavEvent.WeeklyPlaylist("lb-1"), open("lb-1"))
    }
}
