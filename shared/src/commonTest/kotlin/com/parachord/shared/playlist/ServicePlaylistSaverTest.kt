package com.parachord.shared.playlist

import com.parachord.shared.model.Playlist
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Desktop's `save-service-playlist.test.js` vectors (#865, parachord#1659). */
class ServicePlaylistSaverTest {
    private val url = "https://open.spotify.com/playlist/abc"

    private class Fixture(var saved: Playlist? = null, var fail: Boolean = false) {
        val imports = mutableListOf<Pair<String, String?>>()
        var gate: CompletableDeferred<Unit>? = null
        val saver = ServicePlaylistSaver(
            findSaved = { saved },
            importKeptUpdated = { u, cover ->
                imports += u to cover
                gate?.await()
                if (fail) error("HTTP 500 from somewhere")
                "spotify-import-rec-1"
            },
        )
    }

    @Test fun `imports the link once with the cover the card showed — and says so with a way to open it`() = runTest {
        val f = Fixture()
        val r = f.saver.save(url, "Chill Mix", "https://img/c.jpg")
        assertEquals(ServicePlaylistSave.Outcome.SAVED, r.outcome)
        assertEquals(listOf<Pair<String, String?>>(url to "https://img/c.jpg"), f.imports)
        assertEquals("Saved “Chill Mix” to your playlists", r.message)
        assertEquals("Open", r.openLabel)
        assertEquals("parachord://playlist/spotify-import-rec-1", r.openLink)
    }

    @Test fun `no cover means no override`() = runTest {
        val f = Fixture()
        f.saver.save(url, "Chill Mix", null)
        assertEquals(listOf<Pair<String, String?>>(url to null), f.imports)
    }

    @Test fun `already saved fetches nothing and opens the saved copy`() = runTest {
        val f = Fixture(saved = Playlist(id = "hosted-9", name = "Chill Mix", sourceUrl = url))
        val r = f.saver.save(url, "Chill Mix", null)
        assertEquals(ServicePlaylistSave.Outcome.ALREADY, r.outcome)
        assertTrue(f.imports.isEmpty())
        assertEquals("“Chill Mix” is already in your playlists", r.message)
        assertEquals("parachord://playlist/hosted-9", r.openLink)
    }

    @Test fun `a failed import says what to do — never the raw error`() = runTest {
        val r = Fixture(fail = true).saver.save(url, "Chill Mix", null)
        assertEquals(ServicePlaylistSave.Outcome.FAILED, r.outcome)
        assertEquals("Couldn’t save the playlist. Try again.", r.message)
        assertNull(r.openLink)
    }

    @Test fun `no link does nothing`() = runTest {
        val f = Fixture()
        val r = f.saver.save(null, "X", null)
        assertEquals(ServicePlaylistSave.Outcome.NO_LINK, r.outcome)
        assertNull(r.message)
        assertTrue(f.imports.isEmpty())
    }

    @Test fun `two taps while the first is saving import once`() = runTest {
        val f = Fixture().apply { gate = CompletableDeferred() }
        val first = async { f.saver.save(url, "Chill Mix", null) }
        yield()
        assertEquals(ServicePlaylistSave.Outcome.BUSY, f.saver.save(url, "Chill Mix", null).outcome)
        f.gate!!.complete(Unit)
        assertEquals(ServicePlaylistSave.Outcome.SAVED, first.await().outcome)
        assertEquals(1, f.imports.size)
    }
}
