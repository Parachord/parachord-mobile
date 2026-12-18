package com.parachord.android.ui.screens.playlists

import androidx.lifecycle.SavedStateHandle
import com.parachord.android.data.repository.LibraryRepository
import com.parachord.android.playback.PlaybackController
import com.parachord.android.playback.PlaybackState
import com.parachord.android.playback.PlaybackStateHolder
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.playlist.ServicePlaylistSaver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Save imports once through the shared saver (#865), kept updated with the card's cover:
 * a second tap opens the saved playlist, and only a failure re-enables Save.
 */
class ServicePlaylistViewModelSaveTest {
    private val dispatcher = StandardTestDispatcher()
    private val imports = mutableListOf<Pair<String, String?>>()
    private var failImport = false
    private val saver = ServicePlaylistSaver(
        findSaved = { null },
        importKeptUpdated = { url, cover ->
            imports += url to cover
            if (failImport) throw IllegalStateException("x")
            "pl-1"
        },
    )

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(): ServicePlaylistViewModel {
        val library = mockk<LibraryRepository>(relaxed = true)
        every { library.getAllPlaylists() } returns MutableStateFlow(emptyList())
        val holder = mockk<PlaybackStateHolder>(relaxed = true)
        every { holder.state } returns MutableStateFlow(PlaybackState())
        val cache = mockk<TrackResolverCache>(relaxed = true)
        every { cache.trackResolvers } returns MutableStateFlow(emptyMap())
        val mixes = mockk<com.parachord.shared.repository.HistoryMixesRepository>()
        every { mixes.mixes } returns MutableStateFlow(com.parachord.shared.repository.HistoryMixesState())
        val resolver = mockk<ProviderPlaylistResolver>()
        coEvery { resolver.resolve(any()) } returns null
        return ServicePlaylistViewModel(
            SavedStateHandle(mapOf("url" to "https://x/p", "name" to "Mix", "source" to "Plug", "image" to "https://img/c.jpg")),
            resolver, saver, library, mockk(relaxed = true), holder, cache,
            mixes, mockk(relaxed = true), mockk(relaxed = true),
        )
    }

    @Test
    fun `a second save after success opens the saved playlist without importing again`() = runTest(dispatcher) {
        val vm = vm()
        val events = mutableListOf<ServicePlaylistEvent>()
        val job = launch(dispatcher) { vm.events.collect { events += it } }
        advanceUntilIdle()
        vm.save(); advanceUntilIdle()
        vm.save(); advanceUntilIdle()
        // One import, with the card's cover.
        assertEquals(listOf<Pair<String, String?>>("https://x/p" to "https://img/c.jpg"), imports)
        assertEquals(listOf(ServicePlaylistEvent.Saved("pl-1", "Mix")), events.take(1))
        assertEquals(2, events.size)
        assertTrue(vm.saving.value)
        job.cancel()
    }

    @Test
    fun `a failed save re-enables save and says it could not save`() = runTest(dispatcher) {
        failImport = true
        val vm = vm()
        val events = mutableListOf<ServicePlaylistEvent>()
        val job = launch(dispatcher) { vm.events.collect { events += it } }
        advanceUntilIdle()
        vm.save(); advanceUntilIdle()
        assertFalse(vm.saving.value)
        assertEquals(listOf<ServicePlaylistEvent>(ServicePlaylistEvent.Message("Couldn’t save the playlist. Try again.")), events)
        job.cancel()
    }
}
