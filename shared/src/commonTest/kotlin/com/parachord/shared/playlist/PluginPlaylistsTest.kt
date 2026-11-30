package com.parachord.shared.playlist

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A server's playlists in its plug-in sheet (#872, desktop's `PluginPlaylists`). */
class PluginPlaylistsTest {

    @Test fun `parse keeps entries with a title and a url and drops the rest`() {
        val items = parsePluginPlaylists(
            """[{"id":"a","title":"Road Trip","trackCount":12,"url":"subsonic:playlist:1"},
               {"id":"b","title":"","url":"subsonic:playlist:2"},
               {"id":"c","title":"No link"},
               {"id":"d","title":"No count","url":"subsonic:playlist:4","trackCount":null},
               "junk"]""",
        )
        assertEquals(listOf("Road Trip", "No count"), items.map { it.title })
        assertEquals(12, items[0].trackCount)
        assertEquals(null, items[1].trackCount)
    }

    @Test fun `a null or non-array answer is a failed read not an empty list`() {
        assertFailsWith<IllegalStateException> { parsePluginPlaylists("null") }
        assertFailsWith<IllegalStateException> { parsePluginPlaylists("""{"items":[]}""") }
        assertFailsWith<IllegalStateException> { parsePluginPlaylists("not json") }
        assertEquals(emptyList(), parsePluginPlaylists("[]"))
    }

    @Test fun `ready rows carry the track count hint and whether each is imported`() = runTest {
        val state = loadPluginPlaylists(
            "subsonic",
            getPlaylists = {
                """[{"id":"1","title":"One","trackCount":1,"url":"subsonic:playlist:1"},
                   {"id":"2","title":"Twelve","trackCount":12,"url":"subsonic:playlist:2"},
                   {"id":"3","title":"Unknown","url":"subsonic:playlist:3"}]"""
            },
            isImported = { it == "subsonic:playlist:2" },
        )
        val rows = assertIs<PluginPlaylistsState.Ready>(state).items
        assertEquals(listOf("1 track", "12 tracks", null), rows.map { it.hint })
        assertEquals(listOf(false, true, false), rows.map { it.imported })
    }

    @Test fun `a throwing read or a null answer gives Failed`() = runTest {
        assertEquals(PluginPlaylistsState.Failed, loadPluginPlaylists("subsonic", { throw IllegalStateException("offline") }, { false }))
        assertEquals(PluginPlaylistsState.Failed, loadPluginPlaylists("subsonic", { "null" }, { false }))
        assertEquals(PluginPlaylistsState.Ready(emptyList()), loadPluginPlaylists("subsonic", { "[]" }, { false }))
    }

    @Test fun `copy is desktop's`() {
        assertEquals("Playlists", PluginPlaylistsCopy.SECTION)
        assertEquals("Import a playlist from Subsonic. You choose whether it’s kept updated.", PluginPlaylistsCopy.hint("Subsonic"))
        assertEquals("Couldn’t read the playlists on Subsonic", PluginPlaylistsCopy.failedTitle("Subsonic"))
        assertEquals("Check that Subsonic is reachable, then try again.", PluginPlaylistsCopy.failedHint("Subsonic"))
        assertEquals("Try again", PluginPlaylistsCopy.TRY_AGAIN)
        assertEquals("No playlists on Subsonic yet.", PluginPlaylistsCopy.empty("Subsonic"))
        assertEquals("Import", PluginPlaylistsCopy.IMPORT)
        assertEquals("Imported", PluginPlaylistsCopy.IMPORTED)
        assertEquals("Import Mix", PluginPlaylistsCopy.importLabel("Mix"))
        assertEquals("Mix is imported", PluginPlaylistsCopy.importedLabel("Mix"))
        assertEquals("Credentials saved", com.parachord.shared.plugin.CREDENTIALS_SAVED)
    }

    @Test fun `the section shows only for an enabled and configured plugin that declares playlists`() {
        assertTrue(showsPluginPlaylists(declaresPlaylists = true, enabled = true, configured = true))
        assertTrue(!showsPluginPlaylists(declaresPlaylists = false, enabled = true, configured = true))
        assertTrue(!showsPluginPlaylists(declaresPlaylists = true, enabled = false, configured = true))
        assertTrue(!showsPluginPlaylists(declaresPlaylists = true, enabled = true, configured = false))
    }

    @Test fun `a server playlist link imports through the plugin registry and is then imported`() = runTest {
        val saved = mutableListOf<Pair<Playlist, List<Track>>>()
        val asked = mutableListOf<String>()
        val auth = object : AuthTokenProvider {
            override suspend fun tokenFor(realm: AuthRealm): AuthCredential? = null
            override suspend fun invalidate(realm: AuthRealm) {}
        }
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        val importer = PlaylistUrlImporter(
            providerPlaylists = ProviderPlaylistResolver(
                spotifyClient = SpotifyClient(http, auth),
                appleMusicClient = AppleMusicClient(http),
                httpClient = http,
                appleMusicDeveloperToken = "dev",
                spotifyAccessToken = { null },
                pluginLookupPlaylistJson = { url ->
                    asked.add(url)
                    if (url == "subsonic:playlist:7") {
                        """{"resolverId":"subsonic","playlist":{"name":"Server Mix","tracks":[{"title":"A","artist":"B"}]}}"""
                    } else null
                },
            ),
            importHostedXspf = { _, _ -> error("not an XSPF") },
            createPlaylist = { p, t -> saved.add(p to t) },
            findPlaylist = { id -> saved.firstOrNull { it.first.id == id }?.first },
            playlistLookupPluginName = { if (it.startsWith("subsonic:")) "Subsonic" else null },
            findLinkImport = { url, key -> saved.map { it.first }.firstOrNull { it.sourceUrl == url || it.id.endsWith("-$key") } },
        )
        assertTrue(!importer.isImported("subsonic:playlist:7"))
        importer.importFromUrl("subsonic:playlist:7", autoUpdate = false)
        assertEquals(listOf("subsonic:playlist:7"), asked)
        val p = saved.single().first
        assertEquals("subsonic:playlist:7", p.sourceUrl)
        assertEquals("Server Mix", p.name)
        assertTrue(p.id.startsWith("subsonic-import-link-"))
        assertTrue(importer.isImported("subsonic:playlist:7"))
    }

    @Test fun `withImportedMarks re-reads the marks without asking the server and never fails a shown list`() = runTest {
        val a = PluginPlaylist("1", "A", 2, "subsonic:playlist:1")
        val b = PluginPlaylist("2", "B", null, "subsonic:playlist:2")
        val shown = PluginPlaylistsState.Ready(listOf(PluginPlaylistRow(a, "2 tracks", false), PluginPlaylistRow(b, null, false)))
        val marked = withImportedMarks(shown) { it == a.url }
        assertEquals(listOf(true, false), (marked as PluginPlaylistsState.Ready).items.map { it.imported })
        // A mark that can't be read keeps the shown one.
        val kept = withImportedMarks(marked) { error("db busy") }
        assertEquals(marked, kept)
        assertEquals(PluginPlaylistsState.Failed, withImportedMarks(PluginPlaylistsState.Failed) { true })
        assertEquals(PluginPlaylistsState.Loading, withImportedMarks(PluginPlaylistsState.Loading) { true })
    }
}
